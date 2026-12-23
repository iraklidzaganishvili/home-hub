// 1.9.0 review fixes (Codex review of the engine): never type a message
// twice, never type into a draft the user left in Claude's input box. A child of `sessions::tests` (by
// `include!`), so it uses that module's fixtures and the fake claude (tests/fixtures/cbox/fake/claude.py).

use super::*;

/// Ticks with the clock moved `secs` first, letting the pump and the screen checks run.
fn settle(f: &Fixture, secs: u64, rounds: usize) {
    f.advance(secs);
    for _ in 0..rounds {
        f.manager.tick();
        std::thread::sleep(Duration::from_millis(25));
    }
}

/// F1 (P1): Enter was written, Claude never acknowledged the message (no UserPromptSubmit, no
/// transcript row) and its input box is empty and idle. That cannot tell a lost Enter from a turn
/// whose acknowledgement is late, so the message is never typed again: it ends `unconfirmed`
/// (the phone says "maybe not sent") and still pairs with a late transcript row.
#[test]
fn fx1_an_entered_message_without_an_ack_is_never_typed_again() {
    let f = menu_fixture("FAKE_NOHOOKS=1; export FAKE_NOHOOKS; printf 'Claude ready\\n'");
    let m = &f.manager;
    let (id, _proc) = f.idle_session();
    m.send(&id, &json!({"text": "lost words", "client_id": "l-1"})).unwrap();
    assert!(f.wait_entered(&id, "l-1"));
    assert!(f.wait_screen(&id, "❯ lost words"));
    for _ in 0..3 {
        settle(&f, CONFIRM_WAIT as u64 + 1, 12);
    }
    assert_eq!(f.screen(&id).matches("❯ lost words").count(), 1, "typed once: {}", f.screen(&id));
    assert_eq!(f.delivery(&id, "l-1"), "failed");
    assert_eq!(f.rt(&id, |rt| rt.outgoing("l-1").and_then(|e| e.error.clone())).as_deref(), Some("unconfirmed"));
    // The late transcript row still confirms it.
    let transcript = PathBuf::from(m.get(&id).unwrap()["transcript"].as_str().unwrap());
    t_append(&transcript, &t_user(&id, "u-1", "2026-11-21T22:00:00Z", "lost words"));
    assert!(f.ticks_until(|| f.delivery(&id, "l-1") == "delivered"), "{}", f.delivery(&id, "l-1"));
    m.host.kill_all();
}

/// F1 (P1): a same-id retry of an `unconfirmed` copy (its Enter went in) is typed only when the
/// transcript that copy's echo would be in was just read whole without it (Claude writes the user
/// record when it takes a message). If that transcript cannot be read, nothing proves the copy
/// was lost: the retry is not typed, it stays `unconfirmed`.
#[test]
fn fx1_a_retry_of_an_unconfirmed_copy_is_typed_only_when_the_transcript_proves_it_missing() {
    let f = menu_fixture("printf 'Claude ready\\n'");
    let m = &f.manager;
    let (id, _proc) = f.idle_session();
    let sid = m.get(&id).unwrap()["sid"].as_str().unwrap().to_owned();
    let plant = |floor_sid: Option<String>| {
        let mut inner = m.inner();
        let now = m.now();
        let rt = m.runtime(&mut inner, &id);
        rt.outbox.retain(|e| e.client_id != "u-1");
        rt.outbox.push(Outgoing { client_id: "u-1".into(), text: "maybe words".into(), delivery: "failed",
                                  error: Some("unconfirmed".into()), created: now - 40.0, changed: now - 20.0, floor: 0,
                                  floor_sid, matched: None, resubmit: false, typed: now - 30.0, tries: 0, retry_of: 0.0, posted: false, byte_floor: 0 });
    };
    // 1. Its transcript is unknown (could not be read when it was typed).
    plant(None);
    assert_eq!(m.send(&id, &json!({"text": "maybe words", "client_id": "u-1"})).unwrap()["message"]["delivery"], "pending");
    assert!(f.ticks_until(|| f.delivery(&id, "u-1") == "failed"), "{} {}", f.delivery(&id, "u-1"), f.screen(&id));
    assert_eq!(f.rt(&id, |rt| rt.outgoing("u-1").and_then(|e| e.error.clone())).as_deref(), Some("unconfirmed"));
    settle(&f, 2, 8);
    assert!(!f.screen(&id).contains("maybe words"), "never typed: {}", f.screen(&id));
    // 2. Its transcript is the current one, read whole, and has no such row: the retry is typed.
    // (Round 2: the file must exist; a missing transcript proves nothing, see fx5.)
    let transcript = PathBuf::from(m.get(&id).unwrap()["transcript"].as_str().unwrap());
    std::fs::create_dir_all(transcript.parent().unwrap()).unwrap();
    std::fs::write(&transcript, "").unwrap();
    plant(Some(sid));
    m.send(&id, &json!({"text": "maybe words", "client_id": "u-1"})).unwrap();
    assert!(f.ticks_until(|| f.delivery(&id, "u-1") == "delivered"), "{} {}", f.delivery(&id, "u-1"), f.screen(&id));
    assert_eq!(f.screen(&id).matches("❯ maybe words").count(), 1, "{}", f.screen(&id));
    m.host.kill_all();
}

