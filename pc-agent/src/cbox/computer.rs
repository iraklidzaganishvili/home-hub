//! Computer sessions, read side (1.9.0 wave 2): the Claude chats the user runs in their own WezTerm on
//! the PC, listed next to the box's phone sessions and readable from the phone's chat screen.
//!
//! [`ComputerManager`] runs [`discover::discover`] about once a second, but only while an app client
//! listed, opened or streamed within the last [`ACTIVE_FOR`] (zero cost with no phone connected).
//! Per chat it tails the transcript with the box's own [`TranscriptReader`], takes the state from
//! the pid file (`waitingFor` → waiting, `status` busy/idle) and falls back to the transcript, and
//! only while a chat is waiting reads its pane (`wezterm cli get-text`, read-only) for the prompt
//! card. Events go on the box's own bus, in the same `session` / `status` / `message` shapes the
//! phone already reads; a chat whose process exited is published once as `stopped` and then drops
//! out of the list.
//!
//! Writes (1.9.0 wave 3, a remote control of the chat the user started on the PC): `send` queues the
//! message (ordered; the ids of messages that may have been typed are kept on disk, see
//! [`ComputerManager::set_store`]) and a per-chat worker types it once Claude is idle: the input box
//! must be provably empty (else `pc_draft` / `box_unclear`), one bracketed paste, Enter once the box
//! shows exactly it, `delivered` when the transcript has the user record (or, for a slash / bash
//! command, its command record or the text leaving the box; see [`super::wezpane::submit`]); never
//! pasted twice: a retry of a message that may have been typed checks for its transcript record
//! or submits the original paste if Claude still identifies it (across a pc-agent restart:
//! `maybe_sent`).
//! Every write is bound to the chat it was matched to ([`ComputerManager::check_bound`]: pid,
//! session id, title, pane, WezTerm process) and checked again right before it; writes into one
//! tab never interleave. Interrupt = Esc only while the screen shows Claude working or a dialog;
//! prompt answers = digit, or arrows + Enter checked on the screen; raw keys only from the live
//! card (`card_rev`) with its dialog positively on a fresh read. Nothing else (no end/rename/show/raw).
//!
//! tmux mode (pc-arch, [`ComputerManager::set_tmux`], `linux.rs`): chats in any terminal are
//! listed; a chat is bound to the tmux pane on its process chain (`Link::Tmux`), never by title; no
//! pane is ever read (cards come from the hook events) and no WezTerm call is made. Keys go only
//! through `tmuxpane::TmuxTransport`; text is never typed into a tmux pane (v1).

mod linux;

use std::collections::{BTreeMap, HashMap, HashSet};
use std::io::{Read, Seek, SeekFrom};
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex, MutexGuard, Weak};
use std::time::{Duration, Instant};

use serde_json::{Value, json};

use super::discover::{self, Attach, ComputerSession, TitleCache};
use super::inbox::{InboxLink, PostError, enqueue_recorded};
use super::live::{self, Fallback, LiveHub, LiveView};
use super::pidfile::{self, ProcTable};
use super::registry::HookRecord;
use super::prompts::{PcBox, Screen, classify, full_body, parse_dialog, pc_input_box, pc_working_row, screen_lines};
use super::sessions::{ApiError, EventBus, attachment_in};
use super::tmuxpane::{self, TmuxBind, TmuxTransport};
use super::transcript::TranscriptReader;
use super::wezpane::{
    self, Binding, BoxView, CliRunner, Delivered, Key, PaneRef, REFUSED_PREFIX, SockGen, Target, SendTiming, Submitted, Transport, TxError, Wez,
    WezPaneTransport, refusal, refusal_code, socket_generation, write_target,
};

/// Id prefix of a computer session (`pc-<Claude sessionId>`).
pub const PREFIX: &str = "pc-";
/// Discovery period while a client is active.
pub const TICK: Duration = Duration::from_secs(1);
/// A client that listed / opened / streamed within this keeps discovery running.
pub const ACTIVE_FOR: Duration = Duration::from_secs(30);
/// A list or open older than this since the last pass runs one first (a phone that just
/// connected never sees a stale or empty list).
const STALE: Duration = Duration::from_secs(3);
/// Pane lines read for a prompt card.
const PROMPT_LINES: usize = 80;

/// 409 code of what a computer session never allows (end, close, resume, rename, show on PC, and
/// attachments where [`ComputerManager::set_attach_dir`] was not called: Windows).
pub const NOT_SUPPORTED: &str = "computer_not_supported";
/// 409: the chat's PC tab could not be matched (`attach: read_only`): nothing can be sent.
pub const READ_ONLY: &str = "computer_read_only";
/// 409: Claude's input box on the PC holds text (Someone is typing there): nothing is pasted.
pub const PC_DRAFT: &str = "pc_draft";
/// 409: interrupt while Claude is not working on the PC.
pub const PC_IDLE: &str = "computer_idle";
/// 409: raw keys while Claude is not asking anything on the PC.
pub const NOT_WAITING: &str = "not_waiting";
/// 503: the chat's PC tab did not answer (WezTerm unreachable, tab gone).
pub const UNAVAILABLE: &str = "unavailable";
/// The `error` of a queued message refused because Someone is typing on the PC (shown verbatim).
pub const DRAFT_TEXT: &str = "Not sent: Someone is typing on the PC (text in Claude's box there)";
/// Longest message (as the box's own sends).
const MAX_TEXT: usize = 64 * 1024;
/// Longest message into a PC chat, in UTF-16 units (Claude turns longer input into a truncation
/// marker, which no box check could match).
const MAX_PC_TEXT: usize = 10_000;
/// 409: the chat's tab on the PC is not the one it was matched to any more (checked before every
/// write): nothing was written.
pub const TAB_CHANGED: &str = wezpane::TAB_CHANGED;
/// 409: another write into the chat's tab is running.
pub const PC_BUSY: &str = "pc_busy";
/// 409: a retry of a message that may already be in the chat on the PC (never typed twice).
pub const MAYBE_SENT: &str = "maybe_sent";
/// 409 of a PC send while `computer-sent.json` is unreadable or malformed (as the kill switch).
pub const SEND_NOT_READY: &str = "computer_send_not_ready";
/// 409: Claude's box on the PC shows text that may be its grey placeholder or a draft.
pub const BOX_UNCLEAR: &str = wezpane::NOT_UNVERIFIED;
/// The `error` of a queued message whose box could not be read as empty (shown verbatim).
pub const BOX_TEXT: &str = "Not sent: Claude's box on the PC shows text that may be a draft; check the PC";
/// How long keys / prompt answers / interrupt wait while a message is being typed into the tab.
const TAB_WAIT: Duration = Duration::from_secs(3);
/// How long the send worker waits for the tab (keys / answers hold it briefly).
const WORKER_TAB_WAIT: Duration = Duration::from_secs(10);
/// One discovery pass ends by this, every wezterm call included.
const PASS_BUDGET: Duration = Duration::from_secs(4);
/// Ids of messages that may have been typed: kept this long, at most this many.
const SENT_KEEP: f64 = 7.0 * 86400.0;
const SENT_MAX: usize = 2000;
/// Delivered / failed queue entries kept for snapshots this long.
const DELIVERED_KEEP: f64 = 600.0;
const FAILED_KEEP: f64 = 3600.0;

/// The box's own claude pids (they are phone sessions, never computer sessions).
pub type OwnPids = Arc<dyn Fn() -> HashSet<u32> + Send + Sync>;

pub fn is_computer_id(id: &str) -> bool {
    id.starts_with(PREFIX)
}

fn lock<T>(m: &Mutex<T>) -> MutexGuard<'_, T> {
    m.lock().unwrap_or_else(|p| p.into_inner())
}

fn wall_now() -> f64 {
    super::pty::now()
}

fn not_found() -> ApiError {
    ApiError { status: 404, code: "not_found", message: "No such session".into() }
}

fn next_epoch(previous: u64, now: f64) -> u64 {
    (previous + 1).max((now * 1000.0) as u64)
}

fn next_revision(previous: u64, now: f64) -> u64 {
    (previous + 1).max(((now - 1_700_000_000.0).max(0.0) * 1000.0) as u64)
}

/// Same option ids as the box's cards: a digit key is its own id, else `p<index>`.
fn stamp_option_ids(prompt: &mut Value) {
    if let Some(options) = prompt["options"].as_array_mut() {
        for (i, option) in options.iter_mut().enumerate() {
            let key = option["key"].as_str().unwrap_or("");
            let id = if key.len() == 1 && key.as_bytes()[0].is_ascii_digit() { key.to_owned() } else { format!("p{i}") };
            option["id"] = json!(id);
        }
    }
}

/// The prompt card of a waiting chat from its pane text: a dialog the parser knows, else a
/// `permission` card with the screen's last lines and no options (the phone never opens a raw
/// terminal for a computer session). Returns (card, identity).
pub fn prompt_card(pane: Option<&str>, waiting_for: &str) -> (Value, String) {
    if let Some(text) = pane
        && let Some((p, ident)) = parse_dialog(Some(text), false).filter(|(p, _)| p.kind != "unknown")
    {
        let mut v = serde_json::to_value(&p).unwrap_or_default();
        if let Some(full) = full_body(&p, &ident) {
            v["full_body"] = json!(full);
        }
        if v["title"].as_str().is_none_or(str::is_empty) && !waiting_for.is_empty() {
            v["title"] = json!(waiting_for);
        }
        return (v, ident);
    }
    let lines = pane.map(screen_lines).unwrap_or_default();
    let ident = format!("permission\u{1e}{waiting_for}\u{1e}{}", lines.join("\u{1e}"));
    (json!({"kind": "permission", "title": waiting_for, "lines": lines, "options": []}), ident)
}

/// State word from the pid file, else the transcript (`working` = its last message streams).
pub fn state_of(status: Option<&str>, waiting_for: Option<&str>, transcript_working: bool) -> &'static str {
    if waiting_for.is_some_and(|w| !w.trim().is_empty()) {
        return "waiting";
    }
    match status {
        Some("busy") => "working",
        Some("idle") => "idle",
        _ if transcript_working => "working",
        _ => "idle",
    }
}

struct Chat {
    info: ComputerSession,
    /// The socket discovery listed panes on (the pane id is valid there only).
    read_socket: Option<PathBuf>,
    /// Prompt revision already answered from the phone (a second answer is stale).
    claimed: u64,
    reader: Arc<Mutex<TranscriptReader>>,
    state: &'static str,
    prompt: Value,
    prompt_fp: String,
    prompt_rev: u64,
    /// tmux mode: the pid file's `waitingFor` / `statusUpdatedAt` when card `prompt_fp` was built.
    prompt_pid: linux::PidMark,
    epoch: u64,
    last_active: f64,
    /// What writes are bound to (None = no live hook record and not matched by a unique title:
    /// read-only).
    binding: Option<Link>,
    /// 1.9.2 F4: the panes this chat was first bound to (kept while read-only too).
    pin: Option<Pin>,
    /// Live state from Claude's hook events (None = the live engine is off).
    live: Option<LiveView>,
    /// [`LiveView::key`] last published.
    live_key: String,
    activity: Option<String>,
    agents_running: usize,
    model: Option<String>,
    /// The fallback firing last logged (once per stretch of rows).
    fb_logged: String,
    /// stop-live: Esc went in from the phone. Claude then holds inbox posts (no enqueue record,
    /// no row) until a prompt is typed in its box, so the next message is typed (once idle), not
    /// posted. Cleared when a typed message is delivered (tmux mode: when a user record that is not
    /// one of ours shows after `stop_floor`, the user typed on the PC).
    phone_stop: bool,
    /// The transcript's message count when `phone_stop` was set.
    stop_floor: usize,
}

/// 1.9.2 F4: a chat's panes as first bound. A Claude process never moves to another pane, so
/// while the same WezTerm process serves a socket a later pass may bind the chat only to the
/// same pane id there; another pane showing its title is not it (read-only until it is).
/// The pin belongs to one Claude process (pid + pid-file start): a chat reopened by another
/// process (`claude --resume` in a new pane, same session id) is bound afresh, by the same rules
/// as a first binding (unique title, on exactly one read pane and one mux pane).
#[derive(Clone, Debug, PartialEq, Eq)]
struct Pin {
    process: (u32, Option<u64>),
    read: (PathBuf, Option<wezpane::SockGen>, u64),
    mux: Option<(Option<wezpane::SockGen>, u64)>,
}

impl Pin {
    fn of(process: (u32, Option<u64>), b: &Binding) -> Self {
        Pin { process, read: (b.read.socket.clone(), b.read_gen, b.read.pane), mux: b.mux.as_ref().map(|(id, _)| (b.mux_gen, *id)) }
    }

    /// `b` names the pinned panes wherever the same processes serve the pinned sockets.
    fn allows(&self, b: &Binding) -> bool {
        let (socket, generation, pane) = &self.read;
        if *socket == b.read.socket && *generation == b.read_gen && *pane != b.read.pane {
            return false;
        }
        match (&self.mux, &b.mux) {
            (Some((generation, id)), Some((bound, _))) => !(*generation == b.mux_gen && id != bound),
            _ => true,
        }
    }

    /// The binding a pass may use for a chat pinned as `pin` (None = read-only), and its pin after.
    /// `process` is the chat's Claude process now; a pin of another process no longer applies.
    fn apply(pin: Option<Pin>, binding: Option<Binding>, process: (u32, Option<u64>)) -> (Option<Binding>, Option<Pin>) {
        let pin = pin.filter(|p| p.process == process);
        match (pin, binding) {
            (Some(p), Some(b)) if !p.allows(&b) => (None, Some(p)),
            (_, Some(b)) => {
                let p = Pin::of(process, &b);
                (Some(b), Some(p))
            }
            (p, None) => (None, p),
        }
    }
}

/// WP-B: a chat bound by its SessionStart hook record instead of its title: the record's Claude
/// (pid + creation time) runs in mux pane `pane` (`WEZTERM_PANE`, an id on the mux socket), listed
/// by the mux served by `generation`. A pane id never names another pane while the same mux runs,
/// and a Claude process never leaves its pane, so this holds while all of it is unchanged.
#[derive(Clone, Debug, PartialEq, Eq)]
struct RecordBind {
    pid: u32,
    proc_start: Option<u64>,
    pane: u64,
    socket: PathBuf,
    generation: SockGen,
}

/// What a chat's writes are bound to: its hook record (first) or its unique title (the fallback);
/// in tmux mode only the tmux pane on its process chain.
#[derive(Clone, Debug, PartialEq, Eq)]
enum Link {
    Title(Binding),
    Record(RecordBind),
    Tmux(TmuxBind),
}

/// The pid file still names Claude `pid` with session `sid`, a live computer session (`host`: the
/// terminal its chain must reach; None = any, tmux mode).
fn pid_file_names(home: &Path, own: &HashSet<u32>, procs: &dyn ProcTable, host: Option<&str>, pid: u32, sid: &str) -> bool {
    discover::candidates_in(&pidfile::read_all(home), own, procs, host).iter().any(|e| e.pid == Some(pid) && e.session_id.as_deref() == Some(sid))
}

impl Chat {
    /// The session object, in the phone-session shape plus `source` / `attach`.
    fn json(&self) -> Value {
        let created = self.info.started_at.map(|ms| ms as f64 / 1000.0).unwrap_or(self.last_active);
        json!({
            "id": self.info.id, "sid": self.info.session_id, "sids": [], "title": self.info.name,
            "cwd": self.info.cwd, "model": self.model, "effort": null, "created": created,
            "last_active": self.last_active.max(created), "state": self.state, "window": false,
            "agents_running": self.agents_running, "activity": self.activity, "prompt": self.prompt, "transcript": null,
            "close_error": null, "epoch": self.epoch, "handed_off": false, "viewer_available": false,
            "source": "computer", "attach": self.info.attach.as_str(),
            // End chat closes its tmux pane (linux.rs `end_tmux`); no pane (or WezTerm) = not offered.
            "can_end": matches!(self.binding, Some(Link::Tmux(_))) && self.state != "stopped",
            "tab_color": self.info.tab_color,
            "live": self.live.as_ref().map(LiveView::wire_json),
        })
    }
}

/// A question card from AskUserQuestion's hook row (`q`), for a waiting chat whose pane shows no
/// dialog the screen parser knows. Returns (card, identity).
fn question_card(q: &Value) -> Option<(Value, String)> {
    let first = q.as_array()?.first()?;
    let title = first["question"].as_str().filter(|t| !t.is_empty()).unwrap_or("Claude has a question");
    let labels: Vec<&str> = first["options"].as_array()?.iter().filter_map(Value::as_str).collect();
    let options: Vec<Value> = labels.iter().enumerate().map(|(i, l)| json!({"key": (i + 1).to_string(), "label": l})).collect();
    let ident = format!("question\u{1e}{title}\u{1e}{}", labels.join("\u{1e}"));
    Some((json!({"kind": "question", "title": title, "lines": [], "options": options}), ident))
}

#[derive(Default)]
struct Inner {
    chats: BTreeMap<String, Chat>,
    /// Per chat: messages sent from the phone, in order.
    outbox: HashMap<String, Vec<Out>>,
    /// Chats with a running send worker.
    workers: HashSet<String>,
}

/// One message sent from the phone into a computer chat.
#[derive(Clone, Debug)]
struct Out {
    client_id: String,
    text: String,
    /// "pending" (queued) | "submitting" (being typed; pending on the wire) | "delivered" | "failed"
    delivery: &'static str,
    error: Option<String>,
    created: f64,
    changed: f64,
    /// When the paste was written (0 = never typed).
    typed: f64,
    /// Transcript messages before it was typed (its user record comes after them).
    floor: usize,
    /// Session id of the transcript its record would be in (set when it is typed).
    floor_sid: Option<String>,
    /// That transcript's length in bytes before it was typed (a command's record comes after).
    byte_floor: u64,
    /// Transcript message id of its user record.
    matched: Option<String>,
    /// Attempts that typed nothing (unclear screen, tab not reachable).
    tries: u8,
    /// A retry (same client_id, same text) of a copy that may have reached Claude: when that copy
    /// was typed (0 = not such a retry). It is never pasted again: a record of the text after that
    /// copy's floor settles it delivered; a proven paste still in the box can get Enter only.
    retry_of: f64,
    /// Evidence observed during the original send, usable only while Claude still shows it.
    paste_proof: Option<PasteProof>,
    /// WP-B: went to Claude's inbox (Ok or Unknown), not typed: `typed` is when it was posted.
    posted: bool,
}

impl Out {
    fn wire_delivery(&self) -> &'static str {
        if self.delivery == "submitting" { "pending" } else { self.delivery }
    }
    /// May still pair with a transcript user record: typed (this try or an earlier one), or a
    /// retry of a copy that may have been. A posted message delivered by its enqueue record still
    /// pairs with the user record Claude writes for it after (so the phone shows it once).
    fn pairable(&self) -> bool {
        self.matched.is_none() && (self.typed > 0.0 || self.retry_of > 0.0) && (self.delivery != "delivered" || self.posted)
    }
}

/// Waits of the send side (tests shorten them).
/// How long a cleanly posted message waits for its transcript record while Claude is still busy.
const POSTED_TURN_CAP: Duration = Duration::from_secs(30 * 60);

#[derive(Clone, Debug)]
pub struct PcTiming {
    pub send: SendTiming,
    /// Worker poll while Claude is busy / a dialog is open.
    pub idle_poll: Duration,
    /// After a delivered message: let the pid file show the new turn before the next one.
    pub settle: Duration,
    /// After an attempt that typed nothing: pause before the next try.
    pub retry_pause: Duration,
    /// Attempts that typed nothing before the message fails.
    pub max_tries: u8,
}

impl Default for PcTiming {
    fn default() -> Self {
        PcTiming {
            send: SendTiming::default(),
            idle_poll: Duration::from_millis(250),
            settle: Duration::from_millis(1500),
            retry_pause: Duration::from_secs(1),
            max_tries: 3,
        }
    }
}

/// Claude's input box as a screen shows it (`pane`: SGR escapes kept where the transport has
/// them; `text`: the message being delivered, if typed; `cols`: the pane's width as `wezterm cli
/// list` gives it; `marker_ok`: a collapsed paste marker may be `text`, see [`shows_exactly`]).
///
/// - Empty only when provably empty: one box row with nothing but blanks after the prompt (a box
///   holding line breaks is not), or exactly one of Claude's `Try "…"` placeholders drawn dim
///   (Claude draws typed text at normal intensity). The same words drawn normally = Draft; a
///   screen without styles to tell by = Unverified (nothing is typed into it). Any other text =
///   Draft.
/// - Shows only on an exact match ([`shows_exactly`]); a match that needs a wrap the width can't
///   prove (width unknown, a character of unsure width at it) = Unverified (no Enter).
pub fn read_box_pc(pane: &str, text: Option<&str>, cols: Option<usize>, marker_ok: bool) -> BoxView {
    match classify(pane, text) {
        Screen::Input(shown) => {
            let Some(b) = pc_input_box(pane) else { return BoxView::Unclear };
            match text.map(|t| shows_exactly(&b, t, cols, marker_ok)) {
                Some(Match::Exact) => return BoxView::Shows,
                Some(Match::Unproven) => return BoxView::Unverified,
                _ => {}
            }
            let blank = |r: &str| r.chars().all(|c| c == ' ' || c == '\u{a0}');
            if !b.bang && b.rest.is_empty() && blank(&b.first) {
                return BoxView::Empty;
            }
            if !b.rest.is_empty() || b.bang || !is_placeholder(&shown) {
                return BoxView::Draft;
            }
            match placeholder_dim(pane, &shown) {
                Some(true) => BoxView::Empty,
                Some(false) => BoxView::Draft,
                None => BoxView::Unverified,
            }
        }
        Screen::Dialog(..) => BoxView::Dialog,
        Screen::Unclear => BoxView::Unclear,
    }
}

/// [`read_box_pc`] without a width or a marker (the box looked at before any paste).
pub fn read_box(pane: &str, text: Option<&str>) -> BoxView {
    read_box_pc(pane, text, None, false)
}

/// One of Claude 2.1's input placeholders, shown before a chat's first message: `Try "<form>"`,
/// `g` = an example file name or `<filepath>` (one token).
fn is_placeholder(shown: &str) -> bool {
    const FIXED: [&str; 4] = ["fix lint errors", "fix typecheck errors", "how do I log an error?", "create a util logging.py that…"];
    const AROUND: [(&str, &str); 4] = [("how does ", " work?"), ("refactor ", ""), ("edit ", " to…"), ("write a test for ", "")];
    let Some(inner) = shown.strip_prefix("Try \"").and_then(|r| r.strip_suffix('"')) else { return false };
    let file = |g: &str| !g.is_empty() && g.chars().count() <= 100 && !g.chars().any(|c| c.is_whitespace() || c == '"');
    FIXED.contains(&inner) || AROUND.iter().any(|(a, b)| inner.strip_prefix(a).and_then(|r| r.strip_suffix(b)).is_some_and(file))
}

/// The style of the box row showing `shown`: Some(true) = every visible character after the
/// prompt character is dim (the first may be inverse instead: Claude's own cursor), Some(false) =
/// one is drawn normally, None = no styles on screen, or not exactly one such row.
fn placeholder_dim(pane: &str, shown: &str) -> Option<bool> {
    if !pane.contains('\x1b') {
        return None;
    }
    let is_row = |line: &&str| {
        let p = wezpane::plain(line);
        let p = p.trim_end();
        p.strip_prefix('❯')
            .or_else(|| p.strip_prefix('>'))
            .is_some_and(|r| r.starts_with([' ', '\u{a0}']) && r.trim_start_matches([' ', '\u{a0}']) == shown)
    };
    let rows: Vec<&str> = pane.lines().filter(is_row).collect();
    let [row] = rows[..] else { return None };
    let cells = wezpane::styled_cells(row);
    let start = cells.iter().position(|c| c.ch == '❯' || c.ch == '>')? + 1;
    let visible: Vec<&wezpane::Cell> = cells[start..].iter().filter(|c| !c.ch.is_whitespace()).collect();
    if visible.is_empty() {
        return None;
    }
    Some(visible.iter().enumerate().all(|(i, c)| c.dim || (i == 0 && c.inverse)))
}

/// `[Pasted text #N]` → Some(0); `[Pasted text #N +L lines]` → Some(L); else None.
fn paste_marker(t: &str) -> Option<usize> {
    let body = t.strip_prefix("[Pasted text #")?.strip_suffix(']')?;
    let digits = body.find(|c: char| !c.is_ascii_digit()).unwrap_or(body.len());
    let (num, rest) = body.split_at(digits);
    if num.is_empty() {
        return None;
    }
    if rest.is_empty() {
        return Some(0);
    }
    let rest = rest.strip_prefix(" +")?;
    let lines = rest.strip_suffix(" lines").or_else(|| rest.strip_suffix(" line"))?;
    if lines.is_empty() || !lines.bytes().all(|b| b.is_ascii_digit()) {
        return None;
    }
    lines.parse().ok().filter(|n| *n > 0)
}

/// Claude's expand hint is attached to the paste ID and clears when that marker is removed.
/// A hand-typed marker does not bring the hint back, and a new paste gets a new ID.
fn active_paste_marker(pane: &str) -> Option<String> {
    let b = pc_input_box(pane)?;
    if b.bang || !b.rest.is_empty() {
        return None;
    }
    let marker = b.first.strip_prefix([' ', '\u{a0}'])?;
    paste_marker(marker)?;
    // Skip the rows above the box, then its top rule, single input row and bottom rule.
    pane.lines()
        .skip(b.above.len() + 3)
        .any(|line| wezpane::plain(line).trim() == "paste again to expand")
        .then(|| marker.to_owned())
}

/// How [`shows_exactly`] read the box.
#[derive(Debug, PartialEq)]
enum Match {
    Exact,
    /// It would be the text only through a wrap the pane's width can't prove.
    Unproven,
    No,
}

/// Columns of the pane Claude's box text can't use: the prompt (`❯ ` / the 2-blank indent) and 2
/// at the right edge. Live on pc (Claude Code 2.1.330, 1.9.2 capture at 120 and 44 columns):
/// rows hold at most `cols - 4` columns, a long word breaks at exactly that, and a word goes to the
/// next row only when the row plus a blank plus the word would pass it.
const BOX_MARGIN: usize = 4;

/// Columns `s` takes, None when a character's width is not surely one column (wide, combining,
/// emoji, control): a wrap next to it can't be checked.
fn cols_of(s: &str) -> Option<usize> {
    let narrow = |c: char| {
        matches!(c as u32, 0x20..=0x7E | 0xA0..=0xAC | 0xAE..=0x2FF | 0x370..=0x482 | 0x48A..=0x52F | 0x531..=0x58F
            | 0x10A0..=0x10FF | 0x1C90..=0x1CBF | 0x1E00..=0x1FFF | 0x2010..=0x2027 | 0x2030..=0x205E | 0x20A0..=0x20C0)
    };
    s.chars().map(|c| narrow(c).then_some(1)).sum()
}

/// fx-send2 F3: Claude's box (`b`, rows as on screen) shows exactly `sent`, as Claude puts a paste
/// in (CR / CRLF as LF, a tab as 4 spaces). Nothing is trimmed but what the screen can't show (a
/// row's trailing blanks): the first row is the prompt, ONE separator blank, then the text; each
/// row below is the 2-blank indent, then the text; no row more or less. A sent line may go on over
/// the next row only as a soft wrap the pane's width (`cols`) explains: the row plus the next word
/// (one character inside a word) would not fit in `cols - BOX_MARGIN`; the blanks where it wrapped
/// may be on either row.
/// A wrap with the width unknown, or next to a character of unsure width, is `Unproven`.
///
/// Claude's collapsed marker for a long paste counts only when `marker_ok` (the caller saw the box
/// provably empty right before its paste) and the box holds exactly that one marker and nothing
/// else, with `sent`'s line count (`[Pasted text #N +L lines]`, L = its newlines; `[Pasted text
/// #N]` only for one line over 800 characters). Residual: a marker can't show whose paste it is;
/// the user pasting text with the same line count into the empty box in the same instant (between the
/// last look and our paste) would read as ours.
fn shows_exactly(b: &PcBox, sent: &str, cols: Option<usize>, marker_ok: bool) -> Match {
    let sent = sent.replace("\r\n", "\n").replace('\r', "\n").replace('\t', "    ");
    let sent = if b.bang {
        match sent.strip_prefix('!') {
            Some(rest) => rest.to_string(),
            None => return Match::No,
        }
    } else {
        sent
    };
    let Some(first) = b.first.strip_prefix([' ', '\u{a0}']) else { return Match::No };
    let mut segs = vec![first];
    for row in &b.rest {
        match row.strip_prefix("  ") {
            Some(seg) => segs.push(seg),
            None if row.is_empty() => segs.push(""),
            None => return Match::No,
        }
    }
    let newlines = sent.matches('\n').count();
    if let Some(lines) = paste_marker(first) {
        let ours = match lines {
            0 => newlines == 0 && sent.encode_utf16().count() > 800,
            n => n == newlines,
        };
        return if marker_ok && ours && segs.len() == 1 { Match::Exact } else { Match::No };
    }
    let mut unproven = false;
    let mut r = 0;
    for line in sent.split('\n') {
        let mut want = line.trim_end_matches(' ');
        let Some(&seg) = segs.get(r) else { return Match::No };
        r += 1;
        let (mut row, mut shown) = (seg, seg);
        while row != want {
            let Some(rest) = want.strip_prefix(row) else { return Match::No };
            if row.is_empty() {
                return Match::No; // an empty row inside a line: a line break, not a wrap
            }
            let k = rest.len() - rest.trim_start_matches(' ').len();
            let after = &rest[k..];
            let unit = if k > 0 { after.split(' ').next().unwrap_or(after) } else { after.chars().next().map_or("", |c| &after[..c.len_utf8()]) };
            match (cols, cols_of(shown), cols_of(unit)) {
                (Some(cols), Some(w_row), Some(w_unit)) => {
                    let width = cols.saturating_sub(BOX_MARGIN);
                    if w_row > width || w_row + k + w_unit <= width {
                        return Match::No; // wider than Claude draws, or it would have fit: not a wrap
                    }
                }
                _ => unproven = true,
            }
            let Some(&next) = segs.get(r) else { return Match::No };
            r += 1;
            let j = next.len() - next.trim_start_matches(' ').len();
            if j > k {
                return Match::No;
            }
            (row, shown, want) = (&next[j..], next, after);
        }
    }
    match (r == segs.len(), unproven) {
        (false, _) => Match::No,
        (true, true) => Match::Unproven,
        (true, false) => Match::Exact,
    }
}

/// A slash command or a bash-mode line: Claude records no user message for it (its ack is its
/// command record, or the text leaving the box).
fn is_command(text: &str) -> bool {
    text.starts_with('/') || text.starts_with('!')
}

