// 1.9.0 review fixes, round 2 (Codex re-review of fe7be95): never
// type a message twice, never type into a draft the user left in Claude's input box, and when unsure
// type nothing. A child of `sessions::tests` (by `include!`), so it uses that module's fixtures and
// the fake claude (tests/fixtures/cbox/fake/claude.py).

use super::*;

fn settle(f: &Fixture, secs: u64, rounds: usize) {
    f.advance(secs);
    for _ in 0..rounds {
        f.manager.tick();
        std::thread::sleep(Duration::from_millis(25));
    }
}

/// The monitor watches an idle session's screen (as after input from a viewer on the PC).
fn watch(m: &Manager, id: &str) {
    let mut inner = m.inner();
    let until = m.now() + 1e6;
    m.runtime(&mut inner, id).idle_watch = until;
}

fn error_of(f: &Fixture, id: &str, cid: &str) -> Option<String> {
    f.rt(id, |rt| rt.outgoing(cid).and_then(|e| e.error.clone()))
}

/// Plants an earlier copy of `cid` whose Enter went in and that Claude never acknowledged.
fn plant_unconfirmed(m: &Manager, id: &str, cid: &str, text: &str, floor_sid: Option<String>) {
    let mut inner = m.inner();
    let now = m.now();
    let rt = m.runtime(&mut inner, id);
    rt.outbox.retain(|e| e.client_id != cid);
    rt.outbox.push(Outgoing { client_id: cid.into(), text: text.into(), delivery: "failed", error: Some("unconfirmed".into()),
                              created: now - 40.0, changed: now - 20.0, floor: 0, floor_sid, matched: None, resubmit: false,
                              typed: now - 30.0, tries: 0, retry_of: 0.0, posted: false, byte_floor: 0 });
}

/// F1a: a same-id retry (the phone's Retry) of a copy whose Enter went in is typed only when its
/// transcript was read whole without it. A transcript that does not exist (yet) or whose last row
/// is still half written proves nothing: the retry is not typed, it stays `unconfirmed`, and the
/// late row still pairs with it.
#[test]
fn fx5_a_retry_is_never_typed_on_a_missing_or_half_written_transcript() {
    let f = menu_fixture("printf 'Claude ready\\n'");
    let m = &f.manager;
    let (id, _proc) = f.idle_session();
    let sid = m.get(&id).unwrap()["sid"].as_str().unwrap().to_owned();
    let transcript = PathBuf::from(m.get(&id).unwrap()["transcript"].as_str().unwrap());
    assert!(!transcript.exists());
    // 1. The transcript is missing.
    plant_unconfirmed(m, &id, "r-1", "maybe words", Some(sid.clone()));
    m.send(&id, &json!({"text": "maybe words", "client_id": "r-1"})).unwrap();
    assert!(f.ticks_until(|| f.delivery(&id, "r-1") == "failed"), "{} {}", f.delivery(&id, "r-1"), f.screen(&id));
    assert_eq!(error_of(&f, &id, "r-1").as_deref(), Some("unconfirmed"));
    settle(&f, 2, 8);
    assert!(!f.screen(&id).contains("maybe words"), "not typed on a missing transcript: {}", f.screen(&id));
    // 2. The transcript's last row is still being written (it is that copy's row).
    let row = t_user(&id, "u-1", "2026-11-21T22:00:00Z", "maybe words");
    let (head, tail) = row.split_at(row.len() / 2);
    std::fs::create_dir_all(transcript.parent().unwrap()).unwrap();
    std::fs::write(&transcript, head).unwrap();
    plant_unconfirmed(m, &id, "r-1", "maybe words", Some(sid.clone()));
    m.send(&id, &json!({"text": "maybe words", "client_id": "r-1"})).unwrap();
    assert!(f.ticks_until(|| f.delivery(&id, "r-1") == "failed"), "{} {}", f.delivery(&id, "r-1"), f.screen(&id));
    assert_eq!(error_of(&f, &id, "r-1").as_deref(), Some("unconfirmed"));
    settle(&f, 2, 8);
    assert!(!f.screen(&id).contains("maybe words"), "not typed on a half-written row: {}", f.screen(&id));
    // The row completes: that copy reached Claude.
    let mut fh = std::fs::OpenOptions::new().append(true).open(&transcript).unwrap();
    std::io::Write::write_all(&mut fh, format!("{tail}\n").as_bytes()).unwrap();
    assert!(f.ticks_until(|| f.delivery(&id, "r-1") == "delivered"), "{}", f.delivery(&id, "r-1"));
    assert!(!f.screen(&id).contains("maybe words"), "{}", f.screen(&id));
    m.host.kill_all();
}

