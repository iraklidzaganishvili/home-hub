//! T-HUB scenario findings (live run on pc, 2026-11-21) reproduced against the session manager.
//! Unix tests use a python3 fake claude in a PTY; `#[ignore]` ones start the real claude.exe on pc
//! (run by hand: `K2_SMOKE_HOOK_EXE=<built pc-agent.exe> cargo test scen_ -- --ignored --nocapture`).
#![allow(dead_code)]

use super::pty::PtyHost;
use super::sessions::{CboxConf, Manager, WindowOpener};
use serde_json::json;
use std::path::{Path, PathBuf};
use std::sync::Arc;
use std::time::{Duration, Instant};

fn state(m: &Manager, id: &str) -> String {
    m.get(id).unwrap()["state"].as_str().unwrap_or("").to_owned()
}

/// Tick the monitor in real time until `done` or `secs` pass.
fn ticks(m: &Manager, secs: f64, done: impl Fn() -> bool) -> bool {
    let end = Instant::now() + Duration::from_secs_f64(secs);
    while Instant::now() < end {
        m.tick();
        if done() {
            return true;
        }
        std::thread::sleep(Duration::from_millis(100));
    }
    done()
}

/// A raw-mode fake claude: an idle screen with Claude's input box (two rules around the `❯`
/// line) and the ready footer; typed or pasted text shows in the box; Enter on a draft holding
/// "/model" draws the real /model picker (fixture from pc), any other draft becomes history;
/// a lone Esc closes the picker back to the idle screen. No hooks (a picker starts no turn).
#[cfg(unix)]
fn fake_claude(dir: &Path) -> PathBuf {
    let pane = Path::new(env!("CARGO_MANIFEST_DIR")).join("tests/fixtures/cbox/scen/model_picker.txt");
    let path = dir.join("fake-claude");
    let script = format!(
        r#"#!/usr/bin/env python3
import os, sys, tty
tty.setraw(0)
RULE = "\u2500" * 100
MENU = open({pane:?}, encoding="utf-8").read().replace("\n", "\r\n")
hist = ["Claude ready"]
draft = ""
picker = False
def draw():
    if picker:
        s = MENU
    else:
        s = "\r\n".join(hist) + "\r\n" + RULE + "\r\n\u276f " + draft + "\r\n" + RULE + "\r\n  \u23f5\u23f5 bypass permissions on (shift+tab to cycle)\r\n"
    os.write(1, b"\x1b[2J\x1b[H" + s.encode())
draw()
while True:
    r = os.read(0, 4096)
    if not r:
        break
    t = r.decode("utf-8", "replace")
    if t == "\x1b":
        picker = False; draw(); continue
    t = t.replace("\x1b[200~", "").replace("\x1b[201~", "")
    for c in t:
        if c == "\r":
            if picker:
                continue
            if "/model" in draft:
                picker = True
            elif draft:
                hist.append("\u276f " + draft)
            draft = ""
        elif not picker and c >= " ":
            draft += c
    draw()
"#,
        pane = pane.to_string_lossy()
    );
    std::fs::write(&path, script).unwrap();
    use std::os::unix::fs::PermissionsExt;
    std::fs::set_permissions(&path, std::fs::Permissions::from_mode(0o755)).unwrap();
    path
}

#[cfg(unix)]
fn manager(dir: &Path) -> (Arc<Manager>, String) {
    let home = dir.join("home");
    let config = dir.join("claude-2");
    std::fs::create_dir_all(&home).unwrap();
    std::fs::create_dir_all(config.join("projects")).unwrap();
    let mut conf = CboxConf::new(dir.join("cbox"), home.clone(), fake_claude(dir), config, PathBuf::from("pc-agent.exe"));
    conf.cwds = vec![home.to_string_lossy().into_owned()];
    conf.paste_delay = 0.0;
    conf.paste_enter_delay = Duration::from_millis(10);
    conf.close_timeout = Duration::from_millis(300);
    let opener: WindowOpener = Arc::new(|_, _| Ok(()));
    (Manager::new(conf, PtyHost::new(), opener, Arc::new(|_| {})), home.to_string_lossy().into_owned())
}