/// First `<tag>…</tag>` body, trimmed.
fn tag_body<'a>(text: &'a str, tag: &str) -> Option<&'a str> {
    let open = format!("<{tag}>");
    let start = text.find(&open)? + open.len();
    let end = text[start..].find(&format!("</{tag}>"))? + start;
    Some(text[start..end].trim())
}

/// Claude recorded the command `text` in the transcript after byte `from`: a user record carrying
/// `<command-name>/name</command-name>` with the same `<command-args>`, or `<bash-input>cmd</bash-input>`
/// for `!cmd` (blanks compared collapsed).
fn command_recorded(path: &Path, from: u64, text: &str) -> bool {
    let Ok(mut f) = std::fs::File::open(path) else { return false };
    if f.seek(SeekFrom::Start(from)).is_err() {
        return false;
    }
    let mut buf = Vec::new();
    if f.take(8 << 20).read_to_end(&mut buf).is_err() {
        return false;
    }
    let collapse = |s: &str| s.split_whitespace().collect::<Vec<_>>().join(" ");
    let text = text.trim();
    let (name, args) = match text.strip_prefix('!') {
        Some(cmd) => (None, collapse(cmd)),
        None => {
            let (n, a) = text.split_once(char::is_whitespace).unwrap_or((text, ""));
            (Some(n), collapse(a))
        }
    };
    String::from_utf8_lossy(&buf).lines().filter_map(|l| serde_json::from_str::<Value>(l).ok()).filter(|e| e["type"] == "user").any(|e| {
        let content = match &e["message"]["content"] {
            Value::String(s) => s.clone(),
            Value::Array(blocks) => blocks.iter().filter_map(|b| b["text"].as_str()).collect::<Vec<_>>().join("\n"),
            _ => String::new(),
        };
        match name {
            None => tag_body(&content, "bash-input").is_some_and(|c| collapse(c) == args),
            Some(n) => {
                tag_body(&content, "command-name").is_some_and(|c| c == n || format!("/{c}") == n)
                    && collapse(tag_body(&content, "command-args").unwrap_or("")) == args
            }
        }
    })
}

fn squash(s: &str) -> String {
    s.chars().filter(|c| !c.is_whitespace()).collect()
}

fn api(status: u16, code: &'static str, message: &str) -> ApiError {
    ApiError { status, code, message: message.into() }
}

fn unreachable_api() -> ApiError {
    api(503, UNAVAILABLE, "Could not reach the tab on the PC")
}

/// A write refused before anything was written (a [`refusal`] or another runner error).
fn refused_api(e: &str) -> ApiError {
    match refusal_code(e) {
        Some(TAB_CHANGED) | Some(wezpane::TAB_GONE) => api(409, TAB_CHANGED, "This chat's tab on the PC changed; wait a moment and try again"),
        // tmux mode: the user is using the pane on the PC (§3.4).
        Some(tmuxpane::PC_SCROLLING) => api(409, tmuxpane::PC_SCROLLING, "Someone is scrolling that pane on the PC; nothing was pressed"),
        Some(tmuxpane::PC_SYNCHRONIZED) => api(409, tmuxpane::PC_SYNCHRONIZED, "That pane's window has synchronized panes on the PC; nothing was pressed"),
        Some(tmuxpane::PC_INPUT_OFF) => api(409, tmuxpane::PC_INPUT_OFF, "That pane's input is off on the PC; nothing was pressed"),
        _ => unreachable_api(),
    }
}

/// `client_id`: optional, 1-64 of `[A-Za-z0-9_-]` (as the box's sends).
fn client_id_of(raw: &Value) -> Result<Option<String>, ApiError> {
    match raw {
        Value::Null => Ok(None),
        Value::String(s) if (1..=64).contains(&s.len()) && s.bytes().all(|b| b.is_ascii_alphanumeric() || b == b'-' || b == b'_') => {
            Ok(Some(s.clone()))
        }
        _ => Err(api(400, "bad_client_id", "client_id must be 1-64 letters, digits, '-' or '_'")),
    }
}

/// What an earlier send with the same `client_id` left.
#[derive(Clone, Copy, Debug, PartialEq)]
enum Prior {
    New,
    /// It failed with nothing typed: queue it again.
    Requeue,
    /// Queued, being typed or delivered: that message.
    Existing,
    /// It may have been typed and is retried with the same text: queued, never pasted again
    /// (its record = delivered; its exact text still in the box = Enter only; see `recheck`).
    Recheck,
    /// It may have been typed (and no transcript can tell, e.g. across a restart): never again.
    MaybeSent,
}

/// 409 after some keys went in and the dialog closed or changed: the rest were not pressed.
fn prompt_changed(pressed: usize, of: usize) -> ApiError {
    api(409, "prompt_changed", &format!("The prompt on the PC changed after {pressed} of {of} keys; the rest were not pressed"))
}

fn maybe_sent() -> ApiError {
    api(409, MAYBE_SENT, "This message may already be in the chat on the PC; check there, then send it as a new message if it is missing")
}

/// Records the socket a successful `list` used (discovery's pane ids are valid on it only) and
/// what it listed.
struct ListSocket<'a> {
    inner: &'a dyn CliRunner,
    seen: Mutex<Option<(PathBuf, String)>>,
}

impl CliRunner for ListSocket<'_> {
    fn run(&self, socket: &Path, args: &[&str]) -> Result<String, String> {
        let out = self.inner.run(socket, args);
        if let Ok(listed) = &out
            && args.get(2) == Some(&"list")
        {
            *lock(&self.seen) = Some((socket.to_path_buf(), listed.clone()));
        }
        out
    }
}

/// Every cli call of one discovery pass ends by the pass's deadline (none starts after it).
struct Capped<'a> {
    inner: &'a dyn CliRunner,
    deadline: Instant,
}

impl CliRunner for Capped<'_> {
    fn run(&self, socket: &Path, args: &[&str]) -> Result<String, String> {
        if Instant::now() >= self.deadline {
            return Err(format!("{REFUSED_PREFIX}discovery pass out of time"));
        }
        self.inner.run_by(socket, args, self.deadline)
    }
}

/// Phone messages that may have been typed into a PC chat, by (chat id, client_id), kept in a
/// small JSON file when a path is set: a retry of one is never pasted again, also after a
/// pc-agent restart. Written before the paste (no record = nothing typed).
///
/// The file missing is a first run (empty). Present but unreadable or malformed, the store is
/// `broken`: every PC send is refused (`computer_send_not_ready`) and the file is never written
/// over, so no id it may hold is forgotten. Writes go to a temp file (flushed, synced), then rename.
#[derive(Default)]
struct SentStore {
    path: Option<PathBuf>,
    typed: HashMap<(String, String), f64>,
    broken: Option<String>,
}

/// The rows of a kept `computer-sent.json`, or why it can't be trusted.
fn sent_rows(bytes: &[u8]) -> Result<HashMap<(String, String), f64>, String> {
    let raw: Value = serde_json::from_slice(bytes).map_err(|e| format!("not JSON ({e})"))?;
    if raw["version"].as_u64() != Some(1) {
        return Err("no \"version\": 1".into());
    }
    let rows = raw["typed"].as_array().ok_or("no \"typed\" list")?;
    let mut typed = HashMap::new();
    for r in rows {
        let (Some(chat), Some(cid), Some(at)) = (r["chat"].as_str(), r["client_id"].as_str(), r["at"].as_f64()) else {
            return Err(format!("a bad row {r}"));
        };
        typed.insert((chat.to_owned(), cid.to_owned()), at);
    }
    Ok(typed)
}

impl SentStore {
    fn load(path: PathBuf) -> Self {
        let read = match std::fs::read(&path) {
            // Missing = a first run, but only where it could be written: Windows also says
            // NotFound when a file stands where one of its folders should be.
            Err(e) if e.kind() == std::io::ErrorKind::NotFound => match path.ancestors().skip(1).find(|a| a.exists()) {
                Some(a) if !a.is_dir() => Err(format!("unreadable ({} is not a folder)", a.display())),
                _ => Ok(HashMap::new()),
            },
            Err(e) => Err(format!("unreadable ({e})")),
            Ok(bytes) => sent_rows(&bytes),
        };
        match read {
            Ok(typed) => SentStore { path: Some(path), typed, broken: None },
            Err(why) => {
                let broken = format!(
                    "{} is {why}: sending to PC chats is refused until it is fixed or removed (it is not overwritten)",
                    path.display()
                );
                SentStore { path: Some(path), typed: HashMap::new(), broken: Some(broken) }
            }
        }
    }

    fn save(&self) -> std::io::Result<()> {
        use std::io::Write;
        let Some(path) = &self.path else { return Ok(()) };
        if let Some(why) = &self.broken {
            return Err(std::io::Error::other(why.clone()));
        }
        let rows: Vec<Value> = self.typed.iter().map(|((chat, cid), at)| json!({"chat": chat, "client_id": cid, "at": at})).collect();
        if let Some(dir) = path.parent() {
            std::fs::create_dir_all(dir)?;
        }
        let tmp = path.with_extension("json.tmp");
        let mut file = std::fs::File::create(&tmp)?;
        file.write_all(json!({"version": 1, "typed": rows}).to_string().as_bytes())?;
        file.flush()?;
        file.sync_all()?;
        drop(file);
        std::fs::rename(&tmp, path)?;
        #[cfg(unix)]
        if let Some(dir) = path.parent() {
            let _ = std::fs::File::open(dir).and_then(|d| d.sync_all());
        }
        Ok(())
    }

    fn has(&self, id: &str, cid: &str) -> bool {
        self.typed.contains_key(&(id.to_owned(), cid.to_owned()))
    }

    /// Record (and keep on disk) that `cid` may be typed from now on; false = could not keep it
    /// (then it must not be typed).
    fn mark(&mut self, id: &str, cid: &str) -> bool {
        let now = wall_now();
        self.typed.retain(|_, at| now - *at < SENT_KEEP);
        while self.typed.len() >= SENT_MAX {
            let Some(oldest) = self.typed.iter().min_by(|a, b| a.1.total_cmp(b.1)).map(|(k, _)| k.clone()) else { break };
            self.typed.remove(&oldest);
        }
        let key = (id.to_owned(), cid.to_owned());
        self.typed.insert(key.clone(), now);
        if self.save().is_err() {
            self.typed.remove(&key);
            return false;
        }
        true
    }

    /// Nothing was typed after all (a refusal before the paste).
    fn unmark(&mut self, id: &str, cid: &str) {
        if self.typed.remove(&(id.to_owned(), cid.to_owned())).is_some() {
            let _ = self.save(); // not saved: the record stays (a retry is refused: never typed twice)
        }
    }
}

/// Writes into one chat's tab never interleave: the send worker holds it from its first look
/// through Enter; keys, prompt answers and interrupt wait for it (bounded).
#[derive(Default)]
struct TabLocks {
    busy: Mutex<HashSet<String>>,
    freed: std::sync::Condvar,
}

struct TabGuard<'a> {
    locks: &'a TabLocks,
    id: String,
}

impl TabLocks {
    fn acquire(&self, id: &str, wait: Duration) -> Option<TabGuard<'_>> {
        let deadline = Instant::now() + wait;
        let mut busy = lock(&self.busy);
        while busy.contains(id) {
            let left = deadline.checked_duration_since(Instant::now()).filter(|d| !d.is_zero())?;
            busy = match self.freed.wait_timeout(busy, left) {
                Ok((g, _)) => g,
                Err(p) => p.into_inner().0,
            };
        }
        busy.insert(id.to_owned());
        Some(TabGuard { locks: self, id: id.to_owned() })
    }
}

impl Drop for TabGuard<'_> {
    fn drop(&mut self) {
        lock(&self.locks.busy).remove(&self.id);
        self.locks.freed.notify_all();
    }
}

/// A chat's write binding plus who it belongs to (checked again before every write).
#[derive(Clone, Debug, PartialEq, Eq)]
struct Bound {
    link: Link,
    pid: u32,
    sid: String,
    transcript: PathBuf,
}

#[derive(Clone, Debug)]
struct PasteProof {
    marker: String,
    bound: Bound,
    pane: PaneRef,
    claude_created: u64,
}

/// The transport for one write: the tab [`write_target`] chose, re-checked by `verify` (the chat's
/// pid, session id, title and tab are still the bound ones, and the target is the same).
struct PcTransport<'a> {
    mgr: &'a ComputerManager,
    bound: Bound,
    tx: PaneTx,
    /// The pane's width when the target was chosen (a change = a refusal: the box reader uses it).
    cols: Option<usize>,
}

/// The pane a write goes into: a WezTerm tab, or (tmux mode) a tmux pane, whose transport sends
/// Escape and digits only, each after a full re-check, and never types text or reads the screen.
enum PaneTx {
    Wez(WezPaneTransport),
    Tmux(TmuxTransport),
}

impl PaneTx {
    fn tx(&self) -> &dyn Transport {
        match self {
            PaneTx::Wez(t) => t,
            PaneTx::Tmux(t) => t,
        }
    }
    fn at(&self) -> &PaneRef {
        match self {
            PaneTx::Wez(t) => &t.target,
            PaneTx::Tmux(t) => &t.target.at,
        }
    }
}

impl Transport for PcTransport<'_> {
    fn write_paste(&self, text: &str) -> Result<(), TxError> {
        self.tx.tx().write_paste(text)
    }
    fn write_keys(&self, keys: &[Key]) -> Result<(), TxError> {
        self.tx.tx().write_keys(keys)
    }
    fn screen(&self, n: usize) -> Vec<String> {
        self.tx.tx().screen(n)
    }
    fn screen_styled(&self, n: usize) -> Vec<String> {
        self.tx.tx().screen_styled(n)
    }
    fn verify(&self) -> Result<(), String> {
        if self.mgr.check_bound(&self.bound)? != (Target { at: self.tx.at().clone(), cols: self.cols }) {
            return Err(refusal(TAB_CHANGED, "the chat's tab moved"));
        }
        Ok(())
    }
}

pub struct ComputerManager {
    home: PathBuf,
    procs: Arc<dyn ProcTable + Send + Sync>,
    cli: Arc<dyn CliRunner + Send + Sync>,
    own_pids: OwnPids,
    bus: Arc<EventBus>,
    active_for: Duration,
    last_client: Mutex<Option<Instant>>,
    last_tick: Mutex<Option<Instant>>,
    running: AtomicBool,
    titles: Mutex<TitleCache>,
    inner: Mutex<Inner>,
    passes: std::sync::atomic::AtomicUsize,
    timing: Mutex<PcTiming>,
    /// Ids of messages that may have been typed (see [`ComputerManager::set_store`]).
    sent: Mutex<SentStore>,
    tabs: TabLocks,
    /// Titles read for write checks (apart from discovery's cache, which a pass holds).
    write_titles: Mutex<TitleCache>,
    /// WP-B: hook records + Claude's inbox. Unset = bound by title and typed, as before.
    inbox: std::sync::OnceLock<InboxLink>,
    /// agent.log (set once by the server; unset in tests = silent).
    log: std::sync::OnceLock<super::super::term::Logger>,
    /// Live state from Claude's hook event logs (None = off: the pid-file rule alone, as before).
    live: Mutex<Option<LiveHub>>,
    /// When the event logs were last garbage-collected.
    live_gc: Mutex<f64>,
    /// tmux mode (pc-arch): set = chats bind to tmux panes; WezTerm is never called.
    tmux: std::sync::OnceLock<Arc<tmuxpane::Tmux>>,
    /// The tmux sockets a pass looks at (tests); None = every socket of `/tmp/tmux-<uid>`.
    tmux_sockets: Mutex<Option<Vec<PathBuf>>>,
    /// tmux mode: the kitty tab colours shown on the PC (unset = none).
    tab_colors: std::sync::OnceLock<super::tabcolor::TabColors>,
    /// Where the phone's attachments are (PhoneDrop); unset = files are refused.
    attach_dir: std::sync::OnceLock<PathBuf>,
}

impl ComputerManager {
    pub fn new(
        home: PathBuf,
        procs: Arc<dyn ProcTable + Send + Sync>,
        cli: Arc<dyn CliRunner + Send + Sync>,
        own_pids: OwnPids,
        bus: Arc<EventBus>,
    ) -> Arc<Self> {
        Arc::new(Self {
            home,
            procs,
            cli,
            own_pids,
            bus,
            active_for: ACTIVE_FOR,
            last_client: Mutex::new(None),
            last_tick: Mutex::new(None),
            running: AtomicBool::new(false),
            titles: Mutex::new(TitleCache::new()),
            inner: Mutex::new(Inner::default()),
            passes: Default::default(),
            timing: Mutex::new(PcTiming::default()),
            sent: Mutex::new(SentStore::default()),
            tabs: TabLocks::default(),
            write_titles: Mutex::new(TitleCache::new()),
            inbox: std::sync::OnceLock::new(),
            log: std::sync::OnceLock::new(),
            live: Mutex::new(None),
            live_gc: Mutex::new(0.0),
            tmux: std::sync::OnceLock::new(),
            tmux_sockets: Mutex::new(None),
            tab_colors: std::sync::OnceLock::new(),
            attach_dir: std::sync::OnceLock::new(),
        })
    }

    /// Take files sent with a message (`attachment_ids`) from `dir`, as phone chats do. Set once, at startup.
    pub fn set_attach_dir(&self, dir: PathBuf) {
        let _ = self.attach_dir.set(dir);
    }

    /// Take PC chats' state from Claude's hook event logs in `dir` (live.rs). Set once, at startup.
    pub fn set_live(&self, dir: PathBuf) {
        *lock(&self.live) = Some(LiveHub::new(dir));
    }

    /// The live view of one discovered chat; None = the live engine is off.
    fn live_view(&self, info: &ComputerSession, interrupt_at: Option<f64>, usage: Option<(Option<String>, Value)>, now: f64) -> Option<LiveView> {
        let mut hub = lock(&self.live);
        let hub = hub.as_mut()?;
        let fb = Fallback {
            gone: false,
            pid_status: info.status.clone(),
            pid_at: info.status_updated_at.or(info.updated_at).map(|ms| ms as f64 / 1000.0),
            waiting_for: info.waiting_for.clone(),
            interrupt_at,
            ctx: usage.as_ref().and_then(|(m, u)| live::ctx_from_usage(m.as_deref(), u)),
            model: usage.and_then(|u| u.0),
        };
        Some(match hub.poll(&info.session_id, now) {
            Some((l, _)) => l.view(&fb),
            None => LiveView::from_pidfile(&fb),
        })
    }

    /// Every 10 minutes: delete event logs of sessions not running for a week.
    fn live_gc(&self, now: f64) {
        {
            let mut at = lock(&self.live_gc);
            if now - *at < 600.0 {
                return;
            }
            *at = now;
        }
        if lock(&self.live).is_none() {
            return;
        }
        let table = self.procs.processes();
        let by = pidfile::by_pid(&table);
        let alive: HashSet<String> =
            pidfile::read_all(&self.home).into_iter().filter(|e| pidfile::alive(e, &by, &*self.procs)).filter_map(|e| e.session_id).collect();
        if let Some(hub) = lock(&self.live).as_mut() {
            hub.gc(&alive, now);
        }
    }

    /// Where PC-chat send outcomes are logged (agent.log). Set once, at startup.
    pub fn set_logger(&self, log: super::super::term::Logger) {
        let _ = self.log.set(log);
    }

    fn log(&self, line: &str) {
        if let Some(log) = self.log.get() {
            log(line);
        }
    }

    /// WP-B: bind chats by their live SessionStart hook record (title as the fallback) and post
    /// messages through Claude's inbox where the record has a pipe (typing as the fallback). Set
    /// once, at startup; later calls are ignored.
    pub fn set_inbox(&self, link: InboxLink) {
        let _ = self.inbox.set(link);
    }

    /// The live hook record of a PC chat's Claude: the record of session `sid` written for the very
    /// process discovery found (`pid`; alive with its recorded creation time), not a phone chat's.
    fn record_of(&self, link: &InboxLink, sid: &str, pid: u32) -> Option<HookRecord> {
        link.registry.by_session(sid, &*link.procs).filter(|r| r.pid == pid && r.chat_id.is_none())
    }

    /// Where a message to chat `id` would be posted: its live, postable record. None = typed.
    fn post_target(&self, id: &str) -> Option<(&InboxLink, HookRecord)> {
        let link = self.inbox.get()?;
        let (sid, pid) = lock(&self.inner).chats.get(id).map(|c| (c.info.session_id.clone(), c.info.pid))?;
        let r = self.record_of(link, &sid, pid)?;
        r.postable()?;
        link.inbox.target_ok(&r).then_some((link, r))
    }

    /// stop-live: set or clear the chat's [`Chat::phone_stop`].
    fn set_phone_stop(&self, id: &str, on: bool) {
        if let Some(c) = lock(&self.inner).chats.get_mut(id) {
            c.phone_stop = on;
            if on {
                c.stop_floor = lock(&c.reader).messages().len();
            }
        }
    }

    fn phone_stopped(&self, id: &str) -> bool {
        lock(&self.inner).chats.get(id).is_some_and(|c| c.phone_stop)
    }

    /// Keep the ids of messages that may have been typed in `path` (small JSON; loaded now). A
    /// retry of one of them is refused, also after a restart. Unset: kept in memory only.
    /// Err = the file is there but unreadable or malformed (a loud warning naming it): every PC
    /// send is refused with `computer_send_not_ready` until it is fixed or removed; it is kept as is.
    pub fn set_store(&self, path: PathBuf) -> Result<(), String> {
        let mut sent = lock(&self.sent);
        let memory = std::mem::take(&mut sent.typed);
        *sent = SentStore::load(path);
        sent.typed.extend(memory);
        sent.broken.clone().map_or(Ok(()), Err)
    }

    /// Replace the send-side waits (tests).
    pub fn set_timing(&self, timing: PcTiming) {
        *lock(&self.timing) = timing;
    }

    /// An app client listed, opened or streamed now.
    pub fn touch(&self) {
        *lock(&self.last_client) = Some(Instant::now());
    }

    /// A client was seen within [`ACTIVE_FOR`].
    pub fn active(&self) -> bool {
        lock(&self.last_client).is_some_and(|t| t.elapsed() < self.active_for)
    }

    /// No pass for at least [`ACTIVE_FOR`] (discovery paused with no client, or none yet): the
    /// cached rows may be that old.
    pub fn paused(&self) -> bool {
        lock(&self.last_tick).is_none_or(|t| t.elapsed() >= self.active_for)
    }

    /// Make the last pass `by` older (tests: a pause without waiting it out).
    #[cfg(test)]
    pub fn age_last_pass(&self, by: Duration) {
        let mut t = lock(&self.last_tick);
        *t = t.and_then(|t| t.checked_sub(by));
    }

    /// Discovery passes run so far (tests, diagnostics).
    pub fn passes(&self) -> usize {
        self.passes.load(Ordering::SeqCst)
    }

    /// One pass now if the last one is older than [`STALE`] (or there was none).
    pub fn refresh_if_stale(&self) {
        let stale = lock(&self.last_tick).is_none_or(|t| t.elapsed() >= STALE);
        if stale {
            self.tick();
        }
    }

    /// One loop step: a pass only while a client is active.
    pub fn maybe_tick(&self) -> bool {
        if !self.active() {
            return false;
        }
        self.tick();
        true
    }

    /// The background loop (stops when the manager is dropped).
    pub fn spawn_loop(self: &Arc<Self>) -> std::io::Result<std::thread::JoinHandle<()>> {
        let me: Weak<Self> = Arc::downgrade(self);
        std::thread::Builder::new().name("cbox-computer".into()).spawn(move || {
            loop {
                std::thread::sleep(TICK);
                let Some(m) = me.upgrade() else { return };
                m.maybe_tick();
            }
        })
    }

    /// One discovery pass (skipped if one is still running).
    pub fn tick(&self) {
        if self.running.swap(true, Ordering::SeqCst) {
            return;
        }
        self.pass();
        *lock(&self.last_tick) = Some(Instant::now());
        self.passes.fetch_add(1, Ordering::SeqCst);
        self.running.store(false, Ordering::SeqCst);
    }

