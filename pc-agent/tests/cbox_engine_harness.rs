//! Self-tests of the cbox session-engine harness: the fake `claude` (fixtures/cbox/fake/claude_v2.py)
//! and the fake `wezterm` (fixtures/cbox/fake/wezterm_shim.py). They check that the fakes publish
//! state the way the real ones do (pid file, transcript, hooks, screen) and are as lossy as reality
//! when asked (late transcript rows, stale pid files, torn screens, redraw garbage on resize), using
//! the real parsers (pidfile::parse, prompts::classify) so the engine tests can trust them.
#![cfg(unix)]
#![allow(dead_code)]

#[path = "../src/cbox/model.rs"]
mod model;
#[path = "../src/cbox/pidfile.rs"]
mod pidfile;
#[path = "../src/cbox/prompts.rs"]
mod prompts;

use std::io::{Read, Write};
use std::path::{Path, PathBuf};
use std::process::{Child, Command, Stdio};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

use portable_pty::{CommandBuilder, PtySize, native_pty_system};
use prompts::Screen;
use serde_json::Value;

const CHAT: &str = "c0ffee01";

fn fake_dir() -> PathBuf {
    Path::new(env!("CARGO_MANIFEST_DIR")).join("tests/fixtures/cbox/fake")
}
fn fake() -> PathBuf {
    fake_dir().join("claude_v2.py")
}
fn shim() -> PathBuf {
    fake_dir().join("wezterm_shim.py")
}

/// Poll `f` every 10 ms until it returns Some, or panic after `ms`.
fn wait<T>(ms: u64, what: &str, mut f: impl FnMut() -> Option<T>) -> T {
    let end = Instant::now() + Duration::from_millis(ms);
    loop {
        if let Some(v) = f() {
            return v;
        }
        if Instant::now() > end {
            panic!("timed out after {ms} ms waiting for: {what}");
        }
        std::thread::sleep(Duration::from_millis(10));
    }
}

fn sleep_ms(ms: u64) {
    std::thread::sleep(Duration::from_millis(ms));
}

/// One fake session's files: config dir, cbox root with the chat's settings.json, a cwd.
struct Env {
    tmp: tempfile::TempDir,
    sid: String,
}

impl Env {
    fn new() -> Env {
        let tmp = tempfile::tempdir().unwrap();
        for d in ["cfg", "root/c0ffee01", "work dir", "shim"] {
            std::fs::create_dir_all(tmp.path().join(d)).unwrap();
        }
        std::fs::write(tmp.path().join("root").join(CHAT).join("settings.json"), "{}").unwrap();
        Env { tmp, sid: "11111111-2222-4333-8444-555555555555".into() }
    }
    fn p(&self, rel: &str) -> PathBuf {
        self.tmp.path().join(rel)
    }
    fn cfg(&self) -> PathBuf {
        self.p("cfg")
    }
    fn cwd(&self) -> PathBuf {
        self.p("work dir")
    }
    fn settings(&self) -> PathBuf {
        self.p("root").join(CHAT).join("settings.json")
    }
    fn args(&self) -> Vec<String> {
        vec![
            "--session-id".into(),
            self.sid.clone(),
            "--settings".into(),
            self.settings().to_string_lossy().into_owned(),
            "--model".into(),
            "haiku".into(),
        ]
    }
    fn env(&self) -> Vec<(String, String)> {
        vec![
            ("CLAUDE_CONFIG_DIR".into(), self.cfg().to_string_lossy().into_owned()),
            ("HOME_HUB_CBOX_LAUNCH".into(), "L1".into()),
        ]
    }
    fn transcript(&self) -> PathBuf {
        let cwd = self.cwd().to_string_lossy().into_owned();
        let slug: String = cwd.chars().map(|c| if c.is_ascii_alphanumeric() { c } else { '-' }).collect();
        self.cfg().join("projects").join(slug).join(format!("{}.jsonl", self.sid))
    }
    fn transcript_rows(&self) -> Vec<Value> {
        jsonl(&self.transcript())
    }
    fn hooks(&self) -> Vec<Value> {
        jsonl(&self.p("root").join(CHAT).join("hooks.jsonl"))
    }
    fn hook_events(&self) -> Vec<String> {
        self.hooks().iter().map(|r| r["event"].as_str().unwrap_or("").to_string()).collect()
    }
    fn pidfile_path(&self, pid: u32) -> PathBuf {
        self.cfg().join("sessions").join(format!("{pid}.json"))
    }
    /// The pid file parsed by the real reader (None: missing or torn).
    fn pid_entry(&self, pid: u32) -> Option<pidfile::PidEntry> {
        let path = self.pidfile_path(pid);
        let text = std::fs::read_to_string(&path).ok()?;
        pidfile::parse(&text, &path, &self.cfg())
    }
    fn pane(&self) -> PathBuf {
        self.p("shim/pane-1")
    }
}

