//! Phone chats hosted as panes in the user's WezTerm mux (cbox.json `"hosting": "mux"`, the
//! Windows default from 1.9.4; `"conpty"` = the old in-process ConPTY, kept as the rollback).
//!
//! Every call goes through [`wezpane::CliRunner`] on the mux's own `sock` (pane ids there differ
//! from the GUI socket's: only mux ids are ever used here) and always with `--no-auto-start`.
//! The mux is never started by us except through its scheduled task ([`Mux::ensure_up`]:
//! `schtasks /run /tn WezTermMux`, rate-limited).
//!
//! Pane identity: a pane is ours only as (mux server generation, pane id): WezTerm numbers panes
//! per server run, so after a mux restart the same id may name someone else's pane. Every write,
//! kill, move or activate checks the generation it was launched under and that the pane is still
//! listed; anything else is refused and nothing is run.
//!
//! `wezterm cli spawn` can't set env, so a pane runs `pc-agent.exe run-claude <spec.json>`
//! ([`run_claude`]): it reads argv/cwd/env/env_remove written by pc-agent, puts itself and Claude in
//! a Job (KILL_ON_JOB_CLOSE: a killed pane takes Claude's whole tree with it), runs Claude on the
//! pane's console, reports both pids and its `WEZTERM_PANE`, and exits with Claude's code.
#![allow(dead_code)]

use std::path::{Path, PathBuf};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

use serde::{Deserialize, Serialize};

use super::pidfile::ProcTable;
use super::registry::{HookRecord, HookRegistry};
use super::wezpane::{self, CliRunner, Pane, SockGen, Wez};

/// The background workspace phone chats live in (the GUI never shows it by itself).
/// Never "Claude Box": that is the Show-on-PC viewer's workspace (`viewer::WORKSPACE`), which the user's
/// GUI may be showing, and then every chat and spare spawned here pops up as a window on their screen.
pub const WORKSPACE: &str = "Phone Chats";
/// Where `pc-sync` builds parked the warm spare. the user 12-03: the spare is a tab of the Phone Chats
/// window again, so nothing launches here now; a pane still found here (an older build's spare) is
/// moved into Phone Chats when it becomes a chat ([`Mux::move_to_chats`]).
pub const SPARE_WORKSPACE: &str = "Phone Chats spare";
/// the user's own workspace (WezTerm's default name): his chats resumed after a mux restart go here.
pub const OWN_WORKSPACE: &str = "default";
/// The scheduled task that starts the mux (the only way we ever start it).
pub const MUX_TASK: &str = "WezTermMux";
/// At most one `schtasks /run` per this long.
pub const ENSURE_EVERY: Duration = Duration::from_secs(60);
/// How long a new pane's `run-claude` may take to report its pids.
pub const REPORT_WAIT: Duration = Duration::from_secs(15);

pub type Log = Arc<dyn Fn(&str) + Send + Sync>;

/// Starts a scheduled task by name (tests fake it).
pub trait TaskRunner: Send + Sync {
    fn run_task(&self, name: &str) -> Result<(), String>;
}

/// `schtasks /run /tn <name>`, no window.
pub struct Schtasks;

impl TaskRunner for Schtasks {
    fn run_task(&self, name: &str) -> Result<(), String> {
        // Absolute path: never resolve `schtasks` through PATH / the cwd.
        let root = std::env::var_os("SystemRoot").unwrap_or_else(|| r"C:\Windows".into());
        let mut cmd = std::process::Command::new(std::path::PathBuf::from(root).join(r"System32\schtasks.exe"));
        cmd.args(["/run", "/tn", name]).stdin(std::process::Stdio::null()).stdout(std::process::Stdio::null()).stderr(std::process::Stdio::null());
        #[cfg(windows)]
        {
            use std::os::windows::process::CommandExt;
            cmd.creation_flags(0x0800_0000); // CREATE_NO_WINDOW
        }
        match cmd.status() {
            Ok(s) if s.success() => Ok(()),
            Ok(s) => Err(format!("schtasks: exit {:?}", s.code())),
            Err(e) => Err(format!("schtasks: {e}")),
        }
    }
}

/// What `run-claude` runs (written by pc-agent next to the record, read by the pane).
#[derive(Clone, Debug, Default, Serialize, Deserialize, PartialEq)]
pub struct LaunchSpec {
    pub argv: Vec<String>,
    pub cwd: PathBuf,
    pub env: Vec<(String, String)>,
    pub env_remove: Vec<String>,
    /// Where `run-claude` writes its [`RunReport`].
    pub report: PathBuf,
}

/// What `run-claude` reports once Claude runs.
#[derive(Clone, Debug, Serialize, Deserialize, PartialEq)]
pub struct RunReport {
    pub runner_pid: u32,
    pub claude_pid: u32,
    /// `WEZTERM_PANE` as the pane saw it (the mux id).
    pub pane: Option<u64>,
}

/// One launched pane, kept on disk so a restarted pc-agent re-adopts it ([`Mux::adoptable`]).
#[derive(Clone, Debug, Serialize, Deserialize, PartialEq)]
pub struct PaneRecord {
    /// The pty name (`cb-<id8>`).
    pub name: String,
    /// The session (or spare) id.
    pub owner: String,
    /// The launch id (`HOME_HUB_CBOX_LAUNCH`).
    pub launch: String,
    pub pane: u64,
    pub mux_pid: u32,
    pub mux_created: Option<u64>,
    pub runner_pid: u32,
    pub claude_pid: u32,
    pub claude_created: Option<u64>,
}

impl PaneRecord {
    pub fn generation(&self) -> SockGen {
        SockGen { pid: self.mux_pid, created: self.mux_created }
    }
}

/// One client of the mux (`cli list-clients --format json`).
#[derive(Clone, Debug, Default, Deserialize, PartialEq)]
#[serde(default)]
pub struct Client {
    pub pid: u32,
    pub workspace: String,
    pub focused_pane_id: Option<u64>,
    pub idle_time: Option<Value2>,
}

/// `idle_time` comes as `{secs, nanos}`.
#[derive(Clone, Debug, Default, Deserialize, PartialEq)]
#[serde(default)]
pub struct Value2 {
    pub secs: u64,
    pub nanos: u64,
}

/// A chat's cwd must never be under `~/.claude*/jobs` (Claude Code blocks writes there).
pub fn jobs_cwd(home: &Path, cwd: &Path) -> bool {
    let norm = |p: &Path| p.to_string_lossy().replace('/', "\\").trim_end_matches('\\').to_lowercase();
    let c = norm(cwd);
    [".claude", ".claude-2"].iter().any(|d| {
        let jobs = norm(&home.join(d).join("jobs"));
        c == jobs || c.starts_with(&format!("{jobs}\\"))
    })
}

pub struct Mux {
    cli: Arc<dyn CliRunner + Send + Sync>,
    home: PathBuf,
    procs: Arc<dyn ProcTable + Send + Sync>,
    tasks: Arc<dyn TaskRunner>,
    /// Spec, report and record files.
    pub dir: PathBuf,
    /// pc-agent.exe (the pane runs `run-claude` through it).
    exe: PathBuf,
    pub workspace: String,
    last_ensure: Mutex<Option<Instant>>,
    log: Log,
    /// The SessionStart hook records (the user's own chats are resumed from them after a mux restart).
    records: std::sync::OnceLock<Arc<HookRegistry>>,
    /// `<runtime>\wez-requests`, served by the hook in the user's GUI (`wezterm-hook.lua`): Show on PC asks
    /// it to bring a chat's workspace up in his window (unset: a chat in another workspace is refused).
    gui_requests: std::sync::OnceLock<PathBuf>,
}