/// F1b: pc-agent stops after a message's Enter but before its typing time is saved. The pick
/// (`submitting`) is on disk before any byte goes (write-ahead): recovered, that attempt is
/// ambiguous, so a same-id retry waits for proof like any copy whose Enter went in; it is never
/// typed blindly.
#[test]
fn fx5_a_recovered_attempt_is_ambiguous_and_its_retry_is_not_typed_blindly() {
    let f = menu_fixture("printf 'Claude ready\\n'");
    let m = &f.manager;
    let (id, _proc) = f.idle_session();
    let sid = m.get(&id).unwrap()["sid"].as_str().unwrap().to_owned();
    {
        let mut inner = m.inner();
        let now = m.now();
        let rt = m.runtime(&mut inner, &id);
        rt.outbox.push(Outgoing { client_id: "w-1".into(), text: "crash words".into(), delivery: "submitting", error: None,
                                  created: now - 40.0, changed: now - 30.0, floor: 0, floor_sid: Some(sid), matched: None,
                                  resubmit: false, typed: 0.0, tries: 0, retry_of: 0.0, posted: false, byte_floor: 0 });
        assert!(m.persist_outbox(&inner, &id));
        m.recover_outboxes(&mut inner); // what a restart does with the saved outbox
    }
    assert_eq!(f.delivery(&id, "w-1"), "failed");
    assert_eq!(error_of(&f, &id, "w-1").as_deref(), Some("unconfirmed"));
    assert!(f.rt(&id, |rt| rt.outgoing("w-1").is_some_and(|e| e.typed > 0.0)), "the attempt counts as typed");
    m.send(&id, &json!({"text": "crash words", "client_id": "w-1"})).unwrap();
    assert!(f.ticks_until(|| f.delivery(&id, "w-1") == "failed"), "{} {}", f.delivery(&id, "w-1"), f.screen(&id));
    settle(&f, 2, 8);
    assert!(!f.screen(&id).contains("crash words"), "never typed blindly: {}", f.screen(&id));
    m.host.kill_all();
}

/// F1c (engine v2): the user presses Enter on the PC while our paste waits for its Enter; Claude has
/// not acknowledged it yet (no hook). The box reads empty right before our Enter: that cannot
/// tell "never pasted" from "submitted from the PC", so the text is never pasted again; it ends
/// `unconfirmed` (still pairs with the late row).
#[test]
fn fx5_an_empty_box_after_our_paste_is_never_pasted_again() {
    let f = menu_fixture_tuned("FAKE_NOHOOKS=1; export FAKE_NOHOOKS; printf 'Claude ready\\n'", |c| {
        c.engine = Engine::V2;
        c.paste_enter_delay = Duration::from_millis(1500);
    });
    let m = &f.manager;
    let (id, proc) = f.idle_session();
    m.send(&id, &json!({"text": "pc words", "client_id": "e-1"})).unwrap();
    let pasted = (0..400).any(|_| {
        m.tick();
        std::thread::sleep(Duration::from_millis(10));
        proc.frame_current() && matches!(classify(&proc.capture(SCREEN), None), Screen::Input(t) if input_shows(&t, "pc words"))
    });
    assert!(pasted, "{}", f.screen(&id));
    proc.write(b"\r").unwrap(); // the user's Enter on the PC
    assert!(f.ticks_until(|| f.delivery(&id, "e-1") == "failed"), "{} {}", f.delivery(&id, "e-1"), f.screen(&id));
    for _ in 0..4 {
        settle(&f, CONFIRM_WAIT as u64 + 1, 10);
    }
    assert_eq!(f.screen(&id).matches("pc words").count(), 1, "pasted once: {}", f.screen(&id));
    assert_eq!(f.delivery(&id, "e-1"), "failed");
    assert_eq!(error_of(&f, &id, "e-1").as_deref(), Some("unconfirmed"));
    assert!(!proc.residue() && f.rt(&id, |rt| rt.held.is_none()), "nothing sits on the input line");
    let transcript = PathBuf::from(m.get(&id).unwrap()["transcript"].as_str().unwrap());
    t_append(&transcript, &t_user(&id, "u-1", "2026-11-21T22:00:00Z", "pc words"));
    assert!(f.ticks_until(|| f.delivery(&id, "e-1") == "delivered"), "{}", f.delivery(&id, "e-1"));
    m.host.kill_all();
}

