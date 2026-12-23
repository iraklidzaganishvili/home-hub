// Mux hosting (WP-C): phone chats as panes in the user's WezTerm mux, against a fake mux that answers
// `wezterm cli` like the real one and plays the pane's run-claude (report, Claude's pid).
// A child of `sessions::tests` (by `include!`): its fixtures.

use super::*;
use crate::cbox::mux::{LaunchSpec, Mux, RunReport, SPARE_WORKSPACE, TaskRunner, WORKSPACE};
use crate::cbox::pidfile::{ProcInfo, ProcTable};
use crate::cbox::wezpane::{self, CliRunner, Pane};

const MUX_PID: u32 = 9;
const HUB_PANE: u64 = 162;

#[derive(Default)]
struct World {
    panes: Vec<Pane>,
    /// (pid, name, created).
    procs: Vec<(u32, String, u64)>,
    calls: Vec<Vec<String>>,
    sent: Vec<(u64, Vec<u8>)>,
    specs: Vec<LaunchSpec>,
    next_pane: u64,
    next_pid: u32,
    /// pane -> its Claude's pid.
    claude: HashMap<u64, u32>,
    /// pane -> what get-text shows (default "Claude ready").
    screens: HashMap<u64, String>,
    /// The screen a new pane starts with.
    boot: Option<String>,
    /// The pane's Claude reacting to keys, in order: when the next send is exactly the key, the
    /// screen turns to the text (None: Claude exits, its pane closes). Other sends change nothing.
    keys: Vec<(Vec<u8>, Option<String>)>,
}

/// The fake mux, its process table and the scheduled task, sharing one world.
#[derive(Clone, Default)]
struct Sim(Arc<Mutex<World>>);

fn pane_arg(args: &[&str]) -> Option<u64> {
    args.windows(2).find(|w| w[0] == "--pane-id").and_then(|w| w[1].parse().ok())
}

fn arg<'a>(args: &[&'a str], flag: &str) -> Option<&'a str> {
    args.windows(2).find(|w| w[0] == flag).map(|w| w[1])
}

/// Where a spawn or move puts `pane`: `--window-id W` = that window (its workspace); `--new-window
/// --workspace S` = a new window of S (Phone Chats' first window is 90, as the old fake had it).
fn place(w: &World, args: &[&str], pane: u64) -> (u64, String) {
    if let Some(win) = arg(args, "--window-id").and_then(|s| s.parse::<u64>().ok()) {
        let ws = w.panes.iter().find(|p| p.window_id == win).map_or(WORKSPACE.to_owned(), |p| p.workspace.clone());
        return (win, ws);
    }
    match arg(args, "--workspace") {
        Some(ws) if ws != WORKSPACE => (900 + pane, ws.to_owned()),
        _ => (90, WORKSPACE.to_owned()),
    }
}