    /// One pass: every wezterm call in it (discovery's list and screen reads, the prompt reads of
    /// waiting chats) ends by one deadline, [`PASS_BUDGET`] from its start.
    fn pass(&self) {
        let capped = Capped { inner: &*self.cli, deadline: Instant::now() + PASS_BUDGET };
        let own = (self.own_pids)();
        let tmux_mode = self.tmux.get().cloned();
        // tmux mode: any terminal, bound by the process chain only (no title map, no hook-record
        // WezTerm pane, no WezTerm call); `tmux_links[i]` = chat i's pane binding.
        let (found, bindings, records, read_socket, tmux_links) = if let Some(t) = &tmux_mode {
            let found = self.tmux_discover(t, &own);
            let n = found.len();
            let (found, links): (Vec<ComputerSession>, Vec<Option<TmuxBind>>) = found.into_iter().map(|f| (f.info, f.bind)).unzip();
            (found, vec![None; n], vec![None; n], None, Some(links))
        } else {
            let listing = ListSocket { inner: &capped, seen: Mutex::new(None) };
            let (found, titles) = {
                let mut cache = lock(&self.titles);
                let found = discover::discover(&self.home, &own, &*self.procs, &listing, &mut cache);
                let titles: Vec<Option<String>> = found.iter().map(|cs| cache.get(&cs.transcript).title().map(|t| t.trim().to_owned())).collect();
                (found, titles)
            };
            let listed = lock(&listing.seen).take();
            let read_socket = listed.as_ref().map(|(socket, _)| socket.clone());
            let bindings = self.bindings(&capped, &found, &titles, listed.as_ref());
            let records = self.record_bindings(&capped, &found);
            (found, bindings, records, read_socket, None)
        };
        let mut tmux_links = tmux_links.map(Vec::into_iter);
        // A mux pane a live record names belongs to that record's chat: no other chat is bound to
        // it by its title.
        let claimed: HashSet<(PathBuf, u64)> = records.iter().flatten().map(|r| (r.socket.clone(), r.pane)).collect();
        let on_claimed = |b: &Binding| {
            claimed.contains(&(b.read.socket.clone(), b.read.pane))
                || b.mux.as_ref().is_some_and(|(pane, _)| claimed.iter().any(|(_, p)| p == pane))
        };
        let now = wall_now();
        // 1. Gone chats out (published once as stopped), new ones in, known ones updated.
        let mut work: Vec<(String, Arc<Mutex<TranscriptReader>>, bool)> = Vec::new();
        let mut session_changed: HashSet<String> = HashSet::new();
        {
            let mut inner = lock(&self.inner);
            let keep: HashSet<&str> = found.iter().map(|c| c.id.as_str()).collect();
            let gone: Vec<String> = inner.chats.keys().filter(|id| !keep.contains(id.as_str())).cloned().collect();
            for id in gone {
                self.fail_waiting(&mut inner, &id, "claude_exited");
                inner.outbox.remove(&id);
                if let Some(mut chat) = inner.chats.remove(&id) {
                    chat.state = "stopped";
                    chat.prompt = Value::Null;
                    chat.live = None;
                    chat.activity = None;
                    chat.agents_running = 0;
                    chat.epoch = next_epoch(chat.epoch, now);
                    self.publish_status(&chat);
                    self.bus.publish("session", json!({"session": chat.json()}));
                }
            }
            for ((mut cs, binding), record) in found.into_iter().zip(bindings).zip(records) {
                let pinned = inner.chats.get(&cs.id).and_then(|c| c.pin.clone());
                // WP-B: a live hook record binds first (the pane is the record's, whatever the
                // titles say); the unique title is the fallback. The title pin is kept for later.
                let (binding, pin) = match tmux_links.as_mut() {
                    // tmux mode: `attach` is already set (a pane, or a postable record).
                    Some(links) => (links.next().flatten().map(Link::Tmux), None),
                    None => {
                        let (binding, pin) = match record {
                            Some(r) => (Some(Link::Record(r)), pinned),
                            None => {
                                let binding = binding.filter(|b| !on_claimed(b));
                                let (binding, pin) = Pin::apply(pinned, binding, (cs.pid, cs.started_at));
                                (binding.map(Link::Title), pin)
                            }
                        };
                        // matched by a guess (or not at all), or not its pinned pane: read only
                        cs.attach = if binding.is_none() { Attach::ReadOnly } else { Attach::Ok };
                        (binding, pin)
                    }
                };
                match inner.chats.get_mut(&cs.id) {
                    Some(chat) => {
                        let tmux = |l: &Option<Link>| matches!(l, Some(Link::Tmux(_)));
                        if chat.info.name != cs.name
                            || chat.info.attach != cs.attach
                            || chat.info.cwd != cs.cwd
                            || chat.info.tab_color != cs.tab_color
                            || tmux(&chat.binding) != tmux(&binding)
                        {
                            session_changed.insert(cs.id.clone());
                        }
                        chat.info = cs.clone();
                        chat.read_socket = read_socket.clone();
                        chat.binding = binding;
                        chat.pin = pin;
                        work.push((cs.id.clone(), chat.reader.clone(), false));
                    }
                    None => {
                        let mut reader = TranscriptReader::new(cs.transcript.clone(), cs.id.clone(), None, Some(self.home.clone()));
                        reader.guard = cs.transcript.parent().and_then(Path::parent).map(Path::to_path_buf);
                        let reader = Arc::new(Mutex::new(reader));
                        work.push((cs.id.clone(), reader.clone(), true));
                        session_changed.insert(cs.id.clone());
                        let started = cs.started_at.map(|ms| ms as f64 / 1000.0).unwrap_or(now);
                        inner.chats.insert(
                            cs.id.clone(),
                            Chat {
                                info: cs,
                                read_socket: read_socket.clone(),
                                claimed: 0,
                                reader,
                                state: "idle",
                                prompt: Value::Null,
                                prompt_fp: String::new(),
                                prompt_rev: 0,
                                prompt_pid: (None, None),
                                epoch: next_epoch(0, now),
                                last_active: started,
                                binding,
                                pin,
                                live: None,
                                live_key: String::new(),
                                activity: None,
                                agents_running: 0,
                                model: None,
                                fb_logged: String::new(),
                                phone_stop: false,
                                stop_floor: 0,
                            },
                        );
                    }
                }
            }
        }
        // 2. Transcripts (outside the list lock): new messages go out as `message` events (not on
        //    the first read of a chat: the phone fetches its snapshot).
        // (id, last message streams, its created time, it was interrupted, model + usage of the
        // newest assistant record)
        type Tail = (String, bool, f64, bool, Option<(Option<String>, Value)>);
        let mut tails: Vec<Tail> = Vec::new();
        for (id, reader, first) in &work {
            let (working, created, stopped) = self.pull(id, reader, *first);
            let usage = lock(reader).last_usage.clone();
            tails.push((id.clone(), working, created, stopped, usage));
        }
        // 3. State; the pane is read only for a waiting chat.
        // (info, the record-bound pane on the mux socket): a record-bound chat's card is read from
        // its own pane, never from a pane the title map guessed.
        let infos: Vec<(ComputerSession, Option<(PathBuf, u64)>)> = {
            let inner = lock(&self.inner);
            tails
                .iter()
                .filter_map(|(id, ..)| {
                    inner.chats.get(id).map(|c| {
                        let own = match &c.binding {
                            Some(Link::Record(r)) => Some((r.socket.clone(), r.pane)),
                            _ => None,
                        };
                        (c.info.clone(), own)
                    })
                })
                .collect()
        };
        let mut wez: Option<Option<Wez>> = None;
        type Card = (String, &'static str, Option<(Value, String)>, f64, Option<LiveView>, linux::PidMark);
        let mut cards: Vec<Card> = Vec::new();
        for ((id, working, created, stopped, usage), (info, own)) in tails.into_iter().zip(infos) {
            // Hook-driven when the chat's event log decides it; else the pid-file rule, as before.
            let view = self.live_view(&info, stopped.then_some(created), usage, now);
            let state = view
                .as_ref()
                .and_then(LiveView::wire_state)
                .unwrap_or_else(|| state_of(info.status.as_deref(), info.waiting_for.as_deref(), working));
            let question = view.as_ref().and_then(|v| v.wait.as_ref()).and_then(|w| w.q.as_ref()).and_then(question_card);
            let card = (state == "waiting").then(|| {
                // tmux mode never reads the pane: the card comes from the hook wait alone (§5).
                if tmux_mode.is_some() {
                    return linux::card(view.as_ref().and_then(|v| v.wait.as_ref()), info.waiting_for.as_deref().unwrap_or("").trim());
                }
                let pane = match own {
                    Some((socket, pane)) => Wez::at(&capped, socket).get_text(pane, PROMPT_LINES).ok().map(|l| l.join("\n")),
                    None => info.pane_id.and_then(|pane| {
                        let w = wez.get_or_insert_with(|| read_socket.clone().map(|socket| Wez::at(&capped, socket)));
                        w.as_ref().and_then(|w| w.get_text(pane, PROMPT_LINES).ok()).map(|l| l.join("\n"))
                    }),
                };
                let (card, ident) = prompt_card(pane.as_deref(), info.waiting_for.as_deref().unwrap_or("").trim());
                // AskUserQuestion's own options when the pane shows no dialog the parser knows.
                match question {
                    Some(q) if card["kind"] == "permission" && card["options"].as_array().is_none_or(Vec::is_empty) => q,
                    _ => (card, ident),
                }
            });
            let active = info.updated_at.map(|ms| ms as f64 / 1000.0).unwrap_or(0.0).max(created);
            let mark = (info.waiting_for.clone(), info.status_updated_at);
            cards.push((id, state, card, active, view, mark));
        }
        // 4. Apply and publish.
        let mut inner = lock(&self.inner);
        for (id, state, card, active, view, mark) in cards {
            let Some(chat) = inner.chats.get_mut(&id) else { continue };
            let (activity, agents, model, key) = match &view {
                Some(v) => (v.activity_text(), v.agents_running, v.model.clone(), v.key()),
                None => (None, 0, None, String::new()),
            };
            if let Some(v) = &view
                && let Some(rule) = v.fallback
            {
                let mark = format!("{rule}|{}", v.updated_at);
                if chat.fb_logged != mark {
                    self.log(&format!("pc {id}: live state {}/{} by the {rule} fallback", v.phase.as_str(), v.detail.unwrap_or("-")));
                    chat.fb_logged = mark;
                }
            }
            let live_changed = chat.live_key != key || chat.activity != activity || chat.agents_running != agents;
            let model_changed = model.is_some() && chat.model != model;
            chat.live_key = key;
            chat.activity = activity;
            chat.agents_running = agents;
            if model.is_some() {
                chat.model = model;
            }
            chat.live = view;
            let prompt = match card {
                Some((mut prompt, ident)) => {
                    if chat.prompt_fp != ident {
                        chat.prompt_fp = ident;
                        chat.prompt_rev = next_revision(chat.prompt_rev, now);
                        // Kept from the card's first pass only: a later pass under another dialog
                        // with the same (stale) hook wait must not refresh it.
                        chat.prompt_pid = mark;
                    }
                    prompt["revision"] = json!(chat.prompt_rev);
                    stamp_option_ids(&mut prompt);
                    prompt
                }
                None => {
                    chat.prompt_fp.clear();
                    Value::Null
                }
            };
            let newer = active > chat.last_active;
            if newer {
                chat.last_active = active;
            }
            let status_changed = chat.state != state || chat.prompt != prompt;
            if status_changed || live_changed {
                chat.state = state;
                chat.prompt = prompt;
                chat.epoch = next_epoch(chat.epoch, now);
                self.publish_status(chat);
            }
            // A state change also refreshes the row (as the box does for `state`), and so does new
            // activity (the phone orders its list by `last_active`). A live-only change rides on
            // `status` alone.
            if status_changed || newer || model_changed || session_changed.contains(&id) {
                self.bus.publish("session", json!({"session": chat.json()}));
            }
        }
        drop(inner);
        self.live_gc(now);
    }

    /// Write bindings of a pass's chats: only a chat matched by its title (non-empty, no other live
    /// chat has it, exactly one pane on the listed socket has it: the chat's pane) is writable; with
    /// a mux running, also exactly one mux pane has it, and that pane id is bound (fx-send2 F4; the
    /// mux is listed only when some chat could be bound, through the pass's capped `cli`). A chat
    /// matched any other way (its last prompt seen on a screen) stays read-only.
    fn bindings(&self, cli: &dyn CliRunner, found: &[ComputerSession], titles: &[Option<String>], listed: Option<&(PathBuf, String)>) -> Vec<Option<Binding>> {
        let none = || vec![None; found.len()];
        let Some((socket, out)) = listed else { return none() };
        let panes = wezpane::parse_list(out).unwrap_or_default();
        let read_gen = socket_generation(&*self.procs, socket);
        let mux_gen = wezpane::mux_socket(&self.home, &*self.procs).and_then(|m| socket_generation(&*self.procs, &m));
        let unique = |title: &str| titles.iter().filter(|t| t.as_deref() == Some(title)).count() == 1;
        let candidates = found.iter().zip(titles).any(|(cs, t)| cs.pane_id.is_some() && t.as_deref().is_some_and(|t| !t.is_empty() && unique(t)));
        if !candidates || read_gen.is_none() {
            return none();
        }
        let Ok(mux) = wezpane::mux_panes(&self.home, &*self.procs, cli, socket) else { return none() };
        found
            .iter()
            .zip(titles)
            .map(|(cs, title)| {
                let title = title.as_deref().filter(|t| !t.is_empty() && unique(t))?;
                wezpane::bind(socket, &panes, mux.as_deref(), cs.pane_id?, title, read_gen, mux_gen)
            })
            .collect()
    }

    /// WP-B: record bindings of a pass's chats (None = bind by title). A chat is bound to the mux
    /// pane its live hook record names when the record is of the very Claude discovery found (same
    /// pid, alive with its recorded creation time, not a phone chat's), a mux runs and is served by
    /// one known process, it lists that pane, and no other chat's record names the same pane.
    fn record_bindings(&self, cli: &dyn CliRunner, found: &[ComputerSession]) -> Vec<Option<RecordBind>> {
        let mut out = vec![None; found.len()];
        let Some(link) = self.inbox.get() else { return out };
        let recs: Vec<Option<HookRecord>> =
            found.iter().map(|cs| self.record_of(link, &cs.session_id, cs.pid).filter(|r| r.pane.is_some())).collect();
        if recs.iter().all(Option::is_none) {
            return out;
        }
        let Some(mux) = wezpane::mux_socket(&self.home, &*self.procs) else { return out };
        let Some(generation) = socket_generation(&*self.procs, &mux) else { return out };
        let Ok(panes) = Wez::at(cli, mux.clone()).list() else { return out };
        let mut named: HashMap<u64, usize> = HashMap::new();
        for pane in recs.iter().flatten().filter_map(|r| r.pane) {
            *named.entry(pane).or_default() += 1;
        }
        for (slot, r) in out.iter_mut().zip(recs) {
            let Some((r, pane)) = r.and_then(|r| r.pane.map(|p| (r, p))) else { continue };
            if named.get(&pane) == Some(&1) && panes.iter().any(|p| p.pane_id == pane) {
                *slot = Some(RecordBind { pid: r.pid, proc_start: r.proc_start, pane, socket: mux.clone(), generation });
            }
        }
        out
    }

    fn publish_status(&self, chat: &Chat) {
        self.bus.publish(
            "status",
            json!({"session_id": chat.info.id, "state": chat.state, "activity": chat.activity,
                   "prompt": chat.prompt, "epoch": chat.epoch, "live": chat.live.as_ref().map(LiveView::wire_json)}),
        );
    }

    /// Every running computer session (session objects, newest activity first).
    pub fn sessions(&self) -> Vec<Value> {
        let inner = lock(&self.inner);
        let mut out: Vec<&Chat> = inner.chats.values().collect();
        out.sort_by(|a, b| b.last_active.total_cmp(&a.last_active));
        out.into_iter().map(Chat::json).collect()
    }

    pub fn get(&self, id: &str) -> Result<Value, ApiError> {
        lock(&self.inner).chats.get(id).map(Chat::json).ok_or_else(not_found)
    }

    /// The `cwd` of a computer session (the slash-command list reads it).
    pub fn cwd(&self, id: &str) -> Option<String> {
        lock(&self.inner).chats.get(id).map(|c| c.info.cwd.clone())
    }

    /// The transcript of a computer session (the tool-detail route reads one call from it).
    pub fn transcript(&self, id: &str) -> Option<PathBuf> {
        lock(&self.inner).chats.get(id).map(|c| c.info.transcript.clone())
    }

    /// The pane a computer session is mapped to (wave 3 sends there).
    pub fn attach(&self, id: &str) -> Option<(Attach, Option<u64>)> {
        lock(&self.inner).chats.get(id).map(|c| (c.info.attach, c.info.pane_id))
    }

    /// Every message of the chat's transcript, in wire form, then the queued / failed ones sent
    /// from the phone (a transcript user record that is one of them carries its `client_id`).
    pub fn messages(&self, id: &str) -> Result<Vec<Value>, ApiError> {
        let reader = lock(&self.inner).chats.get(id).map(|c| c.reader.clone()).ok_or_else(not_found)?;
        // As of the last pass (callers run [`ComputerManager::refresh_if_stale`] first); polling
        // here would take new lines away from the loop's `message` events.
        let mut msgs: Vec<Value> = lock(&reader).messages().iter().map(|m| serde_json::to_value(m).unwrap_or_default()).collect();
        let mut inner = lock(&self.inner);
        Self::prune(&mut inner, id);
        let outbox = inner.outbox.get(id).cloned().unwrap_or_default();
        drop(inner);
        for m in &mut msgs {
            Self::annotate(&outbox, m);
        }
        let total = msgs.len();
        for (i, e) in outbox.iter().filter(|e| e.matched.is_none()).enumerate() {
            msgs.push(Self::synthetic(id, e, total + 1 + i));
        }
        Ok(msgs)
    }

    /// The phone's snapshot of a computer session (same shape as the box's; no agent tree).
    pub fn snapshot(&self, id: &str, limit: usize, before: Option<i64>, viewer_available: bool) -> Result<Value, ApiError> {
        self.get(id)?;
        let cursor = self.bus.cursor();
        let mut messages = self.messages(id)?;
        if let Some(before) = before {
            messages.retain(|m| m["seq"].as_i64().is_some_and(|seq| seq < before));
        }
        let start = messages.len().saturating_sub(limit);
        let session = self.get(id)?;
        Ok(json!({"epoch": session["epoch"], "session": session, "messages": messages.split_off(start),
                  "has_more": start > 0, "tree": [], "cursor": cursor,
                  "viewer_available": viewer_available, "now": wall_now()}))
    }
}

// ------------------------------------------------------------------ transcript + queue

impl ComputerManager {
    /// Poll one chat's transcript: new rows go out as `message` events (not on the chat's first
    /// read), paired with the phone's queued messages first. Returns (last message streams, its
    /// created time, it was interrupted).
    fn pull(&self, id: &str, reader: &Arc<Mutex<TranscriptReader>>, first: bool) -> (bool, f64, bool) {
        let mut r = lock(reader);
        let changed = r.poll();
        let all: Vec<Value> = r.messages().iter().map(|m| serde_json::to_value(m).unwrap_or_default()).collect();
        let last = all.last().map(|m| (m["status"] == "streaming", m["created"].as_f64().unwrap_or(0.0), m["status"] == "stopped"));
        drop(r);
        let newly = self.pair(id, &all);
        if self.tmux_mode() {
            self.tmux_release_stop(id, &all);
        }
        let outbox = lock(&self.inner).outbox.get(id).cloned().unwrap_or_default();
        if !first {
            for m in changed {
                let mut value = serde_json::to_value(&m).unwrap_or_default();
                Self::annotate(&outbox, &mut value);
                self.bus.publish("message", json!({"session_id": id, "message": value}));
            }
        }
        // A row read before it paired (an earlier poll): its delivered form now.
        for (cid, row) in newly {
            if let Some(mut value) = all.iter().find(|m| m["id"].as_str() == Some(row.as_str())).cloned() {
                value["client_id"] = json!(cid);
                value["delivery"] = json!("delivered");
                self.bus.publish("message", json!({"session_id": id, "message": value}));
            }
        }
        last.unwrap_or((false, 0.0, false))
    }

    /// Pair typed messages with transcript user records after their floor (same text, ignoring
    /// whitespace; a record pairs once). Returns (client_id, record id) of the new pairs.
    fn pair(&self, id: &str, all: &[Value]) -> Vec<(String, String)> {
        let mut inner = lock(&self.inner);
        let Some(outbox) = inner.outbox.get_mut(id) else { return Vec::new() };
        let mut taken: HashSet<String> = outbox.iter().filter_map(|e| e.matched.clone()).collect();
        let mut newly = Vec::new();
        let now = wall_now();
        for e in outbox.iter_mut().filter(|e| e.pairable()) {
            let want = squash(&e.text);
            let hit = all.iter().skip(e.floor).find(|m| {
                m["role"] == "user" && m["id"].as_str().is_some_and(|mid| !taken.contains(mid)) && squash(m["text"].as_str().unwrap_or("")) == want
            });
            if let Some(mid) = hit.and_then(|m| m["id"].as_str()) {
                taken.insert(mid.to_owned());
                e.matched = Some(mid.to_owned());
                e.delivery = "delivered";
                e.error = None;
                e.changed = now;
                newly.push((e.client_id.clone(), mid.to_owned()));
            }
        }
        newly
    }

    fn annotate(outbox: &[Out], message: &mut Value) {
        if message["role"] != "user" {
            return;
        }
        if let Some(e) = outbox.iter().find(|e| e.matched.as_deref().is_some_and(|m| message["id"] == m)) {
            message["client_id"] = json!(e.client_id);
            message["delivery"] = json!("delivered");
        }
    }

    /// The not-yet-in-the-transcript form of a queued message (as the box's).
    fn synthetic(id: &str, e: &Out, seq: usize) -> Value {
        json!({"id": format!("client-{}", e.client_id), "chatId": id, "seq": seq, "role": "user",
               "text": e.text, "status": "done", "activity": [], "attachments": [], "created": e.created,
               "model": null, "error": e.error, "agents": [], "sites": [],
               "client_id": e.client_id, "delivery": e.wire_delivery(), "hold": null})
    }

    fn prune(inner: &mut Inner, id: &str) {
        let now = wall_now();
        if let Some(outbox) = inner.outbox.get_mut(id) {
            outbox.retain(|e| match e.delivery {
                "delivered" => now - e.changed < DELIVERED_KEEP,
                "failed" => now - e.changed < FAILED_KEEP,
                _ => true,
            });
        }
    }

    /// Publish a queued message as it stands now.
    fn publish_out(&self, id: &str, client_id: &str) {
        let reader = lock(&self.inner).chats.get(id).map(|c| c.reader.clone());
        let total = reader.as_ref().map_or(0, |r| lock(r).messages().len());
        let inner = lock(&self.inner);
        let Some(outbox) = inner.outbox.get(id) else { return };
        let visible: Vec<&Out> = outbox.iter().filter(|e| e.matched.is_none()).collect();
        let message = match visible.iter().position(|e| e.client_id == client_id) {
            Some(pos) => Self::synthetic(id, visible[pos], total + 1 + pos),
            None => return, // paired: its transcript row carries it
        };
        drop(inner);
        self.bus.publish("message", json!({"session_id": id, "message": message}));
    }

    fn set_delivery(&self, id: &str, client_id: &str, delivery: &'static str, error: Option<&str>) {
        {
            let mut inner = lock(&self.inner);
            let Some(e) = inner.outbox.get_mut(id).and_then(|o| o.iter_mut().find(|e| e.client_id == client_id)) else { return };
            if e.delivery == "delivered" {
                return;
            }
            e.delivery = delivery;
            e.error = error.map(str::to_owned);
            e.changed = wall_now();
        }
        self.publish_out(id, client_id);
    }

    /// Every queued / being-typed message of a chat fails with `error` (the chat is gone).
    fn fail_waiting(&self, inner: &mut Inner, id: &str, error: &str) {
        let now = wall_now();
        let total = inner.chats.get(id).map_or(0, |c| lock(&c.reader).messages().len());
        let Some(outbox) = inner.outbox.get_mut(id) else { return };
        let mut out = Vec::new();
        for (i, e) in outbox.iter_mut().filter(|e| e.matched.is_none()).enumerate() {
            if matches!(e.delivery, "pending" | "submitting") {
                e.delivery = "failed";
                e.error = Some(error.into());
                e.changed = now;
            }
            out.push(Self::synthetic(id, e, total + 1 + i));
        }
        for m in out {
            self.bus.publish("message", json!({"session_id": id, "message": m}));
        }
    }

    // -------------------------------------------------------------- write helpers

    /// The chat for a write: it exists and its PC tab was matched by its title (a binding).
    fn writable(&self, id: &str) -> Result<Value, ApiError> {
        self.bound(id).map(|(session, _)| session)
    }

    fn bound(&self, id: &str) -> Result<(Value, Bound), ApiError> {
        let inner = lock(&self.inner);
        let chat = inner.chats.get(id).ok_or_else(not_found)?;
        let (Attach::Ok, Some(binding)) = (chat.info.attach, chat.binding.clone()) else {
            return Err(api(409, READ_ONLY, "Can't reach this tab on the PC"));
        };
        let bound = Bound { link: binding, pid: chat.info.pid, sid: chat.info.session_id.clone(), transcript: chat.info.transcript.clone() };
        Ok((chat.json(), bound))
    }

    /// The chat is still the one its writes are bound to, checked now: its pid file names the same
    /// pid and session id and is a live computer session, its title (read from its transcript now)
    /// is the bound one and no other live chat has it; then [`write_target`] (the one pane with that
    /// title, the same WezTerm processes). Every Err is a refusal: nothing was written.
    fn check_bound(&self, b: &Bound) -> Result<Target, String> {
        let own = (self.own_pids)();
        let host = if self.tmux.get().is_some() { None } else { Some(discover::TERMINAL_HOST) };
        let live = discover::candidates_in(&pidfile::read_all(&self.home), &own, &*self.procs, host);
        if !live.iter().any(|e| e.pid == Some(b.pid) && e.session_id.as_deref() == Some(b.sid.as_str())) {
            return Err(refusal(TAB_CHANGED, "this chat's Claude no longer runs there"));
        }
        let binding = match &b.link {
            Link::Title(binding) => binding,
            Link::Record(r) => return self.check_record(b, r),
            // §3.4: server, pane, pane process, chain, copy mode, sync, input (pid file above).
            Link::Tmux(t) => return self.tmux.get().ok_or_else(|| refusal(TAB_CHANGED, "tmux is off"))?.check(t),
        };
        let title = binding.title.trim();
        {
            let mut titles = lock(&self.write_titles);
            if titles.get(&b.transcript).title().map(str::trim) != Some(title) {
                return Err(refusal(TAB_CHANGED, "the chat's title changed"));
            }
            let same = live
                .iter()
                .filter_map(|e| pidfile::transcript_path(&self.home, e))
                .filter(|p| titles.get(p).title().map(str::trim) == Some(title))
                .count();
            if same != 1 {
                return Err(refusal(TAB_CHANGED, "another chat on the PC has the same title"));
            }
        }
        write_target(&self.home, &*self.procs, &*self.cli, binding)
    }

    /// WP-B: a record binding, checked now: the chat's live record is still the bound one (same
    /// pid, creation time and pane; its Claude alive), the same mux process serves the mux socket,
    /// and it still lists the pane. Every Err is a refusal: nothing was written.
    fn check_record(&self, b: &Bound, r: &RecordBind) -> Result<Target, String> {
        let Some(link) = self.inbox.get() else { return Err(refusal(TAB_CHANGED, "hook records are off")) };
        let now = self.record_of(link, &b.sid, b.pid);
        if !now.is_some_and(|x| x.pid == r.pid && x.proc_start == r.proc_start && x.pane == Some(r.pane)) {
            return Err(refusal(TAB_CHANGED, "this chat's Claude no longer runs in its bound pane"));
        }
        if wezpane::mux_socket(&self.home, &*self.procs).as_ref() != Some(&r.socket)
            || socket_generation(&*self.procs, &r.socket) != Some(r.generation)
        {
            return Err(refusal(TAB_CHANGED, "the WezTerm mux restarted since the tab was bound"));
        }
        let panes = Wez::at(&*self.cli, r.socket.clone()).list().map_err(|e| refusal(wezpane::NOT_UNREACHABLE, &e))?;
        let Some(p) = panes.iter().find(|p| p.pane_id == r.pane) else {
            return Err(refusal(wezpane::TAB_GONE, "the chat's mux pane is gone"));
        };
        let cols = (p.size.cols > 0).then_some(p.size.cols as usize);
        Ok(Target { at: PaneRef { socket: r.socket.clone(), pane: r.pane }, cols })
    }

    /// The transport into the chat's tab, its binding checked now.
    fn transport(&self, id: &str) -> Result<PcTransport<'_>, ApiError> {
        let (_, bound) = self.bound(id)?;
        let target = self.check_bound(&bound).map_err(|e| refused_api(&e))?;
        let cols = target.cols;
        let tx = match &bound.link {
            Link::Tmux(bind) => PaneTx::Tmux(self.tmux_tx(&bound, bind, target).map_err(|e| refused_api(&e))?),
            Link::Title(_) | Link::Record(_) => PaneTx::Wez(WezPaneTransport { cli: self.cli.clone(), target: target.at }),
        };
        Ok(PcTransport { mgr: self, bound, tx, cols })
    }