/// How long Show on PC waits for the hook in the user's GUI to switch workspaces (it polls every 0.5 s).
pub const SWITCH_WAIT: Duration = Duration::from_secs(5);

impl Mux {
    pub fn new(cli: Arc<dyn CliRunner + Send + Sync>, home: PathBuf, procs: Arc<dyn ProcTable + Send + Sync>, tasks: Arc<dyn TaskRunner>,
               dir: PathBuf, exe: PathBuf, log: Log) -> Arc<Self> {
        Arc::new(Mux { cli, home, procs, tasks, dir, exe, workspace: WORKSPACE.into(), last_ensure: Mutex::new(None), log,
                       records: std::sync::OnceLock::new(), gui_requests: std::sync::OnceLock::new() })
    }

    /// Where the GUI hook takes requests (set once).
    pub fn set_gui_requests(&self, dir: PathBuf) {
        let _ = self.gui_requests.set(dir);
    }

    /// Where the hook records are (set once; unset = the user's own chats are never resumed).
    pub fn set_records(&self, registry: Arc<HookRegistry>) {
        let _ = self.records.set(registry);
    }

    /// the user's OWN chats (hook records without a chat id) to resume now, each returned at most once
    /// for the life of `w`. Every check keeps the live records whose Claude runs under the current
    /// mux run (the record says which run: [`HookRecord::mux_generation`]). When the run changes,
    /// those of the lost run wait for a mux to run again; then each is returned once its Claude is
    /// gone, unless by then a live record of the session exists (the user resumed it themselves) or its
    /// record file names another Claude. A chat the user closed before the last check is not in the
    /// snapshot; one closed inside the last check interval can't be told from a lost one.
    pub fn own_resumes(&self, w: &mut OwnWatch, generation: Option<SockGen>, now: f64) -> Vec<HookRecord> {
        let Some(reg) = self.records.get() else { return Vec::new() };
        let procs = &*self.procs;
        if w.generation.is_some() && generation != w.generation {
            // A stale snapshot (pc-agent was paused) could hold chats the user closed since: not used.
            let fresh = now - w.seen_at <= OWN_SNAPSHOT_MAX_AGE_S;
            for r in std::mem::take(&mut w.live) {
                let known = w.done.contains(&r.session_id) || w.pending.iter().any(|(p, _)| p.session_id == r.session_id);
                if fresh && !known && r.mux_generation() == w.generation {
                    (self.log)(&format!("PC chat {}: the WezTerm mux restarted, resuming it once", short(&r.session_id)));
                    w.pending.push((r, now));
                }
            }
        }
        w.generation = generation;
        w.seen_at = now;
        w.live = match generation {
            Some(g) => reg.live(procs).into_iter().filter(|r| r.chat_id.is_none() && r.mux_generation() == Some(g)).collect(),
            None => Vec::new(),
        };
        w.pending.retain(|(r, since)| {
            let keep = now - since < OWN_RESUME_WAIT_S;
            if !keep {
                (self.log)(&format!("PC chat {}: no mux to resume it in, given up", short(&r.session_id)));
            }
            keep
        });
        if generation.is_none() {
            return Vec::new();
        }
        let mut out = Vec::new();
        let mut wait = Vec::new();
        for (r, since) in std::mem::take(&mut w.pending) {
            // Its Claude still runs (it may take a moment to die with its pane): not lost (yet).
            if r.alive(procs) {
                wait.push((r, since));
                continue;
            }
            if !w.done.insert(r.session_id.clone()) {
                continue;
            }
            if reg.by_session(&r.session_id, procs).is_some() {
                (self.log)(&format!("PC chat {}: runs again already, not resumed", short(&r.session_id)));
                continue;
            }
            if reg.record(&r.session_id).is_some_and(|cur| (cur.pid, cur.proc_start) != (r.pid, r.proc_start)) {
                (self.log)(&format!("PC chat {}: its record changed, not resumed", short(&r.session_id)));
                continue;
            }
            out.push(r);
        }
        w.pending = wait;
        out
    }

    /// The mux socket, when it exists and a mux server runs.
    pub fn socket(&self) -> Option<PathBuf> {
        wezpane::mux_socket(&self.home, &*self.procs)
    }

    /// The running mux server (None: none, or more than one).
    pub fn generation(&self) -> Option<SockGen> {
        wezpane::socket_generation(&*self.procs, &self.socket()?)
    }

    fn wez(&self) -> Result<(Wez<'_>, SockGen), String> {
        let sock = self.socket().ok_or("the WezTerm mux is not running")?;
        let generation = wezpane::socket_generation(&*self.procs, &sock).ok_or("the WezTerm mux is not running")?;
        Ok((Wez::at(&*self.cli, sock), generation))
    }

