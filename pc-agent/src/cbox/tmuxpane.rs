//! the user's tmux (pc-arch, Linux) as the PC side of computer chats: which tmux pane a Claude chat runs
//! in, and the few things pc-agent may do to that pane (design `the Linux design notes` §3, §6).
//!
//! Every call is `tmux -N -S <socket> <verb> ...` through [`TmuxCli`] (faked in tests): `-N` never
//! starts a server, `-S` names the server's socket, so no call can reach another server or create
//! one. Only the verbs in [`ALLOWED_VERBS`] run, `send-keys` only as `Escape` or one literal digit
//! ([`check_argv`]), and no argument may end in `;` (tmux would read it as a command separator).
//! User text never goes in argv.
//!
//! A chat maps to a pane only by its process chain: claude -> ... -> the pane's `pane_pid`, whose
//! parent is the tmux server ([`chain_bind`]); never by title or screen. [`Tmux::check`] re-checks the
//! whole binding (same Claude, same server process, same pane process, the chain, not in copy mode,
//! not synchronized, input on) right before every key, and [`TmuxTransport`] presses one key per
//! check. Nothing here reads the screen (v1).
#![allow(dead_code)] // wired into computer.rs / laptop.rs / viewer.rs in waves 2-4

use std::path::{Path, PathBuf};
use std::sync::Arc;
use std::time::{Duration, Instant};

use super::pidfile::{ProcTable, by_pid};
use super::wezpane::{Key, NOT_UNREACHABLE, PaneRef, REFUSED_PREFIX, TAB_CHANGED, TAB_GONE, Target, Transport, TxError, refusal, surely_unsent};

/// The only tmux verbs ever run. `kill-pane` only as `-t %N` ([`Tmux::close_pane`]: End chat from the
/// phone). Never another `kill-*`, `new-session`, `set-option`, `run-shell`, `source-file`,
/// `respawn-*`, nor `new-window` (Show on PC opens a kitty tab; tmux may expand formats in `-n`) (S8
/// adds `capture-pane`, `load-buffer`, `paste-buffer`, `delete-buffer`).
pub const ALLOWED_VERBS: [&str; 8] =
    ["display-message", "list-panes", "list-clients", "send-keys", "select-window", "select-pane", "switch-client", "kill-pane"];
/// A tmux call that takes longer than this is killed.
pub const TMUX_TIMEOUT: Duration = Duration::from_secs(3);
/// Parent hops walked up from a chat's Claude to its pane's process.
pub const CHAIN_HOPS: usize = 8;

/// [`refusal`] codes of the pane's own state (the user is using it on the PC).
pub const PC_SCROLLING: &str = "pc_scrolling";
pub const PC_SYNCHRONIZED: &str = "pc_synchronized";
pub const PC_INPUT_OFF: &str = "pc_input_off";
/// [`refusal`] code: what v1 does not do in tmux (typing text).
pub const TMUX_NO_TYPING: &str = "pc_command";

const PANE_FORMAT: &str = "#{pane_id}\t#{pane_pid}\t#{window_id}\t#{pane_dead}\t#{pane_in_mode}\t#{pane_synchronized}\t#{pane_input_off}\t#{pane_width}\t#{session_name}";
const CLIENT_FORMAT: &str = "#{client_activity}\t#{client_pid}\t#{client_name}\t#{client_session}";

// ------------------------------------------------------------------ runner

/// Runs `tmux -N -S <socket> <args>`; Ok(stdout) on exit 0. `input` goes to stdin, never argv. An Err
/// starting with [`REFUSED_PREFIX`] = nothing ran.
pub trait TmuxCli: Send + Sync {
    fn run(&self, socket: &Path, args: &[&str], input: Option<&[u8]>, deadline: Instant) -> Result<String, String>;
}

/// The full argv for one call (`-N -S <socket> <args>`), checked by [`check_argv`].
pub fn argv(socket: &Path, args: &[&str]) -> Result<Vec<String>, String> {
    let sock = socket.to_str().ok_or_else(|| format!("{REFUSED_PREFIX}tmux: socket path is not UTF-8"))?;
    let full: Vec<String> = ["-N", "-S", sock].into_iter().chain(args.iter().copied()).map(str::to_owned).collect();
    check_argv(&full)?;
    Ok(full)
}

fn pane_arg(s: &str) -> bool {
    s.strip_prefix('%').is_some_and(|n| !n.is_empty() && n.bytes().all(|b| b.is_ascii_digit()))
}