fn jsonl(path: &Path) -> Vec<Value> {
    std::fs::read_to_string(path)
        .unwrap_or_default()
        .lines()
        .filter_map(|l| serde_json::from_str(l).ok())
        .collect()
}

fn digest(text: &str) -> String {
    use sha2::{Digest, Sha256};
    let words = text.split_whitespace().collect::<Vec<_>>().join(" ");
    Sha256::digest(words.as_bytes()).iter().take(8).map(|b| format!("{b:02x}")).collect()
}

fn status_of(e: &Option<pidfile::PidEntry>) -> (Option<String>, Option<String>) {
    e.as_ref().map(|e| (e.status.clone(), e.waiting_for.clone())).unwrap_or_default()
}

// ------------------------------------------------------------------ pane-mode fake

struct PaneFake {
    child: Child,
    dir: PathBuf,
}

impl PaneFake {
    fn spawn(env: &Env, knobs: &[(&str, &str)]) -> PaneFake {
        let dir = env.pane();
        std::fs::create_dir_all(&dir).unwrap();
        let mut cmd = Command::new(fake());
        cmd.args(env.args()).current_dir(env.cwd()).stdin(Stdio::null()).stdout(Stdio::null());
        for (k, v) in env.env() {
            cmd.env(k, v);
        }
        cmd.env("FAKE_PANE_DIR", &dir);
        for (k, v) in knobs {
            cmd.env(k, v);
        }
        let child = cmd.spawn().expect("spawn claude_v2.py");
        PaneFake { child, dir }
    }
    fn pid(&self) -> u32 {
        self.child.id()
    }
    fn send(&self, bytes: &str) {
        let mut f = std::fs::OpenOptions::new().create(true).append(true).open(self.dir.join("input.bin")).unwrap();
        f.write_all(bytes.as_bytes()).unwrap();
    }
    fn screen(&self) -> String {
        std::fs::read_to_string(self.dir.join("screen.txt")).unwrap_or_default()
    }
    fn classify(&self) -> Screen {
        prompts::classify(&self.screen(), None)
    }
    fn wait_input(&self, what: &str) -> String {
        wait(3000, what, || match self.classify() {
            Screen::Input(t) => Some(t),
            _ => None,
        })
    }
    fn wait_dialog(&self, what: &str) -> model::Prompt {
        wait(3000, what, || match self.classify() {
            Screen::Dialog(p, _) => Some(p),
            _ => None,
        })
    }
    fn wait_exit(&mut self, ms: u64) -> std::process::ExitStatus {
        wait(ms, "fake exits", || self.child.try_wait().unwrap())
    }
}

impl Drop for PaneFake {
    fn drop(&mut self) {
        let _ = self.child.kill();
        let _ = self.child.wait();
    }
}

// ------------------------------------------------------------------ pty-mode fake

struct PtyFake {
    parser: Arc<Mutex<vt100::Parser>>,
    master: Box<dyn portable_pty::MasterPty + Send>,
    writer: Box<dyn Write + Send>,
    child: Box<dyn portable_pty::Child + Send + Sync>,
}

