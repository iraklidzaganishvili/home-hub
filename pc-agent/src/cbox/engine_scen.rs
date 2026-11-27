// Engine v2 scenario tests: the real `Manager` (PTY, monitor ticks, pump, hooks, transcript,
// pid file) against `tests/fixtures/cbox/fake/claude_v2.py`, a fake Claude that publishes its
// state late, torn or twice when asked (see its docstring for the knobs). Every scenario checks
// the two things a phone user sees: each message is typed into Claude exactly once, in order
// (the fake's transcript), and the published state settles where Claude really is.
//
// A child of `sessions::tests` (by `include!`), so it uses that module's `Fixture`.

use super::*;

const FAKE_V2: &str = "tests/fixtures/cbox/fake/claude_v2.py";

/// A fixture whose `claude` is claude_v2.py with `knobs` in its environment; engine v2.
fn v2_fixture(knobs: &'static [(&'static str, &'static str)]) -> Fixture {
    fixture_tuned(
        move |dir| {
            let fake = Path::new(env!("CARGO_MANIFEST_DIR")).join(FAKE_V2);
            let mut sh = String::from("#!/bin/sh\n");
            for (k, v) in knobs {
                sh.push_str(&format!("{k}='{v}'; export {k}\n"));
            }
            sh.push_str(&format!("exec python3 '{}' \"$@\"\n", fake.display()));
            let path = dir.join("fake-claude-v2");
            std::fs::write(&path, sh).unwrap();
            use std::os::unix::fs::PermissionsExt;
            std::fs::set_permissions(&path, std::fs::Permissions::from_mode(0o755)).unwrap();
            path
        },
        |c| {
            c.engine = Engine::V2;
            c.max_live = 4;
        },
    )
}

impl Fixture {
    /// Monitor ticks, the clock moving 1 s each (screen checks run every tick), until `done`.
    fn run_until(&self, done: impl Fn() -> bool) -> bool {
        (0..400).any(|_| {
            self.advance(1);
            self.manager.tick();
            std::thread::sleep(Duration::from_millis(40));
            done()
        })
    }
    /// A started session (its own SessionStart hook) that is idle with Claude's empty box shown.
    fn v2_idle(&self) -> (String, Arc<PtyProc>) {
        let home = self.home.to_string_lossy().into_owned();
        let id = self.manager.create(&json!({"cwd": home})).unwrap()["session"]["id"].as_str().unwrap().to_owned();
        assert!(self.run_until(|| self.state(&id) == "idle"), "never idle: {} / {}", self.state(&id), self.screen(&id));
        let proc = self.manager.host.get(&pty_name(&id)).unwrap();
        assert!(self.run_until(|| self.box_empty(&proc)), "no empty box: {}", self.screen(&id));
        (id, proc)
    }
    fn box_empty(&self, proc: &PtyProc) -> bool {
        proc.frame_current() && matches!(classify(&proc.capture(SCREEN), None), Screen::Input(t) if input_empty(&t))
    }
    /// The user messages in the fake's transcript, in order (what Claude really got).
    fn typed(&self, id: &str) -> Vec<String> {
        let Some(path) = self.manager.get(id).ok().and_then(|s| s["transcript"].as_str().map(PathBuf::from)) else {
            return Vec::new();
        };
        std::fs::read_to_string(path)
            .unwrap_or_default()
            .lines()
            .filter_map(|l| serde_json::from_str::<Value>(l).ok())
            .filter(|r| r["type"] == "user" && r["message"]["content"].is_string())
            .map(|r| r["message"]["content"].as_str().unwrap().to_owned())
            .collect()
    }
    fn prompt(&self, id: &str) -> Value {
        self.manager.get(id).unwrap()["prompt"].clone()
    }
}

/// Two sends in the same instant: both typed once, in order, both `delivered`, idle after.
#[test]
fn v2_scen_double_send_fast() {
    let f = v2_fixture(&[("FAKE_TURN_MS", "200")]);
    let m = &f.manager;
    let (id, _proc) = f.v2_idle();
    m.send(&id, &json!({"text": "first fast", "client_id": "d-1"})).unwrap();
    m.send(&id, &json!({"text": "second fast", "client_id": "d-2"})).unwrap();
    // The same client_id again (a phone retry of the in-flight send) is not a third message.
    m.send(&id, &json!({"text": "first fast", "client_id": "d-1"})).unwrap();
    assert!(f.run_until(|| f.delivery(&id, "d-2") == "delivered"), "{} {:?}", f.delivery(&id, "d-2"), f.typed(&id));
    assert_eq!(f.delivery(&id, "d-1"), "delivered");
    assert!(f.run_until(|| f.state(&id) == "idle" && f.typed(&id).len() == 2), "{} {:?}", f.state(&id), f.typed(&id));
    assert_eq!(f.typed(&id), vec!["first fast", "second fast"]);
    m.host.kill_all();
}

