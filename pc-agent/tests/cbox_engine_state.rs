//! Table tests for the engine v2 session state machine (`src/cbox/state.rs`).
//!
//! The expected values below are written from the documented intent (module doc and comments of
//! state.rs), never computed with `next` itself. The cross-product test walks every base state ×
//! every event: a pair listed in the table is checked field by field; a pair NOT listed is an
//! explicit "no-op" expectation (the whole State unchanged, no effects).

#[allow(dead_code)]
#[path = "../src/cbox/state.rs"]
mod state;

use serde_json::json;
use state::*;
use std::collections::HashSet;

// ---------------------------------------------------------------------------------------------
// Fixtures
// ---------------------------------------------------------------------------------------------

fn card(kind: &str) -> Card {
    Card::new(kind, json!({"kind": kind, "title": kind}))
}

/// Source time of every timed event in the cross product (newer than every base time).
const T: f64 = 30.0;

const BASES: &[&str] = &["S0", "S1", "I", "W", "Wc", "Wp", "Wm", "C", "X"];

/// Consistent base states (card Some iff Waiting).
fn base(label: &str) -> State {
    let live = |phase| State { phase, started: true, handed: true, ..State::default() };
    match label {
        // A fresh launch: not started, nothing handed.
        "S0" => State::launch(),
        // Starting, ready screen/SessionStart seen and first messages handed to the pump.
        "S1" => live(Phase::Starting),
        // Idle after a turn 10..20.
        "I" => State { turn_at: 10.0, ended_at: 20.0, ..live(Phase::Idle) },
        // A turn running since 10 (previous one ended at 5).
        "W" => State { turn_at: 10.0, ended_at: 5.0, ..live(Phase::Working) },
        // A hookless command (`/compact`) running, one idle composer already seen.
        "Wc" => State { turn_at: 10.0, ended_at: 5.0, cmd_busy: true, cmd_idle: 1, ..live(Phase::Working) },
        // A turn's permission dialog that the pid file reported (`waiting` at 12).
        "Wp" => State {
            card: Some(card("permission")),
            back: Back::Working,
            turn_at: 10.0,
            ended_at: 5.0,
            status: Some(Status::Waiting),
            status_at: 12.0,
            ..live(Phase::Waiting)
        },
        // A picker opened from idle (a slash command), seen on screen only.
        "Wm" => State {
            card: Some(card("menu")),
            back: Back::Idle,
            turn_at: 10.0,
            ended_at: 20.0,
            ..live(Phase::Waiting)
        },
        "C" => live(Phase::Closing),
        "X" => live(Phase::Stopped),
        _ => panic!("unknown base {label}"),
    }
}

fn sf(status: Status, at: Option<f64>, c: Option<&str>) -> Event {
    Event::StatusFile { status, at, card: c.map(card) }
}
fn hook(h: Hook) -> Event {
    Event::Hook { hook: h, at: Some(T) }
}

const EVENTS: &[&str] = &[
    "SF_idle_at", "SF_idle_noat", "SF_busy_at", "SF_busy_noat",
    "SF_wait_at_perm", "SF_wait_at_menu", "SF_wait_at_none",
    "SF_wait_noat_perm", "SF_wait_noat_menu", "SF_wait_noat_none",
    "SF_other_at", "SF_other_noat", "SF_gone",
    "T_user", "T_end", "T_int", "T_user_noat", "T_end_noat",
    "H_start", "H_submit", "H_stop", "H_perm_some", "H_perm_none", "H_idle_true", "H_idle_false", "H_other",
    "D_menu", "D_perm",
    "In_empty", "In_empty_spin", "In_text", "In_text_spin", "Unclear",
    "Ack_cmd", "Ack_msg", "Typed", "Handed", "Ready", "Answered", "Timeout", "Close", "Exited",
];

fn event(label: &str) -> Event {
    match label {
        "SF_idle_at" => sf(Status::Idle, Some(T), None),
        "SF_idle_noat" => sf(Status::Idle, None, None),
        "SF_busy_at" => sf(Status::Busy, Some(T), None),
        "SF_busy_noat" => sf(Status::Busy, None, None),
        "SF_wait_at_perm" => sf(Status::Waiting, Some(T), Some("permission")),
        "SF_wait_at_menu" => sf(Status::Waiting, Some(T), Some("menu")),
        "SF_wait_at_none" => sf(Status::Waiting, Some(T), None),
        "SF_wait_noat_perm" => sf(Status::Waiting, None, Some("permission")),
        "SF_wait_noat_menu" => sf(Status::Waiting, None, Some("menu")),
        "SF_wait_noat_none" => sf(Status::Waiting, None, None),
        "SF_other_at" => sf(Status::Other, Some(T), None),
        "SF_other_noat" => sf(Status::Other, None, None),
        "SF_gone" => Event::StatusGone,
        "T_user" => Event::Transcript { rec: Rec::UserPrompt, at: Some(T) },
        "T_end" => Event::Transcript { rec: Rec::TurnEnd, at: Some(T) },
        "T_int" => Event::Transcript { rec: Rec::Interrupted, at: Some(T) },
        "T_user_noat" => Event::Transcript { rec: Rec::UserPrompt, at: None },
        "T_end_noat" => Event::Transcript { rec: Rec::TurnEnd, at: None },
        "H_start" => hook(Hook::SessionStart),
        "H_submit" => hook(Hook::PromptSubmit),
        "H_stop" => hook(Hook::Stop),
        "H_perm_some" => hook(Hook::Permission { card: Some(card("permission")) }),
        "H_perm_none" => hook(Hook::Permission { card: None }),
        "H_idle_true" => hook(Hook::IdlePrompt { confirmed: true }),
        "H_idle_false" => hook(Hook::IdlePrompt { confirmed: false }),
        "H_other" => hook(Hook::Other),
        "D_menu" => Event::ScreenDialog(card("menu")),
        "D_perm" => Event::ScreenDialog(card("permission")),
        "In_empty" => Event::ScreenInput { empty: true, spinner: false },
        "In_empty_spin" => Event::ScreenInput { empty: true, spinner: true },
        "In_text" => Event::ScreenInput { empty: false, spinner: false },
        "In_text_spin" => Event::ScreenInput { empty: false, spinner: true },
        "Unclear" => Event::ScreenUnclear,
        "Ack_cmd" => Event::SendAck { command: true },
        "Ack_msg" => Event::SendAck { command: false },
        "Typed" => Event::Typed,
        "Handed" => Event::Handed,
        "Ready" => Event::Ready,
        "Answered" => Event::Answered,
        "Timeout" => Event::Timeout(Timer::Start),
        "Close" => Event::Close,
        "Exited" => Event::Exited,
        _ => panic!("unknown event {label}"),
    }
}

