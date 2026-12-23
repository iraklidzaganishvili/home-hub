//! Engine v2: the explicit session state machine (pure, no IO).
//!
//! A box session's state used to be derived from a screen scrape re-run on every monitor tick and
//! inside the send pump, with the rest kept in implicit runtime flags. v2 makes every input an
//! [`Event`] and every rule one arm of [`next`]: `next(state, event) -> (state, effects)`.
//!
//! Sources, strongest first: Claude's own pid file (`<config>/sessions/<pid>.json`: `status`,
//! `waitingFor`, `statusUpdatedAt`), the transcript (user prompt, turn end, interrupt), the box's
//! hooks (phone sessions only), then the screen. The screen only ever contributes a *known* dialog
//! ([`Event::ScreenDialog`]) or Claude's input box ([`Event::ScreenInput`]); anything else
//! ([`Event::ScreenUnclear`]: a resize, a redraw, a spinner frame, a new Claude UI) changes nothing.
//!
//! Stale and out-of-order input: events carry their source time (`at`, seconds; hook `ts`,
//! transcript `timestamp`, pid-file `statusUpdatedAt`). A turn end older than the turn that is
//! running ([`SKEW`]) is the previous turn's and is ignored; a pid-file status is applied only if
//! it is newer than the last one applied and than the last turn edge it would undo. Without a
//! source time an event is taken at face value (the fallback when a source has no clock).
//!
//! The caller (sessions.rs) keeps the registry as the published copy: before every event it syncs
//! [`State::phase`] (and a cleared card) from the registry, so lifecycle code that sets the state
//! directly (launch, close, stop, resume) never leaves the machine behind.

use serde_json::Value;

/// Which session engine runs (cbox.json `"engine"`): `v2` (default) = this state machine plus
/// checked delivery; `v1` = the 1.8.x screen-derived path, kept one release as a rollback.
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub enum Engine {
    V1,
    #[default]
    V2,
}

impl Engine {
    /// `None` = default (v2); anything but `v1`/`v2` is an error (cbox.json typos are loud).
    pub fn parse(raw: Option<&str>) -> Result<Engine, String> {
        match raw.map(str::trim) {
            None | Some("v2") => Ok(Engine::V2),
            Some("v1") => Ok(Engine::V1),
            Some(other) => Err(format!("engine must be \"v1\" or \"v2\", not {other:?}")),
        }
    }
}

/// Seconds of clock skew between sources (hook process start, transcript writes) tolerated before
/// an event counts as older than the turn it would end.
pub const SKEW: f64 = 0.5;
/// Seconds beyond which two source times are not compared (see [`stale`]).
pub const CLOCK_WINDOW: f64 = 600.0;
/// Consecutive sightings of Claude's input box that close a dialog (one messy frame is not enough).
pub const MISS_CLOSE: u8 = 2;
/// Consecutive idle-composer sightings that end a hookless command (`/compact`, `!ls`).
pub const CMD_IDLE_CLOSE: u8 = 2;

#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub enum Phase {
    #[default]
    Starting,
    Idle,
    Working,
    Waiting,
    Closing,
    Stopped,
}

impl Phase {
    pub fn as_str(self) -> &'static str {
        match self {
            Phase::Starting => "starting",
            Phase::Idle => "idle",
            Phase::Working => "working",
            Phase::Waiting => "waiting",
            Phase::Closing => "closing",
            Phase::Stopped => "stopped",
        }
    }

    /// The registry's state string; `archived` counts as stopped, unknown strings as None.
    pub fn from_wire(s: &str) -> Option<Phase> {
        Some(match s {
            "starting" => Phase::Starting,
            "idle" => Phase::Idle,
            "working" => Phase::Working,
            "waiting" => Phase::Waiting,
            "closing" => Phase::Closing,
            "stopped" | "archived" => Phase::Stopped,
            _ => return None,
        })
    }

    /// A running Claude whose input/dialog state is tracked.
    pub fn live(self) -> bool {
        matches!(self, Phase::Starting | Phase::Idle | Phase::Working | Phase::Waiting)
    }
}

/// Where a session goes once the dialog on show is gone or answered.
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub enum Back {
    /// A dialog of the start phase (before any first message was typed, or a picker): the start
    /// phase goes on.
    Starting,
    /// A picker opened from idle (a slash command): no turn runs, no Stop will come.
    Idle,
    /// A dialog of a running turn (a tool permission).
    #[default]
    Working,
}