    /// The connection, only while the mux is still the server run `generation`.
    fn wez_at(&self, generation: SockGen) -> Result<Wez<'_>, String> {
        let (wez, now) = self.wez()?;
        if now != generation {
            return Err(wezpane::refusal(wezpane::TAB_CHANGED, "the WezTerm mux restarted since the pane was launched"));
        }
        Ok(wez)
    }

    pub fn panes(&self) -> Result<Vec<Pane>, String> {
        self.wez()?.0.list()
    }

    /// `pane` of the mux run `generation`, if it is still listed.
    fn listed(&self, wez: &Wez<'_>, pane: u64) -> Result<Pane, String> {
        wez.list()?.into_iter().find(|p| p.pane_id == pane).ok_or_else(|| wezpane::refusal(wezpane::TAB_GONE, "the chat's pane is gone"))
    }

    /// The mux is down: start it through its scheduled task, at most once per [`ENSURE_EVERY`].
    /// Never `wezterm start`, never a cli call without `--no-auto-start`.
    pub fn ensure_up(&self) -> Result<(), String> {
        if self.generation().is_some() {
            return Ok(());
        }
        if self.procs.processes().iter().any(|p| p.name.eq_ignore_ascii_case(wezpane::MUX_EXE)) {
            return Err("a WezTerm mux runs but its socket is not usable".into());
        }
        {
            let mut last = self.last_ensure.lock().unwrap_or_else(|e| e.into_inner());
            if last.is_some_and(|t| t.elapsed() < ENSURE_EVERY) {
                return Err("the WezTerm mux is down (a start was asked for recently)".into());
            }
            *last = Some(Instant::now());
        }
        (self.log)(&format!("WezTerm mux is down: schtasks /run /tn {MUX_TASK}"));
        self.tasks.run_task(MUX_TASK)
    }

    fn spec_path(&self, name: &str, launch: &str) -> PathBuf {
        self.dir.join(format!("{name}-{launch}.json"))
    }

    fn record_path(&self, name: &str) -> PathBuf {
        self.dir.join(format!("{name}.pane.json"))
    }

    /// `wezterm cli spawn --window-id <the workspace's window> --cwd <cwd> -- cmd /d /c start ""
    /// /b /wait <pc-agent.exe> run-claude <spec>`: a new TAB in the workspace's (lowest-id) window, or
    /// `--new-window --workspace <workspace>` when it has none. One window per workspace: the user's GUI
    /// opens one OS window per mux window of a workspace it switches to, so a window per chat came
    /// up as a window per chat on his screen. pc-agent.exe is a GUI-subsystem program, so a console
    /// program (cmd) owns the pane's console and waits for it; `run-claude` attaches to it.
    /// Ok = the new mux pane id.
    pub fn spawn(&self, workspace: &str, spec_file: &Path, cwd: &Path) -> Result<u64, String> {
        let (wez, _) = self.wez()?;
        let cwd_s = cwd.to_string_lossy().into_owned();
        let exe = self.exe.to_string_lossy().into_owned();
        let spec = spec_file.to_string_lossy().into_owned();
        let panes = wez.list()?;
        // A spare always gets a window of its own: a move then takes exactly it (its window closes).
        let window = panes.iter().filter(|p| p.workspace == workspace && workspace != SPARE_WORKSPACE).map(|p| p.window_id).min();
        let window_s = window.map(|w| w.to_string());
        let mut args: Vec<&str> = vec!["spawn"];
        match &window_s {
            Some(w) => args.extend(["--window-id", w.as_str()]),
            None => args.extend(["--new-window", "--workspace", workspace]),
        }
        args.extend(["--cwd", &cwd_s, "--", "cmd.exe", "/d", "/c", "start", "\"\"", "/b", "/wait", &exe, "run-claude", &spec]);
        // A new tab becomes its window's active one: when the user's GUI shows the chats' window, he keeps
        // his tab. Only there: a pane of his own workspace is never touched.
        let keep = window.filter(|_| workspace == self.workspace).and_then(|w| {
            let f = self.gui_client()?.focused_pane_id?;
            panes.iter().any(|p| p.pane_id == f && p.window_id == w).then_some(f)
        });
        let out = wez.call_any(&args)?;
        let pane = out.trim().parse::<u64>().map_err(|_| format!("wezterm spawn: no pane id in {:?}", out.trim()))?;
        if let Some(f) = keep {
            let _ = wez.call_any(&["activate-pane", "--pane-id", &f.to_string()]);
        }
        Ok(pane)
    }

    /// Launch `argv` in a new pane and wait for its report: the pane, both pids, the record (also
    /// written to disk). The pane is killed again if it never reports or reports another pane.
    pub fn launch(&self, name: &str, owner: &str, launch: &str, argv: &[String], cwd: &Path, env: &[(String, String)], env_remove: &[String])
        -> Result<PaneRecord, String> {
        let record = self.launch_in(&self.workspace, name, owner, launch, argv, cwd, env, env_remove)?;
        write_json(&self.record_path(name), &record)?;
        Ok(record)
    }

    /// [`Mux::launch`] for the warm spare: a tab of the Phone Chats window like any chat (the user 12-03),
    /// so a create that takes it, or the user using it, moves nothing.
    pub fn launch_spare(&self, name: &str, owner: &str, launch: &str, argv: &[String], cwd: &Path, env: &[(String, String)],
                        env_remove: &[String]) -> Result<PaneRecord, String> {
        let record = self.launch_in(&self.workspace, name, owner, launch, argv, cwd, env, env_remove)?;
        write_json(&self.record_path(name), &record)?;
        Ok(record)
    }

    /// The spare became a chat: its pane (of the mux run `generation`) becomes a tab of the Phone
    /// Chats window (a new window of that workspace when it has none). The pane, its Claude and
    /// its id stay as they are. Already in Phone Chats: nothing. the user keeps his tab in front when
    /// his GUI shows that window. Refused (nothing run) when the mux restarted or the pane is gone.
    pub fn move_to_chats(&self, pane: u64, generation: SockGen) -> Result<(), String> {
        let wez = self.wez_at(generation)?;
        let panes = wez.list()?;
        let mine = panes.iter().find(|p| p.pane_id == pane).ok_or_else(|| wezpane::refusal(wezpane::TAB_GONE, "the chat's pane is gone"))?;
        if mine.workspace == self.workspace {
            return Ok(());
        }
        let window = panes.iter().filter(|p| p.workspace == self.workspace).map(|p| p.window_id).min();
        let (id, window_s) = (pane.to_string(), window.map(|w| w.to_string()));
        let mut args: Vec<&str> = vec!["move-pane-to-new-tab", "--pane-id", &id];
        match &window_s {
            Some(w) => args.extend(["--window-id", w.as_str()]),
            None => args.extend(["--new-window", "--workspace", self.workspace.as_str()]),
        }
        let keep = window.and_then(|w| {
            let f = self.gui_client()?.focused_pane_id?;
            panes.iter().any(|p| p.pane_id == f && p.window_id == w).then_some(f)
        });
        wez.call_any(&args)?;
        if let Some(f) = keep {
            let _ = wez.call_any(&["activate-pane", "--pane-id", &f.to_string()]);
        }
        Ok(())
    }

    /// Resume one of the user's OWN chats (not a phone chat) after a mux restart: a pane in his default
    /// workspace, through `run-claude` like a phone chat, but with NO pane record: pc-agent never
    /// adopts, manages or kills it (re-adoption would hand it to the orphan sweep). It is their tab.
    pub fn launch_own(&self, name: &str, launch: &str, argv: &[String], cwd: &Path, env: &[(String, String)], env_remove: &[String])
        -> Result<PaneRecord, String> {
        self.launch_in(OWN_WORKSPACE, name, name, launch, argv, cwd, env, env_remove)
    }

    #[allow(clippy::too_many_arguments)]
    fn launch_in(&self, workspace: &str, name: &str, owner: &str, launch: &str, argv: &[String], cwd: &Path, env: &[(String, String)],
                 env_remove: &[String]) -> Result<PaneRecord, String> {
        if jobs_cwd(&self.home, cwd) {
            return Err("a chat never runs under ~/.claude/jobs".into());
        }
        let generation = match self.generation() {
            Some(g) => g,
            None => {
                let _ = self.ensure_up();
                return Err("the WezTerm mux is not running".into());
            }
        };
        std::fs::create_dir_all(&self.dir).map_err(|e| format!("mux dir: {e}"))?;
        let spec_file = self.spec_path(name, launch);
        let report = spec_file.with_extension("run.json");
        let _ = std::fs::remove_file(&report);
        let spec = LaunchSpec { argv: argv.to_vec(), cwd: cwd.to_path_buf(), env: env.to_vec(), env_remove: env_remove.to_vec(), report: report.clone() };
        write_json(&spec_file, &spec)?;
        let pane = match self.spawn(workspace, &spec_file, cwd) {
            Ok(p) => p,
            Err(e) => {
                let _ = std::fs::remove_file(&spec_file);
                return Err(e);
            }
        };
        let deadline = Instant::now() + REPORT_WAIT;
        let got = loop {
            if let Some(r) = std::fs::read(&report).ok().and_then(|b| serde_json::from_slice::<RunReport>(&b).ok()) {
                break Some(r);
            }
            if Instant::now() >= deadline {
                break None;
            }
            std::thread::sleep(Duration::from_millis(50));
        };
        let _ = std::fs::remove_file(&spec_file); // it holds the env: not kept longer than needed
        // The report must name the pane we spawned: no pane id (run-claude outside a WezTerm pane)
        // or another one = not provably ours.
        let Some(r) = got.filter(|r| r.pane == Some(pane)) else {
            let _ = self.kill_pane(pane, generation);
            return Err("the new pane did not report its Claude in that pane".into());
        };
        let record = PaneRecord {
            name: name.into(),
            owner: owner.into(),
            launch: launch.into(),
            pane,
            mux_pid: generation.pid,
            mux_created: generation.created,
            runner_pid: r.runner_pid,
            claude_pid: r.claude_pid,
            claude_created: self.procs.created(r.claude_pid),
        };
        let _ = std::fs::remove_file(&report);
        Ok(record)
    }

    /// Forget a pane's record (its chat ended).
    pub fn forget(&self, name: &str) {
        let _ = std::fs::remove_file(self.record_path(name));
    }

    /// Forget `name`'s record only while it still names `pane` (a newer launch of the same chat
    /// wrote its own: that one stays).
    pub fn forget_pane(&self, name: &str, pane: u64) {
        if self.record(name).is_some_and(|r| r.pane == pane) {
            self.forget(name);
        }
    }

    /// The record of `name`'s pane (as launched or adopted), if any.
    pub fn record(&self, name: &str) -> Option<PaneRecord> {
        serde_json::from_slice(&std::fs::read(self.record_path(name)).ok()?).ok()
    }

    /// Show on PC for the chat hosted as `name` in `pane`: only when its record names exactly that
    /// pane, bound to the mux run it was launched under ([`Mux::show`]).
    pub fn show_named(&self, name: &str, pane: u64) -> Result<(), String> {
        let r = self.record(name).filter(|r| r.pane == pane).ok_or_else(|| wezpane::refusal(wezpane::TAB_GONE, "the chat's pane is not ours"))?;
        self.show(r.pane, r.generation())
    }

    /// Show the user's OWN chat's pane (a PC chat): the same as a phone chat's ([`Mux::show`]).
    pub fn show_in_place(&self, pane: u64, generation: SockGen) -> Result<(), String> {
        self.show(pane, generation)
    }

    /// Ask the hook in the user's GUI to bring `workspace` up in his window and wait for its answer
    /// ([`SWITCH_WAIT`]). The request is withdrawn when nothing answers.
    fn switch_gui(&self, workspace: &str) -> Result<(), String> {
        let dir = self.gui_requests.get().ok_or("the chat's tab is in another WezTerm workspace")?;
        let body = serde_json::json!({"v": 1, "kind": "workspace", "name": workspace}).to_string();
        let id = super::viewer::write_request(dir, &body).map_err(|e| format!("could not write the WezTerm request: {e}"))?;
        let (request, answer) = (dir.join(format!("{id}.json")), dir.join(format!("{id}.result")));
        let deadline = Instant::now() + SWITCH_WAIT;
        loop {
            if let Ok(text) = std::fs::read_to_string(&answer) {
                let _ = std::fs::remove_file(&answer);
                let v: serde_json::Value = serde_json::from_str(text.trim()).map_err(|_| "WezTerm sent an unreadable answer".to_owned())?;
                if v["ok"] == true {
                    return Ok(());
                }
                let why: String = v["error"].as_str().unwrap_or("failed").chars().filter(|c| !c.is_control()).take(80).collect();
                return Err(format!("WezTerm: {why}"));
            }
            if Instant::now() >= deadline {
                let _ = std::fs::remove_file(&request);
                return Err("the user's WezTerm did not switch to the chat's workspace (is the home hub line in .wezterm.lua?)".into());
            }
            std::thread::sleep(Duration::from_millis(50));
        }
    }

    /// Records of panes that are still ours now: same mux run, pane listed, the Claude we launched
    /// still running (same pid and start time). Records that are not are deleted.
    pub fn adoptable(&self) -> Vec<PaneRecord> {
        let Ok(dir) = std::fs::read_dir(&self.dir) else { return Vec::new() };
        let records: Vec<(PathBuf, PaneRecord)> = dir
            .flatten()
            .map(|e| e.path())
            .filter(|p| p.to_string_lossy().ends_with(".pane.json"))
            .filter_map(|p| Some((p.clone(), serde_json::from_slice::<PaneRecord>(&std::fs::read(&p).ok()?).ok()?)))
            .collect();
        if records.is_empty() {
            return Vec::new();
        }
        let now = self.generation();
        let panes = self.panes().ok();
        let mut out = Vec::new();
        for (path, r) in records {
            let ours = now == Some(r.generation())
                && panes.as_ref().is_some_and(|ps| ps.iter().any(|p| p.pane_id == r.pane))
                && r.claude_created.is_some()
                && self.procs.created(r.claude_pid) == r.claude_created;
            if ours {
                out.push(r);
            } else if panes.is_some() || now.is_none() {
                let _ = std::fs::remove_file(path); // provably not ours any more
            }
        }
        out
    }

    /// Kill `pane` of the mux run `generation` (its `run-claude` Job takes Claude's tree with it).
    /// Refused (nothing run) when the mux restarted or the pane is gone.
    pub fn kill_pane(&self, pane: u64, generation: SockGen) -> Result<(), String> {
        let wez = self.wez_at(generation)?;
        self.listed(&wez, pane)?;
        let id = pane.to_string();
        wez.call_any(&["kill-pane", "--pane-id", &id]).map(|_| ())
    }

    /// The GUI client of the mux: a `wezterm-gui.exe` connected to it (most recently active first).
    pub fn gui_client(&self) -> Option<Client> {
        let (wez, _) = self.wez().ok()?;
        let clients: Vec<Client> = serde_json::from_str(&wez.call_any(&["list-clients", "--format", "json"]).ok()?).ok()?;
        let rows = self.procs.processes();
        let mut guis: Vec<Client> = clients
            .into_iter()
            .filter(|c| c.focused_pane_id.is_some() && rows.iter().any(|p| p.pid == c.pid && p.name.eq_ignore_ascii_case(wezpane::GUI_EXE)))
            .collect();
        guis.sort_by_key(|c| c.idle_time.as_ref().map_or(u128::MAX, |t| t.secs as u128 * 1_000_000_000 + t.nanos as u128));
        guis.into_iter().next()
    }

    /// Show on PC: the GUI is up and attached to the mux.
    pub fn viewer_available(&self) -> bool {
        self.gui_client().is_some()
    }

    /// Show `pane` (of the mux run `generation`) in the user's GUI where it lives: its tab is activated,
    /// and when it is in another workspace than the GUI shows, the hook in his GUI switches his
    /// window there (the cli can't), then the tab is activated once more. Never moved: a phone chat
    /// stays a tab of the one "Phone Chats" window. Only `pane` is ever activated; the GUI's focused
    /// pane is only read.
    pub fn show(&self, pane: u64, generation: SockGen) -> Result<(), String> {
        let wez = self.wez_at(generation)?;
        let panes = wez.list()?;
        let mine = panes.iter().find(|p| p.pane_id == pane).ok_or_else(|| wezpane::refusal(wezpane::TAB_GONE, "the chat's pane is gone"))?;
        let gui = self.gui_client().ok_or("the WezTerm window is not open")?;
        let focused = gui.focused_pane_id.and_then(|f| panes.iter().find(|p| p.pane_id == f)).ok_or("the WezTerm window shows no pane")?;
        let id = pane.to_string();
        wez.call_any(&["activate-pane", "--pane-id", &id])?;
        if mine.workspace != focused.workspace {
            self.switch_gui(&mine.workspace)?;
            // The first activation may have reached his GUI before the switch.
            wez.call_any(&["activate-pane", "--pane-id", &id])?;
        }
        Ok(())
    }

    /// A bound pane for the pty mux backend.
    pub fn pane_io(self: &Arc<Self>, record: &PaneRecord) -> Arc<MuxPane> {
        Arc::new(MuxPane { mux: self.clone(), record: record.clone(), checked: Mutex::new(None) })
    }
}