/// A full tmux argv: `-N -S <absolute socket> <allowed verb> ...`; `send-keys` only as
/// `-t %N Escape` or `-t %N -l <1-9>`; `display-message` only with `-p`; no argument ending in `;`.
pub fn check_argv(full: &[String]) -> Result<(), String> {
    let no = |why: String| Err(format!("{REFUSED_PREFIX}tmux: {why}"));
    if full.first().map(String::as_str) != Some("-N") || full.get(1).map(String::as_str) != Some("-S") {
        return no("a call without -N -S".into());
    }
    if !full.get(2).is_some_and(|s| Path::new(s).is_absolute()) {
        return no("a call without an absolute socket path".into());
    }
    if let Some(bad) = full.iter().find(|a| a.ends_with(';')) {
        return no(format!("argument {bad:?} would end the tmux command"));
    }
    let verb = full.get(3).map(String::as_str);
    let rest: Vec<&str> = full.iter().skip(4).map(String::as_str).collect();
    match verb {
        Some("send-keys") => match rest[..] {
            ["-t", p, "Escape"] if pane_arg(p) => Ok(()),
            ["-t", p, "-l", d] if pane_arg(p) && d.len() == 1 && (b'1'..=b'9').contains(&d.as_bytes()[0]) => Ok(()),
            _ => no(format!("send-keys {rest:?} is not Escape or one digit")),
        },
        // `-a` would kill every other pane, and no `-t` the current one.
        Some("kill-pane") if !matches!(rest[..], ["-t", p] if pane_arg(p)) => no(format!("kill-pane {rest:?} is not one pane id")),
        Some("display-message") if !rest.contains(&"-p") => no("display-message without -p".into()),
        Some(v) if ALLOWED_VERBS.contains(&v) => Ok(()),
        other => no(format!("verb {other:?} is not allowed")),
    }
}

/// Spawns the `tmux` binary; kills it at the deadline.
pub struct RealTmux;

impl TmuxCli for RealTmux {
    fn run(&self, socket: &Path, args: &[&str], input: Option<&[u8]>, deadline: Instant) -> Result<String, String> {
        use std::io::{Read, Write};
        use std::process::{Command, Stdio};
        let full = argv(socket, args)?;
        if Instant::now() >= deadline {
            return Err(format!("{REFUSED_PREFIX}tmux: deadline already passed"));
        }
        let mut child = Command::new("tmux")
            .args(&full)
            .env_remove("TMUX")
            .env_remove("TMUX_PANE")
            .stdin(if input.is_some() { Stdio::piped() } else { Stdio::null() })
            .stdout(Stdio::piped())
            .stderr(Stdio::piped())
            .spawn()
            .map_err(|e| format!("{REFUSED_PREFIX}tmux: {e}"))?;
        if let (Some(data), Some(mut stdin)) = (input, child.stdin.take()) {
            let data = data.to_vec();
            std::thread::spawn(move || {
                let _ = stdin.write_all(&data);
            });
        }
        let pipe = |r: Option<Box<dyn Read + Send>>| {
            let (tx, rx) = std::sync::mpsc::channel();
            if let Some(mut r) = r {
                std::thread::spawn(move || {
                    let mut buf = Vec::new();
                    let _ = r.read_to_end(&mut buf);
                    let _ = tx.send(buf);
                });
            }
            rx
        };
        let out = pipe(child.stdout.take().map(|s| Box::new(s) as Box<dyn Read + Send>));
        let err = pipe(child.stderr.take().map(|s| Box::new(s) as Box<dyn Read + Send>));
        let status = loop {
            match child.try_wait() {
                Ok(Some(st)) => break st,
                Ok(None) if Instant::now() < deadline => std::thread::sleep(Duration::from_millis(5)),
                other => {
                    let _ = child.kill();
                    std::thread::spawn(move || child.wait());
                    return Err(format!("tmux: {} (killed)", if other.is_err() { "wait failed" } else { "timed out" }));
                }
            }
        };
        let grace = Duration::from_millis(200).max(deadline.saturating_duration_since(Instant::now()));
        if status.success() {
            let out = out.recv_timeout(grace).map_err(|_| "tmux: output not collected".to_string())?;
            Ok(String::from_utf8_lossy(&out).into_owned())
        } else {
            let err = err.recv_timeout(grace).unwrap_or_default();
            Err(format!("tmux: {status}: {}", String::from_utf8_lossy(&err).trim()))
        }
    }
}

// ------------------------------------------------------------------ servers, panes, clients

/// One running tmux server: the socket it answers on, its pid and start (`/proc` stat field 22).
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Server {
    pub socket: PathBuf,
    pub pid: u32,
    pub start: u64,
}

/// One row of `list-panes -a` ([`PANE_FORMAT`]).
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct PaneRow {
    pub pane: u64,
    pub pane_pid: u32,
    pub window: String,
    pub dead: bool,
    pub in_mode: bool,
    pub synchronized: bool,
    pub input_off: bool,
    pub width: usize,
    pub session: String,
}

/// Parse `list-panes` output; any malformed row fails the whole list (nothing is bound on doubt).
pub fn parse_panes(out: &str) -> Result<Vec<PaneRow>, String> {
    let flag = |s: &str| match s {
        "0" => Ok(false),
        "1" => Ok(true),
        _ => Err(format!("tmux: bad flag {s:?}")),
    };
    out.lines()
        .filter(|l| !l.is_empty())
        .map(|line| {
            let f: Vec<&str> = line.splitn(9, '\t').collect();
            let [id, pid, window, dead, mode, sync, off, width, session] = f[..] else {
                return Err(format!("tmux: bad pane row {line:?}"));
            };
            let bad = || format!("tmux: bad pane row {line:?}");
            Ok(PaneRow {
                pane: id.strip_prefix('%').and_then(|n| n.parse().ok()).ok_or_else(bad)?,
                pane_pid: pid.parse().map_err(|_| bad())?,
                window: window.to_owned(),
                dead: flag(dead)?,
                in_mode: flag(mode)?,
                synchronized: flag(sync)?,
                input_off: flag(off)?,
                width: width.parse().map_err(|_| bad())?,
                session: session.to_owned(),
            })
        })
        .collect()
}