// ---------------------------------------------------------------------------------------------
// Expectations
// ---------------------------------------------------------------------------------------------

const K: Effect = Effect::Kick;
const CA: Effect = Effect::ClearActivity;
const TO_IDLE: &[Effect] = &[CA, K];
const NONE: &[Effect] = &[];

#[derive(Debug)]
struct Exp {
    phase: Phase,
    /// Card kind when Waiting.
    card: Option<&'static str>,
    /// Checked only when Waiting (meaningless otherwise).
    back: Back,
    fx: &'static [Effect],
    /// Space-separated: `name` = true, `!name` = false, `name=value` for counters and times.
    flags: &'static str,
}

/// Not waiting (no card).
fn p(phase: Phase, fx: &'static [Effect], flags: &'static str) -> Exp {
    assert_ne!(phase, Phase::Waiting);
    Exp { phase, card: None, back: Back::Working, fx, flags }
}
/// Waiting on `kind`, going back to `back`.
fn w(kind: &'static str, back: Back, fx: &'static [Effect], flags: &'static str) -> Exp {
    Exp { phase: Phase::Waiting, card: Some(kind), back, fx, flags }
}

fn check_flags(ctx: &str, s: &State, flags: &str) {
    for tok in flags.split_whitespace() {
        let (name, want) = match tok.split_once('=') {
            Some((n, v)) => (n, v.to_string()),
            None if tok.starts_with('!') => (&tok[1..], "false".to_string()),
            None => (tok, "true".to_string()),
        };
        let got = match name {
            "started" => s.started.to_string(),
            "handed" => s.handed.to_string(),
            "start_turn" => s.start_turn.to_string(),
            "start_typed" => s.start_typed.to_string(),
            "cmd_busy" => s.cmd_busy.to_string(),
            "cmd_idle" => s.cmd_idle.to_string(),
            "miss" => s.miss.to_string(),
            "turn_at" => format!("{}", s.turn_at),
            "ended_at" => format!("{}", s.ended_at),
            "status_at" => format!("{}", s.status_at),
            _ => panic!("{ctx}: unknown flag {name}"),
        };
        assert_eq!(got, want, "{ctx}: flag {name}");
    }
}

fn check(ctx: &str, s: &State, fx: &[Effect], e: &Exp) {
    assert_eq!(s.phase, e.phase, "{ctx}: phase");
    assert_eq!(s.card.as_ref().map(|c| c.kind.as_str()), e.card, "{ctx}: card");
    if e.phase == Phase::Waiting {
        assert_eq!(s.back, e.back, "{ctx}: back");
    }
    assert_eq!(fx, e.fx, "{ctx}: effects");
    check_flags(ctx, s, e.flags);
}