    /// The chat's tab for keys / answers / interrupt (waits [`TAB_WAIT`] for a send typing there).
    fn tab(&self, id: &str) -> Result<TabGuard<'_>, ApiError> {
        self.tabs.acquire(id, TAB_WAIT).ok_or_else(|| api(409, PC_BUSY, "A message is being typed into this chat on the PC; try again"))
    }

    /// The chat's state from its pid file now (else the last pass); None = the chat is gone.
    fn fresh_state(&self, id: &str) -> Option<&'static str> {
        let (pid, sid, last) = {
            let inner = lock(&self.inner);
            let chat = inner.chats.get(id)?;
            (chat.info.pid, chat.info.session_id.clone(), chat.state)
        };
        let entry = pidfile::read_all(&self.home).into_iter().find(|e| e.pid == Some(pid) && e.session_id.as_deref() == Some(sid.as_str()));
        Some(match entry {
            Some(e) => state_of(e.status.as_deref(), e.waiting_for.as_deref(), last == "working"),
            None => last,
        })
    }

    fn reply_session(&self, id: &str) -> Result<Value, ApiError> {
        let session = self.get(id)?;
        Ok(json!({"epoch": session["epoch"], "session": session}))
    }

    // -------------------------------------------------------------- send

    /// `POST send` for a computer chat: `{text, client_id?, attachment_ids?}` → 202 `{session, message}`
    /// with the queued message (pending → delivered | failed follow as `message` events). Each file is
    /// named to Claude by a line `[attached: <full path>]` after the text, as in phone chats; text or
    /// a file is needed. Terminal controls
    /// in the text are refused (400 `bad_text`; CR / CRLF become LF). A `client_id` already queued,
    /// being typed or delivered returns that message; one that failed with nothing typed is queued
    /// again; one that may have been typed (any byte may have reached the pane) is queued with the same
    /// text but never pasted again (its record = delivered; the original paste still identified
    /// by Claude = Enter only; else failed `unconfirmed`, see `recheck`); with other text, or
    /// one known only from the kept ids (before a pc-agent restart: no transcript floor to
    /// check), it is never typed again: 409 `maybe_sent`. The check and the enqueue happen under
    /// one lock.
    pub fn send(self: &Arc<Self>, id: &str, body: &Value) -> Result<Value, ApiError> {
        let client_id = client_id_of(&body["client_id"])?;
        let files = body["attachment_ids"].as_array().filter(|a| !a.is_empty());
        let raw = match body["text"].as_str().filter(|t| !t.trim().is_empty()) {
            Some(raw) => raw.trim_end(),
            None if files.is_some() => "",
            None => return Err(api(400, "bad_request", "text is required")),
        };
        let mut lines: Vec<String> = (!raw.is_empty()).then(|| raw.to_owned()).into_iter().collect();
        if let Some(ids) = files {
            let dir = self.attach_dir.get().ok_or_else(|| api(409, NOT_SUPPORTED, "Files can't be sent to a chat running on the PC"))?;
            for id in ids {
                lines.push(format!("[attached: {}]", attachment_in(Some(dir), id)?.display()));
            }
        }
        let text = wezpane::clean_text(&lines.join("\n")).map_err(|e| api(400, "bad_text", &format!("This text can't be typed on the PC: {e}")))?;
        let text = text.trim_end().to_string();
        if text.len() > MAX_TEXT || text.encode_utf16().count() > MAX_PC_TEXT {
            return Err(api(413, "too_large", "The message is too long for a chat on the PC (10,000 characters at most)"));
        }
        // tmux mode (§4.2): posted only, so a chat with no pane but a postable record takes it too.
        let tmux = self.tmux_mode();
        let session = if tmux { self.tmux_sendable(id, &text)? } else { self.writable(id)? };
        let mut recheck = false;
        if let Some(why) = lock(&self.sent).broken.clone() {
            return Err(api(409, SEND_NOT_READY, &format!("Sending to chats running on the PC is off: {why}")));
        }
        if let Some(cid) = client_id.as_deref() {
            // A failed copy whose transcript record came late turns delivered first.
            let late = {
                let inner = lock(&self.inner);
                let failed = inner.outbox.get(id).is_some_and(|o| o.iter().any(|e| e.client_id == cid && e.delivery == "failed"));
                failed.then(|| inner.chats.get(id).map(|c| c.reader.clone())).flatten()
            };
            if let Some(reader) = late {
                self.pull(id, &reader, false);
            }
            match self.prior(id, cid, &text) {
                Prior::Existing => return Ok(json!({"session": session, "message": self.message_of(id, cid)})),
                Prior::MaybeSent => return Err(maybe_sent()),
                Prior::Recheck => recheck = true,
                Prior::New | Prior::Requeue => {}
            }
        }
        if tmux {
            self.tmux_post_ok(id)?;
        }
        if session["state"] == "waiting" && session["prompt"]["options"].as_array().is_some_and(|o| !o.is_empty()) {
            return Err(api(409, "prompt_open", "Answer Claude's prompt first"));
        }
        // Nothing queued ahead and Claude idle: the box must be provably empty now (else the user is
        // typing). A recheck pastes nothing (its own text may still be in the box: the worker looks).
        // WP-B: a message that goes to Claude's inbox never touches the box, so it is not looked at
        // (if the post is refused the worker types it, with its own look before the paste).
        let queued = lock(&self.inner).outbox.get(id).is_some_and(|o| o.iter().any(|e| matches!(e.delivery, "pending" | "submitting")));
        let posts = !is_command(&text) && self.post_target(id).is_some();
        if !tmux && !recheck && !queued && !posts && self.fresh_state(id) == Some("idle") {
            let t = self.transport(id)?;
            let lines = t.screen_styled(wezpane::BOX_LINES);
            match read_box(&lines.join("\n"), None) {
                BoxView::Draft | BoxView::Shows => return Err(api(409, PC_DRAFT, "Someone is typing on the PC")),
                BoxView::Unverified => return Err(api(409, BOX_UNCLEAR, "Can't tell whether Claude's box on the PC is empty; check the PC")),
                BoxView::Dialog => return Err(api(409, "prompt_open", "Answer Claude's prompt first")),
                BoxView::Empty | BoxView::Unclear if !lines.is_empty() => {}
                _ => return Err(unreachable_api()),
            }
        }
        let now = wall_now();
        let cid = client_id.unwrap_or_else(|| format!("pc{}", (now * 1e6) as u64));
        {
            let mut inner = lock(&self.inner);
            let prior = Self::prior_in(&inner, &lock(&self.sent), id, &cid, &text);
            match prior {
                Prior::Existing => {
                    drop(inner);
                    return Ok(json!({"session": session, "message": self.message_of(id, &cid)}));
                }
                Prior::MaybeSent => return Err(maybe_sent()),
                Prior::New | Prior::Requeue | Prior::Recheck => {}
            }
            let outbox = inner.outbox.entry(id.to_owned()).or_default();
            let old = outbox.iter().position(|e| e.client_id == cid).map(|i| outbox.remove(i));
            let mut out = Out {
                client_id: cid.clone(), text, delivery: "pending", error: None, created: now, changed: now, typed: 0.0,
                floor: 0, floor_sid: None, byte_floor: 0, matched: None, tries: 0, retry_of: 0.0, paste_proof: None,
                posted: false,
            };
            // A recheck keeps where the earlier copy's record would show and when it was typed.
            if let (Prior::Recheck, Some(old)) = (prior, old) {
                out.retry_of = if old.typed > 0.0 { old.typed } else { old.changed };
                (out.floor, out.floor_sid, out.byte_floor) = (old.floor, old.floor_sid, old.byte_floor);
                out.paste_proof = old.paste_proof;
                out.posted = old.posted;
            }
            outbox.push(out);
        }
        self.publish_out(id, &cid);
        self.ensure_worker(id);
        let session = self.get(id)?;
        Ok(json!({"session": session, "message": self.message_of(id, &cid)}))
    }

    /// What an earlier send with this `client_id` left (`text`: the retry's).
    fn prior(&self, id: &str, cid: &str, text: &str) -> Prior {
        let inner = lock(&self.inner);
        let sent = lock(&self.sent);
        Self::prior_in(&inner, &sent, id, cid, text)
    }

    fn prior_in(inner: &Inner, sent: &SentStore, id: &str, cid: &str, text: &str) -> Prior {
        match inner.outbox.get(id).and_then(|o| o.iter().find(|e| e.client_id == cid)) {
            Some(e) if e.delivery != "failed" => Prior::Existing,
            Some(e) if e.typed == 0.0 && e.retry_of == 0.0 && !sent.has(id, cid) => Prior::Requeue,
            Some(e) if e.floor_sid.is_some() && e.text == text => Prior::Recheck,
            Some(_) => Prior::MaybeSent,
            None if sent.has(id, cid) => Prior::MaybeSent,
            None => Prior::New,
        }
    }

    fn message_of(&self, id: &str, client_id: &str) -> Value {
        self.messages(id).ok().and_then(|all| all.into_iter().find(|m| m["client_id"] == client_id)).unwrap_or(Value::Null)
    }

    fn ensure_worker(self: &Arc<Self>, id: &str) {
        if !lock(&self.inner).workers.insert(id.to_owned()) {
            return;
        }
        let me = self.clone();
        let id = id.to_owned();
        let spawned = std::thread::Builder::new().name("cbox-pc-send".into()).spawn({
            let id = id.clone();
            move || me.work(&id)
        });
        if spawned.is_err() {
            lock(&self.inner).workers.remove(&id);
            self.fail_all(&id, "write_failed");
        }
    }

    fn fail_all(&self, id: &str, error: &str) {
        let mut inner = lock(&self.inner);
        self.fail_waiting(&mut inner, id, error);
    }

    /// The chat's send worker: one message at a time, in order, each posted to Claude's inbox at
    /// once (Claude queues it mid-turn) or else typed once Claude is idle; each typed
    /// at most once (its id is recorded before the paste, see [`SentStore`]).
    fn work(&self, id: &str) {
        loop {
            self.touch(); // discovery keeps running while a message waits
            let timing = lock(&self.timing).clone();
            let next = {
                let mut inner = lock(&self.inner);
                let next = inner.outbox.get(id).and_then(|o| o.iter().find(|e| e.delivery == "pending")).cloned();
                if next.is_none() {
                    inner.workers.remove(id);
                    return;
                }
                next.unwrap()
            };
            // 1. Claude idle (not working, no dialog). Gone → every queued one fails.
            // inbox-now: a message that goes to Claude's inbox does not wait for idle: Claude
            // queues it itself, like a message typed into its box mid-turn, and takes it at the next
            // tool boundary or turn end. Only the typed path below waits for idle.
            // stop-live: after Esc from the phone Claude holds inbox posts until a prompt is typed,
            // so the next message is typed (waiting for idle like any typed one).
            let stopped = self.phone_stopped(id);
            let tmux = self.tmux_mode(); // never typed: nothing waits for idle
            let via_inbox = tmux || (!stopped && !is_command(&next.text) && self.post_target(id).is_some());
            if !self.wait_live(id, !via_inbox, &timing) {
                return;
            }
            let reader = lock(&self.inner).chats.get(id).map(|c| c.reader.clone());
            let Some(reader) = reader else { continue };
            let cid = next.client_id.clone();
            // 2. Never typed twice: one that may have been typed (its id kept before the paste)
            //    is never pasted again; a retry of it only rechecks (record, or Enter only).
            self.pull(id, &reader, false);
            if self.delivered(id, &cid) {
                continue;
            }
            if next.retry_of > 0.0 {
                self.recheck(id, &next, &reader, &timing);
                continue;
            } else if next.typed > 0.0 || lock(&self.sent).has(id, &cid) {
                self.set_delivery(id, &cid, "failed", Some(wezpane::FAIL_UNCONFIRMED));
                continue;
            }
            // tmux mode (§4.2): posted, or failed with nothing typed.
            if tmux {
                self.tmux_deliver(id, &next, &reader, &timing);
                continue;
            }
            // WP-B: through Claude's inbox when the chat's live record has a pipe: nothing is typed
            // and the box is never read. Slash commands and `!bash` stay typed (the inbox never
            // runs them). Refused (`Unsent`) = surely not delivered: typed below, in this turn.
            if !stopped
                && !is_command(&next.text)
                && let Some((link, record)) = self.post_target(id)
                && self.post(id, &next, &reader, &timing, link, &record)
            {
                continue;
            }
            // The post was refused (or there is no record any more): it is typed, and typing waits
            // for Claude to be idle (never into a running turn).
            if via_inbox && !self.wait_live(id, true, &timing) {
                return;
            }
            // 3. The tab, bound and checked, held from the first look through Enter.
            let transport = match self.transport(id) {
                Ok(t) => t,
                Err(e) => {
                    self.try_failed(id, &cid, &timing, e.code);
                    continue;
                }
            };
            let Some(tab) = self.tabs.acquire(id, WORKER_TAB_WAIT) else {
                self.try_failed(id, &cid, &timing, PC_BUSY);
                continue;
            };
            // 4. Type it once.
            let floor = lock(&reader).messages().len();
            let byte_floor = std::fs::metadata(&transport.bound.transcript).map_or(0, |m| m.len());
            {
                let mut inner = lock(&self.inner);
                if let Some(e) = inner.outbox.get_mut(id).and_then(|o| o.iter_mut().find(|e| e.client_id == cid)) {
                    if e.delivery != "pending" {
                        continue;
                    }
                    e.delivery = "submitting";
                    (e.floor, e.floor_sid, e.byte_floor) = (floor, Some(transport.bound.sid.clone()), byte_floor);
                }
            }
            let mut before = || lock(&self.sent).mark(id, &cid);
            let mut typed = || {
                let mut inner = lock(&self.inner);
                if let Some(e) = inner.outbox.get_mut(id).and_then(|o| o.iter_mut().find(|e| e.client_id == cid)) {
                    e.typed = wall_now();
                    e.floor = floor;
                }
            };
            // fx-send2 F3: exact for this pane's width; a paste marker only right after a provably
            // empty look (submit's look before its paste must be Empty).
            let cols = transport.cols;
            let read = move |screen: &str, text: Option<&str>| read_box_pc(screen, text, cols, true);
            let claude_created = self.procs.created(transport.bound.pid);
            let observed = Arc::new(Mutex::new((None, false)));
            let observation = observed.clone();
            let read_submit = move |screen: &str, text: Option<&str>| {
                let view = read(screen, text);
                let marker = if text.is_some() && view == BoxView::Shows { active_paste_marker(screen) } else { None };
                let mut observed = lock(&observation);
                let confirmed = marker.is_some() && marker == observed.0;
                *observed = (marker, confirmed);
                view
            };
            let submitted = wezpane::submit(&transport, &read_submit, &next.text, &timing.send, &mut before, &mut typed);
            // Only submit's post-paste reads can establish provenance. A failed paste write
            // skips those reads, and the kept ID by itself tells us nothing about the composer.
            if let (Some(marker), true) = lock(&observed).clone()
                && let Some(claude_created) = claude_created
                && let Some(e) = lock(&self.inner).outbox.get_mut(id).and_then(|o| o.iter_mut().find(|e| e.client_id == cid))
            {
                e.paste_proof = Some(PasteProof {
                    marker, bound: transport.bound.clone(), pane: transport.tx.at().clone(), claude_created,
                });
            }
            drop(tab);
            // 5. The ack: the user record (a command: its command record, or the text leaving the box).
            let command = is_command(&next.text);
            let transcript = transport.bound.transcript.clone();
            let mut acked = || {
                self.pull(id, &reader, false);
                if self.delivered(id, &cid) {
                    return true;
                }
                command && command_recorded(&transcript, byte_floor, &next.text)
            };
            let result = match submitted {
                Submitted::Stopped(d) => d,
                Submitted::Entered => wezpane::await_ack(&transport, &read, &next.text, &timing.send, &mut acked, command),
                Submitted::Vanished if acked() => Delivered::Yes,
                Submitted::Vanished => Delivered::Failed(wezpane::FAIL_NOT_SEEN.into()),
            };
            if matches!(result, Delivered::NotTyped(_)) {
                // Refused before the first byte (no send-text ran): a retry may type it.
                lock(&self.sent).unmark(id, &cid);
            }
            match &result {
                Delivered::Yes => self.log(&format!("computer {id}: message {cid} typed and delivered")),
                Delivered::NotTyped(why) => self.log(&format!("computer {id}: message {cid} not typed ({why})")),
                Delivered::Failed(error) => self.log(&format!("computer {id}: message {cid} typed but not confirmed ({error})")),
            }
            match result {
                Delivered::Yes => {
                    self.set_delivery(id, &cid, "delivered", None);
                    if stopped {
                        self.set_phone_stop(id, false); // a typed prompt went in: Claude takes posts again
                    }
                    std::thread::sleep(timing.settle);
                }
                Delivered::NotTyped(why) if why == wezpane::NOT_DIALOG => {
                    // A dialog opened: back in the queue until it is answered.
                    self.set_delivery(id, &cid, "pending", None);
                    std::thread::sleep(timing.idle_poll);
                }
                Delivered::NotTyped(why) if why == wezpane::NOT_DRAFT => self.set_delivery(id, &cid, "failed", Some(DRAFT_TEXT)),
                Delivered::NotTyped(why) if why == wezpane::NOT_UNVERIFIED => self.set_delivery(id, &cid, "failed", Some(BOX_TEXT)),
                Delivered::NotTyped(why) => {
                    let error = match refusal_code(&why) {
                        _ if why == wezpane::NOT_UNCLEAR => "screen_unclear",
                        Some(TAB_CHANGED | wezpane::TAB_GONE) => TAB_CHANGED,
                        _ => "write_failed",
                    };
                    self.try_failed(id, &cid, &timing, error);
                }
                Delivered::Failed(error) => {
                    if !self.delivered(id, &cid) {
                        self.set_delivery(id, &cid, "failed", Some(&error));
                    }
                }
            }
        }
    }

    /// Claude still runs (and, with `idle`, waits until it is idle: not working, no dialog). Gone:
    /// every queued message fails, the worker is released and false comes back (the worker ends).
    fn wait_live(&self, id: &str, idle: bool, timing: &PcTiming) -> bool {
        loop {
            self.refresh_if_stale();
            match self.fresh_state(id) {
                None => {
                    self.fail_all(id, "claude_exited");
                    lock(&self.inner).workers.remove(id);
                    return false;
                }
                Some("idle") => return true,
                Some(_) if !idle => return true,
                Some(_) => std::thread::sleep(timing.idle_poll),
            }
        }
    }

    /// WP-B: post `e` to Claude's inbox, once (msg_id = its client id). true = done with it: Ok or
    /// `Unknown` turn delivered only by its transcript record (the enqueue record with the exact
    /// text, or its user record), else failed `unconfirmed`, and are never posted or typed again by
    /// themselves (its id is kept before the post, as before a paste). false = surely not delivered
    /// (`Unsent`, or its id could not be kept): pending again, nothing kept; the caller types it.
    fn post(&self, id: &str, e: &Out, reader: &Arc<Mutex<TranscriptReader>>, timing: &PcTiming, link: &InboxLink, record: &HookRecord) -> bool {
        let cid = e.client_id.as_str();
        let (path, floor) = {
            let mut r = lock(reader);
            (r.path.clone(), r.messages().len())
        };
        let byte_floor = std::fs::metadata(&path).map_or(0, |m| m.len());
        if !lock(&self.sent).mark(id, cid) {
            return false;
        }
        {
            let mut inner = lock(&self.inner);
            match inner.outbox.get_mut(id).and_then(|o| o.iter_mut().find(|o| o.client_id == cid)) {
                Some(o) if o.delivery == "pending" => {
                    o.delivery = "submitting";
                    (o.floor, o.floor_sid, o.byte_floor) = (floor, Some(record.session_id.clone()), byte_floor);
                }
                _ => {
                    drop(inner);
                    lock(&self.sent).unmark(id, cid);
                    return true;
                }
            }
        }
        let sent = link.post_to(record, &e.text, cid);
        let clean = sent.is_ok();
        match &sent {
            Ok(()) => self.log(&format!("computer {id}: message {cid} posted to Claude's inbox")),
            Err(PostError::Unsent(why)) => self.log(&format!("computer {id}: inbox refused message {cid} ({why}); typing it instead")),
            Err(PostError::Unknown(why)) => self.log(&format!("computer {id}: inbox post of {cid} unclear ({why}); the transcript decides")),
        }
        {
            let mut inner = lock(&self.inner);
            let Some(o) = inner.outbox.get_mut(id).and_then(|o| o.iter_mut().find(|o| o.client_id == cid)) else { return true };
            match sent {
                Err(PostError::Unsent(_)) => {
                    if o.delivery == "submitting" {
                        o.delivery = "pending";
                    }
                    drop(inner);
                    lock(&self.sent).unmark(id, cid);
                    return false;
                }
                Ok(()) | Err(PostError::Unknown(_)) => {
                    o.typed = wall_now();
                    o.posted = true;
                }
            }
        }
        let posted_at = Instant::now();
        let deadline = posted_at + timing.send.ack_wait;
        loop {
            self.pull(id, reader, false);
            if self.delivered(id, cid) {
                std::thread::sleep(timing.settle);
                return true;
            }
            if enqueue_recorded(&path, byte_floor, &e.text) {
                self.set_delivery(id, cid, "delivered", None);
                std::thread::sleep(timing.settle);
                return true;
            }
            // A clean post made mid-turn reaches the transcript only at Claude's next tool boundary or
            // turn end (2.1.337's enqueue record carries no text, measured 12-07): while the pid file
            // still says working/waiting, keep waiting (up to POSTED_TURN_CAP) instead of failing it.
            // tmux mode only (Windows keeps its 15 s), and by the pid file read now.
            let busy = clean && self.busy_now(id);
            if Instant::now() >= deadline && !(busy && posted_at.elapsed() < POSTED_TURN_CAP) {
                self.set_delivery(id, cid, "failed", Some(wezpane::FAIL_UNCONFIRMED));
                return true;
            }
            std::thread::sleep(timing.send.poll);
        }
    }

    /// fx-send2 F2: a queued retry (same client_id, same text) of a copy that may have been typed
    /// (its id was kept before that copy's first byte) is never pasted again, however long ago that
    /// copy was. Its record after that copy's floor (paired by `pull`; a command: its command
    /// record) = delivered. Enter requires the same live paste marker captured during submission,
    /// in the same Claude process and pane. An exact text match alone leaves it `unconfirmed`.
    fn recheck(&self, id: &str, e: &Out, reader: &Arc<Mutex<TranscriptReader>>, timing: &PcTiming) {
        let cid = e.client_id.as_str();
        let unsure = || {
            if let Some(o) = lock(&self.inner).outbox.get_mut(id).and_then(|o| o.iter_mut().find(|o| o.client_id == cid)) {
                o.typed = o.typed.max(e.retry_of); // still a copy that may have reached Claude
                o.paste_proof = None;
            }
            if !self.delivered(id, cid) {
                self.set_delivery(id, cid, "failed", Some(wezpane::FAIL_UNCONFIRMED));
            }
        };
        let sid = lock(&self.inner).chats.get(id).map(|c| c.info.session_id.clone());
        let path = lock(reader).path.clone();
        let same = e.floor_sid.is_some() && e.floor_sid == sid && path.file_stem().and_then(|s| s.to_str()) == e.floor_sid.as_deref();
        let command = is_command(&e.text);
        if same && command && command_recorded(&path, e.byte_floor, &e.text) {
            self.set_delivery(id, cid, "delivered", None);
            return;
        }
        // WP-B: a posted copy is never posted again: its enqueue record (late) settles it.
        if same && e.posted && enqueue_recorded(&path, e.byte_floor, &e.text) {
            self.set_delivery(id, cid, "delivered", None);
            return;
        }
        let Some(proof) = e.paste_proof.as_ref().filter(|_| same) else { return unsure() };
        let Ok(transport) = self.transport(id) else { return unsure() };
        let Some(tab) = self.tabs.acquire(id, WORKER_TAB_WAIT) else { return unsure() };
        if proof.bound != transport.bound || proof.pane != *transport.tx.at()
            || self.procs.created(transport.bound.pid) != Some(proof.claude_created)
        {
            return unsure();
        }
        {
            let mut inner = lock(&self.inner);
            match inner.outbox.get_mut(id).and_then(|o| o.iter_mut().find(|o| o.client_id == cid)) {
                Some(o) if o.delivery == "pending" => o.delivery = "submitting",
                _ => return,
            }
        }
        let cols = transport.cols;
        let read = move |screen: &str, text: Option<&str>| read_box_pc(screen, text, cols, true);
        let procs = self.procs.clone();
        let proof = proof.clone();
        let owned = move |screen: &str, text: Option<&str>| {
            if active_paste_marker(screen).as_deref() == Some(proof.marker.as_str())
                && procs.created(proof.bound.pid) == Some(proof.claude_created)
            {
                read(screen, text)
            } else {
                BoxView::Unverified
            }
        };
        let entered = wezpane::enter_only(&transport, &owned, &e.text);
        drop(tab);
        if !entered {
            return unsure();
        }
        let mut acked = || {
            self.pull(id, reader, false);
            self.delivered(id, cid) || (command && command_recorded(&path, e.byte_floor, &e.text))
        };
        match wezpane::await_ack(&transport, &read, &e.text, &timing.send, &mut acked, command) {
            Delivered::Yes => {
                self.set_delivery(id, cid, "delivered", None);
                std::thread::sleep(timing.settle);
            }
            _ => unsure(),
        }
    }

    /// An attempt that typed nothing: pending again for another try, or failed after the last.
    fn try_failed(&self, id: &str, client_id: &str, timing: &PcTiming, error: &str) {
        let tries = {
            let mut inner = lock(&self.inner);
            let Some(e) = inner.outbox.get_mut(id).and_then(|o| o.iter_mut().find(|e| e.client_id == client_id)) else { return };
            e.tries = e.tries.saturating_add(1);
            e.tries
        };
        if tries >= timing.max_tries {
            self.set_delivery(id, client_id, "failed", Some(error));
        } else {
            self.set_delivery(id, client_id, "pending", None);
            std::thread::sleep(timing.retry_pause);
        }
    }

    fn delivered(&self, id: &str, client_id: &str) -> bool {
        lock(&self.inner).outbox.get(id).and_then(|o| o.iter().find(|e| e.client_id == client_id)).is_some_and(|e| e.delivery == "delivered")
    }

    /// Messages of a chat not settled yet (tests, diagnostics).
    pub fn queued(&self, id: &str) -> usize {
        lock(&self.inner).outbox.get(id).map_or(0, |o| o.iter().filter(|e| matches!(e.delivery, "pending" | "submitting")).count())
    }

    /// The chat has a running send worker.
    pub fn sending(&self, id: &str) -> bool {
        lock(&self.inner).workers.contains(id)
    }

    // -------------------------------------------------------------- interrupt, keys, prompt

    /// What the chat's tab shows now, for a key. `card`: the identity (`prompt_fp`) of the card the
    /// key was tapped on: that dialog must be positively on screen (the parser's identity equals
    /// it; an unclear frame or the input box never is). Without a card only Esc is checked here:
    /// on a dialog, or while the screen shows Claude working (`esc to interrupt`; Esc at the user's idle
    /// box would start clearing their draft).
    fn key_screen_ok(&self, t: &PcTransport<'_>, id: &str, only_esc: bool, card: Option<&str>) -> bool {
        let lines = t.screen(PROMPT_LINES);
        if lines.is_empty() {
            return false;
        }
        let screen = classify(&lines.join("\n"), None);
        if let Some(fp) = card {
            return !fp.is_empty() && matches!(&screen, Screen::Dialog(_, ident) if ident == fp);
        }
        if !only_esc {
            return false;
        }
        // fx-send2 F5: the screen read now must show the working row itself (the state alone,
        // cached or fresh, never counts; nor the words in a draft or the transcript).
        let pid_working = lock(&self.inner).chats.get(id).is_some_and(|c| c.state == "working");
        let working = (pid_working || self.fresh_state(id) == Some("working")) && pc_working_row(&lines.join("\n"));
        matches!(screen, Screen::Dialog(..)) || working
    }

    /// Interrupt = Esc, only while Claude works or asks and the screen shows it (a fresh read).
    pub fn interrupt(&self, id: &str) -> Result<Value, ApiError> {
        self.writable(id)?;
        if self.tmux_mode() {
            return self.tmux_esc(id, None);
        }
        match self.fresh_state(id) {
            None => return Err(not_found()),
            Some("working" | "waiting") => {}
            Some(_) => return Err(api(409, PC_IDLE, "Claude isn't working on the PC")),
        }
        let _tab = self.tab(id)?;
        let t = self.transport(id)?;
        let idle = || api(409, PC_IDLE, "The PC screen doesn't show Claude working or asking; nothing was pressed");
        if !self.key_screen_ok(&t, id, true, None) {
            return Err(idle());
        }
        t.verify().map_err(|e| refused_api(&e))?;
        if !self.key_screen_ok(&t, id, true, None) {
            return Err(idle());
        }
        t.write_keys(&[Key::Escape]).map_err(|_| unreachable_api())?;
        self.set_phone_stop(id, true);
        self.reply_session(id)
    }

    /// Raw keys (the `/keys` allowlist minus `C-c`) without a card: only Esc (on a dialog, or while
    /// Claude works = interrupt). See [`ComputerManager::keys_for`].
    pub fn keys(&self, id: &str, keys: &Value) -> Result<Value, ApiError> {
        self.keys_for(id, keys, None)
    }

    /// Raw keys (the `/keys` allowlist minus `C-c`) from a quick-key tap on the card of revision
    /// `card_rev`. 1.9.0 review round 3 (P1): they go only while that card is the live one (its
    /// revision, not answered by a pick) and the PC screen positively shows its dialog (the
    /// parser's identity: never an unclear frame, another dialog or the input box), checked on a
    /// fresh read and the revision again right before the first key: else 409 `stale_prompt`,
    /// nothing pressed. Without a card only Esc goes (no card = nothing to check an answer
    /// against). With a menu card open only Esc (the choice goes through
    /// [`ComputerManager::choose`]). Keys go one at a time; after one that can close the dialog
    /// (Enter, Esc, a digit, y, n) the rest go only if the same dialog is still on screen (else 409
    /// `prompt_changed`, saying how many were pressed).
    pub fn keys_for(&self, id: &str, keys: &Value, card_rev: Option<u64>) -> Result<Value, ApiError> {
        let bad = || api(400, "bad_key", "That key is not allowed");
        let stale = || api(409, "stale_prompt", "The prompt changed; look again");
        let list = keys.as_array().filter(|k| !k.is_empty() && k.len() <= 16).ok_or_else(bad)?;
        let keys: Vec<Key> = list.iter().map(|k| k.as_str().and_then(Key::from_name).ok_or_else(bad)).collect::<Result<_, _>>()?;
        let session = self.writable(id)?;
        if self.tmux_mode() {
            return self.tmux_keys(id, &keys, card_rev);
        }
        let only_esc = keys.iter().all(|k| *k == Key::Escape);
        match self.fresh_state(id) {
            None => return Err(not_found()),
            Some("waiting") => {}
            Some("working") if only_esc && card_rev.is_none() => {}
            Some(_) if card_rev.is_some() => return Err(stale()), // the card is gone
            Some(_) => return Err(api(409, NOT_WAITING, "Claude isn't asking anything on the PC")),
        }
        let prompt = &session["prompt"];
        let screen_card = prompt["options"].as_array().is_none_or(|o| o.is_empty()) || prompt["clipped"].as_bool() == Some(true);
        if session["state"] == "waiting" && !screen_card && !only_esc {
            return Err(api(409, "prompt_open", "Choose the option on the prompt card"));
        }
        // The card the key was tapped on: the live one, not answered yet.
        let live = |inner: &Inner, rev: u64| {
            inner.chats.get(id).filter(|c| rev != 0 && c.prompt_rev == rev && c.claimed != rev && !c.prompt_fp.is_empty()).map(|c| c.prompt_fp.clone())
        };
        let card = match card_rev {
            Some(rev) => {
                let fp = live(&lock(&self.inner), rev).ok_or_else(stale)?;
                if session["state"] != "waiting" || prompt["revision"].as_u64() != Some(rev) {
                    return Err(stale());
                }
                Some(fp)
            }
            None if only_esc => None,
            None => return Err(api(409, "stale_prompt", "That key goes only from Claude's card; look again")),
        };
        let _tab = self.tab(id)?;
        let t = self.transport(id)?;
        if !self.key_screen_ok(&t, id, only_esc, card.as_deref()) {
            return Err(api(409, "stale_prompt", "The PC screen doesn't show this prompt now; nothing was pressed"));
        }
        // A pass may have moved the card on since: the same revision and dialog right before the key.
        if let (Some(rev), Some(fp)) = (card_rev, &card)
            && live(&lock(&self.inner), rev).as_ref() != Some(fp)
        {
            return Err(stale());
        }
        let settle = lock(&self.timing).send.poll * 2;
        for (i, k) in keys.iter().enumerate() {
            let closes = matches!(k, Key::Enter | Key::Escape | Key::Digit(_) | Key::Y | Key::N);
            t.verify().map_err(|e| if i == 0 { refused_api(&e) } else { prompt_changed(i, keys.len()) })?;
            if *k == Key::Escape && !self.key_screen_ok(&t, id, only_esc, card.as_deref()) {
                return Err(if i == 0 { stale() } else { prompt_changed(i, keys.len()) });
            }
            t.write_keys(&[*k]).map_err(|_| if i == 0 { unreachable_api() } else { prompt_changed(i, keys.len()) })?;
            if *k == Key::Escape {
                self.set_phone_stop(id, true); // stop-live: an Esc from the phone, like interrupt
            }
            if closes && i + 1 < keys.len() {
                std::thread::sleep(settle);
                let still = match (classify(&t.screen(PROMPT_LINES).join("\n"), None), &card) {
                    (Screen::Dialog(_, ident), Some(fp)) => ident == *fp,
                    (Screen::Dialog(..), None) => true,
                    _ => false,
                };
                if !still || self.fresh_state(id) != Some("waiting") {
                    return Err(prompt_changed(i + 1, keys.len()));
                }
            }
        }
        self.reply_session(id)
    }

    /// Answer the open prompt card: `{revision, option_id}`. The dialog must be on the PC screen
    /// now with the same identity (else 409 `stale_prompt`); a numbered option is its digit, an
    /// unnumbered one arrows then Enter, the Enter only once the cursor sits on it.
    pub fn choose(&self, id: &str, body: &Value) -> Result<Value, ApiError> {
        let stale = || api(409, "stale_prompt", "The prompt changed; look again");
        let revision = body["revision"].as_u64().ok_or_else(|| api(400, "bad_request", "revision is required"))?;
        let option_id = body["option_id"].as_str().filter(|s| !s.is_empty() && s.len() <= 8)
            .ok_or_else(|| api(400, "bad_request", "option_id is required"))?.to_owned();
        let session = self.writable(id)?;
        if self.tmux_mode() {
            return self.tmux_choose(id, revision, &option_id);
        }
        let ident = {
            let inner = lock(&self.inner);
            let chat = inner.chats.get(id).ok_or_else(not_found)?;
            if session["state"] != "waiting" || session["prompt"]["revision"].as_u64() != Some(revision) || chat.claimed == revision {
                return Err(stale());
            }
            chat.prompt_fp.clone()
        };
        let _tab = self.tab(id)?;
        let t = self.transport(id)?;
        let dialog = |t: &PcTransport<'_>| match classify(&t.screen(PROMPT_LINES).join("\n"), None) {
            Screen::Dialog(p, i) if i == ident => {
                let mut v = serde_json::to_value(&p).unwrap_or_default();
                stamp_option_ids(&mut v);
                Some(v)
            }
            _ => None,
        };
        let now = dialog(&t).ok_or_else(stale)?;
        let options = now["options"].as_array().cloned().unwrap_or_default();
        let at = options.iter().position(|o| o["id"] == option_id).ok_or_else(stale)?;
        let key = options[at]["key"].as_str().unwrap_or("");
        let digit = key.len() == 1 && key.as_bytes()[0].is_ascii_digit();
        if now["clipped"].as_bool() == Some(true) && !digit {
            return Err(api(409, "prompt_clipped", "This prompt is too tall to show whole; answer it on the PC"));
        }
        {
            let mut inner = lock(&self.inner);
            let chat = inner.chats.get_mut(id).ok_or_else(not_found)?;
            if chat.claimed == revision {
                return Err(stale());
            }
            chat.claimed = revision;
        }
        let unreachable = |_| unreachable_api();
        t.verify().map_err(|e| refused_api(&e))?;
        if digit {
            let k = Key::from_name(key).ok_or_else(stale)?;
            t.write_keys(&[k]).map_err(unreachable)?;
            return self.reply_session(id);
        }
        let cursor = options.iter().position(|o| o["selected"] == true).ok_or_else(stale)?;
        let (k, n) = if at > cursor { (Key::Down, at - cursor) } else { (Key::Up, cursor - at) };
        if n > 0 {
            t.write_keys(&vec![k; n]).map_err(unreachable)?;
        }
        // Before the Enter: the same dialog with the cursor on the wanted option (waits a redraw).
        let deadline = Instant::now() + Duration::from_secs(2);
        loop {
            let on = dialog(&t).and_then(|v| {
                let opts = v["options"].as_array().cloned().unwrap_or_default();
                opts.iter().find(|o| o["selected"] == true).map(|o| o["id"].clone())
            });
            if on == Some(json!(option_id)) {
                break;
            }
            if Instant::now() >= deadline {
                return Err(stale());
            }
            std::thread::sleep(Duration::from_millis(80));
        }
        t.verify().map_err(|e| refused_api(&e))?;
        t.write_keys(&[Key::Enter]).map_err(unreachable)?;
        self.reply_session(id)
    }

    /// Show on PC (mux hosting, WP-C): the chat's bound MUX pane, its binding checked now (same
    /// Claude, unique title, same WezTerm processes), is activated in the user's window: never moved,
    /// nothing typed ([`super::mux::Mux::show_in_place`]). 409 `computer_read_only` if unbound.
    pub fn show(&self, id: &str, mux: &super::mux::Mux) -> Result<Value, ApiError> {
        if self.tmux.get().is_some() {
            return self.show_tmux(id);
        }
        let (_, bound) = self.bound(id)?;
        // A record binding names the mux pane itself (WEZTERM_PANE, on the mux socket); a title
        // binding carries the mux pane next to the read pane.
        let target = match &bound.link {
            Link::Record(r) => Some((r.pane, r.generation)),
            Link::Title(b) => b.mux.as_ref().map(|(p, _)| *p).zip(b.mux_gen),
            Link::Tmux(_) => None,
        };
        let Some((pane, generation)) = target else {
            return Err(api(409, READ_ONLY, "Can't reach this tab on the PC"));
        };
        self.check_bound(&bound).map_err(|e| refused_api(&e))?;
        mux.show_in_place(pane, generation).map_err(|e| refused_api(&e))?;
        self.reply_session(id)
    }
}