/// New P1 (sessions.rs:1948): a lost Enter leaves the text in the box (`not_submitted`, held) and
/// the transcript floor is unknown. Retry keeps the held state and presses only Enter, which the
/// writer sends only while the box still shows exactly that text; the queue behind it moves on.
#[test]
fn fx6_a_retry_of_a_lost_enter_presses_only_enter_when_the_floor_is_unknown() {
    let f = menu_fixture("printf 'Claude ready\\n'");
    let m = &f.manager;
    let (id, _proc) = f.idle_session();
    m.send(&id, &json!({"text": "STUCK words", "client_id": "s-1"})).unwrap();
    assert!(f.wait_entered(&id, "s-1"));
    assert!(f.ticks_until(|| error_of(&f, &id, "s-1").as_deref() == Some("not_submitted")), "{:?}", error_of(&f, &id, "s-1"));
    assert_eq!(f.rt(&id, |rt| rt.held.clone()).as_deref(), Some("s-1"));
    {
        let mut inner = m.inner();
        let rt = m.runtime(&mut inner, &id);
        rt.outbox.iter_mut().filter(|e| e.client_id == "s-1").for_each(|e| e.floor_sid = None); // floor unknown
    }
    m.send(&id, &json!({"text": "STUCK words", "client_id": "s-1"})).unwrap();
    m.send(&id, &json!({"text": "behind it", "client_id": "s-2"})).unwrap();
    assert!(f.ticks_until(|| f.delivery(&id, "s-1") == "delivered"), "{} {:?} {}", f.delivery(&id, "s-1"), error_of(&f, &id, "s-1"), f.screen(&id));
    assert!(f.ticks_until(|| f.delivery(&id, "s-2") == "delivered"), "the queue moves on: {}", f.delivery(&id, "s-2"));
    let screen = f.screen(&id);
    assert_eq!(screen.matches("STUCK words").count(), 1, "pasted once, sent by its second Enter: {screen}");
    m.host.kill_all();
}

fn entered(f: &Fixture) -> Vec<String> {
    std::fs::read_to_string(f._dir.path().join("entered.log")).unwrap_or_default().lines()
        .map(|l| serde_json::from_str::<String>(l).unwrap()).collect()
}

/// New P1 (sessions.rs:3203): close on a dialog. Its Escape cancels the dialog and reveals text
/// left in Claude's input box (a paste the dialog opened over): `/exit` must not go behind it. The
/// writer checks the box is empty before `/exit` and shows exactly `/exit` before the Enter, else
/// the process tree is killed. On a clean box the close still types `/exit`.
#[test]
fn fx7_close_never_types_exit_into_a_draft_revealed_by_escape() {
    let f = menu_fixture("FAKE_ESC=1; FAKE_ENTERED={d}/entered.log; export FAKE_ESC FAKE_ENTERED; printf 'Claude ready\\n'");
    let m = &f.manager;
    let (id, proc) = f.idle_session();
    proc.write(b"\x1b[200~MENU1\nmy draft\x1b[201~").unwrap(); // a dialog opens over the pasted draft
    watch(m, &id);
    assert!(f.ticks_until(|| f.state(&id) == "waiting"), "{}", f.state(&id));
    assert!(!proc.residue() && !f.rt(&id, |rt| rt.draft));
    m.close(&id).unwrap();
    assert!(f.wait_state(&id, "stopped"), "{}", f.state(&id));
    let sent = entered(&f);
    assert!(sent.iter().all(|t| !t.contains("/exit")), "nothing typed behind the draft: {sent:?}");
    m.host.kill_all();
}

#[test]
fn fx7_close_on_a_clean_box_still_types_exit() {
    let f = menu_fixture("FAKE_ESC=1; FAKE_ENTERED={d}/entered.log; export FAKE_ESC FAKE_ENTERED; printf 'Claude ready\\n'");
    let m = &f.manager;
    let (id, _proc) = f.idle_session();
    m.close(&id).unwrap();
    assert!(f.wait_state(&id, "stopped"), "{}", f.state(&id));
    assert_eq!(entered(&f), vec!["/exit".to_string()]);
    m.host.kill_all();
}

