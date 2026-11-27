//! Engine v2: transport-agnostic message delivery into Claude's input box.
//!
//! One message goes in as: Claude's *empty* input box on a current frame → one bracketed paste
//! (typed at most once) → the box shows exactly that text (or Claude's collapsed paste marker) →
//! Enter. Whatever happens in between is reported as an [`Outcome`] that says precisely what
//! reached the program: nothing ([`Outcome::NotTyped`]), the text without its Enter
//! ([`Outcome::Halted`]), both ([`Outcome::Entered`]), or unknown ([`Outcome::Failed`]). The
//! caller never types the same message again unless the box is proven empty; "delivered" comes
//! only from Claude itself (the transcript user record or the UserPromptSubmit hook with that
//! text), see [`Tracker`] (and sessions.rs `match_outbox` / `on_hook` for the persisted outbox).
//!
//! The screen only answers "what is in the input box" ([`read_box`]); an unclear frame (resize,
//! redraw) is waited out and nudged once, never treated as a state.
//!
//! [`Transport`] hides where the bytes go: a box session's own PTY ([`PtyTransport`]) or, in
//! wave 3, a WezTerm pane through `wezterm cli` (same logic, same outcomes).

use super::prompts::{Screen, classify, input_empty, input_shows};
use super::pty::{Guard, PtyProc, WriteError, key_bytes, paste_bytes};
use std::collections::VecDeque;
use std::sync::{Arc, Weak};
use std::time::{Duration, Instant};

/// Wire/log reasons (the same strings v1 uses).
pub const PROMPT_OPEN: &str = "prompt_open";
pub const SCREEN_UNCLEAR: &str = "screen_unclear";
pub const INPUT_DRAFT: &str = "input_draft";
pub const BOX_EMPTY: &str = "input_empty";
pub const CLOSED: &str = "the program has exited";

/// Lines of screen read for a box check.
pub const SCREEN_LINES: usize = 1000;

/// A key the delivery (or a prompt answer) presses.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Key {
    Enter,
    Escape,
    Up,
    Down,
    Tab,
    Digit(u8),
}

impl Key {
    /// The name pty.rs `key_bytes` and the wire `/keys` use.
    pub fn name(self) -> &'static str {
        match self {
            Key::Enter => "Enter",
            Key::Escape => "Escape",
            Key::Up => "Up",
            Key::Down => "Down",
            Key::Tab => "Tab",
            Key::Digit(d) => ["1", "2", "3", "4", "5", "6", "7", "8", "9"].get(d.wrapping_sub(1) as usize).copied().unwrap_or(""),
        }
    }
    pub fn bytes(self) -> Option<&'static [u8]> {
        key_bytes(self.name())
    }
}

/// Why a write did not (fully) happen.
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum TxError {
    /// Nothing was written (the check failed, sealed, exited, queue full).
    Refused(String),
    /// Some or all of it may have reached the program.
    Failed(String),
}

/// A check run right before a write's first byte; Err = nothing is written.
pub type Check = Box<dyn FnMut() -> Result<(), String> + Send>;

/// Where the bytes go. The `_if` variants run `check` as close to the write as the transport can
/// (the PTY on its writer thread right before the first byte, so a dialog that opened or a close
/// that sealed input in between still stops it; a CLI transport right before the call).
pub trait Transport: Send + Sync {
    fn write_paste(&self, text: &str) -> Result<(), TxError>;
    fn write_keys(&self, keys: &[Key]) -> Result<(), TxError>;
    /// The last `n` screen lines (plain text).
    fn screen(&self, n: usize) -> Vec<String>;
    /// The screen was drawn at the current size (no resize being redrawn).
    fn frame_current(&self) -> bool {
        true
    }
    /// Ask the program to redraw without typing anything; false = not done.
    fn nudge(&self) -> bool {
        false
    }
    fn write_paste_if(&self, text: &str, mut check: Check) -> Result<(), TxError> {
        check().map_err(TxError::Refused)?;
        self.write_paste(text)
    }
    fn write_keys_if(&self, keys: &[Key], mut check: Check) -> Result<(), TxError> {
        check().map_err(TxError::Refused)?;
        self.write_keys(keys)
    }
}

/// What Claude's input box shows, for `text` (the message being delivered, if typed already).
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum BoxView {
    /// The input box, empty (or only Claude's grey placeholder).
    Empty,
    /// The input box shows `text` (whitespace-insensitive, or the collapsed paste marker).
    Shows,
    /// The input box holds something else.
    Draft,
    /// A known dialog instead of the input box.
    Dialog,
    /// Neither (resize, redraw, unknown UI), or a frame not drawn at the current size.
    Unclear,
}

/// Read the box from a screen (`current`: drawn at the current size).
pub fn read_box(pane: &str, text: Option<&str>, current: bool) -> BoxView {
    if !current {
        return BoxView::Unclear;
    }
    match classify(pane, text) {
        Screen::Input(shown) => match text {
            Some(t) if input_shows(&shown, t) && !input_empty(&shown) => BoxView::Shows,
            _ if input_empty(&shown) => BoxView::Empty,
            _ => BoxView::Draft,
        },
        Screen::Dialog(..) => BoxView::Dialog,
        Screen::Unclear => BoxView::Unclear,
    }
}

fn box_of(tx: &dyn Transport, text: Option<&str>) -> BoxView {
    let current = tx.frame_current();
    read_box(&tx.screen(SCREEN_LINES).join("\n"), text, current)
}

/// Delivery timing.
#[derive(Clone, Copy, Debug)]
pub struct Timing {
    /// How long an unclear screen before the paste is waited out (a redraw after a resize).
    pub ready_wait: Duration,
    /// Pause after the paste before the box is read (Claude renders the paste).
    pub enter_delay: Duration,
    /// How long the pasted text gets to show in the box.
    pub show_wait: Duration,
    /// Extra wait after one redraw nudge when the box stayed unclear.
    pub nudge_wait: Duration,
    /// After the paste, how long the box may read unclear on a current frame before the redraw
    /// nudge goes out (s193: not only at the end of `show_wait`).
    pub early_nudge: Duration,
    pub poll: Duration,
}