#[cfg(test)]
pub(crate) mod testkit {
    //! Fakes for computer sessions: a process table, a `wezterm cli`, and a home with pid files and
    //! transcripts (lossy like the real ones: dead pids keep their files, panes answer by socket).
    use super::super::pidfile::ProcInfo;
    use super::*;
    use std::collections::HashMap;

    pub const MUX: u32 = 11488;
    pub const GUI: u32 = 50084;

    #[derive(Default)]
    pub struct FakeProcs {
        pub rows: Mutex<Vec<(ProcInfo, u64)>>,
        pub calls: std::sync::atomic::AtomicUsize,
    }

    impl FakeProcs {
        pub fn add(&self, pid: u32, ppid: u32, name: &str, created: u64) {
            lock(&self.rows).push((ProcInfo { pid, ppid, name: name.into() }, created));
        }
        pub fn remove(&self, pid: u32) {
            lock(&self.rows).retain(|(r, _)| r.pid != pid);
        }
        /// WezTerm mux + GUI, as on pc.
        pub fn wezterm() -> Arc<Self> {
            let p = Arc::new(Self::default());
            p.add(MUX, 10072, "wezterm-mux-server.exe", 100);
            p.add(GUI, 900, "wezterm-gui.exe", 101);
            p
        }
        /// A claude in a pwsh tab of the mux.
        pub fn chat(&self, pid: u32, created: u64) {
            self.add(pid + 1, MUX, "pwsh.exe", created - 1);
            self.add(pid, pid + 1, "claude.exe", created);
        }
    }

    impl ProcTable for FakeProcs {
        fn processes(&self) -> Vec<ProcInfo> {
            self.calls.fetch_add(1, Ordering::SeqCst);
            lock(&self.rows).iter().map(|(r, _)| r.clone()).collect()
        }
        fn created(&self, pid: u32) -> Option<u64> {
            lock(&self.rows).iter().find(|(r, _)| r.pid == pid).map(|(_, c)| *c)
        }
    }

    /// A send hook: (the cli, GUI pane id, paste?, bytes). It plays Claude (redraws the box, writes
    /// the transcript).
    pub type OnSend = Box<dyn FnMut(&FakeCli, u64, bool, &[u8]) + Send>;

    /// `wezterm cli` as on pc: the GUI socket and the mux `sock` list the same panes under
    /// different ids (`mux_ids`: GUI id → mux id). Writes are recorded with their socket.
    #[derive(Default)]
    pub struct FakeCli {
        pub list: Mutex<String>,
        pub texts: Mutex<HashMap<u64, String>>,
        pub calls: Mutex<Vec<Vec<String>>>,
        /// (socket file name, args, stdin) of every send-text.
        pub sends: Mutex<Vec<(String, Vec<String>, Vec<u8>)>>,
        pub mux_ids: Mutex<HashMap<u64, u64>>,
        pub on_send: Mutex<Option<OnSend>>,
        /// The next write returns an ambiguous error, even if its bytes were handled.
        pub fail_next_write: AtomicBool,
        /// The next this many `list` calls fail (a socket that refuses).
        pub fail_lists: std::sync::atomic::AtomicUsize,
        /// get-text of these GUI panes fails (the tab is gone).
        pub gone: Mutex<HashSet<u64>>,
        /// A slow redraw: after this many more get-text reads the pane shows the text.
        pub delay: Mutex<HashMap<u64, (usize, String)>>,
    }

    impl FakeCli {
        fn is_mux(socket: &Path) -> bool {
            socket.file_name().is_some_and(|n| n == "sock")
        }
        /// The GUI pane id behind an id used on `socket`.
        fn gui_id(&self, socket: &Path, id: u64) -> Option<u64> {
            if !Self::is_mux(socket) {
                return Some(id);
            }
            lock(&self.mux_ids).iter().find(|(_, m)| **m == id).map(|(g, _)| *g)
        }
    }

    impl CliRunner for FakeCli {
        fn run(&self, socket: &Path, args: &[&str]) -> Result<String, String> {
            lock(&self.calls).push(args.iter().map(|s| s.to_string()).collect());
            super::super::wezpane::check_args(args)?;
            match args.get(2).copied() {
                Some("list") => {
                    if self.fail_lists.load(Ordering::SeqCst) > 0 {
                        self.fail_lists.fetch_sub(1, Ordering::SeqCst);
                        return Err("wezterm: exit Some(1): failed to connect".into());
                    }
                    if !Self::is_mux(socket) {
                        return Ok(lock(&self.list).clone());
                    }
                    let ids = lock(&self.mux_ids).clone();
                    let mut v: Vec<Value> = serde_json::from_str(&lock(&self.list)).unwrap_or_default();
                    v.retain(|p| p["pane_id"].as_u64().is_some_and(|g| ids.contains_key(&g)));
                    for p in &mut v {
                        p["pane_id"] = json!(ids[&p["pane_id"].as_u64().unwrap()]);
                    }
                    Ok(serde_json::to_string(&v).unwrap())
                }
                Some("get-text") => {
                    let pane: u64 = args.get(4).and_then(|s| s.parse().ok()).ok_or("bad pane")?;
                    let gui = self.gui_id(socket, pane).ok_or("no pane")?;
                    if lock(&self.gone).contains(&gui) {
                        return Err("wezterm: exit Some(1): pane not found".into());
                    }
                    let ready = {
                        let mut delay = lock(&self.delay);
                        match delay.get_mut(&gui) {
                            Some((n, _)) if *n > 0 => {
                                *n -= 1;
                                None
                            }
                            Some(_) => delay.remove(&gui).map(|(_, t)| t),
                            None => None,
                        }
                    };
                    if let Some(text) = ready {
                        self.set_text(gui, &text);
                    }
                    let text = lock(&self.texts).get(&gui).cloned().ok_or("no pane")?;
                    // Without `--escapes` wezterm drops the styles (dim, inverse).
                    if args.contains(&"--escapes") {
                        Ok(text)
                    } else {
                        Ok(text.split('\n').map(super::super::wezpane::plain).collect::<Vec<_>>().join("\n"))
                    }
                }
                _ => Err("refused".into()),
            }
        }
        fn run_input(&self, socket: &Path, args: &[&str], input: &[u8]) -> Result<String, String> {
            lock(&self.calls).push(args.iter().map(|s| s.to_string()).collect());
            super::super::wezpane::check_args(args)?;
            if args.get(2) != Some(&"send-text") {
                return Err("refused: not send-text".into());
            }
            let pane: u64 = args.get(4).and_then(|s| s.parse().ok()).ok_or("bad pane")?;
            let name = socket.file_name().map(|n| n.to_string_lossy().into_owned()).unwrap_or_default();
            // Our own bracketed paste (`--no-paste` + ESC[200~ text ESC[201~) is recorded as a
            // paste of the inner text (args without `--no-paste`).
            let mut args: Vec<&str> = args.to_vec();
            let input = match input.strip_prefix(b"\x1b[200~").and_then(|r| r.strip_suffix(b"\x1b[201~")) {
                Some(inner) if args.contains(&"--no-paste") => {
                    args.retain(|a| *a != "--no-paste");
                    inner
                }
                _ => input,
            };
            lock(&self.sends).push((name, args.iter().map(|s| s.to_string()).collect(), input.to_vec()));
            let gui = self.gui_id(socket, pane).ok_or("wezterm: exit Some(1): pane not found")?;
            if lock(&self.gone).contains(&gui) {
                return Err("wezterm: exit Some(1): pane not found".into());
            }
            let paste = !args.contains(&"--no-paste");
            let failed = self.fail_next_write.swap(false, Ordering::SeqCst);
            let hook = lock(&self.on_send).take();
            if let Some(mut hook) = hook {
                hook(self, gui, paste, input);
                let mut slot = lock(&self.on_send);
                if slot.is_none() {
                    *slot = Some(hook);
                }
            }
            if failed { Err("wezterm: ambiguous write".into()) } else { Ok(String::new()) }
        }
    }

    impl FakeCli {
        /// Panes 80 columns wide (as [`claude_screen`] draws).
        pub fn panes(&self, panes: &[(u64, &str)]) {
            self.panes_cols(panes, Some(80));
        }
        /// Panes of `cols` columns (None: `size` left out, as an older WezTerm).
        pub fn panes_cols(&self, panes: &[(u64, &str)], cols: Option<u64>) {
            let list: Vec<Value> = panes
                .iter()
                .map(|(id, title)| {
                    let mut p = json!({"pane_id": id, "tab_id": id, "window_id": 0, "title": title, "cwd": "file:///C:/Users/User/Desktop"});
                    if let Some(cols) = cols {
                        p["size"] = json!({"rows": 40, "cols": cols, "pixel_width": 640, "pixel_height": 800, "dpi": 96});
                    }
                    p
                })
                .collect();
            *lock(&self.list) = serde_json::to_string(&list).unwrap();
        }
        pub fn wrote(&self) -> bool {
            lock(&self.calls).iter().any(|c| c.iter().any(|a| a.starts_with("send") || a == "activate-pane"))
        }
        pub fn set_text(&self, pane: u64, text: &str) {
            lock(&self.texts).insert(pane, text.to_owned());
        }
        /// (pastes, key writes) so far.
        pub fn writes(&self) -> (Vec<String>, Vec<Vec<u8>>) {
            let sends = lock(&self.sends);
            let pastes = sends.iter().filter(|s| !s.1.contains(&"--no-paste".to_string())).map(|s| String::from_utf8_lossy(&s.2).into_owned()).collect();
            let keys = sends.iter().filter(|s| s.1.contains(&"--no-paste".to_string())).map(|s| s.2.clone()).collect();
            (pastes, keys)
        }
    }

    /// Claude's screen with its input box holding `text` ("" = empty: its placeholder drawn dim,
    /// the first letter inverse under Claude's cursor, as `get-text --escapes` shows it).
    pub fn claude_screen(text: &str) -> String {
        claude_screen_with(text, None)
    }

    /// Claude's screen with its box holding exactly these rows (as `get-text` gives them: first
    /// row with the prompt character, continuation rows indented).
    pub fn claude_rows(rows: &[&str]) -> String {
        let rule = "─".repeat(80);
        let mut lines = vec![" ▐▛███▜▌   Claude Code v2.1.330".to_string(), String::new(), "⏺ hi from pc".into(), String::new(), rule.clone()];
        lines.extend(rows.iter().map(|r| r.to_string()));
        lines.push(rule);
        lines.push("  ? for shortcuts".into());
        lines.join("\n")
    }

    /// The same screen while Claude works (its spinner line above the box).
    pub fn claude_working(text: &str) -> String {
        claude_screen_with(text, Some("✻ Thinking… (3s · ↓ 120 tokens · esc to interrupt)"))
    }

    fn claude_screen_with(text: &str, spinner: Option<&str>) -> String {
        let rule = format!("\x1b[38;5;244m{}\x1b[39m", "─".repeat(80));
        let mut lines = vec![" ▐▛███▜▌   Claude Code v2.1.330".to_string(), String::new(), "⏺ hi from pc".into(), String::new()];
        if let Some(s) = spinner {
            lines.push(s.into());
            lines.push(String::new());
        }
        lines.push(rule.clone());
        if text.is_empty() {
            lines.push("❯ \x1b[7mT\x1b[27m\x1b[2mry \"write a test for <filepath>\"\x1b[22m".into());
        } else {
            for (i, l) in text.lines().enumerate() {
                lines.push(if i == 0 { format!("❯ {l}") } else { format!("  {l}") });
            }
        }
        lines.push(rule);
        lines.push("  ? for shortcuts".into());
        lines.join("\n")
    }


    /// How the simulated Claude in a pane misbehaves.
    #[derive(Clone)]
    pub struct Sim {
        /// The paste ever shows in the box.
        pub paste_shows: bool,
        /// get-text reads before the paste shows (a slow redraw).
        pub show_after: usize,
        /// Enters ignored before one submits.
        pub swallow_enters: usize,
        /// A submitted message is written to the transcript.
        pub record: bool,
        /// The tab disappears right after the paste.
        pub gone_after_paste: bool,
    }

    impl Default for Sim {
        fn default() -> Self {
            Sim { paste_shows: true, show_after: 0, swallow_enters: 0, record: true, gone_after_paste: false }
        }
    }

    /// Claude in a pane: a paste lands in the box, Enter submits it (transcript user record, box
    /// empty again). Starts with the empty box.
    pub fn sim(cli: &FakeCli, pane: u64, home: &Path, sid: &str, o: Sim) {
        cli.set_text(pane, &claude_screen(""));
        let (home, sid) = (home.to_path_buf(), sid.to_owned());
        let mut text = String::new();
        let mut swallow = o.swallow_enters;
        let mut n = 0;
        *lock(&cli.on_send) = Some(Box::new(move |cli: &FakeCli, p: u64, paste: bool, bytes: &[u8]| {
            if p != pane {
                return;
            }
            if paste {
                text.push_str(&String::from_utf8_lossy(bytes).replace('\t', "    ")); // as Claude takes a paste
                if o.gone_after_paste {
                    lock(&cli.gone).insert(pane);
                } else if o.paste_shows && o.show_after > 0 {
                    lock(&cli.delay).insert(pane, (o.show_after, claude_screen(&text)));
                } else if o.paste_shows {
                    cli.set_text(pane, &claude_screen(&text));
                }
                return;
            }
            for b in bytes {
                if *b == b'\r' {
                    if swallow > 0 {
                        swallow -= 1;
                        continue;
                    }
                    if !text.is_empty() {
                        n += 1;
                        if o.record {
                            let ts = format!("2026-11-23T03:1{}:00.000Z", n % 10);
                            let rec = if text.starts_with('/') { command_record(&sid, &text, &ts) } else { user(&sid, &text, &ts) };
                            append(&home, &sid, &[rec]);
                        }
                        text.clear();
                        cli.set_text(pane, &claude_screen(""));
                    }
                }
            }
        }));
    }

    pub fn pane_fixture(name: &str) -> String {
        std::fs::read_to_string(Path::new(env!("CARGO_MANIFEST_DIR")).join("tests/fixtures/cbox/panes").join(name)).unwrap()
    }

    /// A Bash permission dialog taller than the screen (no top border on screen: `clipped`, a
    /// quick-key card), its body told apart by `word`.
    pub fn tall_dialog(word: &str) -> String {
        let mut lines: Vec<String> = (0..30).map(|i| format!(" python -c 'print({word}{i})'")).collect();
        lines.extend([" Do you want to proceed?", " ❯ 1. Yes", "   2. No", "", " Esc to cancel"].map(String::from));
        lines.join("\n")
    }

    pub const CWD: &str = "C:\\Users\\User\\Desktop";

    /// A temp home with WezTerm's socket dir.
    pub fn home() -> tempfile::TempDir {
        let d = tempfile::tempdir().unwrap();
        let wez = d.path().join(".local").join("share").join("wezterm");
        std::fs::create_dir_all(&wez).unwrap();
        std::fs::write(wez.join(format!("gui-sock-{GUI}")), "").unwrap();
        d
    }

    pub fn pidfile(home: &Path, pid: u32, sid: &str, created: u64, extra: Value) {
        let dir = home.join(".claude-2").join("sessions");
        std::fs::create_dir_all(&dir).unwrap();
        let mut v = json!({"pid": pid, "sessionId": sid, "cwd": CWD, "startedAt": 1795229000000u64,
                           "procStart": created.to_string(), "kind": "interactive", "entrypoint": "cli",
                           "status": "idle", "updatedAt": 1795229477099u64});
        for (k, val) in extra.as_object().cloned().unwrap_or_default() {
            v[k] = val;
        }
        std::fs::write(dir.join(format!("{pid}.json")), v.to_string()).unwrap();
    }

    pub fn transcript_path(home: &Path, sid: &str) -> PathBuf {
        let dir = home.join(".claude").join("projects").join(super::super::pidfile::cwd_slug(CWD));
        std::fs::create_dir_all(&dir).unwrap();
        dir.join(format!("{sid}.jsonl"))
    }

    pub fn append(home: &Path, sid: &str, lines: &[Value]) {
        use std::io::Write;
        let mut f = std::fs::OpenOptions::new().create(true).append(true).open(transcript_path(home, sid)).unwrap();
        for l in lines {
            writeln!(f, "{l}").unwrap();
        }
    }

    pub fn user(sid: &str, text: &str, ts: &str) -> Value {
        json!({"type": "user", "uuid": format!("u-{text}"), "message": {"role": "user", "content": text}, "sessionId": sid, "timestamp": ts})
    }

    pub fn assistant(sid: &str, text: &str, ts: &str) -> Value {
        json!({"type": "assistant", "uuid": format!("a-{text}"), "message": {"role": "assistant", "stop_reason": "end_turn",
               "content": [{"type": "text", "text": text}]}, "sessionId": sid, "timestamp": ts})
    }

    /// What Claude records for a slash command (no user message with the typed text).
    pub fn command_record(sid: &str, text: &str, ts: &str) -> Value {
        let (name, args) = text.split_once(' ').unwrap_or((text, ""));
        let content = format!(
            "<command-name>{name}</command-name>\n            <command-message>{}</command-message>\n            <command-args>{args}</command-args>",
            name.trim_start_matches('/')
        );
        json!({"type": "user", "uuid": format!("c-{text}"), "message": {"role": "user", "content": content}, "sessionId": sid, "timestamp": ts})
    }

    /// A screen as plain `get-text` shows it (no styles at all).
    pub fn unstyled(screen: &str) -> String {
        screen.split('\n').map(wezpane::plain).collect::<Vec<_>>().join("\n")
    }

    pub fn title(sid: &str, title: &str) -> Value {
        json!({"type": "ai-title", "aiTitle": title, "sessionId": sid})
    }

    pub fn manager(home: &Path, procs: Arc<FakeProcs>, cli: Arc<FakeCli>, own: HashSet<u32>, bus: Arc<EventBus>) -> Arc<ComputerManager> {
        ComputerManager::new(home.to_path_buf(), procs, cli, Arc::new(move || own.clone()), bus)
    }
}

#[cfg(test)]
mod tests {
    use super::testkit::*;
    use super::*;

    const S1: &str = "92fbf4a6-4538-45f2-8b0f-23d031b0ea06";
    const S2: &str = "c0120708-77f6-4377-b7f0-2e6db999126f";

    fn events(bus: &EventBus, cursor: &str) -> Vec<(String, Value)> {
        bus.since(Some(cursor)).0.unwrap_or_default().into_iter().map(|(_, k, d)| (k, serde_json::from_str(&d).unwrap())).collect()
    }

    fn setup() -> (tempfile::TempDir, Arc<FakeProcs>, Arc<FakeCli>, Arc<EventBus>) {
        let home = home();
        let procs = FakeProcs::wezterm();
        procs.chat(30852, 5000);
        pidfile(home.path(), 30852, S1, 5000, json!({}));
        append(home.path(), S1, &[user(S1, "hello pc", "2026-11-23T03:00:00.000Z"), title(S1, "Home Hub fixes"),
                                  assistant(S1, "hi from pc", "2026-11-23T03:00:05.000Z")]);
        let cli = Arc::new(FakeCli::default());
        cli.panes(&[(1, "✳ Home Hub fixes"), (2, "✳ Other")]);
        (home, procs, cli, EventBus::new(100))
    }

    #[test]
    fn lists_reads_and_maps_a_running_chat() {
        let (home, procs, cli, bus) = setup();
        let m = manager(home.path(), procs, cli.clone(), HashSet::new(), bus);
        m.tick();
        let list = m.sessions();
        assert_eq!(list.len(), 1, "{list:?}");
        let s = &list[0];
        assert_eq!(s["id"], format!("pc-{S1}"));
        assert_eq!((s["source"].as_str(), s["attach"].as_str(), s["title"].as_str()), (Some("computer"), Some("ok"), Some("Home Hub fixes")));
        assert_eq!((s["state"].as_str(), s["cwd"].as_str()), (Some("idle"), Some(CWD)));
        let msgs = m.messages(&format!("pc-{S1}")).unwrap();
        let texts: Vec<&str> = msgs.iter().map(|m| m["text"].as_str().unwrap()).collect();
        assert_eq!(texts, ["hello pc", "hi from pc"]);
        assert!(!cli.wrote(), "read side never writes to a pane");
        assert!(lock(&cli.calls).iter().all(|c| c[2] != "get-text"), "no pane text unless waiting");
        assert!(s["live"].is_null() && s["activity"].is_null(), "live engine off: as before");
    }

    // Live state (state-design.md C): with the chat's hook event log the PC chat shows what it
    // runs; without one it keeps the pid-file rule.
    #[test]
    fn a_chat_with_an_event_log_shows_the_tool_it_runs() {
        let (home, procs, cli, bus) = setup();
        let m = manager(home.path(), procs, cli, HashSet::new(), bus.clone());
        let dir = home.path().join("events");
        m.set_live(dir.clone());
        m.tick();
        let s = &m.sessions()[0];
        assert_eq!((s["state"].as_str(), s["activity"].as_str(), s["agents_running"].as_u64()), (Some("idle"), None, Some(0)));
        assert_eq!(s["live"]["source"], "pidfile", "no event log: the pid-file rule");
        std::fs::create_dir_all(&dir).unwrap();
        let rows = [
            json!({"v": 1, "ts": 1795229480.0, "e": "SessionStart", "sid": S1, "src": "startup"}),
            json!({"v": 1, "ts": 1795229481.0, "e": "UserPromptSubmit", "sid": S1, "prompt_id": "p1"}),
            json!({"v": 1, "ts": 1795229481.5, "e": "SubagentStart", "sid": S1, "agent": "a1", "agent_type": "Explore"}),
            json!({"v": 1, "ts": 1795229482.0, "e": "PreToolUse", "sid": S1, "tool": "Bash", "tuid": "t1", "sum": "💻 cargo test"}),
        ];
        std::fs::write(dir.join(format!("{S1}.jsonl")), rows.iter().map(|r| format!("{r}\n")).collect::<String>()).unwrap();
        let cursor = bus.cursor();
        m.tick();
        let s = &m.sessions()[0];
        assert_eq!((s["state"].as_str(), s["activity"].as_str()), (Some("working"), Some("💻 cargo test")));
        assert_eq!(s["agents_running"], 1);
        assert_eq!((s["live"]["phase"].as_str(), s["live"]["detail"].as_str(), s["live"]["source"].as_str()), (Some("working"), Some("tool"), Some("hooks")));
        let status: Vec<Value> = events(&bus, &cursor).into_iter().filter(|(k, _)| k == "status").map(|(_, d)| d).collect();
        let last = status.last().unwrap();
        assert_eq!((last["state"].as_str(), last["activity"].as_str()), (Some("working"), Some("💻 cargo test")));
        assert_eq!(last["live"]["tool"]["name"], "Bash");
        // The turn ends: idle with the agent still running in the background.
        let mut f = std::fs::OpenOptions::new().append(true).open(dir.join(format!("{S1}.jsonl"))).unwrap();
        std::io::Write::write_all(&mut f, format!("{}\n", json!({"v": 1, "ts": 1795229490.0, "e": "Stop", "sid": S1,
            "bg": [{"id": "a1", "type": "Explore", "status": "running"}]})).as_bytes()).unwrap();
        m.tick();
        let s = &m.sessions()[0];
        assert_eq!((s["state"].as_str(), s["activity"].as_str()), (Some("idle"), Some("1 agent running")));
        assert_eq!(s["live"]["detail"], "background");
    }

    #[test]
    fn own_pids_are_not_computer_sessions() {
        let (home, procs, cli, bus) = setup();
        let m = manager(home.path(), procs, cli, HashSet::from([30852]), bus);
        m.tick();
        assert!(m.sessions().is_empty());
    }

    #[test]
    fn a_chat_whose_process_exited_is_published_stopped_and_dropped() {
        let (home, procs, cli, bus) = setup();
        let m = manager(home.path(), procs.clone(), cli, HashSet::new(), bus.clone());
        m.tick();
        let cursor = bus.cursor();
        procs.remove(30852); // the pid file lingers, as on Windows
        m.tick();
        assert!(m.sessions().is_empty());
        assert_eq!(m.get(&format!("pc-{S1}")).unwrap_err().status, 404);
        let ev = events(&bus, &cursor);
        assert!(ev.iter().any(|(k, d)| k == "session" && d["session"]["state"] == "stopped" && d["session"]["source"] == "computer"), "{ev:?}");
    }

    #[test]
    fn new_transcript_lines_go_out_as_message_events_and_state_follows_the_pidfile() {
        let (home, procs, cli, bus) = setup();
        let m = manager(home.path(), procs, cli.clone(), HashSet::new(), bus.clone());
        m.tick();
        let cursor = bus.cursor();
        append(home.path(), S1, &[user(S1, "next one", "2026-11-23T03:01:00.000Z")]);
        pidfile(home.path(), 30852, S1, 5000, json!({"status": "busy"}));
        m.tick();
        let ev = events(&bus, &cursor);
        assert!(ev.iter().any(|(k, d)| k == "message" && d["message"]["text"] == "next one" && d["session_id"] == format!("pc-{S1}")), "{ev:?}");
        assert!(ev.iter().any(|(k, d)| k == "status" && d["state"] == "working"), "{ev:?}");
        // Waiting: the pane is read (get-text only) and parsed into a card.
        cli.texts.lock().unwrap().insert(1, " Bash command\n\n   rm -rf build\n\n Do you want to proceed?\n ❯ 1. Yes\n   2. No\n\n Esc to cancel".into());
        pidfile(home.path(), 30852, S1, 5000, json!({"status": "busy", "waitingFor": "approve Bash"}));
        m.tick();
        let s = m.get(&format!("pc-{S1}")).unwrap();
        assert_eq!(s["state"], "waiting", "{s}");
        assert!(s["prompt"]["revision"].as_u64().is_some(), "{s}");
        assert!(lock(&cli.calls).iter().any(|c| c[2] == "get-text"));
        assert!(!cli.wrote());
    }

    #[test]
    fn no_discovery_while_no_client_is_active() {
        let (home, procs, cli, bus) = setup();
        let m = manager(home.path(), procs.clone(), cli, HashSet::new(), bus);
        assert!(!m.maybe_tick());
        assert_eq!((m.passes(), procs.calls.load(Ordering::SeqCst)), (0, 0), "no process scan without a client");
        m.touch();
        assert!(m.maybe_tick());
        assert_eq!(m.passes(), 1);
        assert_eq!(m.sessions().len(), 1);
    }

    #[test]
    fn unmatched_chats_are_read_only_and_waiting_cards_still_render() {
        let (home, procs, cli, bus) = setup();
        procs.chat(81152, 6000);
        pidfile(home.path(), 81152, S2, 6000, json!({"waitingFor": "input needed"}));
        append(home.path(), S2, &[user(S2, "untitled", "2026-11-23T03:02:00.000Z")]);
        let m = manager(home.path(), procs, cli, HashSet::new(), bus);
        m.tick();
        let s = m.get(&format!("pc-{S2}")).unwrap();
        assert_eq!((s["attach"].as_str(), s["state"].as_str()), (Some("read_only"), Some("waiting")), "{s}");
        assert_eq!(s["prompt"]["kind"], "permission");
        assert_eq!(s["prompt"]["title"], "input needed");
    }

    /// F3: the box is empty only when provably so: Claude's own placeholder drawn dim.
    #[test]
    fn the_box_is_empty_only_when_provably_empty() {
        let dim = claude_screen("");
        assert_eq!(read_box(&dim, None), BoxView::Empty);
        assert_eq!(read_box(&unstyled(&dim), None), BoxView::Unverified, "no styles to tell a draft by");
        assert_eq!(read_box(&claude_screen("Try \"fix lint errors\""), None), BoxView::Draft, "the same words typed");
        assert_eq!(read_box(&claude_screen("Try \"anything at all\""), None), BoxView::Draft);
        let hint = claude_screen("x").replace("❯ x", "❯ \x1b[2mPress up to edit queued messages\x1b[22m");
        assert_eq!(read_box(&hint, None), BoxView::Draft, "another grey hint is never read as empty");
        let mixed = claude_screen("x").replace("❯ x", "❯ \x1b[7mT\x1b[27m\x1b[2mry \"fix lint\x1b[22m errors\"");
        assert_eq!(read_box(&mixed, None), BoxView::Draft, "part of it drawn normally");
        assert_eq!(read_box(&claude_screen("  "), None), BoxView::Empty);
    }

    /// F5 (fx-send2 F3: rows as on screen, an 80-column pane): exact match, or Claude's paste
    /// marker with the right line count.
    #[test]
    fn the_box_shows_exactly_what_was_sent_or_its_paste_marker() {
        let sx = |shown: &str, sent: &str| {
            let mut rows = shown.split('\n');
            let first = format!("❯ {}", rows.next().unwrap_or(""));
            let rest = rows.map(|r| if r.is_empty() { String::new() } else { format!("  {r}") }).collect();
            shows_exactly(&PcBox { first: first["❯".len()..].to_string(), rest, bang: false, above: vec![] }, sent, Some(80), true) == Match::Exact
        };
        assert!(sx("run the tests", "run the tests"));
        assert!(!sx("run the testsX", "run the tests"));
        assert!(!sx("run the", "run the tests"));
        assert!(sx("line one\nline two", "line one\r\nline two"));
        assert!(!sx("line oneline two", "line one\nline two"), "a lost line break");
        assert!(!sx("line one\n\nline two", "line one\nline two"), "an added one");
        assert!(!sx("aaaa\nbbbb", "aaaa bbbb"), "a break 70 columns short of the width is no wrap");
        assert!(sx("a    b", "a\tb"), "a tab as 4 spaces");
        let long = "x".repeat(900);
        assert!(sx("[Pasted text #2]", &long));
        assert!(!sx("[Pasted text #2]", "short"));
        assert!(sx("[Pasted text #1 +3 lines]", "a\nb\nc\nd"));
        assert!(!sx("[Pasted text #1 +2 lines]", "a\nb\nc\nd"), "wrong line count");
        assert!(sx("[Pasted text #1 +1 line]", "a\nb") && !sx("[Pasted text #1 +1 line]", "a\nb\nc"));
        assert!(!sx("[Pasted text #1 +3 lines] and more", "a\nb\nc\nd"));
        assert!(!sx("[...Truncated text #1 +3 lines...]", "a\nb\nc\nd"));
        // The whole screen: Shows only for the exact text.
        assert_eq!(read_box(&claude_screen("run the tests"), Some("run the tests")), BoxView::Shows);
        assert_eq!(read_box(&claude_screen("run the tests!"), Some("run the tests")), BoxView::Draft);
    }

