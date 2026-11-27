//! The write side of remote control (wave 3 "send"): the real `wezterm cli` runner against a fake
//! `wezterm` shell script (argv, socket env, stdin, the verb guard), the write-target choice
//! (bound to the matched title, pane and WezTerm processes; mux vs the read socket, pane ids per
//! socket), and `submit()` / `deliver()` against a lossy fake pane.
//! Nothing here starts or talks to a real WezTerm.

#[path = "../src/cbox/pidfile.rs"]
mod pidfile;
#[path = "../src/cbox/wezpane.rs"]
mod wezpane;

use std::collections::HashMap;
use std::path::Path;
use std::sync::Mutex;
use std::sync::atomic::{AtomicBool, AtomicUsize, Ordering};
use std::time::Duration;

use pidfile::{ProcInfo, ProcTable};
use wezpane::{Binding, BoxView, CliRunner, Delivered, Key, PaneMark, PaneRef, SendTiming, Transport, TxError, deliver, socket_generation, write_target};

// ------------------------------------------------------------------ the shell shim (unix)

#[cfg(unix)]
mod shim {
    use super::*;

    pub struct Shim {
        pub dir: tempfile::TempDir,
    }

    impl Shim {
        pub fn new() -> Shim {
            let dir = tempfile::tempdir().unwrap();
            let src = Path::new(env!("CARGO_MANIFEST_DIR")).join("tests/fixtures/wezterm-shim/wezterm");
            let to = dir.path().join("wezterm");
            // A symlink, not a copy: writing an executable while another test thread forks
            // leaves the write fd open in that child until it execs, and running the fresh
            // copy then fails with ETXTBSY ("Text file busy"). The fixture is 0755 in git and
            // finds its folder from `dirname "$0"`, which stays this test's own temp dir.
            std::os::unix::fs::symlink(&src, &to).unwrap();
            Shim { dir }
        }
        pub fn cli(&self) -> wezpane::RealCli {
            wezpane::RealCli { exe: self.dir.path().join("wezterm"), timeout: Duration::from_secs(4) }
        }
        pub fn flag(&self, name: &str, on: bool) {
            let p = self.dir.path().join(name);
            if on { std::fs::write(p, "").unwrap() } else { let _ = std::fs::remove_file(p); }
        }
        /// Every call: (SOCK, PANE, argv).
        pub fn calls(&self) -> Vec<(String, String, Vec<String>)> {
            let log = std::fs::read_to_string(self.dir.path().join("calls.log")).unwrap_or_default();
            let mut out = Vec::new();
            for line in log.lines() {
                if line.starts_with("CALL ") {
                    out.push((String::new(), String::new(), Vec::new()));
                } else if let Some(v) = line.strip_prefix("SOCK=") {
                    out.last_mut().unwrap().0 = v.into();
                } else if let Some(v) = line.strip_prefix("PANE=") {
                    out.last_mut().unwrap().1 = v.into();
                } else if let Some(v) = line.strip_prefix("ARG=") {
                    out.last_mut().unwrap().2.push(v.into());
                }
            }
            out
        }
        pub fn stdin(&self, n: usize) -> Option<Vec<u8>> {
            std::fs::read(self.dir.path().join(format!("stdin.{n}"))).ok()
        }
    }
}

#[cfg(unix)]
#[test]
fn the_real_runner_runs_send_text_with_the_socket_and_the_text_on_stdin() {
    let s = shim::Shim::new();
    let cli = s.cli();
    // Our own pane id must never leak into the child (it would pick its own pane).
    // SAFETY: set before any child is spawned by this test; no other test reads it.
    unsafe { std::env::set_var("WEZTERM_PANE", "999") };
    let sock = std::path::PathBuf::from("/run/fake/sock");
    let wez = wezpane::Wez::at(&cli, sock.clone());
    wez.send_text(116, "hi there\nsecond line ünï").unwrap();
    wez.send_keys(116, "\r").unwrap();
    wez.press(116, &[Key::Down, Key::Enter]).unwrap();
    wez.press(116, &[Key::Escape]).unwrap();
    let panes = wez.list().unwrap();
    assert_eq!((panes[0].pane_id, panes[0].title.as_str()), (116, "✳ Home Hub fixes"));
    assert_eq!(wez.get_text(116, 50).unwrap(), ["one", "two"]);
    let calls = s.calls();
    assert_eq!(calls.len(), 6, "{calls:?}");
    for (sock_env, pane_env, _) in &calls {
        assert_eq!((sock_env.as_str(), pane_env.as_str()), ("/run/fake/sock", "unset"));
    }
    let argv = |i: usize| calls[i].2.iter().map(String::as_str).collect::<Vec<_>>();
    // Our own bracketed paste, written raw (`--no-paste`): wezterm's paste path never sees it.
    assert_eq!(argv(0), ["cli", "--no-auto-start", "send-text", "--pane-id", "116", "--no-paste"]);
    assert_eq!(s.stdin(1).unwrap(), "\x1b[200~hi there\nsecond line ünï\x1b[201~".as_bytes());
    assert_eq!(argv(1), ["cli", "--no-auto-start", "send-text", "--pane-id", "116", "--no-paste"]);
    assert_eq!(s.stdin(2).unwrap(), b"\r");
    assert_eq!(s.stdin(3).unwrap(), b"\x1b[B\r");
    assert_eq!(s.stdin(4).unwrap(), b"\x1b");
    assert_eq!(argv(4), ["cli", "--no-auto-start", "list", "--format", "json"]);
    assert_eq!(argv(5)[..5], ["cli", "--no-auto-start", "get-text", "--pane-id", "116"]);
}