/// F5 (P2): a picker opened from an idle session (a slash command such as /model) and dismissed
/// with Esc through `keys` left the session `working` forever: `keys` turns `waiting` into
/// `working` unconditionally, no Stop hook ever comes (Claude never started a turn), and the
/// screen check does not leave `working`. On pc the session showed working for 5+ minutes.
/// Answering through `choose` already returns to idle (waited_from_idle); `keys` must too.
#[cfg(unix)]
#[test]
fn scen_f5_picker_from_idle_dismissed_with_esc_returns_to_idle() {
    let dir = tempfile::tempdir().unwrap();
    let (m, home) = manager(dir.path());
    let id = m.create(&json!({"cwd": home})).unwrap()["session"]["id"].as_str().unwrap().to_owned();
    assert!(ticks(&m, 15.0, || state(&m, &id) == "idle"), "never idle: {}", state(&m, &id));
    m.send(&id, &json!({"text": "/model", "client_id": "slash"})).unwrap();
    assert!(ticks(&m, 15.0, || state(&m, &id) == "waiting"), "picker never shown: {}", state(&m, &id));
    let card = m.get(&id).unwrap();
    assert_eq!((card["prompt"]["kind"].as_str(), card["prompt"]["title"].as_str()), (Some("menu"), Some("Select model")));
    assert_eq!(m.all_messages(&id).unwrap().iter().find(|x| x["client_id"] == "slash").unwrap()["delivery"], "delivered",
               "a slash command is confirmed by its picker");
    m.keys(&id, &json!(["Escape"])).unwrap();
    // Claude is back at its idle prompt; give the monitor a few screen checks.
    ticks(&m, 5.0, || false);
    let s = m.get(&id).unwrap();
    m.host.kill_all();
    assert_eq!((s["state"].clone(), s["prompt"].clone()), (json!("idle"), serde_json::Value::Null));
}

/// The real claude.exe on pc (haiku), throwaway work folders under a temp dir.
#[cfg(windows)]
fn real_manager(dir: &Path, folders: usize) -> (Arc<Manager>, Vec<String>) {
    let profile = PathBuf::from(std::env::var_os("USERPROFILE").unwrap());
    let hook_exe = PathBuf::from(std::env::var_os("K2_SMOKE_HOOK_EXE").expect("K2_SMOKE_HOOK_EXE"));
    let mut conf = CboxConf::new(dir.join("cbox"), profile.clone(), profile.join(".local").join("bin").join("claude.exe"),
                                 profile.join(".claude-2"), hook_exe);
    let works: Vec<String> = (0..folders).map(|i| {
        let w = dir.join(format!("w{i}"));
        std::fs::create_dir_all(&w).unwrap();
        w.to_string_lossy().into_owned()
    }).collect();
    conf.cwds = works.clone();
    let opener: WindowOpener = Arc::new(|_, _| Ok(()));
    (Manager::new(conf, PtyHost::new(), opener, Arc::new(|l| eprintln!("log: {l}"))), works)
}

/// User messages as the transcript has them (the queued/unmatched echoes have ids `client-…`).
#[cfg(windows)]
fn transcript_users(m: &Manager, id: &str) -> Vec<String> {
    m.all_messages(id).unwrap().iter()
        .filter(|x| x["role"] == "user" && !x["id"].as_str().unwrap_or("").starts_with("client-"))
        .map(|x| x["text"].as_str().unwrap_or("").to_owned()).collect()
}