/// One attached client (`list-clients`).
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Client {
    pub activity: u64,
    pub pid: u32,
    pub name: String,
    pub session: String,
}

/// `$TMUX_TMPDIR` (or `/tmp`) `/tmux-<uid>`, only when it is a real dir owned by us with mode 0700.
pub fn socket_dir() -> Option<PathBuf> {
    #[cfg(unix)]
    {
        use std::os::unix::fs::MetadataExt;
        let base = std::env::var_os("TMUX_TMPDIR").filter(|v| !v.is_empty()).map_or_else(|| PathBuf::from("/tmp"), PathBuf::from);
        // SAFETY: getuid has no preconditions.
        let uid = unsafe { libc::getuid() };
        let dir = base.join(format!("tmux-{uid}"));
        let m = std::fs::symlink_metadata(&dir).ok()?;
        (m.is_dir() && m.uid() == uid && m.mode() & 0o777 == 0o700).then_some(dir)
    }
    #[cfg(not(unix))]
    None
}

/// Every socket file in `dir` owned by us, sorted.
pub fn sockets_in(dir: &Path) -> Vec<PathBuf> {
    #[cfg(unix)]
    {
        use std::os::unix::fs::{FileTypeExt, MetadataExt};
        // SAFETY: getuid has no preconditions.
        let uid = unsafe { libc::getuid() };
        let Ok(rd) = std::fs::read_dir(dir) else { return Vec::new() };
        let mut out: Vec<PathBuf> = rd
            .flatten()
            .filter(|e| e.metadata().is_ok_and(|m| m.file_type().is_socket() && m.uid() == uid))
            .map(|e| e.path())
            .collect();
        out.sort();
        out
    }
    #[cfg(not(unix))]
    {
        let _ = dir;
        Vec::new()
    }
}

/// the user's own server's socket (`<socket_dir>/default`).
pub fn default_socket() -> Option<PathBuf> {
    Some(socket_dir()?.join("default"))
}

// ------------------------------------------------------------------ binding

/// What a chat's keys are bound to, as the pass that mapped it saw it (computer.rs `Link::Tmux`).
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct TmuxBind {
    pub socket: PathBuf,
    /// Server pid, start.
    pub server: (u32, u64),
    /// N of `%N`.
    pub pane: u64,
    /// The pane's own process: pid, start.
    pub pane_pid: (u32, u64),
    /// The chat's Claude: pid, start (= pid file `procStart`).
    pub claude: (u32, u64),
}

/// Map the chat whose Claude is `claude` to a pane of `snap` (servers with their listed panes): walk
/// up its parent chain (at most [`CHAIN_HOPS`], every start known, no parent started after its
/// child) to the first pid that is a live pane's `pane_pid` on a server whose pid (and start) is that
/// pid's parent. A process has one chain, so two chats never map to one pane. None = not in tmux, or
/// any doubt (a start unknown, more than one hit).
pub fn chain_bind(claude: u32, snap: &[(Server, Vec<PaneRow>)], procs: &dyn ProcTable) -> Option<TmuxBind> {
    let rows = procs.processes();
    let table = by_pid(&rows);
    let claude_start = procs.created(claude)?;
    let (mut cur, mut cur_start) = (claude, claude_start);
    for _ in 0..=CHAIN_HOPS {
        let parent = table.get(&cur)?.ppid;
        if parent == 0 || parent == cur {
            return None;
        }
        table.get(&parent)?;
        let parent_start = procs.created(parent)?;
        if parent_start > cur_start {
            return None;
        }
        let hits: Vec<(&Server, &PaneRow)> = snap
            .iter()
            .filter(|(s, _)| s.pid == parent && s.start == parent_start)
            .flat_map(|(s, panes)| panes.iter().filter(|p| p.pane_pid == cur && !p.dead).map(move |p| (s, p)))
            .collect();
        match hits[..] {
            [] => {}
            [(s, p)] => {
                return Some(TmuxBind { socket: s.socket.clone(), server: (s.pid, s.start), pane: p.pane, pane_pid: (cur, cur_start), claude: (claude, claude_start) });
            }
            _ => return None,
        }
        (cur, cur_start) = (parent, parent_start);
    }
    None
}

/// The chat's hook record agrees with the binding: with a `TMUX_PANE` in the record, it is the bound
/// pane and the record's `TMUX` server pid is the bound server. No pane in the record = nothing to
/// cross-check.
pub fn agrees_with_record(b: &TmuxBind, tmux_pane: Option<u64>, tmux_server: Option<u32>) -> bool {
    match tmux_pane {
        None => true,
        Some(pane) => pane == b.pane && tmux_server == Some(b.server.0),
    }
}

/// How [`Tmux::show_pane`] showed the pane.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Shown {
    /// A client already shows the pane's session: it is now on that window and pane.
    InPlace,
    /// The most recent client was switched to it.
    Switched,
    /// Selected in its session, but no terminal is attached to the server.
    NoTerminal,
}

/// tmux on this machine, through one runner and one process table.
pub struct Tmux {
    cli: Arc<dyn TmuxCli>,
    procs: Arc<dyn ProcTable + Send + Sync>,
}

impl Tmux {
    pub fn new(cli: Arc<dyn TmuxCli>, procs: Arc<dyn ProcTable + Send + Sync>) -> Self {
        Tmux { cli, procs }
    }