/// F2 rest: a quick-key tap carries the revision of the card it was tapped on (`card_rev`). The
/// card has cleared meanwhile and Someone is typing on the PC: refused (409 `stale_prompt`), nothing
/// written into their draft. A card made from an unreadable screen never matches an unclear frame.
/// A tap on the card still on screen goes through. Without `card_rev` (an older app) nothing changes.
#[test]
fn fx8_quick_keys_with_a_card_revision_need_that_dialog_on_screen() {
    let f = menu_fixture("printf 'Claude ready\\n'");
    let m = &f.manager;
    let (id, proc) = f.idle_session();
    let card = json!({"kind": "permission", "title": "Claude needs your permission", "lines": ["Do you want to proceed?"], "options": []});
    // 1. The card cleared; a draft is in the box.
    m.update(&mut m.inner(), &id, vec![("state", json!("waiting")), ("prompt", card.clone())]);
    let rev = m.get(&id).unwrap()["prompt"]["revision"].as_u64().unwrap();
    m.update(&mut m.inner(), &id, vec![("state", json!("idle")), ("prompt", Value::Null)]);
    proc.write(b"typed on pc").unwrap();
    assert!(f.wait_screen(&id, "typed on pc"));
    for keys in [json!(["1"]), json!(["Enter"]), json!(["Down"]), json!(["Escape"])] {
        assert_eq!(m.keys_for(&id, &keys, Some(rev)).unwrap_err().code, "stale_prompt", "{keys}");
    }
    std::thread::sleep(Duration::from_millis(300));
    assert!(matches!(classify(&proc.capture(SCREEN), None), Screen::Input(t) if t.trim() == "typed on pc"), "{}", f.screen(&id));
    proc.write(b"\x15").unwrap();
    // 2. An optionless card while the screen is unclear (a partial redraw).
    proc.write(b"BLANK\n").unwrap();
    assert!(f.wait_screen(&id, "Thinking"));
    m.update(&mut m.inner(), &id, vec![("state", json!("waiting")), ("prompt", card.clone())]);
    let rev = m.get(&id).unwrap()["prompt"]["revision"].as_u64().unwrap();
    assert_eq!(m.keys_for(&id, &json!(["1"]), Some(rev)).unwrap_err().code, "stale_prompt");
    // 3. The card's dialog is on screen: the tap goes; another revision does not.
    proc.write(b"CLEAR\n").unwrap();
    assert!(f.wait_screen(&id, "Claude ready"));
    m.update(&mut m.inner(), &id, vec![("state", json!("idle")), ("prompt", Value::Null)]);
    proc.write(b"MENU1\n").unwrap();
    watch(m, &id);
    let menu = || m.get(&id).unwrap()["prompt"]["options"].as_array().is_some_and(|o| !o.is_empty());
    assert!(f.ticks_until(|| f.state(&id) == "waiting" && menu()), "{}", f.state(&id));
    let rev = m.get(&id).unwrap()["prompt"]["revision"].as_u64().unwrap();
    assert_eq!(m.keys_for(&id, &json!(["Escape"]), Some(rev + 1)).unwrap_err().code, "stale_prompt");
    m.keys_for(&id, &json!(["Escape"]), Some(rev)).unwrap();
    // 4. An older app (no card_rev) on an optionless card over an unclear screen: as before.
    // `\x15` first: if the Escape and this write land in one read, the fake would take ESC+B as
    // Alt-B and never see BLANK (the flake in reports/fx/fxs-flake.log); ESC+^U is dropped instead.
    proc.write(b"\x15BLANK\n").unwrap();
    assert!(f.wait_screen(&id, "Thinking"));
    m.update(&mut m.inner(), &id, vec![("state", json!("waiting")), ("prompt", card)]);
    m.keys_for(&id, &json!(["1"]), None).unwrap();
    m.host.kill_all();
}

// ------------------------------------------------------------------ round 3

/// Round 3 P1 (sessions.rs:2133): the user's Enter on the PC submits our paste and the monitor pairs
/// its transcript row while the writer still waits to press its own Enter. The writer then finds
/// the box empty (`Halted`), which must never turn the confirmed delivery back into `failed`.
#[test]
fn fx9_a_writer_error_never_downgrades_a_confirmed_delivery() {
    let f = menu_fixture_tuned("FAKE_NOHOOKS=1; export FAKE_NOHOOKS; printf 'Claude ready\\n'", |c| {
        c.engine = Engine::V2;
        c.paste_enter_delay = Duration::from_millis(4000);
    });
    let m = &f.manager;
    let (id, proc) = f.idle_session();
    m.send(&id, &json!({"text": "pc words", "client_id": "e-1"})).unwrap();
    let pasted = (0..400).any(|_| {
        m.tick();
        std::thread::sleep(Duration::from_millis(10));
        proc.frame_current() && matches!(classify(&proc.capture(SCREEN), None), Screen::Input(t) if input_shows(&t, "pc words"))
    });
    assert!(pasted, "{}", f.screen(&id));
    proc.write(b"\r").unwrap(); // the user's Enter on the PC
    let transcript = PathBuf::from(m.get(&id).unwrap()["transcript"].as_str().unwrap());
    t_append(&transcript, &t_user(&id, "u-1", "2026-11-21T22:00:00Z", "pc words"));
    let writing = || f.rt(&id, |rt| rt.entering.is_some());
    let paired = (0..100).any(|_| {
        m.tick();
        std::thread::sleep(Duration::from_millis(20));
        f.delivery(&id, "e-1") == "delivered"
    });
    assert!(paired && writing(), "paired while the writer still waits: {} {}", f.delivery(&id, "e-1"), writing());
    assert!((0..400).any(|_| { std::thread::sleep(Duration::from_millis(20)); !writing() }), "the writer returns");
    settle(&f, 1, 6);
    assert_eq!(f.delivery(&id, "e-1"), "delivered", "{:?}", error_of(&f, &id, "e-1"));
    assert_eq!(error_of(&f, &id, "e-1"), None);
    assert!(f.rt(&id, |rt| rt.outgoing("e-1").is_some_and(|e| e.matched.is_some())));
    for _ in 0..3 {
        settle(&f, CONFIRM_WAIT as u64 + 1, 8);
    }
    assert_eq!(f.screen(&id).matches("pc words").count(), 1, "pasted once: {}", f.screen(&id));
    assert_eq!(f.delivery(&id, "e-1"), "delivered");
    m.host.kill_all();
}