impl Back {
    fn phase(self) -> Phase {
        match self {
            Back::Starting => Phase::Starting,
            Back::Idle => Phase::Idle,
            Back::Working => Phase::Working,
        }
    }
}

/// A prompt card: the wire prompt value (as sessions.rs builds it, `_ident` included) plus what
/// the rules need from it.
#[derive(Clone, Debug, PartialEq)]
pub struct Card {
    /// `permission` | `menu` | `question` | `trust` | ...
    pub kind: String,
    pub value: Value,
}

impl Card {
    pub fn new(kind: impl Into<String>, value: Value) -> Self {
        Self { kind: kind.into(), value }
    }
    fn menu(&self) -> bool {
        self.kind == "menu"
    }
}

/// Pid-file `status`.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Status {
    Idle,
    Busy,
    Waiting,
    /// Anything else (`shell`, a new value): never a change.
    Other,
}

impl Status {
    pub fn parse(s: Option<&str>) -> Status {
        match s.map(str::trim) {
            Some("idle") => Status::Idle,
            Some("busy") => Status::Busy,
            Some("waiting") => Status::Waiting,
            _ => Status::Other,
        }
    }
}

/// A transcript record that moves the state.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Rec {
    UserPrompt,
    TurnEnd,
    Interrupted,
}