impl PtyFake {
    fn spawn(env: &Env, knobs: &[(&str, &str)], cols: u16, rows: u16) -> PtyFake {
        let pair = native_pty_system()
            .openpty(PtySize { rows, cols, pixel_width: 0, pixel_height: 0 })
            .expect("openpty");
        let mut cmd = CommandBuilder::new(fake());
        cmd.args(env.args());
        cmd.cwd(env.cwd());
        for (k, v) in env.env() {
            cmd.env(k, v);
        }
        for (k, v) in knobs {
            cmd.env(k, v);
        }
        let child = pair.slave.spawn_command(cmd).expect("spawn under pty");
        drop(pair.slave);
        let parser = Arc::new(Mutex::new(vt100::Parser::new(rows, cols, 0)));
        let mut reader = pair.master.try_clone_reader().unwrap();
        let p2 = parser.clone();
        std::thread::spawn(move || {
            let mut buf = [0u8; 8192];
            while let Ok(n) = reader.read(&mut buf) {
                if n == 0 {
                    break;
                }
                p2.lock().unwrap().process(&buf[..n]);
            }
        });
        let writer = pair.master.take_writer().unwrap();
        PtyFake { parser, master: pair.master, writer, child }
    }
    fn pid(&self) -> u32 {
        self.child.process_id().unwrap()
    }
    fn send(&mut self, s: &str) {
        self.writer.write_all(s.as_bytes()).unwrap();
        self.writer.flush().unwrap();
    }
    fn screen(&self) -> String {
        self.parser.lock().unwrap().screen().contents()
    }
    fn classify(&self) -> Screen {
        prompts::classify(&self.screen(), None)
    }
    fn resize(&mut self, cols: u16, rows: u16) {
        // The parser first, so every byte drawn after the SIGWINCH lands at the new size.
        self.parser.lock().unwrap().set_size(rows, cols);
        self.master.resize(PtySize { rows, cols, pixel_width: 0, pixel_height: 0 }).unwrap();
    }
}

impl Drop for PtyFake {
    fn drop(&mut self) {
        let _ = self.child.kill();
        let _ = self.child.wait();
    }
}

// ------------------------------------------------------------------ fake claude: pid file + turns

#[test]
fn pty_pid_file_goes_idle_busy_idle_and_screen_is_input() {
    let env = Env::new();
    let mut f = PtyFake::spawn(&env, &[("FAKE_TURN_MS", "600")], 100, 30);
    let pid = f.pid();
    wait(3000, "idle pid file", || {
        (status_of(&env.pid_entry(pid)).0.as_deref() == Some("idle")).then_some(())
    });
    let e = env.pid_entry(pid).unwrap();
    assert_eq!(e.pid, Some(pid));
    assert_eq!(e.session_id.as_deref(), Some(env.sid.as_str()));
    assert_eq!(e.cwd.as_deref(), Some(env.cwd().to_string_lossy().as_ref()));
    assert_eq!(e.kind.as_deref(), Some("interactive"));
    assert_eq!(e.entrypoint.as_deref(), Some("cli"));
    assert!(e.started_at.unwrap() > 1_700_000_000_000, "ms timestamps");
    assert!(e.waiting_for.is_none());
    wait(3000, "input box", || matches!(f.classify(), Screen::Input(_)).then_some(()));
    f.send("hello there");
    wait(3000, "draft in box", || match f.classify() {
        Screen::Input(t) if t == "hello there" => Some(()),
        _ => None,
    });
    f.send("\r");
    wait(3000, "busy", || (status_of(&env.pid_entry(pid)).0.as_deref() == Some("busy")).then_some(()));
    assert!(f.screen().contains("✻ Working… (esc to interrupt)"));
    wait(3000, "idle again", || (status_of(&env.pid_entry(pid)).0.as_deref() == Some("idle")).then_some(()));
    wait(2000, "Stop hook", || env.hook_events().contains(&"Stop".to_string()).then_some(()));
    let hooks = env.hooks();
    assert_eq!(env.hook_events(), ["SessionStart", "UserPromptSubmit", "Stop"]);
    assert_eq!(hooks[1]["prompt_sha"], digest("hello there"));
    assert!(hooks.iter().all(|h| h["launch"] == "L1" && h["session_id"] == env.sid.as_str()));
    assert_eq!(hooks[0]["transcript_path"], env.transcript().to_string_lossy().as_ref());
    let rows = env.transcript_rows();
    assert_eq!(rows[0]["type"], "user");
    assert_eq!(rows[0]["message"]["content"], "hello there");
    assert_eq!(rows[1]["message"]["stop_reason"], "end_turn");
    assert_eq!(rows[2]["subtype"], "turn_duration");
    // Ctrl-C twice = clean exit: the pid file goes.
    f.send("\x03\x03");
    wait(3000, "clean exit removes pid file", || (!env.pidfile_path(pid).exists()).then_some(()));
}