    /// F1: a slash / bash command's ack is its command record after the floor.
    #[test]
    fn command_records_match_name_and_args_after_the_floor() {
        let dir = tempfile::tempdir().unwrap();
        let p = dir.path().join("t.jsonl");
        let bash = json!({"type": "user", "message": {"role": "user", "content": "<bash-input>ls -la</bash-input>"}});
        std::fs::write(&p, format!("{}\n{}\n", command_record(S1, "/compact keep  it short", "t"), bash)).unwrap();
        assert!(command_recorded(&p, 0, "/compact keep it short"));
        assert!(!command_recorded(&p, 0, "/compact other"));
        assert!(!command_recorded(&p, 0, "/clear"));
        assert!(command_recorded(&p, 0, "!ls  -la"));
        let len = std::fs::metadata(&p).unwrap().len();
        assert!(!command_recorded(&p, len, "/compact keep it short"), "only records after the floor");
    }

    /// (a) Every cli call of a pass ends by the pass's deadline; none starts after it.
    #[test]
    fn a_pass_caps_every_cli_call_by_its_deadline() {
        struct Rec(Mutex<Vec<Option<Instant>>>);
        impl CliRunner for Rec {
            fn run(&self, _: &Path, _: &[&str]) -> Result<String, String> {
                lock(&self.0).push(None);
                Ok(String::new())
            }
            fn run_by(&self, _: &Path, _: &[&str], d: Instant) -> Result<String, String> {
                lock(&self.0).push(Some(d));
                Ok(String::new())
            }
        }
        let rec = Rec(Mutex::new(Vec::new()));
        let deadline = Instant::now() + Duration::from_secs(1);
        Capped { inner: &rec, deadline }.run(Path::new("/s"), &["cli", "--no-auto-start", "list"]).unwrap();
        assert_eq!(*lock(&rec.0), vec![Some(deadline)]);
        let late = Capped { inner: &rec, deadline: Instant::now() - Duration::from_millis(5) };
        assert!(wezpane::surely_unsent(&late.run(Path::new("/s"), &["cli", "--no-auto-start", "list"]).unwrap_err()));
        assert_eq!(lock(&rec.0).len(), 1, "nothing ran after the deadline");
    }

    /// (b) New activity republishes the row (the phone orders its list by `last_active`).
    #[test]
    fn new_activity_republishes_the_session_row() {
        let (home, procs, cli, bus) = setup();
        let m = manager(home.path(), procs, cli, HashSet::new(), bus.clone());
        m.tick();
        let cursor = bus.cursor();
        pidfile(home.path(), 30852, S1, 5000, json!({"updatedAt": 1795500000000u64}));
        m.tick();
        let ev = events(&bus, &cursor);
        assert!(ev.iter().any(|(k, d)| k == "session" && d["session"]["last_active"].as_f64() == Some(1795500000.0)), "{ev:?}");
    }

    /// F2: a chat matched only by its last prompt on a screen (two tabs share its title) is
    /// read-only: a guess never leads to a write.
    #[test]
    fn a_chat_matched_by_a_guess_is_read_only() {
        let (home, procs, cli, bus) = setup();
        append(home.path(), S1, &[json!({"type": "last-prompt", "lastPrompt": "hello pc", "sessionId": S1})]);
        cli.panes(&[(1, "✳ Home Hub fixes"), (2, "✳ Home Hub fixes")]);
        cli.set_text(1, &format!("❯ hello pc\n{}", claude_screen("")));
        cli.set_text(2, &claude_screen(""));
        let m = manager(home.path(), procs, cli.clone(), HashSet::new(), bus);
        m.tick();
        let s = m.get(&format!("pc-{S1}")).unwrap();
        assert_eq!(s["attach"], "read_only", "{s}");
        assert_eq!(lock(&m.inner).chats[&format!("pc-{S1}")].info.pane_id, Some(1), "discovery's guess: pane 1");
        let e = m.send(&format!("pc-{S1}"), &json!({"text": "hi"})).unwrap_err();
        assert_eq!((e.status, e.code), (409, READ_ONLY));
        assert!(!cli.wrote());
    }

    #[test]
    fn tab_locks_wait_then_refuse() {
        let locks = TabLocks::default();
        let held = locks.acquire("a", Duration::ZERO).unwrap();
        assert!(locks.acquire("a", Duration::from_millis(20)).is_none());
        assert!(locks.acquire("b", Duration::ZERO).is_some(), "per tab");
        drop(held);
        assert!(locks.acquire("a", Duration::ZERO).is_some());
    }

    #[test]
    fn state_words() {
        assert_eq!(state_of(Some("idle"), Some(" "), true), "idle");
        assert_eq!(state_of(None, None, true), "working");
        assert_eq!(state_of(Some("busy"), Some("x"), false), "waiting");
        assert_eq!(state_of(Some("shell"), None, false), "idle");
    }
}

#[cfg(test)]
mod send_tests {
    //! The send side against a fake `wezterm cli` that plays Claude, lossy like the real one
    //! (slow redraws, a paste that never shows, a swallowed Enter, the user's draft, a tab that goes,
    //! a socket that refuses once, different pane ids on the mux).
    use super::testkit::*;
    use super::*;

    const S1: &str = "92fbf4a6-4538-45f2-8b0f-23d031b0ea06";
    const PASTE: [&str; 5] = ["cli", "--no-auto-start", "send-text", "--pane-id", "1"];

    fn id() -> String {
        format!("pc-{S1}")
    }

    fn fast() -> PcTiming {
        PcTiming {
            send: SendTiming {
                poll: Duration::from_millis(10),
                unclear_wait: Duration::from_millis(100),
                show_wait: Duration::from_millis(300),
                ack_wait: Duration::from_millis(700),
            },
            idle_poll: Duration::from_millis(20),
            settle: Duration::from_millis(30),
            retry_pause: Duration::from_millis(30),
            max_tries: 3,
        }
    }

    struct Rig {
        home: tempfile::TempDir,
        procs: Arc<FakeProcs>,
        cli: Arc<FakeCli>,
        bus: Arc<EventBus>,
        m: Arc<ComputerManager>,
    }

    fn rig(o: Sim) -> Rig {
        let home = home();
        let procs = FakeProcs::wezterm();
        procs.chat(30852, 5000);
        pidfile(home.path(), 30852, S1, 5000, json!({}));
        append(home.path(), S1, &[user(S1, "hello pc", "2026-11-23T03:00:00.000Z"), title(S1, "Home Hub fixes"),
                                  assistant(S1, "hi from pc", "2026-11-23T03:00:05.000Z")]);
        let cli = Arc::new(FakeCli::default());
        cli.panes(&[(1, "✳ Home Hub fixes"), (2, "✳ Other")]);
        sim(&cli, 1, home.path(), S1, o);
        cli.set_text(2, &claude_screen(""));
        let bus = EventBus::new(500);
        let m = manager(home.path(), procs.clone(), cli.clone(), HashSet::new(), bus.clone());
        m.set_timing(fast());
        m.tick();
        Rig { home, procs, cli, bus, m }
    }

    fn status(r: &Rig, s: &str) {
        pidfile(r.home.path(), 30852, S1, 5000, json!({"status": s}));
    }

    fn wait(what: &str, secs: f64, mut ok: impl FnMut() -> bool) {
        let end = Instant::now() + Duration::from_secs_f64(secs);
        while !ok() {
            assert!(Instant::now() < end, "timed out waiting for {what}");
            std::thread::sleep(Duration::from_millis(10));
        }
    }

    fn delivery(r: &Rig, cid: &str) -> (String, Option<String>) {
        let m = r.m.messages(&id()).unwrap().into_iter().find(|m| m["client_id"] == cid).unwrap_or_default();
        (m["delivery"].as_str().unwrap_or("").to_owned(), m["error"].as_str().map(str::to_owned))
    }

    fn settled(r: &Rig, cid: &str) -> (String, Option<String>) {
        wait("settled", 5.0, || !r.m.sending(&id()));
        delivery(r, cid)
    }

    #[test]
    fn a_message_is_pasted_once_entered_and_delivered_on_the_transcript_record() {
        let r = rig(Sim::default());
        let cursor = r.bus.cursor();
        let reply = r.m.send(&id(), &json!({"text": "run the tests", "client_id": "c1"})).unwrap();
        assert_eq!((reply["message"]["delivery"].as_str(), reply["message"]["client_id"].as_str()), (Some("pending"), Some("c1")), "{reply}");
        assert_eq!(reply["session"]["source"], "computer");
        assert_eq!(settled(&r, "c1"), ("delivered".into(), None));
        let sends = lock(&r.cli.sends).clone();
        assert_eq!(sends.len(), 2, "one paste + one Enter: {sends:?}");
        assert_eq!((sends[0].0.as_str(), sends[0].1.as_slice(), sends[0].2.as_slice()), ("gui-sock-50084", &PASTE.map(String::from)[..], b"run the tests".as_slice()));
        let mut enter: Vec<String> = PASTE.map(String::from).to_vec();
        enter.push("--no-paste".into());
        assert_eq!((sends[1].1.clone(), sends[1].2.clone()), (enter, b"\r".to_vec()));
        // The transcript row carries the client_id; no queued copy is left.
        let msgs = r.m.messages(&id()).unwrap();
        let row = msgs.iter().find(|m| m["client_id"] == "c1").unwrap();
        assert_eq!((row["id"].as_str(), row["text"].as_str()), (Some("u-run the tests"), Some("run the tests")), "{row}");
        assert_eq!(msgs.iter().filter(|m| m["text"] == "run the tests").count(), 1);
        // Events: pending, then the delivered transcript row (same client_id).
        let ev: Vec<Value> = r.bus.since(Some(&cursor)).0.unwrap().into_iter().filter(|(_, k, _)| k == "message").map(|(_, _, d)| serde_json::from_str(&d).unwrap()).collect();
        assert_eq!(ev.first().unwrap()["message"]["delivery"], "pending");
        assert!(ev.iter().any(|e| e["message"]["client_id"] == "c1" && e["message"]["delivery"] == "delivered" && e["message"]["id"] == "u-run the tests"), "{ev:?}");
        // A replay of the same client_id is the same message, never a second paste.
        let again = r.m.send(&id(), &json!({"text": "run the tests", "client_id": "c1"})).unwrap();
        assert_eq!(again["message"]["delivery"], "delivered");
        assert_eq!(lock(&r.cli.sends).len(), 2);
    }

    #[test]
    fn users_draft_on_the_pc_refuses_the_send_with_pc_draft() {
        let r = rig(Sim::default());
        r.cli.set_text(1, &claude_screen("half typed by the user"));
        let e = r.m.send(&id(), &json!({"text": "hi"})).unwrap_err();
        assert_eq!((e.status, e.code), (409, PC_DRAFT));
        assert!(!r.cli.wrote(), "nothing typed into the user's draft");
    }

    #[test]
    fn a_draft_that_appears_while_queued_fails_the_message_untyped() {
        let r = rig(Sim::default());
        status(&r, "busy");
        r.m.send(&id(), &json!({"text": "later", "client_id": "q1"})).unwrap();
        std::thread::sleep(Duration::from_millis(100));
        assert!(lock(&r.cli.sends).is_empty(), "nothing typed while Claude works");
        r.cli.set_text(1, &claude_screen("the user again"));
        status(&r, "idle");
        let (d, e) = settled(&r, "q1");
        assert_eq!((d.as_str(), e.as_deref()), ("failed", Some(DRAFT_TEXT)));
        assert!(lock(&r.cli.sends).is_empty());
    }

    #[test]
    fn sends_while_busy_queue_in_order_and_go_one_by_one_when_idle() {
        let r = rig(Sim::default());
        status(&r, "busy");
        for (i, t) in ["first", "second", "third"].iter().enumerate() {
            let reply = r.m.send(&id(), &json!({"text": t, "client_id": format!("o{i}")})).unwrap();
            assert_eq!(reply["message"]["delivery"], "pending");
        }
        std::thread::sleep(Duration::from_millis(120));
        assert!(lock(&r.cli.sends).is_empty());
        assert_eq!(r.m.queued(&id()), 3);
        // Queued copies are in the snapshot (after the transcript), in order.
        let msgs = r.m.messages(&id()).unwrap();
        let queued: Vec<&str> = msgs.iter().filter(|m| m["delivery"] == "pending").map(|m| m["text"].as_str().unwrap()).collect();
        assert_eq!(queued, ["first", "second", "third"]);
        status(&r, "idle");
        for i in 0..3 {
            assert_eq!(settled(&r, &format!("o{i}")).0, "delivered");
        }
        let (pastes, keys) = r.cli.writes();
        assert_eq!(pastes, ["first", "second", "third"], "each typed once, in order");
        assert_eq!(keys.len(), 3);
    }

    #[test]
    fn a_slow_redraw_is_waited_for_before_enter() {
        let r = rig(Sim { show_after: 8, ..Sim::default() });
        r.m.send(&id(), &json!({"text": "slow box", "client_id": "s1"})).unwrap();
        assert_eq!(settled(&r, "s1").0, "delivered");
        assert_eq!(r.cli.writes().0, ["slow box"]);
    }

    #[test]
    fn a_paste_that_never_shows_fails_without_enter_or_a_second_paste() {
        let r = rig(Sim { paste_shows: false, ..Sim::default() });
        r.m.send(&id(), &json!({"text": "lost", "client_id": "l1"})).unwrap();
        let (d, e) = settled(&r, "l1");
        assert_eq!((d.as_str(), e.as_deref()), ("failed", Some(wezpane::FAIL_NOT_SEEN)));
        std::thread::sleep(Duration::from_millis(100));
        let (pastes, keys) = r.cli.writes();
        assert_eq!((pastes.len(), keys.len()), (1, 0), "typed once, no Enter, never retyped");
    }

    /// A swallowed Enter leaves plain text in the box. A retry can look for its transcript
    /// record but cannot establish who owns that draft. Other text under the same ID is refused.
    #[test]
    fn a_swallowed_enter_is_not_pressed_again_and_its_retry_never_pastes_onto_it() {
        let r = rig(Sim { swallow_enters: 1, ..Sim::default() });
        r.m.send(&id(), &json!({"text": "enter lost", "client_id": "e1"})).unwrap();
        let (d, e) = settled(&r, "e1");
        assert_eq!((d.as_str(), e.as_deref()), ("failed", Some(wezpane::FAIL_UNCONFIRMED)));
        std::thread::sleep(Duration::from_millis(60));
        let (pastes, keys) = r.cli.writes();
        assert_eq!(pastes, ["enter lost"], "one paste");
        assert_eq!(keys, vec![b"\r".to_vec()], "one Enter");
        let e = r.m.send(&id(), &json!({"text": "something else", "client_id": "e1"})).unwrap_err();
        assert_eq!((e.status, e.code), (409, MAYBE_SENT));
        r.m.send(&id(), &json!({"text": "enter lost", "client_id": "e1"})).unwrap();
        assert_eq!(settled(&r, "e1"), ("failed".into(), Some(wezpane::FAIL_UNCONFIRMED.into())));
        assert_eq!(r.cli.writes(), (pastes, keys), "the retry wrote nothing");
    }

    /// The earlier copy's record showing up after its retry was queued: the retry is that copy,
    /// delivered (nothing typed again).
    #[test]
    fn a_late_record_settles_a_queued_retry_delivered() {
        let r = rig(Sim { record: false, ..Sim::default() });
        r.m.send(&id(), &json!({"text": "late row", "client_id": "l2"})).unwrap();
        assert_eq!(settled(&r, "l2").0, "failed");
        append(r.home.path(), S1, &[user(S1, "late row", "2026-11-23T03:30:00.000Z")]);
        r.m.send(&id(), &json!({"text": "late row", "client_id": "l2"})).unwrap();
        assert_eq!(settled(&r, "l2").0, "delivered");
        std::thread::sleep(Duration::from_millis(100));
        assert_eq!(r.cli.writes().0.len(), 1, "never typed twice");
    }