/// After the paste, how long Claude's box may read unclear on a frame drawn at the current size
/// before it gets its one redraw nudge (s193). On the user's pc (ConPTY) the screen model reads
/// unclear after the paste while the text sits in Claude's box until a resize redraws it (the
/// 2026-11-22 nudge); 1.9.3.1 sent that nudge only once [`Timing::show_wait`] (3 s) ran out, so every
/// such message waited 3 s before its Enter (pc: "first message entered" 3.3 s after the
/// start, laptop 0.2 s). A paste renders within ~50 ms on laptop; 300 ms of a steady unclear
/// box is no paste still rendering. The nudge types nothing; the Enter still needs the box to
/// show this very text.
pub const EARLY_NUDGE: Duration = Duration::from_millis(300);

/// What a delivery waited for (the log line that shows where a slow Enter's time went).
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub struct Trace {
    /// The paste went in (its first byte) this long after the start; None = never typed.
    pub paste_ms: Option<u64>,
    /// The box showed the text this long after the paste (None = it never did).
    pub shown_ms: Option<u64>,
    /// The redraw nudge went out this long after the paste (None = no nudge).
    pub nudge_ms: Option<u64>,
}

fn ms(d: Duration) -> u64 {
    d.as_millis().min(u64::MAX as u128) as u64
}

impl Default for Timing {
    fn default() -> Self {
        Self {
            ready_wait: Duration::from_millis(1500),
            enter_delay: Duration::from_millis(150),
            show_wait: Duration::from_secs(3),
            nudge_wait: Duration::from_secs(5),
            early_nudge: EARLY_NUDGE,
            poll: Duration::from_millis(50),
        }
    }
}

/// What reached the program.
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum Outcome {
    /// Text and Enter went in (still unconfirmed: Claude confirms it, see [`Tracker`]).
    Entered,
    /// Nothing was written; the reason ([`PROMPT_OPEN`], [`INPUT_DRAFT`], [`SCREEN_UNCLEAR`],
    /// [`BOX_EMPTY`] for a resubmit whose text is gone, or a transport refusal).
    NotTyped(String),
    /// The text went in, its Enter did not: it may sit in the input box.
    Halted(String),
    /// Unknown: bytes may have gone in.
    Failed(String),
}

fn box_reason(view: &BoxView) -> &'static str {
    match view {
        BoxView::Dialog => PROMPT_OPEN,
        BoxView::Draft | BoxView::Shows => INPUT_DRAFT,
        BoxView::Empty => BOX_EMPTY,
        BoxView::Unclear => SCREEN_UNCLEAR,
    }
}

/// Type one message, at most once. `resubmit`: its text is known to be on the input line already
/// (an Enter that was withheld): only Enter, and only if the box shows it. `on_enter` runs right
/// before the Enter's bytes go, after the last check passed (the caller stamps when it went).
pub fn type_message(tx: &Arc<dyn Transport>, text: &str, resubmit: bool, timing: &Timing, on_enter: Box<dyn FnMut() + Send>) -> Outcome {
    type_message_traced(tx, text, resubmit, timing, on_enter, &mut Trace::default())
}

/// [`type_message`], filling `trace` with where its time went.
pub fn type_message_traced(tx: &Arc<dyn Transport>, text: &str, resubmit: bool, timing: &Timing,
                           on_enter: Box<dyn FnMut() + Send>, trace: &mut Trace) -> Outcome {
    let sleep = std::thread::sleep;
    let start = Instant::now();
    if !resubmit {
        // 1. Claude's empty input box (an unclear frame is waited out: a redraw after a resize).
        let until = Instant::now() + timing.ready_wait;
        loop {
            match box_of(&**tx, None) {
                BoxView::Empty => break,
                BoxView::Unclear if Instant::now() < until => sleep(timing.poll),
                view => return Outcome::NotTyped(box_reason(&view).into()),
            }
        }
        // 2. The paste, checked once more right before its first byte.
        let reader = tx.clone();
        let check: Check = Box::new(move || match box_of(&*reader, None) {
            BoxView::Empty => Ok(()),
            view => Err(box_reason(&view).into()),
        });
        let pasting = Instant::now();
        match tx.write_paste_if(text, check) {
            Ok(()) => {}
            Err(TxError::Refused(why)) => return Outcome::NotTyped(why),
            Err(TxError::Failed(why)) => return Outcome::Failed(why),
        }
        trace.paste_ms = Some(ms(pasting - start));
        sleep(timing.enter_delay);
    }
    let pasted = start + Duration::from_millis(trace.paste_ms.unwrap_or(0));
    // 3. The box shows this very text (waited for while the paste renders; one redraw nudge once
    // the screen has read unclear on a current frame for `early_nudge`, or when `show_wait` ends
    // with it unclear). Nothing is typed again here.
    let mut until = Instant::now() + timing.show_wait;
    let mut nudged = false;
    // Since when the box reads unclear on a frame drawn at the current size (None = not now).
    let mut unclear_from: Option<Instant> = None;
    let mut early_tried = false;
    loop {
        let view = box_of(&**tx, Some(text));
        let now = Instant::now();
        let current_unclear = view == BoxView::Unclear && tx.frame_current();
        unclear_from = if current_unclear { unclear_from.or(Some(now)) } else { None };
        match view {
            BoxView::Shows => {
                trace.shown_ms = Some(ms(now - pasted));
                break;
            }
            BoxView::Dialog => return halt_or_not(resubmit, PROMPT_OPEN),
            BoxView::Unclear if !nudged && !early_tried && unclear_from.is_some_and(|t| now - t >= timing.early_nudge)
                && { early_tried = true; tx.nudge() } => {
                nudged = true;
                trace.nudge_ms = Some(ms(now - pasted));
                until = until.max(Instant::now() + timing.nudge_wait);
            }
            _ if now < until => sleep(timing.poll),
            BoxView::Unclear if !nudged && current_unclear && tx.nudge() => {
                nudged = true;
                trace.nudge_ms = Some(ms(now - pasted));
                until = Instant::now() + timing.nudge_wait;
            }
            view => return halt_or_not(resubmit, box_reason(&view)),
        }
    }
    // 4. Enter, checked right before its byte.
    let reader = tx.clone();
    let sent = text.to_owned();
    let mut on_enter = on_enter;
    let check: Check = Box::new(move || match box_of(&*reader, Some(&sent)) {
        BoxView::Shows => {
            on_enter();
            Ok(())
        }
        view => Err(box_reason(&view).into()),
    });
    match tx.write_keys_if(&[Key::Enter], check) {
        Ok(()) => Outcome::Entered,
        Err(TxError::Refused(why)) => halt_or_not(resubmit, &why),
        Err(TxError::Failed(why)) => Outcome::Failed(why),
    }
}