#[test]
fn transcript_user_row_arrives_only_after_the_lag() {
    let env = Env::new();
    let f = PaneFake::spawn(&env, &[("FAKE_TRANSCRIPT_LAG_MS", "500"), ("FAKE_TURN_MS", "100")]);
    f.wait_input("ready");
    f.send("lagged\r");
    let sent = Instant::now();
    wait(2000, "UserPromptSubmit", || env.hook_events().contains(&"UserPromptSubmit".into()).then_some(()));
    sleep_ms(250);
    assert!(env.transcript_rows().is_empty(), "no transcript row before the lag");
    wait(2000, "user row", || (!env.transcript_rows().is_empty()).then_some(()));
    assert!(sent.elapsed() >= Duration::from_millis(450), "row came after {:?}", sent.elapsed());
    // Turn end rows still come after the user row.
    wait(2000, "turn end rows", || (env.transcript_rows().len() >= 3).then_some(()));
    let types: Vec<String> = env.transcript_rows().iter().map(|r| r["type"].as_str().unwrap().into()).collect();
    assert_eq!(types, ["user", "assistant", "system"]);
}

#[test]
fn perm_dialog_classifies_as_permission_and_pid_waits_then_yes_ends_turn() {
    let env = Env::new();
    let f = PaneFake::spawn(&env, &[("FAKE_TURN_MS", "300")]);
    let pid = f.pid();
    f.wait_input("ready");
    f.send("do it PERM\r");
    let p = f.wait_dialog("permission dialog");
    assert_eq!(p.kind, "permission", "{p:?}");
    let keys: Vec<&str> = p.options.iter().map(|o| o.key.as_str()).collect();
    assert_eq!(keys, ["1", "2", "3"]);
    wait(2000, "waiting/permission", || {
        (status_of(&env.pid_entry(pid)) == (Some("waiting".into()), Some("permission".into()))).then_some(())
    });
    let n = env.hooks().into_iter().find(|h| h["event"] == "Notification").expect("Notification hook");
    assert_eq!(n["notification_type"], "permission_prompt");
    assert!(!env.hook_events().contains(&"Stop".into()), "no Stop while the dialog waits");
    f.send("1");
    f.wait_input("dialog closed");
    wait(3000, "Stop after yes", || env.hook_events().contains(&"Stop".into()).then_some(()));
    wait(2000, "idle", || (status_of(&env.pid_entry(pid)).0.as_deref() == Some("idle")).then_some(()));
    assert!(f.screen().contains("● ok"));
}

#[test]
fn tall_dialog_is_clipped_at_the_top_but_still_a_permission_dialog() {
    let env = Env::new();
    std::fs::create_dir_all(env.pane()).unwrap();
    std::fs::write(env.pane().join("size"), "100x24").unwrap();
    let f = PaneFake::spawn(&env, &[]);
    f.wait_input("ready");
    f.send("TALL\r");
    let p = f.wait_dialog("tall dialog");
    assert_eq!(p.kind, "permission");
    assert!(!f.screen().contains("Bash command"), "top clipped off");
    assert_eq!(f.screen().lines().count(), 24);
}