/// Every (base, event) pair that is NOT a no-op, with its expected outcome.
fn table() -> Vec<(&'static str, &'static str, Exp)> {
    use Back as B;
    use Phase as P;
    let st30 = "status_at=30";
    let mut t = Vec::new();
    let mut add = |b: &'static str, evs: &[&'static str], mk: &dyn Fn() -> Exp| {
        for e in evs {
            t.push((b, *e, mk()));
        }
    };
    let timed_sf = ["SF_idle_at", "SF_busy_at", "SF_wait_at_perm", "SF_wait_at_menu", "SF_wait_at_none", "SF_other_at"];

    // --- S0: fresh launch -------------------------------------------------------------------
    // A pid-file status while starting is recorded (for ordering) but never moves the start phase.
    add("S0", &timed_sf, &|| p(P::Starting, NONE, "status_at=30 !handed"));
    add("S0", &["H_start"], &|| p(P::Starting, NONE, "started !handed"));
    // A turn before the hand-over: remembered, the start phase goes on.
    add("S0", &["H_submit"], &|| p(P::Starting, NONE, "start_turn !handed turn_at=0"));
    add("S0", &["H_stop"], &|| p(P::Starting, NONE, "!start_turn ended_at=30"));
    add("S0", &["H_stop"], &|| p(P::Starting, NONE, "!start_turn ended_at=30"));
    add("S0", &["D_menu"], &|| w("menu", B::Starting, NONE, "miss=0"));
    // Nothing typed yet: a permission dialog is the start phase's, not a turn's.
    add("S0", &["D_perm"], &|| w("permission", B::Starting, NONE, "miss=0"));
    add("S0", &["Typed"], &|| p(P::Starting, NONE, "start_typed"));
    add("S0", &["Handed"], &|| p(P::Starting, NONE, "handed"));
    add("S0", &["Ready"], &|| p(P::Idle, TO_IDLE, "handed started"));
    add("S0", &["Timeout"], &|| p(P::Starting, &[Effect::Stop("start_timeout")], "!handed"));
    add("S0", &["Close"], &|| p(P::Closing, NONE, ""));
    add("S0", &["Exited"], &|| p(P::Stopped, NONE, ""));

    // --- S1: starting, handed ---------------------------------------------------------------
    add("S1", &timed_sf, &|| p(P::Starting, NONE, st30));
    add("S1", &["T_user", "H_submit"], &|| p(P::Working, NONE, "start_turn turn_at=30"));
    add("S1", &["T_user_noat"], &|| p(P::Working, NONE, "start_turn turn_at=0"));
    add("S1", &["T_end", "T_int", "H_stop"], &|| p(P::Starting, NONE, "!start_turn ended_at=30"));
    add("S1", &["T_end_noat"], &|| p(P::Starting, NONE, "!start_turn ended_at=0"));
    add("S1", &["D_menu"], &|| w("menu", B::Starting, NONE, ""));
    add("S1", &["D_perm"], &|| w("permission", B::Starting, NONE, ""));
    add("S1", &["Typed"], &|| p(P::Starting, NONE, "start_typed"));
    add("S1", &["Ready"], &|| p(P::Idle, TO_IDLE, "handed started"));
    add("S1", &["Close"], &|| p(P::Closing, NONE, ""));
    add("S1", &["Exited"], &|| p(P::Stopped, NONE, ""));

    // --- I: idle (turn 10..20) --------------------------------------------------------------
    add("I", &["SF_idle_at", "SF_wait_at_none", "SF_other_at"], &|| p(P::Idle, NONE, st30));
    add("I", &["SF_busy_at"], &|| p(P::Working, NONE, "turn_at=30 status_at=30"));
    add("I", &["SF_wait_at_perm"], &|| w("permission", B::Working, NONE, st30));
    add("I", &["SF_wait_at_menu"], &|| w("menu", B::Idle, NONE, st30));
    add("I", &["SF_wait_noat_perm"], &|| w("permission", B::Working, NONE, "status_at=0"));
    add("I", &["SF_wait_noat_menu"], &|| w("menu", B::Idle, NONE, "status_at=0"));
    add("I", &["T_user", "H_submit"], &|| p(P::Working, NONE, "turn_at=30"));
    add("I", &["T_user_noat"], &|| p(P::Working, NONE, "turn_at=10"));
    // A turn end while idle only advances ended_at (no Kick: nothing changed).
    add("I", &["T_end", "T_int", "H_stop"], &|| p(P::Idle, NONE, "ended_at=30"));
    add("I", &["H_perm_some"], &|| w("permission", B::Working, NONE, ""));
    add("I", &["D_menu"], &|| w("menu", B::Idle, NONE, ""));
    add("I", &["D_perm"], &|| w("permission", B::Working, NONE, ""));
    add("I", &["Ack_cmd"], &|| p(P::Working, NONE, "cmd_busy cmd_idle=0"));
    add("I", &["Close"], &|| p(P::Closing, NONE, ""));
    add("I", &["Exited"], &|| p(P::Stopped, NONE, ""));

    // --- W: working since 10 ----------------------------------------------------------------
    add("W", &["SF_idle_at"], &|| p(P::Idle, TO_IDLE, "ended_at=30 status_at=30"));
    add("W", &["SF_busy_at", "SF_wait_at_none", "SF_other_at"], &|| p(P::Working, NONE, st30));
    add("W", &["SF_wait_at_perm"], &|| w("permission", B::Working, NONE, st30));
    add("W", &["SF_wait_at_menu"], &|| w("menu", B::Working, NONE, st30));
    add("W", &["SF_wait_noat_perm"], &|| w("permission", B::Working, NONE, ""));
    add("W", &["SF_wait_noat_menu"], &|| w("menu", B::Working, NONE, ""));
    add("W", &["T_end", "T_int", "H_stop", "H_idle_true"], &|| p(P::Idle, TO_IDLE, "ended_at=30"));
    add("W", &["T_end_noat"], &|| p(P::Idle, TO_IDLE, "ended_at=5"));
    add("W", &["H_perm_some", "D_perm"], &|| w("permission", B::Working, NONE, "miss=0"));
    add("W", &["D_menu"], &|| w("menu", B::Working, NONE, ""));
    add("W", &["Close"], &|| p(P::Closing, NONE, ""));
    add("W", &["Exited"], &|| p(P::Stopped, NONE, ""));

    // --- Wc: hookless command running -------------------------------------------------------
    // The pid file's idle can't end a command (it has no turn): only its idle composer can.
    add("Wc", &["SF_idle_at", "SF_busy_at", "SF_wait_at_none", "SF_other_at"], &|| p(P::Working, NONE, "cmd_busy status_at=30"));
    add("Wc", &["SF_wait_at_perm"], &|| w("permission", B::Working, NONE, st30));
    add("Wc", &["SF_wait_at_menu"], &|| w("menu", B::Working, NONE, st30));
    add("Wc", &["SF_wait_noat_perm"], &|| w("permission", B::Working, NONE, ""));
    add("Wc", &["SF_wait_noat_menu"], &|| w("menu", B::Working, NONE, ""));
    // A real turn took over from the command.
    add("Wc", &["T_user", "H_submit", "T_user_noat"], &|| p(P::Working, NONE, "!cmd_busy turn_at=10"));
    add("Wc", &["T_end", "T_int", "H_stop", "H_idle_true"], &|| p(P::Idle, TO_IDLE, "!cmd_busy cmd_idle=0"));
    add("Wc", &["T_end_noat"], &|| p(P::Idle, TO_IDLE, "!cmd_busy cmd_idle=0"));
    add("Wc", &["H_perm_some", "D_perm"], &|| w("permission", B::Working, NONE, ""));
    add("Wc", &["D_menu"], &|| w("menu", B::Working, NONE, ""));
    // Second consecutive idle composer: the command is done.
    add("Wc", &["In_empty"], &|| p(P::Idle, TO_IDLE, "!cmd_busy cmd_idle=0"));
    // Anything else resets the count.
    add("Wc", &["In_empty_spin", "In_text", "In_text_spin"], &|| p(P::Working, NONE, "cmd_busy cmd_idle=0"));
    add("Wc", &["Close"], &|| p(P::Closing, NONE, ""));
    add("Wc", &["Exited"], &|| p(P::Stopped, NONE, ""));

    // --- Wp: permission, pid said waiting at 12 ---------------------------------------------
    add("Wp", &["SF_idle_at"], &|| p(P::Idle, TO_IDLE, "ended_at=30 status_at=30"));
    // The dialog the pid file reported is gone (answered on the PC): back to work.
    add("Wp", &["SF_busy_at"], &|| p(P::Working, &[K], st30));
    add("Wp", &["SF_wait_at_perm", "SF_wait_at_none", "SF_other_at"], &|| w("permission", B::Working, NONE, st30));
    add("Wp", &["SF_wait_at_menu"], &|| w("menu", B::Working, NONE, st30));
    add("Wp", &["SF_wait_noat_menu", "D_menu"], &|| w("menu", B::Working, NONE, ""));
    // A newer turn edge while waiting: the card stays until seen gone.
    add("Wp", &["T_user", "H_submit"], &|| w("permission", B::Working, NONE, "turn_at=30"));
    add("Wp", &["T_end", "T_int", "H_stop"], &|| p(P::Idle, TO_IDLE, "ended_at=30"));
    add("Wp", &["T_end_noat"], &|| p(P::Idle, TO_IDLE, "ended_at=5"));
    // One input-box frame is not enough to close a dialog.
    add("Wp", &["In_empty", "In_empty_spin", "In_text", "In_text_spin"], &|| w("permission", B::Working, NONE, "miss=1"));
    add("Wp", &["Answered"], &|| p(P::Working, &[K], ""));
    add("Wp", &["Close"], &|| p(P::Closing, NONE, ""));
    add("Wp", &["Exited"], &|| p(P::Stopped, NONE, ""));

    // --- Wm: picker from idle ---------------------------------------------------------------
    // No previous `waiting` status: a pid idle/busy says nothing about this dialog.
    add("Wm", &["SF_idle_at", "SF_busy_at", "SF_wait_at_menu", "SF_wait_at_none", "SF_other_at"], &|| w("menu", B::Idle, NONE, st30));
    add("Wm", &["SF_wait_at_perm"], &|| w("permission", B::Idle, NONE, st30));
    add("Wm", &["SF_wait_noat_perm", "H_perm_some", "D_perm"], &|| w("permission", B::Idle, NONE, ""));
    // A turn started: once the dialog is gone the session is working (P3-2).
    add("Wm", &["T_user", "H_submit"], &|| w("menu", B::Working, NONE, "turn_at=30"));
    add("Wm", &["T_user_noat"], &|| w("menu", B::Working, NONE, "turn_at=10"));
    add("Wm", &["T_end", "T_int", "H_stop"], &|| p(P::Idle, TO_IDLE, "ended_at=30"));
    add("Wm", &["T_end_noat"], &|| p(P::Idle, TO_IDLE, "ended_at=20"));
    add("Wm", &["In_empty", "In_empty_spin", "In_text", "In_text_spin"], &|| w("menu", B::Idle, NONE, "miss=1"));
    add("Wm", &["Answered"], &|| p(P::Idle, TO_IDLE, ""));
    add("Wm", &["Close"], &|| p(P::Closing, NONE, ""));
    add("Wm", &["Exited"], &|| p(P::Stopped, NONE, ""));

    // --- C / X ------------------------------------------------------------------------------
    add("C", &["Exited"], &|| p(P::Stopped, NONE, ""));
    // X: nothing (every pair a no-op).
    drop(add);

    // Rows not yet in the table that are not no-ops: Wp's transcript user row without a time
    // (turn_started while waiting only re-targets back, already Working: no-op) — intentionally
    // left to the no-op default. W + T_user/H_submit/T_user_noat: same turn, earliest time kept
    // (10 < 30): no-op default too.
    t
}