/// A refusal before the Enter: the paste is in (Halted) unless this was a resubmit (then nothing
/// was written now: NotTyped).
fn halt_or_not(resubmit: bool, why: &str) -> Outcome {
    if resubmit { Outcome::NotTyped(why.into()) } else { Outcome::Halted(why.into()) }
}

fn key_run(keys: &[Key]) -> Result<Vec<u8>, TxError> {
    let mut bytes = Vec::new();
    for k in keys {
        bytes.extend_from_slice(k.bytes().ok_or_else(|| TxError::Refused(format!("unknown key {k:?}")))?);
    }
    Ok(bytes)
}

/// A box session's own PTY. Checks run on the PTY's writer thread right before the first byte
/// (with the seal and exit checks the writer always does).
pub struct PtyTransport {
    proc: Arc<PtyProc>,
}

impl PtyTransport {
    pub fn new(proc: Arc<PtyProc>) -> Self {
        Self { proc }
    }

    fn run(&self, bytes: Vec<u8>, check: Option<Check>) -> Result<(), TxError> {
        let weak: Weak<PtyProc> = Arc::downgrade(&self.proc);
        let mut check = check;
        let guard: Guard = Box::new(move |step| {
            let p = weak.upgrade().ok_or(CLOSED)?;
            if p.exit_code().is_some() {
                return Err(CLOSED.into());
            }
            match (step, check.as_mut()) {
                (0, Some(c)) => c(),
                _ => Ok(()),
            }
        });
        match self.proc.write_parts_guarded_wait(vec![(bytes, Duration::ZERO)], guard) {
            Ok(()) => Ok(()),
            Err(WriteError::Refused(why)) => Err(TxError::Refused(why)),
            Err(WriteError::Halted(why)) | Err(WriteError::Failed(why)) => Err(TxError::Failed(why)),
        }
    }
}

impl Transport for PtyTransport {
    fn write_paste(&self, text: &str) -> Result<(), TxError> {
        self.run(paste_bytes(text), None)
    }
    fn write_keys(&self, keys: &[Key]) -> Result<(), TxError> {
        self.run(key_run(keys)?, None)
    }
    fn screen(&self, n: usize) -> Vec<String> {
        self.proc.capture(n).lines().map(str::to_owned).collect()
    }
    fn frame_current(&self) -> bool {
        self.proc.frame_current()
    }
    fn nudge(&self) -> bool {
        self.proc.nudge_redraw()
    }
    fn write_paste_if(&self, text: &str, check: Check) -> Result<(), TxError> {
        self.run(paste_bytes(text), Some(check))
    }
    fn write_keys_if(&self, keys: &[Key], check: Check) -> Result<(), TxError> {
        self.run(key_run(keys)?, Some(check))
    }
}

// ------------------------------------------------------------------ the ordered queue

/// Where one queued message is.
#[derive(Clone, Debug, PartialEq)]
pub enum Stage {
    Queued,
    /// Paste + Enter went in at this time; waits for Claude's confirmation.
    Typed(f64),
    /// The text is in the box without its Enter (resubmit = Enter only).
    Held,
    Delivered,
    Failed(String),
}

#[derive(Clone, Debug, PartialEq)]
pub struct Item {
    pub client_id: String,
    pub text: String,
    pub stage: Stage,
    /// Attempts that wrote nothing (the box was not ready); `max_tries` of them fail it.
    pub tries: u8,
}

/// A transport-agnostic ordered delivery queue: oldest first, one in flight, typed at most once
/// (a typed copy is never typed again automatically: an empty box does not prove Claude never got
/// it), delivered only by Claude's own confirmation (a UserPromptSubmit hook digest or a
/// transcript user record with the same text), bounded retries of attempts that wrote nothing. Box sessions keep
/// their persisted outbox (sessions.rs) with the same rules; computer sessions (wave 3) use this.
#[derive(Clone, Debug, Default)]
pub struct Tracker {
    pub items: VecDeque<Item>,
    pub max_tries: u8,
    /// Seconds a typed message waits for its confirmation before the box decides.
    pub confirm_wait: f64,
}

/// What to do with a typed message that Claude has not confirmed after `confirm_wait`.
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum Settle {
    Wait,
    /// Its text is still in the box: the Enter was lost (Enter-only retry later).
    Held,
    /// Can't tell (the box is empty or unreadable): failed `unconfirmed`; it may still pair later,
    /// and only the user retries it.
    Unconfirmed,
}

fn same_text(a: &str, b: &str) -> bool {
    a.split_whitespace().eq(b.split_whitespace())
}

impl Tracker {
    pub fn new(max_tries: u8, confirm_wait: f64) -> Self {
        Self { items: VecDeque::new(), max_tries, confirm_wait }
    }

    /// Queue a message. The same client_id again is the phone retrying: a queued, typed, held or
    /// delivered copy is left as it is (never typed twice); only a failed one is queued again (at
    /// the end, as a new message).
    pub fn push(&mut self, client_id: &str, text: &str) {
        if let Some(at) = self.items.iter().position(|i| i.client_id == client_id) {
            if !matches!(self.items[at].stage, Stage::Failed(_)) {
                return;
            }
            self.items.remove(at);
        }
        self.items.push_back(Item { client_id: client_id.into(), text: text.into(), stage: Stage::Queued, tries: 0 });
    }

    /// The next message to type when the session takes input: none while one is in flight or text
    /// sits in the box (except that very message's Enter-only retry).
    pub fn next(&self) -> Option<&Item> {
        if self.items.iter().any(|i| matches!(i.stage, Stage::Typed(_))) {
            return None;
        }
        if let Some(held) = self.items.iter().find(|i| i.stage == Stage::Held) {
            return Some(held);
        }
        self.items.iter().find(|i| i.stage == Stage::Queued)
    }

    /// Record what typing it did.
    pub fn typed(&mut self, client_id: &str, outcome: &Outcome, now: f64) {
        let max = self.max_tries;
        let Some(item) = self.items.iter_mut().find(|i| i.client_id == client_id) else { return };
        item.stage = match outcome {
            Outcome::Entered => Stage::Typed(now),
            // A held text that is gone from the box: never reached Claude's input, type it again.
            Outcome::NotTyped(why) if why == BOX_EMPTY && item.stage == Stage::Held => Stage::Queued,
            Outcome::NotTyped(why) => {
                item.tries = item.tries.saturating_add(1);
                if item.tries >= max { Stage::Failed(why.clone()) } else { item.stage.clone() }
            }
            Outcome::Halted(_) => Stage::Held,
            Outcome::Failed(why) => Stage::Failed(why.clone()),
        };
    }