#[test]
fn esc_mid_turn_writes_the_interrupt_row_and_no_stop() {
    let env = Env::new();
    let f = PaneFake::spawn(&env, &[("FAKE_TURN_MS", "2000")]);
    let pid = f.pid();
    f.wait_input("ready");
    f.send("long one\r");
    wait(2000, "busy", || (status_of(&env.pid_entry(pid)).0.as_deref() == Some("busy")).then_some(()));
    f.send("\x1b");
    wait(2000, "interrupt row", || {
        env.transcript_rows().iter().any(|r| r["message"]["content"][0]["text"] == "[Request interrupted by user]").then_some(())
    });
    wait(2000, "idle", || (status_of(&env.pid_entry(pid)).0.as_deref() == Some("idle")).then_some(()));
    sleep_ms(300);
    assert!(!env.hook_events().contains(&"Stop".into()));
    assert!(!env.transcript_rows().iter().any(|r| r["type"] == "assistant"));
}

#[test]
fn rejecting_a_permission_dialog_interrupts_for_tool_use() {
    let env = Env::new();
    let f = PaneFake::spawn(&env, &[]);
    f.wait_input("ready");
    f.send("PERM\r");
    f.wait_dialog("dialog");
    f.send("3");
    f.wait_input("closed");
    wait(2000, "interrupt row", || {
        env.transcript_rows()
            .iter()
            .any(|r| r["message"]["content"][0]["text"] == "[Request interrupted by user for tool use]")
            .then_some(())
    });
    sleep_ms(200);
    assert!(!env.hook_events().contains(&"Stop".into()));
}

#[test]
fn crash_leaves_the_pid_file_and_exits_1() {
    let env = Env::new();
    let mut f = PaneFake::spawn(&env, &[]);
    let pid = f.pid();
    f.wait_input("ready");
    f.send("boom CRASH\r");
    let st = f.wait_exit(3000);
    assert_eq!(st.code(), Some(1));
    let e = env.pid_entry(pid).expect("stale pid file stays");
    assert_eq!(e.status.as_deref(), Some("busy"));
    assert_eq!(env.transcript_rows().len(), 1, "only the user row");
    assert!(!env.hook_events().contains(&"Stop".into()));
}

#[test]
fn model_picker_is_a_menu_dialog_without_hook_or_row() {
    let env = Env::new();
    let f = PaneFake::spawn(&env, &[]);
    let pid = f.pid();
    f.wait_input("ready");
    f.send("/model\r");
    let p = f.wait_dialog("picker");
    assert_eq!(p.kind, "menu");
    assert_eq!(p.title, "Select model");
    wait(2000, "dialog open", || {
        (status_of(&env.pid_entry(pid)) == (Some("waiting".into()), Some("dialog open".into()))).then_some(())
    });
    f.send("\x1b");
    f.wait_input("picker closed");
    assert_eq!(env.hook_events(), ["SessionStart"]);
    assert!(env.transcript_rows().is_empty());
    f.send("/model\r");
    f.wait_dialog("picker again");
    f.send("2");
    f.wait_input("picked");
    wait(2000, "idle", || (status_of(&env.pid_entry(pid)).0.as_deref() == Some("idle")).then_some(()));
}

#[test]
fn dialog_on_off_outside_a_turn() {
    let env = Env::new();
    let f = PaneFake::spawn(&env, &[]);
    let pid = f.pid();
    f.wait_input("ready");
    f.send("DIALOG_ON\r");
    assert_eq!(f.wait_dialog("dialog on").kind, "permission");
    wait(2000, "waiting", || (status_of(&env.pid_entry(pid)).0.as_deref() == Some("waiting")).then_some(()));
    f.send("DIALOG_OFF\r");
    f.wait_input("dialog off");
    wait(2000, "idle", || (status_of(&env.pid_entry(pid)).0.as_deref() == Some("idle")).then_some(()));
    assert_eq!(env.hook_events(), ["SessionStart", "Notification"]);
    assert!(env.transcript_rows().is_empty());
}