/// Round 3 P1, second half: a retry drops its copy's match, and the row that copy paired with was
/// read by an earlier (incremental) poll. Before a retry is typed every transcript row after the
/// saved floor is checked, not only rows new since the last read: the retry pairs, never typed.
#[test]
fn fx9_a_retry_checks_every_row_after_its_floor_before_it_is_typed() {
    let f = menu_fixture("printf 'Claude ready\\n'");
    let m = &f.manager;
    let (id, _proc) = f.idle_session();
    let sid = m.get(&id).unwrap()["sid"].as_str().unwrap().to_owned();
    let transcript = PathBuf::from(m.get(&id).unwrap()["transcript"].as_str().unwrap());
    // Its row, and Claude's reply after it (the user row is no longer the transcript's last).
    t_append(&transcript, &t_user(&id, "u-1", "2026-11-21T22:00:00Z", "seen words"));
    t_append(&transcript, &t_turn_end(&id, "a-1", "2026-11-21T22:00:01Z"));
    settle(&f, 1, 6);
    assert!(f.rt(&id, |rt| rt.counts.get(&sid).copied().unwrap_or(0)) >= 2, "the rows were read");
    settle(&f, 1, 6);
    plant_unconfirmed(m, &id, "r-1", "seen words", Some(sid.clone()));
    {
        // It had paired with that row, then the writer's error turned it back to `failed` (and
        // set its typing time, after the row was read).
        let mut inner = m.inner();
        let now = m.now();
        let rt = m.runtime(&mut inner, &id);
        rt.outbox.iter_mut().filter(|e| e.client_id == "r-1").for_each(|e| (e.matched, e.typed) = (Some("u-1".into()), now));
    }
    m.send(&id, &json!({"text": "seen words", "client_id": "r-1"})).unwrap();
    for _ in 0..3 {
        settle(&f, LATE_GRACE as u64 + 1, 8);
    }
    assert!(!f.screen(&id).contains("seen words"), "never typed again: {}", f.screen(&id));
    assert_eq!(f.delivery(&id, "r-1"), "delivered", "{:?}", error_of(&f, &id, "r-1"));
    m.host.kill_all();
}

/// Round 3 (F2 rest): a quick-key tap with `card_rev` while the frame is out of date (a resize
/// Claude has not redrawn after) is `stale_prompt` (the app shows "the prompt changed"), not
/// `screen_unclear`; nothing is written.
#[test]
fn fx9_a_card_tap_on_an_out_of_date_frame_is_stale() {
    let f = menu_fixture("printf 'Claude ready\\n'");
    let m = &f.manager;
    let (id, proc) = f.idle_session();
    proc.write(b"MENU1\n").unwrap();
    watch(m, &id);
    let menu = || m.get(&id).unwrap()["prompt"]["options"].as_array().is_some_and(|o| !o.is_empty());
    assert!(f.ticks_until(|| f.state(&id) == "waiting" && menu()), "{}", f.state(&id));
    let rev = m.get(&id).unwrap()["prompt"]["revision"].as_u64().unwrap();
    // The fake never redraws on a resize: the frame is not current for FRAME_WAIT.
    proc.resize(crate::cbox::pty::DEFAULT_COLS, 30).unwrap();
    assert!(!proc.frame_current());
    assert_eq!(m.keys_for(&id, &json!(["Escape"]), Some(rev)).unwrap_err().code, "stale_prompt");
    m.host.kill_all();
}