/// F2 (P1): sessions created in parallel with a first message: on pc 1 of 3 first messages
/// (session C, Georgian text) never reached Claude (no UserPromptSubmit hook, no transcript, the
/// input line empty) and another (session B) stayed unsubmitted on the input line, yet both were
/// reported `delivered`. The SessionStart hook arrives before Claude's input line takes a paste.
/// 3 real runs.
#[cfg(windows)]
#[test]
#[ignore = "starts the real claude.exe 3 times; run by hand on pc"]
fn scen_f2_parallel_create_first_messages_all_reach_claude() {
    let dir = tempfile::tempdir().unwrap();
    let (m, works) = real_manager(dir.path(), 3);
    let texts = ["Reply with exactly: f2 one", "უპასუხე მხოლოდ: გამარჯობა", "Reply with exactly: f2 three"];
    let ids: Vec<String> = std::thread::scope(|s| {
        let handles: Vec<_> = works.iter().zip(texts).enumerate().map(|(i, (w, t))| {
            let m = m.clone();
            s.spawn(move || m.create(&json!({"cwd": w, "model": "haiku", "text": t, "client_id": format!("f2-{i}")}))
                .unwrap()["session"]["id"].as_str().unwrap().to_owned())
        }).collect();
        handles.into_iter().map(|h| h.join().unwrap()).collect()
    });
    let delivery = |id: &str, i: usize| m.all_messages(id).unwrap().iter()
        .find(|x| x["client_id"] == format!("f2-{i}").as_str()).map(|x| x["delivery"].as_str().unwrap_or("").to_owned()).unwrap_or_default();
    let all_seen = || ids.iter().zip(texts).enumerate()
        .all(|(i, (id, t))| transcript_users(&m, id).iter().any(|u| u == t) && delivery(id, i) == "delivered");
    let ok = ticks(&m, 120.0, all_seen);
    for (i, (id, t)) in ids.iter().zip(texts).enumerate() {
        eprintln!("{id}: state {} delivery {} transcript users {:?} (wanted {t:?})", state(&m, id), delivery(id, i), transcript_users(&m, id));
    }
    for id in &ids {
        let _ = m.close(id);
    }
    std::thread::sleep(Duration::from_secs(8));
    assert!(ok, "a first message never reached Claude");
}

/// F3 (P1): a multi-line message to an idle session on pc became separate turns: "line one\nline
/// two" arrived as two user messages and two replies (the bracketed paste's CR acted as Enter under
/// ConPTY), and the original message stayed as an unmatched `delivered` echo below them. 1 real run.
#[cfg(windows)]
#[test]
#[ignore = "starts the real claude.exe; run by hand on pc"]
fn scen_f3_multiline_message_is_one_user_turn() {
    let dir = tempfile::tempdir().unwrap();
    let (m, works) = real_manager(dir.path(), 1);
    let id = m.create(&json!({"cwd": works[0], "model": "haiku"})).unwrap()["session"]["id"].as_str().unwrap().to_owned();
    assert!(ticks(&m, 90.0, || state(&m, &id) == "idle"), "never idle");
    let text = "Reply with exactly: f3 ok\nThis is the second line of the same message.";
    m.send(&id, &json!({"text": text, "client_id": "f3"})).unwrap();
    ticks(&m, 60.0, || state(&m, &id) == "idle" && transcript_users(&m, &id).len() >= 1);
    ticks(&m, 10.0, || false); // a split second turn would show up here
    let users = transcript_users(&m, &id);
    let all = m.all_messages(&id).unwrap();
    let delivery = all.iter().find(|x| x["client_id"] == "f3").map(|x| x["delivery"].clone()).unwrap_or_default();
    eprintln!("transcript users {users:?} delivery {delivery}");
    let _ = m.close(&id);
    std::thread::sleep(Duration::from_secs(8));
    assert_eq!(users, vec![text.to_owned()]);
    assert_eq!(delivery, "delivered");
}