    fn confirm(&mut self, pick: impl Fn(&Item) -> bool) -> Option<String> {
        // The oldest typed (or held / failed-unsure) copy with that text: hooks come in order.
        let at = self
            .items
            .iter()
            .position(|i| matches!(i.stage, Stage::Typed(_) | Stage::Held) && pick(i))
            .or_else(|| self.items.iter().position(|i| matches!(&i.stage, Stage::Failed(w) if w == "unconfirmed") && pick(i)))?;
        let item = &mut self.items[at];
        item.stage = Stage::Delivered;
        Some(item.client_id.clone())
    }

    /// A UserPromptSubmit hook with this prompt digest ([`super::hook::prompt_digest`]).
    pub fn on_hook(&mut self, digest: &str) -> Option<String> {
        self.confirm(|i| super::hook::prompt_digest(&i.text) == digest)
    }

    /// A transcript user record with this text (only records written after the message was typed
    /// should be passed in: the caller reads from where the transcript was when it typed).
    pub fn on_user_record(&mut self, text: &str) -> Option<String> {
        self.confirm(|i| same_text(&i.text, text))
    }

    /// Decide for an unconfirmed typed message once `confirm_wait` passed. `view`: the box now;
    /// `quiet`: Claude idle with no spinner.
    pub fn settle(&mut self, now: f64, view: &BoxView, quiet: bool) -> Vec<(String, Settle)> {
        let mut out = Vec::new();
        let wait = self.confirm_wait;
        for item in self.items.iter_mut() {
            let Stage::Typed(at) = item.stage else { continue };
            if now - at < wait {
                out.push((item.client_id.clone(), Settle::Wait));
                continue;
            }
            // Its text still in a quiet box: the Enter was lost. Anything else is unknown.
            let verdict = match view {
                BoxView::Shows if quiet => Settle::Held,
                BoxView::Shows => Settle::Wait,
                _ => Settle::Unconfirmed,
            };
            item.stage = match verdict {
                Settle::Held => Stage::Held,
                Settle::Wait => item.stage.clone(),
                _ => Stage::Failed("unconfirmed".into()),
            };
            out.push((item.client_id.clone(), verdict));
        }
        out
    }