// ---------------------------------------------------------------------------------------------
// Cross product
// ---------------------------------------------------------------------------------------------

#[test]
fn cross_product_matches_table() {
    let rows = table();
    let mut seen = HashSet::new();
    let mut listed = std::collections::HashMap::new();
    for (b, e, exp) in &rows {
        assert!(BASES.contains(b), "table base {b}");
        assert!(EVENTS.contains(e), "table event {e}");
        // A duplicate row must agree (the S0 H_stop duplicate is harmless) — keep the first.
        if seen.insert((*b, *e)) {
            listed.insert((*b, *e), exp);
        }
    }
    let mut checked = 0;
    for b in BASES {
        let s = base(b);
        for e in EVENTS {
            let ctx = format!("{b} + {e}");
            let (n, fx) = next(&s, &event(e));
            match listed.get(&(*b, *e)) {
                Some(exp) => check(&ctx, &n, &fx, exp),
                None => {
                    assert_eq!(n, s, "{ctx}: expected a no-op (state)");
                    assert!(fx.is_empty(), "{ctx}: expected a no-op (effects {fx:?})");
                }
            }
            checked += 1;
        }
    }
    assert_eq!(checked, BASES.len() * EVENTS.len());
    assert!(checked > 300);
}

#[test]
fn invariants_over_cross_product() {
    for b in BASES {
        let s = base(b);
        assert_eq!(s.card.is_some(), s.phase == Phase::Waiting, "base {b} consistent");
        for e in EVENTS {
            let ev = event(e);
            let ctx = format!("{b} + {e}");
            let (n1, fx1) = next(&s, &ev);
            let (n2, fx2) = next(&s, &ev);
            assert_eq!((&n1, &fx1), (&n2, &fx2), "{ctx}: deterministic");
            assert_eq!(n1.card.is_some(), n1.phase == Phase::Waiting, "{ctx}: card iff waiting");
            if matches!(ev, Event::ScreenUnclear | Event::StatusGone) {
                assert_eq!(n1, s, "{ctx}: unclear/gone never change state");
                assert!(fx1.is_empty(), "{ctx}: unclear/gone never emit");
            }
            match s.phase {
                Phase::Stopped => {
                    assert_eq!(n1, s, "{ctx}: stopped never changes");
                    assert!(fx1.is_empty());
                }
                Phase::Closing if *e != "Exited" => {
                    assert_eq!(n1, s, "{ctx}: closing changes only on exit");
                    assert!(fx1.is_empty());
                }
                Phase::Closing => assert_eq!(n1.phase, Phase::Stopped),
                _ => {}
            }
            // Kick is never emitted twice in one step.
            assert!(fx1.iter().filter(|f| **f == Effect::Kick).count() <= 1, "{ctx}");
        }
    }
}