/// The manager's watch on the mux run (`Manager::mux_watch`): the run last seen, and the chats
/// that were live under an earlier run (id, since), each resumed once when it is stopped and a
/// mux runs again.
#[derive(Default)]
pub struct Watch {
    pub generation: Option<SockGen>,
    /// Sessions live in the mux at the last check (id, launch id).
    pub live: Vec<(String, String)>,
    /// (id, since, the launch id it had under the lost run).
    pub pending: Vec<(String, f64, String)>,
    /// the user's own chats across mux restarts.
    pub own: OwnWatch,
}

/// A pending resume is given up after this long (the chat never came back to `stopped`).
pub const RESUME_WAIT_S: f64 = 120.0;

/// the user's own chats across a mux restart ([`Mux::own_resumes`]).
#[derive(Default)]
pub struct OwnWatch {
    /// The mux run seen at the last check, and when.
    generation: Option<SockGen>,
    seen_at: f64,
    /// Live hook records of their chats in that run at the last check.
    live: Vec<HookRecord>,
    /// Chats the run lost, waiting for a mux and for their Claude to be gone: (record, since).
    pending: Vec<(HookRecord, f64)>,
    /// Session ids already tried: never a second attempt.
    pub done: std::collections::HashSet<String>,
}

impl OwnWatch {
    /// Lost chats wait for a mux to run again.
    pub fn waiting(&self) -> bool {
        !self.pending.is_empty()
    }
}