/// A send while the terminal is being resized (Claude draws a garbage frame for 400 ms, then
/// its proper screen): never typed into the garbage, typed once after the redraw.
#[test]
fn v2_scen_send_during_resize() {
    let f = v2_fixture(&[("FAKE_RESIZE_GARBAGE_MS", "400")]);
    let m = &f.manager;
    let (id, proc) = f.v2_idle();
    let p = proc.clone();
    let resize = std::thread::spawn(move || p.resize(150, 40));
    m.send(&id, &json!({"text": "sent mid resize", "client_id": "r-1"})).unwrap();
    resize.join().unwrap().unwrap();
    assert!(f.run_until(|| f.delivery(&id, "r-1") == "delivered"), "{} {:?}", f.delivery(&id, "r-1"), f.typed(&id));
    assert!(f.run_until(|| f.state(&id) == "idle"), "{}", f.state(&id));
    // A second resize with nothing to send: the garbage frames change no state.
    proc.resize(110, 40).unwrap();
    for _ in 0..8 {
        f.advance(1);
        m.tick();
        std::thread::sleep(Duration::from_millis(60));
        assert_eq!(f.state(&id), "idle", "resize garbage is no state");
        assert!(f.prompt(&id).is_null());
    }
    assert_eq!(f.typed(&id), vec!["sent mid resize"]);
    m.host.kill_all();
}

/// A message whose turn opens a permission dialog, and a second send while it is open: the
/// session is `waiting` with the card, the second message is never typed into the dialog; the
/// dialog answered from the phone, the turn ends and the second message goes in after it.
#[test]
fn v2_scen_send_while_permission_dialog_opens() {
    let f = v2_fixture(&[("FAKE_TURN_MS", "400")]);
    let m = &f.manager;
    let (id, _proc) = f.v2_idle();
    m.send(&id, &json!({"text": "PERM please", "client_id": "p-1"})).unwrap();
    m.send(&id, &json!({"text": "after the dialog", "client_id": "p-2"})).unwrap();
    assert!(f.run_until(|| f.state(&id) == "waiting" && !f.prompt(&id).is_null()), "{} {}", f.state(&id), f.screen(&id));
    assert_eq!(f.delivery(&id, "p-1"), "delivered");
    assert_eq!(f.delivery(&id, "p-2"), "pending");
    for _ in 0..5 {
        f.advance(1);
        m.tick();
        std::thread::sleep(Duration::from_millis(40));
    }
    assert_eq!(f.typed(&id), vec!["PERM please"], "nothing typed into the dialog");
    let prompt = f.prompt(&id);
    let yes = prompt["options"][0]["id"].as_str().unwrap().to_owned();
    m.choose(&id, &json!({"revision": prompt["revision"], "option_id": yes})).unwrap();
    assert!(f.run_until(|| f.delivery(&id, "p-2") == "delivered"), "{} {:?}", f.delivery(&id, "p-2"), f.typed(&id));
    assert!(f.run_until(|| f.state(&id) == "idle" && f.typed(&id).len() == 2), "{} {:?}", f.state(&id), f.typed(&id));
    assert_eq!(f.typed(&id), vec!["PERM please", "after the dialog"]);
    assert!(f.prompt(&id).is_null());
    m.host.kill_all();
}

/// Esc in the middle of a long turn: Claude writes its interrupt row (no Stop hook), the
/// session goes idle, and the next message is typed once.
#[test]
fn v2_scen_esc_interrupt_mid_turn() {
    let f = v2_fixture(&[("FAKE_SLOW_MS", "60000")]);
    let m = &f.manager;
    let (id, _proc) = f.v2_idle();
    m.send(&id, &json!({"text": "SLOW long job", "client_id": "e-1"})).unwrap();
    assert!(f.run_until(|| f.state(&id) == "working" && f.delivery(&id, "e-1") == "delivered"), "{}", f.state(&id));
    m.interrupt(&id).unwrap();
    assert!(f.run_until(|| f.state(&id) == "idle"), "an interrupt ends the turn: {}", f.state(&id));
    m.send(&id, &json!({"text": "next one", "client_id": "e-2"})).unwrap();
    assert!(f.run_until(|| f.delivery(&id, "e-2") == "delivered"), "{}", f.delivery(&id, "e-2"));
    assert!(f.run_until(|| f.state(&id) == "idle" && f.typed(&id).len() == 2), "{} {:?}", f.state(&id), f.typed(&id));
    assert_eq!(f.typed(&id), vec!["SLOW long job", "next one"]);
    m.host.kill_all();
}