/// Two-step closure: card iff Waiting holds after any pair of events from any base.
#[test]
fn card_iff_waiting_after_two_events() {
    for b in BASES {
        for e1 in EVENTS {
            let (s1, _) = next(&base(b), &event(e1));
            for e2 in EVENTS {
                let (s2, _) = next(&s1, &event(e2));
                assert_eq!(s2.card.is_some(), s2.phase == Phase::Waiting, "{b} + {e1} + {e2}");
            }
        }
    }
}

// ---------------------------------------------------------------------------------------------
// Helpers for scenarios
// ---------------------------------------------------------------------------------------------

fn run(s: &State, ev: Event) -> (State, Vec<Effect>) {
    next(s, &ev)
}
fn h(hk: Hook, at: f64) -> Event {
    Event::Hook { hook: hk, at: Some(at) }
}
fn tr(rec: Rec, at: f64) -> Event {
    Event::Transcript { rec, at: Some(at) }
}
fn input() -> Event {
    Event::ScreenInput { empty: true, spinner: false }
}

// ---------------------------------------------------------------------------------------------
// Stale / out of order
// ---------------------------------------------------------------------------------------------

#[test]
fn stale_stop_hook_is_the_previous_turns() {
    let s = base("W"); // turn_at 10
    // Older than turn_at - SKEW: ignored entirely.
    let (n, fx) = run(&s, h(Hook::Stop, 9.4));
    assert_eq!(n, s);
    assert!(fx.is_empty());
    // Within the skew window: this turn's.
    let (n, fx) = run(&s, h(Hook::Stop, 9.6));
    assert_eq!(n.phase, Phase::Idle);
    assert_eq!(fx, TO_IDLE);
    assert_eq!(n.ended_at, 9.6);
}

#[test]
fn stale_transcript_turn_end_is_ignored() {
    let s = base("W");
    for rec in [Rec::TurnEnd, Rec::Interrupted] {
        let (n, fx) = run(&s, tr(rec, 9.0));
        assert_eq!(n, s, "{rec:?}");
        assert!(fx.is_empty());
    }
}

#[test]
fn pid_status_not_newer_than_applied_is_ignored() {
    let mut s = base("W");
    s.status = Some(Status::Busy);
    s.status_at = 12.0;
    for t in [11.0, 12.0] {
        let (n, fx) = run(&s, sf(Status::Idle, Some(t), None));
        assert_eq!(n, s, "at {t}");
        assert!(fx.is_empty());
    }
    let (n, _) = run(&s, sf(Status::Idle, Some(12.5), None));
    assert_eq!(n.phase, Phase::Idle);
}

#[test]
fn fresh_pid_idle_ends_working_only_after_turn_start() {
    let s = base("W"); // turn_at 10
    let (n, fx) = run(&s, sf(Status::Idle, Some(11.0), None));
    assert_eq!((n.phase, fx.as_slice()), (Phase::Idle, TO_IDLE));
    // Same instant as the turn start: not provably after it.
    let (n, fx) = run(&s, sf(Status::Idle, Some(10.0), None));
    assert_eq!(n.phase, Phase::Working);
    assert!(fx.is_empty());
    assert_eq!(n.status_at, 10.0);
}