    pub fn system(procs: Arc<dyn ProcTable + Send + Sync>) -> Self {
        Tmux::new(Arc::new(RealTmux), procs)
    }

    fn call(&self, socket: &Path, args: &[&str]) -> Result<String, String> {
        self.cli.run(socket, args, None, Instant::now() + TMUX_TIMEOUT)
    }

    /// The server answering on `socket` now (pid from tmux, start from the process table).
    pub fn server_at(&self, socket: &Path) -> Option<Server> {
        let pid: u32 = self.call(socket, &["display-message", "-p", "#{pid}"]).ok()?.trim().parse().ok()?;
        let start = self.procs.created(pid)?;
        Some(Server { socket: socket.to_path_buf(), pid, start })
    }

    /// Every server answering on a socket of [`socket_dir`].
    pub fn servers(&self) -> Vec<Server> {
        socket_dir().map(|d| sockets_in(&d)).unwrap_or_default().iter().filter_map(|s| self.server_at(s)).collect()
    }

    pub fn list_panes(&self, socket: &Path) -> Result<Vec<PaneRow>, String> {
        parse_panes(&self.call(socket, &["list-panes", "-a", "-F", PANE_FORMAT])?)
    }

    /// Every server with its panes (a server that did not list is left out: none of its panes bind).
    pub fn snapshot(&self) -> Vec<(Server, Vec<PaneRow>)> {
        self.servers().into_iter().filter_map(|s| self.list_panes(&s.socket).ok().map(|p| (s, p))).collect()
    }

    /// [`chain_bind`] against this process table.
    pub fn bind(&self, claude: u32, snap: &[(Server, Vec<PaneRow>)]) -> Option<TmuxBind> {
        chain_bind(claude, snap, &*self.procs)
    }

    /// Clients attached to the server on `socket`, most recently active first.
    pub fn attached_clients(&self, socket: &Path) -> Result<Vec<Client>, String> {
        let out = self.call(socket, &["list-clients", "-F", CLIENT_FORMAT])?;
        let mut clients: Vec<Client> = out
            .lines()
            .filter_map(|l| {
                let f: Vec<&str> = l.splitn(4, '\t').collect();
                let [activity, pid, name, session] = f[..] else { return None };
                Some(Client { activity: activity.parse().ok()?, pid: pid.parse().ok()?, name: name.to_owned(), session: session.to_owned() })
            })
            .collect();
        clients.sort_by(|a, b| b.activity.cmp(&a.activity));
        Ok(clients)
    }

    fn claude_same(&self, b: &TmuxBind) -> bool {
        self.procs.processes().iter().any(|p| p.pid == b.claude.0) && self.procs.created(b.claude.0) == Some(b.claude.1)
    }

    /// The binding, checked now (§3.4); every Err is a [`refusal`] and nothing was sent. The caller
    /// checks the pid file (same pid and session id) before this, as `check_bound` does.
    pub fn check(&self, b: &TmuxBind) -> Result<Target, String> {
        self.check_row(b).map(|(t, _)| t)
    }

    /// The binding's identity, checked now: the same Claude, tmux server, pane and pane process, and
    /// Claude still on that pane's chain. Says nothing about whether the pane takes keys.
    fn same_pane(&self, b: &TmuxBind) -> Result<PaneRow, String> {
        if !self.claude_same(b) {
            return Err(refusal(TAB_CHANGED, "this chat's Claude no longer runs there"));
        }
        let server = self.server_at(&b.socket).ok_or_else(|| refusal(NOT_UNREACHABLE, "tmux does not answer on the PC"))?;
        if (server.pid, server.start) != b.server {
            return Err(refusal(TAB_CHANGED, "tmux restarted on the PC since the chat was matched"));
        }
        let panes = self.list_panes(&b.socket).map_err(|e| refusal(NOT_UNREACHABLE, &e))?;
        let Some(row) = panes.iter().find(|p| p.pane == b.pane).cloned() else {
            return Err(refusal(TAB_GONE, "the chat's tmux pane is gone"));
        };
        if row.dead {
            return Err(refusal(TAB_GONE, "the chat's tmux pane is dead"));
        }
        if row.pane_pid != b.pane_pid.0 || self.procs.created(row.pane_pid) != Some(b.pane_pid.1) {
            return Err(refusal(TAB_CHANGED, "the chat's tmux pane runs another process now"));
        }
        let snap = [(server, panes)];
        if chain_bind(b.claude.0, &snap, &*self.procs).as_ref() != Some(b) {
            return Err(refusal(TAB_CHANGED, "the chat's Claude is no longer in that tmux pane"));
        }
        Ok(row)
    }

    fn check_row(&self, b: &TmuxBind) -> Result<(Target, PaneRow), String> {
        let row = self.same_pane(b)?;
        if row.in_mode {
            return Err(refusal(PC_SCROLLING, "Someone is scrolling that pane on the PC"));
        }
        if row.synchronized {
            return Err(refusal(PC_SYNCHRONIZED, "that pane's window has synchronized panes on the PC"));
        }
        if row.input_off {
            return Err(refusal(PC_INPUT_OFF, "that pane's input is off on the PC"));
        }
        // Last, so the gap to the key is as short as it can be.
        if self.procs.created(b.claude.0) != Some(b.claude.1) {
            return Err(refusal(TAB_CHANGED, "this chat's Claude no longer runs there"));
        }
        let at = PaneRef { socket: b.socket.clone(), pane: b.pane };
        Ok((Target { at, cols: (row.width > 0).then_some(row.width) }, row))
    }