#[cfg(unix)]
#[test]
fn the_real_runner_guards_verbs_and_reports_failures_honestly() {
    let s = shim::Shim::new();
    let cli = s.cli();
    // Never: focus, spawn, retitle, kill, split; never without --no-auto-start (it would start
    // a WezTerm on the user's desktop).
    for args in [
        &["cli", "--no-auto-start", "activate-pane", "--pane-id", "1"][..],
        &["cli", "--no-auto-start", "activate-tab", "--tab-id", "1"],
        &["cli", "--no-auto-start", "spawn"],
        &["cli", "--no-auto-start", "set-tab-title", "x"],
        &["cli", "--no-auto-start", "kill-pane", "--pane-id", "1"],
        &["cli", "send-text", "--pane-id", "1"],
        &["send-text", "--pane-id", "1"],
    ] {
        let e = cli.run_input(Path::new("/guards/sock"), args, b"x").unwrap_err();
        assert!(wezpane::surely_unsent(&e), "{args:?}: {e}");
        let e = cli.run(Path::new("/guards/sock"), args).unwrap_err();
        assert!(wezpane::surely_unsent(&e), "{args:?}: {e}");
    }
    assert!(s.calls().is_empty(), "the shim never ran");
    // A socket that refuses: an error, but not a sure "nothing written" (the phone gets a
    // failure, never an automatic retype).
    s.flag("fail", true);
    let e = wezpane::Wez::at(&cli, "/guards/sock".into()).send_text(1, "x").unwrap_err();
    assert!(e.contains("failed to connect") && !wezpane::surely_unsent(&e), "{e}");
    s.flag("fail", false);
    // A hung CLI is killed at the timeout.
    s.flag("hang", true);
    let quick = wezpane::RealCli { exe: s.dir.path().join("wezterm"), timeout: Duration::from_millis(300) };
    let e = wezpane::Wez::at(&quick, "/guards/sock".into()).send_keys(1, "\x1b").unwrap_err();
    assert!(e.contains("timed out") && !wezpane::surely_unsent(&e), "{e}");
    // A missing exe never started: surely nothing written.
    let gone = wezpane::RealCli { exe: s.dir.path().join("nope"), timeout: Duration::from_secs(1) };
    assert!(wezpane::surely_unsent(&wezpane::Wez::at(&gone, "/guards/sock".into()).send_text(1, "x").unwrap_err()));
}

// ------------------------------------------------------------------ write target