    /// Drop settled messages beyond the newest `keep`.
    pub fn prune(&mut self, keep: usize) {
        while self.items.len() > keep {
            match self.items.iter().position(|i| matches!(i.stage, Stage::Delivered | Stage::Failed(_))) {
                Some(at) => {
                    self.items.remove(at);
                }
                None => break,
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::sync::Mutex;
    use std::sync::atomic::{AtomicUsize, Ordering};

    const DIALOG: &str = include_str!("../../tests/fixtures/cbox/panes/permission_bash.txt");

    /// A Claude screen as lossy as a terminal: the paste may render late or never, a dialog may
    /// open at any screen read, a frame may be unclear (a resize redraw).
    #[derive(Default)]
    struct Fake {
        draft: String,
        /// Screen reads until a paste renders (None = never; Some(0) = at once).
        lag: Option<usize>,
        /// Text pasted but not rendered yet, and the reads left until it renders.
        pending: Option<(String, Option<usize>)>,
        dialog: bool,
        /// A dialog opens at this screen read (counted from 1).
        dialog_at: Option<usize>,
        /// Screen reads that are unclear (a redraw), from the start.
        unclear_reads: usize,
        reads: usize,
        writes: Vec<String>,
        /// ConPTY on pc: after a paste the screen model reads unclear (the text is in Claude's
        /// box) until a resize redraws it (a redraw nudge).
        stale_after_paste: bool,
        stale: bool,
        nudges: usize,
    }

    struct Mock(Mutex<Fake>);

    fn input_screen(text: &str) -> String {
        let rule = "─".repeat(100);
        format!(" ▐▛███▛█   Claude Code v2.1.330\n▝▜██████▀  Haiku 5.5 · Claude Max\n\n\n{rule}\n❯ {text}\n{rule}\n  ◐ medium · /effort")
    }

    impl Transport for Mock {
        fn write_paste(&self, text: &str) -> Result<(), TxError> {
            let mut f = self.0.lock().unwrap();
            f.writes.push(format!("paste:{text}"));
            f.stale = f.stale_after_paste;
            match f.lag {
                Some(0) => f.draft = text.to_owned(),
                lag => f.pending = Some((text.to_owned(), lag)),
            }
            Ok(())
        }
        fn write_keys(&self, keys: &[Key]) -> Result<(), TxError> {
            let mut f = self.0.lock().unwrap();
            f.writes.push(format!("keys:{}", keys.iter().map(|k| k.name()).collect::<Vec<_>>().join("+")));
            if keys == [Key::Enter] && !f.dialog {
                f.draft.clear();
            }
            Ok(())
        }
        fn screen(&self, _n: usize) -> Vec<String> {
            let mut f = self.0.lock().unwrap();
            f.reads += 1;
            if f.dialog_at.is_some_and(|at| f.reads >= at) {
                f.dialog = true;
            }
            if let Some((text, Some(lag))) = f.pending.clone() {
                if lag <= 1 {
                    f.draft = text;
                    f.pending = None;
                } else {
                    f.pending = Some((text, Some(lag - 1)));
                }
            }
            if f.reads <= f.unclear_reads || f.stale {
                return vec!["──── garbage ──".into(), "▝▜█".into()];
            }
            let pane = if f.dialog { DIALOG.to_owned() } else { input_screen(&f.draft) };
            pane.lines().map(str::to_owned).collect()
        }
        fn nudge(&self) -> bool {
            let mut f = self.0.lock().unwrap();
            f.nudges += 1;
            f.stale = false;
            true
        }
    }

    fn mock(f: Fake) -> (Arc<Mock>, Arc<dyn Transport>) {
        let m = Arc::new(Mock(Mutex::new(f)));
        let tx: Arc<dyn Transport> = m.clone();
        (m, tx)
    }

    fn fast() -> Timing {
        Timing {
            ready_wait: Duration::ZERO,
            enter_delay: Duration::ZERO,
            show_wait: Duration::from_millis(30),
            nudge_wait: Duration::from_millis(10),
            // Off unless a test turns it on (the at-the-end nudge rule as before).
            early_nudge: Duration::from_secs(60),
            poll: Duration::from_millis(1),
        }
    }

    /// Paste lands at once (lag 0) unless the test says otherwise.
    fn instant() -> Fake {
        Fake { lag: Some(0), ..Fake::default() }
    }

    fn send(tx: &Arc<dyn Transport>, text: &str, resubmit: bool, timing: &Timing) -> (Outcome, usize) {
        let entered = Arc::new(AtomicUsize::new(0));
        let e = entered.clone();
        let out = type_message(tx, text, resubmit, timing, Box::new(move || {
            e.fetch_add(1, Ordering::SeqCst);
        }));
        (out, entered.load(Ordering::SeqCst))
    }

    fn writes(m: &Mock) -> Vec<String> {
        m.0.lock().unwrap().writes.clone()
    }

    #[test]
    fn an_empty_box_gets_the_paste_then_one_enter() {
        let (m, tx) = mock(instant());
        assert_eq!(send(&tx, "hello there", false, &fast()), (Outcome::Entered, 1));
        assert_eq!(writes(&m), vec!["paste:hello there", "keys:Enter"]);
    }

    #[test]
    fn a_draft_in_the_box_types_nothing() {
        let (m, tx) = mock(Fake { draft: "typed on the PC".into(), ..instant() });
        assert_eq!(send(&tx, "hello", false, &fast()), (Outcome::NotTyped(INPUT_DRAFT.into()), 0));
        assert!(writes(&m).is_empty());
    }

    #[test]
    fn an_open_dialog_types_nothing() {
        let (m, tx) = mock(Fake { dialog: true, ..instant() });
        assert_eq!(send(&tx, "hello", false, &fast()), (Outcome::NotTyped(PROMPT_OPEN.into()), 0));
        assert!(writes(&m).is_empty());
    }

    #[test]
    fn a_dialog_opening_after_the_paste_withholds_the_enter() {
        // Reads: 1 = wait for empty, 2 = the paste's check, 3 = the box after the paste.
        let (m, tx) = mock(Fake { dialog_at: Some(3), ..instant() });
        assert_eq!(send(&tx, "hello", false, &fast()), (Outcome::Halted(PROMPT_OPEN.into()), 0));
        assert_eq!(writes(&m), vec!["paste:hello"], "never an Enter into the dialog");
    }

    #[test]
    fn a_dialog_opening_at_the_enter_check_withholds_the_enter() {
        // Read 3 shows the text, read 4 is the check right before the Enter's byte.
        let (m, tx) = mock(Fake { dialog_at: Some(4), ..instant() });
        assert_eq!(send(&tx, "hello", false, &fast()), (Outcome::Halted(PROMPT_OPEN.into()), 0));
        assert_eq!(writes(&m), vec!["paste:hello"]);
    }

    #[test]
    fn a_paste_that_never_shows_is_halted_without_enter() {
        let (m, tx) = mock(Fake { lag: None, ..Fake::default() });
        let (out, entered) = send(&tx, "lost paste", false, &fast());
        assert!(matches!(out, Outcome::Halted(_)), "{out:?}");
        assert_eq!(entered, 0);
        assert_eq!(writes(&m), vec!["paste:lost paste"]);
    }

    #[test]
    fn a_slow_paste_is_waited_for() {
        let (m, tx) = mock(Fake { lag: Some(5), ..Fake::default() });
        assert_eq!(send(&tx, "slow paste", false, &fast()), (Outcome::Entered, 1));
        assert_eq!(writes(&m), vec!["paste:slow paste", "keys:Enter"]);
    }

    #[test]
    fn an_unclear_screen_is_waited_out_only_within_ready_wait() {
        let (m, tx) = mock(Fake { unclear_reads: 1_000_000, ..instant() });
        assert_eq!(send(&tx, "hello", false, &fast()), (Outcome::NotTyped(SCREEN_UNCLEAR.into()), 0));
        assert!(writes(&m).is_empty());
        let (m, tx) = mock(Fake { unclear_reads: 3, ..instant() });
        let timing = Timing { ready_wait: Duration::from_millis(500), ..fast() };
        assert_eq!(send(&tx, "after redraw", false, &timing), (Outcome::Entered, 1));
        assert_eq!(writes(&m), vec!["paste:after redraw", "keys:Enter"]);
    }

    #[test]
    fn a_resubmit_presses_enter_only_when_its_text_is_in_the_box() {
        let (m, tx) = mock(Fake { draft: "held text".into(), ..instant() });
        assert_eq!(send(&tx, "held text", true, &fast()), (Outcome::Entered, 1));
        assert_eq!(writes(&m), vec!["keys:Enter"]);
        let (m, tx) = mock(instant());
        assert_eq!(send(&tx, "held text", true, &fast()), (Outcome::NotTyped(BOX_EMPTY.into()), 0));
        assert!(writes(&m).is_empty(), "the text is gone: nothing typed, the caller types it anew");
        let (m, tx) = mock(Fake { draft: "something else".into(), ..instant() });
        assert_eq!(send(&tx, "held text", true, &fast()), (Outcome::NotTyped(INPUT_DRAFT.into()), 0));
        assert!(writes(&m).is_empty());
    }

    /// The production timing (sessions.rs `deliver_v2`: no ready wait, 150 ms paste-Enter delay,
    /// SHOW_WAIT 3 s, NUDGE_WAIT 5 s).
    fn production() -> Timing {
        Timing { ready_wait: Duration::ZERO, enter_delay: Duration::from_millis(150), show_wait: Duration::from_secs(3),
                 nudge_wait: Duration::from_secs(5), ..Timing::default() }
    }

    fn timed_send(m: &Arc<Mock>, tx: &Arc<dyn Transport>, timing: &Timing) -> (Outcome, usize, Duration, Trace, usize) {
        let entered = Arc::new(AtomicUsize::new(0));
        let e = entered.clone();
        let mut trace = Trace::default();
        let t0 = Instant::now();
        let out = type_message_traced(tx, "hi from the phone", false, timing, Box::new(move || {
            e.fetch_add(1, Ordering::SeqCst);
        }), &mut trace);
        let nudges = m.0.lock().unwrap().nudges;
        (out, entered.load(Ordering::SeqCst), t0.elapsed(), trace, nudges)
    }

    /// s193 reproduction: pc's 1.9.3.1 rule (the nudge only once `show_wait` ran out) holds a
    /// message whose box reads unclear after the paste for the whole 3 s before its Enter (pc:
    /// "first message entered" 3.3 s after the start).
    #[test]
    fn s193_the_old_rule_waits_the_whole_show_wait_before_the_nudge() {
        let (m, tx) = mock(Fake { stale_after_paste: true, ..instant() });
        let old = Timing { early_nudge: Duration::from_secs(60), ..production() };
        let (out, entered, took, trace, nudges) = timed_send(&m, &tx, &old);
        assert_eq!((out, entered, nudges), (Outcome::Entered, 1, 1));
        assert!(took >= Duration::from_millis(3150), "{took:?}");
        assert!(trace.nudge_ms.is_some_and(|n| n >= 3000), "{trace:?}");
        assert_eq!(writes(&m), vec!["paste:hi from the phone", "keys:Enter"]);
    }

    /// s193: the nudge goes out once the box has read unclear on a current frame for
    /// EARLY_NUDGE: the Enter goes in well under a second, still only once the box shows the text.
    #[test]
    fn s193_an_unclear_box_after_the_paste_is_nudged_early() {
        let (m, tx) = mock(Fake { stale_after_paste: true, ..instant() });
        let (out, entered, took, trace, nudges) = timed_send(&m, &tx, &production());
        assert_eq!((out, entered, nudges), (Outcome::Entered, 1, 1));
        assert!(took < Duration::from_millis(1000), "{took:?}");
        assert!(trace.nudge_ms.is_some_and(|n| (EARLY_NUDGE.as_millis() as u64..1000).contains(&n)), "{trace:?}");
        assert!(trace.shown_ms.is_some_and(|s| s >= trace.nudge_ms.unwrap()), "{trace:?}");
        assert_eq!(writes(&m), vec!["paste:hi from the phone", "keys:Enter"], "typed once, one Enter");
    }

    /// s193: a box that renders the paste at once is never nudged; one that stays unclear even
    /// after the nudge never gets an Enter (Halted, the text may sit in the box).
    #[test]
    fn s193_no_nudge_for_a_clear_box_and_no_enter_into_an_unclear_one() {
        let (m, tx) = mock(instant());
        let (out, entered, _, trace, nudges) = timed_send(&m, &tx, &production());
        assert_eq!((out, entered, nudges, trace.nudge_ms), (Outcome::Entered, 1, 0, None));
        assert!(trace.shown_ms.is_some_and(|s| s < 300), "{trace:?}");
        let (m, tx) = mock(Fake { unclear_reads: 1_000_000, ..instant() });
        // Unclear from the start: nothing typed (the empty box is never confirmed).
        let (out, entered, _, _, _) = timed_send(&m, &tx, &production());
        assert_eq!((out, entered), (Outcome::NotTyped(SCREEN_UNCLEAR.into()), 0));
        assert!(writes(&m).is_empty());
        // Unclear after the paste, and the nudge does not help: no Enter.
        let (m, _) = mock(Fake { stale_after_paste: true, ..instant() });
        let t = Timing { show_wait: Duration::from_millis(400), nudge_wait: Duration::from_millis(200), early_nudge: Duration::from_millis(50), ..fast() };
        m.0.lock().unwrap().unclear_reads = 0;
        struct Stuck(Arc<Mock>);
        impl Transport for Stuck {
            fn write_paste(&self, text: &str) -> Result<(), TxError> { self.0.write_paste(text) }
            fn write_keys(&self, keys: &[Key]) -> Result<(), TxError> { self.0.write_keys(keys) }
            fn screen(&self, n: usize) -> Vec<String> { self.0.screen(n) }
            fn nudge(&self) -> bool { self.0.0.lock().unwrap().nudges += 1; true } // redraws nothing
        }
        let stuck: Arc<dyn Transport> = Arc::new(Stuck(m.clone()));
        let (out, entered, _, trace, nudges) = timed_send(&m, &stuck, &t);
        assert!(matches!(out, Outcome::Halted(ref w) if w == SCREEN_UNCLEAR), "{out:?}");
        assert_eq!((entered, nudges), (0, 1), "one nudge, never an Enter: {trace:?}");
        assert_eq!(writes(&m), vec!["paste:hi from the phone"]);
    }

    // ------------------------------------------------- a `wezterm cli` transport (the shim)

    /// The transport computer sessions use: `wezterm cli send-text` / `get-text`, here against
    /// tests/fixtures/cbox/fake/wezterm_shim.py with claude_v2.py drawing the pane (pane mode).
    #[cfg(unix)]
    struct Cli {
        shim: PathBuf,
        dir: PathBuf,
    }

    #[cfg(unix)]
    use std::path::{Path, PathBuf};

    #[cfg(unix)]
    impl Cli {
        fn call(&self, args: &[&str], stdin: Option<&[u8]>) -> Result<Vec<u8>, TxError> {
            use std::io::Write;
            use std::process::{Command, Stdio};
            let mut cmd = Command::new("python3");
            cmd.arg(&self.shim).args(["cli", "--no-auto-start"]).args(args).env("SHIM_DIR", &self.dir);
            cmd.stdin(Stdio::piped()).stdout(Stdio::piped()).stderr(Stdio::piped());
            let mut child = cmd.spawn().map_err(|e| TxError::Refused(e.to_string()))?;
            if let Some(bytes) = stdin {
                child.stdin.take().unwrap().write_all(bytes).map_err(|e| TxError::Failed(e.to_string()))?;
            }
            drop(child.stdin.take());
            let out = child.wait_with_output().map_err(|e| TxError::Failed(e.to_string()))?;
            if out.status.success() { Ok(out.stdout) } else { Err(TxError::Failed(String::from_utf8_lossy(&out.stderr).into())) }
        }
    }

    #[cfg(unix)]
    impl Transport for Cli {
        fn write_paste(&self, text: &str) -> Result<(), TxError> {
            self.call(&["send-text", "--pane-id", "1"], Some(text.as_bytes())).map(|_| ())
        }
        fn write_keys(&self, keys: &[Key]) -> Result<(), TxError> {
            let bytes = key_run(keys)?;
            self.call(&["send-text", "--pane-id", "1", "--no-paste"], Some(&bytes)).map(|_| ())
        }
        fn screen(&self, _n: usize) -> Vec<String> {
            self.call(&["get-text", "--pane-id", "1"], None)
                .map(|o| String::from_utf8_lossy(&o).lines().map(str::to_owned).collect())
                .unwrap_or_default()
        }
    }

    #[cfg(unix)]
    struct PaneClaude {
        child: std::process::Child,
        tx: Arc<dyn Transport>,
        dir: PathBuf,
        config: PathBuf,
        cwd: PathBuf,
        _tmp: tempfile::TempDir,
    }

    #[cfg(unix)]
    impl PaneClaude {
        fn start(knobs: &[(&str, &str)]) -> PaneClaude {
            let tmp = tempfile::tempdir().unwrap();
            let base = Path::new(env!("CARGO_MANIFEST_DIR")).join("tests/fixtures/cbox/fake");
            let dir = tmp.path().join("shim");
            let (config, cwd) = (tmp.path().join("config"), tmp.path().join("work"));
            for d in [&dir.join("pane-1"), &config, &cwd] {
                std::fs::create_dir_all(d).unwrap();
            }
            let mut cmd = std::process::Command::new("python3");
            cmd.arg(base.join("claude_v2.py")).args(["--session-id", "11111111-2222-4333-8444-555555555555"]);
            cmd.current_dir(&cwd).env("FAKE_PANE_DIR", dir.join("pane-1")).env("CLAUDE_CONFIG_DIR", &config);
            cmd.env("FAKE_TURN_MS", "200");
            for (k, v) in knobs {
                cmd.env(k, v);
            }
            cmd.stdin(std::process::Stdio::null()).stdout(std::process::Stdio::null());
            let child = cmd.spawn().unwrap();
            let tx: Arc<dyn Transport> = Arc::new(Cli { shim: base.join("wezterm_shim.py"), dir: dir.clone() });
            let pc = PaneClaude { child, tx, dir, config, cwd, _tmp: tmp };
            let ready = until(|| box_of(&*pc.tx, None) == BoxView::Empty);
            assert!(ready, "the fake never drew its box: {:?}", pc.tx.screen(50));
            pc
        }
        /// No turn running (no spinner row) and the input box empty.
        fn wait_quiet(&self) -> bool {
            until(|| {
                let screen = self.tx.screen(50);
                !screen.iter().any(|l| l.contains("esc to interrupt")) && read_box(&screen.join("\n"), None, true) == BoxView::Empty
            })
        }
        /// The user messages Claude got (its transcript).
        fn typed(&self) -> Vec<String> {
            let slug: String = self.cwd.to_string_lossy().chars().map(|c| if c.is_ascii_alphanumeric() { c } else { '-' }).collect();
            let path = self.config.join("projects").join(slug).join("11111111-2222-4333-8444-555555555555.jsonl");
            std::fs::read_to_string(path).unwrap_or_default().lines()
                .filter_map(|l| serde_json::from_str::<serde_json::Value>(l).ok())
                .filter(|r| r["type"] == "user" && r["message"]["content"].is_string())
                .map(|r| r["message"]["content"].as_str().unwrap().to_owned())
                .collect()
        }
        fn wait_typed(&self, n: usize) -> Vec<String> {
            until(|| self.typed().len() >= n);
            self.typed()
        }
        fn calls(&self) -> Vec<serde_json::Value> {
            std::fs::read_to_string(self.dir.join("calls.jsonl")).unwrap_or_default().lines()
                .filter_map(|l| serde_json::from_str(l).ok()).collect()
        }
    }

    #[cfg(unix)]
    impl Drop for PaneClaude {
        fn drop(&mut self) {
            let _ = std::fs::write(self.dir.join("pane-1").join("quit"), b"");
            for _ in 0..40 {
                if self.child.try_wait().ok().flatten().is_some() {
                    return;
                }
                std::thread::sleep(Duration::from_millis(25));
            }
            let _ = self.child.kill();
            let _ = self.child.wait();
        }
    }

    /// Poll `ok` until it holds, with a deadline generous enough for a loaded machine (every
    /// poll spawns the python wezterm shim).
    #[cfg(unix)]
    fn until(mut ok: impl FnMut() -> bool) -> bool {
        let deadline = Instant::now() + Duration::from_secs(20);
        loop {
            if ok() {
                return true;
            }
            if Instant::now() >= deadline {
                return false;
            }
            std::thread::sleep(Duration::from_millis(25));
        }
    }

    #[cfg(unix)]
    fn cli_timing() -> Timing {
        Timing { ready_wait: Duration::from_millis(500), enter_delay: Duration::from_millis(50), show_wait: Duration::from_secs(2), ..Timing::default() }
    }

    #[cfg(unix)]
    #[test]
    fn over_the_wezterm_cli_a_message_is_typed_once_and_never_auto_starts() {
        // A turn long enough that the second message cannot outrun it by luck: the fake drops an
        // Enter that comes during a turn, so the test must wait the turn out, not just see an
        // empty box (the box is empty while a turn runs, too).
        let pc = PaneClaude::start(&[("FAKE_TURN_MS", "1500")]);
        assert_eq!(send(&pc.tx, "over the cli", false, &cli_timing()), (Outcome::Entered, 1));
        assert_eq!(pc.wait_typed(1), vec!["over the cli"]);
        let calls = pc.calls();
        assert!(!calls.is_empty());
        assert!(calls.iter().all(|c| c["no_auto_start"] == true), "every call has --no-auto-start");
        // The turn runs (the box stays empty meanwhile), then ends; the next one goes in after it.
        assert!(pc.wait_quiet(), "the first turn never ended: {:?}", pc.tx.screen(50));
        assert_eq!(send(&pc.tx, "second over the cli", false, &cli_timing()), (Outcome::Entered, 1));
        assert_eq!(pc.wait_typed(2), vec!["over the cli", "second over the cli"]);
    }

    #[cfg(unix)]
    #[test]
    fn over_the_wezterm_cli_a_dialog_stops_the_next_message_before_any_byte() {
        let pc = PaneClaude::start(&[]);
        assert_eq!(send(&pc.tx, "DIALOG_ON", false, &cli_timing()), (Outcome::Entered, 1));
        let open = until(|| box_of(&*pc.tx, None) == BoxView::Dialog);
        assert!(open, "{:?}", pc.tx.screen(50));
        let before = pc.calls().iter().filter(|c| c["argv"].to_string().contains("send-text")).count();
        assert_eq!(send(&pc.tx, "into the dialog?", false, &cli_timing()), (Outcome::NotTyped(PROMPT_OPEN.into()), 0));
        let after = pc.calls().iter().filter(|c| c["argv"].to_string().contains("send-text")).count();
        assert_eq!(before, after, "nothing sent while the dialog is open");
    }

    #[cfg(unix)]
    #[test]
    fn over_the_wezterm_cli_a_lost_enter_is_halted_not_retyped() {
        // The first Enter on a draft is dropped: the text stays in the box. `type_message`
        // reports Entered (it cannot see the drop); the Tracker settles it as Held (its text in
        // a quiet box), and the Enter-only resubmit puts it in: typed exactly once.
        let pc = PaneClaude::start(&[("FAKE_DROP_FIRST_ENTER", "1")]);
        let mut t = Tracker::new(3, 0.0);
        t.push("c-1", "enter got lost");
        let out = send(&pc.tx, "enter got lost", false, &cli_timing()).0;
        t.typed("c-1", &out, 0.0);
        std::thread::sleep(Duration::from_millis(300));
        let view = box_of(&*pc.tx, Some("enter got lost"));
        assert_eq!(t.settle(1.0, &view, true), vec![("c-1".into(), Settle::Held)], "{:?}", pc.tx.screen(50));
        let next = t.next().unwrap().clone();
        assert_eq!(next.stage, Stage::Held);
        let out = send(&pc.tx, &next.text, true, &cli_timing()).0;
        assert_eq!(out, Outcome::Entered);
        assert_eq!(pc.wait_typed(1), vec!["enter got lost"]);
        assert_eq!(t.on_user_record("enter got lost").as_deref(), Some("c-1"));
        std::thread::sleep(Duration::from_millis(300));
        assert_eq!(pc.typed(), vec!["enter got lost"], "never twice");
    }

    // ----------------------------------------------------------------------------- Tracker

    fn digest(t: &str) -> String {
        super::super::hook::prompt_digest(t)
    }

    #[test]
    fn the_queue_is_ordered_with_one_in_flight() {
        let mut t = Tracker::new(3, 30.0);
        t.push("a", "first");
        t.push("b", "second");
        assert_eq!(t.next().unwrap().client_id, "a");
        t.typed("a", &Outcome::Entered, 10.0);
        assert!(t.next().is_none(), "one in flight until Claude confirms it");
        assert_eq!(t.on_hook(&digest("first")).as_deref(), Some("a"));
        assert_eq!(t.next().unwrap().client_id, "b");
    }

    #[test]
    fn the_same_client_id_is_never_typed_twice() {
        let mut t = Tracker::new(3, 30.0);
        t.push("a", "once");
        t.push("a", "once");
        assert_eq!(t.items.len(), 1);
        t.typed("a", &Outcome::Entered, 1.0);
        t.push("a", "once");
        assert_eq!(t.items[0].stage, Stage::Typed(1.0));
        assert_eq!(t.on_user_record("  once "), Some("a".into()));
        t.push("a", "once");
        assert_eq!(t.items[0].stage, Stage::Delivered);
        assert!(t.next().is_none());
    }

    #[test]
    fn attempts_that_wrote_nothing_are_bounded() {
        let mut t = Tracker::new(2, 30.0);
        t.push("a", "x");
        t.typed("a", &Outcome::NotTyped(SCREEN_UNCLEAR.into()), 1.0);
        assert_eq!(t.items[0].stage, Stage::Queued);
        t.typed("a", &Outcome::NotTyped(SCREEN_UNCLEAR.into()), 2.0);
        assert_eq!(t.items[0].stage, Stage::Failed(SCREEN_UNCLEAR.into()));
        // The phone's retry of a failed one queues it again, at the end.
        t.push("b", "y");
        t.push("a", "x");
        assert_eq!(t.items.iter().map(|i| i.client_id.as_str()).collect::<Vec<_>>(), vec!["b", "a"]);
        assert_eq!(t.items[1].stage, Stage::Queued);
    }

    #[test]
    fn an_unconfirmed_copy_is_held_or_failed_never_retyped() {
        let mut t = Tracker::new(3, 30.0);
        t.push("a", "x");
        t.typed("a", &Outcome::Entered, 0.0);
        assert_eq!(t.settle(10.0, &BoxView::Empty, true), vec![("a".into(), Settle::Wait)]);
        // Text still in a busy box: wait on; in a quiet box: its Enter was lost.
        assert_eq!(t.settle(40.0, &BoxView::Shows, false), vec![("a".into(), Settle::Wait)]);
        assert_eq!(t.settle(40.0, &BoxView::Shows, true), vec![("a".into(), Settle::Held)]);
        assert_eq!(t.next().unwrap().stage, Stage::Held, "Enter-only retry");
        t.typed("a", &Outcome::Entered, 41.0);
        // Box empty after the wait: unknown, never typed again automatically.
        assert_eq!(t.settle(80.0, &BoxView::Empty, true), vec![("a".into(), Settle::Unconfirmed)]);
        assert!(t.next().is_none());
        // A late confirmation still pairs it.
        assert_eq!(t.on_hook(&digest("x")).as_deref(), Some("a"));
        assert_eq!(t.items[0].stage, Stage::Delivered);
    }

    #[test]
    fn a_confirmation_pairs_the_oldest_copy_of_the_same_text() {
        let mut t = Tracker::new(3, 30.0);
        t.push("a", "yes");
        t.typed("a", &Outcome::Entered, 1.0);
        t.push("b", "yes");
        t.typed("a", &Outcome::Entered, 1.0);
        assert_eq!(t.on_hook(&digest("yes")).as_deref(), Some("a"));
        assert_eq!(t.on_hook(&digest("no")), None);
        assert_eq!(t.next().unwrap().client_id, "b");
        t.typed("b", &Outcome::Halted(PROMPT_OPEN.into()), 2.0);
        assert_eq!(t.on_user_record("yes").as_deref(), Some("b"), "a held text that went in after all");
    }

    #[test]
    fn prune_keeps_unsettled_messages() {
        let mut t = Tracker::new(3, 30.0);
        for (i, c) in ["a", "b", "c"].iter().enumerate() {
            t.push(c, c);
            t.typed(c, &Outcome::Entered, i as f64);
            t.on_hook(&digest(c));
        }
        t.push("d", "d");
        t.prune(1);
        assert_eq!(t.items.iter().map(|i| i.client_id.as_str()).collect::<Vec<_>>(), vec!["d"]);
    }
}