    /// A retry whose transcript is half written or missing is not typed: unconfirmed again, and a
    /// later retry only rechecks again.
    #[test]
    fn a_retry_is_not_typed_when_its_transcript_is_half_written_or_missing() {
        use std::io::Write;
        let r = rig(Sim { record: false, ..Sim::default() });
        r.m.send(&id(), &json!({"text": "unsure", "client_id": "h1"})).unwrap();
        assert_eq!(settled(&r, "h1").0, "failed");
        let path = transcript_path(r.home.path(), S1);
        std::fs::OpenOptions::new().append(true).open(&path).unwrap().write_all(br#"{"type":"user","message":{"role":"#).unwrap();
        r.m.send(&id(), &json!({"text": "unsure", "client_id": "h1"})).unwrap();
        assert_eq!(settled(&r, "h1"), ("failed".to_string(), Some(wezpane::FAIL_UNCONFIRMED.to_string())), "a half-written row");
        assert_eq!(r.cli.writes().0.len(), 1);
        std::fs::rename(&path, path.with_extension("moved")).unwrap();
        r.m.send(&id(), &json!({"text": "unsure", "client_id": "h1"})).unwrap();
        assert_eq!(settled(&r, "h1"), ("failed".to_string(), Some(wezpane::FAIL_UNCONFIRMED.to_string())), "a missing transcript");
        assert_eq!(r.cli.writes().0.len(), 1, "never typed twice");
    }

    /// A command's retry is never typed again (not every command leaves a record when Claude
    /// takes it); its record, when there, makes it delivered.
    #[test]
    fn a_command_retry_is_delivered_by_its_record_and_never_typed_again() {
        let r = rig(Sim { swallow_enters: 1, ..Sim::default() });
        r.m.send(&id(), &json!({"text": "/compact", "client_id": "k1"})).unwrap();
        assert_eq!(settled(&r, "k1").0, "failed");
        r.cli.set_text(1, &claude_screen("")); // the user cleared the box
        r.m.send(&id(), &json!({"text": "/compact", "client_id": "k1"})).unwrap();
        assert_eq!(settled(&r, "k1"), ("failed".to_string(), Some(wezpane::FAIL_UNCONFIRMED.to_string())));
        append(r.home.path(), S1, &[command_record(S1, "/compact", "2026-11-23T03:40:00.000Z")]);
        r.m.send(&id(), &json!({"text": "/compact", "client_id": "k1"})).unwrap();
        assert_eq!(settled(&r, "k1").0, "delivered");
        assert_eq!(r.cli.writes().0.len(), 1, "typed once");
    }

    #[test]
    fn no_transcript_record_means_unconfirmed_and_a_late_record_still_delivers() {
        let r = rig(Sim { record: false, ..Sim::default() });
        r.m.send(&id(), &json!({"text": "maybe", "client_id": "u1"})).unwrap();
        let (d, e) = settled(&r, "u1");
        assert_eq!((d.as_str(), e.as_deref()), ("failed", Some("unconfirmed")));
        assert_eq!(r.cli.writes().0.len(), 1);
        // The record shows up late: the failed copy turns delivered (no retype).
        append(r.home.path(), S1, &[user(S1, "maybe", "2026-11-23T03:20:00.000Z")]);
        r.m.tick();
        assert_eq!(delivery(&r, "u1").0, "delivered");
        // A retry of a typed copy whose record is there already is that delivered copy.
        let r2 = rig(Sim { record: false, ..Sim::default() });
        r2.m.send(&id(), &json!({"text": "twice?", "client_id": "u2"})).unwrap();
        assert_eq!(settled(&r2, "u2").0, "failed");
        append(r2.home.path(), S1, &[user(S1, "twice?", "2026-11-23T03:21:00.000Z")]);
        let again = r2.m.send(&id(), &json!({"text": "twice?", "client_id": "u2"})).unwrap();
        assert_eq!(again["message"]["delivery"], "delivered", "{again}");
        assert_eq!(r2.cli.writes().0.len(), 1, "the retry paired with the late record");
    }

    #[test]
    fn a_tab_that_goes_mid_send_fails_without_enter() {
        let r = rig(Sim { gone_after_paste: true, ..Sim::default() });
        r.m.send(&id(), &json!({"text": "bye tab", "client_id": "g1"})).unwrap();
        let (d, e) = settled(&r, "g1");
        assert_eq!((d.as_str(), e.as_deref()), ("failed", Some(wezpane::FAIL_NO_ENTER)));
        assert_eq!(r.cli.writes(), (vec!["bye tab".to_string()], vec![]));
    }

    #[test]
    fn a_socket_that_refuses_once_types_nothing_then_works() {
        let r = rig(Sim::default());
        status(&r, "busy");
        r.m.send(&id(), &json!({"text": "retry me", "client_id": "r1"})).unwrap();
        r.cli.fail_lists.store(1, Ordering::SeqCst);
        status(&r, "idle");
        assert_eq!(settled(&r, "r1").0, "delivered");
        assert_eq!(r.cli.writes().0, ["retry me"]);
        assert_eq!(r.cli.fail_lists.load(Ordering::SeqCst), 0, "the refusal was hit");
    }

    #[test]
    fn writes_prefer_the_mux_socket_with_its_own_pane_id() {
        let r = rig(Sim::default());
        std::fs::write(wezpane::wez_dir(r.home.path()).join("sock"), "").unwrap();
        lock(&r.cli.mux_ids).extend([(1, 116), (2, 117)]);
        // A mux that appeared since discovery: refused until a pass binds the chat with it.
        let e = r.m.send(&id(), &json!({"text": "via mux", "client_id": "m0"})).unwrap_err();
        assert_eq!((e.status, e.code), (409, TAB_CHANGED));
        assert!(!r.cli.wrote());
        r.m.tick();
        r.m.send(&id(), &json!({"text": "via mux", "client_id": "m1"})).unwrap();
        assert_eq!(settled(&r, "m1").0, "delivered");
        let sends = lock(&r.cli.sends).clone();
        assert!(sends.iter().all(|s| s.0 == "sock" && s.1[4] == "116"), "{sends:?}");
        // The mux server process gone since the match (its chats go with it): refused, nothing written.
        let before = lock(&r.cli.sends).len();
        r.procs.remove(MUX);
        let e = r.m.send(&id(), &json!({"text": "via gui", "client_id": "m2"})).unwrap_err();
        assert_eq!((e.status, e.code), (409, TAB_CHANGED));
        assert_eq!(lock(&r.cli.sends).len(), before);
    }

    #[test]
    fn read_only_chats_and_bad_bodies_are_refused() {
        let r = rig(Sim::default());
        r.cli.panes(&[(2, "✳ Other")]);
        r.m.tick();
        let e = r.m.send(&id(), &json!({"text": "hi"})).unwrap_err();
        assert_eq!((e.status, e.code), (409, READ_ONLY));
        let r = rig(Sim::default());
        assert_eq!(r.m.send(&id(), &json!({"text": "  "})).unwrap_err().code, "bad_request");
        assert_eq!(r.m.send(&id(), &json!({"text": "x", "client_id": "bad id!"})).unwrap_err().code, "bad_client_id");
        assert_eq!(r.m.send(&id(), &json!({"text": "x", "attachment_ids": ["a"]})).unwrap_err().code, NOT_SUPPORTED);
        assert_eq!(r.m.send("pc-nope", &json!({"text": "x"})).unwrap_err().status, 404);
        assert!(!r.cli.wrote());
    }

    #[test]
    fn a_chat_that_exits_with_messages_queued_fails_them() {
        let r = rig(Sim::default());
        status(&r, "busy");
        r.m.send(&id(), &json!({"text": "never", "client_id": "x1"})).unwrap();
        r.procs.remove(30852);
        r.m.tick();
        wait("worker gone", 5.0, || !r.m.sending(&id()));
        assert!(r.cli.writes().0.is_empty());
        assert!(r.m.get(&id()).is_err());
    }

    #[test]
    fn interrupt_is_esc_only_while_claude_works_or_asks() {
        let r = rig(Sim::default());
        assert_eq!(r.m.interrupt(&id()).unwrap_err().code, PC_IDLE);
        status(&r, "busy");
        r.m.tick();
        // F7: the pid file says busy but the screen shows the user's idle box: no Esc (it would start
        // clearing their draft).
        let e = r.m.interrupt(&id()).unwrap_err();
        assert_eq!((e.status, e.code), (409, PC_IDLE));
        assert!(!r.cli.wrote());
        r.cli.set_text(1, &claude_working(""));
        let reply = r.m.interrupt(&id()).unwrap();
        assert!(reply["epoch"].is_u64() && reply["session"]["id"] == id(), "{reply}");
        let sends = lock(&r.cli.sends).clone();
        assert_eq!(sends.len(), 1);
        assert_eq!((sends[0].1.last().map(String::as_str), sends[0].2.as_slice()), (Some("--no-paste"), b"\x1b".as_slice()));
    }

    fn waiting(r: &Rig, screen: &str) -> Value {
        r.cli.set_text(1, screen);
        pidfile(r.home.path(), 30852, S1, 5000, json!({"status": "busy", "waitingFor": "approve Bash"}));
        r.m.tick();
        let s = r.m.get(&id()).unwrap();
        assert_eq!(s["state"], "waiting", "{s}");
        s
    }

    #[test]
    fn prompt_picks_type_the_digit_only_for_the_dialog_on_screen() {
        let r = rig(Sim::default());
        let s = waiting(&r, &pane_fixture("permission_bash.txt"));
        let rev = s["prompt"]["revision"].as_u64().unwrap();
        assert_eq!(r.m.choose(&id(), &json!({"revision": rev + 1, "option_id": "1"})).unwrap_err().code, "stale_prompt");
        // A message while a dialog is open: answer it first.
        assert_eq!(r.m.send(&id(), &json!({"text": "hi"})).unwrap_err().code, "prompt_open");
        // Raw answering keys go through the card, not /keys.
        assert_eq!(r.m.keys(&id(), &json!(["1"])).unwrap_err().code, "prompt_open");
        r.m.choose(&id(), &json!({"revision": rev, "option_id": "4"})).unwrap();
        assert_eq!(r.cli.writes().1, vec![b"4".to_vec()]);
        assert_eq!(r.m.choose(&id(), &json!({"revision": rev, "option_id": "4"})).unwrap_err().code, "stale_prompt", "answered once");
        // The dialog left the screen before the answer: nothing typed.
        let r = rig(Sim::default());
        let s = waiting(&r, &pane_fixture("permission_bash.txt"));
        r.cli.set_text(1, &claude_screen(""));
        let rev = s["prompt"]["revision"].as_u64().unwrap();
        assert_eq!(r.m.choose(&id(), &json!({"revision": rev, "option_id": "1"})).unwrap_err().code, "stale_prompt");
        assert!(!r.cli.wrote());
    }

    #[test]
    fn unnumbered_picks_move_the_cursor_and_enter_only_once_it_sits_on_the_option() {
        let r = rig(Sim::default());
        let s = waiting(&r, &pane_fixture("trust_dialog.txt"));
        let rev = s["prompt"]["revision"].as_u64().unwrap();
        // The cursor moves when Down arrives (the hook redraws the moved dialog).
        let moved = pane_fixture("trust_dialog_moved.txt");
        *lock(&r.cli.on_send) = Some(Box::new(move |cli: &FakeCli, pane: u64, _paste: bool, bytes: &[u8]| {
            if bytes == b"\x1b[B" {
                cli.set_text(pane, &moved);
            }
        }));
        r.m.choose(&id(), &json!({"revision": rev, "option_id": "p1"})).unwrap();
        assert_eq!(r.cli.writes().1, vec![b"\x1b[B".to_vec(), b"\r".to_vec()]);
        // The cursor never gets there (a lost arrow): no Enter.
        let r = rig(Sim::default());
        let s = waiting(&r, &pane_fixture("trust_dialog.txt"));
        *lock(&r.cli.on_send) = None;
        let rev = s["prompt"]["revision"].as_u64().unwrap();
        assert_eq!(r.m.choose(&id(), &json!({"revision": rev, "option_id": "p1"})).unwrap_err().code, "stale_prompt");
        assert_eq!(r.cli.writes().1, vec![b"\x1b[B".to_vec()]);
    }

    #[test]
    fn keys_only_while_waiting_and_never_ctrl_c() {
        let r = rig(Sim::default());
        assert_eq!(r.m.keys(&id(), &json!(["Enter"])).unwrap_err().code, NOT_WAITING);
        assert_eq!(r.m.keys(&id(), &json!(["C-c"])).unwrap_err().code, "bad_key");
        assert_eq!(r.m.keys(&id(), &json!([])).unwrap_err().code, "bad_key");
        assert!(!r.cli.wrote());
        // A card made from a screen no parser reads (no options): its quick keys are refused (the
        // dialog is not positively on screen), with its revision or without.
        let s = waiting(&r, " Something new Claude draws\n\n   ...\n");
        assert!(s["prompt"]["options"].as_array().unwrap().is_empty(), "{s}");
        let rev = s["prompt"]["revision"].as_u64();
        assert_eq!(r.m.keys_for(&id(), &json!(["Down", "Enter"]), rev).unwrap_err().code, "stale_prompt");
        assert_eq!(r.m.keys(&id(), &json!(["Down", "Enter"])).unwrap_err().code, "stale_prompt");
        assert!(!r.cli.wrote());
        // A clipped dialog's card (quick keys): with its live revision, one key at a time.
        let s = waiting(&r, &tall_dialog("a"));
        assert_eq!(s["prompt"]["clipped"], true, "{s}");
        r.m.keys_for(&id(), &json!(["Down", "Enter"]), s["prompt"]["revision"].as_u64()).unwrap();
        assert_eq!(r.cli.writes().1, vec![b"\x1b[B".to_vec(), b"\r".to_vec()], "one key at a time");
    }

    /// 1.9.0 review round 3 (P1, routes.rs:389): a quick key carries the revision of the card it
    /// was tapped on; it goes only while that card is live and the PC screen positively shows its
    /// dialog. A stale revision, a replacement dialog (read before the card moved on, or after),
    /// an unclear frame, the input box, or no card for an answer key: 409 stale_prompt, nothing
    /// pressed.
    #[test]
    fn quick_keys_need_the_live_card_and_its_dialog_on_screen() {
        let r = rig(Sim::default());
        let s = waiting(&r, &tall_dialog("a"));
        let rev = s["prompt"]["revision"].as_u64().unwrap();
        let refused = |screen: &str, rev: Option<u64>, why: &str| {
            r.cli.set_text(1, screen);
            let before = r.cli.writes();
            let e = r.m.keys_for(&id(), &json!(["1"]), rev).unwrap_err();
            assert_eq!((e.status, e.code), (409, "stale_prompt"), "{why}");
            assert_eq!(r.cli.writes(), before, "{why}: nothing pressed");
        };
        refused(&tall_dialog("a"), Some(rev + 1), "another revision");
        refused(&tall_dialog("a"), Some(0), "not a revision");
        refused(&tall_dialog("a"), None, "an answer key without a card");
        refused(&tall_dialog("b"), Some(rev), "a replacement dialog the card has not caught up with");
        refused(" Something new Claude draws\n\n   ...\n", Some(rev), "an unclear frame");
        refused(&claude_screen(""), Some(rev), "the user's box");
        // The card moved on to the replacement: the old revision is stale, the new one goes.
        let s = waiting(&r, &tall_dialog("b"));
        let new_rev = s["prompt"]["revision"].as_u64().unwrap();
        assert_ne!(new_rev, rev);
        refused(&tall_dialog("b"), Some(rev), "the old card's revision");
        r.m.keys_for(&id(), &json!(["1"]), Some(new_rev)).unwrap();
        assert_eq!(r.cli.writes().1, vec![b"1".to_vec()]);
        // A card answered by a pick (a clipped dialog's digit) is used up: its revision is stale.
        r.m.choose(&id(), &json!({"revision": new_rev, "option_id": "2"})).unwrap();
        assert_eq!(r.cli.writes().1, vec![b"1".to_vec(), b"2".to_vec()]);
        refused(&tall_dialog("b"), Some(new_rev), "a card already answered");
        // A card tapped after Claude went back to work: gone (Esc too).
        pidfile(r.home.path(), 30852, S1, 5000, json!({"status": "busy"}));
        r.cli.set_text(1, &claude_working(""));
        assert_eq!(r.m.keys_for(&id(), &json!(["Escape"]), Some(new_rev)).unwrap_err().code, "stale_prompt");
        assert_eq!(r.cli.writes().1.len(), 2, "nothing more pressed");
    }

    #[test]
    fn key_bytes_match_the_box_keys_endpoint() {
        for name in super::super::sessions::ALLOWED_KEYS {
            match Key::from_name(name) {
                Some(k) => {
                    assert_eq!(Some(k.bytes()), super::super::pty::key_bytes(name), "{name}");
                    assert_eq!(k.name(), name);
                }
                None => assert_eq!(name, "C-c", "only C-c is left out"),
            }
        }
    }

    #[test]
    fn the_real_runner_refuses_every_verb_outside_its_allowed_list() {
        // Mux hosting (the user 11-23) allows spawn, activate-pane, kill-pane, move-pane-to-new-tab and
        // list-clients; everything else stays refused before anything runs.
        let cli = wezpane::RealCli { exe: "/nonexistent/wezterm".into(), timeout: wezpane::CLI_TIMEOUT };
        for verb in ["activate-tab", "set-tab-title", "split-pane", "send-texts", "set-window-title", "rename-workspace"] {
            let e = cli.run_input(Path::new("/x"), &["cli", "--no-auto-start", verb], b"x").unwrap_err();
            assert!(wezpane::surely_unsent(&e) && e.contains("not allowed"), "{verb}: {e}");
        }
        let e = cli.run_input(Path::new("/x"), &["cli", "send-text", "--pane-id", "1"], b"x").unwrap_err();
        assert!(wezpane::surely_unsent(&e), "{e}");
    }

    /// F1: the ids of messages that may have been typed are kept on disk: after a restart a retry
    /// is refused, never typed again.
    #[test]
    fn a_retry_after_a_restart_is_refused_from_the_kept_ids() {
        let r = rig(Sim::default());
        let store = r.home.path().join("state").join("computer-sent.json");
        r.m.set_store(store.clone()).unwrap();
        r.m.send(&id(), &json!({"text": "once only", "client_id": "k7"})).unwrap();
        assert_eq!(settled(&r, "k7").0, "delivered");
        let kept: Value = serde_json::from_slice(&std::fs::read(&store).unwrap()).unwrap();
        assert_eq!((kept["version"].as_u64(), kept["typed"][0]["client_id"].as_str()), (Some(1), Some("k7")), "{kept}");
        let m2 = manager(r.home.path(), r.procs.clone(), r.cli.clone(), HashSet::new(), r.bus.clone());
        m2.set_timing(fast());
        m2.set_store(store).unwrap();
        m2.tick();
        let e = m2.send(&id(), &json!({"text": "once only", "client_id": "k7"})).unwrap_err();
        assert_eq!((e.status, e.code), (409, MAYBE_SENT));
        assert_eq!(r.cli.writes().0, ["once only"]);
    }

    /// Round 3 (P1): an ambiguous copy stays not retryable across a restart, also when its retry
    /// (refused by the user's draft) typed nothing.
    #[test]
    fn an_unsure_copy_stays_kept_across_a_restart_after_its_retry_types_nothing() {
        let r = rig(Sim { record: false, ..Sim::default() });
        let store = r.home.path().join("state").join("computer-sent.json");
        r.m.set_store(store.clone()).unwrap();
        r.m.send(&id(), &json!({"text": "kept", "client_id": "u9"})).unwrap();
        assert_eq!(settled(&r, "u9").0, "failed");
        r.cli.set_text(1, &claude_screen("the user types meanwhile"));
        r.m.send(&id(), &json!({"text": "kept", "client_id": "u9"})).unwrap();
        assert_eq!(settled(&r, "u9").1.as_deref(), Some(wezpane::FAIL_UNCONFIRMED));
        r.cli.set_text(1, &claude_screen(""));
        let m2 = manager(r.home.path(), r.procs.clone(), r.cli.clone(), HashSet::new(), r.bus.clone());
        m2.set_timing(fast());
        m2.set_store(store).unwrap();
        m2.tick();
        let e = m2.send(&id(), &json!({"text": "kept", "client_id": "u9"})).unwrap_err();
        assert_eq!((e.status, e.code), (409, MAYBE_SENT));
        std::thread::sleep(Duration::from_millis(60));
        assert_eq!(r.cli.writes().0, ["kept"]);
    }

    /// F1: a message refused before anything was typed may be sent again with the same id.
    #[test]
    fn a_message_refused_untyped_is_queued_again_on_retry() {
        let r = rig(Sim::default());
        status(&r, "busy");
        r.m.send(&id(), &json!({"text": "later", "client_id": "q2"})).unwrap();
        r.cli.set_text(1, &claude_screen("the user again"));
        status(&r, "idle");
        assert_eq!(settled(&r, "q2").1.as_deref(), Some(DRAFT_TEXT));
        r.cli.set_text(1, &claude_screen(""));
        let reply = r.m.send(&id(), &json!({"text": "later", "client_id": "q2"})).unwrap();
        assert_eq!(reply["message"]["delivery"], "pending", "{reply}");
        assert_eq!(settled(&r, "q2").0, "delivered");
        assert_eq!(r.cli.writes().0, ["later"]);
    }

    /// F1: no record of the id could be kept: nothing is typed.
    #[test]
    fn nothing_is_typed_when_the_id_cannot_be_kept() {
        let r = rig(Sim::default());
        let blocker = r.home.path().join("blocker");
        std::fs::write(&blocker, "").unwrap();
        // The path can't be read (a file where its folder should be): refused up front (F1).
        assert!(r.m.set_store(blocker.join("computer-sent.json")).is_err());
        let e = r.m.send(&id(), &json!({"text": "unkept", "client_id": "n1"})).unwrap_err();
        assert_eq!((e.status, e.code), (409, SEND_NOT_READY));
        assert!(r.cli.writes().0.is_empty(), "nothing typed");
    }

    /// F1: slash commands have no user record: acked by their command record, or by the text
    /// leaving the box; a plain message is never acked that way.
    #[test]
    fn slash_commands_are_acked_by_their_record_or_by_leaving_the_box() {
        let r = rig(Sim::default());
        r.m.send(&id(), &json!({"text": "/compact keep  it short", "client_id": "sl1"})).unwrap();
        assert_eq!(settled(&r, "sl1"), ("delivered".into(), None));
        assert_eq!(r.cli.writes(), (vec!["/compact keep  it short".to_string()], vec![b"\r".to_vec()]));
        let r = rig(Sim { record: false, ..Sim::default() });
        r.m.send(&id(), &json!({"text": "/help", "client_id": "sl2"})).unwrap();
        assert_eq!(settled(&r, "sl2"), ("delivered".into(), None));
        r.m.send(&id(), &json!({"text": "plain", "client_id": "sl3"})).unwrap();
        assert_eq!(settled(&r, "sl3").1.as_deref(), Some(wezpane::FAIL_UNCONFIRMED));
    }

    /// F2: the tab is renamed between the paste and Enter: no Enter.
    #[test]
    fn a_tab_renamed_after_the_paste_gets_no_enter() {
        let r = rig(Sim::default());
        *lock(&r.cli.on_send) = Some(Box::new(|cli: &FakeCli, pane: u64, paste: bool, bytes: &[u8]| {
            if paste {
                cli.set_text(pane, &claude_screen(&String::from_utf8_lossy(bytes)));
                cli.panes(&[(1, "✳ Something else"), (2, "✳ Other")]);
            }
        }));
        r.m.send(&id(), &json!({"text": "moved?", "client_id": "t1"})).unwrap();
        let (d, e) = settled(&r, "t1");
        assert_eq!((d.as_str(), e.as_deref()), ("failed", Some(wezpane::FAIL_NO_ENTER)));
        assert_eq!(r.cli.writes(), (vec!["moved?".to_string()], vec![]));
    }

    /// F2: another Claude in the chat's place (new session id), or WezTerm restarted since the
    /// match: refused before anything is written.
    #[test]
    fn a_new_claude_or_a_restarted_wezterm_is_refused_before_any_write() {
        let r = rig(Sim::default());
        pidfile(r.home.path(), 30852, "0d3c2f6e-1111-4222-8333-444455556666", 5000, json!({}));
        let e = r.m.send(&id(), &json!({"text": "hi"})).unwrap_err();
        assert_eq!((e.status, e.code), (409, TAB_CHANGED));
        assert!(!r.cli.wrote());
        let r = rig(Sim::default());
        r.procs.remove(GUI);
        r.procs.add(GUI, 900, "wezterm-gui.exe", 777);
        let e = r.m.send(&id(), &json!({"text": "hi"})).unwrap_err();
        assert_eq!((e.status, e.code), (409, TAB_CHANGED));
        assert!(!r.cli.wrote());
    }

    /// F3: Claude's placeholder words drawn normally are the user's draft; a screen without styles
    /// can't tell: refused, nothing typed.
    #[test]
    fn placeholder_words_count_as_empty_only_when_drawn_dim() {
        let r = rig(Sim::default());
        r.cli.set_text(1, &claude_screen("Try \"fix lint errors\""));
        let e = r.m.send(&id(), &json!({"text": "hi"})).unwrap_err();
        assert_eq!((e.status, e.code), (409, PC_DRAFT));
        r.cli.set_text(1, &unstyled(&claude_screen("")));
        let e = r.m.send(&id(), &json!({"text": "hi"})).unwrap_err();
        assert_eq!((e.status, e.code), (409, BOX_UNCLEAR));
        // Queued, then the box turns unreadable: failed untyped with a clear text.
        status(&r, "busy");
        r.m.send(&id(), &json!({"text": "later", "client_id": "b1"})).unwrap();
        status(&r, "idle");
        assert_eq!(settled(&r, "b1"), ("failed".into(), Some(BOX_TEXT.into())));
        assert!(!r.cli.wrote());
    }

    /// F4: the box changed after the paste (the user typed too): no Enter.
    #[test]
    fn a_box_that_changes_after_the_paste_gets_no_enter() {
        let r = rig(Sim::default());
        *lock(&r.cli.on_send) = Some(Box::new(|cli: &FakeCli, pane: u64, paste: bool, bytes: &[u8]| {
            if paste {
                cli.set_text(pane, &claude_screen(&format!("{} and the user", String::from_utf8_lossy(bytes))));
            }
        }));
        r.m.send(&id(), &json!({"text": "mine", "client_id": "x2"})).unwrap();
        let (d, e) = settled(&r, "x2");
        assert_eq!((d.as_str(), e.as_deref()), ("failed", Some(wezpane::FAIL_MIXED)));
        assert_eq!(r.cli.writes(), (vec!["mine".to_string()], vec![]));
    }

    /// F4: keys wait for a send typing into the same tab.
    #[test]
    fn keys_wait_for_a_send_typing_into_the_tab() {
        let r = rig(Sim::default());
        let rev = waiting(&r, &tall_dialog("a"))["prompt"]["revision"].as_u64();
        let held = r.m.tabs.acquire(&id(), Duration::ZERO).unwrap();
        let m = r.m.clone();
        let t = std::thread::spawn(move || m.keys_for(&id(), &json!(["Enter"]), rev));
        std::thread::sleep(Duration::from_millis(150));
        assert!(!r.cli.wrote(), "nothing while the tab is held");
        drop(held);
        t.join().unwrap().unwrap();
        assert_eq!(r.cli.writes().1, vec![b"\r".to_vec()]);
    }

    /// F5: a paste marker with the wrong line count is not the message: no Enter.
    #[test]
    fn a_paste_marker_with_the_wrong_line_count_gets_no_enter() {
        let r = rig(Sim::default());
        *lock(&r.cli.on_send) = Some(Box::new(|cli: &FakeCli, pane: u64, paste: bool, _bytes: &[u8]| {
            if paste {
                cli.set_text(pane, &claude_screen("[Pasted text #1 +2 lines]"));
            }
        }));
        r.m.send(&id(), &json!({"text": "a\nb\nc\nd", "client_id": "pm"})).unwrap();
        let (d, e) = settled(&r, "pm");
        assert_eq!((d.as_str(), e.as_deref()), ("failed", Some(wezpane::FAIL_MIXED)));
        assert!(r.cli.writes().1.is_empty());
    }

    /// F6: terminal controls are refused before queueing; CR / CRLF become LF and a multi-line
    /// message goes as one paste.
    #[test]
    fn terminal_controls_are_refused_and_lines_go_as_one_paste() {
        let r = rig(Sim::default());
        for bad in ["red \x1b[31mtext", "bell\x07", "c1 \u{9b}31m", "nul\0"] {
            let e = r.m.send(&id(), &json!({"text": bad})).unwrap_err();
            assert_eq!((e.status, e.code), (400, "bad_text"), "{bad:?}");
        }
        assert!(!r.cli.wrote());
        assert_eq!(r.m.send(&id(), &json!({"text": "x".repeat(10_001)})).unwrap_err().status, 413);
        r.m.send(&id(), &json!({"text": "line one\r\nline two\rline three\tend", "client_id": "ml"})).unwrap();
        assert_eq!(settled(&r, "ml"), ("delivered".into(), None));
        let sends = lock(&r.cli.sends).clone();
        assert_eq!(sends.len(), 2, "{sends:?}");
        assert_eq!(String::from_utf8_lossy(&sends[0].2), "line one\nline two\nline three\tend");
    }

    /// F7: keys only on a fresh read of the same dialog; after a key that closes it the rest go
    /// only while a dialog is still there.
    #[test]
    fn keys_need_the_same_dialog_on_screen_now() {
        let r = rig(Sim::default());
        let card = " Something new Claude draws\n\n   ...\n";
        waiting(&r, card);
        r.cli.set_text(1, &claude_screen(""));
        let e = r.m.keys(&id(), &json!(["1"])).unwrap_err();
        assert_eq!((e.status, e.code), (409, "stale_prompt"));
        let e = r.m.keys(&id(), &json!(["Escape"])).unwrap_err();
        assert_eq!((e.status, e.code), (409, "stale_prompt"), "no Esc into the user's box");
        assert!(!r.cli.wrote());
        // The rest of the keys after one that closed the dialog: only into that same dialog (not
        // the box, not the dialog Claude drew next).
        for next in [claude_screen(""), tall_dialog("b")] {
            let r = rig(Sim::default());
            let rev = waiting(&r, &tall_dialog("a"))["prompt"]["revision"].as_u64();
            *lock(&r.cli.on_send) = Some(Box::new(move |cli: &FakeCli, pane: u64, _paste: bool, bytes: &[u8]| {
                if bytes == b"\r" {
                    cli.set_text(pane, &next);
                }
            }));
            let e = r.m.keys_for(&id(), &json!(["Enter", "1", "Enter"]), rev).unwrap_err();
            assert_eq!((e.status, e.code), (409, "prompt_changed"));
            assert_eq!(r.cli.writes().1, vec![b"\r".to_vec()], "the rest were not pressed");
        }
    }

    /// fx-send2 F1: a kept-ids file that is there but unreadable or malformed refuses every PC
    /// send (as the kill switch), is never written over, and nothing is typed.
    #[test]
    fn fxs2_f1_a_bad_kept_ids_file_refuses_pc_sends_and_stays_as_it_is() {
        for bad in [&b"{not json"[..], b"", b"{\"version\":1}", b"{\"version\":1,\"typed\":[{\"chat\":1}]}", b"[]"] {
            let r = rig(Sim::default());
            let store = r.home.path().join("state").join("computer-sent.json");
            std::fs::create_dir_all(store.parent().unwrap()).unwrap();
            std::fs::write(&store, bad).unwrap();
            let _ = r.m.set_store(store.clone());
            let e = r.m.send(&id(), &json!({"text": "hello", "client_id": "b1"})).unwrap_err();
            assert_eq!((e.status, e.code), (409, "computer_send_not_ready"), "{:?}", String::from_utf8_lossy(bad));
            let e = r.m.send(&id(), &json!({"text": "hello"})).unwrap_err();
            assert_eq!(e.code, "computer_send_not_ready");
            std::thread::sleep(Duration::from_millis(150));
            assert_eq!(std::fs::read(&store).unwrap(), bad, "kept as it was");
            assert_eq!(r.cli.writes(), (vec![], vec![]), "nothing typed");
        }
        // A directory where the file should be: unreadable, refused too.
        let r = rig(Sim::default());
        let store = r.home.path().join("computer-sent.json");
        std::fs::create_dir_all(&store).unwrap();
        let _ = r.m.set_store(store.clone());
        assert_eq!(r.m.send(&id(), &json!({"text": "hello", "client_id": "b2"})).unwrap_err().code, "computer_send_not_ready");
        assert!(r.cli.writes().0.is_empty());
    }

    /// fx-send2 F1: no file yet is a first run: sends work and the id is kept (atomically, no
    /// temp left behind); a write that can't be kept types nothing.
    #[test]
    fn fxs2_f1_a_missing_kept_ids_file_is_a_first_run() {
        let r = rig(Sim::default());
        let store = r.home.path().join("state").join("computer-sent.json");
        let _ = r.m.set_store(store.clone());
        r.m.send(&id(), &json!({"text": "first", "client_id": "m1"})).unwrap();
        assert_eq!(settled(&r, "m1").0, "delivered");
        let kept: Value = serde_json::from_slice(&std::fs::read(&store).unwrap()).unwrap();
        assert_eq!(kept["typed"][0]["client_id"], "m1");
        assert!(!store.with_extension("json.tmp").exists());
        // The temp name taken by a directory: the id can't be kept, so nothing is typed.
        let r = rig(Sim::default());
        let store = r.home.path().join("state").join("computer-sent.json");
        let _ = r.m.set_store(store.clone());
        std::fs::create_dir_all(store.with_extension("json.tmp")).unwrap();
        r.m.send(&id(), &json!({"text": "unkept", "client_id": "m2"})).unwrap();
        assert_eq!(settled(&r, "m2").0, "failed");
        assert!(r.cli.writes().0.is_empty(), "nothing typed");
    }

    #[test]
    fn ambiguous_paste_followed_by_identical_hand_typed_draft_stays_unconfirmed() {
        let r = rig(Sim { paste_shows: false, ..Sim::default() });
        let body = json!({"text": "same text", "client_id": "p1"});
        r.cli.fail_next_write.store(true, Ordering::SeqCst);
        r.m.send(&id(), &body).unwrap();
        assert_eq!(settled(&r, "p1"), ("failed".into(), Some(wezpane::FAIL_UNCONFIRMED.into())));
        r.cli.set_text(1, &claude_screen("same text")); // the user typed it after the failed write
        let again = r.m.send(&id(), &body).unwrap();
        assert_eq!(again["message"]["delivery"], "pending", "{again}");
        assert_eq!(settled(&r, "p1"), ("failed".into(), Some(wezpane::FAIL_UNCONFIRMED.into())));
        assert_eq!(r.cli.writes(), (vec!["same text".into()], vec![]), "one paste attempt and no Enter");
    }

    const LONG_PASTE: &str = "line one\nline two\nline three\nline four";
    const LIVE_MARKER: &str = "[Pasted text #1 +3 lines]";

    fn paste_marker_screen(marker: &str) -> String {
        format!("{}\n  \x1b[2mpaste again to expand\x1b[22m", claude_screen(marker))
    }

    /// A successful paste draws a live marker and the next Enter has an ambiguous result.
    fn unconfirmed_paste_with_marker() -> Rig {
        let r = rig(Sim { swallow_enters: 1, ..Sim::default() });
        let mut sim_send = lock(&r.cli.on_send).take().unwrap();
        *lock(&r.cli.on_send) = Some(Box::new(move |cli, pane, paste, bytes| {
            sim_send(cli, pane, paste, bytes);
            if paste {
                cli.set_text(pane, &paste_marker_screen(LIVE_MARKER));
                cli.fail_next_write.store(true, Ordering::SeqCst);
            }
        }));
        r.m.send(&id(), &json!({"text": LONG_PASTE, "client_id": "p2"})).unwrap();
        assert_eq!(settled(&r, "p2"), ("failed".into(), Some(wezpane::FAIL_UNCONFIRMED.into())));
        r
    }

    #[test]
    fn retry_with_original_live_paste_marker_sends_enter_only() {
        let r = unconfirmed_paste_with_marker();
        r.m.send(&id(), &json!({"text": LONG_PASTE, "client_id": "p2"})).unwrap();
        assert_eq!(settled(&r, "p2").0, "delivered");
        assert_eq!(r.cli.writes(), (vec![LONG_PASTE.into()], vec![b"\r".to_vec(), b"\r".to_vec()]));
    }

    #[test]
    fn retry_with_missing_or_replaced_live_paste_marker_stays_unconfirmed() {
        let transcript_hint = claude_screen(LIVE_MARKER).replace("⏺ hi from pc", "  paste again to expand");
        for screen in [claude_screen(LONG_PASTE), claude_screen(LIVE_MARKER), transcript_hint,
                       paste_marker_screen("[Pasted text #2 +3 lines]")] {
            let r = unconfirmed_paste_with_marker();
            r.cli.set_text(1, &screen);
            r.m.send(&id(), &json!({"text": LONG_PASTE, "client_id": "p2"})).unwrap();
            assert_eq!(settled(&r, "p2"), ("failed".into(), Some(wezpane::FAIL_UNCONFIRMED.into())), "{screen}");
            assert_eq!(r.cli.writes(), (vec![LONG_PASTE.into()], vec![b"\r".to_vec()]), "{screen}");
        }
    }

    /// 1.9.2 P2-a: the retry proof against live pc screens (Claude Code 2.1.330): the paste draws
    /// the live marker with its hint; Enter-only goes only while the same marker still has its hint
    /// (seen 1-5 s after a paste, gone by 15 s), never on an expired hint, a hand-typed marker or
    /// the next paste's marker.
    #[test]
    fn live_screens_retry_proof() {
        const LINES5: &str = "five line paste row 1\nfive line paste row 2\nfive line paste row 3\nfive line paste row 4\nfive line paste row 5";
        let ambiguous = || {
            let r = rig(Sim { swallow_enters: 1, ..Sim::default() });
            let mut sim_send = lock(&r.cli.on_send).take().unwrap();
            *lock(&r.cli.on_send) = Some(Box::new(move |cli, pane, paste, bytes| {
                sim_send(cli, pane, paste, bytes);
                if paste {
                    cli.set_text(pane, &pane_fixture("none_live_marker1_120.txt"));
                    cli.fail_next_write.store(true, Ordering::SeqCst);
                }
            }));
            r.m.send(&id(), &json!({"text": LINES5, "client_id": "lv"})).unwrap();
            assert_eq!(settled(&r, "lv"), ("failed".into(), Some(wezpane::FAIL_UNCONFIRMED.into())));
            r
        };
        let r = ambiguous();
        r.cli.set_text(1, &pane_fixture("none_live_marker_hint_5s_120.txt"));
        r.m.send(&id(), &json!({"text": LINES5, "client_id": "lv"})).unwrap();
        assert_eq!(settled(&r, "lv").0, "delivered");
        assert_eq!(r.cli.writes(), (vec![LINES5.into()], vec![b"\r".to_vec(), b"\r".to_vec()]));
        for screen in ["none_live_marker_hint_gone_15s_120.txt", "none_live_typed_marker_120.txt", "none_live_marker2_after_clear_120.txt", "none_live_marker_pasted_twice_120.txt"] {
            let r = ambiguous();
            r.cli.set_text(1, &pane_fixture(screen));
            r.m.send(&id(), &json!({"text": LINES5, "client_id": "lv"})).unwrap();
            assert_eq!(settled(&r, "lv"), ("failed".into(), Some(wezpane::FAIL_UNCONFIRMED.into())), "{screen}");
            assert_eq!(r.cli.writes(), (vec![LINES5.into()], vec![b"\r".to_vec()]), "{screen}: no second Enter");
        }
    }

    /// fx-send2 F2: a retry of a copy that may have been typed is never typed again, whatever the
    /// wait: an empty box and no record = `unconfirmed` again; its record (late) = delivered.
    #[test]
    fn fxs2_f2_a_retry_of_a_copy_that_may_have_been_typed_is_never_pasted() {
        let r = rig(Sim { record: false, ..Sim::default() });
        r.m.send(&id(), &json!({"text": "lost?", "client_id": "l1"})).unwrap();
        assert_eq!(settled(&r, "l1").1.as_deref(), Some(wezpane::FAIL_UNCONFIRMED));
        sim(&r.cli, 1, r.home.path(), S1, Sim::default()); // from now on Claude records what it takes
        let again = r.m.send(&id(), &json!({"text": "lost?", "client_id": "l1"})).unwrap();
        assert_eq!(again["message"]["delivery"], "pending", "{again}");
        assert_eq!(settled(&r, "l1").1.as_deref(), Some(wezpane::FAIL_UNCONFIRMED));
        std::thread::sleep(Duration::from_millis(400));
        assert_eq!(r.cli.writes(), (vec!["lost?".to_string()], vec![b"\r".to_vec()]), "never typed or entered again");
        append(r.home.path(), S1, &[user(S1, "lost?", "2026-11-23T03:30:00.000Z")]);
        r.m.send(&id(), &json!({"text": "lost?", "client_id": "l1"})).unwrap();
        assert_eq!(settled(&r, "l1").0, "delivered");
        assert_eq!(r.cli.writes().0.len(), 1);
    }

    /// fx-send2 F2: no Enter for a retry unless the box shows exactly its text: more text, or a
    /// collapsed paste marker (nothing proves whose paste it is) = `unconfirmed`, nothing pressed.
    #[test]
    fn fxs2_f2_a_retry_never_presses_enter_on_a_box_that_is_not_exactly_its_text() {
        for (text, screen) in [("enter lost", "enter lost and more"), ("line one\nline two", "[Pasted text #1 +1 lines]")] {
            let r = rig(Sim { swallow_enters: 1, ..Sim::default() });
            r.m.send(&id(), &json!({"text": text, "client_id": "x1"})).unwrap();
            assert_eq!(settled(&r, "x1").0, "failed");
            r.cli.set_text(1, &claude_screen(screen));
            let again = r.m.send(&id(), &json!({"text": text, "client_id": "x1"})).unwrap();
            assert_eq!(again["message"]["delivery"], "pending", "{screen}: {again}");
            assert_eq!(settled(&r, "x1").1.as_deref(), Some(wezpane::FAIL_UNCONFIRMED), "{screen}");
            assert_eq!(r.cli.writes(), (vec![text.to_string()], vec![b"\r".to_vec()]), "{screen}");
        }
    }

    /// fx-send2 F3: the paste lands on this screen instead of what the sim draws.
    fn paste_shows_as(r: &Rig, rows: fn(&str) -> Vec<String>) {
        *lock(&r.cli.on_send) = Some(Box::new(move |cli: &FakeCli, pane: u64, paste: bool, bytes: &[u8]| {
            if paste && pane == 1 {
                let shown = rows(&String::from_utf8_lossy(bytes));
                cli.set_text(1, &claude_rows(&shown.iter().map(String::as_str).collect::<Vec<_>>()));
            }
        }));
    }

    /// fx-send2 F3: blanks the user left in the box (get-text can't show them, so the box looked
    /// empty) with the paste after them are not "exactly the text": no Enter, the text stays.
    #[test]
    fn fxs2_f3_blanks_in_the_box_before_the_paste_get_no_enter() {
        let r = rig(Sim::default());
        r.cli.set_text(1, &claude_rows(&["❯"]));
        paste_shows_as(&r, |t| vec![format!("❯    {t}")]);
        r.m.send(&id(), &json!({"text": "hello", "client_id": "w1"})).unwrap();
        assert_eq!(settled(&r, "w1").0, "failed");
        assert_eq!(r.cli.writes(), (vec!["hello".to_string()], vec![]), "no Enter");
    }

    /// fx-send2 F3: a box holding only line breaks is not empty: nothing is pasted into it.
    #[test]
    fn fxs2_f3_a_box_holding_only_line_breaks_is_not_empty() {
        let r = rig(Sim::default());
        r.cli.set_text(1, &claude_rows(&["❯", "", ""]));
        let e = r.m.send(&id(), &json!({"text": "hello", "client_id": "w2"})).unwrap_err();
        assert_eq!(e.code, "pc_draft", "refused up front: the box holds a draft");
        assert_eq!(r.cli.writes(), (vec![], vec![]), "nothing typed");
    }

    /// fx-send2 F3: a row break where an 80-column box would not wrap is a line break, not a wrap:
    /// no Enter. A real wrap (the next word did not fit) is the text.
    #[test]
    fn fxs2_f3_a_row_break_counts_as_a_wrap_only_where_the_width_wraps() {
        let r = rig(Sim::default());
        paste_shows_as(&r, |_| vec!["❯ run the".into(), "  tests".into()]);
        r.m.send(&id(), &json!({"text": "run the tests", "client_id": "w3"})).unwrap();
        assert_eq!(settled(&r, "w3").0, "failed");
        assert_eq!(r.cli.writes().1.len(), 0, "no Enter");
        let long = (1..=15).map(|i| format!("word{i:02}")).collect::<Vec<_>>().join(" "); // 104 characters
        for (cols, delivered) in [(Some(80), true), (None, false)] {
            let r = rig(Sim::default());
            r.cli.panes_cols(&[(1, "✳ Home Hub fixes"), (2, "✳ Other")], cols);
            r.m.tick();
            sim(&r.cli, 1, r.home.path(), S1, Sim::default());
            paste_shows_as(&r, |t| {
                let (a, b) = t.split_at(76); // "word01 … word11" (76), then the next word did not fit
                vec![format!("❯ {}", a.trim_end()), format!("  {}", b.trim_start())]
            });
            let sim_enter = r.cli.clone();
            let mut on = lock(&sim_enter.on_send).take().unwrap();
            let home = r.home.path().to_path_buf();
            *lock(&r.cli.on_send) = Some(Box::new(move |cli: &FakeCli, pane: u64, paste: bool, bytes: &[u8]| {
                if !paste && bytes == b"\r" {
                    append(&home, S1, &[user(S1, &(1..=15).map(|i| format!("word{i:02}")).collect::<Vec<_>>().join(" "), "2026-11-23T03:20:00.000Z")]);
                    cli.set_text(1, &claude_screen(""));
                    return;
                }
                on(cli, pane, paste, bytes)
            }));
            r.m.send(&id(), &json!({"text": long, "client_id": "w4"})).unwrap();
            let want = if delivered { "delivered" } else { "failed" };
            assert_eq!(settled(&r, "w4").0, want, "cols {cols:?}");
            assert_eq!(r.cli.writes().1.len(), usize::from(delivered), "cols {cols:?}: Enter only where the wrap is proven");
        }
    }

    /// fx-send2 F3: the exact compare, row by row.
    #[test]
    fn fxs2_f3_the_exact_compare() {
        let shows = |rows: &[&str], sent: &str, cols: Option<usize>, marker: bool| read_box_pc(&claude_rows(rows), Some(sent), cols, marker) == BoxView::Shows;
        assert!(shows(&["❯ hello"], "hello", Some(80), false));
        assert!(shows(&["❯\u{a0}hello"], "hello", None, false), "NBSP after the prompt");
        assert!(!shows(&["❯  hello"], "hello", Some(80), false), "a blank before it");
        assert!(!shows(&["❯ hello", ""], "hello", Some(80), false), "a blank row after it");
        assert!(!shows(&["❯ hello", "  "], "hello", Some(80), false));
        assert!(shows(&["❯ a", "    b"], "a\n  b", Some(80), false), "indent of a sent line kept");
        assert!(!shows(&["❯ a", "  b"], "a\n  b", Some(80), false));
        assert!(!shows(&["❯ a", "", "  b"], "a\nb", Some(80), false), "an added line");
        assert!(shows(&["❯ [Pasted text #3 +2 lines]"], "a\nb\nc", Some(80), true));
        assert!(!shows(&["❯ [Pasted text #3 +2 lines]"], "a\nb\nc", Some(80), false), "a marker only after an empty box");
        assert!(!shows(&["❯ [Pasted text #3 +2 lines]", "  [Pasted text #4 +2 lines]"], "a\nb\nc", Some(80), true));
        assert!(!shows(&["❯  [Pasted text #3 +2 lines]"], "a\nb\nc", Some(80), true));
        assert!(!shows(&["❯ x[Pasted text #3 +2 lines]"], "a\nb\nc", Some(80), true));
        assert!(shows(&["! ls -la"], "!ls -la", Some(80), false), "bash mode");
        let long = "x".repeat(76) + "yy"; // hard wrap of one long word at 76 columns (80 - 4, live)
        assert!(shows(&[&format!("❯ {}", &long[..76]), "  yy"], &long, Some(80), false));
        assert!(!shows(&[&format!("❯ {}", &long[..60]), &format!("  {}", &long[60..])], &long, Some(80), false), "broken short of the width");
        assert!(!shows(&[&format!("❯ {}", &long[..77]), "  y"], &long, Some(80), false), "wider than Claude draws");
        assert!(!shows(&[&format!("❯ {}", &long[..76]), "  yy"], &long, None, false), "width unknown");
    }

    /// fx-send2 F4: a write goes only to the mux pane id the discovery pass bound; another mux
    /// pane with the chat's title is never picked instead (red before F4: typed into pane 130).
    #[test]
    fn fxs2_f4_a_write_goes_only_to_the_mux_pane_bound_at_discovery() {
        let r = rig(Sim::default());
        std::fs::write(wezpane::wez_dir(r.home.path()).join("sock"), "").unwrap();
        lock(&r.cli.mux_ids).extend([(1, 116), (2, 117)]);
        r.m.tick();
        // The mux pane went; a new one (id 130) shows the same title.
        lock(&r.cli.mux_ids).insert(1, 130);
        let e = r.m.send(&id(), &json!({"text": "not there", "client_id": "f4a"})).unwrap_err();
        // (write_target's pane_gone; the API answers both with tab_changed, as before.)
        assert_eq!((e.status, e.code), (409, TAB_CHANGED), "{}", e.message);
        // The bound id names another tab now, and the title moved to a new pane.
        lock(&r.cli.mux_ids).extend([(1, 130), (2, 116)]);
        let e = r.m.send(&id(), &json!({"text": "not there", "client_id": "f4b"})).unwrap_err();
        assert_eq!((e.status, e.code), (409, TAB_CHANGED));
        assert!(!r.cli.wrote());
    }

    /// 1.9.2 F4: a later discovery pass never rebinds a chat to another mux pane by its title alone
    /// while the same mux serves: the first bound id sticks (read-only until that pane shows the
    /// chat's title again). Red before: the next pass bound pane 130 and the message was typed.
    #[test]
    fn f4_a_later_pass_keeps_the_first_mux_pane() {
        let r = rig(Sim::default());
        std::fs::write(wezpane::wez_dir(r.home.path()).join("sock"), "").unwrap();
        lock(&r.cli.mux_ids).extend([(1, 116), (2, 117)]);
        r.m.tick();
        // Mux pane 116 now shows the other tab; a new mux pane 130 has the chat's title.
        lock(&r.cli.mux_ids).extend([(1, 130), (2, 116)]);
        r.m.tick();
        let e = r.m.send(&id(), &json!({"text": "not there", "client_id": "f4p"})).unwrap_err();
        assert_eq!((e.status, e.code), (409, READ_ONLY), "{}", e.message);
        assert!(!r.cli.wrote());
        // Pane 116 shows the chat again: writable again, into 116.
        lock(&r.cli.mux_ids).extend([(1, 116), (2, 117)]);
        r.m.tick();
        r.m.send(&id(), &json!({"text": "back", "client_id": "f4q"})).unwrap();
        assert_eq!(settled(&r, "f4q").0, "delivered");
        assert!(lock(&r.cli.sends).iter().all(|(sock, args, _)| sock == "sock" && args.contains(&"116".to_string())));
    }

    /// 1.9.2 F4 follow-up: the user reopens the chat (`claude --resume`, same session id) in a new pane
    /// before a pass saw it gone. The pin was the old Claude process's pane; the new process is
    /// bound afresh, by the same rules as a first binding: read-only while the title is on two
    /// panes, writable into the new pane once it alone shows it. Red before: read-only for good.
    #[test]
    fn f4_a_chat_reopened_in_a_new_pane_is_writable_again() {
        let r = rig(Sim::default());
        std::fs::remove_file(r.home.path().join(".claude-2").join("sessions").join("30852.json")).unwrap();
        r.procs.remove(30852);
        r.procs.remove(30853);
        r.procs.chat(40000, 6000);
        pidfile(r.home.path(), 40000, S1, 6000, json!({"startedAt": 1795229600000u64}));
        // The old pane still shows the title next to the new one: ambiguous, read-only.
        r.cli.panes(&[(1, "✳ Home Hub fixes"), (3, "✳ Home Hub fixes"), (2, "✳ Other")]);
        sim(&r.cli, 3, r.home.path(), S1, Sim::default());
        r.m.tick();
        let e = r.m.send(&id(), &json!({"text": "not yet", "client_id": "f4r"})).unwrap_err();
        assert_eq!((e.status, e.code), (409, READ_ONLY), "{}", e.message);
        assert!(!r.cli.wrote());
        // The old pane is closed: the new pane alone has the title, so it is bound and typed into.
        r.cli.panes(&[(3, "✳ Home Hub fixes"), (2, "✳ Other")]);
        r.m.tick();
        r.m.send(&id(), &json!({"text": "back again", "client_id": "f4s"})).unwrap();
        assert_eq!(settled(&r, "f4s").0, "delivered");
        let sends = lock(&r.cli.sends).clone();
        assert!(!sends.is_empty() && sends.iter().all(|(_, args, _)| args.contains(&"3".to_string())), "{sends:?}");
    }

    /// 1.9.2 F4: the same Claude process (same pid and start) keeps its pin across passes.
    #[test]
    fn f4_the_pin_holds_for_the_same_process() {
        let r = rig(Sim::default());
        r.cli.panes(&[(3, "✳ Home Hub fixes"), (2, "✳ Other")]);
        sim(&r.cli, 3, r.home.path(), S1, Sim::default());
        r.m.tick();
        let e = r.m.send(&id(), &json!({"text": "not there", "client_id": "f4t"})).unwrap_err();
        assert_eq!((e.status, e.code), (409, READ_ONLY), "{}", e.message);
        assert!(!r.cli.wrote());
    }

    /// fx-send2 F4: the bound pane must still be in the folder it was in when it was bound (`cwd`
    /// as `cli list` gives it), else nothing is written (red before F4: typed).
    #[test]
    fn fxs2_f4_a_pane_whose_folder_changed_is_not_written() {
        let r = rig(Sim::default());
        r.m.tick();
        let moved = lock(&r.cli.list).replace("file:///C:/Users/User/Desktop", "file:///C:/Users/User/Other");
        *lock(&r.cli.list) = moved;
        let e = r.m.send(&id(), &json!({"text": "hi", "client_id": "f4c"})).unwrap_err();
        assert_eq!((e.status, e.code), (409, TAB_CHANGED));
        assert!(!r.cli.wrote());
        r.m.tick();
        r.m.send(&id(), &json!({"text": "hi", "client_id": "f4d"})).unwrap();
        assert_eq!(settled(&r, "f4d").0, "delivered", "bound again by the next pass");
    }

    /// fx-send2 F5: Esc goes only when a fresh read shows Claude's live working row right above
    /// the box (or a dialog): the words in the user's draft, in the transcript, or anywhere else on the
    /// screen never count, whatever the cached state says (red before F5: Esc pressed).
    #[test]
    fn fxs2_f5_esc_needs_the_live_working_row_above_the_box() {
        let r = rig(Sim::default());
        status(&r, "busy");
        r.m.tick();
        // the user's draft says it.
        r.cli.set_text(1, &claude_screen("esc to interrupt"));
        assert_eq!(r.m.interrupt(&id()).unwrap_err().code, PC_IDLE);
        assert_eq!(r.m.keys(&id(), &json!(["Escape"])).unwrap_err().code, "stale_prompt");
        // A transcript row says it, right above the box.
        let said = claude_screen("").replace("⏺ hi from pc", "⏺ Tip: press esc to interrupt (Working… 3s)");
        r.cli.set_text(1, &said);
        assert_eq!(r.m.interrupt(&id()).unwrap_err().code, PC_IDLE);
        // An old spinner row higher up, with the transcript after it.
        let old = claude_working("").replace("\n\n\x1b[38;5;244m", "\n⏺ done\n\n\x1b[38;5;244m");
        r.cli.set_text(1, &old);
        assert_eq!(r.m.interrupt(&id()).unwrap_err().code, PC_IDLE);
        assert!(!r.cli.wrote(), "no key pressed");
        // The live row (a todo list under it is fine).
        let todo = claude_working("").replace("esc to interrupt)\n", "esc to interrupt)\n  ⎿  ☐ write the tests\n");
        r.cli.set_text(1, &todo);
        r.m.interrupt(&id()).unwrap();
        assert_eq!(lock(&r.cli.sends).len(), 1);
    }

    #[test]
    fn esc_is_refused_when_the_working_row_disappears_before_the_write() {
        let r = rig(Sim::default());
        status(&r, "busy");
        r.m.tick();
        let work_then_draft = || {
            r.cli.set_text(1, &claude_working(""));
            lock(&r.cli.delay).insert(1, (1, claude_screen("the user's draft")));
        };
        work_then_draft();
        assert_eq!(r.m.interrupt(&id()).unwrap_err().code, PC_IDLE);
        work_then_draft();
        assert_eq!(r.m.keys(&id(), &json!(["Escape"])).unwrap_err().code, "stale_prompt");
        assert!(!r.cli.wrote());
    }

    // ------------------------------------------------------------------ WP-B: hook records + inbox

    use super::super::registry::HookRegistry;

    /// Claude's inbox, faked: records every post and answers `reply` (None = Ok); on Ok it plays
    /// Claude: the enqueue record, then the peer user record (PROTOCOL.md §2, idle case).
    struct FakeInbox {
        posts: Mutex<Vec<(String, String)>>,
        reply: Option<PostError>,
        home: PathBuf,
    }

    impl super::super::inbox::Inbox for FakeInbox {
        fn post(&self, socket: &str, token: &str, sid: &str, text: &str, msg_id: &str) -> Result<(), PostError> {
            assert!(super::super::inbox::valid_pipe_name(socket) && token == "tok", "the record's socket and token");
            lock(&self.posts).push((text.to_owned(), msg_id.to_owned()));
            if let Some(e) = &self.reply {
                return Err(e.clone());
            }
            let wrapped = format!("Another Claude session sent a message:\n{text}\n\nThis came from another Claude session — not typed by your user.");
            append(&self.home, sid, &[
                json!({"type": "queue-operation", "operation": "enqueue", "timestamp": "2026-11-24T02:41:57.236Z", "sessionId": sid, "content": text}),
                json!({"type": "user", "uuid": format!("p-{msg_id}"), "timestamp": "2026-11-24T02:41:58.000Z", "sessionId": sid, "isMeta": true,
                       "promptSource": "system", "turnOrigin": "peer", "origin": {"kind": "peer", "from": "pc-agent"},
                       "message": {"role": "user", "content": wrapped}}),
            ]);
            Ok(())
        }
    }

    /// The rig with a mux (GUI pane 1 = mux 116, GUI 2 = mux 117), a hook record dir and a fake
    /// inbox wired in.
    fn inbox_rig(reply: Option<PostError>) -> (Rig, Arc<FakeInbox>, Arc<HookRegistry>) {
        let r = rig(Sim::default());
        std::fs::write(wezpane::wez_dir(r.home.path()).join("sock"), "").unwrap();
        lock(&r.cli.mux_ids).extend([(1, 116), (2, 117)]);
        let inbox = Arc::new(FakeInbox { posts: Mutex::new(Vec::new()), reply, home: r.home.path().to_path_buf() });
        let registry = Arc::new(HookRegistry::new(r.home.path().join("records")));
        r.m.set_inbox(InboxLink { inbox: inbox.clone(), registry: registry.clone(), procs: r.procs.clone() });
        (r, inbox, registry)
    }

    /// The SessionStart hook's record of S1: Claude `pid` created at `start`, in mux pane `pane`.
    fn record(reg: &HookRegistry, pid: u32, start: u64, pane: u64) {
        reg.write(&super::super::registry::tests::rec(S1, pid, Some(start), Some(pane))).unwrap();
    }

    fn get_texts(r: &Rig, from: usize) -> Vec<Vec<String>> {
        lock(&r.cli.calls)[from..].iter().filter(|c| c.iter().any(|a| a == "get-text")).cloned().collect()
    }

    // WP-B (4): a PC chat with a live record gets the message through Claude's inbox: its box is
    // never read (the user's draft there can't refuse it with pc_draft), nothing is typed, it is posted
    // once with its client id and turns delivered on its transcript record, shown once.
    #[test]
    fn a_pc_chat_with_a_record_is_posted_without_reading_its_box() {
        let (r, inbox, reg) = inbox_rig(None);
        record(&reg, 30852, 5000, 116);
        r.m.tick();
        r.cli.set_text(1, &claude_screen("half typed by the user"));
        let from = lock(&r.cli.calls).len();
        r.m.send(&id(), &json!({"text": "run the tests", "client_id": "ib1"})).unwrap();
        assert_eq!(settled(&r, "ib1"), ("delivered".into(), None));
        assert_eq!(*lock(&inbox.posts), [("run the tests".to_owned(), "ib1".to_owned())]);
        assert!(get_texts(&r, from).is_empty(), "the box was read: {:?}", get_texts(&r, from));
        assert!(!r.cli.wrote(), "nothing typed: {:?}", lock(&r.cli.sends));
        let msgs = r.m.messages(&id()).unwrap();
        let rows: Vec<&Value> = msgs.iter().filter(|m| m["text"] == "run the tests").collect();
        assert_eq!(rows.len(), 1, "{msgs:?}");
        assert_eq!((rows[0]["client_id"].as_str(), rows[0]["delivery"].as_str()), (Some("ib1"), Some("delivered")));
        // A replay of the same client_id is the same message: never a second post.
        r.m.send(&id(), &json!({"text": "run the tests", "client_id": "ib1"})).unwrap();
        std::thread::sleep(Duration::from_millis(100));
        assert_eq!(lock(&inbox.posts).len(), 1);
    }

    // WP-B (2): a post refused before any byte (`Unsent`) is typed instead, exactly once (one
    // paste, one Enter), into the record's pane.
    #[test]
    fn an_unsent_post_is_typed_exactly_once() {
        let (r, inbox, reg) = inbox_rig(Some(PostError::Unsent("connect: refused".into())));
        record(&reg, 30852, 5000, 116);
        r.m.tick();
        r.m.send(&id(), &json!({"text": "type me", "client_id": "ib2"})).unwrap();
        assert_eq!(settled(&r, "ib2"), ("delivered".into(), None));
        assert_eq!(*lock(&inbox.posts), [("type me".to_owned(), "ib2".to_owned())]);
        let (pastes, keys) = r.cli.writes();
        assert_eq!((pastes, keys), (vec!["type me".to_owned()], vec![b"\r".to_vec()]));
        assert!(lock(&r.cli.sends).iter().all(|(sock, args, _)| sock == "sock" && args.contains(&"116".to_string())));
    }

    // WP-B: a record whose pid now runs another process (other creation time), or of another
    // live Claude than the chat's, is never posted to (nor binds the chat): typed by its title.
    #[test]
    fn a_record_whose_claude_is_gone_or_another_is_never_posted_to() {
        let (r, inbox, reg) = inbox_rig(None);
        record(&reg, 30852, 4999, 117);
        r.m.tick();
        r.m.send(&id(), &json!({"text": "typed instead", "client_id": "ib3"})).unwrap();
        assert_eq!(settled(&r, "ib3"), ("delivered".into(), None));
        r.procs.add(31000, 900, "claude.exe", 7000);
        record(&reg, 31000, 7000, 117);
        r.m.tick();
        r.m.send(&id(), &json!({"text": "typed again", "client_id": "ib3b"})).unwrap();
        assert_eq!(settled(&r, "ib3b"), ("delivered".into(), None));
        assert!(lock(&inbox.posts).is_empty(), "{:?}", lock(&inbox.posts));
        let sends = lock(&r.cli.sends).clone();
        assert!(sends.iter().all(|(sock, args, _)| sock == "sock" && args.contains(&"116".to_string())), "the title's pane, never the record's: {sends:?}");
    }

    // WP-B: a live record binds the chat to its own pane even where the title map points at
    // another one; typed text (a slash command) goes there only.
    #[test]
    fn a_record_naming_another_pane_than_the_title_map_binds_by_the_record() {
        let (r, inbox, reg) = inbox_rig(None);
        record(&reg, 30852, 5000, 117);
        sim(&r.cli, 2, r.home.path(), S1, Sim::default());
        r.m.tick();
        r.m.send(&id(), &json!({"text": "/compact", "client_id": "ib4"})).unwrap();
        assert_eq!(settled(&r, "ib4").0, "delivered");
        assert!(lock(&inbox.posts).is_empty(), "slash commands are typed, never posted");
        let sends = lock(&r.cli.sends).clone();
        assert!(!sends.is_empty() && sends.iter().all(|(sock, args, _)| sock == "sock" && args.contains(&"117".to_string())), "{sends:?}");
    }

    // inbox-now (1): while Claude works on the PC, messages with a live record are posted at once
    // (Claude queues them like text typed mid-turn), in order, each delivered by its enqueue record;
    // nothing waits for idle and nothing is typed.
    #[test]
    fn inbox_now_a_pc_chat_posts_mid_turn_without_waiting_for_idle() {
        let (r, inbox, reg) = inbox_rig(None);
        record(&reg, 30852, 5000, 116);
        status(&r, "busy");
        r.m.tick();
        r.m.send(&id(), &json!({"text": "also check the logs", "client_id": "n1"})).unwrap();
        r.m.send(&id(), &json!({"text": "and the tests", "client_id": "n2"})).unwrap();
        assert_eq!(settled(&r, "n1"), ("delivered".into(), None));
        assert_eq!(settled(&r, "n2"), ("delivered".into(), None));
        let posts: Vec<String> = lock(&inbox.posts).iter().map(|(t, _)| t.clone()).collect();
        assert_eq!(posts, ["also check the logs", "and the tests"], "once each, in order, while busy");
        assert!(!r.cli.wrote(), "nothing typed: {:?}", lock(&r.cli.sends));
    }

    // inbox-now (2): a slash command is typed, never posted, so it still waits for idle.
    #[test]
    fn inbox_now_a_pc_chat_command_still_waits_for_idle() {
        let (r, inbox, reg) = inbox_rig(None);
        record(&reg, 30852, 5000, 116);
        status(&r, "busy");
        r.m.tick();
        r.m.send(&id(), &json!({"text": "/compact", "client_id": "n3"})).unwrap();
        std::thread::sleep(Duration::from_millis(150));
        assert!(!r.cli.wrote(), "nothing typed while Claude works");
        status(&r, "idle");
        assert_eq!(settled(&r, "n3").0, "delivered");
        assert!(lock(&inbox.posts).is_empty());
        assert_eq!(r.cli.writes().0, ["/compact"], "typed once idle");
    }

    // inbox-now (3): a post refused mid-turn (`Unsent`) is typed, and typing waits for idle: never
    // into the running turn; typed exactly once.
    #[test]
    fn inbox_now_a_refused_mid_turn_post_is_typed_only_once_idle() {
        let (r, inbox, reg) = inbox_rig(Some(PostError::Unsent("connect: refused".into())));
        record(&reg, 30852, 5000, 116);
        status(&r, "busy");
        r.m.tick();
        r.m.send(&id(), &json!({"text": "type me later", "client_id": "n4"})).unwrap();
        wait("the post", 5.0, || !lock(&inbox.posts).is_empty());
        std::thread::sleep(Duration::from_millis(150));
        assert!(!r.cli.wrote(), "not typed into the turn: {:?}", lock(&r.cli.sends));
        status(&r, "idle");
        assert_eq!(settled(&r, "n4"), ("delivered".into(), None));
        assert_eq!(lock(&inbox.posts).len(), 1, "posted once");
        let (pastes, keys) = r.cli.writes();
        assert_eq!((pastes, keys), (vec!["type me later".to_owned()], vec![b"\r".to_vec()]));
    }

    // stop-live: after the phone's stop (Esc) Claude holds inbox posts until a prompt is typed in
    // its box, so the next message is typed, not posted; once a typed one is delivered, messages
    // are posted again.
    #[test]
    fn after_a_phone_stop_the_next_message_is_typed_not_posted() {
        let (r, inbox, reg) = inbox_rig(None);
        record(&reg, 30852, 5000, 116);
        status(&r, "busy");
        r.m.tick();
        r.cli.set_text(1, &claude_working(""));
        r.m.interrupt(&id()).unwrap();
        status(&r, "idle");
        r.cli.set_text(1, &claude_screen(""));
        r.m.tick();
        r.m.send(&id(), &json!({"text": "after the stop", "client_id": "ps1"})).unwrap();
        assert_eq!(settled(&r, "ps1"), ("delivered".into(), None));
        assert!(lock(&inbox.posts).is_empty(), "{:?}", lock(&inbox.posts));
        let (pastes, keys) = r.cli.writes();
        assert_eq!((pastes, keys), (vec!["after the stop".to_owned()], vec![b"\x1b".to_vec(), b"\r".to_vec()]));
        r.m.send(&id(), &json!({"text": "posted again", "client_id": "ps2"})).unwrap();
        assert_eq!(settled(&r, "ps2"), ("delivered".into(), None));
        assert_eq!(*lock(&inbox.posts), [("posted again".to_owned(), "ps2".to_owned())]);
    }
}

#[cfg(test)]
mod live192_tests {
    //! 1.9.2 (P2-a): screens captured live on pc from a throwaway Claude Code 2.1.330 (the user's
    //! install and config dir, its own ConPTY, nothing submitted), after pastes made exactly as
    //! [`wezpane::Wez::send_text`] makes them (bracketed, LF). Rendered with vt100 (plain text:
    //! the dim/colour styles are not in these fixtures). See `tests/fixtures/cbox/panes/none_live_*`.
    use super::testkit::*;
    use super::*;