    /// One key into the pane `target`: Escape or a digit, nothing else. No check here: callers go
    /// through [`TmuxTransport`].
    fn send_key(&self, target: &PaneRef, key: Key) -> Result<(), String> {
        let pane = format!("%{}", target.pane);
        let digit;
        let args: Vec<&str> = match key {
            Key::Escape => vec!["send-keys", "-t", &pane, "Escape"],
            Key::Digit(d @ 1..=9) => {
                digit = d.to_string();
                vec!["send-keys", "-t", &pane, "-l", &digit]
            }
            other => return Err(refusal(TMUX_NO_TYPING, &format!("key {} is not sent to a tmux pane", other.name()))),
        };
        self.call(&target.socket, &args).map(drop)
    }

    /// Show the chat's pane on the PC (§6): after [`Tmux::check`], select its window and pane; when
    /// no client shows its session, switch the most recent client to it. Nothing is typed.
    pub fn show_pane(&self, b: &TmuxBind) -> Result<Shown, String> {
        let (_, row) = self.check_row(b)?;
        let pane = format!("%{}", b.pane);
        self.call(&b.socket, &["select-window", "-t", &pane])?;
        self.call(&b.socket, &["select-pane", "-t", &pane])?;
        let clients = self.attached_clients(&b.socket)?;
        if clients.iter().any(|c| c.session == row.session) {
            return Ok(Shown::InPlace);
        }
        let Some(recent) = clients.first() else { return Ok(Shown::NoTerminal) };
        self.call(&b.socket, &["switch-client", "-c", &recent.name, "-t", &pane])?;
        Ok(Shown::Switched)
    }

    /// Close the chat's pane (End chat from the phone), like Alt+Q on the PC: the pane's processes get
    /// SIGHUP, and as each kitty pane runs its own one-pane session, its tab closes too. Only after the
    /// identity check ([`Self::same_pane`]); a scrolled-back pane closes as well, since nothing is typed.
    /// A [`refusal`] = nothing was killed.
    pub fn close_pane(&self, b: &TmuxBind) -> Result<(), String> {
        self.same_pane(b)?;
        self.call(&b.socket, &["kill-pane", "-t", &format!("%{}", b.pane)]).map(drop)
    }

    /// The bound Claude process no longer runs (its pid is gone, or another process has it).
    pub fn claude_gone(&self, b: &TmuxBind) -> bool {
        self.procs.created(b.claude.0) != Some(b.claude.1)
    }
}

// ------------------------------------------------------------------ transport

/// Keys into a chat's tmux pane (§3.5): before EVERY key, `gate` (the caller's fresh pid-file / wait
/// check) and [`Tmux::check`] run again and must give the same pane; then one `send-keys` for that key.
/// Text is refused in v1 and the screen is never read.
pub struct TmuxTransport {
    pub tmux: Arc<Tmux>,
    pub bind: TmuxBind,
    /// What [`Tmux::check`] gave when this transport was made.
    pub target: Target,
    pub gate: Option<Box<dyn Fn() -> Result<(), String> + Send + Sync>>,
}

impl TmuxTransport {
    /// Checked now; Err = a refusal.
    pub fn open(tmux: Arc<Tmux>, bind: TmuxBind, gate: Option<Box<dyn Fn() -> Result<(), String> + Send + Sync>>) -> Result<Self, String> {
        let target = tmux.check(&bind)?;
        Ok(TmuxTransport { tmux, bind, target, gate })
    }

    fn recheck(&self) -> Result<(), String> {
        if let Some(gate) = &self.gate {
            gate()?;
        }
        if self.tmux.check(&self.bind)?.at != self.target.at {
            return Err(refusal(TAB_CHANGED, "the chat's tmux pane moved"));
        }
        Ok(())
    }
}