#[derive(Clone, Debug, PartialEq)]
pub enum Hook {
    SessionStart,
    PromptSubmit,
    /// `Stop` or `StopFailure`.
    Stop,
    /// A permission Notification (`notification_type: permission_prompt`, or an untyped one that
    /// says so). `card`: the dialog on screen, else the caller's fallback permission card; None =
    /// nothing to show (never a state then).
    Permission { card: Option<Card> },
    /// `idle_prompt`: Claude waits for input. `confirmed`: the screen agrees (Claude's empty input
    /// box, no spinner) and nothing of ours is in flight.
    IdlePrompt { confirmed: bool },
    /// Live event log (live.rs): a main-thread tool started (a missed prompt still means a turn).
    ToolStart,
    /// Live event log: Esc during a tool (`PostToolUseFailure` with `is_interrupt`): no Stop comes.
    Interrupted,
    /// Live event log: `PreCompact` (`/compact`, or auto-compaction inside a turn).
    CompactStart,
    /// Live event log: `PostCompact` (or `SessionStart` with source `compact`).
    CompactEnd,
    /// Subagent hooks and anything else: no state change.
    Other,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Timer {
    /// The start deadline passed before the session was ready.
    Start,
}

#[derive(Clone, Debug, PartialEq)]
pub enum Event {
    /// Claude's pid file. `at`: its `statusUpdatedAt` (else `updatedAt`) in seconds. `card`: when
    /// the status is `waiting`, the dialog on screen or the caller's fallback card (a permission
    /// card built from `waitingFor`); None = no card can be shown (never a state then).
    StatusFile { status: Status, at: Option<f64>, card: Option<Card> },
    /// The pid file is missing or unreadable: nothing changes (transcript + hooks carry on).
    StatusGone,
    Transcript { rec: Rec, at: Option<f64> },
    Hook { hook: Hook, at: Option<f64> },
    /// A known dialog on a frame drawn at the current size.
    ScreenDialog(Card),
    /// Claude's input box on a frame drawn at the current size. `empty`: nothing typed in it;
    /// `spinner`: a busy spinner row shows above it.
    ScreenInput { empty: bool, spinner: bool },
    /// Neither (resize, redraw, garbage, an unknown UI). Never a change.
    ScreenUnclear,
    /// A message of ours was confirmed. `command`: a hookless command (`/compact`, `!ls`) that the
    /// input box took: Claude is busy with it until its idle composer is back.
    SendAck { command: bool },
    /// A message was typed (paste + Enter) into this launch.
    Typed,
    /// The start phase handed the first messages to the pump.
    Handed,
    /// The start phase is over (first messages gone, or none).
    Ready,
    /// The phone answered the card (a pick, or keys that closed it).
    Answered,
    Timeout(Timer),
    /// A close began (input sealed).
    Close,
    /// The process exited (or the session was stopped).
    Exited,
}

/// What the caller does besides publishing the phase/card diff.
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum Effect {
    /// Input may go now: kick the pump.
    Kick,
    /// The spinner text is stale: clear `activity`.
    ClearActivity,
    /// Stop the session with this error.
    Stop(&'static str),
}

/// The machine. `phase` and `card` mirror the registry; the rest is what v1 kept in runtime
/// flags (`start_pump`, `start_turn`, `start_typed`, `unclear_from`, `waited_from_idle`,
/// `cmd_busy`/`cmd_idle`, `prompt_miss`, `started`).
#[derive(Clone, Debug, Default, PartialEq)]
pub struct State {
    pub phase: Phase,
    pub card: Option<Card>,
    /// Where a dialog goes back to (meaningful while Waiting).
    pub back: Back,
    /// A SessionStart hook or the ready screen was seen.
    pub started: bool,
    /// The start phase handed the first messages over.
    pub handed: bool,
    /// A first message's turn is running while still starting.
    pub start_turn: bool,
    /// A message was typed while starting: a dialog after that is its turn's (N2).
    pub start_typed: bool,
    /// A hookless command keeps the session working.
    pub cmd_busy: bool,
    pub cmd_idle: u8,
    /// Consecutive input-box sightings while Waiting.
    pub miss: u8,
    /// Source time the running turn started (0 = unknown).
    pub turn_at: f64,
    /// Source time the last turn ended (0 = unknown).
    pub ended_at: f64,
    /// Source time of the newest pid-file status applied (0 = none).
    pub status_at: f64,
    /// The newest pid-file status applied.
    pub status: Option<Status>,
    /// The live event log has a main-thread tool in flight (set by the caller before events): a
    /// pid-file idle does not end the turn then.
    pub hub_busy: bool,
}

impl State {
    /// A fresh launch.
    pub fn launch() -> Self {
        Self::default()
    }
}

/// `at` is older than `since` (both source times). Times further apart than [`CLOCK_WINDOW`] are
/// not compared: they come from different clocks (a restored or fixture transcript, a skewed
/// host), and real lag between sources is seconds.
fn stale(at: Option<f64>, since: f64) -> bool {
    matches!(at, Some(t) if since > 0.0 && t + SKEW < since && since - t < CLOCK_WINDOW)
}

/// Enter `Waiting` with `card`, remembering where to go back to.
fn wait_on(s: &mut State, card: Card) {
    if s.phase != Phase::Waiting {
        s.back = match s.phase {
            // N2 / round 8 F1: a dialog of the start phase goes back to it, unless a first
            // message was typed (then it is that message's turn), but a picker never is a turn.
            Phase::Starting if !s.start_typed || card.menu() => Back::Starting,
            Phase::Starting => Back::Working,
            Phase::Idle if card.menu() => Back::Idle,
            _ => Back::Working,
        };
    }
    s.phase = Phase::Waiting;
    s.card = Some(card);
    s.miss = 0;
}

/// A turn started (hook, transcript row or pid file).
fn turn_started(s: &mut State, at: Option<f64>) {
    if let Some(t) = at {
        // The earliest sighting of this turn wins (a hook process can start late).
        if s.phase != Phase::Working || s.turn_at == 0.0 || t < s.turn_at || s.turn_at < s.ended_at {
            s.turn_at = t;
        }
    }
    match s.phase {
        Phase::Idle => {
            s.phase = Phase::Working;
            s.card = None;
            s.cmd_busy = false;
        }
        Phase::Working => s.cmd_busy = false,
        // P3-2: the dialog may be this turn's: the card stays until it is seen gone, then working.
        Phase::Waiting => s.back = Back::Working,
        _ => {}
    }
}

/// A turn ended (Stop hook, transcript turn end or interrupt, fresh idle pid status).
fn turn_ended(s: &mut State, at: Option<f64>, fx: &mut Vec<Effect>) {
    if let Some(t) = at {
        s.ended_at = s.ended_at.max(t);
    }
    s.cmd_busy = false;
    s.cmd_idle = 0;
    match s.phase {
        Phase::Working | Phase::Waiting => {
            s.phase = Phase::Idle;
            s.card = None;
            s.miss = 0;
            fx.push(Effect::ClearActivity);
            fx.push(Effect::Kick);
        }
        Phase::Starting => s.start_turn = false,
        _ => {}
    }
}

/// The dialog is gone or answered: back to where it came from.
fn dialog_gone(s: &mut State, fx: &mut Vec<Effect>) {
    if s.phase != Phase::Waiting {
        return;
    }
    s.phase = s.back.phase();
    s.card = None;
    s.miss = 0;
    s.back = Back::Working;
    if s.phase == Phase::Idle {
        fx.push(Effect::ClearActivity);
    }
    fx.push(Effect::Kick);
}

/// The transition function. Pure: same input, same output.
pub fn next(state: &State, event: &Event) -> (State, Vec<Effect>) {
    let mut s = state.clone();
    let mut fx = Vec::new();
    // Closing and Stopped take nothing but the exit (a relaunch builds a new State).
    match (s.phase, event) {
        (Phase::Stopped, _) => return (s, fx),
        (Phase::Closing, Event::Exited) => {
            s.phase = Phase::Stopped;
            s.card = None;
            return (s, fx);
        }
        (Phase::Closing, _) => return (s, fx),
        _ => {}
    }
    match event {
        Event::StatusGone | Event::ScreenUnclear => {}
        Event::Close => {
            s.phase = Phase::Closing;
            s.card = None;
        }
        Event::Exited => {
            s.phase = Phase::Stopped;
            s.card = None;
        }
        Event::Timeout(Timer::Start) => {
            // Like v1: only a launch that never became ready (no SessionStart, no ready screen)
            // times out; a started one held by a PC draft or an unknown UI stays starting.
            if s.phase == Phase::Starting && !s.started && !s.handed {
                fx.push(Effect::Stop("start_timeout"));
            }
        }
        Event::Handed => s.handed = true,
        Event::Typed => {
            if s.phase == Phase::Starting || (s.phase == Phase::Waiting && s.back == Back::Starting) {
                s.start_typed = true;
            }
        }
        Event::Ready => {
            if s.phase == Phase::Starting {
                s.handed = true;
                s.started = true;
                // P1-A: a first message's turn is running: working, not idle.
                s.phase = if s.start_turn { Phase::Working } else { Phase::Idle };
                if s.phase == Phase::Idle {
                    fx.push(Effect::ClearActivity);
                }
                fx.push(Effect::Kick);
            }
        }
        Event::Answered => dialog_gone(&mut s, &mut fx),
        Event::SendAck { command } => {
            if *command && s.phase == Phase::Idle {
                s.phase = Phase::Working;
                s.cmd_busy = true;
                s.cmd_idle = 0;
            }
        }
        Event::ScreenDialog(card) => match s.phase {
            Phase::Starting | Phase::Idle | Phase::Working | Phase::Waiting => wait_on(&mut s, card.clone()),
            _ => {}
        },
        Event::ScreenInput { empty, spinner } => match s.phase {
            Phase::Waiting => {
                s.miss = s.miss.saturating_add(1);
                if s.miss >= MISS_CLOSE {
                    dialog_gone(&mut s, &mut fx);
                }
            }
            Phase::Working if s.cmd_busy => {
                s.cmd_idle = if *empty && !*spinner { s.cmd_idle.saturating_add(1) } else { 0 };
                if s.cmd_idle >= CMD_IDLE_CLOSE {
                    s.cmd_busy = false;
                    s.cmd_idle = 0;
                    s.phase = Phase::Idle;
                    fx.push(Effect::ClearActivity);
                    fx.push(Effect::Kick);
                }
            }
            _ => {}
        },
        Event::Hook { hook, at } => match hook {
            Hook::SessionStart => {
                if s.phase == Phase::Starting {
                    s.started = true;
                }
            }
            Hook::PromptSubmit => {
                if s.phase == Phase::Starting {
                    // A turn started while starting: once handed over it ends the start phase.
                    s.start_turn = true;
                    if s.handed {
                        s.phase = Phase::Working;
                        if let Some(t) = at {
                            s.turn_at = *t;
                        }
                    }
                } else {
                    turn_started(&mut s, *at);
                }
            }
            Hook::Stop => {
                if !stale(*at, s.turn_at) {
                    turn_ended(&mut s, *at, &mut fx);
                }
            }
            Hook::Permission { card } => {
                if s.phase != Phase::Starting
                    && let Some(card) = card
                {
                    if s.phase == Phase::Idle {
                        // A permission is a turn's (a missed UserPromptSubmit).
                        s.phase = Phase::Working;
                    }
                    wait_on(&mut s, card.clone());
                }
            }
            Hook::IdlePrompt { confirmed } => {
                if *confirmed && s.phase == Phase::Working {
                    turn_ended(&mut s, *at, &mut fx);
                }
            }
            Hook::ToolStart => {
                if s.phase == Phase::Idle && !stale(*at, s.ended_at) {
                    turn_started(&mut s, *at);
                }
            }
            Hook::Interrupted => {
                if !stale(*at, s.turn_at) {
                    turn_ended(&mut s, *at, &mut fx);
                }
            }
            Hook::CompactStart => {
                // `/compact` from idle: busy until its end. Inside a turn the turn goes on.
                if s.phase == Phase::Idle {
                    s.phase = Phase::Working;
                    s.cmd_busy = true;
                    s.cmd_idle = 0;
                }
            }
            Hook::CompactEnd => {
                if s.phase == Phase::Working && s.cmd_busy {
                    s.cmd_busy = false;
                    s.cmd_idle = 0;
                    s.phase = Phase::Idle;
                    fx.push(Effect::ClearActivity);
                    fx.push(Effect::Kick);
                }
            }
            Hook::Other => {}
        },
        Event::Transcript { rec, at } => match rec {
            Rec::UserPrompt => {
                if s.phase == Phase::Starting {
                    // P3-C: only rows after the hand-over are turns of this launch (a resumed
                    // session's history is read before).
                    if s.handed && !stale(*at, s.ended_at) {
                        s.start_turn = true;
                        s.phase = Phase::Working;
                        if let Some(t) = at {
                            s.turn_at = *t;
                        }
                    }
                } else if !stale(*at, s.ended_at) {
                    turn_started(&mut s, *at);
                }
            }
            Rec::TurnEnd | Rec::Interrupted => {
                let starting_ok = s.phase != Phase::Starting || s.handed;
                if starting_ok && !stale(*at, s.turn_at) {
                    turn_ended(&mut s, *at, &mut fx);
                }
            }
        },
        Event::StatusFile { status, at, card } => {
            let Some(t) = *at else {
                // No clock: freshness can't be proven, so it never undoes anything. Only a
                // waiting status with a card to show is taken (like a permission Notification).
                if *status == Status::Waiting
                    && matches!(s.phase, Phase::Idle | Phase::Working | Phase::Waiting)
                    && let Some(card) = card
                {
                    wait_on(&mut s, card.clone());
                }
                return (s, fx);
            };
            if t <= s.status_at {
                return (s, fx); // older than (or the same as) what was applied: out of order
            }
            let previous = s.status;
            s.status_at = t;
            s.status = Some(*status);
            match (s.phase, *status) {
                (Phase::Starting, _) => {}
                (Phase::Idle, Status::Busy) if t + SKEW >= s.ended_at => {
                    turn_started(&mut s, Some(t));
                }
                // F4: after a restart the turn's start is unknown (0): a fresh idle still ends it.
                (Phase::Working, Status::Idle) if (s.turn_at == 0.0 || t > s.turn_at) && !s.cmd_busy && !s.hub_busy => {
                    turn_ended(&mut s, Some(t), &mut fx);
                }
                (Phase::Idle | Phase::Working | Phase::Waiting, Status::Waiting) => {
                    if let Some(card) = card {
                        if s.phase == Phase::Idle && !card.menu() {
                            s.phase = Phase::Working;
                        }
                        wait_on(&mut s, card.clone());
                    }
                }
                // The dialog the pid file said was open is gone: answered or dismissed on the PC.
                (Phase::Waiting, Status::Busy) if previous == Some(Status::Waiting) => {
                    s.back = Back::Working;
                    dialog_gone(&mut s, &mut fx);
                }
                (Phase::Waiting, Status::Idle) if previous == Some(Status::Waiting) => {
                    turn_ended(&mut s, Some(t), &mut fx);
                }
                _ => {}
            }
        }
    }
    (s, fx)
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    fn card(kind: &str) -> Card {
        Card::new(kind, json!({"kind": kind, "title": kind}))
    }
    fn at(phase: Phase) -> State {
        State { phase, started: true, handed: true, ..State::default() }
    }

    #[test]
    fn unknown_screen_never_moves_any_live_state() {
        for phase in [Phase::Starting, Phase::Idle, Phase::Working, Phase::Waiting] {
            let mut s = at(phase);
            if phase == Phase::Waiting {
                s.card = Some(card("permission"));
            }
            let (n, fx) = next(&s, &Event::ScreenUnclear);
            assert_eq!(n, s);
            assert!(fx.is_empty());
            let (n, fx) = next(&s, &Event::StatusGone);
            assert_eq!(n, s);
            assert!(fx.is_empty());
        }
    }

    #[test]
    fn a_turn_round_trip() {
        let s = at(Phase::Idle);
        let (s, _) = next(&s, &Event::Hook { hook: Hook::PromptSubmit, at: Some(10.0) });
        assert_eq!(s.phase, Phase::Working);
        let (s, fx) = next(&s, &Event::Transcript { rec: Rec::TurnEnd, at: Some(12.0) });
        assert_eq!(s.phase, Phase::Idle);
        assert!(fx.contains(&Effect::Kick));
    }

    fn hook(h: Hook, t: f64) -> Event {
        Event::Hook { hook: h, at: Some(t) }
    }

    fn pid(status: Status, t: f64) -> Event {
        Event::StatusFile { status, at: Some(t), card: None }
    }

    // F4: after a restart the machine starts with turn_at = 0 from a stale `working`; the pid file's
    // idle must end it (it used to need turn_at > 0), unless the live log has a tool in flight.
    #[test]
    fn a_restart_mid_turn_is_ended_by_a_pid_file_idle() {
        let s = at(Phase::Working);
        assert_eq!(s.turn_at, 0.0);
        let (n, fx) = next(&s, &pid(Status::Idle, 50.0));
        assert_eq!(n.phase, Phase::Idle);
        assert!(fx.contains(&Effect::Kick));
        let busy = State { hub_busy: true, ..at(Phase::Working) };
        assert_eq!(next(&busy, &pid(Status::Idle, 50.0)).0.phase, Phase::Working);
        // Seeded from the live log: an idle older than the turn is the previous one's.
        let seeded = State { turn_at: 60.0, ..at(Phase::Working) };
        assert_eq!(next(&seeded, &pid(Status::Idle, 50.0)).0.phase, Phase::Working);
    }

    #[test]
    fn live_log_edges_move_the_machine() {
        // A missed prompt: the first tool still means a turn.
        let (s, _) = next(&at(Phase::Idle), &hook(Hook::ToolStart, 10.0));
        assert_eq!((s.phase, s.turn_at), (Phase::Working, 10.0));
        // A tool row older than the last turn end (async hooks race) changes nothing.
        let ended = State { ended_at: 20.0, ..at(Phase::Idle) };
        assert_eq!(next(&ended, &hook(Hook::ToolStart, 10.0)).0.phase, Phase::Idle);
        // Esc during a tool: idle with no Stop.
        let (s, fx) = next(&s, &hook(Hook::Interrupted, 15.0));
        assert_eq!(s.phase, Phase::Idle);
        assert!(fx.contains(&Effect::Kick));
        // `/compact` from idle is busy until its end.
        let (s, _) = next(&s, &hook(Hook::CompactStart, 20.0));
        assert_eq!((s.phase, s.cmd_busy), (Phase::Working, true));
        assert_eq!(next(&s, &pid(Status::Idle, 25.0)).0.phase, Phase::Working, "cmd_busy holds");
        let (s, fx) = next(&s, &hook(Hook::CompactEnd, 30.0));
        assert_eq!((s.phase, s.cmd_busy), (Phase::Idle, false));
        assert!(fx.contains(&Effect::ClearActivity));
        // Auto-compaction inside a turn: the turn goes on after it.
        let (s, _) = next(&at(Phase::Idle), &hook(Hook::PromptSubmit, 40.0));
        let (s, _) = next(&s, &hook(Hook::CompactStart, 41.0));
        let (s, _) = next(&s, &hook(Hook::CompactEnd, 42.0));
        assert_eq!(s.phase, Phase::Working);
    }
}