    const LINES5: &str = "five line paste row 1\nfive line paste row 2\nfive line paste row 3\nfive line paste row 4\nfive line paste row 5";

    fn fixture_text(name: &str) -> String {
        std::fs::read_to_string(Path::new(env!("CARGO_MANIFEST_DIR")).join("tests/fixtures/cbox/live192").join(name)).unwrap()
    }

    fn long_line() -> String {
        fixture_text("long1.txt")
    }

    fn wrap_words() -> String {
        fixture_text("wrap.txt")
    }

    fn hard_word() -> String {
        fixture_text("hard.txt")
    }

    /// Paste IDs count up for the life of the Claude process (clearing the composer does not
    /// reset them), the hint shows under the box only for a live paste marker, a hand-typed marker
    /// gets no hint, and pasting the same text again expands the marker (no marker, no hint).
    #[test]
    fn live_paste_markers_and_their_hint() {
        let m1 = pane_fixture("none_live_marker1_120.txt");
        assert_eq!(read_box_pc(&m1, Some(LINES5), Some(120), true), BoxView::Shows);
        assert_eq!(read_box_pc(&m1, Some(LINES5), Some(120), false), BoxView::Draft, "a marker only after an empty look");
        assert_eq!(active_paste_marker(&m1).as_deref(), Some("[Pasted text #1 +4 lines]"));
        let m2 = pane_fixture("none_live_marker2_after_clear_120.txt");
        assert_eq!(active_paste_marker(&m2).as_deref(), Some("[Pasted text #2 +4 lines]"), "no reset after the box was cleared");
        let typed = pane_fixture("none_live_typed_marker_120.txt");
        assert_eq!(active_paste_marker(&typed), None, "a hand-typed marker has no hint");
        let twice = pane_fixture("none_live_marker_pasted_twice_120.txt");
        assert_eq!(active_paste_marker(&twice), None);
        assert_eq!(read_box_pc(&twice, Some(LINES5), Some(120), true), BoxView::Shows, "expanded: the text itself");
        let long = pane_fixture("none_live_marker_long_line_120.txt");
        assert_eq!(active_paste_marker(&long).as_deref(), Some("[Pasted text #3]"));
        assert_eq!(read_box_pc(&long, Some(&long_line()), Some(120), true), BoxView::Shows);
        // The hint is gone again within 15 s (seen at 1 s and 5 s, not at 15/40/90 s): an
        // Enter-only retry after that ends `unconfirmed`.
        assert_eq!(active_paste_marker(&pane_fixture("none_live_marker_hint_5s_120.txt")).as_deref(), Some("[Pasted text #1 +4 lines]"));
        let expired = pane_fixture("none_live_marker_hint_gone_15s_120.txt");
        assert_eq!(active_paste_marker(&expired), None);
        assert_eq!(read_box_pc(&expired, Some(LINES5), Some(120), true), BoxView::Shows, "the marker itself is still there");
        let narrow = pane_fixture("none_live_marker_44.txt");
        assert_eq!(active_paste_marker(&narrow).as_deref(), Some("[Pasted text #4 +4 lines]"));
        assert_eq!(read_box_pc(&narrow, Some(LINES5), Some(44), true), BoxView::Shows);
        let lines3 = pane_fixture("none_live_lines3_120.txt");
        assert_eq!(read_box_pc(&lines3, Some("line one of three\nline two of three\nline three of three"), Some(120), true), BoxView::Shows);
        assert_eq!(active_paste_marker(&lines3), None, "a short paste is shown in full, no marker");
        assert_eq!(read_box_pc(&pane_fixture("none_live_empty_120.txt"), None, Some(120), true), BoxView::Unverified, "placeholder without styles");
    }

    /// Claude wraps its box at `cols - 4` (prompt 2 + right edge 2), word by word, a long word by
    /// characters: live at 120 and 44 columns.
    #[test]
    fn live_wraps_read_exactly_at_their_width_only() {
        for (name, text, cols) in [
            ("none_live_wrap_120.txt", wrap_words(), 120),
            ("none_live_hard_wrap_120.txt", hard_word(), 120),
            ("none_live_wrap_44.txt", wrap_words(), 44),
            ("none_live_hard_wrap_44.txt", hard_word(), 44),
        ] {
            let pane = pane_fixture(name);
            assert_eq!(read_box_pc(&pane, Some(&text), Some(cols), false), BoxView::Shows, "{name}");
            assert_eq!(read_box_pc(&pane, Some(&text), None, false), BoxView::Unverified, "{name}: width unknown");
            let other = if cols == 120 { 44 } else { 120 };
            assert_ne!(read_box_pc(&pane, Some(&text), Some(other), false), BoxView::Shows, "{name} at {other}");
        }
    }

    /// F3: a row break where the next word would still fit in `cols - 4` is a line break the user
    /// typed, not Claude's wrap; a row wider than `cols - 4` is not Claude's (red before: both
    /// read as a wrap within the old 4-column allowance).
    #[test]
    fn f3_no_wrap_allowance_past_the_live_width() {
        let shows = |rows: &[String], sent: &str| read_box_pc(&claude_rows(&rows.iter().map(String::as_str).collect::<Vec<_>>()), Some(sent), Some(44), false);
        let a37 = "a".repeat(37);
        // 37 + 1 + 2 = 40 = cols - 4: it fits, Claude keeps it on the row.
        assert_eq!(shows(&[format!("❯ {a37}"), "  bb".into()], &format!("{a37} bb")), BoxView::Draft);
        let a38 = "a".repeat(38);
        // 38 + 1 + 2 = 41: Claude wraps there.
        assert_eq!(shows(&[format!("❯ {a38}"), "  bb".into()], &format!("{a38} bb")), BoxView::Shows);
        let x = "x".repeat(42);
        assert_eq!(shows(&[format!("❯ {}", &x[..41]), "  x".into()], &x), BoxView::Draft, "a row wider than cols - 4");
        assert_eq!(shows(&[format!("❯ {}", &x[..40]), format!("  {}", &x[40..])], &x), BoxView::Shows);
    }
}