/// (pid, name, created) rows.
struct Procs(Vec<(u32, &'static str, u64)>);

impl ProcTable for Procs {
    fn processes(&self) -> Vec<ProcInfo> {
        self.0.iter().map(|(pid, n, _)| ProcInfo { pid: *pid, ppid: 1, name: (*n).into() }).collect()
    }
    fn created(&self, pid: u32) -> Option<u64> {
        self.0.iter().find(|r| r.0 == pid).map(|r| r.2)
    }
}

/// Two sockets with their own pane ids; list/get-text only.
#[derive(Default)]
struct Sockets {
    /// socket file name → [(pane id, title, screen)]
    panes: HashMap<String, Vec<(u64, String, String)>>,
    /// socket file name → lists refused before one works
    refuse: Mutex<HashMap<String, usize>>,
    lists: AtomicUsize,
}

impl Sockets {
    fn add(&mut self, sock: &str, id: u64, title: &str, screen: &str) {
        self.panes.entry(sock.into()).or_default().push((id, title.into(), screen.into()));
    }
}

impl CliRunner for Sockets {
    fn run(&self, socket: &Path, args: &[&str]) -> Result<String, String> {
        wezpane::check_args(args)?;
        let name = socket.file_name().unwrap().to_string_lossy().into_owned();
        if let Some(n) = self.refuse.lock().unwrap().get_mut(&name).filter(|n| **n > 0) {
            *n -= 1;
            return Err("wezterm: exit Some(1): failed to connect".into());
        }
        let panes = self.panes.get(&name).ok_or("no socket")?;
        match args[2] {
            "list" => {
                self.lists.fetch_add(1, Ordering::SeqCst);
                let v: Vec<_> = panes.iter().map(|(id, t, _)| serde_json::json!({"pane_id": id, "tab_id": id, "window_id": 1, "title": t, "size": {"rows": 40, "cols": 80}})).collect();
                Ok(serde_json::to_string(&v).unwrap())
            }
            "get-text" => {
                let id: u64 = args[4].parse().unwrap();
                panes.iter().find(|p| p.0 == id).map(|p| p.2.clone()).ok_or("no pane".into())
            }
            v => panic!("unexpected verb {v}"),
        }
    }
}

const SCREEN: &str = "● Ran the tests\n  42 passed\n────\n❯ \n────\n  ? for shortcuts\n";

fn wez_home(mux_sock: bool) -> tempfile::TempDir {
    let home = tempfile::tempdir().unwrap();
    let dir = wezpane::wez_dir(home.path());
    std::fs::create_dir_all(&dir).unwrap();
    if mux_sock {
        std::fs::write(dir.join("sock"), "").unwrap();
    }
    home
}

fn gui(home: &Path) -> PaneRef {
    PaneRef { socket: wezpane::wez_dir(home).join("gui-sock-50084"), pane: 1 }
}

fn mux_up() -> Procs {
    Procs(vec![(50084, "wezterm-gui.exe", 101), (11488, "wezterm-mux-server.exe", 100)])
}

/// The chat bound to GUI pane 1 titled "Home Hub fixes", with the processes `procs` shows now.
fn bound(home: &Path, procs: &Procs) -> Binding {
    let read = gui(home);
    let read_gen = socket_generation(procs, &read.socket);
    let mux_gen = wezpane::mux_socket(home, procs).and_then(|m| socket_generation(procs, &m));
    // The mux pane bound at discovery: 116 (as `writes_go_to_the_one_mux_pane…` lists it).
    let mux = mux_gen.map(|_| (116, PaneMark::default()));
    Binding { read, title: "Home Hub fixes".into(), read_gen, mux_gen, read_mark: PaneMark::default(), mux }
}

fn code(e: &str) -> &str {
    wezpane::refusal_code(e).unwrap_or("(not a refusal)")
}

#[test]
fn writes_go_to_the_one_mux_pane_with_the_title_under_its_own_id() {
    let home = wez_home(true);
    let mut s = Sockets::default();
    s.add("gui-sock-50084", 1, "✳ Home Hub fixes", SCREEN);
    s.add("gui-sock-50084", 2, "✳ Other", "x\ny\nz\n");
    s.add("sock", 116, "⠂ Home Hub fixes", SCREEN);
    s.add("sock", 117, "✳ Other", "x\ny\nz\n");
    let up = mux_up();
    let t = write_target(home.path(), &up, &s, &bound(home.path(), &up)).unwrap();
    assert_eq!(t.at, PaneRef { socket: wezpane::wez_dir(home.path()).join("sock"), pane: 116 });
    assert_eq!(t.cols, Some(80), "the pane's width, as both sockets list it");
}

/// F2: every write is bound to what was matched (title, pane, WezTerm processes); any doubt =
/// refused, never a fallback guess.
#[test]
fn a_write_is_refused_whenever_its_binding_does_not_hold() {
    let home = wez_home(true);
    let base = |mux: &[(u64, &str)]| {
        let mut s = Sockets::default();
        s.add("gui-sock-50084", 1, "✳ Home Hub fixes", SCREEN);
        for (id, t) in mux {
            s.add("sock", *id, t, SCREEN);
        }
        s
    };
    let up = mux_up();
    let b = bound(home.path(), &up);
    // Two mux panes with the title.
    let s = base(&[(116, "✳ Home Hub fixes"), (120, "✳ Home Hub fixes")]);
    assert_eq!(code(&write_target(home.path(), &up, &s, &b).unwrap_err()), "tab_changed");
    // No mux pane with it: the bound one is gone (fx-send2 F4).
    let s = base(&[(117, "✳ Other")]);
    assert_eq!(code(&write_target(home.path(), &up, &s, &b).unwrap_err()), "pane_gone");
    // The bound mux pane shows another title; the chat's title is on another mux pane (fx-send2
    // F4: never followed there).
    let s = base(&[(116, "✳ Other"), (130, "✳ Home Hub fixes")]);
    assert_eq!(code(&write_target(home.path(), &up, &s, &b).unwrap_err()), "tab_changed");
    // A mux started since the chat was bound without one.
    let s = base(&[(116, "✳ Home Hub fixes")]);
    let mux_since = Binding { mux: None, ..b.clone() };
    assert_eq!(code(&write_target(home.path(), &up, &s, &mux_since).unwrap_err()), "tab_changed");
    // The bound panes' folder / tty as listed then differ now (fx-send2 F4).
    let other_tty = Binding { mux: Some((116, PaneMark { cwd: String::new(), tty: Some("/dev/pts/3".into()) })), ..b.clone() };
    assert_eq!(code(&write_target(home.path(), &up, &s, &other_tty).unwrap_err()), "tab_changed");
    let other_cwd = Binding { read_mark: PaneMark { cwd: "file:///C:/elsewhere".into(), tty: None }, ..b.clone() };
    assert_eq!(code(&write_target(home.path(), &up, &s, &other_cwd).unwrap_err()), "tab_changed");
    assert_eq!(write_target(home.path(), &up, &s, &b).unwrap().at.pane, 116, "the same binding holds");
    // The title is on two panes of the read socket.
    let mut s = base(&[(116, "✳ Home Hub fixes")]);
    s.add("gui-sock-50084", 3, "✳ Home Hub fixes", SCREEN);
    assert_eq!(code(&write_target(home.path(), &up, &s, &b).unwrap_err()), "tab_changed");
    // The bound pane shows another title now.
    let mut s = Sockets::default();
    s.add("gui-sock-50084", 1, "✳ Something else", SCREEN);
    assert_eq!(code(&write_target(home.path(), &up, &s, &b).unwrap_err()), "tab_changed");
    // The GUI restarted (same pid, another process) or the mux did.
    let s = base(&[(116, "✳ Home Hub fixes")]);
    let gui_again = Procs(vec![(50084, "wezterm-gui.exe", 999), (11488, "wezterm-mux-server.exe", 100)]);
    assert_eq!(code(&write_target(home.path(), &gui_again, &s, &b).unwrap_err()), "tab_changed");
    let mux_again = Procs(vec![(50084, "wezterm-gui.exe", 101), (12000, "wezterm-mux-server.exe", 500)]);
    assert_eq!(code(&write_target(home.path(), &mux_again, &s, &b).unwrap_err()), "tab_changed");
    // A mux that was not there when the tab was matched.
    let no_mux_then = Binding { mux_gen: None, ..b.clone() };
    assert_eq!(code(&write_target(home.path(), &up, &s, &no_mux_then).unwrap_err()), "tab_changed");
    // No title to bind by.
    let untitled = Binding { title: " ".into(), ..b.clone() };
    assert_eq!(code(&write_target(home.path(), &up, &s, &untitled).unwrap_err()), "tab_changed");
    // Nothing was proven about the read socket's process.
    let unknown = Binding { read_gen: None, ..b.clone() };
    assert_eq!(code(&write_target(home.path(), &up, &s, &unknown).unwrap_err()), "tab_changed");
}

#[test]
fn without_a_mux_the_bound_read_pane_is_the_target_and_a_silent_mux_refuses() {
    let read_only_gui = Procs(vec![(50084, "wezterm-gui.exe", 101)]);
    let home = wez_home(false);
    let mut s = Sockets::default();
    s.add("gui-sock-50084", 1, "✳ Home Hub fixes", SCREEN);
    assert_eq!(write_target(home.path(), &read_only_gui, &s, &bound(home.path(), &read_only_gui)).unwrap().at, gui(home.path()));
    // A stale sock file without a mux server process.
    let home = wez_home(true);
    assert_eq!(write_target(home.path(), &read_only_gui, &s, &bound(home.path(), &read_only_gui)).unwrap().at, gui(home.path()));
    // The mux refuses to list: refused, never the read pane instead (fx-send2 F4).
    let up = mux_up();
    s.add("sock", 116, "✳ Home Hub fixes", SCREEN);
    s.refuse.lock().unwrap().insert("sock".into(), 5);
    assert_eq!(code(&write_target(home.path(), &up, &s, &bound(home.path(), &up)).unwrap_err()), "pc_unreachable");
}

#[test]
fn a_gone_pane_or_a_refusing_read_socket_is_an_error_and_nothing_is_written() {
    let home = wez_home(false);
    let procs = Procs(vec![(50084, "wezterm-gui.exe", 101)]);
    let b = bound(home.path(), &procs);
    let mut s = Sockets::default();
    s.add("gui-sock-50084", 2, "✳ Other", SCREEN);
    assert_eq!(code(&write_target(home.path(), &procs, &s, &b).unwrap_err()), "pane_gone");
    s.add("gui-sock-50084", 1, "✳ Home Hub fixes", SCREEN);
    s.refuse.lock().unwrap().insert("gui-sock-50084".into(), 1);
    assert_eq!(code(&write_target(home.path(), &procs, &s, &b).unwrap_err()), "pc_unreachable");
    // The socket works again on the next try.
    assert_eq!(write_target(home.path(), &procs, &s, &b).unwrap().at, gui(home.path()));
}

// ------------------------------------------------------------------ submit / deliver vs a lossy pane

/// A pane where Claude's box is one line `BOX:<content>`; misbehaves as told.
#[derive(Default)]
struct Pane {
    content: Mutex<String>,
    /// `Some(n)`: the paste shows after n more screen reads; `None` = shows at once.
    show_after: Mutex<Option<usize>>,
    pending: Mutex<String>,
    never_shows: bool,
    swallow: AtomicUsize,
    records: bool,
    acked: AtomicBool,
    unreadable: AtomicBool,
    refuse_paste: bool,
    break_paste: bool,
    dialog: AtomicBool,
    /// verify() answers Err from this call on (1 = the first).
    moved_at: Option<usize>,
    verifies: AtomicUsize,
    pastes: Mutex<Vec<String>>,
    keys: Mutex<Vec<Key>>,
}

impl Pane {
    fn claude() -> Pane {
        Pane { records: true, ..Pane::default() }
    }
}

impl Transport for Pane {
    fn write_paste(&self, text: &str) -> Result<(), TxError> {
        if self.refuse_paste {
            return Err(TxError::Refused("refused: wezterm: no such file".into()));
        }
        self.pastes.lock().unwrap().push(text.into());
        if self.break_paste {
            return Err(TxError::Failed("wezterm: timed out".into()));
        }
        if self.never_shows {
            return Ok(());
        }
        let shown = format!("{}{text}", self.content.lock().unwrap());
        if self.show_after.lock().unwrap().is_some() {
            *self.pending.lock().unwrap() = shown;
        } else {
            *self.content.lock().unwrap() = shown;
        }
        Ok(())
    }
    fn write_keys(&self, keys: &[Key]) -> Result<(), TxError> {
        for k in keys {
            self.keys.lock().unwrap().push(*k);
            if *k == Key::Enter {
                if self.swallow.load(Ordering::SeqCst) > 0 {
                    self.swallow.fetch_sub(1, Ordering::SeqCst);
                    continue;
                }
                let mut c = self.content.lock().unwrap();
                if !c.is_empty() {
                    c.clear();
                    if self.records {
                        self.acked.store(true, Ordering::SeqCst);
                    }
                }
            }
        }
        Ok(())
    }
    fn screen(&self, _n: usize) -> Vec<String> {
        if self.unreadable.load(Ordering::SeqCst) {
            return vec![];
        }
        let mut after = self.show_after.lock().unwrap();
        if let Some(n) = after.as_mut() {
            if *n == 0 && !self.pending.lock().unwrap().is_empty() {
                *self.content.lock().unwrap() = std::mem::take(&mut *self.pending.lock().unwrap());
                *after = None;
            } else if !self.pending.lock().unwrap().is_empty() {
                *n -= 1;
            }
        }
        if self.dialog.load(Ordering::SeqCst) {
            return vec!["Do you want to proceed?".into(), "❯ 1. Yes".into()];
        }
        vec!["● earlier output".into(), format!("BOX:{}", self.content.lock().unwrap())]
    }
    fn verify(&self) -> Result<(), String> {
        let n = self.verifies.fetch_add(1, Ordering::SeqCst) + 1;
        match self.moved_at {
            Some(at) if n >= at => Err(wezpane::refusal("tab_changed", "the tab moved")),
            _ => Ok(()),
        }
    }
}

fn reader(screen: &str, text: Option<&str>) -> BoxView {
    if screen.contains("Do you want to proceed?") {
        return BoxView::Dialog;
    }
    let Some(b) = screen.lines().last().and_then(|l| l.strip_prefix("BOX:")) else { return BoxView::Unclear };
    match text {
        _ if b.is_empty() => BoxView::Empty,
        _ if b == "?" => BoxView::Unverified,
        Some(t) if b == t => BoxView::Shows,
        _ => BoxView::Draft,
    }
}

fn timing() -> SendTiming {
    SendTiming {
        poll: Duration::from_millis(5),
        unclear_wait: Duration::from_millis(60),
        show_wait: Duration::from_millis(150),
        ack_wait: Duration::from_millis(300),
    }
}

fn run(p: &Pane, text: &str) -> (Delivered, usize) {
    let typed = AtomicUsize::new(0);
    let d = deliver(p, &reader, text, &timing(), &mut || p.acked.load(Ordering::SeqCst), &mut || {
        typed.fetch_add(1, Ordering::SeqCst);
    });
    (d, typed.load(Ordering::SeqCst))
}

#[test]
fn deliver_pastes_once_enters_once_and_waits_for_the_record() {
    let p = Pane::claude();
    assert_eq!(run(&p, "hello"), (Delivered::Yes, 1));
    assert_eq!((p.pastes.lock().unwrap().clone(), p.keys.lock().unwrap().clone()), (vec!["hello".to_string()], vec![Key::Enter]));
}

#[test]
fn deliver_waits_out_a_slow_redraw() {
    let p = Pane::claude();
    *p.show_after.lock().unwrap() = Some(6);
    assert_eq!(run(&p, "slow").0, Delivered::Yes);
    assert_eq!(p.pastes.lock().unwrap().len(), 1);
}

#[test]
fn deliver_never_types_into_a_draft_a_dialog_an_unclear_box_or_an_unreadable_pane() {
    let p = Pane::claude();
    *p.content.lock().unwrap() = "the user's half sentence".into();
    assert_eq!(run(&p, "hi"), (Delivered::NotTyped(wezpane::NOT_DRAFT.into()), 0));
    let p = Pane::claude();
    *p.content.lock().unwrap() = "?".into();
    assert_eq!(run(&p, "hi"), (Delivered::NotTyped(wezpane::NOT_UNVERIFIED.into()), 0));
    let p = Pane::claude();
    p.dialog.store(true, Ordering::SeqCst);
    assert_eq!(run(&p, "hi"), (Delivered::NotTyped(wezpane::NOT_DIALOG.into()), 0));
    let p = Pane::claude();
    p.unreadable.store(true, Ordering::SeqCst);
    let (d, typed) = run(&p, "hi");
    assert!(matches!(d, Delivered::NotTyped(_)) && typed == 0, "{d:?}");
    assert!(p.pastes.lock().unwrap().is_empty() && p.keys.lock().unwrap().is_empty());
}

#[test]
fn deliver_fails_without_enter_when_the_paste_never_shows() {
    let p = Pane { never_shows: true, ..Pane::claude() };
    assert_eq!(run(&p, "lost"), (Delivered::Failed(wezpane::FAIL_NOT_SEEN.into()), 1));
    assert!(p.keys.lock().unwrap().is_empty());
}

/// F4: one Enter, never a second (it could submit what the user typed meanwhile).
#[test]
fn deliver_never_presses_enter_twice() {
    let p = Pane::claude();
    p.swallow.store(1, Ordering::SeqCst);
    assert_eq!(run(&p, "again"), (Delivered::Failed(wezpane::FAIL_UNCONFIRMED.into()), 1));
    assert_eq!((p.pastes.lock().unwrap().len(), p.keys.lock().unwrap().clone()), (1, vec![Key::Enter]));
}

#[test]
fn deliver_without_a_record_is_unconfirmed_never_retyped() {
    let p = Pane { records: false, ..Pane::claude() };
    assert_eq!(run(&p, "maybe"), (Delivered::Failed(wezpane::FAIL_UNCONFIRMED.into()), 1));
    assert_eq!((p.pastes.lock().unwrap().len(), p.keys.lock().unwrap().len()), (1, 1));
}

/// F2/F4: the target is checked right before the paste and again right before Enter.
#[test]
fn submit_checks_the_tab_before_the_paste_and_before_enter() {
    let p = Pane { moved_at: Some(1), ..Pane::claude() };
    let (d, typed) = run(&p, "x");
    assert!(matches!(&d, Delivered::NotTyped(e) if e.starts_with("refused: tab_changed")) && typed == 0, "{d:?}");
    assert!(p.pastes.lock().unwrap().is_empty());
    let p = Pane { moved_at: Some(2), ..Pane::claude() };
    assert_eq!(run(&p, "x"), (Delivered::Failed(wezpane::FAIL_NO_ENTER.into()), 1));
    assert_eq!((p.pastes.lock().unwrap().len(), p.keys.lock().unwrap().len()), (1, 0), "pasted, no Enter");
}

/// F1: the caller records the id before the paste; no record, no paste.
#[test]
fn submit_types_nothing_when_the_caller_cannot_record_it() {
    let p = Pane::claude();
    let r = wezpane::submit(&p, &reader, "x", &timing(), &mut || false, &mut || {});
    assert!(matches!(r, wezpane::Submitted::Stopped(Delivered::NotTyped(ref e)) if e == wezpane::NOT_RECORDED), "{r:?}");
    assert!(p.pastes.lock().unwrap().is_empty());
}

/// F1: a slash command's ack may be its text leaving the box; await_ack never presses anything.
#[test]
fn await_ack_takes_the_box_leaving_only_when_asked_and_presses_nothing() {
    let p = Pane::claude();
    assert_eq!(wezpane::await_ack(&p, &reader, "/help", &timing(), &mut || false, true), Delivered::Yes);
    assert_eq!(wezpane::await_ack(&p, &reader, "plain", &timing(), &mut || false, false), Delivered::Failed(wezpane::FAIL_UNCONFIRMED.into()));
    *p.content.lock().unwrap() = "/help".into();
    assert_eq!(wezpane::await_ack(&p, &reader, "/help", &timing(), &mut || false, true), Delivered::Failed(wezpane::FAIL_UNCONFIRMED.into()));
    assert!(p.keys.lock().unwrap().is_empty() && p.pastes.lock().unwrap().is_empty());
}

#[test]
fn deliver_stops_when_the_pane_goes_or_someone_types_along() {
    // The tab goes after the paste: no Enter.
    struct Gone(Pane);
    impl Transport for Gone {
        fn write_paste(&self, t: &str) -> Result<(), TxError> {
            let r = self.0.write_paste(t);
            self.0.unreadable.store(true, Ordering::SeqCst);
            r
        }
        fn write_keys(&self, k: &[Key]) -> Result<(), TxError> {
            self.0.write_keys(k)
        }
        fn screen(&self, n: usize) -> Vec<String> {
            self.0.screen(n)
        }
    }
    let g = Gone(Pane::claude());
    let d = deliver(&g, &reader, "bye", &timing(), &mut || false, &mut || {});
    assert_eq!(d, Delivered::Failed(wezpane::FAIL_NO_ENTER.into()));
    assert!(g.0.keys.lock().unwrap().is_empty());
    // the user types a letter right after our paste: mixed text, no Enter.
    struct Mixed(Pane);
    impl Transport for Mixed {
        fn write_paste(&self, t: &str) -> Result<(), TxError> {
            let r = self.0.write_paste(t);
            self.0.content.lock().unwrap().push('k');
            r
        }
        fn write_keys(&self, k: &[Key]) -> Result<(), TxError> {
            self.0.write_keys(k)
        }
        fn screen(&self, n: usize) -> Vec<String> {
            self.0.screen(n)
        }
    }
    let m = Mixed(Pane::claude());
    let d = deliver(&m, &reader, "mine", &timing(), &mut || false, &mut || {});
    assert_eq!(d, Delivered::Failed(wezpane::FAIL_MIXED.into()));
    assert!(m.0.keys.lock().unwrap().is_empty());
}

#[test]
fn deliver_reports_a_refused_paste_as_untyped_and_a_broken_one_as_unconfirmed() {
    let p = Pane { refuse_paste: true, ..Pane::claude() };
    let (d, typed) = run(&p, "x");
    assert!(matches!(&d, Delivered::NotTyped(e) if wezpane::surely_unsent(e)) && typed == 0, "{d:?}");
    let p = Pane { break_paste: true, ..Pane::claude() };
    assert_eq!(run(&p, "x").0, Delivered::Failed(wezpane::FAIL_UNCONFIRMED.into()));
    assert!(p.keys.lock().unwrap().is_empty());
}

#[test]
fn keys_map_to_the_same_bytes_as_the_box_keys_endpoint() {
    let want: [(&str, &[u8]); 7] = [("Enter", b"\r"), ("Escape", b"\x1b"), ("Tab", b"\t"), ("BTab", b"\x1b[Z"), ("Up", b"\x1b[A"), ("Down", b"\x1b[B"), ("3", b"3")];
    for (name, bytes) in want {
        assert_eq!(Key::from_name(name).unwrap().bytes(), bytes, "{name}");
    }
    assert_eq!(Key::from_name("C-c"), None, "never Ctrl-C into the user's chat");
    assert_eq!(Key::from_name("0"), None);
}

// ------------------------------------------------------------------ the real runner: deadlines, gate, text hygiene, styles

#[cfg(unix)]
fn quick(s: &shim::Shim, ms: u64) -> wezpane::RealCli {
    wezpane::RealCli { exe: s.dir.path().join("wezterm"), timeout: Duration::from_millis(ms) }
}

#[cfg(unix)]
#[test]
fn the_real_runner_returns_by_its_deadline_when_a_grandchild_holds_the_pipes() {
    use std::time::Instant;
    let s = shim::Shim::new();
    s.flag("orphan", true);
    let cli = quick(&s, 600);
    let wez = wezpane::Wez::at(&cli, "/orphan/sock".into());
    // send-text exited 0: Ok at once, even though a grandchild keeps its pipes for 3 s.
    let t = Instant::now();
    wez.send_text(1, "hello").unwrap();
    assert!(t.elapsed() < Duration::from_millis(1600), "{:?}", t.elapsed());
    // A read whose stdout never reaches EOF: an error by the deadline, never a hang.
    let t = Instant::now();
    let e = wez.get_text(1, 10).unwrap_err();
    assert!(t.elapsed() < Duration::from_millis(1600) && e.contains("not collected"), "{:?} {e}", t.elapsed());
    // A hung child with an orphan on its pipes: killed, no blocking wait, no pipe join.
    s.flag("hang", true);
    let t = Instant::now();
    let e = wez.send_keys(2, "\r").unwrap_err();
    assert!(t.elapsed() < Duration::from_millis(1600), "{:?}", t.elapsed());
    assert!(e.contains("timed out") && !wezpane::surely_unsent(&e), "may have reached the pane: {e}");
    assert_eq!(s.calls().len(), 3);
}

#[cfg(unix)]
#[test]
fn a_second_call_with_the_same_key_is_refused_while_the_first_hangs() {
    use std::time::Instant;
    let s = shim::Shim::new();
    s.flag("hang", true);
    let first = std::thread::scope(|sc| {
        let a = sc.spawn(|| wezpane::Wez::at(&quick(&s, 1500), "/same-key/sock".into()).get_text(7, 10));
        let t = Instant::now();
        while s.calls().is_empty() && t.elapsed() < Duration::from_secs(2) {
            std::thread::sleep(Duration::from_millis(10));
        }
        assert_eq!(s.calls().len(), 1, "the first call is running");
        let e = wezpane::Wez::at(&quick(&s, 300), "/same-key/sock".into()).get_text(7, 10).unwrap_err();
        assert!(wezpane::surely_unsent(&e) && e.contains("same call"), "{e}");
        assert_eq!(s.calls().len(), 1, "the shim never ran twice");
        a.join().unwrap()
    });
    assert!(first.unwrap_err().contains("timed out"));
}

#[cfg(unix)]
#[test]
fn a_caller_deadline_caps_the_call_and_a_past_one_is_refused_before_spawning() {
    use std::time::Instant;
    let s = shim::Shim::new();
    let cli = s.cli(); // own timeout 4 s
    let sock = Path::new("/deadline/sock");
    let list = ["cli", "--no-auto-start", "list", "--format", "json"];
    let send = ["cli", "--no-auto-start", "send-text", "--pane-id", "1", "--no-paste"];
    let e = cli.run_by(sock, &list, Instant::now()).unwrap_err();
    assert!(wezpane::surely_unsent(&e), "{e}");
    let e = cli.run_input_by(sock, &send, b"\r", Instant::now()).unwrap_err();
    assert!(wezpane::surely_unsent(&e), "{e}");
    assert!(s.calls().is_empty(), "nothing spawned");
    // An earlier caller deadline wins over the runner's own timeout.
    s.flag("hang", true);
    let t = Instant::now();
    let e = cli.run_by(sock, &list, Instant::now() + Duration::from_millis(300)).unwrap_err();
    assert!(e.contains("timed out") && t.elapsed() < Duration::from_millis(1300), "{:?} {e}", t.elapsed());
    s.flag("hang", false);
    assert!(cli.run_by(sock, &list, Instant::now() + Duration::from_secs(3)).unwrap().contains("pane_id"));
}

#[cfg(unix)]
#[test]
fn send_text_is_our_own_bracketed_paste_with_lf_newlines_only() {
    let s = shim::Shim::new();
    let cli = s.cli();
    wezpane::Wez::at(&cli, "/paste/sock".into()).send_text(5, "a\r\nb\rc\td").unwrap();
    let calls = s.calls();
    assert_eq!(calls.len(), 1);
    assert_eq!(calls[0].2, ["cli", "--no-auto-start", "send-text", "--pane-id", "5", "--no-paste"]);
    assert_eq!(s.stdin(1).unwrap(), b"\x1b[200~a\nb\nc\td\x1b[201~", "never a CR (Enter under ConPTY)");
}

#[cfg(unix)]
#[test]
fn send_text_refuses_terminal_controls_and_runs_nothing() {
    let s = shim::Shim::new();
    let cli = s.cli();
    let wez = wezpane::Wez::at(&cli, "/controls/sock".into());
    for text in ["end paste\x1b[201~\r", "esc \x1b", "bell\x07", "nel\u{85}", "csi\u{9b}", "del\x7f", "nul\0", "bs\x08"] {
        let e = wez.send_text(1, text).unwrap_err();
        assert!(wezpane::surely_unsent(&e), "{text:?}: {e}");
    }
    assert!(s.calls().is_empty(), "the shim never ran");
    assert_eq!(wezpane::clean_text("a\r\nb\rc\td ü✳").unwrap(), "a\nb\nc\td ü✳");
    assert!(wezpane::clean_text("x\u{80}").is_err());
    assert!(wezpane::clean_text("x\u{a0}").is_ok(), "NBSP is text, not C1");
}

#[cfg(unix)]
#[test]
fn send_keys_takes_only_bytes_from_the_key_map() {
    let s = shim::Shim::new();
    let cli = s.cli();
    let wez = wezpane::Wez::at(&cli, "/keys/sock".into());
    wez.send_keys(1, "\x1b[A\x1b[Z\x1b\r\t1y9n").unwrap();
    for keys in ["x", "0", "\x03", "\x1b[200~hi\x1b[201~", "\x1b[1;5R", "\r\n", "Y"] {
        let e = wez.send_keys(1, keys).unwrap_err();
        assert!(wezpane::surely_unsent(&e), "{keys:?}: {e}");
    }
    assert_eq!(s.calls().len(), 1);
    assert_eq!(s.stdin(1).unwrap(), b"\x1b[A\x1b[Z\x1b\r\t1y9n");
}

#[cfg(unix)]
#[test]
fn get_text_styled_keeps_the_escapes_and_styled_cells_reads_dim_and_inverse() {
    let s = shim::Shim::new();
    let cli = s.cli();
    let lines = wezpane::Wez::at(&cli, "/styled/sock".into()).get_text_styled(3, 50).unwrap();
    assert_eq!(lines, ["one", "\x1b[2mdim\x1b[0m plain", "\x1b[7minv\x1b[27m x"], "the blank styled tail line is dropped");
    assert_eq!(s.calls()[0].2, ["cli", "--no-auto-start", "get-text", "--pane-id", "3", "--escapes"]);
    assert_eq!(wezpane::Wez::at(&cli, "/styled/sock".into()).get_text_styled(3, 1).unwrap(), ["\x1b[7minv\x1b[27m x"]);
    let cells = wezpane::styled_cells(&lines[1]);
    let text: String = cells.iter().map(|c| c.ch).collect();
    assert_eq!(text, "dim plain");
    assert!(cells[..3].iter().all(|c| c.dim && !c.inverse) && cells[3..].iter().all(|c| !c.dim && !c.inverse), "{cells:?}");
    let cells = wezpane::styled_cells(&lines[2]);
    assert!(cells[..3].iter().all(|c| c.inverse && !c.dim) && cells[3..].iter().all(|c| !c.inverse), "{cells:?}");
    assert_eq!(wezpane::plain(&lines[2]), "inv x");
}

#[test]
fn plain_and_styled_cells_parse_sgr_osc_and_other_sequences() {
    use wezpane::{Cell, plain, styled_cells};
    assert_eq!(plain("\x1b]0;title\x07a\x1b]8;;http://x\x1b\\b\x1b(Bc\x1b[38:2::1:2:3mz\x1b[?25l\x1b7!"), "abcz!");
    let style = |s: &str| styled_cells(s).into_iter().map(|Cell { ch, dim, inverse }| (ch, dim, inverse)).collect::<Vec<_>>();
    assert_eq!(
        style("\x1b[38;2;1;2;3;2mX\x1b[1mY\x1b[2;7mZ\x1b[mW\x1b[48;5;2;7mV\x1b[0;38;5;2mU\x1b[2m\x1b[22mT"),
        [('X', true, false), ('Y', false, false), ('Z', true, true), ('W', false, false), ('V', false, true), ('U', false, false), ('T', false, false)],
        "38;2;r;g;b and 48;5;n consume their args"
    );
    assert_eq!(style("\x1b[38:5:2m\x1b[2;38:2::1:2:3;7mA\x1b[27mB"), [('A', true, true), ('B', true, false)], "colon forms are one token");
    assert_eq!(style("\x1b[>4;2mA\x1b]2;x\x07B"), [('A', false, false), ('B', false, false)], "private-marker CSI and OSC are not SGR");
}