#[test]
fn pty_resize_shows_a_garbage_frame_then_the_input_box() {
    let env = Env::new();
    let mut f = PtyFake::spawn(&env, &[("FAKE_RESIZE_GARBAGE_MS", "500")], 100, 30);
    wait(3000, "input box", || matches!(f.classify(), Screen::Input(_)).then_some(()));
    f.send("draft");
    wait(3000, "draft", || matches!(f.classify(), Screen::Input(t) if t == "draft").then_some(()));
    f.resize(70, 20);
    wait(1000, "garbage frame reads Unclear", || matches!(f.classify(), Screen::Unclear).then_some(()));
    let t = wait(3000, "input box again", || match f.classify() {
        Screen::Input(t) => Some(t),
        _ => None,
    });
    assert_eq!(t, "draft", "the draft survives the redraw");
    let rule_line = f.screen().lines().find(|l| l.starts_with('─')).unwrap().to_string();
    assert_eq!(rule_line.chars().count(), 70, "redrawn at the new width");
}

#[test]
fn pane_resize_shows_a_garbage_frame_then_the_input_box() {
    let env = Env::new();
    let f = PaneFake::spawn(&env, &[("FAKE_RESIZE_GARBAGE_MS", "400")]);
    f.wait_input("ready");
    std::fs::write(env.pane().join("size"), "60x20").unwrap();
    wait(1000, "garbage", || matches!(f.classify(), Screen::Unclear).then_some(()));
    f.wait_input("redrawn");
    assert_eq!(f.screen().lines().count(), 20);
}

#[test]
fn pty_chunked_frames_still_settle_to_the_input_box() {
    let env = Env::new();
    let mut f = PtyFake::spawn(&env, &[("FAKE_CHUNKED", "1")], 100, 30);
    wait(3000, "input box", || matches!(f.classify(), Screen::Input(_)).then_some(()));
    f.send("abc");
    wait(3000, "draft", || matches!(f.classify(), Screen::Input(t) if t == "abc").then_some(()));
}

#[test]
fn pid_stale_is_never_updated() {
    let env = Env::new();
    let f = PaneFake::spawn(&env, &[("FAKE_PID_STALE", "1"), ("FAKE_TURN_MS", "100")]);
    let pid = f.pid();
    f.wait_input("ready");
    let first = std::fs::read_to_string(env.pidfile_path(pid)).unwrap();
    f.send("go\r");
    wait(2000, "Stop", || env.hook_events().contains(&"Stop".into()).then_some(()));
    assert_eq!(std::fs::read_to_string(env.pidfile_path(pid)).unwrap(), first);
    assert_eq!(env.pid_entry(pid).unwrap().status.as_deref(), Some("idle"));
}

#[test]
fn no_pidfile_and_pid_torn_and_pid_lag() {
    let env = Env::new();
    let f = PaneFake::spawn(&env, &[("FAKE_NO_PIDFILE", "1")]);
    f.wait_input("ready");
    assert!(!env.pidfile_path(f.pid()).exists());
    drop(f);

    let env = Env::new();
    let f = PaneFake::spawn(&env, &[("FAKE_PID_TORN", "1"), ("FAKE_TURN_MS", "300")]);
    let pid = f.pid();
    f.wait_input("ready");
    assert!(env.pid_entry(pid).is_some());
    f.send("go\r");
    wait(2000, "torn pid file", || (env.pidfile_path(pid).exists() && env.pid_entry(pid).is_none()).then_some(()));
    wait(2000, "fixed again", || (status_of(&env.pid_entry(pid)).0.as_deref() == Some("idle")).then_some(()));
    drop(f);

    let env = Env::new();
    let f = PaneFake::spawn(&env, &[("FAKE_PID_LAG_MS", "400"), ("FAKE_TURN_MS", "1500")]);
    let pid = f.pid();
    f.wait_input("ready");
    f.send("go\r");
    wait(2000, "UserPromptSubmit", || env.hook_events().contains(&"UserPromptSubmit".into()).then_some(()));
    sleep_ms(150);
    assert_eq!(status_of(&env.pid_entry(pid)).0.as_deref(), Some("idle"), "busy not written yet");
    wait(2000, "busy late", || (status_of(&env.pid_entry(pid)).0.as_deref() == Some("busy")).then_some(()));
}