#[test]
fn pid_idle_without_time_never_ends_working() {
    for b in ["W", "Wc"] {
        let s = base(b);
        let (n, fx) = run(&s, sf(Status::Idle, None, None));
        assert_eq!(n, s);
        assert!(fx.is_empty());
    }
}

#[test]
fn pid_busy_older_than_turn_end_does_not_restart() {
    let s = base("I"); // ended_at 20
    let (n, fx) = run(&s, sf(Status::Busy, Some(15.0), None));
    assert_eq!(n.phase, Phase::Idle);
    assert!(fx.is_empty());
    assert_eq!(n.status_at, 15.0, "recorded for ordering");
    // Within the skew window it counts.
    let (n, _) = run(&s, sf(Status::Busy, Some(19.6), None));
    assert_eq!(n.phase, Phase::Working);
    assert_eq!(n.turn_at, 19.6);
}

#[test]
fn old_user_row_after_restart_does_not_start_a_turn() {
    let s = base("I"); // ended_at 20
    let (n, fx) = run(&s, tr(Rec::UserPrompt, 15.0));
    assert_eq!(n, s);
    assert!(fx.is_empty());
    // Starting (handed) with a known previous end: old history is not this launch's turn.
    let s = State { ended_at: 20.0, ..base("S1") };
    let (n, _) = run(&s, tr(Rec::UserPrompt, 15.0));
    assert_eq!(n.phase, Phase::Starting);
    assert!(!n.start_turn);
    // Not handed yet: even a fresh row is resume history (P3-C).
    let (n, _) = run(&base("S0"), tr(Rec::UserPrompt, 100.0));
    assert_eq!(n, base("S0"));
}

// ---------------------------------------------------------------------------------------------
// Duplicates
// ---------------------------------------------------------------------------------------------

#[test]
fn duplicate_prompt_submit_is_a_noop() {
    let (s1, fx1) = run(&base("I"), h(Hook::PromptSubmit, 30.0));
    assert_eq!(s1.phase, Phase::Working);
    assert!(fx1.is_empty());
    let (s2, fx2) = run(&s1, h(Hook::PromptSubmit, 30.0));
    assert_eq!(s2, s1);
    assert!(fx2.is_empty());
}

#[test]
fn duplicate_stop_kicks_once() {
    let (s1, fx1) = run(&base("W"), h(Hook::Stop, 30.0));
    assert_eq!(fx1, TO_IDLE);
    let (s2, fx2) = run(&s1, h(Hook::Stop, 30.0));
    assert_eq!(s2, s1);
    assert!(fx2.is_empty());
}

#[test]
fn duplicate_dialog_is_a_noop() {
    for b in ["S0", "I", "W"] {
        for kind in ["menu", "permission"] {
            let d = Event::ScreenDialog(card(kind));
            let (s1, fx1) = run(&base(b), d.clone());
            assert_eq!(s1.phase, Phase::Waiting);
            assert!(fx1.is_empty());
            let (s2, fx2) = run(&s1, d);
            assert_eq!(s2, s1, "{b} {kind}");
            assert!(fx2.is_empty());
        }
    }
}

// ---------------------------------------------------------------------------------------------
// Transcript lag
// ---------------------------------------------------------------------------------------------

#[test]
fn transcript_lag_keeps_the_turn_and_takes_the_earlier_time() {
    let s = State { ended_at: 5.0, turn_at: 1.0, ..base("I") };
    let (s, _) = run(&s, h(Hook::PromptSubmit, 10.0));
    assert_eq!((s.phase, s.turn_at), (Phase::Working, 10.0));
    let (s, fx) = run(&s, tr(Rec::UserPrompt, 9.9));
    assert_eq!((s.phase, s.turn_at), (Phase::Working, 9.9));
    assert!(fx.is_empty());
    let (s2, fx) = run(&s, tr(Rec::TurnEnd, 5.0));
    assert_eq!(s2, s, "previous turn's end ignored");
    assert!(fx.is_empty());
    let (s, fx) = run(&s2, tr(Rec::TurnEnd, 20.0));
    assert_eq!((s.phase, s.ended_at), (Phase::Idle, 20.0));
    assert_eq!(fx, TO_IDLE);
}

// ---------------------------------------------------------------------------------------------
// Dialog appears / disappears
// ---------------------------------------------------------------------------------------------

#[test]
fn waiting_closes_after_miss_close_input_frames() {
    assert_eq!(MISS_CLOSE, 2);
    let (s, fx) = run(&base("Wp"), input());
    assert_eq!((s.phase, s.miss), (Phase::Waiting, 1));
    assert!(fx.is_empty());
    let (s, fx) = run(&s, input());
    assert_eq!(s.phase, Phase::Working);
    assert_eq!(s.miss, 0);
    assert!(s.card.is_none());
    assert_eq!(fx, vec![K]);
}

#[test]
fn dialog_between_input_frames_resets_the_count() {
    let (s, _) = run(&base("Wp"), input());
    let (s, _) = run(&s, Event::ScreenDialog(card("permission")));
    assert_eq!(s.miss, 0);
    let (s, _) = run(&s, input());
    assert_eq!((s.phase, s.miss), (Phase::Waiting, 1));
    let (s, _) = run(&s, input());
    assert_eq!(s.phase, Phase::Working);
}