/// pc-agent restarts while a message waits in the outbox behind a running turn: Claude dies
/// with it, the new agent finds the session stopped and the persisted outbox entry reported
/// `failed` / `agent_restarted` (the existing wire state: the phone offers a retry). After a
/// resume the phone's retries (same client_ids) type the queued one exactly once and never the
/// delivered one again.
#[test]
fn v2_scen_agent_restart_with_queued_outbox() {
    let f = v2_fixture(&[("FAKE_SLOW_MS", "60000")]);
    let m = &f.manager;
    let (id, _proc) = f.v2_idle();
    m.send(&id, &json!({"text": "SLOW before restart", "client_id": "q-1"})).unwrap();
    assert!(f.run_until(|| f.delivery(&id, "q-1") == "delivered"), "{}", f.delivery(&id, "q-1"));
    m.send(&id, &json!({"text": "queued across restart", "client_id": "q-2"})).unwrap();
    assert_eq!(f.delivery(&id, "q-2"), "pending");
    // The agent dies: its terminals with it.
    m.host.kill_all();
    let fresh = Manager::new(m.conf.clone(), PtyHost::new(), Arc::new(|_, _| Ok(())), Arc::new(|_| {}));
    let clock = f.clock.clone();
    fresh.set_clock(Box::new(move || clock.load(Ordering::SeqCst) as f64));
    fresh.start();
    assert_eq!(fresh.get(&id).unwrap()["state"], "stopped");
    let queued = fresh.all_messages(&id).unwrap();
    let q2 = queued.iter().find(|x| x["client_id"] == "q-2").expect("the queued message survives the restart");
    assert_eq!((q2["delivery"].as_str(), q2["error"].as_str()), (Some("failed"), Some("agent_restarted")), "{q2}");
    let q1 = queued.iter().find(|x| x["client_id"] == "q-1").unwrap();
    assert_eq!(q1["delivery"], "delivered", "{q1}");
    fresh.resume(&id).unwrap();
    let idle = (0..400).any(|_| {
        f.advance(1);
        fresh.tick();
        std::thread::sleep(Duration::from_millis(40));
        fresh.get(&id).unwrap()["state"] == "idle"
    });
    assert!(idle, "{}", fresh.get(&id).unwrap());
    fresh.send(&id, &json!({"text": "SLOW before restart", "client_id": "q-1"})).unwrap();
    fresh.send(&id, &json!({"text": "queued across restart", "client_id": "q-2"})).unwrap();
    let delivered = || fresh.all_messages(&id).unwrap().iter().any(|x| x["client_id"] == "q-2" && x["delivery"] == "delivered");
    let ok = (0..400).any(|_| {
        f.advance(1);
        fresh.tick();
        std::thread::sleep(Duration::from_millis(40));
        delivered()
    });
    assert!(ok, "{:?} {:?}", fresh.all_messages(&id).unwrap(), f.typed(&id));
    let ok = (0..200).any(|_| {
        f.advance(1);
        fresh.tick();
        std::thread::sleep(Duration::from_millis(40));
        f.typed(&id).len() >= 2
    });
    assert!(ok, "{:?}", f.typed(&id));
    assert_eq!(f.typed(&id), vec!["SLOW before restart", "queued across restart"]);
    fresh.host.kill_all();
}

/// A permission dialog taller than the screen (its top clipped off): still `waiting` with a
/// card; answered by its digit from the phone, the turn ends normally.
#[test]
fn v2_scen_dialog_taller_than_screen() {
    let f = v2_fixture(&[("FAKE_TURN_MS", "300")]);
    let m = &f.manager;
    let (id, _proc) = f.v2_idle();
    m.send(&id, &json!({"text": "TALL dialog", "client_id": "t-1"})).unwrap();
    assert!(f.run_until(|| f.state(&id) == "waiting" && !f.prompt(&id).is_null()), "{} {}", f.state(&id), f.screen(&id));
    let prompt = f.prompt(&id);
    let yes = prompt["options"].as_array().unwrap().iter()
        .find(|o| o["label"].as_str().is_some_and(|l| l.starts_with("Yes")))
        .unwrap_or_else(|| panic!("no Yes option: {prompt}"))["id"].as_str().unwrap().to_owned();
    m.choose(&id, &json!({"revision": prompt["revision"], "option_id": yes})).unwrap();
    assert!(f.run_until(|| f.state(&id) == "idle"), "{} {}", f.state(&id), f.screen(&id));
    assert!(f.prompt(&id).is_null());
    assert_eq!(f.typed(&id), vec!["TALL dialog"]);
    m.host.kill_all();
}

/// Claude crashes mid-turn (exit 1 right after the user row lands; no Stop, a stale pid file
/// left behind): the session is `stopped`, the typed message stays `delivered`, a message
/// queued behind it is not lost and is not reported delivered; the stale pid file of the dead
/// process never revives the session.
#[test]
fn v2_scen_claude_crash_mid_turn() {
    let f = v2_fixture(&[]);
    let m = &f.manager;
    let (id, _proc) = f.v2_idle();
    m.send(&id, &json!({"text": "CRASH now", "client_id": "x-1"})).unwrap();
    m.send(&id, &json!({"text": "behind the crash", "client_id": "x-2"})).unwrap();
    assert!(f.run_until(|| f.state(&id) == "stopped"), "{} {}", f.state(&id), f.screen(&id));
    assert_eq!(f.typed(&id), vec!["CRASH now"]);
    assert_ne!(f.delivery(&id, "x-2"), "delivered");
    assert!(!f.delivery(&id, "x-2").is_empty(), "the queued message is kept");
    for _ in 0..5 {
        f.advance(1);
        m.tick();
        std::thread::sleep(Duration::from_millis(30));
        assert_eq!(f.state(&id), "stopped", "a dead Claude's leftover pid file is no state");
    }
    m.host.kill_all();
}