/// A lost chat of the user's waits this long at most for a mux (and for its Claude to be gone).
pub const OWN_RESUME_WAIT_S: f64 = 600.0;
/// The snapshot of live chats is only trusted when the check before the restart is this recent.
pub const OWN_SNAPSHOT_MAX_AGE_S: f64 = 30.0;

fn short(sid: &str) -> &str {
    sid.get(..8).unwrap_or(sid)
}

fn write_json<T: Serialize>(path: &Path, value: &T) -> Result<(), String> {
    let dir = path.parent().ok_or("no dir")?;
    let mut tmp = tempfile::NamedTempFile::new_in(dir).map_err(|e| format!("{}: {e}", path.display()))?;
    std::io::Write::write_all(&mut tmp, &serde_json::to_vec(value).map_err(|e| e.to_string())?).map_err(|e| e.to_string())?;
    tmp.persist(path).map_err(|e| format!("{}: {}", path.display(), e.error))?;
    Ok(())
}

/// How long a generation check holds for screen reads (writes and kills always check afresh).
const GEN_FRESH: Duration = Duration::from_secs(2);

/// One launched pane as the pty backend sees it ([`super::pty::PaneIo`]).
pub struct MuxPane {
    mux: Arc<Mux>,
    pub record: PaneRecord,
    checked: Mutex<Option<Instant>>,
}

impl MuxPane {
    fn wez(&self, fresh: bool) -> Result<Wez<'_>, String> {
        let mut checked = self.checked.lock().unwrap_or_else(|e| e.into_inner());
        if !fresh && checked.is_some_and(|t| t.elapsed() < GEN_FRESH) {
            let sock = self.mux.socket().ok_or("the WezTerm mux is not running")?;
            return Ok(Wez::at(&*self.mux.cli, sock));
        }
        let wez = self.mux.wez_at(self.record.generation())?;
        *checked = Some(Instant::now());
        Ok(wez)
    }
}

impl super::pty::PaneIo for MuxPane {
    fn read(&self) -> Result<String, String> {
        let wez = self.wez(false)?;
        Ok(wez.get_text_styled(self.record.pane, 1000)?.join("\n"))
    }
    fn send(&self, bytes: &[u8]) -> Result<(), String> {
        self.wez(true)?.send_raw(self.record.pane, bytes)
    }
    fn kill(&self) -> Result<(), String> {
        match self.mux.kill_pane(self.record.pane, self.record.generation()) {
            Ok(()) => {}
            // Refused (the mux restarted, the pane is gone) and the Claude we launched no longer
            // runs: nothing of ours is left to kill (run-claude exits with Claude, and its pane
            // with it). Ok, so the host forgets it and a resume can take the name again.
            Err(_) if !self.alive() => {}
            Err(e) => return Err(e),
        }
        self.mux.forget_pane(&self.record.name, self.record.pane);
        Ok(())
    }
    fn alive(&self) -> bool {
        self.record.claude_created.is_some() && self.mux.procs.created(self.record.claude_pid) == self.record.claude_created
    }
    fn size(&self) -> Option<(u16, u16)> {
        let wez = self.wez(false).ok()?;
        let p = self.mux.listed(&wez, self.record.pane).ok()?;
        (p.size.cols > 0 && p.size.rows > 0).then(|| (p.size.cols.min(1000) as u16, p.size.rows.min(1000) as u16))
    }
    fn pane(&self) -> u64 {
        self.record.pane
    }
    fn pid(&self) -> u32 {
        self.record.claude_pid
    }
}

// ------------------------------------------------------------------ run-claude

/// Env Claude must not inherit from the (possibly stale) mux or a Claude session.
pub fn scrubbed(key: &str) -> bool {
    let k = key.to_ascii_uppercase();
    k.starts_with("CLAUDECODE") || k.starts_with("CLAUDE_CODE_") || k == "CLAUDE_CONFIG_DIR"
}

/// `pc-agent.exe run-claude <spec.json>`: the exit code.
pub fn run_claude(args: &[String]) -> i32 {
    let Some(spec) = args.first() else {
        return 2;
    };
    let spec: LaunchSpec = match std::fs::read(spec).map_err(|e| e.to_string()).and_then(|b| serde_json::from_slice(&b).map_err(|e| e.to_string())) {
        Ok(s) => s,
        Err(e) => {
            eprintln!("run-claude: {e}");
            return 2;
        }
    };
    #[cfg(windows)]
    {
        win::run(&spec)
    }
    #[cfg(not(windows))]
    {
        let _ = spec;
        eprintln!("run-claude: Windows only");
        2
    }
}

#[cfg(windows)]
mod win {
    use super::*;
    use std::os::windows::io::{AsRawHandle, FromRawHandle, OwnedHandle};
    use windows::Win32::Foundation::{HANDLE, WAIT_OBJECT_0};
    use windows::Win32::System::Console::{ATTACH_PARENT_PROCESS, AttachConsole};
    use windows::Win32::System::JobObjects::*;
    use windows::Win32::System::Threading::{GetCurrentProcess, OpenProcess, PROCESS_SYNCHRONIZE, WaitForSingleObject};
    use windows::core::PCWSTR;

    fn job() -> Result<OwnedHandle, String> {
        let mut limits = JOBOBJECT_EXTENDED_LIMIT_INFORMATION::default();
        limits.BasicLimitInformation.LimitFlags = JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE;
        // SAFETY: plain Win32 calls on handles we own.
        unsafe {
            let job = CreateJobObjectW(None, PCWSTR::null()).map_err(|e| format!("job: {e}"))?;
            let owned = OwnedHandle::from_raw_handle(job.0);
            SetInformationJobObject(job, JobObjectExtendedLimitInformation, (&raw const limits).cast(), std::mem::size_of_val(&limits) as u32)
                .map_err(|e| format!("job limits: {e}"))?;
            AssignProcessToJobObject(job, GetCurrentProcess()).map_err(|e| format!("job assign: {e}"))?;
            Ok(owned)
        }
    }