#[test]
fn hook_dup_paste_collapse_paste_lag_and_dropped_enter() {
    let env = Env::new();
    let f = PaneFake::spawn(
        &env,
        &[("FAKE_HOOK_DUP", "1"), ("FAKE_PASTE_LAG_MS", "400"), ("FAKE_DROP_FIRST_ENTER", "1"), ("FAKE_TURN_MS", "100")],
    );
    f.wait_input("ready");
    f.send("\x1b[200~a\nb\nc\nd\ne\x1b[201~");
    sleep_ms(150);
    assert!(matches!(f.classify(), Screen::Input(t) if t.is_empty()), "paste not drawn yet");
    let t = wait(2000, "paste drawn", || match f.classify() {
        Screen::Input(t) if !t.is_empty() => Some(t),
        _ => None,
    });
    assert_eq!(t, "[Pasted text #1 +4 lines]");
    f.send("\r");
    sleep_ms(200);
    assert_eq!(env.hook_events(), ["SessionStart"], "first Enter dropped");
    f.send("\r");
    wait(2000, "Stop", || env.hook_events().contains(&"Stop".into()).then_some(()));
    assert_eq!(env.hook_events(), ["SessionStart", "UserPromptSubmit", "UserPromptSubmit", "Stop", "Stop"]);
    assert_eq!(env.hooks()[1]["prompt_sha"], digest("a b c d e"));
}

#[test]
fn torn_screen_never_breaks_the_reader_and_reads_whole_eventually() {
    let env = Env::new();
    let f = PaneFake::spawn(&env, &[("FAKE_TORN", "1")]);
    f.wait_input("ready");
    let mut halves = 0;
    for i in 0..60 {
        f.send(if i % 2 == 0 { "x" } else { "\x7f" });
        for _ in 0..3 {
            let s = f.screen();
            if s.lines().count() < 40 {
                halves += 1;
            }
            let _ = prompts::classify(&s, None);
        }
        sleep_ms(5);
    }
    eprintln!("half frames seen: {halves}");
    assert!(halves > 0, "FAKE_TORN never showed a half frame");
    // Torn frames are only transient: once the typing is drawn, a whole frame with the empty box.
    wait(4000, "whole frame, empty box", || {
        let s = f.screen();
        (s.lines().count() == 40 && matches!(prompts::classify(&s, None), Screen::Input(t) if t.is_empty())).then_some(())
    });
}

// ------------------------------------------------------------------ wezterm shim

fn shim_cmd(env: &Env, args: &[&str], knobs: &[(&str, &str)]) -> std::process::Output {
    let mut cmd = Command::new(shim());
    cmd.args(args).env("SHIM_DIR", env.p("shim")).env("WEZTERM_UNIX_SOCKET", "/tmp/fake.sock");
    for (k, v) in knobs {
        cmd.env(k, v);
    }
    cmd.stdin(Stdio::null()).output().unwrap()
}

fn shim_calls(env: &Env) -> Vec<Value> {
    jsonl(&env.p("shim/calls.jsonl"))
}