impl CliRunner for Sim {
    fn run(&self, _socket: &Path, args: &[&str]) -> std::result::Result<String, String> {
        wezpane::check_args(args)?;
        let mut w = self.0.lock().unwrap();
        w.calls.push(args.iter().map(|s| s.to_string()).collect());
        match args[2] {
            "list" => Ok(serde_json::to_string(&w.panes.iter().map(|p| json!({
                "pane_id": p.pane_id, "window_id": p.window_id, "tab_id": p.tab_id, "workspace": p.workspace,
                "title": p.title, "size": {"rows": 30, "cols": 100}})).collect::<Vec<_>>()).unwrap()),
            "list-clients" => Ok(r#"[{"pid": 7, "workspace": "default", "focused_pane_id": 162, "idle_time": {"secs": 1, "nanos": 0}}]"#.into()),
            "spawn" => {
                // The pane's run-claude: reads the spec, starts "Claude", reports.
                let spec: LaunchSpec = serde_json::from_slice(&std::fs::read(args.last().unwrap()).map_err(|e| e.to_string())?).map_err(|e| e.to_string())?;
                w.next_pane += 1;
                w.next_pid += 1;
                let (pane, pid) = (500 + w.next_pane, 4000 + w.next_pid);
                let (window_id, workspace) = place(&w, args, pane);
                w.panes.push(Pane { pane_id: pane, window_id, tab_id: pane, workspace, ..Default::default() });
                w.procs.push((pid, "claude.exe".into(), 77 + pid as u64));
                w.claude.insert(pane, pid);
                if let Some(boot) = w.boot.clone() {
                    w.screens.insert(pane, boot);
                }
                std::fs::write(&spec.report, serde_json::to_vec(&RunReport { runner_pid: pid - 1, claude_pid: pid, pane: Some(pane) }).unwrap()).unwrap();
                w.specs.push(spec);
                Ok(format!("{pane}\n"))
            }
            "kill-pane" => {
                let pane = pane_arg(args).unwrap();
                w.panes.retain(|p| p.pane_id != pane);
                if let Some(pid) = w.claude.remove(&pane) {
                    w.procs.retain(|p| p.0 != pid);
                }
                Ok(String::new())
            }
            "move-pane-to-new-tab" => {
                let pane = pane_arg(args).unwrap();
                let (window_id, workspace) = place(&w, args, pane);
                let p = w.panes.iter_mut().find(|p| p.pane_id == pane).ok_or("no such pane")?;
                (p.window_id, p.workspace) = (window_id, workspace);
                Ok(String::new())
            }
            "activate-pane" | "send-text" => Ok(String::new()),
            "get-text" => Ok(pane_arg(args).and_then(|p| w.screens.get(&p).cloned()).unwrap_or_else(|| "Claude ready\n".into())),
            v => Err(format!("unexpected verb {v}")),
        }
    }
    fn run_input(&self, socket: &Path, args: &[&str], input: &[u8]) -> std::result::Result<String, String> {
        let pane = pane_arg(args);
        let out = self.run(socket, args)?;
        if let Some(pane) = pane {
            let mut w = self.0.lock().unwrap();
            w.sent.push((pane, input.to_vec()));
            if w.keys.first().is_some_and(|(k, _)| k == input) {
                match w.keys.remove(0).1 {
                    Some(screen) => {
                        w.screens.insert(pane, screen);
                    }
                    None => {
                        w.panes.retain(|p| p.pane_id != pane);
                        if let Some(pid) = w.claude.remove(&pane) {
                            w.procs.retain(|p| p.0 != pid);
                        }
                    }
                }
            }
        }
        Ok(out)
    }
}

impl ProcTable for Sim {
    fn processes(&self) -> Vec<ProcInfo> {
        self.0.lock().unwrap().procs.iter().map(|(pid, name, _)| ProcInfo { pid: *pid, ppid: 0, name: name.clone() }).collect()
    }
    fn created(&self, pid: u32) -> Option<u64> {
        self.0.lock().unwrap().procs.iter().find(|p| p.0 == pid).map(|p| p.2)
    }
}

impl TaskRunner for Sim {
    fn run_task(&self, name: &str) -> std::result::Result<(), String> {
        self.0.lock().unwrap().calls.push(vec!["schtasks".into(), name.into()]);
        Ok(())
    }
}

impl Sim {
    fn verbs(&self, verb: &str) -> Vec<Vec<String>> {
        self.0.lock().unwrap().calls.iter().filter(|c| c.get(2).map(String::as_str) == Some(verb)).cloned().collect()
    }
    /// Everything typed into `pane`, one entry per send.
    fn sent_to(&self, pane: u64) -> Vec<Vec<u8>> {
        self.0.lock().unwrap().sent.iter().filter(|(p, _)| *p == pane).map(|(_, b)| b.clone()).collect()
    }
    /// kill-pane calls naming `pane`.
    fn kills_of(&self, pane: u64) -> usize {
        let id = pane.to_string();
        self.verbs("kill-pane").iter().filter(|c| c.windows(2).any(|w| w[0] == "--pane-id" && w[1] == id)).count()
    }
    /// No call ever named the user's own pane.
    fn never_touched_user(&self) -> bool {
        let id = HUB_PANE.to_string();
        self.0.lock().unwrap().calls.iter().all(|c| !c.windows(2).any(|w| w[0] == "--pane-id" && w[1] == id))
    }
    /// A new mux server run: every pane and its Claude are gone.
    fn restart_mux(&self) {
        let mut w = self.0.lock().unwrap();
        let claudes: Vec<u32> = w.claude.drain().map(|(_, pid)| pid).collect();
        w.procs.retain(|p| p.0 != MUX_PID && !claudes.contains(&p.0));
        w.procs.push((MUX_PID + 1, wezpane::MUX_EXE.into(), 6));
        w.panes.retain(|p| p.pane_id == HUB_PANE);
    }
}

struct MuxFx {
    f: Fixture,
    sim: Sim,
    mux_home: PathBuf,
}

fn mux_for(sim: &Sim, mux_home: &Path, root: &Path) -> Arc<Mux> {
    let mux = Mux::new(Arc::new(sim.clone()), mux_home.to_path_buf(), Arc::new(sim.clone()), Arc::new(sim.clone()), root.join("mux"),
             PathBuf::from("C:\\x\\pc-agent.exe"), Arc::new(|_: &str| {}));
    mux.set_gui_requests(root.join("wez-requests"));
    mux
}

fn mux_fixture() -> MuxFx {
    mux_fixture_tuned(|_| {})
}

fn mux_fixture_tuned(tune: impl FnOnce(&mut CboxConf)) -> MuxFx {
    let f = fixture_tuned(fake_claude, |c| {
        c.check_interval = 0.0;
        tune(c);
    });
    let mux_home = f.home.join("muxhome");
    std::fs::create_dir_all(wezpane::wez_dir(&mux_home)).unwrap();
    std::fs::write(wezpane::wez_dir(&mux_home).join("sock"), b"").unwrap();
    let sim = Sim::default();
    {
        let mut w = sim.0.lock().unwrap();
        w.procs.push((MUX_PID, wezpane::MUX_EXE.into(), 5));
        w.procs.push((7, wezpane::GUI_EXE.into(), 1));
        w.panes.push(Pane { pane_id: HUB_PANE, window_id: 3, tab_id: 162, workspace: "default".into(), ..Default::default() });
    }
    f.manager.set_mux(mux_for(&sim, &mux_home, &f.root));
    MuxFx { f, sim, mux_home }
}

fn create(fx: &MuxFx) -> String {
    let home = fx.f.home.to_string_lossy().into_owned();
    let made = fx.f.manager.create(&json!({"cwd": home})).unwrap();
    made["session"]["id"].as_str().unwrap().to_owned()
}

#[test]
fn a_create_spawns_exactly_one_pane_show_moves_it_and_end_kills_only_it() {
    let fx = mux_fixture();
    let m = &fx.f.manager;
    let id = create(&fx);
    let spawns = fx.sim.verbs("spawn");
    assert_eq!(spawns.len(), 1, "one pane per create");
    assert!(spawns[0].windows(2).any(|w| w == ["--workspace", WORKSPACE]), "{:?}", spawns[0]);
    let pane = m.host.pane_of(&pty_name(&id)).expect("hosted as a mux pane");
    assert_eq!(pane, 501);
    // The env Claude needs went through the spec (wezterm spawn can't set env), the spec is gone.
    let spec = fx.sim.0.lock().unwrap().specs[0].clone();
    assert!(spec.env.iter().any(|(k, _)| k == hook::LAUNCH_ENV) && spec.env_remove.iter().any(|k| k == "CLAUDECODE"), "{spec:?}");
    assert!(!fx.f.root.join("mux").join(format!("{}-{}.json", pty_name(&id), m.inner().rt[&id].launch)).exists());
    // Show on PC: activated where it is (never moved), the user's GUI asked to switch to Phone Chats.
    m.viewer_available.store(true, Ordering::SeqCst);
    let (stop, hook) = crate::cbox::mux::tests::gui_hook(fx.f.root.join("wez-requests"), r#"{"ok":true,"switched":true}"#);
    let shown = m.show(&id);
    stop.store(true, Ordering::SeqCst);
    let seen = hook.join().unwrap();
    shown.unwrap();
    assert_eq!(seen.len(), 1, "one workspace switch asked of the GUI");
    assert!(fx.sim.verbs("move-pane-to-new-tab").is_empty(), "never moved");
    let activated = fx.sim.verbs("activate-pane");
    assert_eq!(activated.len(), 2);
    assert!(activated.iter().all(|c| c[2..] == ["activate-pane", "--pane-id", "501"]));
    assert_eq!(m.get(&id).unwrap()["window"], true);
    // End: that pane is killed (its Claude with it), nothing else.
    m.end(&id).unwrap();
    let kills = fx.sim.verbs("kill-pane");
    assert_eq!(kills.len(), 1, "{kills:?}");
    assert_eq!(kills[0][2..], ["kill-pane", "--pane-id", "501"]);
    assert!(fx.sim.never_touched_user());
    assert!(fx.f.root.join("mux").read_dir().unwrap().flatten().all(|e| !e.path().to_string_lossy().ends_with(".pane.json")), "record forgotten");
}

#[test]
fn a_pc_agent_restart_keeps_and_re_adopts_live_chats_without_a_second_claude() {
    let fx = mux_fixture();
    let m = &fx.f.manager;
    let id = create(&fx);
    assert!(is_live(&m.get(&id).unwrap()));
    // pc-agent stops: the mux chat is left running.
    m.shutdown();
    m.host.kill_all_local();
    assert!(fx.sim.verbs("kill-pane").is_empty(), "a pc-agent stop never kills a mux chat");
    assert_eq!(m.get(&id).unwrap()["state"], "starting", "not stopped");
    // The next pc-agent: a new manager on the same box root and mux.
    let next = Manager::new(m.conf.clone(), PtyHost::new(), Arc::new(|_, _| Ok(())), Arc::new(|_| {}));
    let c = fx.f.clock.clone();
    next.set_clock(Box::new(move || c.load(Ordering::SeqCst) as f64));
    next.set_mux(mux_for(&fx.sim, &fx.mux_home, &fx.f.root));
    next.start();
    assert_eq!(next.host.pane_of(&pty_name(&id)), Some(501), "re-adopted");
    assert!(next.inner().rt.get(&id).is_some_and(|rt| rt.proc.is_some() && rt.started), "bound to its session");
    for _ in 0..5 {
        fx.f.advance(1);
        next.tick();
    }
    assert!(is_live(&next.get(&id).unwrap()), "{}", next.get(&id).unwrap());
    assert_eq!(fx.sim.verbs("spawn").len(), 1, "no second Claude");
    assert!(fx.sim.verbs("kill-pane").is_empty());
    assert_eq!(next.sessions(false).unwrap().len(), 1, "no duplicate row");
    // A record whose Claude is not the one we launched (pid reused) is never adopted.
    let third = Manager::new(m.conf.clone(), PtyHost::new(), Arc::new(|_, _| Ok(())), Arc::new(|_| {}));
    {
        let mut w = fx.sim.0.lock().unwrap();
        for p in w.procs.iter_mut().filter(|p| p.1 == "claude.exe") {
            p.2 += 1;
        }
    }
    third.set_mux(mux_for(&fx.sim, &fx.mux_home, &fx.f.root));
    third.start();
    assert_eq!(third.host.pane_of(&pty_name(&id)), None, "not provably ours: not adopted");
    assert!(fx.sim.never_touched_user());
    m.host.kill_all_local();
}

#[test]
fn an_adopted_pane_no_live_session_owns_is_killed_by_the_orphan_sweep() {
    let fx = mux_fixture();
    let m = &fx.f.manager;
    let id = create(&fx);
    // Archived while pc-agent was down (registry says so), its pane still runs.
    m.shutdown();
    {
        let mut inner = m.inner();
        let mut s = inner.reg.get(&id).unwrap();
        s["state"] = json!("archived");
        inner.reg.put(s);
        m.save(&mut inner);
    }
    let next = Manager::new(m.conf.clone(), PtyHost::new(), Arc::new(|_, _| Ok(())), Arc::new(|_| {}));
    next.set_mux(mux_for(&fx.sim, &fx.mux_home, &fx.f.root));
    next.start();
    next.tick();
    let kills = fx.sim.verbs("kill-pane");
    assert_eq!(kills.len(), 1, "{kills:?}");
    assert_eq!(kills[0][2..], ["kill-pane", "--pane-id", "501"]);
    assert!(fx.sim.never_touched_user());
}

#[test]
fn a_mux_restart_resumes_each_live_chat_exactly_once() {
    let fx = mux_fixture();
    let m = &fx.f.manager;
    let id = create(&fx);
    let sid = m.get(&id).unwrap()["sid"].as_str().unwrap().to_owned();
    m.tick(); // the watch sees the run and the live chat
    fx.sim.restart_mux();
    let resumed = (0..200).any(|_| {
        fx.f.advance(1);
        m.tick();
        std::thread::sleep(Duration::from_millis(25));
        fx.sim.verbs("spawn").len() >= 2
    });
    assert!(resumed, "state {}", m.get(&id).unwrap()["state"]);
    let spec = fx.sim.0.lock().unwrap().specs[1].clone();
    assert!(spec.argv.windows(2).any(|w| w[0] == "--resume" && w[1] == sid), "{:?}", spec.argv);
    for _ in 0..20 {
        fx.f.advance(1);
        m.tick();
    }
    assert_eq!(fx.sim.verbs("spawn").len(), 2, "resumed once");
    assert!(is_live(&m.get(&id).unwrap()));
    assert!(fx.sim.never_touched_user());
    // Old-run pane ids are never written to again (all calls after the restart name only 502).
    m.host.kill_all_local();
}

#[test]
fn mux_down_asks_only_the_scheduled_task_and_a_create_fails_cleanly() {
    let fx = mux_fixture();
    {
        let mut w = fx.sim.0.lock().unwrap();
        w.procs.retain(|p| p.0 != MUX_PID);
    }
    let home = fx.f.home.to_string_lossy().into_owned();
    let e = fx.f.manager.create(&json!({"cwd": home})).unwrap_err();
    assert_eq!(e.status, 503, "{e:?}");
    let calls = fx.sim.0.lock().unwrap().calls.clone();
    assert_eq!(calls, vec![vec!["schtasks".to_string(), crate::cbox::mux::MUX_TASK.to_string()]], "no wezterm call while the mux is down");
    assert!(fx.f.manager.sessions(false).unwrap().is_empty());
}

/// Claude's idle screen with `text` in its input box.
fn idle_screen(text: &str) -> String {
    let rule = "─".repeat(100);
    format!(" Claude Code v2.1\n\n{rule}\n❯ {text}\n{rule}\n  ? for shortcuts\n")
}

/// Ticks (clock +1 s each) until `done`; after a tick that sent a trust key, waits (real time) for
/// the pane reader to see the new screen first, like a PC would show it.
fn mux_ticks_until(fx: &MuxFx, id: &str, done: impl Fn() -> bool) -> bool {
    let m = &fx.f.manager;
    let tries = || m.inner().rt.get(id).map_or(0, |rt| rt.trust_tries);
    (0..300).any(|_| {
        fx.f.advance(1);
        let (sent, before) = (tries(), fx.f.screen(id));
        m.tick();
        if tries() > sent {
            let _ = (0..200).any(|_| {
                std::thread::sleep(Duration::from_millis(25));
                fx.f.screen(id) != before
            });
        }
        std::thread::sleep(Duration::from_millis(20));
        done()
    })
}

// A wrong key here answers "No, exit" in a live pane: the dialog read over get-text gets exactly
// Down, then Enter, never Enter on the first screen.
#[test]
fn the_trust_dialog_read_over_get_text_is_answered_down_then_enter() {
    let fx = mux_fixture();
    let panes = Path::new(env!("CARGO_MANIFEST_DIR")).join("tests/fixtures/cbox/panes");
    let read = |n: &str| std::fs::read_to_string(panes.join(n)).unwrap();
    {
        let mut w = fx.sim.0.lock().unwrap();
        w.boot = Some(read("trust_dialog_win.txt"));
        w.keys = vec![(b"\x1b[B".to_vec(), Some(read("trust_dialog_win_down.txt"))), (b"\r".to_vec(), Some(idle_screen("")))];
    }
    let id = create(&fx);
    assert!(fx.f.wait_screen(&id, "Yes, I trust"));
    let past = mux_ticks_until(&fx, &id, || fx.f.screen(&id).contains("for shortcuts"));
    assert!(past, "state {} sent {:?} calls {:?} screen {}", fx.f.state(&id), fx.sim.sent_to(501), fx.sim.0.lock().unwrap().calls.iter().filter(|c| c[2] != "get-text" && c[2] != "list").collect::<Vec<_>>(), fx.f.screen(&id));
    assert_eq!(fx.sim.sent_to(501), vec![b"\x1b[B".to_vec(), b"\r".to_vec()], "Down + Enter, nothing more");
    fx.f.hook(&id, json!({"event": "SessionStart", "session_id": id}));
    assert!(fx.f.tick_until(&id, "idle"), "{}", fx.f.state(&id));
    assert!(fx.sim.never_touched_user());
    fx.f.manager.host.kill_all_local();
}

// `/exit` typed behind a draft the user typed on the PC would send "<draft>/exit" as their message: a
// close types `/exit` only into an empty box, else the pane is killed.
#[test]
fn close_types_exit_only_into_an_empty_box_else_kills_the_pane() {
    let fx = mux_fixture();
    let m = &fx.f.manager;
    fx.sim.0.lock().unwrap().boot = Some(idle_screen(""));
    let a = create(&fx);
    fx.f.hook(&a, json!({"event": "SessionStart", "session_id": a}));
    assert!(fx.f.tick_until(&a, "idle"), "{}", fx.f.state(&a));
    fx.sim.0.lock().unwrap().screens.insert(501, idle_screen("typed on pc"));
    assert!(fx.f.wait_screen(&a, "❯ typed on pc"));
    m.close(&a).unwrap();
    assert!(fx.f.wait_state(&a, "stopped"), "{}", fx.f.state(&a));
    assert!(!fx.sim.sent_to(501).iter().any(|b| b.windows(5).any(|w| w == b"/exit")), "{:?}", fx.sim.sent_to(501));
    assert_eq!(fx.sim.kills_of(501), 1, "killed instead");
    // An empty box: Escape, `/exit`, Enter; Claude exits by itself and nothing is killed.
    let b = create(&fx);
    fx.f.hook(&b, json!({"event": "SessionStart", "session_id": b}));
    assert!(fx.f.tick_until(&b, "idle"), "{}", fx.f.state(&b));
    fx.sim.0.lock().unwrap().keys =
        vec![(b"\x1b".to_vec(), Some(idle_screen(""))), (b"/exit".to_vec(), Some(idle_screen("/exit"))), (b"\r".to_vec(), None)];
    m.close(&b).unwrap();
    assert!(fx.f.wait_state(&b, "stopped"), "{}", fx.f.state(&b));
    assert_eq!(fx.sim.sent_to(502), vec![b"\x1b".to_vec(), b"/exit".to_vec(), b"\r".to_vec()], "kills {} screen {}", fx.sim.kills_of(502), fx.f.screen(&b));
    assert_eq!(fx.sim.kills_of(502), 0, "it exited: no kill");
    assert!(fx.sim.never_touched_user());
}

// A second spawn would start a second Claude for one chat: a Default create takes the warm spare's
// pane as it is.
/// A prewarm fixture's spare, started and ready (its id).
fn ready_spare(fx: &MuxFx) -> String {
    let m = &fx.f.manager;
    fx.sim.0.lock().unwrap().boot = Some(idle_screen(""));
    m.touch();
    let running = || m.inner().warm.spare.as_ref().filter(|s| s.proc.is_some()).map(|s| (s.id.clone(), s.launch.clone()));
    let mut spare = None;
    for _ in 0..400 {
        m.tick();
        std::thread::sleep(Duration::from_millis(25));
        spare = running();
        if spare.is_some() {
            break;
        }
    }
    let (spare, launch) = spare.expect("no spare started");
    hook::append(&fx.f.root, &spare, &json!({"event": "SessionStart", "session_id": spare, "launch": launch})).unwrap();
    let ready = (0..400).any(|_| {
        m.tick();
        std::thread::sleep(Duration::from_millis(25));
        m.inner().warm.spare.as_ref().is_some_and(|s| s.ready_at > 0.0)
    });
    assert!(ready, "{}", fx.f.screen(&spare));
    spare
}

fn pane_at(fx: &MuxFx, pane: u64) -> Option<Pane> {
    fx.sim.0.lock().unwrap().panes.iter().find(|p| p.pane_id == pane).cloned()
}

// the user 12-03: the warm spare waits as a tab of the Phone Chats window, next to the chats (not in a
// workspace of its own), and the create that takes it is that same pane, its Claude running on:
// nothing moved, never killed, never a second Claude, the user's tab untouched.
#[test]
fn the_spare_waits_as_a_tab_of_the_phone_chats_window_and_its_create_moves_nothing() {
    let fx = mux_fixture_tuned(|c| c.prewarm = true);
    let m = &fx.f.manager;
    // Another chat's tab already makes up the Phone Chats window (90).
    fx.sim.0.lock().unwrap().panes.push(Pane { pane_id: 170, window_id: 90, tab_id: 170, workspace: WORKSPACE.into(), ..Default::default() });
    let spare = ready_spare(&fx);
    let spawns = fx.sim.verbs("spawn");
    assert_eq!(spawns.len(), 1);
    assert!(spawns[0].windows(2).any(|w| w == ["--window-id", "90"]), "{:?}", spawns[0]);
    assert_eq!(pane_at(&fx, 501).unwrap().workspace, WORKSPACE, "a tab of the Phone Chats window");
    let id = create(&fx);
    assert_eq!(id, spare);
    std::thread::sleep(Duration::from_millis(200));
    assert!(fx.sim.verbs("move-pane-to-new-tab").is_empty(), "already in Phone Chats: nothing moved");
    assert_eq!(pane_at(&fx, 501).unwrap().workspace, WORKSPACE);
    assert_eq!(m.host.pane_of(&pty_name(&id)), Some(501), "the same pane");
    assert_eq!((fx.sim.verbs("spawn").len(), fx.sim.kills_of(501)), (1, 0), "no second Claude, the spare's not killed");
    assert!(fx.sim.never_touched_user());
    m.host.kill_all_local();
}

// A move names a pane by id, and ids are reused across mux runs: only a pane still listed in the
// run it was launched under is ever moved; one already in Phone Chats is left alone; with no
// Phone Chats window the pane gets a new one there (never the user's window).
#[test]
fn a_move_into_phone_chats_takes_only_a_listed_pane_of_its_own_mux_run() {
    let fx = mux_fixture();
    let mux = fx.f.manager.mux().unwrap();
    let generation = mux.generation().unwrap();
    {
        let mut w = fx.sim.0.lock().unwrap();
        w.panes.push(Pane { pane_id: 601, window_id: 961, tab_id: 601, workspace: SPARE_WORKSPACE.into(), ..Default::default() });
        w.panes.push(Pane { pane_id: 602, window_id: 90, tab_id: 602, workspace: WORKSPACE.into(), ..Default::default() });
    }
    assert!(mux.move_to_chats(777, generation).is_err(), "not listed");
    mux.move_to_chats(602, generation).unwrap();
    assert!(fx.sim.verbs("move-pane-to-new-tab").is_empty(), "already there: nothing run");
    fx.sim.0.lock().unwrap().panes.retain(|p| p.pane_id != 602);
    mux.move_to_chats(601, generation).unwrap();
    let moves = fx.sim.verbs("move-pane-to-new-tab");
    assert_eq!(moves.len(), 1);
    assert_eq!(moves[0][2..], ["move-pane-to-new-tab", "--pane-id", "601", "--new-window", "--workspace", WORKSPACE]);
    fx.sim.restart_mux();
    fx.sim.0.lock().unwrap().panes.push(Pane { pane_id: 601, window_id: 961, workspace: SPARE_WORKSPACE.into(), ..Default::default() });
    assert!(mux.move_to_chats(601, generation).is_err(), "another mux run's pane 601");
    assert_eq!(fx.sim.verbs("move-pane-to-new-tab").len(), 1, "nothing more moved");
    assert!(fx.sim.never_touched_user());
}

// The phone list orders chats by `last_active`: stamped only when a turn started, it showed the
// prompt's age, not that of Claude's last reply (times agent, 12-03).
#[test]
fn a_turn_end_stamps_last_active() {
    let fx = mux_fixture();
    let m = &fx.f.manager;
    fx.sim.0.lock().unwrap().boot = Some(idle_screen(""));
    let id = create(&fx);
    fx.f.hook(&id, json!({"event": "SessionStart", "session_id": id}));
    assert!(fx.f.tick_until(&id, "idle"), "{}", fx.f.state(&id));
    fx.f.hook(&id, json!({"event": "UserPromptSubmit"}));
    assert!(fx.f.tick_until(&id, "working"), "{}", fx.f.state(&id));
    let started = m.get(&id).unwrap()["last_active"].as_f64().unwrap();
    fx.f.advance(120);
    fx.f.hook(&id, json!({"event": "Stop"}));
    assert!(fx.f.tick_until(&id, "idle"), "{}", fx.f.state(&id));
    let ended = m.get(&id).unwrap()["last_active"].as_f64().unwrap();
    assert!(ended >= started + 120.0, "turn end not stamped: {started} -> {ended}");
    m.host.kill_all_local();
}

#[test]
fn a_create_adopts_the_warm_spare_pane_without_a_second_spawn() {
    let fx = mux_fixture_tuned(|c| c.prewarm = true);
    let m = &fx.f.manager;
    let spare = ready_spare(&fx);
    assert_eq!(fx.sim.verbs("spawn").len(), 1);
    let id = create(&fx);
    assert_eq!(id, spare, "the spare became the chat");
    assert_eq!(fx.sim.verbs("spawn").len(), 1, "no second spawn");
    assert_eq!(m.host.pane_of(&pty_name(&id)), Some(501), "the spare's pane");
    assert_eq!(fx.sim.kills_of(501), 0);
    assert!(fx.sim.never_touched_user());
    m.host.kill_all_local();
}

// After a mux crash the user's own PC chats come back too, but strictly: only those live in the run
// that died, only once their Claude is gone, once each ever, in their workspace with their own
// config dir. Never a phone chat, a chat still running, one closed before, or one of another run.
#[test]
fn a_mux_restart_resumes_the_users_own_chats_once_in_their_workspace() {
    use crate::cbox::registry::{HookRegistry, tests::rec};
    let fx = mux_fixture();
    let m = &fx.f.manager;
    let reg = Arc::new(HookRegistry::new(fx.f.home.parent().unwrap().join("records")));
    m.mux().unwrap().set_records(reg.clone());
    let cwd = fx.f.home.join("work");
    std::fs::create_dir_all(&cwd).unwrap();
    let write = |sid: &str, pid: u32, mux: Option<(u32, u64)>, chat: Option<&str>| {
        let mut r = rec(sid, pid, Some(100 + pid as u64), Some(170));
        r.cwd = cwd.to_string_lossy().into_owned();
        r.config_dir = Some("C:\\cfg2".into());
        (r.mux_pid, r.mux_created) = (mux.map(|m| m.0), mux.map(|m| m.1));
        r.chat_id = chat.map(str::to_owned);
        reg.write(&r).unwrap();
    };
    let this_run = Some((MUX_PID, 5));
    write("own-lost-1", 3001, this_run, None);
    write("own-alive-1", 3002, this_run, None); // its Claude outlives the mux (not in its tree)
    write("own-closed-1", 3003, this_run, None); // closed by the user before the last check
    write("phone-1", 3004, this_run, Some("chat-1"));
    write("own-other-1", 3005, Some((1, 1)), None); // another mux run
    write("own-nomux-1", 3006, None, None);
    {
        let mut w = fx.sim.0.lock().unwrap();
        for pid in [3001, 3002, 3004, 3005, 3006] {
            w.procs.push((pid, "claude.exe".into(), 100 + pid as u64));
        }
    }
    m.tick(); // the live chats of this run
    assert!(fx.sim.verbs("spawn").is_empty());
    fx.sim.restart_mux();
    fx.sim.0.lock().unwrap().procs.retain(|p| ![3001, 3004, 3005, 3006].contains(&p.0));
    let resumed = (0..100).any(|_| {
        fx.f.advance(1);
        m.tick();
        !fx.sim.verbs("spawn").is_empty()
    });
    assert!(resumed);
    for _ in 0..20 {
        fx.f.advance(1);
        m.tick();
    }
    let spawns = fx.sim.verbs("spawn");
    assert_eq!(spawns.len(), 1, "{spawns:?}");
    // A tab in the user's own window of his workspace (HUB_PANE's window 3), never a window of its own.
    assert!(spawns[0].windows(2).any(|w| w == ["--window-id", "3"]) && !spawns[0].contains(&"--new-window".to_string()), "{:?}", spawns[0]);
    let spec = fx.sim.0.lock().unwrap().specs[0].clone();
    assert_eq!(spec.argv, vec![m.conf.claude_exe.to_string_lossy().into_owned(), "--resume".into(), "own-lost-1".into()]);
    assert_eq!(spec.cwd, cwd);
    assert_eq!(spec.env, vec![("CLAUDE_CONFIG_DIR".to_string(), "C:\\cfg2".to_string())]);
    assert!(spec.env_remove.iter().any(|k| k == hook::LAUNCH_ENV));
    assert!(fx.f.root.join("mux").read_dir().unwrap().flatten().all(|e| !e.path().to_string_lossy().ends_with(".pane.json")),
            "not ours to adopt or sweep");
    // The chat still running is never resumed, however long it is waited for.
    fx.f.advance(700);
    m.tick();
    // The resumed chat runs in the new run; that run dies too: never a second attempt.
    let new_pid = fx.sim.0.lock().unwrap().claude[&501];
    write("own-lost-1", new_pid, Some((MUX_PID + 1, 6)), None);
    {
        let mut w = fx.sim.0.lock().unwrap();
        let created = 77 + new_pid as u64;
        w.procs.retain(|p| p.0 != new_pid);
        w.procs.push((new_pid, "claude.exe".into(), created));
    }
    let mut r = reg.record("own-lost-1").unwrap();
    r.proc_start = Some(77 + new_pid as u64);
    reg.write(&r).unwrap();
    m.tick();
    {
        let mut w = fx.sim.0.lock().unwrap();
        w.procs.retain(|p| p.0 != MUX_PID + 1 && p.0 != new_pid);
        w.procs.push((MUX_PID + 2, wezpane::MUX_EXE.into(), 7));
        w.panes.retain(|p| p.pane_id == HUB_PANE);
    }
    for _ in 0..20 {
        fx.f.advance(1);
        m.tick();
    }
    assert_eq!(fx.sim.verbs("spawn").len(), 1, "never twice");
    assert!(fx.sim.never_touched_user());
}