    pub(super) fn run(spec: &LaunchSpec) -> i32 {
        // A GUI-subsystem exe has no console of its own: take the pane's (cmd's).
        // SAFETY: plain Win32 call.
        let _ = unsafe { AttachConsole(ATTACH_PARENT_PROCESS) };
        let me = std::process::id();
        let procs = super::super::pidfile::SystemProcs;
        let parent = procs.processes().into_iter().find(|p| p.pid == me).map(|p| p.ppid);
        // SAFETY: plain Win32 call; the handle is owned below.
        let parent = parent.and_then(|pp| unsafe { OpenProcess(PROCESS_SYNCHRONIZE, false, pp) }.ok()).map(|h| unsafe { OwnedHandle::from_raw_handle(h.0) });
        let _job = match job() {
            Ok(j) => j,
            Err(e) => {
                eprintln!("run-claude: {e}");
                return 3;
            }
        };
        let Some((program, rest)) = spec.argv.split_first() else { return 2 };
        // Outside a WezTerm pane (no pane id to report) Claude is never started: pc-agent could
        // not prove the pane is ours, and would kill it anyway.
        let Some(pane) = std::env::var("WEZTERM_PANE").ok().and_then(|p| p.trim().parse::<u64>().ok()) else {
            eprintln!("run-claude: not in a WezTerm pane (WEZTERM_PANE missing)");
            return 5;
        };
        let mut cmd = std::process::Command::new(program);
        cmd.args(rest).current_dir(&spec.cwd);
        for (k, _) in std::env::vars_os() {
            let k = k.to_string_lossy().into_owned();
            if scrubbed(&k) || spec.env_remove.iter().any(|r| r.eq_ignore_ascii_case(&k)) {
                cmd.env_remove(&k);
            }
        }
        for (k, v) in &spec.env {
            cmd.env(k, v);
        }
        let open = |name: &str, write: bool| std::fs::OpenOptions::new().read(true).write(write || name == "CONIN$").open(name).ok();
        if let (Some(i), Some(o), Some(e)) = (open("CONIN$", false), open("CONOUT$", true), open("CONOUT$", true)) {
            cmd.stdin(i).stdout(o).stderr(e);
        }
        let mut child = match cmd.spawn() {
            Ok(c) => c,
            Err(e) => {
                eprintln!("run-claude: {program}: {e}");
                return 4;
            }
        };
        let report = RunReport { runner_pid: me, claude_pid: child.id(), pane: Some(pane) };
        if let Err(e) = write_json(&spec.report, &report) {
            eprintln!("run-claude: report: {e}");
        }
        loop {
            match child.try_wait() {
                Ok(Some(status)) => return status.code().unwrap_or(1),
                Ok(None) => {}
                Err(_) => return 1,
            }
            // The pane's console owner is gone (pane killed): leave, the Job takes Claude down.
            if let Some(p) = &parent {
                // SAFETY: waiting on a handle we own, no timeout.
                if unsafe { WaitForSingleObject(HANDLE(p.as_raw_handle()), 0) } == WAIT_OBJECT_0 {
                    return 1;
                }
            }
            std::thread::sleep(Duration::from_millis(200));
        }
    }
}

#[cfg(test)]
pub(crate) mod tests {
    use super::super::pidfile::ProcInfo;
    use super::super::pty::PaneIo;
    use super::*;
    use std::sync::atomic::{AtomicU64, Ordering};

    /// A mux on `sock`: panes, clients, and every call it got.
    #[derive(Default)]
    pub(crate) struct FakeMux {
        pub panes: Mutex<Vec<Pane>>,
        pub clients: Mutex<String>,
        pub calls: Mutex<Vec<Vec<String>>>,
        pub next: AtomicU64,
    }

    impl CliRunner for FakeMux {
        fn run(&self, _socket: &Path, args: &[&str]) -> Result<String, String> {
            wezpane::check_args(args)?;
            self.calls.lock().unwrap().push(args.iter().map(|s| s.to_string()).collect());
            match args[2] {
                "list" => Ok(serde_json::to_string(&self.panes.lock().unwrap().iter().map(|p| serde_json::json!({
                    "pane_id": p.pane_id, "window_id": p.window_id, "tab_id": p.tab_id, "workspace": p.workspace,
                    "size": {"rows": 30, "cols": 100}})).collect::<Vec<_>>()).unwrap()),
                "list-clients" => Ok(self.clients.lock().unwrap().clone()),
                "spawn" => {
                    let id = 500 + self.next.fetch_add(1, Ordering::SeqCst);
                    self.panes.lock().unwrap().push(Pane { pane_id: id, window_id: 90, workspace: WORKSPACE.into(), ..Default::default() });
                    Ok(format!("{id}\n"))
                }
                "kill-pane" | "move-pane-to-new-tab" | "activate-pane" => Ok(String::new()),
                "get-text" => Ok("hello\n".into()),
                v => Err(format!("unexpected verb {v}")),
            }
        }
        fn run_input(&self, socket: &Path, args: &[&str], _input: &[u8]) -> Result<String, String> {
            self.run(socket, args)
        }
    }

    pub(crate) struct Procs(pub Mutex<Vec<(ProcInfo, u64)>>);
    impl ProcTable for Procs {
        fn processes(&self) -> Vec<ProcInfo> {
            self.0.lock().unwrap().iter().map(|(p, _)| p.clone()).collect()
        }
        fn created(&self, pid: u32) -> Option<u64> {
            self.0.lock().unwrap().iter().find(|(p, _)| p.pid == pid).map(|(_, c)| *c)
        }
    }
    fn row(pid: u32, name: &str, created: u64) -> (ProcInfo, u64) {
        (ProcInfo { pid, ppid: 0, name: name.into() }, created)
    }

    #[derive(Default)]
    struct Tasks(Mutex<Vec<String>>);
    impl TaskRunner for Tasks {
        fn run_task(&self, name: &str) -> Result<(), String> {
            self.0.lock().unwrap().push(name.into());
            Ok(())
        }
    }

    struct Fx {
        _dir: tempfile::TempDir,
        cli: Arc<FakeMux>,
        procs: Arc<Procs>,
        tasks: Arc<Tasks>,
        mux: Arc<Mux>,
    }

    fn fx(mux_up: bool) -> Fx {
        let dir = tempfile::tempdir().unwrap();
        let home = dir.path().to_path_buf();
        std::fs::create_dir_all(wezpane::wez_dir(&home)).unwrap();
        if mux_up {
            std::fs::write(wezpane::wez_dir(&home).join("sock"), b"").unwrap();
        }
        let cli = Arc::new(FakeMux::default());
        let mut rows = vec![row(7, "wezterm-gui.exe", 1)];
        if mux_up {
            rows.push(row(9, wezpane::MUX_EXE, 5));
        }
        let procs = Arc::new(Procs(Mutex::new(rows)));
        let tasks = Arc::new(Tasks::default());
        let mux = Mux::new(cli.clone(), home.clone(), procs.clone(), tasks.clone(), home.join("mux"), PathBuf::from("C:\\x\\pc-agent.exe"), Arc::new(|_: &str| {}));
        Fx { _dir: dir, cli, procs, tasks, mux }
    }

    fn verbs(cli: &FakeMux) -> Vec<String> {
        cli.calls.lock().unwrap().iter().map(|c| c[2].clone()).collect()
    }