#[test]
fn shim_send_text_reaches_the_pane_fake_and_get_text_reads_it() {
    let env = Env::new();
    let f = PaneFake::spawn(&env, &[]);
    f.wait_input("ready");
    let o = shim_cmd(&env, &["cli", "--no-auto-start", "send-text", "--pane-id", "1", "hello shim"], &[]);
    assert!(o.status.success(), "{o:?}");
    wait(3000, "pasted text in the box", || {
        let o = shim_cmd(&env, &["cli", "--no-auto-start", "get-text", "--pane-id", "1"], &[]);
        match prompts::classify(&String::from_utf8_lossy(&o.stdout), None) {
            Screen::Input(t) if t == "hello shim" => Some(()),
            _ => None,
        }
    });
    let raw = std::fs::read(env.pane().join("input.bin")).unwrap();
    assert_eq!(raw, b"\x1b[200~hello shim\x1b[201~");
    let o = shim_cmd(&env, &["cli", "--no-auto-start", "send-text", "--pane-id", "1", "--no-paste", "\r"], &[]);
    assert!(o.status.success());
    wait(2000, "submitted", || env.hook_events().contains(&"UserPromptSubmit".into()).then_some(()));
    // Negative --start-line = the last |K| lines.
    let o = shim_cmd(&env, &["cli", "--no-auto-start", "get-text", "--pane-id", "1", "--start-line", "-3"], &[]);
    assert_eq!(String::from_utf8_lossy(&o.stdout).lines().count(), 3);
    let o = shim_cmd(&env, &["cli", "--no-auto-start", "get-text", "--pane-id", "1", "--start-line", "0", "--end-line", "1"], &[]);
    assert_eq!(String::from_utf8_lossy(&o.stdout).lines().next().unwrap(), " ▐▛███▛█   Claude Code v2.9.9-fake");
    // stdin form
    let mut c = Command::new(shim())
        .args(["cli", "--no-auto-start", "send-text", "--pane-id", "1", "--no-paste"])
        .env("SHIM_DIR", env.p("shim"))
        .stdin(Stdio::piped())
        .spawn()
        .unwrap();
    c.stdin.take().unwrap().write_all(b"zz").unwrap();
    assert!(c.wait().unwrap().success());
    let calls = shim_calls(&env);
    let last = calls.last().unwrap();
    assert_eq!(last["stdin"], "zz");
    assert_eq!(calls[0]["argv"][2], "send-text");
    assert_eq!(calls[0]["argv"][5], "hello shim");
    assert_eq!(calls[0]["socket"], "/tmp/fake.sock");
    assert!(calls.iter().all(|c| c["no_auto_start"] == true && c["ts"].is_number()));
}

#[test]
fn shim_list_activate_missing_pane_and_auto_start_refusal() {
    let env = Env::new();
    std::fs::write(env.p("shim/panes.json"), r#"[{"pane_id":1,"title":"x"}]"#).unwrap();
    let o = shim_cmd(&env, &["cli", "--no-auto-start", "list", "--format", "json"], &[]);
    let v: Value = serde_json::from_slice(&o.stdout).unwrap();
    assert_eq!(v[0]["pane_id"], 1);
    let o = shim_cmd(&env, &["cli", "list", "--format", "json"], &[]);
    assert_eq!(o.status.code(), Some(3));
    assert!(String::from_utf8_lossy(&o.stderr).contains("would auto-start"));
    let o = shim_cmd(&env, &["cli", "--no-auto-start", "get-text", "--pane-id", "7"], &[]);
    assert_eq!(o.status.code(), Some(1));
    assert!(String::from_utf8_lossy(&o.stderr).contains("pane not found"));
    std::fs::create_dir_all(env.pane()).unwrap();
    let o = shim_cmd(&env, &["cli", "--no-auto-start", "activate-pane", "--pane-id", "1"], &[]);
    assert!(o.status.success());
    let calls = shim_calls(&env);
    assert_eq!(calls.len(), 4, "every call recorded, failing ones too");
    assert_eq!(calls[1]["no_auto_start"], false);
}

#[test]
fn shim_fail_every_n() {
    let env = Env::new();
    let codes: Vec<Option<i32>> = (0..6)
        .map(|_| shim_cmd(&env, &["cli", "--no-auto-start", "list", "--format", "json"], &[("SHIM_FAIL_EVERY", "3")]).status.code())
        .collect();
    assert_eq!(codes, [Some(0), Some(0), Some(1), Some(0), Some(0), Some(1)]);
    assert_eq!(std::fs::read_to_string(env.p("shim/count")).unwrap().trim(), "6");
}