/// F2 (P1): quick keys from a card without options (or a clipped one) are checked on the writer
/// thread right before their bytes: the card's dialog must still be on screen. the user dismissed it
/// on the PC and started typing: a delayed digit must not edit their draft, an Enter must not send it.
#[test]
fn fx2_quick_keys_of_a_screen_card_never_go_into_a_draft() {
    let f = menu_fixture("printf 'Claude ready\\n'");
    let m = &f.manager;
    let (id, proc) = f.idle_session();
    let cards = [
        json!({"kind": "permission", "title": "Claude needs your permission", "lines": ["Do you want to proceed?"], "options": []}),
        json!({"kind": "permission", "title": "Bash command", "clipped": true, "body": ["echo tall"],
               "options": [{"key": "1", "label": "Yes", "selected": true}, {"key": "2", "label": "No", "selected": false}]}),
    ];
    proc.write(b"typed on pc").unwrap();
    assert!(f.wait_screen(&id, "typed on pc"));
    for card in cards {
        m.update(&mut m.inner(), &id, vec![("state", json!("waiting")), ("prompt", card.clone())]);
        for keys in [json!(["1"]), json!(["Enter"]), json!(["Down"])] {
            let e = m.keys(&id, &keys).unwrap_err();
            assert_eq!(e.code, "stale_prompt", "{card} {keys}");
        }
    }
    std::thread::sleep(Duration::from_millis(300));
    let screen = f.screen(&id);
    assert!(matches!(classify(&proc.capture(SCREEN), None), Screen::Input(t) if t.trim() == "typed on pc"), "draft untouched: {screen}");
    assert_eq!(screen.matches("typed on pc").count(), 1, "never submitted (only the box shows it): {screen}");
    m.host.kill_all();
}

/// F3 (P1, engine v2): the paste and its Enter are separate writes. While the Enter is pending the
/// pasted text may sit in the input box, so the close sequence (Esc, `/exit`, Enter) is refused
/// then, whatever the cached screen shows: `/exit` is never appended to the text and submitted.
#[test]
fn fx3_close_types_nothing_while_a_paste_waits_for_its_enter() {
    let f = menu_fixture_tuned("printf 'Claude ready\\n'", |c| {
        c.engine = Engine::V2;
        c.paste_enter_delay = Duration::from_millis(1500);
    });
    let m = &f.manager;
    let (id, proc) = f.idle_session();
    m.send(&id, &json!({"text": "hello there", "client_id": "p-1"})).unwrap();
    let pasted = (0..400).any(|_| {
        m.tick();
        std::thread::sleep(Duration::from_millis(10));
        proc.frame_current() && matches!(classify(&proc.capture(SCREEN), None), Screen::Input(t) if input_shows(&t, "hello there"))
    });
    assert!(pasted, "{}", f.screen(&id));
    assert!(f.rt(&id, |rt| rt.outgoing("p-1").is_some_and(|e| e.typed == 0.0)), "the Enter is still pending");
    assert!(proc.residue(), "a paste waiting for its Enter counts as text on the input line");
    assert!(proc.write_parts_sealed(vec![(b"/exit".to_vec(), Duration::ZERO), (b"\r".to_vec(), Duration::ZERO)]).is_err(),
            "the close sequence is refused behind it");
    assert!(f.wait_entered(&id, "p-1"));
    assert!(f.ticks_until(|| f.delivery(&id, "p-1") == "delivered"), "{}", f.delivery(&id, "p-1"));
    assert!(!proc.residue(), "settled once its Enter went in");
    let screen = f.screen(&id);
    assert!(screen.contains("❯ hello there") && !screen.contains("/exit"), "{screen}");
    m.host.kill_all();
}

/// F3 (P1): close on a screen that shows neither Claude's input box nor a known dialog types
/// nothing (`/exit` could land in whatever is there): the process tree is killed instead.
#[test]
fn fx3_close_on_an_unclear_screen_types_nothing() {
    let f = menu_fixture("printf 'Claude ready\\n'");
    let m = &f.manager;
    let (id, proc) = f.idle_session();
    proc.write(b"BLANK\n").unwrap();
    assert!(f.wait_screen(&id, "Thinking"));
    assert!(!proc.residue());
    m.close(&id).unwrap();
    assert!(f.wait_state(&id, "stopped"), "{}", f.state(&id));
    assert!(proc.residue(), "close refused its /exit on the unclear screen");
    m.host.kill_all();
}

/// F4 (P2): a dialog in place of the input box after an ordinary message's Enter does not confirm
/// that message (it may belong to something else): only its transcript row or its
/// UserPromptSubmit digest does. A slash command (no hook, no row) is still confirmed by its picker.
#[test]
fn fx4_a_dialog_alone_never_confirms_an_ordinary_message() {
    let f = menu_fixture("FAKE_NOHOOKS=1; export FAKE_NOHOOKS; printf 'Claude ready\\n'");
    let m = &f.manager;
    let (id, proc) = f.idle_session();
    m.send(&id, &json!({"text": "plain words", "client_id": "c-1"})).unwrap();
    assert!(f.wait_entered(&id, "c-1"));
    assert!(f.wait_screen(&id, "❯ plain words"));
    proc.write(b"MENU1\n").unwrap(); // a dialog of something else; no hook, no row for c-1
    assert!(f.wait_screen(&id, "Esc to cancel"), "{}", f.screen(&id));
    for _ in 0..4 {
        settle(&f, 2, 4);
    }
    assert_ne!(f.delivery(&id, "c-1"), "delivered", "a dialog alone confirms nothing");
    let transcript = PathBuf::from(m.get(&id).unwrap()["transcript"].as_str().unwrap());
    t_append(&transcript, &t_user(&id, "u-1", "2026-11-21T22:00:00Z", "plain words"));
    assert!(f.ticks_until(|| f.delivery(&id, "c-1") == "delivered"), "{}", f.delivery(&id, "c-1"));
    m.host.kill_all();
}