    /// A pane whose run-claude reports at once (the fake writes the report when it sees the spawn).
    fn launch_reporting(f: &Fx, name: &str) -> Result<PaneRecord, String> {
        launch_reporting_pane(f, name, Some(500))
    }

    fn launch_reporting_pane(f: &Fx, name: &str, reported: Option<u64>) -> Result<PaneRecord, String> {
        let report_dir = f.mux.dir.clone();
        let procs = f.procs.clone();
        let stop = Arc::new(std::sync::atomic::AtomicBool::new(false));
        let s2 = stop.clone();
        let name2 = name.to_string();
        let t = std::thread::spawn(move || {
            while !s2.load(Ordering::SeqCst) {
                if let Ok(rd) = std::fs::read_dir(&report_dir) {
                    for e in rd.flatten() {
                        let p = e.path();
                        let s = p.to_string_lossy().into_owned();
                        if s.contains(&name2) && s.ends_with(".json") && !s.ends_with(".run.json") && !s.ends_with(".pane.json") {
                            let spec: LaunchSpec = serde_json::from_slice(&std::fs::read(&p).unwrap_or_default()).unwrap_or_default();
                            if !spec.report.as_os_str().is_empty() && !spec.report.exists() {
                                procs.0.lock().unwrap().push(row(4242, "claude.exe", 77));
                                let _ = write_json(&spec.report, &RunReport { runner_pid: 4241, claude_pid: 4242, pane: reported });
                            }
                        }
                    }
                }
                std::thread::sleep(Duration::from_millis(10));
            }
        });
        let r = f.mux.launch(name, "owner-1", "abc", &["claude.exe".into()], Path::new("C:\\work"), &[], &[]);
        stop.store(true, Ordering::SeqCst);
        t.join().unwrap();
        r
    }

    #[test]
    fn a_launch_spawns_exactly_one_pane_in_the_background_workspace_and_records_it() {
        assert_ne!(WORKSPACE, crate::cbox::viewer::WORKSPACE, "the background workspace must not be the one the user's GUI shows chats in");
        let f = fx(true);
        let r = launch_reporting(&f, "cb-11111111").unwrap();
        let spawns: Vec<Vec<String>> = f.cli.calls.lock().unwrap().iter().filter(|c| c[2] == "spawn").cloned().collect();
        assert_eq!(spawns.len(), 1);
        let s = &spawns[0];
        assert_eq!(&s[..2], &["cli", "--no-auto-start"]);
        assert!(s.windows(2).any(|w| w == ["--workspace", WORKSPACE]) && s.contains(&"run-claude".to_string()), "{s:?}");
        assert_eq!((r.pane, r.claude_pid, r.claude_created, r.mux_pid), (500, 4242, Some(77), 9));
        // Re-adoption sees it while the same mux runs and the same Claude lives.
        assert_eq!(f.mux.adoptable(), vec![r.clone()]);
        // A mux restart (new server process): never ours again, and the record goes.
        f.procs.0.lock().unwrap().retain(|(p, _)| p.pid != 9);
        f.procs.0.lock().unwrap().push(row(10, wezpane::MUX_EXE, 6));
        assert!(f.mux.adoptable().is_empty());
        assert!(f.mux.adoptable().is_empty(), "record removed");
    }

    // A report without a pane id (run-claude outside a pane) or naming another pane proves nothing:
    // the launch fails, the spawned pane is killed, no record is kept.
    #[test]
    fn a_report_without_our_pane_id_is_refused_and_the_pane_killed() {
        for reported in [None, Some(777)] {
            let f = fx(true);
            let err = launch_reporting_pane(&f, "cb-66666666", reported).unwrap_err();
            assert!(err.contains("did not report"), "{err}");
            let kills: Vec<Vec<String>> = f.cli.calls.lock().unwrap().iter().filter(|c| c[2] == "kill-pane").cloned().collect();
            assert_eq!(kills.len(), 1, "{reported:?}");
            assert_eq!(kills[0][2..], ["kill-pane", "--pane-id", "500"]);
            assert!(f.mux.record("cb-66666666").is_none());
        }
    }

    #[test]
    fn a_cwd_under_claude_jobs_is_refused_before_anything_runs() {
        let f = fx(true);
        let home = f.mux.home.clone();
        let err = f.mux.launch("cb-2", "o", "l", &["claude".into()], &home.join(".claude").join("jobs").join("x"), &[], &[]).unwrap_err();
        assert!(err.contains("jobs"), "{err}");
        assert!(f.cli.calls.lock().unwrap().is_empty(), "nothing ran for a jobs cwd");
    }

    #[test]
    fn mux_down_only_ever_runs_the_scheduled_task_and_rate_limits_it() {
        let f = fx(false);
        assert!(f.mux.launch("cb-3", "o", "l", &["claude".into()], Path::new("C:\\work"), &[], &[]).is_err());
        assert!(f.mux.ensure_up().is_err(), "second ask within the minute is refused");
        assert_eq!(*f.tasks.0.lock().unwrap(), vec![MUX_TASK.to_string()]);
        assert!(f.cli.calls.lock().unwrap().is_empty(), "no wezterm call at all while the mux is down");
    }

    #[test]
    fn writes_and_kills_are_refused_after_a_mux_restart() {
        let f = fx(true);
        let r = launch_reporting(&f, "cb-44444444").unwrap();
        let io = f.mux.pane_io(&r);
        assert!(io.alive());
        f.procs.0.lock().unwrap().retain(|(p, _)| p.pid != 9);
        f.procs.0.lock().unwrap().push(row(10, wezpane::MUX_EXE, 6));
        let before = f.cli.calls.lock().unwrap().len();
        assert!(io.send(b"x").is_err());
        assert!(io.kill().is_err());
        assert!(f.mux.show(r.pane, r.generation()).is_err());
        let after: Vec<String> = verbs(&f.cli)[before..].to_vec();
        assert!(after.iter().all(|v| v == "list" || v == "list-clients"), "only reads ran: {after:?}");
    }

    /// The hook in the user's GUI, answering every request dropped into `dir` with `answer` until stopped.
    /// Returns the request bodies it saw.
    pub(crate) fn gui_hook(dir: PathBuf, answer: &'static str) -> (Arc<std::sync::atomic::AtomicBool>, std::thread::JoinHandle<Vec<String>>) {
        let stop = Arc::new(std::sync::atomic::AtomicBool::new(false));
        let s2 = stop.clone();
        let t = std::thread::spawn(move || {
            let mut seen = Vec::new();
            while !s2.load(Ordering::SeqCst) {
                for e in std::fs::read_dir(&dir).into_iter().flatten().flatten() {
                    let p = e.path();
                    let s = p.to_string_lossy().into_owned();
                    if let Some(stem) = s.strip_suffix(".json") {
                        if let Ok(body) = std::fs::read_to_string(&p) {
                            let _ = std::fs::remove_file(&p);
                            seen.push(body);
                            std::fs::write(format!("{stem}.result"), answer).unwrap();
                        }
                    }
                }
                std::thread::sleep(Duration::from_millis(10));
            }
            seen
        });
        (stop, t)
    }