/// Resize garbage between two input frames neither resets nor advances the count: the second
/// input frame still closes the dialog (the code treats ScreenUnclear as "no frame at all").
#[test]
fn unclear_between_input_frames_neither_resets_nor_advances() {
    let (s, _) = run(&base("Wp"), input());
    let (s, fx) = run(&s, Event::ScreenUnclear);
    assert_eq!((s.phase, s.miss), (Phase::Waiting, 1));
    assert!(fx.is_empty());
    let (s, fx) = run(&s, Event::ScreenUnclear);
    assert_eq!(s.miss, 1);
    assert!(fx.is_empty());
    let (s, fx) = run(&s, input());
    assert_eq!(s.phase, Phase::Working);
    assert_eq!(fx, vec![K]);
}

// ---------------------------------------------------------------------------------------------
// Start phase
// ---------------------------------------------------------------------------------------------

#[test]
fn typed_then_permission_goes_back_to_working() {
    let (s, _) = run(&base("S1"), Event::Typed);
    let (s, _) = run(&s, Event::ScreenDialog(card("permission")));
    assert_eq!((s.phase, s.back), (Phase::Waiting, Back::Working));
    let (s, fx) = run(&s, Event::Answered);
    assert_eq!(s.phase, Phase::Working);
    assert_eq!(fx, vec![K]);
}

#[test]
fn typed_then_menu_goes_back_to_starting() {
    let (s, _) = run(&base("S1"), Event::Typed);
    let (s, _) = run(&s, Event::ScreenDialog(card("menu")));
    assert_eq!((s.phase, s.back), (Phase::Waiting, Back::Starting));
    let (s, fx) = run(&s, Event::Answered);
    assert_eq!(s.phase, Phase::Starting);
    assert_eq!(fx, vec![K]);
}

#[test]
fn typed_while_start_dialog_shows_marks_the_start_typed() {
    let (s, _) = run(&base("S1"), Event::ScreenDialog(card("trust")));
    assert_eq!(s.back, Back::Starting);
    let (s, _) = run(&s, Event::Typed);
    assert!(s.start_typed);
    // Typed outside the start phase changes nothing.
    let (n, _) = run(&base("Wp"), Event::Typed);
    assert_eq!(n, base("Wp"));
}

#[test]
fn ready_with_and_without_start_turn() {
    let s = State { start_turn: true, ..base("S1") };
    let (n, fx) = run(&s, Event::Ready);
    assert_eq!(n.phase, Phase::Working);
    assert_eq!(fx, vec![K], "working: activity stays");
    let (n, fx) = run(&base("S1"), Event::Ready);
    assert_eq!(n.phase, Phase::Idle);
    assert_eq!(fx, TO_IDLE);
    // Ready outside the start phase: nothing.
    for b in ["I", "W", "Wp", "Wm"] {
        let (n, fx) = run(&base(b), Event::Ready);
        assert_eq!(n, base(b));
        assert!(fx.is_empty());
    }
}

#[test]
fn prompt_submit_before_handed_keeps_starting() {
    let (s, fx) = run(&base("S0"), h(Hook::PromptSubmit, 10.0));
    assert_eq!(s.phase, Phase::Starting);
    assert!(s.start_turn);
    assert!(fx.is_empty());
    let (s, _) = run(&s, Event::Handed);
    assert_eq!(s.phase, Phase::Starting, "Handed alone does not end the start phase");
    let (s, fx) = run(&s, Event::Ready);
    assert_eq!(s.phase, Phase::Working);
    assert_eq!(fx, vec![K]);
}

#[test]
fn start_timeout_only_when_starting_and_not_handed() {
    let stop = vec![Effect::Stop("start_timeout")];
    assert_eq!(run(&base("S0"), Event::Timeout(Timer::Start)).1, stop);
    let started = State { started: true, ..base("S0") };
    assert!(run(&started, Event::Timeout(Timer::Start)).1.is_empty(), "a started launch is held, like v1");
    assert!(run(&base("S1"), Event::Timeout(Timer::Start)).1.is_empty());
    // A start-phase dialog on show: not Starting, no stop.
    let (w, _) = run(&base("S0"), Event::ScreenDialog(card("trust")));
    assert!(run(&w, Event::Timeout(Timer::Start)).1.is_empty());
    for b in ["I", "W", "Wp", "Wm", "C", "X"] {
        assert!(run(&base(b), Event::Timeout(Timer::Start)).1.is_empty(), "{b}");
    }
}

/// v1 (`starting`, sessions.rs ~3519) stops for `start_timeout` only while `started_at == 0`
/// (no SessionStart hook / ready screen yet). Once Claude is up but its composer never shows
/// as an empty input box (a draft typed on the PC, or a new Claude UI the classifier calls
/// unclear), v1 holds the session in `starting` ("held for the screen and logged"); v2 does too.
#[test]
fn start_timeout_spares_a_started_session() {
    let s = State { started: true, ..base("S0") };
    let (_, fx) = run(&s, Event::Timeout(Timer::Start));
    assert!(fx.is_empty(), "a started session is held, not stopped: {fx:?}");
}

// ---------------------------------------------------------------------------------------------
// Back targets
// ---------------------------------------------------------------------------------------------

#[test]
fn picker_from_idle_goes_back_to_idle() {
    let (s, _) = run(&base("I"), Event::ScreenDialog(card("menu")));
    assert_eq!(s.back, Back::Idle);
    let (s, fx) = run(&s, Event::Answered);
    assert_eq!(s.phase, Phase::Idle);
    assert_eq!(fx, TO_IDLE);
}