/// F5 + the /model miss with the real claude (1 run): `/model` sent to an idle session opens
/// the picker (a menu card titled "Select model", the command confirmed by it), Esc through
/// `keys` returns the session to idle (no turn ran, no Stop comes), and a message sent after
/// that is typed, confirmed and in the transcript once.
#[cfg(windows)]
#[test]
#[ignore = "starts the real claude.exe; run by hand on pc"]
fn scen_f5_model_picker_with_real_claude() {
    let dir = tempfile::tempdir().unwrap();
    let (m, works) = real_manager(dir.path(), 1);
    let id = m.create(&json!({"cwd": works[0], "model": "haiku"})).unwrap()["session"]["id"].as_str().unwrap().to_owned();
    assert!(ticks(&m, 90.0, || state(&m, &id) == "idle"), "never idle");
    let delivery = |cid: &str| m.all_messages(&id).unwrap().iter().find(|x| x["client_id"] == cid)
        .map(|x| x["delivery"].as_str().unwrap_or("").to_owned()).unwrap_or_default();
    m.send(&id, &json!({"text": "/model", "client_id": "model"})).unwrap();
    let shown = ticks(&m, 30.0, || state(&m, &id) == "waiting");
    let card = m.get(&id).unwrap()["prompt"].clone();
    eprintln!("picker shown {shown}: kind {} title {} delivery {}", card["kind"], card["title"], delivery("model"));
    let picked = shown && card["kind"] == "menu" && card["title"] == "Select model" && delivery("model") == "delivered";
    let _ = m.keys(&id, &json!(["Escape"]));
    let back = ticks(&m, 15.0, || state(&m, &id) == "idle");
    // Claude takes a moment to erase the picker (a send while it still shows is refused 409 and
    // shows the card again); the session must still be idle after it.
    ticks(&m, 3.0, || false);
    let back = back && state(&m, &id) == "idle";
    eprintln!("after Esc: state {} prompt {}", state(&m, &id), m.get(&id).unwrap()["prompt"]);
    let text = "Reply with exactly: after picker";
    m.send(&id, &json!({"text": text, "client_id": "after"})).unwrap();
    let sent = ticks(&m, 60.0, || delivery("after") == "delivered" && transcript_users(&m, &id).iter().any(|u| u == text));
    let users = transcript_users(&m, &id);
    eprintln!("delivery {} transcript users {users:?}", delivery("after"));
    let _ = m.close(&id);
    std::thread::sleep(Duration::from_secs(8));
    assert!(picked, "the picker card");
    assert!(back, "idle after Esc");
    assert!(sent && users.iter().filter(|u| u.as_str() == text).count() == 1, "the next message once");
}

/// Probe (1 real claude, no turn spent): how Claude's input box under our ConPTY takes a
/// multi-line paste in several encodings (nothing is submitted: each draft is erased with
/// backspaces), then the `/model` picker's real screen. Prints every screen; asserts nothing.
#[cfg(windows)]
#[test]
#[ignore = "starts the real claude.exe; run by hand on pc"]
fn scen_probe_input_encodings_and_model_picker() {
    use super::pty::key_bytes;
    let dir = tempfile::tempdir().unwrap();
    let (m, works) = real_manager(dir.path(), 1);
    let id = m.create(&json!({"cwd": works[0], "model": "haiku"})).unwrap()["session"]["id"].as_str().unwrap().to_owned();
    assert!(ticks(&m, 90.0, || state(&m, &id) == "idle"), "never idle");
    let proc = m.host.get(&super::sessions::pty_name(&id)).unwrap();
    let bottom = |label: &str| {
        let pane = proc.capture(60);
        let rows: Vec<&str> = pane.lines().filter(|l| !l.trim().is_empty()).collect();
        eprintln!("==== {label}\n{}\n==== end", rows[rows.len().saturating_sub(16)..].join("\n"));
    };
    let erase = || {
        proc.write(&vec![0x7fu8; 120]).unwrap();
        std::thread::sleep(Duration::from_millis(1500));
    };
    let variants: [(&str, &[u8]); 5] = [
        ("paste CR", b"\x1b[200~enc one\rline two\x1b[201~"),
        ("paste LF", b"\x1b[200~enc two\nline two\x1b[201~"),
        ("paste CRLF", b"\x1b[200~enc three\r\nline two\x1b[201~"),
        ("bare LF", b"enc four\nline two"),
        ("paste one line", b"\x1b[200~/notacommand here\x1b[201~"),
    ];
    bottom("idle");
    for (label, bytes) in variants {
        proc.write(bytes).unwrap();
        std::thread::sleep(Duration::from_millis(1500));
        bottom(label);
        erase();
        bottom(&format!("{label} erased"));
    }
    proc.write(b"/model").unwrap();
    std::thread::sleep(Duration::from_millis(800));
    bottom("typed /model");
    proc.write(b"\r").unwrap();
    for i in 0..4 {
        std::thread::sleep(Duration::from_millis(700));
        let pane = proc.capture(60);
        eprintln!("==== model picker {i} (full)\n{pane}\n==== end");
        eprintln!("classify: {:?}", super::prompts::classify(&pane, None));
    }
    proc.write(key_bytes("Escape").unwrap()).unwrap();
    std::thread::sleep(Duration::from_millis(1500));
    bottom("after Escape");
    eprintln!("hooks: {:?}", std::fs::read_to_string(dir.path().join("cbox").join(&id).join("hooks.jsonl")).unwrap_or_default());
    let _ = m.close(&id);
    std::thread::sleep(Duration::from_secs(8));
}