    #[test]
    fn show_activates_the_chat_where_it_is_and_has_the_gui_switch_to_its_workspace() {
        let f = fx(true);
        let r = launch_reporting(&f, "cb-55555555").unwrap();
        let requests = f.mux.dir.parent().unwrap().join("wez-requests");
        // the user's pane 162 in window 3 (workspace default) has the GUI's focus.
        f.cli.panes.lock().unwrap().push(Pane { pane_id: 162, window_id: 3, workspace: "default".into(), ..Default::default() });
        *f.cli.clients.lock().unwrap() = r#"[{"pid": 1234, "workspace": "default", "focused_pane_id": 162},
            {"pid": 7, "workspace": "default", "focused_pane_id": 162, "idle_time": {"secs": 1, "nanos": 0}}]"#.into();
        // No hook to ask: refused after the activation, nothing moved.
        f.cli.calls.lock().unwrap().clear();
        assert!(f.mux.show(r.pane, r.generation()).unwrap_err().contains("another WezTerm workspace"));
        f.mux.set_gui_requests(requests.clone());
        let (stop, hook) = gui_hook(requests.clone(), r#"{"ok":true,"switched":true}"#);
        f.cli.calls.lock().unwrap().clear();
        f.mux.show(r.pane, r.generation()).unwrap();
        stop.store(true, Ordering::SeqCst);
        let seen = hook.join().unwrap();
        assert_eq!(seen.len(), 1, "one switch request");
        let req: serde_json::Value = serde_json::from_str(&seen[0]).unwrap();
        assert_eq!(req, serde_json::json!({"v": 1, "kind": "workspace", "name": WORKSPACE}));
        let writes: Vec<Vec<String>> = f.cli.calls.lock().unwrap().iter().filter(|c| !c[2].starts_with("list")).cloned().collect();
        assert_eq!(writes.iter().map(|c| c[2..].to_vec()).collect::<Vec<_>>(),
                   vec![vec!["activate-pane", "--pane-id", "500"]; 2], "activated (again after the switch), never moved");
        // The GUI already shows its workspace: only activated, the hook not asked.
        *f.cli.clients.lock().unwrap() = r#"[{"pid": 7, "workspace": "Phone Chats", "focused_pane_id": 500}]"#.into();
        f.cli.calls.lock().unwrap().clear();
        f.mux.show(r.pane, r.generation()).unwrap();
        let writes: Vec<String> = verbs(&f.cli).into_iter().filter(|v| !v.starts_with("list")).collect();
        assert_eq!(writes, ["activate-pane"]);
        assert!(requests.read_dir().unwrap().next().is_none(), "no request left");
        // The hook refuses: its reason comes back.
        *f.cli.clients.lock().unwrap() = r#"[{"pid": 7, "workspace": "default", "focused_pane_id": 162}]"#.into();
        let (stop, hook) = gui_hook(requests.clone(), r#"{"ok":false,"error":"no such workspace"}"#);
        let err = f.mux.show(r.pane, r.generation()).unwrap_err();
        stop.store(true, Ordering::SeqCst);
        hook.join().unwrap();
        assert_eq!(err, "WezTerm: no such workspace");
        // A gone pane: nothing but reads.
        f.cli.calls.lock().unwrap().clear();
        assert!(f.mux.show(999, r.generation()).is_err());
        assert!(verbs(&f.cli).iter().all(|v| v.starts_with("list")));
    }

    #[test]
    fn a_second_chat_is_a_new_tab_in_the_workspace_window_and_iko_keeps_his_tab() {
        let f = fx(true);
        let first = launch_reporting(&f, "cb-77777777").unwrap();
        let spawns: Vec<Vec<String>> = f.cli.calls.lock().unwrap().iter().filter(|c| c[2] == "spawn").cloned().collect();
        assert!(spawns[0].windows(3).any(|w| w == ["--new-window", "--workspace", WORKSPACE]), "first: a new window {:?}", spawns[0]);
        // the user is looking at the Phone Chats window (pane 500 focused).
        *f.cli.clients.lock().unwrap() = r#"[{"pid": 7, "workspace": "Phone Chats", "focused_pane_id": 500}]"#.into();
        f.cli.calls.lock().unwrap().clear();
        let second = launch_reporting_pane(&f, "cb-88888888", Some(501)).unwrap();
        assert_eq!((first.pane, second.pane), (500, 501));
        let calls: Vec<Vec<String>> = f.cli.calls.lock().unwrap().iter().filter(|c| !c[2].starts_with("list")).cloned().collect();
        assert_eq!(calls[0][2..5], ["spawn", "--window-id", "90"], "a tab in window 90: {:?}", calls[0]);
        assert!(!calls[0].contains(&"--new-window".to_string()));
        assert_eq!(calls[1][2..], ["activate-pane", "--pane-id", "500"], "his tab back in front");
        assert_eq!(calls.len(), 2, "{calls:?}");
        // the user is elsewhere: the spawn touches nothing else.
        *f.cli.clients.lock().unwrap() = r#"[{"pid": 7, "workspace": "default", "focused_pane_id": 162}]"#.into();
        f.cli.calls.lock().unwrap().clear();
        launch_reporting_pane(&f, "cb-99999999", Some(502)).unwrap();
        let writes: Vec<String> = verbs(&f.cli).into_iter().filter(|v| !v.starts_with("list")).collect();
        assert_eq!(writes, ["spawn"]);
    }

    /// Live (run explicitly): one pane in the test workspace through the REAL argv path, with
    /// `HOME_HUB_LIVE_EXE` = a copy of pc-agent.exe and `HOME_HUB_LIVE_DIR` = a temp dir. The pane is
    /// left running; its record is printed and written to `<dir>/live.pane.txt` for the checks.
    #[test]
    #[ignore]
    fn live_launch_one_pane() {
        let exe = PathBuf::from(std::env::var("HOME_HUB_LIVE_EXE").expect("HOME_HUB_LIVE_EXE"));
        let dir = PathBuf::from(std::env::var("HOME_HUB_LIVE_DIR").expect("HOME_HUB_LIVE_DIR"));
        let home = PathBuf::from(std::env::var("USERPROFILE").unwrap());
        let cwd = std::env::temp_dir().join("home-hub-c-cwd");
        std::fs::create_dir_all(&cwd).unwrap();
        let tasks = Arc::new(Tasks::default()); // never the real schtasks
        let mut mux = Mux::new(Arc::new(wezpane::RealCli::default()), home, Arc::new(super::super::pidfile::SystemProcs), tasks.clone(),
                               dir.clone(), exe, Arc::new(|s: &str| eprintln!("{s}")));
        Arc::get_mut(&mut mux).unwrap().workspace = "home-hub-test".into();
        let argv: Vec<String> = ["C:\\Users\\User\\.local\\bin\\claude.exe", "--model", "sonnet"].iter().map(|s| s.to_string()).collect();
        let r = mux.launch("cb-live0001", "live-owner", "live-launch", &argv, &cwd, &[("HOME_HUB_LIVE".into(), "1".into())], &[]);
        println!("LIVE {r:?}");
        std::fs::write(dir.join("live.pane.txt"), format!("{r:?}")).unwrap();
        assert!(tasks.0.lock().unwrap().is_empty());
        r.unwrap();
    }

    #[test]
    fn the_env_scrub_covers_nested_claude_sessions() {
        for k in ["CLAUDECODE", "CLAUDE_CODE_CHILD_SESSION", "claude_code_entrypoint", "CLAUDE_CONFIG_DIR"] {
            assert!(scrubbed(k), "{k}");
        }
        assert!(!scrubbed("PATH") && !scrubbed("CLAUDE_HOME"));
    }
}