#[test]
fn permission_from_working_goes_back_to_working() {
    let (s, _) = run(&base("W"), Event::ScreenDialog(card("permission")));
    assert_eq!(s.back, Back::Working);
    let (s, fx) = run(&s, Event::Answered);
    assert_eq!(s.phase, Phase::Working);
    assert_eq!(fx, vec![K]);
}

#[test]
fn prompt_submit_while_waiting_then_dialog_gone_is_working() {
    let (s, _) = run(&base("Wm"), h(Hook::PromptSubmit, 30.0));
    assert_eq!((s.phase, s.back), (Phase::Waiting, Back::Working));
    let (s, _) = run(&s, input());
    let (s, fx) = run(&s, input());
    assert_eq!(s.phase, Phase::Working);
    assert_eq!(fx, vec![K]);
}

#[test]
fn answered_resets_back_to_default() {
    let (s, _) = run(&base("Wm"), Event::Answered);
    assert_eq!(s.back, Back::Working);
    // Answered with nothing on show: nothing.
    for b in ["S0", "S1", "I", "W", "Wc"] {
        let (n, fx) = run(&base(b), Event::Answered);
        assert_eq!(n, base(b));
        assert!(fx.is_empty());
    }
}

// ---------------------------------------------------------------------------------------------
// Documented current behaviour worth knowing (passes today)
// ---------------------------------------------------------------------------------------------

/// Pid-file-only path (no hooks): a first turn of a launch whose `busy` the poll missed goes
/// Idle → (pid waiting) → Waiting → (pid busy) → Working with turn_at still 0. Live state (F4,
/// state-design.md B3): a later pid `idle` (newer than every status applied) ends it anyway; it
/// used to need the transcript's turn end, which left a restarted chat stuck `working`.
#[test]
fn pid_only_first_turn_seen_as_waiting_is_ended_by_a_newer_pid_idle() {
    let s = State { phase: Phase::Idle, started: true, handed: true, ..State::default() };
    let (s, _) = run(&s, sf(Status::Waiting, Some(101.0), Some("permission")));
    assert_eq!(s.phase, Phase::Waiting);
    let (s, fx) = run(&s, sf(Status::Busy, Some(102.0), None));
    assert_eq!((s.phase, fx.as_slice()), (Phase::Working, &[K][..]));
    assert_eq!(s.turn_at, 0.0);
    let (s, _) = run(&s, sf(Status::Idle, Some(110.0), None));
    assert_eq!(s.phase, Phase::Idle, "a newer pid idle ends a turn whose start is unknown");
    let (s, _) = run(&s, tr(Rec::TurnEnd, 110.0));
    assert_eq!(s.phase, Phase::Idle);
}

#[test]
fn closing_then_exit() {
    let (s, _) = run(&base("Wp"), Event::Close);
    assert_eq!((s.phase, s.card.is_none()), (Phase::Closing, true));
    let (s2, fx) = run(&s, h(Hook::Stop, 99.0));
    assert_eq!(s2, s);
    assert!(fx.is_empty());
    let (s, _) = run(&s, Event::Exited);
    assert_eq!(s.phase, Phase::Stopped);
}

// ---------------------------------------------------------------------------------------------
// Clock window and engine selection
// ---------------------------------------------------------------------------------------------

/// Source times further apart than CLOCK_WINDOW are from different clocks: not compared.
#[test]
fn stale_needs_the_same_clock() {
    let s = State { turn_at: 100_000.0, ..base("W") };
    // 2 s older than the turn: the previous turn's end, ignored.
    for ev in [h(Hook::Stop, 99_998.0), tr(Rec::TurnEnd, 99_998.0)] {
        let (n, fx) = run(&s, ev.clone());
        assert_eq!(n, s, "{ev:?}");
        assert!(fx.is_empty());
    }
    // A day older: another clock, taken at face value (ends the turn).
    for ev in [h(Hook::Stop, 100_000.0 - 86_400.0), tr(Rec::TurnEnd, 100_000.0 - 86_400.0)] {
        let (n, fx) = run(&s, ev.clone());
        assert_eq!(n.phase, Phase::Idle, "{ev:?}");
        assert_eq!(fx, TO_IDLE);
    }
    // Just inside the window still compared; at the window edge not.
    let (n, _) = run(&s, h(Hook::Stop, 100_000.0 - CLOCK_WINDOW + 1.0));
    assert_eq!(n.phase, Phase::Working);
    let (n, _) = run(&s, h(Hook::Stop, 100_000.0 - CLOCK_WINDOW));
    assert_eq!(n.phase, Phase::Idle);
    // Same for an old user row vs ended_at: a day-old row (another clock) starts a turn.
    let i = State { ended_at: 100_000.0, ..base("I") };
    let (n, _) = run(&i, tr(Rec::UserPrompt, 99_998.0));
    assert_eq!(n.phase, Phase::Idle);
    let (n, _) = run(&i, tr(Rec::UserPrompt, 100_000.0 - 86_400.0));
    assert_eq!(n.phase, Phase::Working);
}

#[test]
fn engine_parse() {
    assert_eq!(Engine::parse(None), Ok(Engine::V2));
    assert_eq!(Engine::parse(Some("v2")), Ok(Engine::V2));
    assert_eq!(Engine::parse(Some(" v1 ")), Ok(Engine::V1));
    assert_eq!(Engine::default(), Engine::V2);
    for bad in ["", "V1", "v3", "1"] {
        let err = Engine::parse(Some(bad)).unwrap_err();
        assert!(err.contains("v1") && err.contains("v2"), "{bad}: {err}");
    }
}