impl Transport for TmuxTransport {
    fn write_paste(&self, _text: &str) -> Result<(), TxError> {
        Err(TxError::Refused(refusal(TMUX_NO_TYPING, "typing text into a tmux pane is not built yet")))
    }
    fn write_keys(&self, keys: &[Key]) -> Result<(), TxError> {
        if keys.is_empty() || !keys.iter().all(|k| matches!(k, Key::Escape | Key::Digit(1..=9))) {
            return Err(TxError::Refused(refusal(TMUX_NO_TYPING, "only Escape and one digit are sent to a tmux pane")));
        }
        for (i, key) in keys.iter().enumerate() {
            let sent = |e: String| if i == 0 && surely_unsent(&e) { TxError::Refused(e) } else { TxError::Failed(e) };
            self.recheck().map_err(sent)?;
            self.tmux.send_key(&self.target.at, *key).map_err(sent)?;
        }
        Ok(())
    }
    fn screen(&self, _n: usize) -> Vec<String> {
        Vec::new()
    }
    fn verify(&self) -> Result<(), String> {
        if self.tmux.check(&self.bind)? != self.target {
            return Err(refusal(TAB_CHANGED, "the chat's tmux pane moved"));
        }
        Ok(())
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::cbox::pidfile::ProcInfo;
    use std::collections::HashMap;
    use std::sync::Mutex;

    // ---------------------------------------------------------------- fakes

    #[derive(Default)]
    struct FakeProcs(Mutex<HashMap<u32, (u32, u64)>>);
    impl FakeProcs {
        fn set(&self, pid: u32, ppid: u32, start: u64) {
            self.0.lock().unwrap().insert(pid, (ppid, start));
        }
    }
    impl ProcTable for FakeProcs {
        fn processes(&self) -> Vec<ProcInfo> {
            self.0.lock().unwrap().iter().map(|(&pid, &(ppid, _))| ProcInfo { pid, ppid, name: String::new() }).collect()
        }
        fn created(&self, pid: u32) -> Option<u64> {
            self.0.lock().unwrap().get(&pid).map(|r| r.1)
        }
    }

    #[derive(Default)]
    struct FakeTmux {
        server_pid: Mutex<u32>,
        panes: Mutex<Vec<String>>,
        calls: Mutex<Vec<Vec<String>>>,
    }
    impl FakeTmux {
        fn sends(&self) -> Vec<Vec<String>> {
            self.calls.lock().unwrap().iter().filter(|c| c.get(3).map(String::as_str) == Some("send-keys")).cloned().collect()
        }
    }
    impl TmuxCli for FakeTmux {
        fn run(&self, socket: &Path, args: &[&str], _input: Option<&[u8]>, _deadline: Instant) -> Result<String, String> {
            let full = argv(socket, args)?;
            self.calls.lock().unwrap().push(full);
            Ok(match args[0] {
                "display-message" => format!("{}\n", self.server_pid.lock().unwrap()),
                "list-panes" => self.panes.lock().unwrap().iter().map(|r| format!("{r}\n")).collect(),
                _ => String::new(),
            })
        }
    }

    const SOCK: &str = "/tmp/tmux-1000/default";
    fn row(pane: u64, pid: u32, flags: [u8; 4]) -> String {
        let [dead, mode, sync, off] = flags;
        format!("%{pane}\t{pid}\t@1\t{dead}\t{mode}\t{sync}\t{off}\t120\tmain")
    }

    /// Server 100; panes %3 (shell 201 -> claude 301) and %4 (shell 202 -> claude 302) in one window;
    /// kitty 50 -> claude 303; %5's process 203 is a child of 999, not the server (-> claude 304).
    fn rig() -> (Arc<FakeTmux>, Arc<FakeProcs>, Tmux) {
        let procs = Arc::new(FakeProcs::default());
        for (pid, ppid, start) in [(1, 0, 1), (100, 1, 10), (201, 100, 20), (202, 100, 21), (301, 201, 30), (302, 202, 31), (50, 1, 5), (303, 50, 32), (999, 1, 2), (203, 999, 22), (304, 203, 33)] {
            procs.set(pid, ppid, start);
        }
        let cli = Arc::new(FakeTmux::default());
        *cli.server_pid.lock().unwrap() = 100;
        *cli.panes.lock().unwrap() = vec![row(3, 201, [0; 4]), row(4, 202, [0; 4]), row(5, 203, [0; 4])];
        let tmux = Tmux::new(cli.clone(), procs.clone());
        (cli, procs, tmux)
    }

    fn snap(t: &Tmux) -> Vec<(Server, Vec<PaneRow>)> {
        let s = t.server_at(Path::new(SOCK)).unwrap();
        let p = t.list_panes(&s.socket).unwrap();
        vec![(s, p)]
    }

    // ---------------------------------------------------------------- mapping

    #[test]
    fn chats_map_only_to_the_pane_on_their_own_chain() {
        let (_, _, t) = rig();
        let s = snap(&t);
        let a = t.bind(301, &s).unwrap();
        let b = t.bind(302, &s).unwrap();
        assert_eq!((a.pane, a.pane_pid, a.claude, a.server), (3, (201, 20), (301, 30), (100, 10)));
        assert_eq!((b.pane, b.pane_pid), (4, (202, 21)));
        assert_eq!(t.bind(303, &s), None, "a chat under kitty has no pane");
        assert_eq!(t.bind(304, &s), None, "a pane whose process is not the server's child is ignored");
    }

    #[test]
    fn a_reused_parent_pid_stops_the_chain() {
        let (_, procs, t) = rig();
        procs.set(201, 100, 40); // the shell pid now names a process started after claude 301
        assert_eq!(t.bind(301, &snap(&t)), None);
    }

    // ---------------------------------------------------------------- re-check before keys

    fn transport(t: Tmux, b: TmuxBind) -> TmuxTransport {
        TmuxTransport::open(Arc::new(t), b, None).unwrap()
    }

    #[test]
    fn a_digit_goes_to_the_bound_pane_once() {
        let (cli, _, t) = rig();
        let b = t.bind(302, &snap(&t)).unwrap();
        transport(t, b).write_keys(&[Key::Digit(3)]).unwrap();
        assert_eq!(cli.sends(), vec![["-N", "-S", SOCK, "send-keys", "-t", "%4", "-l", "3"].map(String::from).to_vec()]);
    }

    #[test]
    fn check_refuses_with_zero_send_keys() {
        type Change = fn(&FakeTmux, &FakeProcs);
        let cases: [(&str, Change, &str); 7] = [
            ("server restarted", |c, p| {
                *c.server_pid.lock().unwrap() = 101;
                p.set(101, 1, 50);
            }, TAB_CHANGED),
            ("server restarted, same pid", |_, p| p.set(100, 1, 11), TAB_CHANGED),
            ("pane respawned", |_, p| p.set(201, 100, 25), TAB_CHANGED),
            ("claude restarted", |_, p| p.set(301, 201, 35), TAB_CHANGED),
            ("copy mode", |c, _| c.panes.lock().unwrap()[0] = row(3, 201, [0, 1, 0, 0]), PC_SCROLLING),
            ("synchronized", |c, _| c.panes.lock().unwrap()[0] = row(3, 201, [0, 0, 1, 0]), PC_SYNCHRONIZED),
            ("input off", |c, _| c.panes.lock().unwrap()[0] = row(3, 201, [0, 0, 0, 1]), PC_INPUT_OFF),
        ];
        let dead: (&str, Change, &str) = ("pane dead", |c, _| c.panes.lock().unwrap()[0] = row(3, 201, [1, 0, 0, 0]), TAB_GONE);
        let gone: (&str, Change, &str) = ("pane gone", |c, _| drop(c.panes.lock().unwrap().remove(0)), TAB_GONE);
        for (what, change, code) in cases.into_iter().chain([dead, gone]) {
            let (cli, procs, t) = rig();
            let b = t.bind(301, &snap(&t)).unwrap();
            let tx = transport(t, b);
            change(&cli, &procs);
            let err = tx.write_keys(&[Key::Escape]).unwrap_err();
            let TxError::Refused(msg) = err else { panic!("{what}: not a refusal: {err:?}") };
            assert_eq!(super::super::wezpane::refusal_code(&msg), Some(code), "{what}: {msg}");
            assert!(tx.verify().is_err(), "{what}");
            assert!(cli.sends().is_empty(), "{what}: send-keys ran");
        }
    }

    #[test]
    fn a_failing_gate_sends_nothing() {
        let (cli, _, t) = rig();
        let b = t.bind(301, &snap(&t)).unwrap();
        let tx = TmuxTransport::open(Arc::new(t), b, Some(Box::new(|| Err(refusal("busy", "Claude is busy"))))).unwrap();
        assert!(matches!(tx.write_keys(&[Key::Escape]), Err(TxError::Refused(_))));
        assert!(matches!(tx.write_keys(&[Key::Enter]), Err(TxError::Refused(_))));
        assert!(matches!(tx.write_paste("hi"), Err(TxError::Refused(_))));
        assert!(cli.sends().is_empty());
    }

    // ---------------------------------------------------------------- runner

    #[test]
    fn the_runner_refuses_anything_off_the_allowlist() {
        let s = |v: &[&str]| v.iter().map(|x| x.to_string()).collect::<Vec<_>>();
        let ok = |v: &[&str]| check_argv(&s(v)).is_ok();
        assert!(ok(&["-N", "-S", SOCK, "send-keys", "-t", "%4", "Escape"]));
        assert!(ok(&["-N", "-S", SOCK, "display-message", "-p", "#{pid}"]));
        assert!(ok(&["-N", "-S", SOCK, "kill-pane", "-t", "%4"]));
        for bad in [
            &["-S", SOCK, "list-panes", "-a"][..],
            &["-N", "list-panes", "-a"],
            &["-L", "default", "list-panes"],
            &["-N", "-S", "default", "list-panes"],
            &["-N", "-S", SOCK, "kill-server"],
            &["-N", "-S", SOCK, "kill-session", "-t", "main"],
            &["-N", "-S", SOCK, "kill-pane"],
            &["-N", "-S", SOCK, "kill-pane", "-t", "main"],
            &["-N", "-S", SOCK, "kill-pane", "-a", "-t", "%4"],
            &["-N", "-S", SOCK, "new-session", "-d"],
            &["-N", "-S", SOCK, "capture-pane", "-p"],
            &["-N", "-S", SOCK, "display-message", "hi"],
            &["-N", "-S", SOCK, "send-keys", "-t", "%4", "hello", "Enter"],
            &["-N", "-S", SOCK, "send-keys", "-t", "%4", "-l", "12"],
            &["-N", "-S", SOCK, "send-keys", "-t", "main", "Escape"],
            &["-N", "-S", SOCK, "new-window", "--", "x;"],
            &["-N", "-S", SOCK, "new-window", "-n", "#{pane_pid}", "--", "x"],
            &["-N", "-S", SOCK, "select-pane", "-t", "%4", ";", "kill-server"],
        ] {
            let err = check_argv(&s(bad)).unwrap_err();
            assert!(err.starts_with(REFUSED_PREFIX), "{bad:?}: {err}");
        }
        assert!(RealTmux.run(Path::new(SOCK), &["kill-server"], None, Instant::now() + TMUX_TIMEOUT).unwrap_err().starts_with(REFUSED_PREFIX));
    }

    // ---------------------------------------------------------------- real tmux

    /// `/proc` for the integration test (S1 brings the real Linux `SystemProcs`).
    struct ProcFs;
    impl ProcFs {
        fn stat(pid: u32) -> Option<(u32, u64)> {
            let s = std::fs::read_to_string(format!("/proc/{pid}/stat")).ok()?;
            let f: Vec<&str> = s[s.rfind(')')? + 2..].split(' ').collect();
            Some((f.get(1)?.parse().ok()?, f.get(19)?.parse().ok()?))
        }
    }
    impl ProcTable for ProcFs {
        fn processes(&self) -> Vec<ProcInfo> {
            std::fs::read_dir("/proc")
                .into_iter()
                .flatten()
                .flatten()
                .filter_map(|e| e.file_name().to_str()?.parse::<u32>().ok())
                .filter_map(|pid| Some(ProcInfo { pid, ppid: Self::stat(pid)?.0, name: String::new() }))
                .collect()
        }
        fn created(&self, pid: u32) -> Option<u64> {
            Self::stat(pid).map(|s| s.1)
        }
    }

    /// A private server `-L <name>` (never the default one), killed on drop.
    struct Private(String);
    impl Private {
        fn tmux(&self, args: &[&str]) -> String {
            let out = std::process::Command::new("tmux").args(["-L", &self.0, "-f", "/dev/null"]).args(args).env_remove("TMUX").output().unwrap();
            assert!(out.status.success(), "tmux {args:?}: {}", String::from_utf8_lossy(&out.stderr));
            String::from_utf8_lossy(&out.stdout).trim().to_owned()
        }
    }
    impl Drop for Private {
        fn drop(&mut self) {
            let run = |args: &[&str]| std::process::Command::new("tmux").args(["-L", &self.0]).args(args).env_remove("TMUX").output();
            let socket = run(&["display-message", "-p", "#{socket_path}"]).map(|o| String::from_utf8_lossy(&o.stdout).trim().to_owned());
            let _ = run(&["kill-server"]);
            // tmux 3.8 leaves the socket file behind; remove only this test server's own.
            if let Ok(s) = socket
                && s.ends_with(&self.0)
            {
                let _ = std::fs::remove_file(s);
            }
        }
    }

    fn wait_for(mut f: impl FnMut() -> bool) -> bool {
        let end = Instant::now() + Duration::from_secs(5);
        while Instant::now() < end {
            if f() {
                return true;
            }
            std::thread::sleep(Duration::from_millis(50));
        }
        false
    }

    #[test]
    fn real_tmux_digit_reaches_only_the_mapped_pane() {
        if std::process::Command::new("tmux").arg("-V").output().map_or(true, |o| !o.status.success()) {
            eprintln!("tmux missing: skipped");
            return;
        }
        let srv = Private(format!("pcagent-test-{}", std::process::id()));
        srv.tmux(&["new-session", "-d", "-s", "t", "-x", "80", "-y", "24", "cat"]);
        srv.tmux(&["split-window", "-d", "-t", "t:", "cat"]);
        let socket = PathBuf::from(srv.tmux(&["display-message", "-p", "#{socket_path}"]));
        let t = Arc::new(Tmux::new(Arc::new(RealTmux), Arc::new(ProcFs)));
        let server = t.server_at(&socket).expect("server");
        let panes = t.list_panes(&socket).unwrap();
        assert_eq!(panes.len(), 2);
        let snap = vec![(server.clone(), panes.clone())];
        // `cat` is each pane's own process, so the "chat" is the pane process itself.
        let (a, b) = (&panes[0], &panes[1]);
        let bind = t.bind(b.pane_pid, &snap).expect("binding");
        assert_eq!(bind.pane, b.pane);
        assert_eq!(t.bind(a.pane_pid, &snap).unwrap().pane, a.pane);

        let tx = TmuxTransport::open(t.clone(), bind.clone(), None).unwrap();
        tx.write_keys(&[Key::Digit(7)]).unwrap();
        let capture = |p: u64| srv.tmux(&["capture-pane", "-p", "-t", &format!("%{p}")]);
        assert!(wait_for(|| capture(b.pane).contains('7')), "the digit did not reach the mapped pane");
        assert!(!capture(a.pane).contains('7'), "the digit reached the other pane");

        // Copy mode on the bound pane: refused, nothing typed.
        srv.tmux(&["copy-mode", "-t", &format!("%{}", b.pane)]);
        assert!(matches!(tx.write_keys(&[Key::Digit(8)]), Err(TxError::Refused(_))));
        srv.tmux(&["send-keys", "-t", &format!("%{}", b.pane), "-X", "cancel"]);
        assert!(!capture(b.pane).contains('8'));

        // show_pane: `select-window -t %N` brings the pane's window back; no client = NoTerminal.
        assert_eq!(t.show_pane(&bind).unwrap(), Shown::NoTerminal);
        assert_eq!(srv.tmux(&["display-message", "-p", "-t", "=t:", "#{pane_id}"]), format!("%{}", b.pane));
        assert!(t.attached_clients(&socket).unwrap().is_empty());

        // close_pane: refused when the pane is not the bound one; closes it even scrolled back (nothing
        // is typed); the other pane stays.
        let wrong = TmuxBind { pane: a.pane, ..bind.clone() };
        assert!(t.close_pane(&wrong).is_err());
        assert_eq!(t.list_panes(&socket).unwrap().len(), 2);
        srv.tmux(&["copy-mode", "-t", &format!("%{}", b.pane)]);
        assert!(!t.claude_gone(&bind));
        t.close_pane(&bind).unwrap();
        assert!(wait_for(|| t.claude_gone(&bind)), "the pane's process is gone");
        assert_eq!(t.list_panes(&socket).unwrap().iter().map(|p| p.pane).collect::<Vec<_>>(), [a.pane]);
    }
}
