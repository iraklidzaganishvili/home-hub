//! Claude box session manager on pc (port of the Python prototype's cbox/sessions.py + registry.py + events.py).
//!
//! Each chat is a real `claude.exe` in an in-process ConPTY (`cb-<id8>` in the [`PtyHost`]), using
//! the user's everyday Claude: the same config dir as their `c` command (`%USERPROFILE%\.claude-2`, the
//! logged-in one; it links agents, plugins, skills, settings and sessions back to `.claude`, so only
//! the login differs), reused in place, plus only the box's own hooks `--settings` file (and the
//! opt-in guide, off by default: no app-added system prompt).
//! An inherited `CLAUDE_CONFIG_DIR` is always stripped first (see [`CboxConf::config_for`]).
//! State: starting -> (SessionStart hook, then the queued first messages) idle -> (UserPromptSubmit / new user entry) working ->
//! (Stop / StopFailure / interrupted / turn end) idle; Notification or a menu on the screen -> waiting;
//! close -> closing -> stopped (or stays closing with `close_failed`, retried); child gone -> stopped. Hooks are the fast path; the transcript and a 1 s screen capture (only while
//! working or waiting) are the fallback. Sessions survive phone disconnects, not a pc-agent restart
//! (they come back `stopped`, resumable with `claude --resume`).
//!
//! Everything here is synchronous behind one mutex; the monitor runs on its own thread and the HTTP
//! layer calls in through `spawn_blocking`. Slow steps (paste delay, waiting for /exit) run outside
//! the lock while the session is marked busy.

use super::hook::{self, HookTail};
use super::inbox::enqueue_recorded;
use super::model::{Event, Message};
use super::deliver::{self, PtyTransport, Transport};
use super::state::{self as sm, Card, Engine, Phase};
use super::prompts::{Screen, classify, full_body, input_empty, input_shows, parse_dialog, screen_lines};
use super::pty::{Guard, Plan, PtyHost, PtyProc, Spawn, WriteError, first_only, key_bytes, now as wall_now};
use super::viewer::{TICKET_TTL, Tickets};
use super::transcript::TranscriptReader;
use super::tree::{TreeInputs, build_tree};
use crate::term::{Logger, random_u64, valid_session_id};
use serde_json::{Value, json};
use std::collections::{HashMap, HashSet, VecDeque};
use std::path::{Component, Path, PathBuf};
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{Arc, Condvar, Mutex, MutexGuard, RwLock, Weak};
use std::time::{Duration, Instant};
use tokio::sync::watch;

/// The pre-warmed spare Claude (cbox.json `prewarm`).
#[path = "prewarm.rs"]
mod prewarm;

pub const MAX_TEXT: usize = 64 * 1024;
pub const ALLOWED_KEYS: [&str; 20] = [
    "Enter", "Escape", "Tab", "BTab", "Up", "Down", "Left", "Right", "y", "n", "C-c", "1", "2", "3", "4", "5", "6",
    "7", "8", "9",
];
pub const EFFORTS: [&str; 5] = ["low", "medium", "high", "xhigh", "max"];
pub const LIVE_STATES: [&str; 4] = ["starting", "idle", "working", "waiting"];
/// Live or still shutting down: holds a slot (the cap) and is watched by the monitor.
pub const ACTIVE_STATES: [&str; 5] = ["starting", "idle", "working", "waiting", "closing"];
pub const STATES: [&str; 7] = ["starting", "idle", "working", "waiting", "closing", "stopped", "archived"];
/// Queued + recently delivered/failed messages kept per session.
const OUTBOX_MAX: usize = 50;
const DELIVERED_KEEP: f64 = 600.0;
const FAILED_KEEP: f64 = 3600.0;
const ARCHIVE_KEEP: f64 = 30.0 * 86400.0;
const TITLE_MAX: usize = 200;
pub const LOGGED_OUT: &str = "the user: Claude is logged out on pc";
/// Writer refusal reason: a dialog is on the screen.
const PROMPT_OPEN: &str = "prompt_open";
/// Writer refusal reason: the dialog on the screen is not the one being answered.
const STALE: &str = "stale_prompt";
/// The screen shows neither Claude's input box nor a known dialog (a partial redraw, an
/// unrecognised dialog): nothing is typed and nothing answered from it.
const SCREEN_UNCLEAR: &str = "screen_unclear";
/// Writer refusal reason: Claude's input box is on screen but holds other text (a draft typed on
/// the PC, or not the text this write expects): nothing is pasted into it. Not a screen problem
/// (no card): the waiting message says so until the box is empty.
const INPUT_DRAFT: &str = "input_draft";
/// Writer refusal reason: Claude's input box is empty where this write expects its text (a
/// re-submit whose text is gone, a paste that never showed).
const BOX_EMPTY: &str = "input_empty";
/// The screen stayed unclear this long with a message waiting: logged and one redraw nudge
/// (1.9.0: never a state change, see `Manager::screen_unclear`).
const UNCLEAR_WAIT: f64 = 3.0;
/// How long the writer waits for a paste to show in the input box before the Enter.
const SHOW_WAIT: Duration = Duration::from_secs(3);
/// How long the close sequence waits on the writer for Claude's input box to read empty after its
/// Escape, and to show exactly `/exit` before its Enter (else the tree is killed instead).
const CLOSE_LOOK: Duration = Duration::from_millis(1500);
/// After a redraw nudge, how long the Enter guard waits for the input box to show the text (the
/// nudge's two resizes, Claude's redraws, then [`super::pty::FRAME_WAIT`] at most).
const NUDGE_WAIT: Duration = Duration::from_secs(5);
/// End session: how long it waits for the viewers of the killed process to leave (best effort).
const END_VIEWER_WAIT: Duration = Duration::from_secs(2);
/// Rows captured for a screen read (the whole screen: a tall input box stays in view).
const SCREEN: usize = 1000;
/// Pause before reading the screen once more (a frame caught mid-redraw).
const RECAPTURE: Duration = Duration::from_millis(150);
/// How long the cursor of a menu may take to reach the option its last key chooses.
const CURSOR_WAIT: Duration = Duration::from_millis(1000);
pub(crate) const RING: usize = 2000;

fn lock<T>(mutex: &Mutex<T>) -> MutexGuard<'_, T> {
    mutex.lock().unwrap_or_else(|poison| poison.into_inner())
}

#[derive(Debug, PartialEq)]
pub struct ApiError {
    pub status: u16,
    pub code: &'static str,
    pub message: String,
}

pub type Result<T> = std::result::Result<T, ApiError>;

fn err(status: u16, code: &'static str, message: impl Into<String>) -> ApiError {
    ApiError { status, code, message: message.into() }
}

fn not_found() -> ApiError {
    err(404, "not_found", "No such session")
}

/// The file an attachment id names: a file name in PhoneDrop (`dir`, sent with `/api/files` first).
/// The folder and the file must be real (no symlink / junction / reparse point), like the file API
/// requires. Phone chats and chats on the PC take the same ids.
pub(super) fn attachment_in(dir: Option<&Path>, id: &Value) -> Result<PathBuf> {
    let bad = || err(400, "bad_attachment", "Unknown attachment");
    let name = id.as_str().ok_or_else(bad)?;
    if name.is_empty() || name.contains(['/', '\\', ':', '\0']) || name.starts_with('.') || name.contains("..") {
        return Err(bad());
    }
    let dir = dir.ok_or_else(bad)?;
    let plain_dir = std::fs::symlink_metadata(dir).is_ok_and(|m| m.is_dir() && !crate::files::is_reparse(&m));
    let path = dir.join(name);
    let plain_file = std::fs::symlink_metadata(&path).is_ok_and(|m| m.is_file() && !crate::files::is_reparse(&m));
    (plain_dir && plain_file).then_some(path).ok_or_else(bad)
}

pub fn pty_name(session_id: &str) -> String {
    format!("cb-{}", &session_id[..session_id.len().min(8)])
}

pub fn new_uuid() -> String {
    let (a, b) = (random_u64(), random_u64());
    let hex = format!("{a:016x}{b:016x}");
    // RFC 4122 v4 layout.
    let variant = ["8", "9", "a", "b"][(b >> 60) as usize & 3];
    format!("{}-{}-4{}-{}{}-{}", &hex[0..8], &hex[8..12], &hex[13..16], variant, &hex[17..20], &hex[20..32])
}

fn is_live(session: &Value) -> bool {
    LIVE_STATES.contains(&session["state"].as_str().unwrap_or(""))
}

fn is_active(session: &Value) -> bool {
    ACTIVE_STATES.contains(&session["state"].as_str().unwrap_or(""))
}

fn state_of(session: &Value) -> &str {
    session["state"].as_str().unwrap_or("stopped")
}

/// The monitor's tick while a phone message is on its way in (1.8.2, feedback: "it takes a while to
/// send"): the steps between Send and "delivered" each waited for the next tick (the pump starting
/// once Claude is idle again, a refused try retried, UserPromptSubmit read from hooks.jsonl, the
/// state published), half a second each at the usual `conf.poll`.
const FAST_POLL: Duration = Duration::from_millis(100);

/// inbox-now: after Claude's inbox refused a post made mid-turn, how long messages go back to
/// waiting for idle (then typed) before a mid-turn post is tried again.
const INBOX_RETRY_S: f64 = 10.0;

/// inbox-now: how long the pump waits right after a post for its enqueue record (Claude writes it
/// within milliseconds, idle or mid-turn); without it the message stays on its way in and the
/// monitor's confirm window (`CONFIRM_WAIT`) decides.
const POST_ACK_WAIT: Duration = Duration::from_secs(3);

/// A message is being typed or confirmed, or one waits for a session that can take it now (idle,
/// or starting): the monitor ticks at [`FAST_POLL`]. One queued behind a running turn waits at the
/// usual pace (its Stop comes when it comes).
fn delivering<'a>(sessions: impl IntoIterator<Item = (&'a str, &'a [Outgoing])>) -> bool {
    sessions.into_iter().any(|(state, outbox)| {
        outbox.iter().any(|e| e.delivery == "submitting")
            || (matches!(state, "idle" | "starting") && outbox.iter().any(|e| e.delivery == "pending"))
    })
}

/// How long one stretch of fast ticks may last with nothing in the outbox moving (no entry's
/// `changed` newer). A message the pump can't type yet (a draft-like hold the monitor did not
/// classify, residue, a busy input box) then waits at the usual pace; delivery itself is
/// unchanged, only how often the monitor looks.
const FAST_CAP_S: f64 = 10.0;

/// A starting session keeps the monitor at [`FAST_POLL`] this long after its launch (1.9.2: each
/// start step waited up to a whole `conf.poll` for the next tick).
const START_FAST_S: f64 = 20.0;

/// Whether this session keeps the monitor fast: `eligible` (see [`delivering`]) and the current
/// stretch, counted from its start or the outbox's last change, is younger than [`FAST_CAP_S`].
/// `since` is the session's stretch start, reset when it stops being eligible.
fn fast_for(eligible: bool, since: &mut Option<f64>, last_change: f64, now: f64) -> bool {
    if !eligible {
        *since = None;
        return false;
    }
    let start = *since.get_or_insert(now);
    now - start.max(last_change) < FAST_CAP_S
}

// ------------------------------------------------------------------ pure helpers

/// Claude's spinner line ("✻ Cogitating… (12s · ↓ 3.4k tokens)") from the bottom of the screen.
pub fn spinner_line(pane: &str) -> Option<String> {
    let lines: Vec<&str> = pane.lines().collect();
    for line in lines[lines.len().saturating_sub(15)..].iter().rev() {
        let trimmed = line.trim_start();
        let mut chars = trimmed.chars();
        let Some(mark) = chars.next() else { continue };
        if mark.is_alphanumeric() || mark.is_whitespace() || "│|>❯_".contains(mark) {
            continue;
        }
        let rest = chars.as_str();
        if !rest.starts_with(char::is_whitespace) {
            continue;
        }
        let body = rest.trim_start();
        let Some(first) = body.chars().next() else { continue };
        let word_end = body.find(|c: char| !(c.is_alphanumeric() || c == '\'' || c == '-')).unwrap_or(body.len());
        if !first.is_uppercase() || !(body[word_end..].starts_with('…') || body[word_end..].starts_with("...")) {
            continue;
        }
        if !(line.contains('(') || line.to_lowercase().contains("esc")) {
            continue;
        }
        let mut text = trimmed.trim().to_owned();
        for hint in [" · esc to interrupt)", " · esc to interrupt", "· esc to interrupt"] {
            if let Some(at) = text.to_lowercase().find(hint) {
                let keep_paren = hint.ends_with(')');
                text = format!("{}{}", &text[..at], if keep_paren { ")" } else { "" });
                break;
            }
        }
        if text.matches('(').count() > text.matches(')').count() {
            text.push(')');
        }
        return Some(text.chars().take(120).collect());
    }
    None
}

/// The workspace trust dialog: Down until "Yes, I trust this folder" is selected, then Enter.
pub fn trust_keys(screen: &str) -> Option<&'static [u8]> {
    let line = screen.lines().find(|l| l.contains("Yes, I trust"))?;
    if line.contains('❯') || line.contains('>') {
        Some(b"\r")
    } else {
        Some(b"\x1b[B")
    }
}

/// How long the trust dialog is on screen before its first key (1.9.1: 1.5 s; K0 saw a key on
/// the dialog's very first frame race Claude's input setup: a lost key is typed again after
/// [`TRUST_RETRY`], so a short settle costs at most one retry).
const TRUST_SETTLE: f64 = 0.5;
/// The gap before the same trust key is typed again (it did not take: the screen still asks for it).
const TRUST_RETRY: f64 = 0.8;

/// Whether the start phase types `keys` (from [`trust_keys`] on the current screen) into the
/// trust dialog now. A different key than the last one goes at once: the screen moved since (the
/// Down took, the cursor is on "Yes"), so the Enter needs no wait. The same key again waits
/// [`TRUST_RETRY`], so a slow key is not doubled (two Downs could land on "No, exit").
fn trust_due(keys: &[u8], last_key: Option<&[u8]>, seen: f64, last: f64, tries: u8, now: f64) -> bool {
    tries < 6 && now - seen >= TRUST_SETTLE && (last_key != Some(keys) || now - last >= TRUST_RETRY)
}

pub fn logged_out(screen: &str) -> bool {
    let lower = screen.to_lowercase();
    ["select login method", "please run /login", "not logged in", "invalid api key", "log in with your claude account"]
        .iter()
        .any(|p| lower.contains(p))
}

/// Claude's ready prompt (start fallback when a hook never arrives).
pub fn ready_screen(screen: &str) -> bool {
    !screen.contains("Yes, I trust")
        && (screen.contains("for shortcuts") || screen.contains("bypass permissions") || screen.contains("accept edits"))
}

/// `<config>/projects/*/<sid>.jsonl`, any folder name case (pc's folder is lower-case).
pub fn find_transcript(projects: &Path, sid: &str) -> Option<PathBuf> {
    let file = format!("{sid}.jsonl");
    std::fs::read_dir(projects).ok()?.flatten().find_map(|entry| {
        // Only real folders (no symlink / junction): a link could lead outside the projects folder.
        let real = std::fs::symlink_metadata(entry.path()).is_ok_and(|m| m.is_dir() && !crate::files::is_reparse(&m));
        let path = entry.path().join(&file);
        (real && path.is_file()).then_some(path)
    })
}

/// Claude Code's project folder name for a cwd (every non-alphanumeric char → '-').
pub fn cwd_slug(cwd: &str) -> String {
    cwd.chars().map(|c| if c.is_ascii_alphanumeric() { c } else { '-' }).collect()
}

// ------------------------------------------------------------------ registry

pub fn new_session(cwd: &str, model: Option<&str>, effort: Option<&str>, now: f64, id: &str) -> Value {
    normalize(json!({"id": id, "sid": id, "title": "", "cwd": cwd, "model": model, "effort": effort,
                     "created": now, "last_active": now, "state": "starting"}))
    .unwrap_or_default()
}

/// Fill every Session field with its default; unknown extra keys are kept.
pub fn normalize(session: Value) -> Option<Value> {
    let Value::Object(mut out) = session else { return None };
    // Ids become path parts (`root.join(id)`, removed with remove_dir_all): only plain names.
    let safe = |s: &&str| !s.is_empty() && s.len() <= 128 && s.bytes().all(|b| b.is_ascii_alphanumeric() || b == b'-' || b == b'_');
    let id = out.get("id").and_then(Value::as_str).filter(safe)?.to_owned();
    let now = wall_now();
    let mut default = |key: &str, value: Value| {
        out.entry(key.to_owned()).or_insert(value);
    };
    default("handed_off", json!(false));
    default("sid", json!(id));
    default("sids", json!([]));
    default("title", json!(""));
    default("cwd", json!(""));
    default("model", Value::Null);
    default("effort", Value::Null);
    default("created", json!(now));
    default("window", json!(false));
    default("agents_running", json!(0));
    default("activity", Value::Null);
    default("prompt", Value::Null);
    default("transcript", Value::Null);
    default("close_error", Value::Null);
    default("epoch", json!(0));
    let created = out["created"].clone();
    out.entry("last_active".to_owned()).or_insert(created);
    if !out["sids"].is_array() {
        out.insert("sids".into(), json!([]));
    }
    if !STATES.contains(&out.get("state").and_then(Value::as_str).unwrap_or("")) {
        out.insert("state".into(), json!("stopped"));
    }
    Some(Value::Object(out))
}

pub struct Registry {
    pub path: PathBuf,
    sessions: HashMap<String, Value>,
}

impl Registry {
    pub fn new(path: PathBuf) -> Self {
        Self { path, sessions: HashMap::new() }
    }

    /// Missing file = empty; a corrupt one is set aside, never silently overwritten. Any other read
    /// error is returned (the caller must not save over a registry it could not read).
    pub fn load(&mut self) -> std::io::Result<()> {
        self.sessions.clear();
        let raw = match std::fs::read(&self.path) {
            Ok(raw) => raw,
            Err(e) if e.kind() == std::io::ErrorKind::NotFound => return Ok(()),
            Err(e) => return Err(e),
        };
        let items = serde_json::from_slice::<Value>(&raw)
            .ok()
            .and_then(|v| v.get("sessions").and_then(Value::as_array).cloned());
        let Some(items) = items else {
            let aside = self.path.with_extension(format!("json.corrupt-{}", wall_now() as u64));
            std::fs::rename(&self.path, aside)?;
            return Ok(());
        };
        for item in items.into_iter().filter_map(normalize) {
            self.sessions.insert(item["id"].as_str().unwrap_or_default().to_owned(), item);
        }
        Ok(())
    }

    pub fn save(&self) -> std::io::Result<()> {
        let dir = self.path.parent().unwrap_or(Path::new("."));
        std::fs::create_dir_all(dir)?;
        // `live` (the hook-driven live state) is never saved: it is rebuilt from the event logs.
        let sessions: Vec<Value> = self
            .sessions()
            .into_iter()
            .map(|mut s| {
                if let Some(o) = s.as_object_mut() {
                    o.remove("live");
                }
                s
            })
            .collect();
        let data = serde_json::to_vec_pretty(&json!({"version": 1, "sessions": sessions}))?;
        let mut tmp = tempfile::NamedTempFile::new_in(dir)?;
        std::io::Write::write_all(&mut tmp, &data)?;
        tmp.as_file().sync_all()?;
        tmp.persist(&self.path).map_err(|e| e.error)?;
        Ok(())
    }

    pub fn get(&self, id: &str) -> Option<Value> {
        self.sessions.get(id).cloned()
    }

    pub fn put(&mut self, session: Value) -> Value {
        let session = normalize(session).unwrap_or_default();
        if let Some(id) = session["id"].as_str() {
            self.sessions.insert(id.to_owned(), session.clone());
        }
        session
    }

    pub fn sessions(&self) -> Vec<Value> {
        let mut out: Vec<Value> = self.sessions.values().cloned().collect();
        out.sort_by(|a, b| {
            let key = |s: &Value| (s["created"].as_f64().unwrap_or(0.0), s["id"].as_str().unwrap_or("").to_owned());
            let (ka, kb) = (key(a), key(b));
            ka.0.total_cmp(&kb.0).then(ka.1.cmp(&kb.1))
        });
        out
    }

    /// Not live and in a live (or closing) state -> stopped. Archived entries stay; dropped after 30 days.
    pub fn reconcile(&mut self, live_names: &HashSet<String>, now: f64) -> Vec<Value> {
        self.prune(now);
        let mut changed = Vec::new();
        for session in self.sessions.values_mut() {
            let id = session["id"].as_str().unwrap_or_default().to_owned();
            let live = live_names.contains(&pty_name(&id));
            match state_of(session) {
                "archived" => {}
                s if !live && ACTIVE_STATES.contains(&s) => {
                    for (k, v) in [("state", json!("stopped")), ("prompt", Value::Null), ("activity", Value::Null),
                                   ("agents_running", json!(0)), ("window", json!(false))] {
                        session[k] = v;
                    }
                    changed.push(session.clone());
                }
                "stopped" if live => {
                    session["state"] = json!("idle");
                    changed.push(session.clone());
                }
                _ => {}
            }
        }
        changed
    }

    pub fn prune(&mut self, now: f64) -> Vec<String> {
        let dropped: Vec<String> = self
            .sessions
            .values()
            .filter(|s| {
                let at = s["archived_at"].as_f64().or(s["last_active"].as_f64()).unwrap_or(0.0);
                state_of(s) == "archived" && now - at > ARCHIVE_KEEP
            })
            .filter_map(|s| s["id"].as_str().map(str::to_owned))
            .collect();
        for id in &dropped {
            self.sessions.remove(id);
        }
        dropped
    }
}

// ------------------------------------------------------------------ event bus

/// In-memory ring of the last 2000 events, all sessions, resumable by cursor `<boot>-<seq>`.
/// Called with every event as it is published (seq, kind, data), under the bus lock.
pub type BusTap = Box<dyn Fn(u64, &str, &str) + Send + Sync>;

pub struct EventBus {
    pub boot: String,
    inner: Mutex<(u64, VecDeque<(u64, String, String)>)>,
    wake: watch::Sender<u64>,
    size: usize,
    taps: Mutex<Vec<BusTap>>,
}

impl EventBus {
    pub fn new(size: usize) -> Arc<Self> {
        let (wake, _) = watch::channel(0);
        Arc::new(Self { boot: format!("{:08x}", random_u64() as u32), inner: Mutex::new((0, VecDeque::new())), wake, size, taps: Default::default() })
    }

    /// Hand every event published from now on to `tap`, in order, under the bus lock (so before
    /// any reader can see it); `start` gets the sequence number it starts after, under the same
    /// lock.
    pub fn add_tap(&self, start: impl FnOnce(u64), tap: BusTap) {
        let inner = lock(&self.inner);
        lock(&self.taps).push(tap);
        start(inner.0);
    }

    pub fn cursor(&self) -> String {
        format!("{}-{}", self.boot, lock(&self.inner).0)
    }

    pub fn publish(&self, kind: &str, data: Value) {
        let mut inner = lock(&self.inner);
        inner.0 += 1;
        let seq = inner.0;
        let data = data.to_string();
        for tap in lock(&self.taps).iter() {
            tap(seq, kind, &data);
        }
        inner.1.push_back((seq, kind.to_owned(), data));
        while inner.1.len() > self.size {
            inner.1.pop_front();
        }
        drop(inner);
        let _ = self.wake.send(seq);
    }

    /// Events after `cursor` (None = reset needed) and the cursor right after them, read together
    /// under one lock so nothing published in between is skipped. No cursor = only what comes next.
    pub fn since(&self, cursor: Option<&str>) -> (Option<Vec<(u64, String, String)>>, String) {
        let inner = lock(&self.inner);
        let now = format!("{}-{}", self.boot, inner.0);
        let Some(cursor) = cursor.filter(|c| !c.is_empty()) else { return (Some(Vec::new()), now) };
        let Some((boot, seq)) = cursor.rsplit_once('-').and_then(|(b, raw)| Some((b, raw.parse::<u64>().ok()?))) else {
            return (None, now);
        };
        if boot != self.boot || seq > inner.0 {
            return (None, now);
        }
        let oldest = inner.1.front().map(|e| e.0).unwrap_or(inner.0 + 1);
        if seq + 1 < oldest {
            return (None, now);
        }
        (Some(inner.1.iter().filter(|e| e.0 > seq).cloned().collect()), now)
    }

    pub fn subscribe(&self) -> watch::Receiver<u64> {
        self.wake.subscribe()
    }
}

// ------------------------------------------------------------------ manager

#[derive(Clone)]
pub struct CboxConf {
    /// `%LOCALAPPDATA%\home-hub\cbox` (registry, per-session settings + hooks.jsonl).
    pub root: PathBuf,
    pub home: PathBuf,
    pub claude_exe: PathBuf,
    pub claude_config_dir: PathBuf,
    /// pc-agent.exe itself (hook command).
    pub hook_exe: PathBuf,
    pub cwds: Vec<String>,
    /// Where attachments live (`%USERPROFILE%\PhoneDrop`, uploaded through `/api/files`).
    pub attach_dir: Option<PathBuf>,
    pub max_live: usize,
    pub start_timeout: f64,
    pub paste_delay: f64,
    pub paste_enter_delay: Duration,
    pub poll: Duration,
    pub check_interval: f64,
    pub close_timeout: Duration,
    pub extra_env: Vec<(String, String)>,
    /// Write `<session dir>/guide.md` and pass it with `--append-system-prompt-file`. Off by
    /// default (cbox.json `session_guide`): a box chat runs exactly like a plain `claude`, with no
    /// app-added system prompt (feedback 2026-11-22: the guide's "the user" lines made Claude greet "hey the user").
    pub guide: bool,
    /// Pass the tiny [`super::guide::NOTE`] with `--append-system-prompt` (default on; cbox.json
    /// `session_note: false` turns it off). Skipped when the full guide is on (it covers the same).
    pub note: bool,
    /// pc-agent's data dir (`%LOCALAPPDATA%\home-hub`): the video helper is written here.
    pub data_dir: PathBuf,
    /// Python for the video helper; None = the first python on PATH.
    pub python: Option<PathBuf>,
    /// Session engine (cbox.json `"engine"`): v2 (default) = explicit state machine
    /// ([`super::state`]) + checked delivery ([`super::deliver`]); v1 = the 1.8.x path (rollback).
    pub engine: Engine,
    /// Remote control of the user's own PC chats (cbox.json `"computer_send"`, default true). False =
    /// every computer-session write (send, keys, prompt, interrupt) answers 409
    /// [`super::computer::SEND_OFF`] before anything talks to WezTerm; reads stay as they are.
    pub computer_send: bool,
    /// Keep one warm spare Claude for the next Default chat while the phone app is in use
    /// (cbox.json `"prewarm"`, absent = on; see [`prewarm`]). Off here (tests, hand-built confs).
    pub prewarm: bool,
}

impl CboxConf {
    pub fn new(root: PathBuf, home: PathBuf, claude_exe: PathBuf, claude_config_dir: PathBuf, hook_exe: PathBuf) -> Self {
        let cwds = vec![home.to_string_lossy().into_owned()];
        let data_dir = root.parent().unwrap_or(&root).to_path_buf();
        Self {
            root,
            home,
            claude_exe,
            claude_config_dir,
            hook_exe,
            cwds,
            attach_dir: None,
            max_live: 6,
            start_timeout: 60.0,
            paste_delay: 1.5,
            paste_enter_delay: Duration::from_millis(150),
            poll: Duration::from_millis(500),
            check_interval: 2.0,
            close_timeout: Duration::from_secs(5),
            extra_env: Vec::new(),
            guide: false,
            note: true,
            data_dir,
            python: None,
            engine: Engine::V2,
            computer_send: true,
            prewarm: false,
        }
    }

    /// The configured dir's projects folder (where new chats are written).
    pub fn projects_dir(&self) -> PathBuf {
        self.claude_config_dir.join("projects")
    }

    /// Claude's own default config dir (`%USERPROFILE%\.claude`, the user's `c2`): a chat on it runs with
    /// `CLAUDE_CONFIG_DIR` removed, exactly like a plain `claude` typed in a terminal.
    pub fn native_dir(&self) -> PathBuf {
        self.home.join(".claude")
    }

    /// Every config dir a chat may live in: the configured one first (the user's `c` dir `.claude-2` unless
    /// cbox.json says otherwise), then `.claude` and `.claude-2`, each once. History lists the
    /// registry's sessions (one per id, never a scan of these folders), so a chat seen through both
    /// linked dirs is never listed twice.
    pub fn known_dirs(&self) -> Vec<PathBuf> {
        let mut dirs: Vec<PathBuf> = Vec::new();
        for dir in [self.claude_config_dir.clone(), self.native_dir(), self.home.join(".claude-2")] {
            if !dirs.iter().any(|d| norm_path(&d.to_string_lossy()) == norm_path(&dir.to_string_lossy())) {
                dirs.push(dir);
            }
        }
        dirs
    }

    /// A config dir a session record may name: absolute, no `.`/`..`, and either one of the known
    /// dirs or inside `%USERPROFILE%` (a custom dir set in cbox.json earlier). Lexical only.
    fn trusted_dir(&self, raw: &str) -> Option<PathBuf> {
        let p = Path::new(raw);
        if raw.is_empty() || !p.is_absolute() || p.components().any(|c| matches!(c, Component::ParentDir | Component::CurDir)) {
            return None;
        }
        let n = norm_path(raw);
        let home = norm_path(&self.home.to_string_lossy());
        let sep = if cfg!(windows) { '\\' } else { '/' };
        let under_home = n.len() > home.len() + 1 && n.starts_with(&home) && n[home.len()..].starts_with(sep);
        let known = self.known_dirs().iter().any(|d| norm_path(&d.to_string_lossy()) == n);
        (under_home || known).then(|| p.to_path_buf())
    }

    /// The config dir `session` runs in: the one it was launched with (`config_dir`, stamped at
    /// create/resume), else the dir whose `projects` folder holds its stored transcript, else the
    /// known dir holding its sid, else the configured dir. Each only if [`Self::trusted_dir`].
    pub fn config_for(&self, session: &Value) -> PathBuf {
        if let Some(dir) = session["config_dir"].as_str().and_then(|d| self.trusted_dir(d)) {
            return dir;
        }
        if let Some(path) = session["transcript"].as_str().filter(|p| !p.is_empty()) {
            return Path::new(path).parent().and_then(Path::parent)
                .filter(|g| g.file_name().is_some_and(|n| n.eq_ignore_ascii_case("projects")))
                .and_then(Path::parent)
                .and_then(|d| self.trusted_dir(&d.to_string_lossy()))
                .unwrap_or_else(|| self.claude_config_dir.clone());
        }
        let sid = session["sid"].as_str().unwrap_or_default();
        if !sid.is_empty() && let Some(dir) = self.known_dirs().into_iter().find(|d| find_transcript(&d.join("projects"), sid).is_some()) {
            return dir;
        }
        self.claude_config_dir.clone()
    }

    /// The projects folder of `session`'s config dir.
    pub fn projects_for(&self, session: &Value) -> PathBuf {
        self.config_for(session).join("projects")
    }

    /// Where `[[send:]]` files are copied (the attachments folder; None = every send is refused).
    pub fn send_files(&self) -> Option<Arc<dyn super::transcript::SendFiles>> {
        let dir = self.attach_dir.clone()?;
        Some(Arc::new(super::transcript::DropFiles::new(dir)))
    }
}

/// Opens the PC window for a session: `(session id, viewer ticket)`. Tests replace it.
pub type WindowOpener = Arc<dyn Fn(&str, &str) -> std::result::Result<(), String> + Send + Sync>;

/// Comparable form of a folder path: separators unified, no trailing separator, and
/// case-insensitive on Windows. Purely lexical (never touches the disk).
fn norm_path(raw: &str) -> String {
    let mut s = if cfg!(windows) { raw.trim().replace('/', "\\").to_lowercase() } else { raw.trim().to_owned() };
    while s.len() > 1 && (s.ends_with('/') || (cfg!(windows) && s.ends_with('\\'))) {
        s.pop();
    }
    s
}

/// A command typed into Claude's input box rather than a prompt: a slash command (`/compact`) or
/// a bash-mode line (`!ls`). Neither fires a UserPromptSubmit hook nor becomes a transcript user
/// message: it is confirmed once the input box lets go of it.
fn is_command(text: &str) -> bool {
    let t = text.trim_start();
    t.starts_with('/') || t.starts_with('!')
}

fn norm_text(text: &str) -> String {
    text.split_whitespace().collect::<Vec<_>>().join(" ")
}

/// A transcript user message is the message we typed: the whole text, whitespace-insensitive (a
/// shared prefix is not enough: "yes" is not "yes, and delete it").
fn text_matches(sent: &str, seen: &str) -> bool {
    let (a, b) = (norm_text(sent), norm_text(seen));
    !a.is_empty() && a == b
}

/// Errors of failed messages that may still have reached Claude: they are not retried blindly and
/// still pair with the transcript (then they turn delivered). `not_submitted`: the paste went in,
/// its Enter was withheld (a dialog appeared or the session closed in the pause; the text may
/// still be on Claude's input line). `unconfirmed`: pc-agent restarted while it was being typed
/// and the transcript did not show it.
const UNSURE: [&str; 2] = ["not_submitted", "unconfirmed"];
/// Seconds a retry of a copy that may have reached Claude waits before it is typed (that copy's
/// UserPromptSubmit hook or transcript row may be just late: then it is never typed again).
const LATE_GRACE: f64 = 3.0;
/// Claude Code's switch for prompt suggestions (set to `false` for every launch).
const PROMPT_SUGGESTION_ENV: &str = "CLAUDE_CODE_ENABLE_PROMPT_SUGGESTION";
/// Seconds an idle session's screen is watched for a picker after input reached it.
const IDLE_WATCH: f64 = 30.0;
/// Seconds a typed message waits for Claude's confirmation before the screen decides: still in
/// the input box (Enter lost: `not_submitted`, held) or anything else (`unconfirmed`, still pairs
/// with the transcript later; never typed again by itself).
const CONFIRM_WAIT: f64 = 20.0;

/// What a queued retry of a copy that may have reached Claude may do (see `pump`).
#[derive(Clone, Copy, PartialEq, Eq, Debug)]
enum Late {
    /// Its transcript was read whole after the grace, without that copy: typed.
    Absent,
    /// Read whole, but not since the grace ended: waits for the next read.
    Wait,
    /// Nothing proves the copy was lost: not typed (`unconfirmed` again).
    Unknown,
}
/// Seconds after the start (SessionStart / ready screen) before a screen with neither Claude's
/// input box nor a known dialog may become an `unknown` card (Claude may still be drawing).
const START_UNCLEAR: f64 = 10.0;

/// `client_id`: optional, 1–64 of `[A-Za-z0-9_-]`.
fn client_id_of(raw: &Value) -> Result<Option<String>> {
    match raw {
        Value::Null => Ok(None),
        Value::String(s)
            if (1..=64).contains(&s.len()) && s.bytes().all(|b| b.is_ascii_alphanumeric() || b == b'-' || b == b'_') =>
        {
            Ok(Some(s.clone()))
        }
        _ => Err(err(400, "bad_client_id", "client_id must be 1-64 letters, digits, '-' or '_'")),
    }
}

/// A session epoch after `previous`: strictly larger, and at least the clock in milliseconds (so
/// it also grows across pc-agent restarts).
fn next_epoch(previous: u64, now: f64) -> u64 {
    (previous + 1).max((now * 1000.0) as u64)
}

/// What identifies a prompt card: kind, title and option labels (not the cursor position).
fn prompt_fp(prompt: &Value) -> String {
    let labels: Vec<&str> =
        prompt["options"].as_array().into_iter().flatten().map(|o| o["label"].as_str().unwrap_or("")).collect();
    format!("{}\u{1f}{}\u{1f}{}", prompt["kind"].as_str().unwrap_or(""), prompt["title"].as_str().unwrap_or(""), labels.join("\u{1e}"))
}

/// Stable option ids: the digit for numbered options, `p<index>` for the others.
fn stamp_option_ids(prompt: &mut Value) {
    if let Some(options) = prompt["options"].as_array_mut() {
        for (i, option) in options.iter_mut().enumerate() {
            let key = option["key"].as_str().unwrap_or("");
            let id = if key.len() == 1 && key.as_bytes()[0].is_ascii_digit() { key.to_owned() } else { format!("p{i}") };
            option["id"] = json!(id);
        }
    }
}

/// One message typed into a session through the API (the per-session input queue).
#[derive(Clone, Debug)]
struct Outgoing {
    client_id: String,
    text: String,
    /// "pending" | "submitting" (being typed; shown as pending) | "delivered" | "failed"
    delivery: &'static str,
    error: Option<String>,
    created: f64,
    changed: f64,
    /// Messages in transcript `floor_sid` when it was typed (its echo comes after them there).
    floor: usize,
    /// The transcript `floor` counts in; None = unknown (that transcript could not be read):
    /// it then never pairs (an echo in another transcript or in old history is never taken).
    floor_sid: Option<String>,
    /// Id of the transcript user message it became.
    matched: Option<String>,
    /// Retry of a `not_submitted` message whose text is still on the input line: only Enter is
    /// pressed (pasting again would double it).
    resubmit: bool,
    /// When its Enter was written (0 = not yet). A typed message stays `submitting` (pending on
    /// the wire) until Claude confirms it: the transcript shows it or a UserPromptSubmit hook with
    /// its digest comes (a slash command: its picker opened or the input box let go of it).
    typed: f64,
    /// Automatic retries after the text was positively lost (never submitted, input box empty).
    tries: u8,
    /// A retry (same client_id) of a copy that failed in a way that may have reached Claude
    /// (`not_submitted`, `unconfirmed`): when that copy was typed (0 = not such a retry). Until it
    /// is typed again, a late UserPromptSubmit hook or transcript row for that text is the old
    /// copy's: it settles the retry as delivered instead of typing it a second time.
    retry_of: f64,
    /// It went to Claude's inbox (Ok or a post that may have gone out), not typed: its
    /// `queue-operation` enqueue record after `byte_floor` confirms it, even mid-turn.
    posted: bool,
    /// Size of the transcript (`floor_sid`) in bytes right before it was posted.
    byte_floor: u64,
}

impl Outgoing {
    fn to_json(&self) -> Value {
        json!({"client_id": self.client_id, "text": self.text, "delivery": self.delivery, "error": self.error,
               "created": self.created, "changed": self.changed, "floor": self.floor, "floor_sid": self.floor_sid,
               "matched": self.matched, "resubmit": self.resubmit,
               "typed": self.typed, "tries": self.tries, "retry_of": self.retry_of,
               "posted": self.posted, "byte_floor": self.byte_floor})
    }

    fn from_json(v: &Value) -> Option<Self> {
        let delivery = match v["delivery"].as_str()? {
            "pending" => "pending",
            "submitting" => "submitting",
            "delivered" => "delivered",
            "failed" => "failed",
            _ => return None,
        };
        let client_id = v["client_id"].as_str().filter(|c| client_id_of(&json!(c)).is_ok())?.to_owned();
        Some(Self {
            client_id,
            text: v["text"].as_str()?.to_owned(),
            delivery,
            error: v["error"].as_str().map(str::to_owned),
            created: v["created"].as_f64().unwrap_or(0.0),
            changed: v["changed"].as_f64().unwrap_or(0.0),
            floor: v["floor"].as_u64().unwrap_or(0) as usize,
            // An outbox saved before floors were per transcript: "" (settled on recovery).
            floor_sid: match v.get("floor_sid") {
                None => Some(String::new()),
                Some(sid) => sid.as_str().map(str::to_owned),
            },
            matched: v["matched"].as_str().map(str::to_owned),
            resubmit: v["resubmit"].as_bool().unwrap_or(false),
            typed: v["typed"].as_f64().unwrap_or(0.0),
            tries: v["tries"].as_u64().unwrap_or(0).min(9) as u8,
            retry_of: v["retry_of"].as_f64().unwrap_or(0.0),
            posted: v["posted"].as_bool().unwrap_or(false),
            byte_floor: v["byte_floor"].as_u64().unwrap_or(0),
        })
    }

    /// What the phone sees: `submitting` is still pending until the writer confirms it.
    fn wire_delivery(&self) -> &'static str {
        if self.delivery == "submitting" { "pending" } else { self.delivery }
    }

    fn waiting(&self) -> bool {
        matches!(self.delivery, "pending" | "submitting")
    }

    /// May still pair with a transcript user message: typed (or being typed), or failed in a way
    /// that may have reached Claude.
    fn pairable(&self) -> bool {
        self.matched.is_none()
            && (matches!(self.delivery, "delivered" | "submitting")
                || (self.delivery == "failed" && self.error.as_deref().is_some_and(|e| UNSURE.contains(&e)))
                || self.late_copy())
    }

    /// A queued retry whose earlier copy may still reach Claude (see `retry_of`): it pairs with
    /// that copy's echo (in the earlier copy's transcript, after its floor) instead of being typed.
    fn late_copy(&self) -> bool {
        self.delivery == "pending" && self.retry_of > 0.0
    }
}

/// `<root>/<id>/outbox.json`, written atomically.
fn save_outbox(root: &Path, id: &str, outbox: &[Outgoing]) -> std::io::Result<()> {
    let dir = root.join(id);
    std::fs::create_dir_all(&dir)?;
    let data = serde_json::to_vec(&json!({"version": 1, "outbox": outbox.iter().map(Outgoing::to_json).collect::<Vec<_>>()}))?;
    let mut tmp = tempfile::NamedTempFile::new_in(&dir)?;
    std::io::Write::write_all(&mut tmp, &data)?;
    tmp.as_file().sync_all()?;
    tmp.persist(dir.join("outbox.json")).map_err(|e| e.error)?;
    Ok(())
}

fn load_outbox(root: &Path, id: &str) -> Vec<Outgoing> {
    let Ok(raw) = std::fs::read(root.join(id).join("outbox.json")) else { return Vec::new() };
    serde_json::from_slice::<Value>(&raw)
        .ok()
        .and_then(|v| v["outbox"].as_array().map(|a| a.iter().filter_map(Outgoing::from_json).collect()))
        .unwrap_or_default()
}

/// A dialog on screen that typed text or a key would answer (a known prompt kind), with its
/// identity (kind, title, the dialog box body and the option labels). Never Claude's input box.
fn dialog_on(pane: &str) -> Option<(super::model::Prompt, String)> {
    match classify(pane, None) {
        Screen::Dialog(p, ident) => Some((p, ident)),
        _ => None,
    }
}

/// The option `option_id` of a stamped prompt value is chosen by its digit (a numbered option:
/// one absolute key, no cursor moves), so it can be answered on a clipped dialog.
fn digit_option(prompt: &Value, option_id: &str) -> bool {
    prompt["options"].as_array().into_iter().flatten().any(|o| {
        o["id"] == option_id && o["key"].as_str().is_some_and(|k| k.len() == 1 && k.as_bytes()[0].is_ascii_digit())
    })
}

/// The screen check before typing a message (or keys that go into the input box), on the
/// writer thread. `typed`: text that must now show in the input box (right before its Enter;
/// waited for up to [`SHOW_WAIT`] while the paste renders). `empty`: with no `typed`, the input
/// box must be empty (a message is pasted only into Claude's idle input box, never glued to a
/// draft someone left there). Only Claude's input box at the current size lets typing through:
/// a known dialog is `prompt_open`; the box holding other text `input_draft`, the box empty where
/// `typed` should show `input_empty`; anything else `screen_unclear` (fail closed).
///
/// the user 2026-11-22: with `typed`, a screen still unclear at the end of the wait (drawn at the
/// current size, neither the input box nor a dialog) gets one redraw nudge
/// ([`PtyProc::nudge_redraw`]) and up to [`NUDGE_WAIT`] more: on pc the screen read unclear
/// after a resize while the pasted text sat in Claude's box, and the Enter was withheld until a
/// later resize made it readable. Nothing is typed again; the Enter still needs the box to show this very text.
fn input_ready(proc: &Arc<PtyProc>, typed: Option<&str>, empty: bool) -> std::result::Result<(), String> {
    let mut until = std::time::Instant::now() + if typed.is_some() { SHOW_WAIT } else { Duration::ZERO };
    let mut nudged = false;
    // s193: since when the box reads unclear on a current frame with `typed` (the nudge goes out
    // after deliver::EARLY_NUDGE of that, not only at the end of SHOW_WAIT).
    let mut unclear_from: Option<std::time::Instant> = None;
    let mut early_tried = false;
    loop {
        let current = proc.frame_current();
        let why = if current {
            match classify(&proc.capture(SCREEN), typed) {
                Screen::Input(shown) => match typed {
                    Some(t) if !input_shows(&shown, t) => if input_empty(&shown) { BOX_EMPTY } else { INPUT_DRAFT },
                    None if empty && !input_empty(&shown) => INPUT_DRAFT,
                    _ => return Ok(()),
                },
                Screen::Dialog(..) => return Err(PROMPT_OPEN.into()),
                Screen::Unclear => SCREEN_UNCLEAR,
            }
        } else {
            SCREEN_UNCLEAR
        };
        let now = std::time::Instant::now();
        unclear_from = if typed.is_some() && current && why == SCREEN_UNCLEAR { unclear_from.or(Some(now)) } else { None };
        if !nudged && !early_tried && unclear_from.is_some_and(|t| now - t >= deliver::EARLY_NUDGE) {
            early_tried = true;
            if proc.nudge_redraw() {
                nudged = true;
                until = until.max(now + NUDGE_WAIT);
            }
        }
        if std::time::Instant::now() >= until {
            if typed.is_some() && current && why == SCREEN_UNCLEAR && !nudged && proc.nudge_redraw() {
                nudged = true;
                until = std::time::Instant::now() + NUDGE_WAIT;
                continue;
            }
            return Err(why.into());
        }
        std::thread::sleep(Duration::from_millis(50));
    }
}

/// P2-B: a draft typed on the PC during the start phase is gone (Claude's empty input box on a
/// current frame).
fn rt_draft_cleared(_m: &Manager, inner: &mut Inner, id: &str, proc: &Arc<PtyProc>) -> bool {
    inner.rt.get(id).is_some_and(|rt| rt.draft)
        && proc.frame_current()
        && matches!(classify(&proc.capture(SCREEN), None), Screen::Input(t) if input_empty(&t))
}

/// The keys that choose option `option_id` of the dialog on `pane`, if it is still the dialog
/// `ident`: its digit for a numbered option (absolute), else Up/Down moves from where the cursor
/// is on this screen, then Enter. In Claude's model list a numbered option is moves, then `s`
/// (`session_only`: its digit and Enter would change the default of every new session too). Also
/// the option's label (to check the cursor before the last key).
fn option_keys(pane: &str, ident: &str, option_id: &str) -> std::result::Result<(Vec<(Vec<u8>, Duration)>, String), String> {
    let stale = || STALE.to_string();
    let (fresh, fresh_ident) = dialog_on(pane).ok_or_else(stale)?;
    if fresh_ident != ident {
        return Err(stale());
    }
    let mut value = serde_json::to_value(&fresh).unwrap_or_default();
    stamp_option_ids(&mut value);
    let options = value["options"].as_array().cloned().unwrap_or_default();
    let at = options.iter().position(|o| o["id"] == option_id).ok_or_else(stale)?;
    let label = fresh.options[at].label.clone();
    let key = |name: &str| key_bytes(name).filter(|_| ALLOWED_KEYS.contains(&name)).map(|b| (b.to_vec(), Duration::from_millis(40)));
    let digit = &fresh.options[at].key;
    let numbered = digit.len() == 1 && digit.as_bytes()[0].is_ascii_digit();
    if numbered && !fresh.session_only {
        return Ok((vec![key(digit).ok_or_else(stale)?], label));
    }
    let cursor = fresh.options.iter().position(|o| o.selected).ok_or_else(stale)?;
    let mut parts = Vec::new();
    let (name, n) = if at > cursor { ("Down", at - cursor) } else { ("Up", cursor - at) };
    for _ in 0..n {
        parts.push(key(name).ok_or_else(stale)?);
    }
    parts.push(if numbered { (b"s".to_vec(), Duration::from_millis(40)) } else { key("Enter").ok_or_else(stale)? });
    Ok((parts, label))
}

/// The check before key `step` of `count`: the dialog `expected` is still on `proc`'s screen, and
/// before the last key the cursor sits on option `wanted` (by its id in that parse: labels can
/// repeat). Else nothing is chosen.
fn choice_ready(proc: &PtyProc, expected: &str, wanted: &str, last: bool) -> std::result::Result<(), String> {
    if !proc.frame_current() {
        return Err(STALE.into());
    }
    match dialog_on(&proc.capture(SCREEN)) {
        Some((now, ident)) if ident == expected => {
            if last {
                let mut value = serde_json::to_value(&now).unwrap_or_default();
                stamp_option_ids(&mut value);
                let options = value["options"].as_array().cloned().unwrap_or_default();
                let on = now.options.iter().position(|o| o.selected).and_then(|i| options.get(i)).map(|o| o["id"].clone());
                if on != Some(json!(wanted)) {
                    return Err(STALE.into());
                }
            }
            Ok(())
        }
        _ => Err(STALE.into()),
    }
}

/// The prompt revision after `previous`: strictly larger, and at least the wall clock in
/// milliseconds since 2023-11. Every bump follows the clock, so a revision from an earlier launch or
/// pc-agent run is never handed out again for a different dialog (seconds plus increments could
/// catch up with a later seed). Fits a JSON number / Kotlin Long, not a 32-bit int.
fn next_revision(previous: u64, now: f64) -> u64 {
    (previous + 1).max(((now - 1_700_000_000.0).max(0.0) * 1000.0) as u64)
}

#[derive(Default)]
struct Runtime {
    readers: HashMap<String, TranscriptReader>,
    ev_idx: HashMap<String, usize>,
    hooks: Option<HookTail>,
    hook_events: Vec<Value>,
    /// Launch generation: bumped by every launch; monitor work for an older one is dropped.
    epoch: u64,
    proc: Option<Arc<PtyProc>>,
    started: bool,
    launched: f64,
    started_at: f64,
    outbox: Vec<Outgoing>,
    pumping: bool,
    prompt_rev: u64,
    prompt_fp: String,
    /// The revision of the prompt on the published card (0 = none), for checks on the writer
    /// thread (it never takes the manager lock): set by [`Manager::update`].
    prompt_live: Arc<AtomicU64>,
    last_capture: f64,
    last_trust: f64,
    /// The key last typed into the trust dialog (see [`trust_due`]).
    trust_key: Option<&'static [u8]>,
    trust_seen: f64,
    trust_tries: u8,
    tree_at: f64,
    tree_key: String,
    tree: Vec<Value>,
    counts: HashMap<String, usize>,
    /// This launch's id (`HOME_HUB_CBOX_LAUNCH`): hook rows from any other launch are ignored.
    launch: String,
    /// Consecutive captures without the open prompt (cleared after two, not one messy frame).
    prompt_miss: u8,
    /// Bumped by launch and stop: a tree built for an older generation is dropped.
    tree_gen: u64,
    /// Readers for GET requests only (the monitor's readers and counters stay untouched).
    view: HashMap<String, TranscriptReader>,
    /// The start phase handed the first messages to the pump.
    start_pump: bool,
    /// An archive is waiting for the kill to succeed (a retried stop then archives).
    archive_pending: bool,
    /// Prompt revision a `choose` is answering right now (a second answer to it is stale).
    claimed: u64,
    /// Watch the screen of an idle session until then: typed input (a slash command like
    /// `/model`) can open a picker without any hook saying so.
    idle_watch: f64,
    /// The prompt on show opened while Claude was idle (a slash-command picker, never a tool
    /// permission): once it is answered or gone the session is idle again, not working.
    waited_from_idle: bool,
    /// Launch the current prompt revision was stamped for (an answer from another launch is stale).
    prompt_epoch: u64,
    /// The message whose text was typed but not submitted (Enter withheld): it may still be on
    /// Claude's input line. Settled only when the transcript shows that message, or the input
    /// box is seen empty; until then nothing else is pasted.
    held: Option<String>,
    /// Since when the pump has found the screen unclear (0 = it was not).
    unclear_since: f64,
    /// The `unclear_since` of the unclear spell last logged (logged once a spell).
    unclear_logged: f64,
    /// The session was put in `waiting` from another state that it goes back to once the dialog
    /// is gone (a dialog of the start phase: `starting`). 1.9.0: an unclear screen no longer
    /// makes `waiting`, so no longer sets it.
    unclear_from: Option<String>,
    /// Next screen check of a typed, unconfirmed message (see `settle_typed`).
    settle_at: f64,
    /// A first message started a turn while the session was still starting (it goes `working`,
    /// not `idle`, when the start phase ends).
    start_turn: bool,
    /// A message was typed (paste + Enter) while this launch was still starting: a dialog seen
    /// after that is the turn it started, not one to go back to the start phase from (N2).
    start_typed: bool,
    /// The message the writer is typing now, with when its Enter passed the writer's guard
    /// (`f64` bits, 0 = not yet), set on the writer thread right before the Enter's bytes. A
    /// UserPromptSubmit hook read before the pump stamps `typed` is that message's once its
    /// Enter went (round 8 F2); before that it can only be an older copy's.
    entering: Option<(String, Arc<AtomicU64>)>,
    /// Since when the start phase has seen Claude's empty input box on a current frame (0 = not
    /// now): first messages are pasted only after it held for `paste_delay`.
    composer_at: f64,
    /// The current transcript (its sid) and when it was last read whole ([`TranscriptReader::whole`]):
    /// the only proof that a copy whose Enter went in never reached Claude (1.9.0 review F1).
    whole_read: Option<(String, f64)>,
    /// A hook of this launch has been read (Claude's hooks work): only then may a message with
    /// no confirmation be typed again.
    hooks_seen: bool,
    /// Claude's input box holds a draft that is not ours (text typed on the PC): nothing is
    /// pasted (it would be glued to it) until the box is seen empty. A steady hold on the waiting
    /// messages, never a card.
    draft: bool,
    /// Start of the current stretch of fast monitor ticks for this session (see [`fast_for`]).
    fast_since: Option<f64>,
    /// When a command typed into an idle session (`/compact`, `!ls`: no hook, no transcript user
    /// message) was taken by the input box (0 = none): the session stays `working` until Claude's
    /// empty input box shows again with no spinner.
    cmd_busy: f64,
    /// Consecutive screen checks that saw the idle composer while `cmd_busy` (two end it).
    cmd_idle: u8,
    /// inbox-now: when Claude's inbox last refused a post (`Unsent`) made while Claude was not
    /// idle: for [`INBOX_RETRY_S`] the next message waits for idle and is typed, as before.
    inbox_refused: f64,
    /// stop-live: Esc went in from the phone (interrupt, or an Escape key). Claude then holds
    /// inbox posts (no enqueue record, no row) until a prompt is typed in its box, so while
    /// typing is allowed the next message is typed, not posted. Cleared once a typed message
    /// went in.
    phone_stop: bool,
    /// Prompt digests ([`hook::prompt_digest`]) Claude took, from UserPromptSubmit hooks and
    /// transcript user messages, with when they were seen: a message whose text was taken after
    /// it was typed is never typed again (that hook or row may have settled an older copy).
    prompts_seen: HashMap<String, Seen>,
    /// Messages typed in this launch whose own UserPromptSubmit hook came (see `on_hook`): a
    /// message confirmed first by its transcript row or its dialog still has its hook to come,
    /// and that hook is its, never an older copy's.
    hooked: HashSet<String>,
    /// Engine v2: the explicit state machine of this launch (phase/card mirror the registry).
    sm: sm::State,
    /// Engine v2: the pid-file status last fed to the machine (`statusUpdatedAt`/`updatedAt` ms
    /// and status), so an unchanged file is not an event.
    pid_seen: Option<(u64, String)>,
    /// Live state (live.rs): seed the machine's `turn_at` from the event log on the next step
    /// (set by a re-adoption after a restart).
    live_seed: bool,
    /// [`super::live::LiveView::key`] last published.
    live_key: String,
    /// The synthesized activity line (used when the screen shows no spinner).
    live_activity: Option<String>,
    /// Running agents by the event log (`agents_running` = max of it and the tree's).
    live_agents: usize,
    /// When the screen last showed a spinner line.
    spinner_at: f64,
    /// The fallback firing last logged.
    live_fb: String,
}

/// When a prompt digest was seen taken by Claude (see `Runtime::prompts_seen`).
#[derive(Clone, Copy, Default)]
struct Seen {
    /// The latest sighting (a hook or a transcript row), whatever it settled.
    at: f64,
    /// The latest UserPromptSubmit hook of this launch that settled no message (0 = none, or a
    /// retry used it up): only such a hook may be an old copy's late one. N1: a hook that
    /// confirmed another message (the same text sent again) is that message's, never a retry's.
    /// P2-1: a transcript row never counts here (a fresh reader returns the whole history as new
    /// after a restart or a transcript switch); rows settle a retry through `match_outbox`, which
    /// checks the floor.
    free: f64,
}

impl Runtime {
    fn outgoing(&self, client_id: &str) -> Option<&Outgoing> {
        self.outbox.iter().find(|e| e.client_id == client_id)
    }

    /// Claude took a prompt with this digest; `free`: a hook of this launch that confirmed no
    /// message of ours (see [`Seen::free`]).
    fn saw_prompt(&mut self, digest: String, now: f64, free: bool) {
        if self.prompts_seen.len() >= 512 {
            self.prompts_seen.retain(|_, seen| now - seen.at < 600.0);
        }
        let seen = self.prompts_seen.entry(digest).or_default();
        seen.at = now;
        if free {
            seen.free = now;
        }
    }
}

struct Inner {
    reg: Registry,
    rt: HashMap<String, Runtime>,
    /// Lifecycle reservations (close, archive, monitor stop): nothing else launches or stops it.
    busy: HashSet<String>,
    last_check: f64,
    /// The registry file exists but could not be read: nothing is saved over it, retried.
    blocked: bool,
    save_failed: bool,
    /// Sessions being launched (spawn runs outside the lock): they hold a slot.
    launching: HashSet<String>,
    /// Sessions whose last durable change failed to save: published once a save succeeds.
    unpublished: HashSet<String>,
    /// Outboxes from the last run were recovered (once, after the first good registry read).
    recovered: bool,
    /// client_ids of creates in flight (a retry of one gets 409 instead of a second session).
    claims: HashSet<String>,
    /// The warm spare Claude (never in the registry).
    warm: prewarm::Warm,
}

/// A reserved launch: everything the spawn needs, built under the lock.
struct LaunchPlan {
    id: String,
    name: String,
    spec: Spawn,
    launch: String,
    leftover: Option<Arc<PtyProc>>,
    resume: bool,
    /// The warm spare's launch (mux hosting: its pane waits out of the user's sight).
    spare: bool,
}

pub struct Manager {
    pub conf: CboxConf,
    pub host: Arc<PtyHost>,
    pub bus: Arc<EventBus>,
    /// Viewer credentials issued by `show` (checked by the pipe server).
    pub tickets: Arc<Tickets>,
    /// The PC-window pipe listener holds the name and can take a connection.
    pub viewer_available: Arc<AtomicBool>,
    inner: Mutex<Inner>,
    window: WindowOpener,
    log: Logger,
    clock: RwLock<Box<dyn Fn() -> f64 + Send + Sync>>,
    me: Weak<Manager>,
    /// The last saved copy of each session whose newer state is not saved yet (a registry write
    /// failed): replies and GETs show this until [`Manager::flush`] saves, so nobody sees state
    /// the PC could forget. Taken after `inner`, never the other way.
    held: Mutex<HashMap<String, Value>>,
    /// When the phone app last made a cbox request (f64 bits, [`Manager::touch`]).
    used: AtomicU64,
    /// Wakes the monitor before its pace is up ([`Manager::wake_monitor`]).
    wake: Arc<(Mutex<bool>, Condvar)>,
    /// Delivery through Claude's inbox (WP-B); unset = every message is typed.
    inbox: std::sync::OnceLock<super::inbox::InboxLink>,
    /// cbox.json `"hosting": "mux"` (WP-C): chats run as panes in the user's WezTerm mux, and the
    /// monitor's watch on the mux run. Unset = the in-process ConPTY. Set once by
    /// [`Manager::set_mux`] before [`Manager::start`]; the watch lock is never taken under `inner`.
    mux: std::sync::OnceLock<(Arc<super::mux::Mux>, Mutex<super::mux::Watch>)>,
    /// Live state from Claude's hook event logs (live.rs); None = off. Never taken under `inner`.
    live: Mutex<Option<super::live::LiveHub>>,
    /// Tests: make the next outbox writes fail.
    #[cfg(test)]
    fail_outbox: AtomicBool,
    /// Tests: the registry turns unreadable while a create's Claude spawns.
    #[cfg(test)]
    block_on_spawn: AtomicBool,
}

impl Manager {
    pub fn new(conf: CboxConf, host: Arc<PtyHost>, window: WindowOpener, log: Logger) -> Arc<Self> {
        let reg = Registry::new(conf.root.join("sessions.json"));
        Arc::new_cyclic(|me| Self {
            conf,
            host,
            bus: EventBus::new(RING),
            tickets: Tickets::new(TICKET_TTL),
            viewer_available: Arc::new(AtomicBool::new(false)),
            inner: Mutex::new(Inner {
                reg,
                rt: HashMap::new(),
                busy: HashSet::new(),
                last_check: 0.0,
                blocked: false,
                save_failed: false,
                launching: HashSet::new(),
                unpublished: HashSet::new(),
                recovered: false,
                claims: HashSet::new(),
                warm: prewarm::Warm::default(),
            }),
            window,
            log,
            clock: RwLock::new(Box::new(wall_now)),
            me: me.clone(),
            held: Mutex::new(HashMap::new()),
            used: AtomicU64::new(0),
            wake: Arc::new((Mutex::new(false), Condvar::new())),
            inbox: std::sync::OnceLock::new(),
            mux: std::sync::OnceLock::new(),
            live: Mutex::new(None),
            #[cfg(test)]
            fail_outbox: AtomicBool::new(false),
            #[cfg(test)]
            block_on_spawn: AtomicBool::new(false),
        })
    }

    /// Deliver messages through Claude's inbox where a chat has a live hook record (set once, at
    /// startup; later calls are ignored).
    pub fn set_inbox(&self, link: super::inbox::InboxLink) {
        let _ = self.inbox.set(link);
    }

    /// Read phone chats' live state from Claude's hook event logs in `dir` (set once, at startup).
    pub fn set_live(&self, dir: PathBuf) {
        *lock(&self.live) = Some(super::live::LiveHub::new(dir));
    }

    fn now(&self) -> f64 {
        (self.clock.read().unwrap_or_else(|p| p.into_inner()))()
    }

    fn inner(&self) -> MutexGuard<'_, Inner> {
        lock(&self.inner)
    }

    fn ready(inner: &Inner) -> Result<()> {
        if inner.blocked {
            return Err(err(503, "registry_blocked", "The session list could not be read; retrying"));
        }
        Ok(())
    }

    /// Write the registry. False when it was not written (blocked, or the write failed: then
    /// `save_failed` is set too).
    fn save(&self, inner: &mut Inner) -> bool {
        if inner.blocked {
            return false; // never overwrite a registry we could not read
        }
        if let Err(e) = inner.reg.save() {
            (self.log)(&format!("cbox registry save failed: {e}"));
            inner.save_failed = true;
            return false;
        }
        true
    }

    fn save_error() -> ApiError {
        err(500, "save_failed", "The change could not be saved on the PC")
    }

    /// A session as the API shows it (adds `viewer_available`): the last saved copy while a newer
    /// change waits for its registry write.
    pub fn outward(&self, mut session: Value) -> Value {
        if let Some(saved) = session["id"].as_str().and_then(|id| lock(&self.held).get(id).cloned()) {
            session = saved;
        }
        if session.is_object() {
            session["viewer_available"] = json!(self.viewer_available.load(Ordering::SeqCst));
        }
        session
    }

    /// The session as the PC knows it (decisions use this; replies use [`Manager::get`]).
    fn current(&self, id: &str) -> Result<Value> {
        let inner = self.inner();
        Self::ready(&inner)?;
        inner.reg.get(id).ok_or_else(not_found)
    }

    pub fn get(&self, id: &str) -> Result<Value> {
        let inner = self.inner();
        Self::ready(&inner)?;
        let session = inner.reg.get(id).ok_or_else(not_found)?;
        Ok(lock(&self.held).get(id).cloned().unwrap_or(session))
    }

    /// 503 `registry_blocked` while the registry can't be read (never an empty list).
    pub fn sessions(&self, archived: bool) -> Result<Vec<Value>> {
        let inner = self.inner();
        Self::ready(&inner)?;
        // The projection first (the last saved copy of a session whose change is not saved yet),
        // then the filter: a list never shows an unsaved archive or hides an unsaved unarchive.
        Ok(inner.reg.sessions().into_iter().map(|s| self.outward(s)).filter(|s| archived || state_of(s) != "archived").collect())
    }

    /// Sessions holding a slot: live or closing in the registry, being launched, plus any `cb-*`
    /// process still running (a failed kill, an orphan) — real processes count, not just rows.
    fn active_count(&self, inner: &Inner) -> usize {
        let mut ids: HashSet<String> =
            inner.reg.sessions().iter().filter(|s| is_active(s)).filter_map(|s| s["id"].as_str().map(str::to_owned)).collect();
        ids.extend(inner.launching.iter().cloned());
        for (name, info) in self.host.sessions() {
            if name.starts_with("cb-") && !info.pane_dead {
                ids.insert(info.owner);
            }
        }
        if let Some(spare) = &inner.warm.spare {
            ids.remove(&spare.id); // the warm spare never takes a slot
        }
        ids.len()
    }

    fn epoch_of(inner: &Inner, id: &str) -> u64 {
        inner.rt.get(id).map_or(0, |rt| rt.epoch)
    }

    /// Monitor work started for launch `epoch` still applies (same launch, still live).
    fn still(inner: &Inner, id: &str, epoch: u64) -> bool {
        Self::epoch_of(inner, id) == epoch && inner.reg.get(id).is_some_and(|s| is_live(&s))
    }

    /// Apply fields; emit `status` for state/activity/prompt changes, `session` for the rest.
    /// A prompt gets its `revision` and option ids here. Every applied change bumps the session's
    /// `epoch` (`max(previous + 1, now in ms)`). A durable change (anything but activity, prompt,
    /// last_active, agents_running and live-to-live state moves) is published only once it is
    /// saved; if the save fails it stays in memory and [`Manager::flush`] publishes it later.
    fn update(&self, inner: &mut Inner, id: &str, mut fields: Vec<(&str, Value)>) -> Option<Value> {
        let mut session = inner.reg.get(id)?;
        let saved = session.clone();
        for (k, v) in fields.iter_mut() {
            if *k == "prompt" {
                if v.is_null() {
                    // A prompt that shows up again later is a new prompt (new revision).
                    let rt = self.runtime(inner, id);
                    rt.prompt_fp.clear();
                    rt.prompt_miss = 0;
                    rt.prompt_live.store(0, Ordering::SeqCst);
                } else {
                    *v = self.stamp_prompt(inner, id, v.take());
                    let revision = v["revision"].as_u64().unwrap_or(0);
                    self.runtime(inner, id).prompt_live.store(revision, Ordering::SeqCst);
                }
            }
        }
        let changed: HashSet<&str> = fields.iter().filter(|(k, v)| &session[*k] != v).map(|(k, _)| *k).collect();
        if changed.is_empty() {
            return Some(session);
        }
        let was_live = is_live(&session);
        for (k, v) in fields {
            session[k] = v;
        }
        let previous = session["epoch"].as_u64().unwrap_or(0);
        session["epoch"] = json!(next_epoch(previous, self.now()));
        let session = inner.reg.put(session);
        let quiet: HashSet<&str> = ["activity", "prompt", "last_active", "agents_running", "live"].into();
        let live_move = was_live && is_live(&session);
        let durable = changed.iter().any(|k| !quiet.contains(k) && !(*k == "state" && live_move));
        if durable && !self.save(inner) {
            if inner.unpublished.insert(id.to_owned()) {
                lock(&self.held).entry(id.to_owned()).or_insert(saved);
            }
        }
        if inner.unpublished.contains(id) {
            return Some(session); // not published before it is saved
        }
        if changed.iter().any(|k| ["state", "activity", "prompt", "live"].contains(k)) {
            self.publish_status(&session);
        }
        if changed.iter().any(|k| !["activity", "prompt", "last_active", "live"].contains(k)) {
            self.bus.publish("session", json!({"session": self.outward(session.clone())}));
        }
        Some(session)
    }

    fn publish_status(&self, session: &Value) {
        self.bus.publish("status", json!({"session_id": session["id"], "state": session["state"],
            "activity": session["activity"], "prompt": session["prompt"], "epoch": session["epoch"], "live": session["live"]}));
    }

    /// Save and publish changes whose save failed earlier (monitor tick).
    fn flush(&self) {
        let mut inner = self.inner();
        if inner.unpublished.is_empty() || inner.blocked || !self.save(&mut inner) {
            return;
        }
        lock(&self.held).clear();
        for id in std::mem::take(&mut inner.unpublished) {
            if let Some(session) = inner.reg.get(&id) {
                self.publish_status(&session);
                self.bus.publish("session", json!({"session": self.outward(session)}));
            }
        }
    }

    /// Undo an unsaved change an API call must refuse (create/resume/patch): back to `before`.
    fn roll_back(&self, inner: &mut Inner, before: Option<Value>, id: &str) {
        match before {
            Some(before) => {
                inner.reg.put(before);
            }
            None => {
                inner.reg.sessions.remove(id);
            }
        }
        inner.unpublished.remove(id);
        lock(&self.held).remove(id);
    }

    /// Stamp a prompt with its revision. The identity is the dialog's `_ident` (kind, title, box
    /// body, labels) when the screen parser supplied one, else kind + title + labels.
    fn stamp_prompt(&self, inner: &mut Inner, id: &str, mut prompt: Value) -> Value {
        let ident = prompt.as_object_mut().and_then(|o| o.remove("_ident")).and_then(|v| v.as_str().map(str::to_owned));
        let fp = ident.unwrap_or_else(|| prompt_fp(&prompt));
        let rt = self.runtime(inner, id);
        // A new dialog, or the same dialog in a new launch: a new revision (an answer to the card
        // of an earlier launch never lands on this one).
        if rt.prompt_fp != fp || rt.prompt_epoch != rt.epoch {
            rt.prompt_fp = fp;
            rt.prompt_epoch = rt.epoch;
            rt.prompt_rev = next_revision(rt.prompt_rev, wall_now());
        }
        rt.prompt_miss = 0;
        prompt["revision"] = json!(rt.prompt_rev);
        stamp_option_ids(&mut prompt);
        prompt
    }

    /// A parsed dialog as a prompt value carrying its identity for [`Manager::stamp_prompt`].
    /// 1.9.0: a `clipped` dialog also carries `full_body` (optional wire field: its whole visible
    /// body, bounded, for the phone's scrollable card; older apps ignore it).
    fn prompt_value(prompt: &super::model::Prompt, ident: &str) -> Value {
        let mut v = serde_json::to_value(prompt).unwrap_or_default();
        if let Some(full) = full_body(prompt, ident) {
            v["full_body"] = json!(full);
        }
        v["_ident"] = json!(ident);
        v
    }

    /// Engine v2 runs (cbox.json `"engine"`, default v2).
    fn v2(&self) -> bool {
        self.conf.engine == Engine::V2
    }

    /// A prompt value (from [`Manager::prompt_value`] or a fallback card) as a state-machine card.
    fn card(prompt: Value) -> Card {
        Card::new(prompt["kind"].as_str().unwrap_or("unknown").to_owned(), prompt)
    }

    /// Engine v2: feed one event to the session's state machine and publish what it changed. The
    /// machine's phase (and a cleared card) are synced from the registry first, so lifecycle code
    /// that sets the state directly (launch, close, stop, resume, keys) never leaves it behind.
    /// Returns the effects the caller acts on beyond the publish (`Stop`).
    fn drive(&self, inner: &mut Inner, id: &str, event: sm::Event) -> Vec<sm::Effect> {
        let Some(session) = inner.reg.get(id) else { return Vec::new() };
        let Some(phase) = Phase::from_wire(state_of(&session)) else { return Vec::new() };
        let rt = self.runtime(inner, id);
        let mut cur = rt.sm.clone();
        cur.phase = phase;
        if session["prompt"].is_null() {
            cur.card = None;
        } else if cur.card.is_none() {
            cur.card = Some(Self::card(session["prompt"].clone()));
        }
        let (next, effects) = sm::next(&cur, &event);
        // v1 flags shared code still reads.
        rt.start_pump = next.handed;
        rt.start_turn = next.start_turn;
        rt.start_typed = next.start_typed;
        rt.started |= next.started;
        rt.sm = next.clone();
        let mut fields: Vec<(&str, Value)> = Vec::new();
        if next.phase != cur.phase {
            fields.push(("state", json!(next.phase.as_str())));
        }
        if next.card != cur.card {
            fields.push(("prompt", next.card.as_ref().map_or(Value::Null, |c| c.value.clone())));
        }
        let mut kick = false;
        for effect in &effects {
            match effect {
                sm::Effect::ClearActivity => fields.push(("activity", Value::Null)),
                sm::Effect::Kick => kick = true,
                sm::Effect::Stop(_) => {}
            }
        }
        // Turn start and turn end are both chat activity: stamped only at the start, the list
        // showed the prompt's age instead of Claude's last reply's.
        if next.phase != cur.phase && (matches!(next.phase, Phase::Working) || matches!(cur.phase, Phase::Working)) {
            fields.push(("last_active", json!(self.now())));
        }
        if !fields.is_empty() {
            self.update(inner, id, fields);
        }
        if kick {
            self.kick(inner, id);
        }
        effects
    }

    /// The card was answered from the phone (a pick, or keys that closed it): back to where the
    /// dialog came from (v2: the machine's `back`; v1: `unclear_from` / `waited_from_idle`).
    fn after_answer(&self, inner: &mut Inner, id: &str) -> Option<Value> {
        if self.v2() {
            let rt = self.runtime(inner, id);
            rt.unclear_since = 0.0;
            rt.unclear_from = None;
            rt.waited_from_idle = false;
            self.drive(inner, id, sm::Event::Answered);
            return inner.reg.get(id);
        }
        let rt = self.runtime(inner, id);
        let next = match rt.unclear_from.take() {
            Some(before) => before,
            None if std::mem::take(&mut rt.waited_from_idle) => "idle".to_owned(),
            None => "working".to_owned(),
        };
        rt.waited_from_idle = false;
        rt.unclear_since = 0.0;
        rt.prompt_miss = 0;
        self.update(inner, id, vec![("state", json!(next)), ("prompt", Value::Null)])
    }

    /// Engine v2: Claude's own pid file for this launch (`<config dir>/sessions/<pid>.json`,
    /// every field optional) as a state-machine event; None = unchanged since the last read.
    /// A missing or unreadable file is [`sm::Event::StatusGone`] (transcript + hooks carry on).
    fn pid_event(&self, inner: &mut Inner, id: &str, proc: &PtyProc) -> Option<sm::Event> {
        let session = inner.reg.get(id)?;
        let pid = proc.pid()?;
        let config = self.conf.config_for(&session);
        let file = config.join("sessions").join(format!("{pid}.json"));
        let entry = std::fs::metadata(&file)
            .ok()
            .filter(|m| m.len() <= 64 * 1024)
            .and_then(|_| std::fs::read_to_string(&file).ok())
            .and_then(|text| super::pidfile::parse(&text, &file, &config))
            // Another process's file (a reused pid, a stale file): not this launch's.
            .filter(|e| e.pid.is_none_or(|p| p == pid))
            .filter(|e| e.session_id.as_deref().is_none_or(|sid| Some(sid) == session["sid"].as_str() || !valid_session_id(sid)));
        let rt = self.runtime(inner, id);
        let Some(entry) = entry else {
            let was = rt.pid_seen.take();
            return was.map(|_| sm::Event::StatusGone);
        };
        let stamp = entry.status_updated_at.or(entry.updated_at).unwrap_or(0);
        let status = entry.status.clone().unwrap_or_default();
        let key = (stamp, format!("{status}\u{1f}{}", entry.waiting_for.as_deref().unwrap_or("")));
        if rt.pid_seen.as_ref() == Some(&key) {
            return None;
        }
        rt.pid_seen = Some(key);
        let status = sm::Status::parse(entry.status.as_deref());
        let card = (status == sm::Status::Waiting).then(|| {
            let pane = proc.capture(SCREEN);
            match parse_dialog(Some(&pane), false).filter(|(p, _)| p.kind != "unknown") {
                Some((p, ident)) if proc.frame_current() => Some(Self::card(Self::prompt_value(&p, &ident))),
                // Only a permission makes a card without a readable dialog (never "dialog open").
                _ if entry.waiting_for.as_deref().is_some_and(|w| w.to_lowercase().contains("permission")) => {
                    Some(Self::card(json!({"kind": "permission", "title": "Claude needs your permission",
                                            "lines": screen_lines(&proc.capture(40)), "options": []})))
                }
                _ => None,
            }
        }).flatten();
        let at = (stamp > 0).then(|| stamp as f64 / 1000.0);
        Some(sm::Event::StatusFile { status, at, card })
    }

    pub fn cwd_choices(&self) -> Vec<String> {
        Self::cwd_choices_of(&self.conf, &self.inner())
    }

    fn cwd_choices_of(conf: &CboxConf, inner: &Inner) -> Vec<String> {
        let mut out: Vec<String> = Vec::new();
        let recent = inner.reg.sessions().into_iter().rev().filter_map(|s| s["cwd"].as_str().map(str::to_owned));
        for raw in conf.cwds.iter().cloned().chain(recent) {
            if !raw.is_empty() && !out.contains(&raw) {
                out.push(raw);
            }
        }
        out
    }

    /// The allowlisted folder (as configured) matching `raw`. The match is lexical, so a
    /// caller-supplied path (a UNC share, say) is never touched; only the chosen allowlisted folder
    /// is checked on disk, with no lock held.
    fn check_cwd(&self, raw: &Value) -> Result<String> {
        let bad = || err(400, "bad_cwd", "That folder is not in the allowed list");
        let raw = raw.as_str().filter(|s| !s.is_empty() && s.len() <= 1024 && !s.contains('\0')).ok_or_else(bad)?;
        let wanted = norm_path(raw);
        let choice = self.cwd_choices().into_iter().find(|c| norm_path(c) == wanted).ok_or_else(bad)?;
        if !Path::new(&choice).is_dir() {
            return Err(bad());
        }
        Ok(choice)
    }

    fn compose(&self, text: &Value, attachments: &Value) -> Result<String> {
        let text = match text {
            Value::Null => "",
            Value::String(s) => s.as_str(),
            _ => return Err(err(400, "bad_text", "Text must be a string")),
        };
        if text.len() > MAX_TEXT {
            return Err(err(413, "too_long", "The message is longer than 64 KiB"));
        }
        let mut lines = vec![text.to_owned()];
        match attachments {
            Value::Null => {}
            Value::Array(ids) => {
                for id in ids {
                    lines.push(format!("[attached: {}]", self.attachment(id)?.display()));
                }
            }
            _ => return Err(err(400, "bad_attachment", "attachment_ids must be a list")),
        }
        let full = lines.join("\n");
        if full.trim().is_empty() {
            return Err(err(400, "bad_text", "Text is required"));
        }
        Ok(full)
    }

    fn attachment(&self, id: &Value) -> Result<PathBuf> {
        attachment_in(self.conf.attach_dir.as_deref(), id)
    }

    /// A hook-supplied transcript path: `<projects>/<folder>/<sid>.jsonl`, absolute, no `..`, and
    /// (once it exists) really inside the projects folder.
    fn valid_transcript(&self, projects: &Path, path: &str, sid: &str) -> bool {
        let p = Path::new(path);
        if !p.is_absolute() || p.components().any(|c| matches!(c, Component::ParentDir | Component::CurDir)) {
            return false;
        }
        if p.file_name().and_then(|n| n.to_str()) != Some(format!("{sid}.jsonl").as_str()) {
            return false;
        }
        let Some(grand) = p.parent().and_then(Path::parent) else { return false };
        if norm_path(&grand.to_string_lossy()) != norm_path(&projects.to_string_lossy()) {
            return false;
        }
        match std::fs::symlink_metadata(p) {
            Err(e) if e.kind() == std::io::ErrorKind::NotFound => {
                // Not written yet: the lexical checks hold, and its folder must not be a link.
                match std::fs::symlink_metadata(p.parent().unwrap_or(p)) {
                    Err(e) => e.kind() == std::io::ErrorKind::NotFound,
                    Ok(m) => m.is_dir() && !crate::files::is_reparse(&m),
                }
            }
            Err(_) => false, // fail closed
            // Checked again on every read (the reader's guard); this is the early refusal.
            Ok(_) => super::transcript::contained(projects, p).unwrap_or(false),
        }
    }

    fn transcript_path(&self, session: &Value, sid: Option<&str>) -> PathBuf {
        let sid = sid.unwrap_or_else(|| session["sid"].as_str().unwrap_or_default());
        if Some(sid) == session["sid"].as_str()
            && let Some(path) = session["transcript"].as_str().filter(|p| !p.is_empty())
        {
            return PathBuf::from(path);
        }
        let projects = self.conf.projects_for(session);
        find_transcript(&projects, sid).unwrap_or_else(|| {
            projects.join(cwd_slug(session["cwd"].as_str().unwrap_or_default())).join(format!("{sid}.jsonl"))
        })
    }

    fn runtime<'a>(&self, inner: &'a mut Inner, id: &str) -> &'a mut Runtime {
        let root = self.conf.root.clone();
        inner.rt.entry(id.to_owned()).or_insert_with(|| Runtime {
            hooks: hook::hooks_path(&root, id).map(HookTail::new),
            ..Runtime::default()
        })
    }

    fn ensure_reader(&self, inner: &mut Inner, session: &Value, sid: &str) {
        let id = session["id"].as_str().unwrap_or_default().to_owned();
        let path = self.transcript_path(session, Some(sid));
        let home = self.conf.home.clone();
        let rt = self.runtime(inner, &id);
        if !rt.readers.contains_key(sid) {
            let mut reader = TranscriptReader::new(path, id.clone(), self.conf.send_files(), Some(home));
            reader.guard = Some(self.conf.projects_for(session));
            rt.readers.insert(sid.to_owned(), reader);
            rt.ev_idx.insert(sid.to_owned(), 0);
        }
    }

    fn wire(message: &Message, offset: usize) -> Value {
        let mut value = serde_json::to_value(message).unwrap_or_default();
        value["seq"] = json!(message.seq as usize + offset);
        value
    }

    // ---------------------------------------------------------------- delivery (input queue)

    fn transcript_total(rt: &Runtime, session: &Value) -> usize {
        let mut sids: Vec<&str> = session["sids"].as_array().into_iter().flatten().filter_map(Value::as_str).collect();
        sids.push(session["sid"].as_str().unwrap_or_default());
        sids.iter().map(|s| rt.counts.get(*s).copied().unwrap_or(0)).sum()
    }

    /// The not-yet-in-the-transcript form of a queued message (`id` = `client-<client_id>`).
    fn synthetic(id: &str, entry: &Outgoing, seq: usize, hold: Option<&str>) -> Value {
        json!({"id": format!("client-{}", entry.client_id), "chatId": id, "seq": seq, "role": "user",
               "text": entry.text, "status": "done", "activity": [], "attachments": [], "created": entry.created,
               "model": null, "error": entry.error, "agents": [], "sites": [],
               "client_id": entry.client_id, "delivery": entry.wire_delivery(),
               "hold": if entry.delivery == "pending" { hold } else { None }})
    }

    /// Why a pending message is not being typed (shown under it): `unsent_above` = an earlier
    /// message's text may still be on Claude's input line (not submitted); `draft` = Claude's
    /// input box holds other text (typed on the PC); `screen` = Claude's screen does not show its
    /// input box.
    fn hold_of(rt: &Runtime, entry: &Outgoing) -> Option<&'static str> {
        if entry.delivery != "pending" {
            return None;
        }
        if rt.held.as_ref().is_some_and(|h| !(entry.resubmit && *h == entry.client_id)) {
            return Some("unsent_above");
        }
        if rt.draft {
            return Some("draft");
        }
        if rt.unclear_since > 0.0 || rt.unclear_from.is_some() {
            return Some("screen");
        }
        None
    }

    /// (seq, created) of every transcript message the monitor has read (all sids, wire seqs).
    fn timeline(rt: &Runtime, session: &Value) -> Vec<(i64, f64)> {
        let mut sids: Vec<&str> = session["sids"].as_array().into_iter().flatten().filter_map(Value::as_str).collect();
        sids.push(session["sid"].as_str().unwrap_or_default());
        let mut out = Vec::new();
        let mut offset = 0;
        for sid in sids {
            if let Some(reader) = rt.readers.get(sid) {
                out.extend(reader.timeline().into_iter().map(|(seq, created)| ((seq as usize + offset) as i64, created)));
            }
            offset += rt.counts.get(sid).copied().unwrap_or(0);
        }
        out
    }

    /// When a queued message was sent (typed, else queued).
    fn sent_at(entry: &Outgoing) -> f64 {
        if entry.typed > 0.0 { entry.typed } else { entry.created }
    }

    /// Where a confirmed message with no transcript row (a slash command, a bash line, an echo
    /// that never paired) shows among the transcript messages: the seq of the message before the
    /// first one created after it was sent (it sorts after that one by its send time). None: it
    /// was sent before the whole transcript or after all of it (it stays at the bottom).
    fn placed_seq(timeline: &[(i64, f64)], sent: f64) -> Option<i64> {
        let next = timeline.iter().position(|(_, created)| *created > sent)?;
        (next > 0).then(|| timeline[next - 1].0)
    }

    /// Synthetic message for `client_id` as it stands now: a confirmed one with no transcript row
    /// where it was sent among the transcript messages (as in [`Manager::all_messages`]), others
    /// after the transcript (transcript seqs are one-based: the first one below gets `total + 1`,
    /// never the last transcript message's seq) and the entries before them not placed so.
    fn message_of(&self, inner: &mut Inner, id: &str, client_id: &str) -> Value {
        let session = inner.reg.get(id).unwrap_or_default();
        let rt = self.runtime(inner, id);
        let total = Self::transcript_total(rt, &session);
        let visible: Vec<&Outgoing> = rt.outbox.iter().filter(|e| e.matched.is_none()).collect();
        if let Some(pos) = visible.iter().position(|e| e.client_id == client_id) {
            let timeline = if visible[..=pos].iter().any(|e| e.delivery == "delivered") { Self::timeline(rt, &session) } else { Vec::new() };
            let place = |e: &Outgoing| if e.delivery == "delivered" { Self::placed_seq(&timeline, Self::sent_at(e)) } else { None };
            if let Some(seq) = place(visible[pos]) {
                let mut m = Self::synthetic(id, visible[pos], 0, None);
                m["seq"] = json!(seq);
                m["created"] = json!(Self::sent_at(visible[pos]));
                return m;
            }
            let below = visible[..pos].iter().filter(|e| place(e).is_none()).count();
            return Self::synthetic(id, visible[pos], total + 1 + below, Self::hold_of(rt, visible[pos]));
        }
        match rt.outgoing(client_id) {
            Some(entry) => {
                let mut m = Self::synthetic(id, entry, total, None);
                if let Some(matched) = &entry.matched {
                    m["id"] = json!(matched);
                }
                m
            }
            None => Value::Null,
        }
    }

    fn publish_message(&self, inner: &mut Inner, id: &str, client_id: &str) {
        let message = self.message_of(inner, id, client_id);
        self.bus.publish("message", json!({"session_id": id, "message": message}));
    }

    /// Write the session's outbox to disk (false + logged when that failed).
    fn persist_outbox(&self, inner: &Inner, id: &str) -> bool {
        let empty = Vec::new();
        let outbox = inner.rt.get(id).map_or(&empty, |rt| &rt.outbox);
        #[cfg(test)]
        if self.fail_outbox.load(Ordering::SeqCst) {
            return false;
        }
        match save_outbox(&self.conf.root, id, outbox) {
            Ok(()) => true,
            Err(e) => {
                (self.log)(&format!("cbox {}: saving the input queue failed: {e}", pty_name(id)));
                false
            }
        }
    }

    fn set_delivery(&self, inner: &mut Inner, id: &str, client_id: &str, delivery: &'static str, error: Option<&str>) {
        let now = self.now();
        let rt = self.runtime(inner, id);
        let Some(entry) = rt.outbox.iter_mut().find(|e| e.client_id == client_id) else { return };
        entry.delivery = delivery;
        entry.error = error.map(str::to_owned);
        entry.changed = now;
        self.persist_outbox(inner, id);
        self.publish_message(inner, id, client_id);
    }

    /// Every queued message not being typed fails with `error` (the session stopped before it
    /// could be typed). One being typed is settled by its pump when the writer answers; one
    /// typed but not confirmed yet turns `unconfirmed` (it still pairs with the transcript).
    fn fail_pending(&self, inner: &mut Inner, id: &str, error: &str) {
        let typed: Vec<String> = inner
            .rt
            .get(id)
            .map(|rt| rt.outbox.iter().filter(|e| e.delivery == "submitting" && e.typed > 0.0).map(|e| e.client_id.clone()).collect())
            .unwrap_or_default();
        for client_id in typed {
            self.set_delivery(inner, id, &client_id, "failed", Some("unconfirmed"));
        }
        let pending: Vec<String> = inner
            .rt
            .get(id)
            .map(|rt| rt.outbox.iter().filter(|e| e.delivery == "pending").map(|e| e.client_id.clone()).collect())
            .unwrap_or_default();
        for client_id in pending {
            // P3-1: a queued retry still waiting on an earlier copy that may have reached Claude
            // keeps that status (`unconfirmed`, with that copy's typing time and floor), so a
            // later retry still waits for that copy's late hook or row instead of typing it twice.
            let late = inner.rt.get_mut(id).and_then(|rt| rt.outbox.iter_mut().find(|e| e.client_id == client_id))
                .filter(|e| e.late_copy())
                .map(|e| e.typed = e.retry_of)
                .is_some();
            self.set_delivery(inner, id, &client_id, "failed", Some(if late { "unconfirmed" } else { error }));
        }
    }

    fn keep_entry(e: &Outgoing, now: f64) -> bool {
        match e.delivery {
            "pending" | "submitting" => true,
            "failed" => now - e.changed < FAILED_KEEP,
            _ => now - e.changed < DELIVERED_KEEP,
        }
    }

    fn prune_outbox(rt: &mut Runtime, now: f64) {
        // The withheld draft's entry stays while it is unsettled (it settles the residue).
        let held = rt.held.clone();
        let is_held = |e: &Outgoing| held.as_deref() == Some(e.client_id.as_str());
        rt.outbox.retain(|e| is_held(e) || Self::keep_entry(e, now));
        while rt.outbox.len() > OUTBOX_MAX {
            match rt.outbox.iter().position(|e| !e.waiting() && !is_held(e)) {
                Some(pos) => rt.outbox.remove(pos),
                None => break,
            };
        }
    }

    /// Queue a message (a failed one with the same client_id is replaced, so a retry reuses it).
    /// It is on disk before this returns (500 `save_failed` otherwise, nothing queued).
    fn enqueue(&self, inner: &mut Inner, id: &str, client_id: Option<String>, text: String) -> Result<String> {
        let client_id = self.enqueue_quiet(inner, id, client_id, text)?;
        self.publish_message(inner, id, &client_id);
        Ok(client_id)
    }

    /// [`Manager::enqueue`] without publishing (create publishes after its session is saved).
    fn enqueue_quiet(&self, inner: &mut Inner, id: &str, client_id: Option<String>, text: String) -> Result<String> {
        let now = self.now();
        let client_id = client_id.unwrap_or_else(new_uuid);
        let rt = self.runtime(inner, id);
        Self::prune_outbox(rt, now);
        if rt.outbox.iter().filter(|e| e.waiting()).count() >= OUTBOX_MAX {
            return Err(err(429, "too_many", "Too many messages are waiting for this session"));
        }
        let replaced = rt.outbox.iter().position(|e| e.client_id == client_id).map(|i| rt.outbox.remove(i));
        // A retried `not_submitted` message that is the withheld draft (its text may still be on
        // the input line): Enter only. The writer presses it only if the box shows that text
        // right then; a box seen empty instead turns it back into a normal paste (see `pump`).
        let resubmit = replaced.as_ref().is_some_and(|e| e.error.as_deref() == Some("not_submitted") && e.text == text)
            && rt.held.as_deref() == Some(client_id.as_str());
        // P3-E: a retry of a copy that may have reached Claude keeps when that copy was typed and
        // where its echo would show, so a late hook or transcript row settles it (never typed twice).
        let late = replaced.as_ref().filter(|e| {
            e.delivery == "failed" && e.typed > 0.0 && e.text == text && e.error.as_deref().is_some_and(|x| UNSURE.contains(&x))
        });
        let (retry_of, floor, floor_sid) = late.map_or((0.0, 0, None), |e| (e.typed, e.floor, e.floor_sid.clone()));
        // A retry of a posted copy keeps where that copy's enqueue record would be: it settles it.
        let (posted, byte_floor) = late.map_or((false, 0), |e| (e.posted, e.byte_floor));
        rt.outbox.push(Outgoing {
            client_id: client_id.clone(),
            text,
            delivery: "pending",
            error: None,
            created: now,
            changed: now,
            floor,
            floor_sid,
            matched: None,
            resubmit,
            typed: 0.0,
            tries: 0,
            retry_of,
            posted,
            byte_floor,
        });
        if !self.persist_outbox(inner, id) {
            let rt = self.runtime(inner, id);
            rt.outbox.retain(|e| e.client_id != client_id);
            if let Some(old) = replaced {
                rt.outbox.push(old);
            }
            return Err(Self::save_error());
        }
        Ok(client_id)
    }

    /// Start the session's pump worker if messages are waiting and none runs (monitor, send and
    /// the start phase call this). One pump per session, so the order holds; it runs on its own
    /// thread, so a stuck input never stalls the monitor or an HTTP call.
    fn kick(&self, inner: &mut Inner, id: &str) {
        let sid = inner.reg.get(id).and_then(|s| s["sid"].as_str().map(str::to_owned)).unwrap_or_default();
        let rt = self.runtime(inner, id);
        if rt.pumping || !rt.outbox.iter().any(|e| e.delivery == "pending") {
            return;
        }
        // A draft not ours in the input box: nothing is typed until the box is seen empty. A
        // message for Claude's inbox never touches the box (inbox-now): the pump decides.
        if rt.draft && (sid.is_empty() || !self.inbox.get().is_some_and(|l| l.target(&sid, Some(id)).is_some())) {
            return;
        }
        let Some(me) = self.me.upgrade() else { return };
        rt.pumping = true;
        let owned = id.to_owned();
        let spawned = std::thread::Builder::new().name("cbox-pump".into()).spawn(move || me.pump(&owned));
        if spawned.is_err() {
            self.runtime(inner, id).pumping = false; // the next monitor tick tries again
        }
    }

    /// inbox-now: the client id of the next queued message if it goes to Claude's inbox (not a
    /// command, not an Enter-only resubmit, the chat's hook record live), so it need not wait for
    /// Claude to be idle. None also for [`INBOX_RETRY_S`] after the inbox refused a mid-turn post.
    /// The record is looked up with the lock dropped.
    fn next_via_inbox(&self, id: &str) -> Option<String> {
        let link = self.inbox.get()?;
        let (sid, cid) = {
            let inner = self.inner();
            let now = self.now();
            let sid = inner.reg.get(id).and_then(|s| s["sid"].as_str().map(str::to_owned)).filter(|s| !s.is_empty())?;
            let rt = inner.rt.get(id)?;
            if now - rt.inbox_refused < INBOX_RETRY_S && rt.inbox_refused > 0.0 {
                return None;
            }
            let e = rt.outbox.iter().find(|e| e.delivery == "pending")?;
            if e.resubmit || is_command(&e.text) {
                return None;
            }
            (sid, e.client_id.clone())
        };
        link.target(&sid, Some(id)).map(|_| cid)
    }

    /// inbox-now: wait up to [`POST_ACK_WAIT`] for a posted message's `queue-operation` enqueue
    /// record (after its `byte_floor`) and mark it delivered. Without it, it stays on its way in:
    /// its transcript row or hook may still come, else the monitor's confirm window decides.
    fn confirm_posted(&self, id: &str, cid: &str) {
        let deadline = Instant::now() + POST_ACK_WAIT;
        loop {
            let found = {
                let inner = self.inner();
                let Some(session) = inner.reg.get(id) else { return };
                let Some(e) = inner.rt.get(id).and_then(|rt| rt.outgoing(cid)) else { return };
                if e.delivery != "submitting" || !e.posted {
                    return; // settled meanwhile (its row paired, or the session stopped)
                }
                let path = self.transcript_path(&session, e.floor_sid.as_deref().filter(|s| !s.is_empty()));
                let (from, text) = (e.byte_floor, e.text.clone());
                drop(inner);
                enqueue_recorded(&path, from, &text)
            };
            if found {
                let mut inner = self.inner();
                if inner.rt.get(id).and_then(|rt| rt.outgoing(cid)).is_some_and(|e| e.delivery == "submitting") {
                    (self.log)(&format!("cbox {}: Claude queued the posted message", pty_name(id)));
                    self.set_delivery(&mut inner, id, cid, "delivered", None);
                }
                return;
            }
            if Instant::now() >= deadline {
                return;
            }
            std::thread::sleep(Duration::from_millis(50));
        }
    }

    /// The pump worker: type queued messages, oldest first, one paste+Enter job each, while the
    /// session can take input (idle/working with no prompt open; `starting` once the start phase
    /// hands over the first messages). The transcript is polled first so the message's floor (the
    /// transcript length its echo comes after) is current, then it is marked `submitting` and
    /// saved before the write. The writer checks the seal and the screen right before the paste
    /// and again right before the Enter (after the pause): a dialog before the paste leaves the
    /// message queued (the session turns `waiting`); a dialog or a close during the pause leaves
    /// the text typed but unsubmitted, and the message fails `not_submitted` (never retried
    /// blindly; a retry while the text is still on the line presses only Enter). While such text
    /// may be on the line no other message is typed (it would be glued to it).
    fn pump(&self, id: &str) {
        loop {
            let epoch = self.inner().rt.get(id).map_or(0, |rt| rt.epoch);
            self.poll_transcript(id, epoch);
            // inbox-now: the next message goes to Claude's inbox (its client id), so it need not
            // wait for idle (looked up with the lock dropped: the hook record and process table).
            let via_inbox = self.next_via_inbox(id);
            let picked = {
                let mut inner = self.inner();
                let now = self.now();
                let session = inner.reg.get(id).unwrap_or_default();
                let busy = inner.busy.contains(id);
                let sid = session["sid"].as_str().unwrap_or_default().to_owned();
                let rt = self.runtime(&mut inner, id);
                let state = state_of(&session);
                // Design (b): a message goes in only while Claude is idle (never into a running
                // turn), one at a time: the next waits until the last one is confirmed and the
                // turn it started has ended (the guard also wants an empty input box).
                let in_flight = rt.outbox.iter().any(|e| e.delivery == "submitting");
                // While starting: not into a turn a first message started (its UserPromptSubmit
                // came, no Stop yet): the next first message waits until Claude is idle again.
                let open = (state == "idle" || (state == "starting" && rt.start_pump && !rt.start_turn))
                    && session["prompt"].is_null()
                    && !busy
                    && !in_flight
                    && rt.epoch == epoch;
                // inbox-now: a message for Claude's inbox goes in while Claude works or shows a
                // dialog too: Claude queues it like a message typed mid-turn and takes it at the next
                // tool boundary (or once the dialog is answered, or at the turn's end). Nothing is
                // typed, so no prompt, draft or screen matters; still one at a time, in order.
                let inbox_open = matches!(state, "idle" | "working" | "waiting") && !busy && !in_flight && rt.epoch == epoch;
                let tpath = self.transcript_path(&session, Some(&sid));
                let proc = rt.proc.clone().filter(|p| !p.sealed() && p.exit_code().is_none());
                let residue = proc.as_ref().is_some_and(|p| p.residue());
                // The floor counts in the current transcript, if it was just read whole.
                let floor = match rt.readers.get(&sid) {
                    Some(r) if r.ok => (Some(sid.clone()), rt.counts.get(&sid).copied().unwrap_or(0)),
                    _ => (None, 0),
                };
                let held = rt.held.clone();
                let draft = rt.draft;
                let whole_read = rt.whole_read.clone();
                // P3-E: a queued retry whose earlier copy Claude took meanwhile (a hook with its
                // text after that copy was typed; a row pairs it in `match_outbox`) is delivered,
                // not typed.
                // N1/P2-1: only a hook of this launch that settled no other message counts, and it
                // is used up (one late hook settles one retry, the newest, like the hook would).
                let mut took: Vec<String> = Vec::new();
                // inbox-now: a retry of a posted copy whose enqueue record is there: Claude has it
                // (mid-turn there is no user record yet), never posted again.
                for e in rt.outbox.iter().filter(|e| e.late_copy() && e.posted && e.floor_sid.as_deref() == Some(sid.as_str())) {
                    if enqueue_recorded(&tpath, e.byte_floor, &e.text) {
                        took.push(e.client_id.clone());
                    }
                }
                for i in (0..rt.outbox.len()).rev() {
                    let e = &rt.outbox[i];
                    if !e.late_copy() {
                        continue;
                    }
                    if let Some(seen) = rt.prompts_seen.get_mut(&hook::prompt_digest(&e.text))
                        && seen.free > 0.0
                        && seen.free >= e.retry_of
                    {
                        seen.free = 0.0;
                        took.push(e.client_id.clone());
                    }
                }
                // 1.9.0 review round 3 (P1): a retry dropped its copy's match, and the row that copy
                // paired with may be one an earlier (incremental) read already went past. Before a
                // retry can be typed, every row of its transcript after its floor is checked, not
                // only rows new since the last read: one that pairs settles it, never typed.
                if rt.outbox.iter().any(|e| e.late_copy() && e.floor_sid.as_deref() == Some(sid.as_str()))
                    && let Some(reader) = rt.readers.get_mut(&sid)
                {
                    let low = rt.outbox.iter().filter(|e| e.late_copy()).map(|e| e.floor).min().unwrap_or(0);
                    let rows: Vec<(usize, Value)> = reader.messages().iter()
                        .filter(|m| m.seq as usize > low)
                        .map(|m| (m.seq as usize, Self::wire(m, 0)))
                        .filter(|(_, w)| w["role"] == "user")
                        .collect();
                    let keyed: Vec<(&str, usize, &Value)> = rows.iter().map(|(seq, w)| (sid.as_str(), *seq, w)).collect();
                    let open: Vec<String> = rt.outbox.iter().filter(|e| e.delivery != "delivered").map(|e| e.client_id.clone()).collect();
                    if Self::match_outbox(&mut rt.outbox, &keyed) {
                        took.extend(rt.outbox.iter().filter(|e| e.delivery == "delivered" && open.contains(&e.client_id)).map(|e| e.client_id.clone()));
                    }
                }
                if !took.is_empty() {
                    for e in rt.outbox.iter_mut().filter(|e| took.contains(&e.client_id)) {
                        e.delivery = "delivered";
                        e.error = None;
                        e.resubmit = false;
                        e.changed = now;
                    }
                    if rt.held.as_ref().is_some_and(|h| took.contains(h)) {
                        rt.held = None;
                        if let Some(p) = &rt.proc {
                            p.clear_residue();
                        }
                    }
                    self.persist_outbox(&inner, id);
                    for cid in &took {
                        self.publish_message(&mut inner, id, cid);
                    }
                    continue;
                }
                // While text may sit on the input line (the withheld draft) only that message's
                // own Enter-only retry may go, wherever it sits in the queue (a retry is queued
                // again at the end, behind messages sent meanwhile); everything else waits.
                let blocked = residue || held.is_some();
                // A retry of a copy that may have reached Claude waits LATE_GRACE after the tap
                // (in its place: nothing overtakes it) for that copy's late hook or row.
                let own_enter = |e: &Outgoing| e.resubmit && held.as_deref() == Some(e.client_id.as_str());
                let entry = rt.outbox.iter_mut().find(|e| e.delivery == "pending" && (!blocked || own_enter(e)))
                    .filter(|e| !(e.late_copy() && now - e.created < LATE_GRACE));
                // 1.9.0 review F1: a retry of a copy whose Enter (or paste) went in is typed only
                // when the transcript that copy's echo would be in was read whole (the file exists,
                // read to its end, no half-written row: [`TranscriptReader::whole`]) at least
                // LATE_GRACE after the tap, without it (Claude writes the user record when it takes
                // a message; a late copy pairs with it before this). Read whole but before that:
                // it waits for the next read. Missing, half written, unreadable or another
                // transcript: nothing proves the copy was lost, so it is not typed.
                // Round 2 (new P1): the withheld draft's own retry is not such a copy: its text is
                // still on the input line, so it presses only Enter (the writer checks the box
                // shows exactly that text right before) and keeps the held state.
                let late = entry.as_ref().filter(|e| e.late_copy() && !own_enter(e)).map(|e| {
                    match &whole_read {
                        Some((s, at)) if *s == sid && e.floor_sid.as_deref() == Some(s.as_str()) => {
                            if *at >= e.created + LATE_GRACE { Late::Absent } else { Late::Wait }
                        }
                        _ => Late::Unknown,
                    }
                });
                // May it be typed if the post is refused? Only where the old gate holds (idle).
                let typed_ok = open && !draft;
                // stop-live: after Esc from the phone Claude holds inbox posts until a prompt is
                // typed: the next message is typed once Claude is idle (typing it also releases
                // the hold; right after the Esc Claude may still show as working). A draft on the
                // line would block typing, so with one it goes as before.
                let skip_inbox = rt.phone_stop && !draft;
                let inbox_go = !skip_inbox && inbox_open && via_inbox.is_some() && entry.as_ref().map(|e| &e.client_id) == via_inbox.as_ref();
                match (typed_ok || inbox_go, entry, proc) {
                    (true, Some(_), _) if late == Some(Late::Wait) => {
                        rt.pumping = false;
                        None
                    }
                    (true, Some(entry), _) if late == Some(Late::Unknown) => {
                        entry.typed = entry.retry_of;
                        entry.delivery = "failed";
                        entry.error = Some("unconfirmed".into());
                        entry.changed = now;
                        let cid = entry.client_id.clone();
                        (self.log)(&format!("cbox {}: a retry may already have reached Claude (its transcript cannot tell); not typing it", pty_name(id)));
                        self.persist_outbox(&inner, id);
                        self.publish_message(&mut inner, id, &cid);
                        continue;
                    }
                    (true, Some(entry), Some(proc)) => {
                        if entry.resubmit && held.as_deref() != Some(entry.client_id.as_str()) {
                            entry.resubmit = false; // its text is gone from the line: typed whole
                        }
                        entry.delivery = "submitting";
                        (entry.floor_sid, entry.floor) = floor; // its echo comes after these (set before the write)
                        // Where its enqueue record would start, if it is posted (set before the post).
                        entry.byte_floor = std::fs::metadata(&tpath).map_or(0, |m| m.len());
                        entry.changed = now;
                        let picked = (entry.client_id.clone(), entry.text.clone(), entry.resubmit);
                        if self.persist_outbox(&inner, id) {
                            let entered = Arc::new(AtomicU64::new(0));
                            self.runtime(&mut inner, id).entering = Some((picked.0.clone(), entered.clone()));
                            Some((picked, proc, entered, sid.clone(), typed_ok, skip_inbox))
                        } else {
                            self.set_delivery(&mut inner, id, &picked.0, "failed", Some("save_failed"));
                            continue;
                        }
                    }
                    _ => {
                        rt.pumping = false;
                        None
                    }
                }
            };
            let Some(((client_id, text, resubmit), proc, entered, sid, typed_ok, skip_inbox)) = picked else { return };
            let entered_v2 = entered.clone();
            let weak = Arc::downgrade(&proc);
            let me = self.me.clone();
            // Before the paste: Claude's input box is on screen (at the current size; never a
            // dialog or an unclear frame). Right before the Enter (and before a resubmit's lone
            // Enter): the input box shows this text (or the collapsed paste marker). The seal is
            // checked by the writer.
            let sent = text.clone();
            let guard: Guard = Box::new(move |step| {
                let proc = weak.upgrade().ok_or("the program has exited")?;
                if proc.exit_code().is_some() {
                    return Err("the program has exited".into());
                }
                let enter = step > 0 || resubmit;
                input_ready(&proc, enter.then_some(sent.as_str()), true)?;
                if enter && let Some(m) = me.upgrade() {
                    entered.store(m.now().to_bits(), Ordering::SeqCst); // its Enter's bytes go next
                }
                Ok(())
            });
            // WP-B: through Claude's inbox when the chat has a live hook record. Nothing is typed,
            // so there is no screen check and no residue. Slash commands and `!bash` stay typed
            // (the inbox never runs them), as does a resubmit's lone Enter. `Unsent` = surely not
            // delivered: typed instead, right now. `Unknown` and Ok go on like a typed message:
            // `submitting` until its transcript row comes, else `unconfirmed` (never posted again
            // by itself; the post carries the client id as msg_id).
            let target = self.inbox.get().filter(|_| !resubmit && !skip_inbox && !is_command(&text)).and_then(|link| {
                link.target(&sid, Some(id)).map(|r| (link, r))
            });
            let posted = match target {
                Some((link, record)) => {
                    entered_v2.store(self.now().to_bits(), Ordering::SeqCst);
                    match link.post_to(&record, &text, &client_id) {
                        Ok(()) => {
                            (self.log)(&format!("cbox {}: message posted to Claude's inbox", pty_name(id)));
                            true
                        }
                        Err(super::inbox::PostError::Unknown(e)) => {
                            (self.log)(&format!("cbox {}: an inbox post may have gone out ({e}); the transcript decides", pty_name(id)));
                            true
                        }
                        Err(super::inbox::PostError::Unsent(e)) => {
                            (self.log)(&format!("cbox {}: inbox post refused ({e}); typing it", pty_name(id)));
                            entered_v2.store(0, Ordering::SeqCst);
                            false
                        }
                    }
                }
                None => false,
            };
            if !posted && !typed_ok {
                // inbox-now: it went in only because it was to be posted; Claude is not idle, so it
                // is not typed into the turn: back in the queue, typed once Claude is idle (no
                // mid-turn post for INBOX_RETRY_S, so a refusing inbox is not hammered).
                let mut inner = self.inner();
                let now = self.now();
                if let Some(rt) = inner.rt.get_mut(id) {
                    rt.entering = None;
                    rt.inbox_refused = now;
                }
                self.set_delivery(&mut inner, id, &client_id, "pending", None);
                self.runtime(&mut inner, id).pumping = false;
                return; // the monitor kicks it again
            }
            let result = if posted {
                drop(guard);
                Ok(())
            } else if self.v2() {
                drop(guard);
                self.deliver_v2(&proc, &text, resubmit, entered_v2.clone())
            } else if resubmit {
                proc.write_parts_guarded_wait(vec![(b"\r".to_vec(), Duration::ZERO)], guard)
            } else {
                // P3-3: Claude turns `\` + Enter into a new line: a message ending in `\` (a
                // Windows path) gets a space after it, so its Enter submits.
                let typed = if text.ends_with('\\') { format!("{text} ") } else { text.clone() };
                proc.paste_submit_guarded(&typed, self.conf.paste_enter_delay, guard)
            };
            let mut inner = self.inner();
            if let Some(rt) = inner.rt.get_mut(id)
                && rt.entering.as_ref().is_some_and(|(c, _)| *c == client_id)
            {
                rt.entering = None;
            }
            if result.is_ok() && inner.reg.get(id).is_some_and(|s| state_of(&s) == "starting") {
                // A new chat's timeline in the log (where its start time goes, 1.9.2 live check).
                let since = self.now() - self.runtime(&mut inner, id).launched;
                (self.log)(&format!("cbox {}: first message entered ({since:.1}s after its start)", pty_name(id)));
            }
            if !matches!(&result, Err(WriteError::Refused(why)) if why == SCREEN_UNCLEAR)
                && let Some(rt) = inner.rt.get_mut(id)
            {
                rt.unclear_since = 0.0;
            }
            // 1.9.0 review round 3 (P1): the monitor may have paired this message's transcript row
            // while the writer ran (the user's Enter on the PC submitted the paste): Claude took it. A
            // confirmed delivery is never turned back by what the writer saw after that.
            let confirmed = inner.rt.get(id).and_then(|rt| rt.outgoing(&client_id)).is_some_and(|e| e.delivery == "delivered" || e.matched.is_some());
            if confirmed && let Err(e) = &result {
                (self.log)(&format!("cbox {}: a message Claude already took ended the write with {e:?}; it stays delivered", pty_name(id)));
                let dialog = matches!(e, WriteError::Refused(why) | WriteError::Halted(why) if why == PROMPT_OPEN);
                if matches!(e, WriteError::Halted(_)) {
                    proc.clear_residue(); // our text was submitted: nothing of ours is on the line
                }
                let rt = self.runtime(&mut inner, id);
                if rt.held.as_deref() == Some(client_id.as_str()) {
                    rt.held = None;
                }
                if dialog && Self::still(&inner, id, epoch) {
                    self.show_dialog(&mut inner, id, &proc);
                }
                self.runtime(&mut inner, id).pumping = false;
                return; // the monitor kicks it again
            }
            match result {
                Ok(()) => {
                    // Typed and Enter pressed: still `submitting` until Claude confirms it
                    // (design (c): never assumed delivered).
                    let now = self.now();
                    let starting = Self::still(&inner, id, epoch)
                        && inner.reg.get(id).is_some_and(|s| state_of(&s) == "starting");
                    if starting && self.v2() {
                        self.drive(&mut inner, id, sm::Event::Typed);
                    }
                    if let Some(rt) = inner.rt.get_mut(id) {
                        rt.start_typed |= starting;
                        rt.idle_watch = now + IDLE_WATCH;
                        rt.settle_at = 0.0;
                        rt.draft = false;
                        if !posted {
                            rt.phone_stop = false; // stop-live: a typed prompt went in
                        }
                        if resubmit {
                            proc.clear_residue();
                            rt.held = None;
                        }
                        if let Some(e) = rt.outbox.iter_mut().find(|e| e.client_id == client_id && e.delivery == "submitting") {
                            e.typed = now;
                            e.changed = now;
                            e.posted |= posted;
                        }
                    }
                    self.persist_outbox(&inner, id);
                    if Self::still(&inner, id, epoch) {
                        self.update(&mut inner, id, vec![("last_active", json!(now))]);
                    }
                    if posted {
                        // inbox-now: its enqueue record confirms it now (mid-turn there is no user
                        // record until Claude takes it), so the next message can follow at once.
                        drop(inner);
                        self.confirm_posted(id, &client_id);
                    }
                }
                Err(WriteError::Refused(why)) => {
                    let live = Self::still(&inner, id, epoch) && !proc.sealed() && proc.exit_code().is_none();
                    if !live {
                        self.set_delivery(&mut inner, id, &client_id, "failed", Some("session_stopped"));
                    } else {
                        let rt = self.runtime(&mut inner, id);
                        if why == INPUT_DRAFT {
                            // Claude's input box holds other text (typed on the PC, or not this
                            // re-submit's text): a steady hold, no card, until the box is empty.
                            rt.draft = true;
                        } else if why == BOX_EMPTY && resubmit {
                            // The withheld text is gone from the line: settled, typed whole next.
                            if rt.held.as_deref() == Some(client_id.as_str()) {
                                rt.held = None;
                                proc.clear_residue();
                            }
                            if let Some(e) = rt.outbox.iter_mut().find(|e| e.client_id == client_id) {
                                e.resubmit = false;
                            }
                        }
                        self.set_delivery(&mut inner, id, &client_id, "pending", None);
                        if why == PROMPT_OPEN {
                            self.show_dialog(&mut inner, id, &proc);
                        } else if why == SCREEN_UNCLEAR {
                            self.screen_unclear(&mut inner, id, &proc);
                        }
                    }
                    self.runtime(&mut inner, id).pumping = false;
                    return; // the monitor kicks it again
                }
                Err(WriteError::Halted(why)) => {
                    (self.log)(&format!("cbox {}: a message was typed but not submitted ({why})", pty_name(id)));
                    // The paste went in, its Enter did not (1.9.0 review F1, round 2): it counts as
                    // typed (a retry waits for proof it never reached Claude, see `pump`). Never
                    // pasted again by itself: an input box seen empty right before the Enter cannot
                    // tell "never showed" from "the user sent it from the PC and Claude has not
                    // acknowledged it yet" (`unconfirmed`, nothing on the line); otherwise the paste
                    // may sit in the box (`not_submitted`, held: a retry presses only Enter).
                    let now = self.now();
                    let rt = self.runtime(&mut inner, id);
                    if let Some(e) = rt.outbox.iter_mut().find(|e| e.client_id == client_id) {
                        e.typed = now;
                    }
                    if why == BOX_EMPTY {
                        proc.clear_residue(); // the writer saw the box empty right then
                        self.set_delivery(&mut inner, id, &client_id, "failed", Some("unconfirmed"));
                    } else {
                        rt.held = Some(client_id.clone());
                        self.set_delivery(&mut inner, id, &client_id, "failed", Some("not_submitted"));
                    }
                    if why == PROMPT_OPEN && Self::still(&inner, id, epoch) {
                        // reference app `prompt_raced`: a dialog opened during the paste pause and the Enter
                        // was held back, so nothing reached the dialog. Like reference app, only the prompt
                        // card goes out (no `input_raced`: reference app sends that only when Enter/keys/a
                        // choice actually went out onto a dialog, which pc-agent cannot detect, so
                        // it never publishes `input_raced` today).
                        (self.log)(&format!("cbox {}: a dialog opened as a message went out", pty_name(id)));
                        self.show_dialog(&mut inner, id, &proc);
                    }
                    self.runtime(&mut inner, id).pumping = false;
                    return;
                }
                Err(WriteError::Failed(e)) => {
                    // How much of it went in is unknown (1.9.0 review F1, round 2): it counts as typed
                    // and `unconfirmed`, so a retry waits for proof instead of pasting it again.
                    (self.log)(&format!("cbox {}: typing a message failed: {e}", pty_name(id)));
                    let now = self.now();
                    if let Some(x) = self.runtime(&mut inner, id).outbox.iter_mut().find(|x| x.client_id == client_id) {
                        x.typed = now;
                    }
                    self.set_delivery(&mut inner, id, &client_id, "failed", Some("unconfirmed"));
                    self.runtime(&mut inner, id).pumping = false;
                    return;
                }
            }
        }
    }

    /// Engine v2: type one message through [`deliver::type_message`] on the session's PTY (empty
    /// box before the paste, the text shown before the Enter, both checked on the writer thread
    /// right before the bytes; an unclear frame is waited out and nudged once). The outcome maps
    /// onto the writer's errors so the pump's follow-up is the same as v1's: nothing typed =
    /// `Refused`, text without Enter = `Halted` (the residue is marked: close never types
    /// `/exit` behind it), unknown = `Failed`.
    fn deliver_v2(&self, proc: &Arc<PtyProc>, text: &str, resubmit: bool, entered: Arc<AtomicU64>) -> std::result::Result<(), WriteError> {
        let tx: Arc<dyn Transport> = Arc::new(PtyTransport::new(proc.clone()));
        let timing = deliver::Timing {
            // An unclear screen before the paste is not waited out here: the message stays
            // queued (hold "screen") and the next monitor kick tries again after the redraw.
            ready_wait: Duration::ZERO,
            enter_delay: self.conf.paste_enter_delay,
            show_wait: SHOW_WAIT,
            nudge_wait: NUDGE_WAIT,
            ..deliver::Timing::default()
        };
        let me = self.me.clone();
        let on_enter = Box::new(move || {
            if let Some(m) = me.upgrade() {
                entered.store(m.now().to_bits(), Ordering::SeqCst); // its Enter's bytes go next
            }
        });
        // P3-3: Claude turns `\` + Enter into a new line: a message ending in `\` (a Windows
        // path) gets a space after it, so its Enter submits.
        let typed = if text.ends_with('\\') && !resubmit { format!("{text} ") } else { text.to_owned() };
        // 1.9.0 review F3: the paste and its Enter are separate writer jobs, so another job can
        // run between them. From before the paste until the outcome is known the text counts as
        // sitting on the input line: the close sequence is refused (the tree is killed instead
        // of `/exit` being appended to the text and submitted), whatever the screen shows yet.
        // A resubmit's text is on the line already (its residue is set).
        if !resubmit {
            proc.mark_residue();
        }
        let mut trace = deliver::Trace::default();
        let outcome = deliver::type_message_traced(&tx, &typed, resubmit, &timing, on_enter, &mut trace);
        // s193: where a slow Enter's time went (on pc the box read unclear after the paste and
        // only a redraw nudge made it show the text). Logged when the box took 500 ms or more to
        // show the text, or a nudge went out.
        if trace.nudge_ms.is_some() || (trace.shown_ms.is_none_or(|s| s >= 500) && trace.paste_ms.is_some()) {
            let opt = |v: Option<u64>| v.map_or_else(|| "never".to_owned(), |v| format!("{v} ms"));
            (self.log)(&format!("cbox {}: delivery: pasted at {}, box showed the text {} after the paste, redraw nudge {} after the paste ({outcome:?})",
                proc.name, opt(trace.paste_ms), opt(trace.shown_ms), opt(trace.nudge_ms)));
        }
        match outcome {
            deliver::Outcome::Entered => {
                proc.clear_residue();
                Ok(())
            }
            deliver::Outcome::NotTyped(why) => {
                if !resubmit {
                    proc.clear_residue(); // nothing went in
                }
                Err(WriteError::Refused(why))
            }
            deliver::Outcome::Halted(why) => {
                proc.mark_residue();
                Err(WriteError::Halted(why))
            }
            deliver::Outcome::Failed(why) => Err(WriteError::Failed(why)),
        }
    }

    /// The pump (or the start phase) found the screen unclear (no input box, no known dialog): the
    /// message waits (`hold: "screen"`) and is tried again on the next monitor kick. 1.9.0 (black
    /// screen): an unclear screen is never a state, however long it lasts (it was `waiting` with
    /// an `unknown` card after [`UNCLEAR_WAIT`]; the phone opened its raw terminal for it, whose
    /// resize made the screen unclear again). Only a known dialog or a Notification hook makes
    /// `waiting`. Once it lasts [`UNCLEAR_WAIT`] it is logged and, if the frame was drawn at the
    /// current size (so not a resize Claude is still redrawing), Claude gets one redraw nudge
    /// (once a spell; [`PtyProc::nudge_redraw`] is rate-limited and never undoes a viewer's
    /// resize). The pump itself never waits on the writer thread (keys and Esc stay instant).
    fn screen_unclear(&self, inner: &mut Inner, id: &str, proc: &Arc<PtyProc>) {
        let now = self.now();
        let rt = self.runtime(inner, id);
        if rt.unclear_since == 0.0 {
            rt.unclear_since = now;
        }
        if now - rt.unclear_since < UNCLEAR_WAIT || rt.unclear_logged == rt.unclear_since {
            return;
        }
        rt.unclear_logged = rt.unclear_since;
        let current = proc.frame_current();
        let nudged = current && proc.nudge_redraw();
        (self.log)(&format!(
            "cbox {}: the screen shows neither the input box nor a known dialog (frame current: {current}, nudged: {nudged}); a message waits for a redraw, no state change",
            pty_name(id)
        ));
    }

    /// The dialog on `proc`'s screen right now becomes the session's prompt (`waiting`).
    fn show_dialog(&self, inner: &mut Inner, id: &str, proc: &PtyProc) {
        if self.v2() {
            if proc.frame_current()
                && let Some((prompt, ident)) = dialog_on(&proc.capture(SCREEN))
            {
                let card = Card::new(prompt.kind.clone(), Self::prompt_value(&prompt, &ident));
                self.drive(inner, id, sm::Event::ScreenDialog(card));
            }
            return;
        }
        if let Some((prompt, ident)) = dialog_on(&proc.capture(SCREEN)) {
            let state = inner.reg.get(id).map(|s| state_of(&s).to_owned()).unwrap_or_default();
            if state != "waiting" {
                let rt = self.runtime(inner, id);
                rt.waited_from_idle = state == "idle" && prompt.kind == "menu";
                // A known dialog: not an unclear screen to go back from; one seen while starting
                // (the pump found it before the next first message) goes back to the start phase,
                // unless a first message was typed already (N2): then it is that message's turn
                // (its hook and row may never come), so it goes to `working` once answered and
                // nothing else is typed into the turn. A picker (`menu`) is a slash command's, no
                // turn (round 8 F1): back to the start phase then too.
                rt.unclear_from = (state == "starting" && (!rt.start_typed || prompt.kind == "menu")).then(|| state.clone());
            }
            self.update(inner, id, vec![("state", json!("waiting")), ("prompt", Self::prompt_value(&prompt, &ident))]);
        }
    }

    /// Pair typed messages with the transcript user messages they became: in order, in the
    /// transcript the message's floor counts in (`floor_sid`), strictly after the length it had
    /// when the message was typed (the per-transcript `seq` is one-based, so `seq > floor`), same
    /// whole text, each transcript message used once. `messages`: (sid, seq in that transcript,
    /// message). A message with an unknown floor never pairs. A failed message that may have
    /// reached Claude (`not_submitted`, `unconfirmed`) turns delivered when it pairs. True if any
    /// paired.
    fn match_outbox(outbox: &mut [Outgoing], messages: &[(&str, usize, &Value)]) -> bool {
        let mut taken: HashSet<String> = outbox.iter().filter_map(|e| e.matched.clone()).collect();
        let mut any = false;
        // Messages typed (or being typed) pair first, in order; a failed copy that may have
        // reached Claude only takes what is left (the same text sent again after an
        // `unconfirmed` copy is the newer message's echo).
        // A queued retry of such a copy (`late_copy`) is that old copy: it takes what is left too.
        let old_copy = |e: &Outgoing| e.delivery == "failed" || e.late_copy();
        let order: Vec<usize> = (0..outbox.len()).filter(|i| !old_copy(&outbox[*i]))
            .chain((0..outbox.len()).filter(|i| old_copy(&outbox[*i]))).collect();
        for i in order {
            let entry = &mut outbox[i];
            if !entry.pairable() {
                continue;
            }
            let Some(floor_sid) = entry.floor_sid.clone() else { continue };
            let found = messages.iter().find(|(sid, seq, m)| {
                m["role"] == "user"
                    && *sid == floor_sid
                    && *seq > entry.floor
                    && m["id"].as_str().is_some_and(|mid| !taken.contains(mid))
                    && text_matches(&entry.text, m["text"].as_str().unwrap_or(""))
            }).map(|(_, _, m)| *m);
            if let Some(mid) = found.and_then(|m| m["id"].as_str()) {
                taken.insert(mid.to_owned());
                entry.matched = Some(mid.to_owned());
                if matches!(entry.delivery, "failed" | "submitting" | "pending") {
                    entry.delivery = "delivered";
                    entry.error = None;
                    entry.resubmit = false;
                }
                any = true;
            }
        }
        any
    }

    fn annotate(outbox: &[Outgoing], message: &mut Value) {
        if message["role"] != "user" {
            return;
        }
        if let Some(entry) = outbox.iter().find(|e| e.matched.as_deref().is_some_and(|m| message["id"] == m)) {
            message["client_id"] = json!(entry.client_id);
            message["delivery"] = json!("delivered");
        }
    }

    /// Every message of the session (all sids, then the queued ones). Read-only: it uses its own
    /// readers and a copy of the input queue, so a GET never moves the monitor's cursors.
    pub fn all_messages(&self, id: &str) -> Result<Vec<Value>> {
        let mut inner = self.inner();
        Self::ready(&inner)?;
        let session = inner.reg.get(id).ok_or_else(not_found)?;
        // The projection the API shows (the last saved copy while a change waits to be saved):
        // the history read is the one of the session the reply describes.
        let session = lock(&self.held).get(id).cloned().unwrap_or(session);
        let mut sids: Vec<String> = session["sids"].as_array().into_iter().flatten().filter_map(|s| s.as_str().map(str::to_owned)).collect();
        sids.push(session["sid"].as_str().unwrap_or_default().to_owned());
        let (home, projects) = (self.conf.home.clone(), self.conf.projects_for(&session));
        // Take the readers out and parse with the lock dropped (a first read of a long transcript
        // can take a while); put them back after. A GET meanwhile just makes its own.
        let mut readers: Vec<(String, TranscriptReader)> = Vec::new();
        for sid in sids {
            let path = self.transcript_path(&session, Some(&sid));
            let rt = self.runtime(&mut inner, id);
            let reader = rt.view.remove(&sid).filter(|r| r.path == path).unwrap_or_else(|| {
                let mut reader = TranscriptReader::new(path, id.to_owned(), self.conf.send_files(), Some(home.clone()));
                reader.guard = Some(projects.clone());
                reader
            });
            readers.push((sid, reader));
        }
        drop(inner);
        let mut out = Vec::new();
        let mut keys: Vec<(String, usize)> = Vec::new();
        let mut offset = 0;
        for (sid, reader) in readers.iter_mut() {
            reader.poll();
            let msgs = reader.messages();
            out.extend(msgs.iter().map(|m| Self::wire(m, offset)));
            keys.extend(msgs.iter().map(|m| (sid.clone(), m.seq as usize)));
            offset += msgs.len();
        }
        // The queue is copied after the transcript was read, so a message delivered meanwhile is
        // already paired (never shown twice).
        let mut inner = self.inner();
        let now = self.now();
        let (mut outbox, holds): (Vec<Outgoing>, Vec<Option<&'static str>>) = match inner.rt.get_mut(id) {
            Some(rt) => {
                for (sid, reader) in readers {
                    rt.view.entry(sid).or_insert(reader);
                }
                let kept: Vec<Outgoing> = rt.outbox.iter().filter(|e| Self::keep_entry(e, now)).cloned().collect();
                let holds = kept.iter().map(|e| Self::hold_of(rt, e)).collect();
                (kept, holds)
            }
            None => (Vec::new(), Vec::new()), // forgotten meanwhile: nothing to put back
        };
        drop(inner);
        let keyed: Vec<(&str, usize, &Value)> = keys.iter().zip(out.iter()).map(|((sid, seq), m)| (sid.as_str(), *seq, m)).collect();
        Self::match_outbox(&mut outbox, &keyed);
        for message in out.iter_mut() {
            Self::annotate(&outbox, message);
        }
        let total = out.len();
        let timeline: Vec<(i64, f64)> = out.iter().map(|t| (t["seq"].as_i64().unwrap_or(0), t["created"].as_f64().unwrap_or(0.0))).collect();
        let mut pending: Vec<Value> = Vec::new();
        let mut placed = false;
        for (e, hold) in outbox.iter().zip(holds).filter(|(e, _)| e.matched.is_none()) {
            // Confirmed but with no transcript row (a slash command, a bash line, an echo that
            // never paired): shown where it was sent among the transcript messages, not below
            // everything newer. It shares the seq of the message before it and sorts after it by
            // its send time (the phone orders by seq, then created). Only between two transcript
            // messages: one sent before the whole transcript stays at the bottom (as before).
            let sent = Self::sent_at(e);
            match Self::placed_seq(&timeline, sent).filter(|_| e.delivery == "delivered") {
                Some(seq) => {
                    let mut m = Self::synthetic(id, e, 0, hold);
                    m["seq"] = json!(seq);
                    m["created"] = json!(sent);
                    out.push(m);
                    placed = true;
                }
                None => pending.push(Self::synthetic(id, e, total + 1 + pending.len(), hold)),
            }
        }
        if placed {
            // Transcript seqs are strictly increasing: a stable sort only moves the placed ones.
            out.sort_by(|a, b| {
                let key = |m: &Value| (m["seq"].as_i64().unwrap_or(0), m["created"].as_f64().unwrap_or(0.0));
                let (ka, kb) = (key(a), key(b));
                ka.0.cmp(&kb.0).then(ka.1.total_cmp(&kb.1))
            });
        }
        out.extend(pending);
        Ok(out)
    }

    /// One page of a session for the phone: the newest `limit` messages (before `seq` `before`),
    /// `has_more` when older ones exist, the tree, and the event cursor taken first. Read-only.
    pub fn snapshot(&self, id: &str, limit: usize, before: Option<i64>) -> Result<Value> {
        self.get(id)?;
        let cursor = self.bus.cursor();
        let mut messages = self.all_messages(id)?;
        if let Some(before) = before {
            messages.retain(|msg| msg["seq"].as_i64().is_some_and(|seq| seq < before));
        }
        let mut start = messages.len().saturating_sub(limit);
        // P3-D: a page never starts inside a run of one seq (a placed row shares the seq of the
        // transcript message before it): the next page asks for `seq < ` this page's oldest seq,
        // so a split would drop the rest of the run for good.
        while start > 0 && start < messages.len() && messages[start - 1]["seq"] == messages[start]["seq"] {
            start -= 1;
        }
        let tree = self.tree(id)?;
        let session = self.get(id)?;
        Ok(json!({"epoch": session["epoch"], "session": self.outward(session), "messages": messages.split_off(start),
                  "has_more": start > 0, "tree": tree, "cursor": cursor,
                  "viewer_available": self.viewer_available.load(Ordering::SeqCst), "now": wall_now()}))
    }

    /// The session's agent tree: the monitor's last one, or (none yet) one built just for this
    /// reply — never stored or published from a GET.
    pub fn tree(&self, id: &str) -> Result<Vec<Value>> {
        let inputs = {
            let mut inner = self.inner();
            Self::ready(&inner)?;
            inner.reg.get(id).ok_or_else(not_found)?;
            let rt = self.runtime(&mut inner, id);
            if !rt.tree_key.is_empty() {
                return Ok(rt.tree.clone());
            }
            self.tree_inputs(&mut inner, id).map(|(inputs, _)| inputs)
        };
        let now = self.now();
        Ok(inputs.map(|i| build_tree(&i, now).into_iter().filter_map(|n| serde_json::to_value(n).ok()).collect()).unwrap_or_default())
    }

    // ---------------------------------------------------------------- launching

    fn argv(&self, session: &Value, resume: bool) -> Vec<String> {
        let id = session["id"].as_str().unwrap_or_default();
        let mut argv = vec![
            self.conf.claude_exe.to_string_lossy().into_owned(),
            if resume { "--resume" } else { "--session-id" }.into(),
            session["sid"].as_str().unwrap_or_default().into(),
            "--settings".into(),
            self.conf.root.join(id).join("settings.json").to_string_lossy().into_owned(),
        ];
        if let Some(model) = session["model"].as_str() {
            argv.extend(["--model".into(), model.into()]);
        }
        if let Some(effort) = session["effort"].as_str() {
            argv.extend(["--effort".into(), effort.into()]);
        }
        if self.conf.guide && !id.is_empty() {
            let python = super::guide::python(self.conf.python.as_deref());
            match super::guide::prepare(&self.conf.root.join(id), &self.conf.data_dir, python.as_deref()) {
                Ok((path, note)) => {
                    if let Some(note) = note {
                        (self.log)(&format!("cbox {id}: {note}"));
                    }
                    argv.extend(["--append-system-prompt-file".into(), path.to_string_lossy().into_owned()]);
                }
                Err(e) => (self.log)(&format!("cbox {id}: no session guide: {e}")),
            }
        } else if self.conf.note {
            argv.extend(["--append-system-prompt".into(), super::guide::NOTE.into()]);
        }
        argv
    }

    fn write_settings(&self, id: &str) -> std::io::Result<()> {
        let dir = self.conf.root.join(id);
        std::fs::create_dir_all(&dir)?;
        let settings = hook::hook_settings(&self.conf.hook_exe, id).ok_or(std::io::ErrorKind::InvalidInput)?;
        let mut tmp = tempfile::NamedTempFile::new_in(&dir)?;
        std::io::Write::write_all(&mut tmp, settings.to_string().as_bytes())?;
        tmp.persist(dir.join("settings.json")).map_err(|e| e.error)?;
        Ok(())
    }

    /// Reserve a launch of `session` (caller holds the lock; the session is not active and not
    /// reserved): it holds a slot and the lifecycle reservation until [`Manager::end_launch`].
    /// Nothing slow happens here; [`Manager::spawn_launch`] runs without the lock.
    fn reserve_launch(&self, inner: &mut Inner, session: &Value, resume: bool) -> Result<LaunchPlan> {
        let id = session["id"].as_str().unwrap_or_default().to_owned();
        let name = pty_name(&id);
        let leftover = match self.host.get(&name) {
            Some(old) if old.exit_code().is_none() => {
                return Err(err(409, "busy", "The previous Claude process is still shutting down"));
            }
            other => other, // a dead leftover under our name: killed before the spawn
        };
        if inner.busy.contains(&id) || inner.launching.contains(&id) {
            return Err(err(409, "busy", "The session is busy"));
        }
        let launch = format!("{:016x}", random_u64());
        let cwd = session["cwd"].as_str().unwrap_or_default();
        let mut spec = Spawn::new(self.argv(session, resume), PathBuf::from(cwd));
        // Same dir as the user's `c`: an inherited CLAUDE_CONFIG_DIR always comes out of the env first,
        // then the session's dir is set (left unset only for `.claude`, Claude's own default).
        let config = self.conf.config_for(session);
        if norm_path(&config.to_string_lossy()) != norm_path(&self.conf.native_dir().to_string_lossy()) {
            spec.env.push(("CLAUDE_CONFIG_DIR".into(), config.to_string_lossy().into_owned()));
        }
        spec.env.push((hook::ROOT_ENV.into(), self.conf.root.to_string_lossy().into_owned()));
        spec.env.push((hook::LAUNCH_ENV.into(), launch.clone()));
        // Prompt suggestions off (also in the settings file): their grey text in the idle input
        // box reads as a draft typed on the PC.
        spec.env.push((PROMPT_SUGGESTION_ENV.into(), "false".into()));
        spec.env.extend(self.conf.extra_env.iter().cloned());
        spec.env_remove = vec!["CLAUDECODE".into(), "CLAUDE_CODE_ENTRYPOINT".into(), "CLAUDE_CONFIG_DIR".into()];
        {
            let rt = self.runtime(inner, &id);
            if let Some(tail) = rt.hooks.as_mut() {
                if resume {
                    tail.skip_existing();
                } else {
                    let _ = std::fs::remove_file(&tail.path);
                    *tail = HookTail::new(tail.path.clone());
                }
            }
        }
        inner.launching.insert(id.clone());
        inner.busy.insert(id.clone());
        Ok(LaunchPlan { id, name, spec, launch, leftover, resume, spare: false })
    }

    /// The slow half of a launch, with no lock held: settings file, ConPTY, process, job.
    fn spawn_launch(&self, plan: LaunchPlan) -> Result<(Arc<PtyProc>, String)> {
        if let Some(old) = &plan.leftover {
            let _ = self.host.kill_exact(old);
        }
        self.write_settings(&plan.id).map_err(|_| err(503, "unavailable", "Could not write the session settings"))?;
        let name = plan.name.clone();
        // Mux hosting: one pane in the user's mux, its run-claude bound to this launch id.
        let spawned = match self.mux() {
            Some(mux) => self.host.spawn_mux(&plan.name, &plan.id, &plan.launch, plan.spec, &mux, plan.spare),
            None => self.host.spawn(&plan.name, &plan.id, plan.spec),
        };
        let proc = spawned.map_err(|e| {
            (self.log)(&format!("cbox {name}: spawn failed: {e}"));
            err(503, "unavailable", "Claude could not be started")
        })?;
        (self.log)(&format!("cbox {name}: started (resume={})", plan.resume));
        Ok((proc, plan.launch))
    }

    fn end_launch(inner: &mut Inner, id: &str) {
        inner.launching.remove(id);
        inner.busy.remove(id);
    }

    /// Make `proc` the session's new launch generation (caller holds the lock).
    fn commit_launch(&self, inner: &mut Inner, session: &mut Value, proc: Arc<PtyProc>, launch: String) {
        let id = session["id"].as_str().unwrap_or_default().to_owned();
        let now = self.now();
        let rt = self.runtime(inner, &id);
        rt.epoch += 1;
        rt.proc = Some(proc);
        rt.launch = launch;
        rt.started = false;
        rt.launched = now;
        rt.started_at = 0.0;
        rt.start_pump = false;
        rt.start_turn = false;
        rt.start_typed = false;
        rt.entering = None;
        rt.hooked.clear();
        for seen in rt.prompts_seen.values_mut() {
            seen.free = 0.0; // only this launch's hooks settle a retry (P2-1)
        }
        rt.composer_at = 0.0;
        rt.settle_at = 0.0;
        rt.hooks_seen = false;
        rt.unclear_from = None;
        // A new process has an empty input box: nothing of the last one is on its line.
        rt.held = None;
        rt.draft = false;
        rt.cmd_busy = 0.0;
        rt.cmd_idle = 0;
        rt.trust_tries = 0;
        rt.trust_seen = 0.0;
        rt.last_trust = 0.0;
        rt.trust_key = None;
        rt.prompt_miss = 0;
        rt.tree_gen += 1;
        rt.archive_pending = false;
        rt.sm = sm::State::launch();
        rt.pid_seen = None;
        for (k, v) in [("state", json!("starting")), ("window", json!(false)), ("prompt", Value::Null),
                       ("activity", Value::Null), ("last_active", json!(now)), ("error", Value::Null),
                       ("close_error", Value::Null)] {
            session[k] = v;
        }
        let previous = session["epoch"].as_u64().unwrap_or(0);
        session["epoch"] = json!(next_epoch(previous, now));
    }

    /// Kill a launch we no longer want (a create or resume rolled back), before its caller
    /// answers (callers run off the async runtime, without the lock): until it is gone it counts
    /// toward [`CboxConf::max_live`], so killing it later made a quick retry fail `too_many`. A
    /// kill that fails leaves the entry; the monitor kills it as an orphan.
    fn kill_now(&self, proc: Arc<PtyProc>) {
        if let Err(e) = self.host.kill_exact(&proc) {
            (self.log)(&format!("cbox {}: kill failed (the monitor kills orphans): {e}", proc.name));
        }
    }

    /// The running process of the session's current launch.
    fn proc(&self, id: &str) -> Result<Arc<PtyProc>> {
        let inner = self.inner();
        inner
            .rt
            .get(id)
            .and_then(|rt| rt.proc.clone())
            .filter(|p| p.owner == id && p.exit_code().is_none())
            .ok_or_else(|| err(409, "not_running", "The session is not running"))
    }

    /// Kill launch `epoch`'s whole process tree and mark the session `stopped` (persisting
    /// `error`; `archived` if an archive was waiting for the kill). If the tree can't be killed
    /// the session stays `closing` with error `close_failed` and `close_error` (it keeps its slot
    /// and the monitor retries); the caller gets 500 `close_failed`. Nothing changes if the
    /// session moved on meanwhile (another launch, or no longer active, e.g. archived).
    /// `release`: the caller holds the lifecycle reservation; it is dropped in the same critical
    /// section as the state change, so a client that sees `stopped` can resume right away.
    fn stop(&self, id: &str, epoch: u64, error: Option<&str>, release: bool) -> Result<Value> {
        let proc = {
            let mut inner = self.inner();
            if Self::epoch_of(&inner, id) != epoch {
                if release {
                    inner.busy.remove(id);
                }
                return inner.reg.get(id).ok_or_else(not_found);
            }
            inner.rt.get(id).and_then(|rt| rt.proc.clone())
        };
        let killed = match &proc {
            Some(proc) => self.host.kill_exact(proc),
            None => Ok(()),
        };
        let mut inner = self.inner();
        if release {
            inner.busy.remove(id);
        }
        let session = inner.reg.get(id).ok_or_else(not_found)?;
        if Self::epoch_of(&inner, id) != epoch || !is_active(&session) {
            return Ok(session);
        }
        if let Err(e) = killed {
            (self.log)(&format!("cbox {}: could not stop it: {e}", pty_name(id)));
            self.update(&mut inner, id, vec![("state", json!("closing")), ("error", json!("close_failed")), ("close_error", json!(e))]);
            return Err(err(500, "close_failed", "Claude could not be stopped on the PC; it will be retried"));
        }
        let mut archive = false;
        if let Some(rt) = inner.rt.get_mut(id) {
            rt.proc = None;
            for reader in rt.readers.values_mut() {
                reader.working = Some(false);
            }
            rt.tree_at = 0.0;
            rt.tree_gen += 1;
            archive = std::mem::take(&mut rt.archive_pending);
        }
        self.fail_pending(&mut inner, id, error.unwrap_or("session_stopped"));
        // Logged out: the card that says so goes out with the stop itself (one status, with its
        // epoch, so no older payload can overwrite it).
        let prompt = if error == Some("logged_out") {
            json!({"kind": "unknown", "title": LOGGED_OUT, "lines": [], "options": []})
        } else {
            Value::Null
        };
        let mut fields = vec![("state", json!("stopped")), ("window", json!(false)), ("activity", Value::Null),
            ("prompt", prompt), ("agents_running", json!(0)), ("close_error", Value::Null),
            ("error", error.map_or(Value::Null, |e| json!(e)))];
        if archive {
            fields.extend([("state", json!("archived")), ("archived_at", json!(self.now()))]);
        }
        let session = self.update(&mut inner, id, fields);
        drop(inner);
        // A stopped session leaves the monitor: publish its final tree (nothing left running).
        self.refresh_tree(id, true);
        session.ok_or_else(not_found)
    }

    // ---------------------------------------------------------------- actions

    pub fn create(&self, body: &Value) -> Result<Value> {
        let cwd = self.check_cwd(&body["cwd"])?;
        let model = body["model"].as_str().filter(|s| !s.is_empty());
        let effort = body["effort"].as_str().filter(|s| !s.is_empty());
        if !body["model"].is_null() && !body["model"].is_string() {
            return Err(err(400, "bad_model", "Unknown model"));
        }
        if let Some(m) = model
            && (m.len() > 64
                || !m.starts_with(|c: char| c.is_ascii_alphanumeric())
                || !m.chars().all(|c| c.is_ascii_alphanumeric() || "._[]-".contains(c)))
        {
            return Err(err(400, "bad_model", "Unknown model"));
        }
        if effort.is_some_and(|e| !EFFORTS.contains(&e)) || (!body["effort"].is_null() && !body["effort"].is_string()) {
            return Err(err(400, "bad_effort", "Unknown effort"));
        }
        let client_id = client_id_of(&body["client_id"])?;
        let has_attach = body["attachment_ids"].as_array().is_some_and(|a| !a.is_empty());
        let first = if body["text"].as_str().is_some_and(|t| !t.is_empty()) || has_attach {
            Some(self.compose(&body["text"], &body["attachment_ids"])?)
        } else {
            None
        };
        let mut inner = self.inner();
        Self::ready(&inner)?;
        // The same client_id again (a retried create): the session it already made. The session
        // keeps the id it was created with (`create_id`, saved with it), so an empty create and
        // one whose first message is gone from the queue are found too.
        if let Some(cid) = client_id.as_deref() {
            let made = inner.reg.sessions().into_iter().find(|s| s["create_id"].as_str() == Some(cid));
            if let Some(session) = made {
                let owner = session["id"].as_str().unwrap_or_default().to_owned();
                let message = self.message_of(&mut inner, &owner, cid);
                return Ok(json!({"session": self.outward(session), "message": message}));
            }
            let owner = inner.rt.iter().find(|(_, rt)| rt.outgoing(cid).is_some_and(|e| e.delivery != "failed")).map(|(k, _)| k.clone());
            if let Some(owner) = owner
                && let Some(session) = inner.reg.get(&owner)
            {
                let message = self.message_of(&mut inner, &owner, cid);
                return Ok(json!({"session": self.outward(session), "message": message}));
            }
            if !inner.claims.insert(cid.to_owned()) {
                return Err(err(409, "busy", "That message is already being sent"));
            }
        }
        let result = self.create_locked(inner, &cwd, model, effort, client_id.clone(), first);
        if let Some(cid) = client_id.as_deref() {
            self.inner().claims.remove(cid);
        }
        result
    }

    /// A new box id nothing uses (registry, processes, launches).
    fn fresh_id(&self, inner: &Inner) -> String {
        loop {
            let id = new_uuid();
            if inner.reg.get(&id).is_none() && self.host.get(&pty_name(&id)).is_none() && !inner.launching.contains(&id) {
                return id;
            }
        }
    }

    /// A new session record `id` in `cwd` (its transcript path and config dir stamped).
    fn fresh_session(&self, id: &str, cwd: &str, model: Option<&str>, effort: Option<&str>) -> Value {
        let mut session = new_session(cwd, model, effort, self.now(), id);
        session["transcript"] = json!(self.conf.projects_dir().join(cwd_slug(cwd)).join(format!("{id}.jsonl")).to_string_lossy());
        session["config_dir"] = json!(self.conf.claude_config_dir.to_string_lossy());
        session
    }

    fn create_locked<'a>(&'a self, mut inner: MutexGuard<'a, Inner>, cwd: &str, model: Option<&str>, effort: Option<&str>,
                     client_id: Option<String>, first: Option<String>) -> Result<Value> {
        if self.active_count(&inner) >= self.conf.max_live {
            return Err(err(409, "too_many", format!("At most {} live sessions", self.conf.max_live)));
        }
        // A warm spare Claude started with these options becomes this session (prewarm.rs).
        let spare = self.take_spare(&mut inner, cwd, model, effort);
        let id = spare.as_ref().map_or_else(|| self.fresh_id(&inner), |(s, _)| s.id.clone());
        let mut session = self.fresh_session(&id, cwd, model, effort);
        if let Some(cid) = &client_id {
            session["create_id"] = json!(cid);
        }
        let (warm, proc, launch) = match spare {
            Some((spare, proc)) => {
                let launch = spare.launch.clone();
                (Some(spare), proc, launch)
            }
            None => {
                let plan = self.reserve_launch(&mut inner, &session, false)?;
                drop(inner);
                let spawned = self.spawn_launch(plan);
                inner = self.inner();
                Self::end_launch(&mut inner, &id);
                match spawned {
                    Ok((proc, launch)) => (None, proc, launch),
                    Err(e) => {
                        inner.rt.remove(&id);
                        return Err(e);
                    }
                }
            }
        };
        #[cfg(test)]
        if self.block_on_spawn.load(Ordering::SeqCst) {
            inner.blocked = true; // the registry turned unreadable while Claude spawned
        }
        if let Err(e) = Self::ready(&inner) {
            inner.rt.remove(&id);
            drop(inner);
            self.kill_now(proc);
            // Never committed: its settings/hooks dir (`cbox/<id>`, made by the launch) goes too.
            let _ = std::fs::remove_dir_all(self.conf.root.join(&id));
            return Err(e);
        }
        self.commit_launch(&mut inner, &mut session, proc, launch);
        if let Some(spare) = &warm {
            self.warm_adopted(&mut inner, &id, spare);
        }
        let session = inner.reg.put(session);
        // All or nothing: the first message is on disk, then the session; if either save fails
        // both are undone (500, nothing published) and a retry with the same client_id starts over.
        let queued = match first {
            Some(text) => self.enqueue_quiet(&mut inner, &id, client_id, text).map(Some),
            None => Ok(None),
        };
        let saved = queued.is_ok() && self.save(&mut inner);
        if !saved {
            let proc = inner.rt.remove(&id).and_then(|rt| rt.proc);
            let _ = std::fs::remove_file(self.conf.root.join(&id).join("outbox.json"));
            self.roll_back(&mut inner, None, &id);
            drop(inner);
            if let Some(proc) = proc {
                self.kill_now(proc);
            }
            return Err(queued.err().unwrap_or_else(Self::save_error));
        }
        self.bus.publish("session", json!({"session": self.outward(session.clone())}));
        self.wake_monitor();
        if warm.is_some() {
            self.spare_to_chats(&id);
        }
        let message = match queued.ok().flatten() {
            Some(client_id) => {
                self.publish_message(&mut inner, &id, &client_id);
                self.message_of(&mut inner, &id, &client_id)
            }
            None => Value::Null,
        };
        Ok(json!({"session": self.outward(session), "message": message}))
    }

    fn writable(session: &Value) -> Result<()> {
        if session["handed_off"].as_bool() == Some(true) {
            return Err(err(409, "handed_off", "This chat continues elsewhere"));
        }
        if state_of(session) == "archived" {
            return Err(err(409, "archived", "This session is archived"));
        }
        Ok(())
    }

    fn require_live(session: &Value) -> Result<()> {
        Self::writable(session)?;
        if !is_live(session) {
            return Err(err(409, "not_running", "The session is not running"));
        }
        Ok(())
    }

    /// Queue a message for the session (one input queue per session, delivered in order by the
    /// pump). Answers `{session, message}` with `message.delivery` pending (or the current state
    /// of a known `client_id`: the same `client_id` again is idempotent, a failed one is queued
    /// again). A message sent while a dialog is open stays queued until the dialog is answered.
    pub fn send(&self, id: &str, body: &Value) -> Result<Value> {
        let client_id = client_id_of(&body["client_id"])?;
        let text = self.compose(&body["text"], &body["attachment_ids"])?;
        let mut inner = self.inner();
        Self::ready(&inner)?;
        let session = inner.reg.get(id).ok_or_else(not_found)?;
        Self::writable(&session)?;
        if let Some(cid) = client_id.as_deref()
            && inner.rt.get(id).and_then(|rt| rt.outgoing(cid)).is_some_and(|e| e.delivery != "failed")
        {
            let message = self.message_of(&mut inner, id, cid);
            return Ok(json!({"session": self.outward(session), "message": message}));
        }
        Self::admit_send(&session)?;
        if state_of(&session) == "stopped" {
            drop(inner);
            self.resume(id)?;
            inner = self.inner();
            // The lock was dropped: check again (an archive or close may have slipped in, or a
            // concurrent retry of the same client_id queued it already).
            Self::ready(&inner)?;
            let session = inner.reg.get(id).ok_or_else(not_found)?;
            Self::writable(&session)?;
            if let Some(cid) = client_id.as_deref()
                && inner.rt.get(id).and_then(|rt| rt.outgoing(cid)).is_some_and(|e| e.delivery != "failed")
            {
                let message = self.message_of(&mut inner, id, cid);
                return Ok(json!({"session": self.outward(session), "message": message}));
            }
            Self::admit_send(&session)?;
            if state_of(&session) == "stopped" {
                return Err(err(409, "busy", "The session changed while it was starting"));
            }
        }
        // A dialog visible on screen (even before the monitor put it on the card): answer it first.
        if let Some(proc) = inner.rt.get(id).and_then(|rt| rt.proc.clone())
            && is_live(&inner.reg.get(id).unwrap_or_default())
            && proc.frame_current()
            && dialog_on(&proc.capture(SCREEN)).is_some()
        {
            self.show_dialog(&mut inner, id, &proc);
            return Err(err(409, "prompt_open", "Answer Claude's prompt first"));
        }
        let client_id = self.enqueue(&mut inner, id, client_id, text)?;
        self.kick(&mut inner, id);
        self.wake_monitor();
        let message = self.message_of(&mut inner, id, &client_id);
        let session = inner.reg.get(id).ok_or_else(not_found)?;
        Ok(json!({"session": self.outward(session), "message": message}))
    }

    /// A message is refused while the session is closing or a known prompt is open (409
    /// `prompt_open`: answer it first; the phone disables Send then too).
    fn admit_send(session: &Value) -> Result<()> {
        if state_of(session) == "closing" {
            return Err(err(409, "not_running", "The session is closing"));
        }
        let prompt = &session["prompt"];
        if prompt.is_object() && prompt["kind"].as_str().is_some_and(|k| k != "unknown") {
            return Err(err(409, "prompt_open", "Answer Claude's prompt first"));
        }
        Ok(())
    }

    pub fn resume(&self, id: &str) -> Result<Value> {
        let mut inner = self.inner();
        Self::ready(&inner)?;
        let mut session = inner.reg.get(id).ok_or_else(not_found)?;
        Self::writable(&session)?;
        if is_live(&session) {
            return Ok(session);
        }
        if inner.busy.contains(id) || state_of(&session) == "closing" {
            return Err(err(409, "busy", "The session is busy"));
        }
        if self.active_count(&inner) >= self.conf.max_live {
            return Err(err(409, "too_many", format!("At most {} live sessions", self.conf.max_live)));
        }
        session["transcript"] = json!(self.transcript_path(&session, None).to_string_lossy());
        // An old record gets the dir it really runs in stamped (a later cbox.json change never moves it).
        session["config_dir"] = json!(self.conf.config_for(&session).to_string_lossy());
        let plan = self.reserve_launch(&mut inner, &session, true)?;
        let (transcript, config_dir) = (session["transcript"].clone(), session["config_dir"].clone());
        drop(inner);
        let spawned = self.spawn_launch(plan);
        let mut inner = self.inner();
        Self::end_launch(&mut inner, id);
        let (proc, launch) = spawned?;
        // We held the reservation, but check again: only a stopped, writable session starts.
        let current = inner.reg.get(id);
        let ok = Self::ready(&inner).is_ok()
            && current.as_ref().is_some_and(|s| state_of(s) == "stopped" && Self::writable(s).is_ok());
        let Some(before) = current.filter(|_| ok) else {
            drop(inner);
            self.kill_now(proc);
            return Err(err(409, "busy", "The session changed while it was starting"));
        };
        let mut session = before.clone();
        session["transcript"] = transcript;
        session["config_dir"] = config_dir;
        self.commit_launch(&mut inner, &mut session, proc, launch);
        let session = inner.reg.put(session);
        if !self.save(&mut inner) {
            let proc = inner.rt.get_mut(id).and_then(|rt| rt.proc.take());
            self.roll_back(&mut inner, Some(before), id);
            drop(inner);
            if let Some(proc) = proc {
                self.kill_now(proc);
            }
            return Err(Self::save_error());
        }
        self.bus.publish("session", json!({"session": self.outward(session.clone())}));
        self.publish_status(&session);
        Ok(session)
    }

    /// Esc only, never C-c (the phone's stop button).
    pub fn interrupt(&self, id: &str) -> Result<Value> {
        let session = self.current(id)?;
        Self::require_live(&session)?;
        self.proc(id)?.write(b"\x1b").map_err(|_| err(503, "unavailable", "Could not reach the session"))?;
        if let Some(rt) = self.inner().rt.get_mut(id) {
            rt.phone_stop = true;
        }
        self.get(id)
    }

    /// Raw allowlisted keys. While a menu prompt is open (on the card, or on the screen right
    /// now, checked again by the writer right before the bytes) only Escape and C-c are taken
    /// here: the choice goes through [`Manager::choose`] (revision-checked).
    pub fn keys(&self, id: &str, keys: &Value) -> Result<Value> {
        self.keys_for(id, keys, None)
    }

    /// Keys, from a quick-key tap on the card of revision `card_rev` when given (1.9.0 review F2,
    /// round 2: additive `card_rev` in the keys body). With it the writer sends them only while
    /// that card is still the live one and Claude's screen positively shows its dialog (never an
    /// unclear frame, never the input box): else 409 `stale_prompt`, nothing written. Without it
    /// (an older app) the keys go as before.
    pub fn keys_for(&self, id: &str, keys: &Value, card_rev: Option<u64>) -> Result<Value> {
        let session = self.current(id)?;
        Self::require_live(&session)?;
        let bad = || err(400, "bad_key", "That key is not allowed");
        let prompt_open = || err(409, "prompt_open", "Choose the option on the prompt card");
        let keys = keys.as_array().filter(|k| !k.is_empty() && k.len() <= 16).ok_or_else(bad)?;
        let mut bytes = Vec::new();
        let mut answers = false;
        let mut moves_only = true;
        let mut escape = false;
        for key in keys {
            let name = key.as_str().filter(|k| ALLOWED_KEYS.contains(k)).ok_or_else(bad)?;
            escape |= name == "Escape";
            answers |= !matches!(name, "Escape" | "C-c");
            moves_only &= matches!(name, "Up" | "Down" | "Left" | "Right" | "Tab" | "BTab");
            bytes.extend_from_slice(key_bytes(name).ok_or_else(bad)?);
        }
        // 1.9.0 (black screen): a `waiting` card the phone shows as a screen snapshot with quick
        // keys (no options: a screen the parser cannot read; or a clipped dialog) takes its keys
        // as they are: they answer what is on Claude's screen, which by definition is not the
        // input box, so the input-box check would refuse every one of them (`screen_unclear`).
        let screen_card = state_of(&session) == "waiting"
            && session["prompt"].is_object()
            && (session["prompt"]["options"].as_array().is_none_or(|o| o.is_empty()) || session["prompt"]["clipped"].as_bool() == Some(true));
        let menu_open = session["prompt"]["options"].as_array().is_some_and(|o| !o.is_empty());
        if answers && menu_open && !screen_card {
            return Err(prompt_open());
        }
        let proc = self.proc(id)?;
        let unclear = || err(409, "screen_unclear", "Claude's screen is not showing its input box; look at it first");
        let stale = || err(409, "stale_prompt", "The prompt changed; look again");
        let checked = screen_card || card_rev.is_some();
        let written = if checked {
            // 1.9.0 review F2: these keys skip the input-box check, so the writer checks right
            // before their bytes that the card's dialog is still what Claude shows: this launch
            // (the proc), the card's revision, and the screen (that dialog, or for a card made
            // from an unreadable screen, still neither the input box nor another dialog). the user may
            // have dismissed it on the PC and started typing: a digit must not edit their draft.
            let (revision, ident, live) = {
                let mut inner = self.inner();
                let current = inner.reg.get(id).ok_or_else(not_found)?;
                let rt = self.runtime(&mut inner, id);
                let live = rt.prompt_live.clone();
                let revision = live.load(Ordering::SeqCst);
                if !rt.proc.as_ref().is_some_and(|p| Arc::ptr_eq(p, &proc)) || revision == 0
                    || card_rev.is_some_and(|r| r != revision)
                    || current["prompt"]["revision"].as_u64() != Some(revision)
                    || session["prompt"]["revision"].as_u64() != Some(revision)
                {
                    return Err(stale());
                }
                (revision, rt.prompt_fp.clone(), live)
            };
            let weak = Arc::downgrade(&proc);
            let guard = first_only(move || {
                let p = weak.upgrade().ok_or("the program has exited")?;
                if live.load(Ordering::SeqCst) != revision {
                    return Err(STALE.into());
                }
                if !p.frame_current() {
                    // Round 3: a tapped card revision is not positively on screen: stale (the app
                    // says the prompt changed); an older app's tap keeps `screen_unclear`.
                    return Err(if card_rev.is_some() { STALE } else { SCREEN_UNCLEAR }.into());
                }
                match classify(&p.capture(SCREEN), None) {
                    Screen::Dialog(_, now) if now == ident => Ok(()),
                    // An older app's tap on a card made from an unreadable screen. A tapped card
                    // revision needs that dialog positively on screen (round 2).
                    Screen::Unclear if !menu_open && card_rev.is_none() => Ok(()),
                    _ => Err(STALE.into()),
                }
            });
            proc.write_parts_guarded(vec![(bytes, Duration::ZERO)], guard)
        } else if answers {
            // Keys that answer go only into Claude's input box: a known dialog is answered on its
            // card; an unrecognised dialog, a partial frame or one drawn at another size fails
            // closed. Checked here and again by the writer right before the bytes.
            match input_ready(&proc, None, false) {
                Ok(()) => {}
                Err(why) if why == PROMPT_OPEN => return Err(prompt_open()),
                Err(_) => return Err(unclear()),
            }
            let weak = Arc::downgrade(&proc);
            let guard = first_only(move || match weak.upgrade() {
                Some(p) => input_ready(&p, None, false),
                None => Err("the program has exited".into()),
            });
            proc.write_parts_guarded(vec![(bytes, Duration::ZERO)], guard)
        } else {
            proc.write_parts_guarded(vec![(bytes, Duration::ZERO)], first_only(|| Ok(())))
        };
        match written {
            Ok(()) => {}
            Err(WriteError::Refused(why)) if why == PROMPT_OPEN => return Err(prompt_open()),
            Err(WriteError::Refused(why)) if why == SCREEN_UNCLEAR => return Err(unclear()),
            Err(WriteError::Refused(why)) if why == STALE => return Err(stale()),
            Err(_) => return Err(err(503, "unavailable", "Could not reach the session")),
        }
        let mut inner = self.inner();
        if escape && let Some(rt) = inner.rt.get_mut(id) {
            rt.phone_stop = true; // stop-live: an Esc from the phone, like interrupt
        }
        if checked && moves_only {
            // Cursor moves on a screen card answer nothing yet: the card stays (the screen check
            // replaces it once the screen shows a dialog it knows, or the input box).
            return inner.reg.get(id).ok_or_else(not_found);
        }
        if state_of(&session) == "waiting" && Self::still(&inner, id, Self::epoch_of(&inner, id)) {
            // F5: a picker opened from idle (a slash command) and dismissed here leaves Claude
            // idle (no turn runs, no Stop hook will come); an unclear screen goes back to what
            // it was; a dialog of a running turn goes back to working.
            return self.after_answer(&mut inner, id).ok_or_else(not_found);
        }
        inner.reg.get(id).ok_or_else(not_found)
    }

    /// Answer the open prompt: `{revision, option_id}`. The screen is captured and parsed again
    /// (once more after a short pause if that frame does not show the same dialog: one messy
    /// frame is not a change); if the dialog changed (or the revision is old, or another answer
    /// to it is in flight) nothing is typed and 409 `stale_prompt` is returned. The keys come
    /// from the fresh parse, written as one input job the writer drops if the dialog on screen
    /// is no longer this one right before the first byte.
    pub fn choose(&self, id: &str, body: &Value) -> Result<Value> {
        let stale = || err(409, "stale_prompt", "The prompt changed; look again");
        let revision = body["revision"].as_u64().ok_or_else(|| err(400, "bad_request", "revision is required"))?;
        let option_id = body["option_id"].as_str().filter(|s| !s.is_empty() && s.len() <= 8)
            .ok_or_else(|| err(400, "bad_request", "option_id is required"))?;
        let (epoch, proc, ident) = {
            let mut inner = self.inner();
            Self::ready(&inner)?;
            let session = inner.reg.get(id).ok_or_else(not_found)?;
            Self::require_live(&session)?;
            let prompt = session["prompt"].clone();
            if prompt.is_null() || prompt["revision"].as_u64() != Some(revision) {
                return Err(stale());
            }
            if prompt["clipped"].as_bool() == Some(true) && !digit_option(&prompt, option_id) {
                // Taller than the screen: the cursor may sit off screen, so only an option with
                // its digit (absolute, no moves) is answered from the phone (1.9.0; the card shows
                // the whole visible body in `full_body`). Others: answer it on the PC.
                return Err(err(409, "prompt_clipped", "This prompt is too tall to show whole; answer it on the PC"));
            }
            let epoch = Self::epoch_of(&inner, id);
            let rt = self.runtime(&mut inner, id);
            let proc = rt.proc.clone().ok_or_else(|| err(409, "not_running", "The session is not running"))?;
            (epoch, proc, rt.prompt_fp.clone())
        };
        let mut fresh = dialog_on(&proc.capture(SCREEN)).filter(|_| proc.frame_current());
        if fresh.as_ref().is_none_or(|(_, i)| *i != ident) {
            std::thread::sleep(RECAPTURE);
            fresh = dialog_on(&proc.capture(SCREEN)).filter(|_| proc.frame_current());
        }
        let Some((fresh, fresh_ident)) = fresh else { return Err(stale()) };
        if fresh_ident != ident {
            let mut inner = self.inner();
            if Self::still(&inner, id, epoch) {
                self.update(&mut inner, id, vec![("state", json!("waiting")), ("prompt", Self::prompt_value(&fresh, &fresh_ident))]);
            }
            return Err(stale());
        }
        let mut check = serde_json::to_value(&fresh).unwrap_or_default();
        stamp_option_ids(&mut check);
        if !check["options"].as_array().into_iter().flatten().any(|o| o["id"] == option_id) {
            return Err(stale());
        }
        if fresh.clipped && !digit_option(&check, option_id) {
            return Err(err(409, "prompt_clipped", "This prompt is too tall to show whole; answer it on the PC"));
        }
        // Claim this revision: a second answer to the same card is stale.
        {
            let mut inner = self.inner();
            let current = inner.reg.get(id).map(|s| s["prompt"]["revision"].as_u64());
            let rt = self.runtime(&mut inner, id);
            if current != Some(Some(revision)) || rt.prompt_fp != ident || rt.claimed == revision || rt.epoch != epoch
                || rt.prompt_epoch != epoch
            {
                return Err(stale());
            }
            rt.claimed = revision;
        }
        // The keys are worked out on the writer thread from the screen as it is then (the option
        // by its id in that parse; the digit for a numbered option, else moves from the cursor
        // where it is now), and before the final Enter the cursor must sit on that option.
        let target: Arc<Mutex<Option<usize>>> = Arc::new(Mutex::new(None));
        let (weak, expected, wanted, slot) = (Arc::downgrade(&proc), ident.clone(), option_id.to_owned(), target.clone());
        let plan: Plan = Box::new(move || {
            let proc = weak.upgrade().ok_or("the program has exited")?;
            if !proc.frame_current() {
                return Err(STALE.into()); // the model may not match Claude's screen yet
            }
            let pane = proc.capture(SCREEN);
            let (parts, _label) = option_keys(&pane, &expected, &wanted)?;
            *lock(&slot) = Some(parts.len());
            Ok(parts)
        });
        let (weak, expected, wanted) = (Arc::downgrade(&proc), ident.clone(), option_id.to_owned());
        let guard: Guard = Box::new(move |step| {
            if step == 0 {
                return Ok(()); // the plan just checked this screen
            }
            let Some(count) = *lock(&target) else { return Err(STALE.into()) };
            let proc = weak.upgrade().ok_or_else(|| STALE.to_string())?;
            // Claude may still be drawing the last move (a long list takes several): a short wait.
            let until = std::time::Instant::now() + CURSOR_WAIT;
            loop {
                match choice_ready(&proc, &expected, &wanted, step + 1 == count) {
                    Err(_) if std::time::Instant::now() < until => std::thread::sleep(Duration::from_millis(20)),
                    done => return done,
                }
            }
        });
        // A model picked for this chat: a resume must not put the launch's `--model` back (Claude
        // keeps the model a chat was saved on).
        let switched = fresh.session_only && digit_option(&check, option_id);
        let written = proc.write_planned(plan, guard);
        let mut inner = self.inner();
        match written {
            Ok(()) => {}
            Err(e) => {
                if !matches!(e, WriteError::Failed(_)) {
                    // Nothing chosen (refused, or only cursor moves before the Enter was withheld):
                    // it may be answered again.
                    self.runtime(&mut inner, id).claimed = 0;
                }
                return Err(match e {
                    WriteError::Refused(why) | WriteError::Halted(why) if why == STALE => stale(),
                    _ => err(503, "unavailable", "Could not reach the session"),
                });
            }
        }
        if Self::still(&inner, id, epoch) {
            let now = self.now();
            let rt = self.runtime(&mut inner, id);
            rt.last_capture = now; // let the screen settle before re-reading
            // A picker opened from idle (a slash command) is idle again once answered; a dialog of
            // the start phase (e.g. "New MCP server found") goes back to `starting` (the start
            // phase goes on); the screen is still watched a while in case another opens.
            rt.idle_watch = now + IDLE_WATCH;
            self.after_answer(&mut inner, id);
            if switched {
                self.update(&mut inner, id, vec![("model", Value::Null)]);
            }
        }
        inner.reg.get(id).ok_or_else(not_found)
    }

    /// Open the session in a real window on pc (WezTerm viewer). Only on request, never by itself,
    /// and only while the pipe listener is healthy. The window gets a one-use ticket for this
    /// session, never the hub token.
    pub fn show(&self, id: &str) -> Result<Value> {
        let session = self.current(id)?;
        Self::require_live(&session)?;
        if !self.viewer_available.load(Ordering::SeqCst) {
            return Err(err(409, "viewer_unavailable", "The PC window is not available right now"));
        }
        // Mux hosting: the chat's own pane (this launch's, as its record names it) is moved into
        // the user's window and activated; no ticket, no viewer.
        if let Some(mux) = self.mux() {
            let name = pty_name(id);
            let proc = self.proc(id)?;
            let pane = self.host.get(&name).filter(|p| Arc::ptr_eq(p, &proc)).and_then(|_| self.host.pane_of(&name))
                .ok_or_else(|| err(409, "not_running", "The session is not running"))?;
            mux.show_named(&name, pane).map_err(|e| {
                (self.log)(&format!("cbox show failed for {id}: {e}"));
                err(503, "unavailable", format!("Could not show the chat on the PC: {e}"))
            })?;
            let mut inner = self.inner();
            return self.update(&mut inner, id, vec![("window", json!(true))]).ok_or_else(not_found);
        }
        let ticket = self.tickets.issue(id);
        super::viewer::remember_title(id, session["title"].as_str().unwrap_or(""));
        (self.window)(id, &ticket).map_err(|e| {
            (self.log)(&format!("cbox window failed for {id}: {e}"));
            // pc-arch: no kitty of the user's runs; nothing was started (design §6: 409).
            if e == super::viewer::PC_TERMINAL_NOT_OPEN {
                return err(409, "pc_terminal_closed", e);
            }
            err(503, "unavailable", format!("Could not open the window on the PC: {e}"))
        })?;
        let mut inner = self.inner();
        self.update(&mut inner, id, vec![("window", json!(true))]).ok_or_else(not_found)
    }

    /// `/exit` (Esc, `/exit`, Enter as one input job past the seal), wait, then kill the whole tree.
    fn finish_close(&self, id: &str, epoch: u64, release: bool) -> Result<Value> {
        let (proc, draft) = self.inner().rt.get(id).filter(|rt| rt.epoch == epoch)
            .map_or((None, false), |rt| (rt.proc.clone(), rt.draft));
        if let Some(proc) = proc.filter(|p| p.exit_code().is_none()) {
            // P3-4: text typed on the PC in Claude's input box: `/exit` typed behind it would be
            // sent as a message (Esc does not clear the box). Marked as residue, the close sequence
            // is refused and the process tree is killed instead. 1.9.0 review F3: so is a screen
            // that shows neither the input box nor a known dialog (a redraw, an unknown UI, a frame
            // of another size): `/exit` could land anywhere there.
            let typed = !proc.frame_current()
                || match classify(&proc.capture(SCREEN), None) {
                    Screen::Input(t) => !input_empty(&t),
                    Screen::Unclear => true,
                    Screen::Dialog(..) => false,
                };
            if draft || typed {
                proc.mark_residue();
            }
            let parts = vec![(b"\x1b".to_vec(), Duration::from_millis(200)), (b"/exit".to_vec(), self.conf.paste_enter_delay),
                             (b"\r".to_vec(), Duration::ZERO)];
            // 1.9.0 review (round 2, new P1): the Escape may reveal text a dialog covered (a draft,
            // a paste it opened over). On the writer, right before the bytes: `/exit` only into
            // Claude's empty input box, and its Enter only while the box shows exactly `/exit`.
            // Anything else (or nothing readable within CLOSE_LOOK) stops the sequence there and
            // the process tree is killed instead.
            let weak = Arc::downgrade(&proc);
            let check: Guard = Box::new(move |step| {
                let want = match step {
                    1 => None,
                    2 => Some("/exit"),
                    _ => return Ok(()),
                };
                let p = weak.upgrade().ok_or("the program has exited")?;
                let until = std::time::Instant::now() + CLOSE_LOOK;
                loop {
                    let ok = p.frame_current()
                        && match classify(&p.capture(SCREEN), want) {
                            Screen::Input(t) => want.map_or(input_empty(&t), |w| t.trim() == w),
                            _ => false,
                        };
                    if ok {
                        return Ok(());
                    }
                    if std::time::Instant::now() >= until {
                        return Err(if want.is_none() { "the input box is not empty after Escape" } else { "the input box does not show /exit" }.into());
                    }
                    std::thread::sleep(Duration::from_millis(40));
                }
            });
            if proc.write_parts_sealed_guarded(parts, check).is_ok() && !proc.wait_exit(self.conf.close_timeout) {
                (self.log)(&format!("cbox {}: no exit after /exit, killing the tree (pid {:?})", pty_name(id), proc.pid()));
            }
        }
        self.stop(id, epoch, None, release)
    }

    /// Mark the session `closing` under the reservation and seal its input (nothing typed from
    /// here on but the close sequence); returns the launch epoch the caller must finish.
    fn begin_close(&self, inner: &mut Inner, id: &str) -> u64 {
        if let Some(proc) = inner.rt.get(id).and_then(|rt| rt.proc.clone()) {
            proc.seal();
        }
        self.fail_pending(inner, id, "session_stopped");
        self.update(inner, id, vec![("state", json!("closing")), ("error", Value::Null), ("close_error", Value::Null),
                                    ("prompt", Value::Null), ("activity", Value::Null)]);
        Self::epoch_of(inner, id)
    }

    /// 202 with the session `closing`; `/exit`, wait and the tree kill finish in the background
    /// (the session then turns `stopped`, or stays `closing` with error `close_failed`). Closing a
    /// session whose kill failed retries the kill now: 500 `close_failed` if it fails again.
    pub fn close(&self, id: &str) -> Result<Value> {
        let mut inner = self.inner();
        Self::ready(&inner)?;
        let session = inner.reg.get(id).ok_or_else(not_found)?;
        let state = state_of(&session).to_owned();
        if state == "closing" {
            if session["error"] != "close_failed" || inner.busy.contains(id) {
                return Ok(session);
            }
            let epoch = Self::epoch_of(&inner, id);
            inner.busy.insert(id.to_owned());
            drop(inner);
            return self.stop(id, epoch, None, true);
        }
        if !LIVE_STATES.contains(&state.as_str()) {
            return Ok(session);
        }
        if !inner.busy.insert(id.to_owned()) {
            return Err(err(409, "busy", "The session is busy"));
        }
        let epoch = self.begin_close(&mut inner, id);
        let session = inner.reg.get(id).ok_or_else(not_found)?;
        drop(inner);
        match self.me.upgrade() {
            Some(me) => {
                let owned = id.to_owned();
                let spawned = std::thread::Builder::new().name("cbox-close".into()).spawn(move || {
                    let _ = me.finish_close(&owned, epoch, true);
                });
                if spawned.is_err() {
                    let _ = self.finish_close(id, epoch, true);
                    return self.get(id);
                }
            }
            None => {
                let _ = self.finish_close(id, epoch, true);
                return self.get(id);
            }
        }
        Ok(session)
    }

    /// ⋮ → End session (reference app `end` parity): Claude's whole process tree is killed at once (no
    /// `/exit`: claude.exe and everything it started, which sit in the launch's job object; the
    /// kill also closes the pseudo console, which ends its ConPTY console host), so the PC viewer and any phone terminal on it close with it; then the
    /// chat is archived, so its tab goes on every client (the transcript stays; History lists it).
    /// Idempotent: a stopped chat is only archived, an archived one is returned as it is (after a
    /// sweep of a process that somehow outlived its session). Waits for a close/archive/resume in
    /// flight (a close in flight has its tree killed now). The kill not confirmed → 500
    /// `close_failed`: the session stays `closing`, the archive waits for the retried stop, and
    /// calling End again is safe.
    pub fn end(&self, id: &str) -> Result<Value> {
        let deadline = std::time::Instant::now() + self.conf.close_timeout + Duration::from_secs(3);
        // Procs of a close in flight whose kill is confirmed: each is killed once, not every lap.
        let mut killed: Vec<Arc<PtyProc>> = Vec::new();
        let mut inner = loop {
            let inner = self.inner();
            Self::ready(&inner)?;
            let session = inner.reg.get(id).ok_or_else(not_found)?;
            if !inner.busy.contains(id) {
                break inner;
            }
            let closing = (state_of(&session) == "closing").then(|| inner.rt.get(id).and_then(|rt| rt.proc.clone())).flatten();
            drop(inner);
            if let Some(proc) = closing.filter(|p| !killed.iter().any(|k| Arc::ptr_eq(k, p))) {
                if self.host.kill_exact(&proc).is_ok() {
                    killed.push(proc);
                }
            }
            if std::time::Instant::now() >= deadline {
                return Err(err(409, "busy", "The session is busy"));
            }
            std::thread::sleep(Duration::from_millis(50));
        };
        inner.busy.insert(id.to_owned());
        let current = inner.reg.get(id).ok_or_else(not_found)?;
        let proc = if is_active(&current) {
            let epoch = if state_of(&current) == "closing" { Self::epoch_of(&inner, id) } else { self.begin_close(&mut inner, id) };
            let proc = inner.rt.get(id).and_then(|rt| rt.proc.clone());
            drop(inner);
            if let Err(e) = self.stop(id, epoch, None, false) {
                let mut inner = self.inner();
                if let Some(rt) = inner.rt.get_mut(id) {
                    rt.archive_pending = true;
                }
                inner.busy.remove(id);
                return Err(e);
            }
            inner = self.inner();
            proc
        } else {
            // Stopped or archived: nothing of it should run; a leftover process is killed too. Its
            // tree is killed even when the main process already exited (what it started may still
            // run in its job / process group); killing an already-empty tree is a no-op.
            let leftover = inner.rt.get_mut(id).and_then(|rt| rt.proc.take());
            if let Some(proc) = &leftover {
                drop(inner);
                if let Err(e) = self.host.kill_exact(proc) {
                    (self.log)(&format!("cbox {}: end could not kill a leftover process: {e}", pty_name(id)));
                    let mut inner = self.inner();
                    if let Some(rt) = inner.rt.get_mut(id) {
                        rt.proc.get_or_insert_with(|| proc.clone());
                    }
                    inner.busy.remove(id);
                    return Err(err(500, "close_failed", "Claude could not be stopped on the PC; End again to retry"));
                }
                inner = self.inner();
            }
            leftover
        };
        let mut fields: Vec<(&str, Value)> = Vec::new();
        let result = match inner.reg.get(id) {
            None => Err(not_found()),
            Some(before) => {
                if state_of(&before) != "archived" {
                    fields.extend([("state", json!("archived")), ("archived_at", json!(self.now()))]);
                }
                if before["window"].as_bool() != Some(false) {
                    fields.push(("window", json!(false)));
                }
                if fields.is_empty() {
                    Ok(before)
                } else {
                    inner.save_failed = false;
                    let updated = self.update(&mut inner, id, fields).ok_or_else(not_found);
                    if std::mem::take(&mut inner.save_failed) {
                        self.roll_back(&mut inner, Some(before), id);
                        Err(Self::save_error())
                    } else {
                        updated
                    }
                }
            }
        };
        inner.busy.remove(id);
        drop(inner);
        // The viewer (`pc-agent view` in its own window) and phone terminals leave once the relay
        // sees the exit; give them a moment so the window is gone when End answers (best effort).
        if let Some(proc) = proc {
            let until = std::time::Instant::now() + END_VIEWER_WAIT;
            while proc.viewers() > 0 && std::time::Instant::now() < until {
                std::thread::sleep(Duration::from_millis(50));
            }
            if proc.viewers() > 0 {
                // Accepted difference: reference app answers 502 `window_kill_failed` when its viewer window
                // survives; here Claude's tree is already gone and the chat archived, so a viewer
                // still attached is only logged (it leaves once its relay sees the exit).
                (self.log)(&format!("cbox {}: a viewer was still attached after End", pty_name(id)));
            }
        }
        result
    }

    /// Title and archive. Works on the session as it is under the lock (not a copy read before).
    /// Archive holds one lifecycle reservation from the close through writing `archived`, so no
    /// resume can slip in between; if the kill fails the archive waits for the retried stop.
    pub fn patch(&self, id: &str, body: &Value) -> Result<Value> {
        let mut fields: Vec<(&str, Value)> = Vec::new();
        if let Some(title) = body.get("title") {
            let title = title.as_str().filter(|t| t.chars().count() <= TITLE_MAX).ok_or_else(|| err(400, "bad_title", "Invalid title"))?;
            fields.push(("title", json!(title.split_whitespace().collect::<Vec<_>>().join(" "))));
            fields.push(("title_custom", json!(!title.trim().is_empty())));
        }
        let archive = match body.get("archived") {
            None => None,
            Some(v) => Some(v.as_bool().ok_or_else(|| err(400, "bad_request", "archived must be true or false"))?),
        };
        let mut inner = self.inner();
        Self::ready(&inner)?;
        let current = inner.reg.get(id).ok_or_else(not_found)?;
        let mut reserved = false;
        if archive == Some(true) && state_of(&current) != "archived" {
            if !inner.busy.insert(id.to_owned()) {
                return Err(err(409, "busy", "The session is busy"));
            }
            reserved = true;
            if is_active(&current) {
                let epoch = if state_of(&current) == "closing" { Self::epoch_of(&inner, id) } else { self.begin_close(&mut inner, id) };
                drop(inner);
                if let Err(e) = self.finish_close(id, epoch, false) {
                    let mut inner = self.inner();
                    if let Some(rt) = inner.rt.get_mut(id) {
                        rt.archive_pending = true;
                    }
                    inner.busy.remove(id);
                    return Err(e);
                }
                inner = self.inner();
            }
            fields.extend([("state", json!("archived")), ("archived_at", json!(self.now())), ("window", json!(false))]);
        } else if archive == Some(false) && state_of(&current) == "archived" {
            fields.extend([("state", json!("stopped")), ("archived_at", Value::Null)]);
        }
        let result = match inner.reg.get(id) {
            None => Err(not_found()),
            Some(before) if !fields.is_empty() => {
                inner.save_failed = false;
                let updated = self.update(&mut inner, id, fields).ok_or_else(not_found);
                if std::mem::take(&mut inner.save_failed) {
                    self.roll_back(&mut inner, Some(before), id);
                    Err(Self::save_error())
                } else {
                    updated
                }
            }
            Some(session) => Ok(session),
        };
        if reserved {
            inner.busy.remove(id);
        }
        result
    }

    /// Exact terminal for the broker: full session id -> live `cb-<id8>`, else None.
    pub fn term_target(&self, id: &str) -> Option<String> {
        if !valid_session_id(id) {
            return None;
        }
        let session = self.inner().reg.get(id)?;
        (is_live(&session) && session["handed_off"].as_bool() != Some(true)).then(|| pty_name(id))
    }

    // ---------------------------------------------------------------- monitor

    /// pc-agent start: every session from an earlier run is stopped (its ConPTY died with it). An
    /// unreadable registry is left alone (nothing saved over it) and retried by the monitor.
    ///
    /// Mux hosting: chats outlive pc-agent. Their panes that are provably still ours (same mux
    /// run, pane listed, the very Claude we launched: [`super::mux::Mux::adoptable`]) are hosted
    /// again first, so their sessions stay live and are bound to them (never a second Claude on
    /// the same sid); an adopted pane no live session owns (an old spare) is killed by the
    /// monitor's orphan sweep.
    pub fn start(&self) {
        if let Some(mux) = self.mux() {
            for r in mux.adoptable() {
                if r.name != pty_name(&r.owner) {
                    continue; // a record that does not match its own owner is never trusted
                }
                match self.host.adopt_pane(&r.name, &r.owner, mux.pane_io(&r)) {
                    Ok(_) => (self.log)(&format!("cbox {}: re-adopted its WezTerm pane {}", r.name, r.pane)),
                    Err(e) => (self.log)(&format!("cbox {}: pane {} not re-adopted: {e}", r.name, r.pane)),
                }
            }
        }
        let mut inner = self.inner();
        self.load_registry(&mut inner);
    }

    /// Host phone chats in the user's WezTerm mux (cbox.json `"hosting": "mux"`); before [`Manager::start`].
    pub fn set_mux(&self, mux: Arc<super::mux::Mux>) {
        let _ = self.mux.set((mux, Mutex::new(super::mux::Watch::default())));
    }

    /// The mux chats run in (None: ConPTY hosting).
    pub fn mux(&self) -> Option<Arc<super::mux::Mux>> {
        self.mux.get().map(|(m, _)| m.clone())
    }

    /// Re-adopted panes of active sessions that have no process yet become their launch: started,
    /// the start phase handed over, hook rows of before the restart skipped (the screen and the
    /// pid file give the state from here).
    fn bind_adopted(&self, inner: &mut Inner) {
        let Some(mux) = self.mux() else { return };
        let now = self.now();
        for (name, info) in self.host.sessions() {
            let Some(pane) = self.host.pane_of(&name).filter(|_| !info.pane_dead) else { continue };
            let owner = info.owner.clone();
            if !inner.reg.get(&owner).is_some_and(|s| is_active(&s)) || inner.rt.get(&owner).is_some_and(|rt| rt.proc.is_some()) {
                continue;
            }
            let (Some(proc), Some(record)) = (self.host.get(&name), mux.record(&name).filter(|r| r.pane == pane && r.owner == owner)) else { continue };
            let rt = self.runtime(inner, &owner);
            rt.epoch += 1;
            rt.proc = Some(proc);
            rt.launch = record.launch;
            rt.started = true;
            rt.started_at = now;
            rt.launched = now;
            rt.start_pump = true;
            rt.tree_gen += 1;
            rt.sm = sm::State { started: true, handed: true, ..sm::State::launch() };
            rt.live_seed = true; // F4: the turn's start comes from the replayed event log
            if let Some(tail) = rt.hooks.as_mut() {
                tail.skip_existing();
            }
        }
    }

    /// Monitor (every check): the mux run changed or went away. Chats that were live under the old
    /// run lost their panes; each is resumed (`--resume <sid>`) exactly once, after the monitor
    /// stopped it and a mux runs again. While none runs and chats wait, only the mux's scheduled
    /// task is asked for ([`super::mux::Mux::ensure_up`], rate-limited).
    fn mux_watch(&self) {
        let Some((mux, watch)) = self.mux.get() else { return };
        let generation = mux.generation();
        let now = self.now();
        // the user's own PC chats the lost run took with it: each resumed once, in their own workspace.
        let own = mux.own_resumes(&mut lock(watch).own, generation, now);
        for record in own {
            self.resume_own(mux, &record);
        }
        let todo: Vec<String> = {
            let mut w = lock(watch);
            // The chats live in the mux at the last check: those are the ones a new run lost (the
            // monitor may already have stopped them by now, in any order).
            if w.generation.is_some() && generation != w.generation {
                for (id, launch) in std::mem::take(&mut w.live) {
                    if !w.pending.iter().any(|(p, _, _)| *p == id) {
                        (self.log)(&format!("cbox {}: the WezTerm mux restarted, resuming it once it stopped", pty_name(&id)));
                        w.pending.push((id, now, launch));
                    }
                }
            }
            w.generation = generation;
            w.live = if generation.is_some() {
                let inner = self.inner();
                inner.reg.sessions().iter()
                    .filter(|s| is_active(s) && state_of(s) != "closing")
                    .filter_map(|s| s["id"].as_str().map(str::to_owned))
                    .filter(|id| self.host.pane_of(&pty_name(id)).is_some())
                    .map(|id| {
                        let launch = inner.rt.get(&id).map(|rt| rt.launch.clone()).unwrap_or_default();
                        (id, launch)
                    })
                    .collect()
            } else {
                Vec::new()
            };
            if w.pending.is_empty() && !w.own.waiting() {
                return;
            }
            if generation.is_none() {
                drop(w);
                if let Err(e) = mux.ensure_up() {
                    (self.log)(&format!("cbox: {e}"));
                }
                return;
            }
            let inner = self.inner();
            let mut todo = Vec::new();
            w.pending.retain(|(id, since, launch)| {
                let Some(session) = inner.reg.get(id) else { return false };
                if inner.busy.contains(id) {
                    return true;
                }
                if state_of(&session) == "stopped" {
                    todo.push(id.clone());
                    return false;
                }
                // Still active under the lost launch: the monitor stops it once its process is
                // seen gone. Another launch (a resume from the app) is left alone.
                let same = inner.rt.get(id).is_some_and(|rt| rt.launch == *launch);
                is_active(&session) && same && now - since < super::mux::RESUME_WAIT_S
            });
            todo
        };
        for id in todo {
            match self.resume(&id) {
                Ok(_) => (self.log)(&format!("cbox {}: resumed after the WezTerm mux restart", pty_name(&id))),
                Err(e) => (self.log)(&format!("cbox {}: not resumed after the WezTerm mux restart: {}", pty_name(&id), e.message)),
            }
        }
    }

    /// `claude --resume <sid>` for one of the user's own chats, in a new pane of their own workspace,
    /// through `run-claude` with the chat's config dir and folder. Never managed afterwards.
    fn resume_own(&self, mux: &super::mux::Mux, r: &super::registry::HookRecord) {
        let short = r.session_id.get(..8).unwrap_or(&r.session_id);
        let cwd = Path::new(&r.cwd);
        if !cwd.is_absolute() || !cwd.is_dir() {
            (self.log)(&format!("PC chat {short}: its folder {:?} is gone, not resumed", r.cwd));
            return;
        }
        let argv = vec![self.conf.claude_exe.to_string_lossy().into_owned(), "--resume".into(), r.session_id.clone()];
        let env: Vec<(String, String)> = r.config_dir.iter().filter(|d| !d.is_empty()).map(|d| ("CLAUDE_CONFIG_DIR".to_owned(), d.clone())).collect();
        let env_remove = vec![hook::LAUNCH_ENV.to_owned(), hook::ROOT_ENV.to_owned()];
        match mux.launch_own(&format!("pc-{short}"), "resume", &argv, cwd, &env, &env_remove) {
            Ok(p) => (self.log)(&format!("PC chat {short}: resumed after the WezTerm mux restart (pane {})", p.pane)),
            Err(e) => (self.log)(&format!("PC chat {short}: not resumed after the WezTerm mux restart: {e}")),
        }
    }

    fn load_registry(&self, inner: &mut Inner) {
        match inner.reg.load() {
            Err(e) => {
                if !inner.blocked {
                    (self.log)(&format!("cbox registry could not be read, retrying: {e}"));
                }
                inner.blocked = true;
            }
            Ok(()) => {
                inner.blocked = false;
                let live: HashSet<String> = self.host.sessions().into_iter().filter(|(_, i)| !i.pane_dead).map(|(n, _)| n).collect();
                let now = self.now();
                for mut session in inner.reg.reconcile(&live, now) {
                    session["epoch"] = json!(next_epoch(session["epoch"].as_u64().unwrap_or(0), now));
                    inner.reg.put(session);
                }
                self.bind_adopted(inner);
                self.save(inner);
                if !std::mem::replace(&mut inner.recovered, true) {
                    self.recover_outboxes(inner);
                }
            }
        }
    }

    /// The input queues of the last run: a message still queued failed (`agent_restarted`); one
    /// that was being typed is delivered if the transcript shows it, else failed.
    fn recover_outboxes(&self, inner: &mut Inner) {
        let now = self.now();
        for session in inner.reg.sessions() {
            let id = session["id"].as_str().unwrap_or_default().to_owned();
            let mut outbox = load_outbox(&self.conf.root, &id);
            if outbox.is_empty() {
                continue;
            }
            // A floor saved before floors were per transcript counted every transcript of the
            // session: the same count only while it had just the one.
            let only_sid = session["sids"].as_array().is_none_or(|a| a.is_empty()).then(|| session["sid"].as_str().map(str::to_owned)).flatten();
            for e in outbox.iter_mut().filter(|e| e.floor_sid.as_deref() == Some("")) {
                e.floor_sid = only_sid.clone();
            }
            let unsettled = outbox.iter().any(Outgoing::waiting);
            if unsettled {
                if outbox.iter().any(|e| e.delivery == "submitting" || e.late_copy()) {
                    let messages = self.read_messages(&session);
                    let keyed: Vec<(&str, usize, &Value)> = messages.iter().map(|(sid, seq, m)| (sid.as_str(), *seq, m)).collect();
                    Self::match_outbox(&mut outbox, &keyed);
                }
                for e in outbox.iter_mut().filter(|e| e.waiting()) {
                    if e.delivery == "submitting" && e.matched.is_some() {
                        e.delivery = "delivered";
                        e.error = None;
                    } else if e.delivery == "submitting" || e.late_copy() {
                        // It may have reached Claude (the transcript can lag or be unreadable):
                        // not retried blindly, and it still pairs if the transcript shows it later.
                        // A queued retry keeps its earlier copy's typing time (P3-1: a later
                        // retry still waits for that copy's echo).
                        if e.late_copy() {
                            e.typed = e.retry_of;
                        } else if e.typed == 0.0 {
                            // 1.9.0 review F1 (round 2): stopped between the pick and the saved typing
                            // time. The pick (`submitting`) was saved before any byte went (write
                            // ahead), so the attempt may have reached Claude: it counts as typed from
                            // then (a retry waits for proof it never did).
                            e.typed = e.changed.max(e.created);
                        }
                        e.delivery = "failed";
                        e.error = Some("unconfirmed".into());
                    } else {
                        e.delivery = "failed";
                        e.error = Some("agent_restarted".into());
                    }
                    e.changed = now;
                }
            }
            let rt = self.runtime(inner, &id);
            rt.outbox = outbox;
            Self::prune_outbox(rt, now);
            if unsettled {
                self.persist_outbox(inner, &id);
            }
        }
    }

    /// Every transcript message of a session (all sids), read with fresh guarded readers.
    /// Every transcript message of the session, each with its sid and seq in that transcript.
    fn read_messages(&self, session: &Value) -> Vec<(String, usize, Value)> {
        let id = session["id"].as_str().unwrap_or_default();
        let mut sids: Vec<String> = session["sids"].as_array().into_iter().flatten().filter_map(|s| s.as_str().map(str::to_owned)).collect();
        sids.push(session["sid"].as_str().unwrap_or_default().to_owned());
        let mut out = Vec::new();
        for sid in sids {
            // Only paired with the outbox (never shown): no `[[send:]]` copies here.
            let mut reader = TranscriptReader::new(self.transcript_path(session, Some(&sid)), id.to_owned(), None, Some(self.conf.home.clone()));
            reader.guard = Some(self.conf.projects_for(session));
            reader.poll();
            let offset = out.len();
            out.extend(reader.messages().iter().map(|m| (sid.clone(), m.seq as usize, Self::wire(m, offset))));
        }
        out
    }

    /// The monitor thread: one tick every `conf.poll` (faster while a message is on its way in,
    /// see [`FAST_POLL`]) until the manager is dropped.
    pub fn spawn_monitor(self: &Arc<Self>) -> std::io::Result<std::thread::JoinHandle<()>> {
        let weak = Arc::downgrade(self);
        let wake = self.wake.clone();
        std::thread::Builder::new().name("cbox-monitor".into()).spawn(move || {
            loop {
                let Some(manager) = weak.upgrade() else { return };
                manager.tick();
                let pace = manager.pace();
                drop(manager);
                let (woken, bell) = &*wake;
                let mut woken = lock(woken);
                if !*woken {
                    woken = bell.wait_timeout(woken, pace).map_or_else(|e| e.into_inner().0, |r| r.0);
                }
                *woken = false;
            }
        })
    }

    /// The next monitor tick now, not after its pace (a create or send: the start phase or pump
    /// goes on at once, and the pace is worked out again; 1.9.2 waited up to `conf.poll`).
    fn wake_monitor(&self) {
        let (woken, bell) = &*self.wake;
        *lock(woken) = true;
        bell.notify_all();
    }

    /// How long the monitor sleeps before its next tick.
    fn pace(&self) -> Duration {
        let now = self.now();
        let mut inner = self.inner();
        let Inner { reg, rt, .. } = &mut *inner;
        let mut fast = false;
        for (id, rt) in rt.iter_mut() {
            let state = reg.sessions.get(id).map_or("stopped", |s| state_of(s));
            // A draft typed on the PC holds every message until the box is empty (kick() waits):
            // nothing for fast ticks to speed up (the box is checked at the usual pace).
            let eligible = !rt.draft && delivering([(state, rt.outbox.as_slice())]);
            let last_change = rt.outbox.iter().map(|e| e.changed).fold(0.0, f64::max);
            let delivery = fast_for(eligible, &mut rt.fast_since, last_change, now);
            // A turn a phone message just started (its delivery the outbox's last change): its
            // Stop is read within a fast tick, so a short reply goes idle at once.
            let turn = state == "working" && rt.outbox.iter().any(|e| e.delivery == "delivered" && now - e.changed < FAST_CAP_S);
            fast |= delivery || turn || (state == "starting" && now - rt.launched < START_FAST_S);
        }
        if fast { self.conf.poll.min(FAST_POLL) } else { self.conf.poll }
    }

    pub fn tick(&self) {
        let now = self.now();
        self.flush();
        let check = {
            let mut inner = self.inner();
            let due = now - inner.last_check >= self.conf.check_interval;
            if due {
                inner.last_check = now;
            }
            due
        };
        if check {
            self.check_procs();
            self.mux_watch();
        }
        let ids: Vec<String> = {
            let inner = self.inner();
            inner.reg.sessions().iter().filter(|s| is_live(s)).filter_map(|s| s["id"].as_str().map(str::to_owned))
                .filter(|id| !inner.busy.contains(id)).collect()
        };
        for id in ids {
            self.step(&id);
        }
        self.warm_tick();
    }

    fn check_procs(&self) {
        let (targets, orphans) = {
            let mut inner = self.inner();
            if inner.blocked {
                self.load_registry(&mut inner);
                if inner.blocked {
                    return;
                }
            }
            let targets: Vec<(String, u64, bool, Option<Arc<PtyProc>>)> = inner
                .reg
                .sessions()
                .iter()
                .filter(|s| is_active(s))
                .filter_map(|s| s["id"].as_str().map(|id| (id.to_owned(), state_of(s) == "closing")))
                .filter(|(id, _)| !inner.busy.contains(id))
                .map(|(id, closing)| {
                    let epoch = Self::epoch_of(&inner, &id);
                    let proc = inner.rt.get(&id).and_then(|rt| rt.proc.clone());
                    (id, epoch, closing, proc)
                })
                .collect();
            // `cb-*` processes no active or launching session owns (a stop that lost track of
            // it): kill them.
            let orphans: Vec<Arc<PtyProc>> = self
                .host
                .sessions()
                .into_iter()
                .filter(|(name, info)| {
                    name.starts_with("cb-")
                        && !info.pane_dead
                        && !inner.busy.contains(&info.owner)
                        && !inner.launching.contains(&info.owner)
                        && !Self::is_spare(&inner, &info.owner)
                        && !inner.reg.get(&info.owner).is_some_and(|s| is_active(&s))
                })
                .filter_map(|(name, _)| self.host.get(&name))
                .collect();
            (targets, orphans)
        };
        for (id, epoch, closing, proc) in targets {
            let alive = proc.as_ref().is_some_and(|p| p.exit_code().is_none());
            if !closing && alive {
                continue;
            }
            // Reserve only if nothing moved since the listing: same launch and process, still
            // active, not reserved by anyone else (an archive, a close, a resume).
            let reserved = {
                let mut inner = self.inner();
                let same_proc = match (&proc, inner.rt.get(&id).and_then(|rt| rt.proc.as_ref())) {
                    (Some(a), Some(b)) => Arc::ptr_eq(a, b),
                    (None, None) => true,
                    _ => false,
                };
                let unchanged = Self::epoch_of(&inner, &id) == epoch
                    && same_proc
                    && inner.reg.get(&id).is_some_and(|s| is_active(&s) && (state_of(&s) == "closing") == closing);
                unchanged && inner.busy.insert(id.clone())
            };
            if reserved {
                if !closing {
                    (self.log)(&format!("cbox {}: exited", pty_name(&id)));
                }
                let _ = self.stop(&id, epoch, None, true);
            }
        }
        for proc in orphans {
            (self.log)(&format!("cbox {}: no live session owns it, killing", proc.name));
            if let Err(e) = self.host.kill_exact(&proc) {
                (self.log)(&format!("cbox {}: kill failed: {e}", proc.name));
            }
        }
        let mut inner = self.inner();
        let now = self.now();
        let dropped = inner.reg.prune(now);
        if !dropped.is_empty() {
            for id in &dropped {
                inner.rt.remove(id);
                let _ = std::fs::remove_file(self.conf.root.join(id).join("outbox.json"));
            }
            self.save(&mut inner);
        }
    }

    pub fn step(&self, id: &str) {
        let Some((epoch, proc, launch)) = ({
            let inner = self.inner();
            inner.rt.get(id).and_then(|rt| rt.proc.clone().map(|p| (rt.epoch, p, rt.launch.clone())))
        }) else {
            return;
        };
        if proc.exit_code().is_some() {
            return; // check_procs stops it
        }
        let rows: Vec<Value> = {
            let mut inner = self.inner();
            if Self::epoch_of(&inner, id) != epoch {
                return;
            }
            self.runtime(&mut inner, id).hooks.as_mut().map(HookTail::poll).unwrap_or_default()
        };
        // Rows from an earlier launch (or a hook without our launch id) are not this process.
        for row in rows.iter().filter(|r| r["launch"].as_str() == Some(launch.as_str())) {
            self.on_hook(id, epoch, &proc, row);
        }
        self.settle_typed(id, epoch, &proc);
        // Read the transcript first also while starting: a first message's user row means its
        // turn started (P3-C: even with no hook), and history a resumed session already had is
        // read before the first messages are handed over (it never counts as a new turn).
        self.poll_transcript(id, epoch);
        if self.v2() {
            // Claude's own pid file: the strongest state signal (every field optional).
            let mut inner = self.inner();
            if Self::still(&inner, id, epoch)
                && let Some(event) = self.pid_event(&mut inner, id, &proc)
            {
                self.drive(&mut inner, id, event);
            }
        }
        self.step_live(id, epoch);
        if self.starting(id, epoch, &proc) {
            return;
        }
        {
            let mut inner = self.inner();
            if Self::still(&inner, id, epoch) {
                self.kick(&mut inner, id);
            }
        }
        let now = self.now();
        let (state, capture_due) = {
            let mut inner = self.inner();
            if !Self::still(&inner, id, epoch) {
                return;
            }
            let Some(session) = inner.reg.get(id) else { return };
            let state = state_of(&session).to_owned();
            let rt = self.runtime(&mut inner, id);
            // Idle sessions are watched a while after input (from the phone or a viewer: typing
            // can open a picker) and while a withheld draft waits to be settled.
            let viewer_typed = rt.proc.as_ref().is_some_and(|p| wall_now() - p.last_input() < IDLE_WATCH);
            let watched = matches!(state.as_str(), "working" | "waiting")
                || (state == "idle" && (now < rt.idle_watch || viewer_typed || rt.held.is_some() || rt.draft));
            let due = watched && now - rt.last_capture >= 1.0;
            if due {
                rt.last_capture = now;
            }
            (state, due)
        };
        if capture_due {
            self.capture(id, epoch, &proc, &state);
        }
        let due = {
            let mut inner = self.inner();
            let Some(session) = inner.reg.get(id) else { return };
            let busy = matches!(state_of(&session), "working" | "waiting") || session["agents_running"].as_u64().unwrap_or(0) > 0;
            now - self.runtime(&mut inner, id).tree_at >= if busy { 1.0 } else { 5.0 }
        };
        if due {
            self.refresh_tree(id, false);
        }
    }

    /// Live state (live.rs, state-design.md B3): fold the chat's hook event log, feed its edges the
    /// legacy hooks lack (a tool start, Esc during a tool, compaction) to the state machine, and
    /// publish `live`, the synthesized `activity` (when the screen shows no spinner) and
    /// `agents_running` (max of the tree's and the log's). The machine keeps the published `state`.
    fn step_live(&self, id: &str, epoch: u64) {
        let now = self.now();
        let (sid, launched, seed) = {
            let mut inner = self.inner();
            if !Self::still(&inner, id, epoch) {
                return;
            }
            let Some(sid) = inner.reg.get(id).and_then(|s| s["sid"].as_str().map(str::to_owned)) else { return };
            let rt = self.runtime(&mut inner, id);
            (sid, rt.launched, rt.live_seed)
        };
        let polled = {
            let mut hub = lock(&self.live);
            let Some(hub) = hub.as_mut() else { return };
            hub.poll(&sid, wall_now()).map(|(live, rows)| (live.clone(), rows))
        };
        let Some((live, rows)) = polled else { return }; // no event log: the legacy signals alone
        let mut inner = self.inner();
        if !Self::still(&inner, id, epoch) {
            return;
        }
        let rt = self.runtime(&mut inner, id);
        rt.live_seed = false;
        rt.sm.hub_busy = !live.tools.is_empty();
        if seed
            && rt.sm.turn_at == 0.0
            && let Some(turn) = &live.turn
        {
            rt.sm.turn_at = turn.started_at;
        }
        if self.v2() {
            // Only this launch's rows move the machine (a first poll returns the whole log).
            for row in rows.iter().filter(|r| r.ts + 2.0 >= launched) {
                let hook = match (row.e.as_str(), row.agent.is_some()) {
                    ("PreToolUse", false) => sm::Hook::ToolStart,
                    ("PostToolUseFailure", false) if row.intr => sm::Hook::Interrupted,
                    ("PreCompact", _) => sm::Hook::CompactStart,
                    ("PostCompact", _) => sm::Hook::CompactEnd,
                    ("SessionStart", _) if row.src.as_deref() == Some("compact") => sm::Hook::CompactEnd,
                    _ => continue,
                };
                self.drive(&mut inner, id, sm::Event::Hook { hook, at: Some(row.ts) });
            }
        }
        let Some(session) = inner.reg.get(id) else { return };
        let state = state_of(&session).to_owned();
        let rt = self.runtime(&mut inner, id);
        let (status, pid_at) = match &rt.pid_seen {
            Some((stamp, key)) => (key.split('\u{1f}').next().map(str::to_owned), (*stamp > 0).then(|| *stamp as f64 / 1000.0)),
            None => (None, None),
        };
        let waiting_for = rt.pid_seen.as_ref().and_then(|(_, key)| key.split_once('\u{1f}')).map(|(_, w)| w.to_owned());
        let usage = rt.readers.get(&sid).and_then(|r| r.last_usage.clone());
        let fb = super::live::Fallback {
            gone: false,
            pid_status: status,
            pid_at,
            waiting_for,
            interrupt_at: None,
            ctx: usage.as_ref().and_then(|(m, u)| super::live::ctx_from_usage(m.as_deref(), u)),
            model: usage.and_then(|u| u.0),
        };
        let mut view = live.view(&fb);
        if state == "starting" {
            view.phase = super::live::Phase::Starting; // the start phase is state.rs's
        }
        if let Some(rule) = view.fallback {
            let mark = format!("{rule}|{}", view.updated_at);
            if rt.live_fb != mark {
                rt.live_fb = mark;
                (self.log)(&format!("cbox {}: live state {}/{} by the {rule} fallback", pty_name(id), view.phase.as_str(), view.detail.unwrap_or("-")));
            }
        }
        rt.live_activity = view.activity_text();
        rt.live_agents = view.agents_running;
        let tree_agents = rt.tree.iter().filter(|n| n["state"] == "running").count();
        let spinner_fresh = now - rt.spinner_at < 3.0;
        let key = view.key();
        let mut fields: Vec<(&str, Value)> = Vec::new();
        if rt.live_key != key {
            rt.live_key = key;
            fields.push(("live", view.wire_json()));
        }
        match state.as_str() {
            "working" if !spinner_fresh => fields.push(("activity", json!(rt.live_activity))),
            "idle" => fields.push(("activity", json!(rt.live_activity))),
            _ => {}
        }
        fields.push(("agents_running", json!(tree_agents.max(view.agents_running))));
        self.update(&mut inner, id, fields);
    }

    /// Start phase: logged-out screen, start timeout (armed until the session is really ready:
    /// the trust dialog and a SessionStart hook seen before it included), trust dialog, ready
    /// fallback, then the queued first messages (handed to the pump), then `idle`.
    /// Returns true while the session is still starting.
    fn starting(&self, id: &str, epoch: u64, proc: &Arc<PtyProc>) -> bool {
        let now = self.now();
        let mut inner = self.inner();
        if !Self::still(&inner, id, epoch) {
            return true;
        }
        let Some(session) = inner.reg.get(id) else { return true };
        if state_of(&session) != "starting" {
            return false;
        }
        let screen = proc.capture(60);
        let rt = self.runtime(&mut inner, id);
        if logged_out(&screen) {
            (self.log)(&format!("cbox {}: logged out", pty_name(id)));
            drop(inner);
            let _ = self.stop(id, epoch, Some("logged_out"), false);
            return true;
        }
        if rt.started_at == 0.0 && now - rt.launched > self.conf.start_timeout {
            (self.log)(&format!("cbox {}: not ready within {}s", pty_name(id), self.conf.start_timeout));
            drop(inner);
            let _ = self.stop(id, epoch, Some("start_timeout"), false);
            return true;
        }
        if let Some(keys) = trust_keys(&screen) {
            // Let the dialog finish drawing first (K0 waited 1.5 s; a key on its first frame
            // raced claude's input setup).
            if rt.trust_seen == 0.0 {
                rt.trust_seen = now;
            }
            if trust_due(keys, rt.trust_key, rt.trust_seen, rt.last_trust, rt.trust_tries, now) {
                rt.trust_tries += 1;
                rt.last_trust = now;
                rt.trust_key = Some(keys);
                let _ = proc.write_nowait(keys);
                let key = if keys == b"\r" { "Enter" } else { "Down" };
                (self.log)(&format!("cbox {}: trust dialog, sent {key}", pty_name(id)));
            }
            return true;
        }
        if ready_screen(&screen) && now - rt.launched >= 2.0 {
            rt.started = true; // no SessionStart hook seen: the ready prompt is enough
        }
        if !rt.started {
            return true;
        }
        if rt.started_at == 0.0 {
            rt.started_at = now;
            // Claude started (logged in): the warm spare's failure backoff is over (prewarm.rs).
            inner.warm.worked();
        }
        let rt = self.runtime(&mut inner, id);
        // F2: first messages go only into Claude's input box once it has shown empty on a
        // current frame for `paste_delay` (the SessionStart hook comes before the box takes a
        // paste; under load, much before). That hold starts after SessionStart, so it is the only
        // wait for them (1.9.2: 1.9.1 also waited a blind `paste_delay` first). Without one, idle
        // is published `paste_delay` after SessionStart (a send right after still finds a box
        // that takes it).
        let first = !rt.start_pump && rt.outbox.iter().any(|e| e.delivery == "pending");
        if !first && now - rt.started_at < self.conf.paste_delay {
            return true;
        }
        if first {
            let current = proc.frame_current();
            let pane = proc.capture(SCREEN);
            let screen = if current { classify(&pane, None) } else { Screen::Unclear };
            if matches!(screen, Screen::Dialog(..)) {
                // A dialog before the first message (one the start phase does not answer
                // itself): the phone shows it; once it is gone the start phase goes on.
                self.show_dialog(&mut inner, id, proc);
                self.runtime(&mut inner, id).unclear_from = Some("starting".into());
                return true;
            }
            let composer = matches!(&screen, Screen::Input(t) if input_empty(t));
            let started_at = self.runtime(&mut inner, id).started_at;
            if current && matches!(screen, Screen::Unclear) && now - started_at >= START_UNCLEAR {
                // 1.9.0: held for the screen and logged, still `starting` (never a card).
                self.screen_unclear(&mut inner, id, proc);
            }
            let rt = self.runtime(&mut inner, id);
            if !composer {
                rt.composer_at = 0.0;
                return true;
            }
            rt.unclear_since = 0.0;
            if rt.composer_at == 0.0 {
                rt.composer_at = now;
            }
            if now - rt.composer_at < self.conf.paste_delay {
                return true;
            }
        }
        if self.v2() {
            // The first messages go in before `idle` is published, so nothing sent later
            // overtakes them; the machine ends the start phase (`working` if a first message's
            // turn runs, P1-A) once nothing of them waits.
            self.drive(&mut inner, id, sm::Event::Handed);
            if self.runtime(&mut inner, id).sm.start_turn {
                self.drive(&mut inner, id, sm::Event::Ready);
                return false;
            }
            if rt_draft_cleared(self, &mut inner, id, proc) {
                self.runtime(&mut inner, id).draft = false;
            }
            let rt = self.runtime(&mut inner, id);
            if rt.pumping || rt.outbox.iter().any(Outgoing::waiting) {
                self.kick(&mut inner, id);
                return true;
            }
            self.drive(&mut inner, id, sm::Event::Ready);
            return true;
        }
        let rt = self.runtime(&mut inner, id);
        // The first messages go in before `idle` is published, so nothing sent later overtakes them.
        rt.start_pump = true;
        if rt.start_turn {
            // P1-A: a first message started a turn (its UserPromptSubmit or transcript row came,
            // no turn end yet): the start phase ends now, so the turn's dialogs reach the phone.
            // Claude is working, not idle (design (b): nothing else is typed into that turn); the
            // other first messages go in once it is idle, in order, like any message.
            self.update(&mut inner, id, vec![("state", json!("working"))]);
            return false;
        }
        if rt.draft && proc.frame_current() && matches!(classify(&proc.capture(SCREEN), None), Screen::Input(t) if input_empty(&t)) {
            // P2-B: the draft typed on the PC is gone (sent or cleared): the first messages go on.
            self.runtime(&mut inner, id).draft = false;
        }
        let rt = self.runtime(&mut inner, id);
        if rt.pumping || rt.outbox.iter().any(Outgoing::waiting) {
            self.kick(&mut inner, id);
            return true;
        }
        self.update(&mut inner, id, vec![("state", json!("idle"))]);
        true
    }

    /// Design (c), the screen half: a typed command (`/x`, `!x`: no hook, no transcript user
    /// message) Claude has not confirmed yet is confirmed by a dialog (its picker) in place of the
    /// input box or once the input box lets go of it; an ordinary message only by its own
    /// transcript row or hook (1.9.0 review F4). After [`CONFIRM_WAIT`] without a confirmation:
    /// still in the input box -> the Enter was lost (`not_submitted`, held); anything else ->
    /// `unconfirmed` (it still pairs with the transcript later; 1.9.0 review F1: an empty box
    /// never gets it typed again, a late acknowledgement looks the same). Nothing here types a
    /// message again (round 2: not even a paste whose Enter was withheld on an empty box).
    /// inbox-now: a posted message still on its way in is confirmed by its enqueue record (the
    /// screen tells nothing about it: nothing was typed); after [`CONFIRM_WAIT`] without that record,
    /// its row or its hook it fails `unconfirmed` (it still pairs later; never posted again by itself).
    fn settle_posted(&self, id: &str, epoch: u64) {
        let (path, open) = {
            let inner = self.inner();
            if !Self::still(&inner, id, epoch) {
                return;
            }
            let Some(rt) = inner.rt.get(id) else { return };
            let open: Vec<(String, String, u64, f64)> = rt.outbox.iter()
                .filter(|e| e.posted && e.delivery == "submitting" && e.typed > 0.0 && e.matched.is_none())
                .map(|e| (e.client_id.clone(), e.text.clone(), e.byte_floor, e.typed))
                .collect();
            if open.is_empty() {
                return;
            }
            let Some(session) = inner.reg.get(id) else { return };
            (self.transcript_path(&session, None), open)
        };
        let now = self.now();
        let verdicts: Vec<(String, &'static str)> = open.into_iter().filter_map(|(cid, text, from, typed)| {
            if enqueue_recorded(&path, from, &text) {
                Some((cid, "delivered"))
            } else if now - typed >= CONFIRM_WAIT {
                Some((cid, "failed"))
            } else {
                None
            }
        }).collect();
        if verdicts.is_empty() {
            return;
        }
        let mut inner = self.inner();
        if !Self::still(&inner, id, epoch) {
            return;
        }
        for (cid, verdict) in verdicts {
            if !inner.rt.get(id).and_then(|rt| rt.outgoing(&cid)).is_some_and(|e| e.delivery == "submitting") {
                continue;
            }
            if verdict == "failed" {
                (self.log)(&format!("cbox {}: Claude never confirmed a posted message (no enqueue record, row or hook)", pty_name(id)));
                self.set_delivery(&mut inner, id, &cid, "failed", Some("unconfirmed"));
            } else {
                self.set_delivery(&mut inner, id, &cid, "delivered", None);
            }
        }
    }

    fn settle_typed(&self, id: &str, epoch: u64, proc: &PtyProc) {
        self.settle_posted(id, epoch);
        {
            let mut inner = self.inner();
            if !Self::still(&inner, id, epoch) {
                return;
            }
            let rt = self.runtime(&mut inner, id);
            let typed = rt.outbox.iter().any(|e| e.delivery == "submitting" && e.typed > 0.0 && e.matched.is_none() && !e.posted);
            if !typed || wall_now() < rt.settle_at {
                return;
            }
            rt.settle_at = wall_now() + 0.5;
        }
        if !proc.frame_current() {
            return;
        }
        let pane = proc.capture(SCREEN);
        let screen = classify(&pane, None);
        let spinning = spinner_line(&pane).is_some();
        let now = self.now();
        let mut inner = self.inner();
        if !Self::still(&inner, id, epoch) {
            return;
        }
        let state = inner.reg.get(id).map(|s| state_of(&s).to_owned()).unwrap_or_default();
        let quiet = matches!(state.as_str(), "idle" | "starting") && !spinning;
        let name = pty_name(id);
        let rt = self.runtime(&mut inner, id);
        let hooks_seen = rt.hooks_seen;
        let seen = rt.prompts_seen.clone();
        // Claude took this text (a hook or a transcript row) after it was typed: never typed again.
        let taken_since = |e: &Outgoing| seen.get(&hook::prompt_digest(&e.text)).is_some_and(|s| s.at >= e.typed);
        let mut changed: Vec<String> = Vec::new();
        // Enter was pressed with the text shown in the input box. A command (`/x`, `!x`: no
        // hook, no transcript message) counts as taken once a dialog (its picker) replaced the
        // box or the box let go of it. 1.9.0 review F4: an ordinary message is confirmed only by
        // its own transcript row or UserPromptSubmit digest, never by a dialog (it may belong to
        // something else).
        let taken = |text: &str| match &screen {
            Screen::Dialog(..) => is_command(text),
            Screen::Input(t) => is_command(text) && !input_shows(t, text),
            Screen::Unclear => false,
        };
        let mut held = None;
        let mut command_ran = false;
        for e in rt.outbox.iter_mut().filter(|e| e.delivery == "submitting" && e.typed > 0.0 && e.matched.is_none() && !e.posted) {
            if taken(&e.text) {
                e.delivery = "delivered";
                command_ran |= matches!(screen, Screen::Input(_));
            } else if now - e.typed >= CONFIRM_WAIT {
                match &screen {
                    Screen::Input(t) if !input_empty(t) && input_shows(t, &e.text) => {
                        e.delivery = "failed";
                        e.error = Some("not_submitted".into());
                        held = Some(e.client_id.clone());
                    }
                    _ => {
                        // 1.9.0 review F1: an empty box after the Enter cannot tell a lost Enter
                        // from a turn whose hook or transcript row is late: never typed again.
                        // `unconfirmed` (the phone says "maybe not sent"); it still pairs with a
                        // late row or hook.
                        if matches!(&screen, Screen::Input(t) if input_empty(t)) && quiet && hooks_seen && !taken_since(e) {
                            (self.log)(&format!("cbox {name}: Claude never confirmed a message (no hook, no transcript row); not typing it again"));
                        }
                        e.delivery = "failed";
                        e.error = Some("unconfirmed".into());
                    }
                }
            } else {
                continue;
            }
            e.changed = now;
            changed.push(e.client_id.clone());
        }
        if held.is_some() {
            // Its text is on the input line: nothing else is pasted (it would be glued to it),
            // a retry presses only Enter, and close does not type `/exit` behind it.
            rt.held = held;
            proc.mark_residue();
        }
        if command_ran && state == "idle" {
            // A command the box took (`/compact`, `!ls`) fires no hook: Claude is busy with it
            // until its empty input box shows again with no spinner (see `capture`).
            rt.cmd_busy = now;
            rt.cmd_idle = 0;
        }
        if changed.is_empty() {
            return;
        }
        self.persist_outbox(&inner, id);
        for cid in &changed {
            self.publish_message(&mut inner, id, cid);
        }
        if command_ran && state == "idle" && Self::still(&inner, id, epoch) {
            if self.v2() {
                self.drive(&mut inner, id, sm::Event::SendAck { command: true });
                self.update(&mut inner, id, vec![("activity", json!(spinner_line(&pane)))]);
            } else {
                self.update(&mut inner, id, vec![("state", json!("working")), ("activity", json!(spinner_line(&pane)))]);
            }
        }
        if Self::still(&inner, id, epoch) {
            self.kick(&mut inner, id);
        }
    }

    fn on_hook(&self, id: &str, epoch: u64, proc: &Arc<PtyProc>, row: &Value) {
        let event = row["event"].as_str().unwrap_or_default();
        // Hook-supplied paths are checked before the lock is taken (they may touch the disk).
        let new_sid = row["session_id"].as_str().filter(|s| valid_session_id(s)).map(str::to_owned);
        let transcript: Option<String> = if event == "SessionStart" {
            let sid = match &new_sid {
                Some(sid) => sid.clone(),
                None => self.inner().reg.get(id).and_then(|s| s["sid"].as_str().map(str::to_owned)).unwrap_or_default(),
            };
            // Checked against the projects folder of the session's own config dir.
            let session = self.inner().reg.get(id);
            let projects = session.map_or_else(|| self.conf.projects_dir(), |s| self.conf.projects_for(&s));
            row["transcript_path"].as_str().filter(|p| self.valid_transcript(&projects, p, &sid)).map(str::to_owned)
        } else {
            None
        };
        let mut inner = self.inner();
        if !Self::still(&inner, id, epoch) {
            return;
        }
        let Some(session) = inner.reg.get(id) else { return };
        let sid = session["sid"].as_str().unwrap_or_default().to_owned();
        self.runtime(&mut inner, id).hooks_seen = true;
        // The hook process's clock (seconds) when it ran: orders this row against the turn.
        let at = row["ts"].as_f64().filter(|t| *t > 0.0);
        if event == "UserPromptSubmit" && state_of(&session) == "starting" {
            // A new chat's timeline in the log: when Claude's hook ran and when it was read.
            let launched = self.runtime(&mut inner, id).launched;
            let ran = at.map_or_else(|| "?".to_owned(), |t| format!("{:.1}s", t - launched));
            (self.log)(&format!("cbox {}: first UserPromptSubmit (hook ran {ran}, read {:.1}s after its start)", pty_name(id), self.now() - launched));
        }
        match event {
            "SessionStart" => {
                match new_sid.as_deref() {
                    Some(new_sid) if new_sid != sid => {
                        self.switch_sid(&mut inner, id, new_sid, transcript.as_deref());
                    }
                    _ => {
                        if let Some(path) = transcript.filter(|p| Some(p.as_str()) != session["transcript"].as_str()) {
                            self.update(&mut inner, id, vec![("transcript", json!(path))]);
                            let rt = self.runtime(&mut inner, id);
                            rt.readers.remove(&sid);
                            rt.view.remove(&sid);
                        }
                    }
                }
                self.runtime(&mut inner, id).started = true;
                if self.v2() {
                    self.drive(&mut inner, id, sm::Event::Hook { hook: sm::Hook::SessionStart, at });
                }
            }
            "UserPromptSubmit" => {
                let rt = self.runtime(&mut inner, id);
                rt.cmd_busy = 0.0; // a real turn: its Stop ends it
                if let Some(r) = rt.readers.get_mut(&sid) {
                    r.working = Some(true);
                }
                let now = self.now();
                // Design (c): the hook with the digest of a message we typed confirms it: the
                // newest one being typed with that text, else (none is) the newest one that
                // failed in a way that may have reached Claude. The same text sent again after an
                // `unconfirmed` copy is the one this hook is for, never the old copy.
                if let Some(digest) = row["prompt_sha"].as_str() {
                    let rt = self.runtime(&mut inner, id);
                    if rt.hooked.len() >= 256 {
                        let live: HashSet<&str> = rt.outbox.iter().map(|e| e.client_id.as_str()).collect();
                        rt.hooked.retain(|c| live.contains(c.as_str()));
                    }
                    let launched = rt.launched;
                    let hooked = &rt.hooked;
                    let same = |e: &Outgoing| e.matched.is_none() && hook::prompt_digest(&e.text) == digest;
                    let unsure = |e: &Outgoing| e.delivery == "failed" && e.error.as_deref().is_some_and(|x| UNSURE.contains(&x));
                    // Hooks come in the order the prompts were submitted: the oldest message typed
                    // in this launch with this text that Claude took (being confirmed, or already
                    // confirmed by its transcript row or its dialog) and whose hook has not come
                    // is the one this hook is for. Only with none is it an older copy's.
                    // Round 8 F2: the message whose Enter the writer just pressed counts as typed
                    // then, though the pump has not stamped it yet.
                    let entering = rt.entering.as_ref().map(|(c, at)| (c.clone(), f64::from_bits(at.load(Ordering::SeqCst))));
                    let typed_at = |e: &Outgoing| match &entering {
                        _ if e.typed > 0.0 => e.typed,
                        Some((c, at)) if *c == e.client_id && e.delivery == "submitting" => *at,
                        _ => 0.0,
                    };
                    let own = rt.outbox.iter().enumerate()
                        .filter(|(_, e)| {
                            matches!(e.delivery, "submitting" | "delivered")
                                && typed_at(e) > 0.0
                                && typed_at(e) >= launched
                                && !hooked.contains(&e.client_id)
                                && hook::prompt_digest(&e.text) == digest
                        })
                        .min_by(|a, b| typed_at(a.1).total_cmp(&typed_at(b.1)))
                        .map(|(i, _)| i);
                    let stamp = own.map(|i| typed_at(&rt.outbox[i]));
                    // P3-E: a retry queued after such a copy failed (not typed yet) is that copy.
                    let at = own
                        .or_else(|| rt.outbox.iter().rposition(|e| same(e) && unsure(e)))
                        .or_else(|| rt.outbox.iter().rposition(|e| same(e) && e.late_copy()));
                    if let Some(i) = at {
                        let cid = rt.outbox[i].client_id.clone();
                        rt.hooked.insert(cid);
                    }
                    let confirmed = at.map(|i| &mut rt.outbox[i])
                        .map(|e| {
                            if e.typed == 0.0 && let Some(t) = stamp {
                                e.typed = t; // the entered message, confirmed before the pump stamped it
                            }
                            e.delivery = "delivered";
                            e.error = None;
                            e.resubmit = false;
                            e.changed = now;
                            e.client_id.clone()
                        });
                    rt.saw_prompt(digest.to_owned(), now, confirmed.is_none());
                    if let Some(cid) = confirmed {
                        if rt.held.as_deref() == Some(cid.as_str()) {
                            rt.held = None;
                            if let Some(p) = &rt.proc {
                                p.clear_residue();
                            }
                        }
                        self.persist_outbox(&inner, id);
                        self.publish_message(&mut inner, id, &cid);
                    }
                }
                if self.v2() {
                    let rt = self.runtime(&mut inner, id);
                    rt.unclear_from = None;
                    rt.waited_from_idle = false;
                    self.drive(&mut inner, id, sm::Event::Hook { hook: sm::Hook::PromptSubmit, at });
                    return;
                }
                let rt = self.runtime(&mut inner, id);
                // A turn started: once a dialog on show is gone the session is working (not the
                // idle or starting it showed the dialog from).
                rt.unclear_from = None;
                rt.waited_from_idle = false;
                if state_of(&session) == "starting" {
                    rt.start_turn = true;
                    // P1-A: a first message started this turn: the start phase ends now (the
                    // turn's dialogs and notifications reach the phone; the other first messages
                    // wait for Claude to be idle, like any message). Before the first messages
                    // were handed over (typed on the PC) the start phase goes on.
                    if rt.start_pump {
                        self.update(&mut inner, id, vec![("state", json!("working")), ("last_active", json!(now))]);
                    }
                } else if state_of(&session) == "waiting" {
                    // P3-2: a dialog is on show (it may be this turn's): the card stays until the
                    // screen check sees it gone (then `working`, see above), no flicker.
                    self.update(&mut inner, id, vec![("last_active", json!(now))]);
                } else {
                    self.update(&mut inner, id, vec![("state", json!("working")), ("prompt", Value::Null), ("last_active", json!(now))]);
                }
            }
            "Stop" | "StopFailure" => {
                let rt = self.runtime(&mut inner, id);
                // The tree's idle rule needs the turn end's time (only the latest one is kept).
                rt.hook_events.retain(|ev| !matches!(ev["event"].as_str(), Some("Stop") | Some("StopFailure")));
                rt.hook_events.push(row.clone());
                rt.tree_at = 0.0;
                // The turn ended: nothing of the state before a card is gone back to later (a
                // stale `starting` would restart the start phase), and no command keeps it busy.
                rt.cmd_busy = 0.0;
                if state_of(&session) != "starting" {
                    rt.unclear_from = None;
                    rt.unclear_since = 0.0;
                    rt.waited_from_idle = false;
                }
                if let Some(r) = rt.readers.get_mut(&sid) {
                    r.working = Some(false);
                }
                if self.v2() {
                    self.drive(&mut inner, id, sm::Event::Hook { hook: sm::Hook::Stop, at });
                    return;
                }
                if state_of(&session) == "starting" {
                    self.runtime(&mut inner, id).start_turn = false;
                } else {
                    // The turn's end is chat activity too (the list shows Claude's last reply's age).
                    self.update(&mut inner, id, vec![("state", json!("idle")), ("activity", Value::Null), ("prompt", Value::Null),
                                                     ("last_active", json!(self.now()))]);
                }
            }
            "Notification" => {
                if state_of(&session) == "starting" {
                    return;
                }
                if row["notification_type"].as_str() == Some("idle_prompt") {
                    // Claude says it waits for input: a session still marked `working` (a missed
                    // Stop, a picker dismissed on the PC) is idle if the screen agrees (its empty
                    // input box, no spinner, nothing of ours in flight).
                    let in_flight = inner.rt.get(id).is_some_and(|rt| rt.outbox.iter().any(|e| e.delivery == "submitting"));
                    if state_of(&session) == "working" && !in_flight && proc.frame_current() {
                        let pane = proc.capture(SCREEN);
                        if matches!(classify(&pane, None), Screen::Input(t) if input_empty(&t)) && spinner_line(&pane).is_none() {
                            if self.v2() {
                                self.drive(&mut inner, id, sm::Event::Hook { hook: sm::Hook::IdlePrompt { confirmed: true }, at });
                            } else {
                                self.update(&mut inner, id, vec![("state", json!("idle")), ("activity", Value::Null)]);
                            }
                        }
                    }
                    return;
                }
                let pane = proc.capture(40);
                let message = row["message"].as_str().unwrap_or_default();
                // 1.9.0 (black screen): a known dialog on screen is the card. A screen the parser
                // cannot read makes `waiting` only for a permission prompt (an older Claude's
                // untyped notification saying so counts): a `permission` card with the screen's
                // last lines and no options (the phone shows them with quick keys). Anything else
                // invents no state (it was an `unknown` card; the phone opened the raw terminal).
                let dialog = parse_dialog(Some(&pane), false).filter(|(p, _)| p.kind != "unknown");
                let mut prompt = match dialog {
                    Some((p, ident)) => Self::prompt_value(&p, &ident),
                    None => {
                        let permission = match row["notification_type"].as_str() {
                            Some(kind) => kind == "permission_prompt",
                            None => message.to_lowercase().contains("permission"),
                        };
                        if !permission {
                            return;
                        }
                        json!({"kind": "permission", "title": message, "lines": screen_lines(&pane), "options": []})
                    }
                };
                if prompt["title"].as_str().is_none_or(str::is_empty) && !message.is_empty() {
                    prompt["title"] = json!(message);
                }
                if self.v2() {
                    let card = Self::card(prompt);
                    self.drive(&mut inner, id, sm::Event::Hook { hook: sm::Hook::Permission { card: Some(card) }, at });
                    return;
                }
                self.update(&mut inner, id, vec![("state", json!("waiting")), ("prompt", prompt)]);
            }
            "SubagentStart" | "SubagentStop" => {
                let rt = self.runtime(&mut inner, id);
                rt.hook_events.push(row.clone());
                rt.tree_at = 0.0;
            }
            _ => {}
        }
    }

    /// /clear, /resume or continued-in: the old sid becomes history; follow the new transcript.
    fn switch_sid(&self, inner: &mut Inner, id: &str, new_sid: &str, transcript: Option<&str>) {
        let Some(session) = inner.reg.get(id) else { return };
        let old = session["sid"].as_str().unwrap_or_default().to_owned();
        let mut sids: Vec<Value> = session["sids"].as_array().cloned().unwrap_or_default().into_iter()
            .filter(|s| s.as_str() != Some(new_sid)).collect();
        if !sids.iter().any(|s| s.as_str() == Some(old.as_str())) {
            sids.push(json!(old));
        }
        let projects = self.conf.projects_for(&session);
        let path = transcript.map(PathBuf::from).unwrap_or_else(|| {
            find_transcript(&projects, new_sid).unwrap_or_else(|| {
                projects.join(cwd_slug(session["cwd"].as_str().unwrap_or_default())).join(format!("{new_sid}.jsonl"))
            })
        });
        // Messages still waiting for their echo now look for it in the new transcript, after what
        // it already holds (a resumed transcript's old history is never taken for them). If it
        // can't be read now the floor is unknown: they no longer pair.
        // Counts only (never shown): no `[[send:]]` copies here.
        let mut counter = TranscriptReader::new(path.clone(), id.to_owned(), None, Some(self.conf.home.clone()));
        counter.guard = Some(projects);
        counter.poll();
        let floor = counter.ok.then(|| counter.messages().len());
        let rt = self.runtime(inner, id);
        rt.readers.remove(new_sid);
        rt.view.remove(new_sid);
        let mut moved = false;
        for e in rt.outbox.iter_mut().filter(|e| e.pairable() && e.floor_sid.as_deref() != Some(new_sid)) {
            (e.floor_sid, e.floor) = match floor {
                Some(n) => (Some(new_sid.to_owned()), n),
                None => (None, 0),
            };
            moved = true;
        }
        if moved {
            self.persist_outbox(inner, id);
        }
        self.update(inner, id, vec![("sid", json!(new_sid)), ("sids", Value::Array(sids)), ("transcript", json!(path.to_string_lossy()))]);
    }

    fn poll_transcript(&self, id: &str, epoch: u64) {
        let mut inner = self.inner();
        if !Self::still(&inner, id, epoch) {
            return;
        }
        let Some(session) = inner.reg.get(id) else { return };
        let sid = session["sid"].as_str().unwrap_or_default().to_owned();
        let old: Vec<String> = session["sids"].as_array().into_iter().flatten().filter_map(|s| s.as_str().map(str::to_owned)).collect();
        if !self.runtime(&mut inner, id).counts.contains_key(&sid) {
            for o in &old {
                if !self.runtime(&mut inner, id).counts.contains_key(o) {
                    self.ensure_reader(&mut inner, &session, o);
                    let rt = self.runtime(&mut inner, id);
                    let reader = rt.readers.get_mut(o).expect("reader");
                    reader.poll();
                    let (n, count) = (reader.events.len(), reader.messages().len());
                    rt.ev_idx.insert(o.clone(), n);
                    rt.counts.insert(o.clone(), count);
                }
            }
        }
        self.ensure_reader(&mut inner, &session, &sid);
        let now = self.now();
        let rt = self.runtime(&mut inner, id);
        Self::prune_outbox(rt, now);
        let reader = rt.readers.get_mut(&sid).expect("reader");
        let changed = reader.poll();
        let whole = reader.whole();
        let count = reader.messages().len();
        let title = reader.title();
        let from = rt.ev_idx.get(&sid).copied().unwrap_or(0);
        let events: Vec<Event> = reader.events.get(from..).map(<[Event]>::to_vec).unwrap_or_default();
        rt.ev_idx.insert(sid.clone(), reader.events.len());
        rt.counts.insert(sid.clone(), count);
        rt.whole_read = whole.then(|| (sid.clone(), now));
        let offset: usize = old.iter().map(|o| rt.counts.get(o).copied().unwrap_or(0)).sum();
        if !changed.is_empty() {
            rt.tree_at = 0.0;
        }
        let mut wired: Vec<Value> = changed.iter().map(|m| Self::wire(m, offset)).collect();
        let keyed: Vec<(&str, usize, &Value)> = changed.iter().zip(wired.iter()).map(|(m, w)| (sid.as_str(), m.seq as usize, w)).collect();
        let paired = Self::match_outbox(&mut rt.outbox, &keyed);
        for w in wired.iter().filter(|w| w["role"] == "user") {
            rt.saw_prompt(hook::prompt_digest(w["text"].as_str().unwrap_or("")), now, false);
        }
        for message in wired.iter_mut() {
            Self::annotate(&rt.outbox, message);
        }
        // The withheld draft is settled once the transcript shows that very message (submitted
        // after all, e.g. Enter pressed in the PC window); an unrelated user message is not enough.
        if let Some(held) = rt.held.clone()
            && rt.outgoing(&held).is_none_or(|e| e.matched.is_some())
        {
            rt.held = None;
            if let Some(proc) = &rt.proc {
                proc.clear_residue();
            }
        }
        if paired {
            self.persist_outbox(&inner, id);
        }
        for message in wired {
            self.bus.publish("message", json!({"session_id": id, "message": message}));
        }
        let mut fields: Vec<(&str, Value)> = Vec::new();
        if let Some(title) = title
            && session["title_custom"].as_bool() != Some(true)
            && session["title"].as_str() != Some(title.as_str())
        {
            fields.push(("title", json!(title)));
        }
        if self.v2() {
            if !fields.is_empty() {
                self.update(&mut inner, id, fields);
            }
            for event in events {
                let (rec, ts) = match event {
                    Event::User { ts, .. } => (sm::Rec::UserPrompt, ts),
                    Event::TurnEnd { ts, .. } => (sm::Rec::TurnEnd, ts),
                    Event::Interrupted { ts, .. } => (sm::Rec::Interrupted, ts),
                    Event::ContinuedIn { sid: next, .. } => {
                        if valid_session_id(&next) {
                            self.switch_sid(&mut inner, id, &next, None);
                        }
                        continue;
                    }
                    _ => continue,
                };
                let at = (ts > 0.0).then_some(ts);
                if rec == sm::Rec::UserPrompt {
                    let rt = self.runtime(&mut inner, id);
                    rt.unclear_from = None;
                    rt.waited_from_idle = false;
                }
                self.drive(&mut inner, id, sm::Event::Transcript { rec, at });
            }
            return;
        }
        let mut state = state_of(&session).to_owned();
        // While starting, only rows written after the first messages were handed over are turns
        // of this launch (a resumed session's history is read before that, see `step`).
        let handed = self.runtime(&mut inner, id).start_pump;
        for event in events {
            match event {
                Event::User { .. } if state == "idle" => state = "working".into(),
                // P3-C: a first message's turn started (its hook may come later or never): the
                // start phase ends (`working`; nothing else is typed into that turn).
                Event::User { .. } if state == "starting" && handed => {
                    self.runtime(&mut inner, id).start_turn = true;
                    state = "working".into();
                }
                // A turn started while a dialog is on show: once it is gone, working.
                Event::User { .. } if state == "waiting" => {
                    let rt = self.runtime(&mut inner, id);
                    rt.unclear_from = None;
                    rt.waited_from_idle = false;
                }
                Event::TurnEnd { .. } | Event::Interrupted { .. } if state == "working" || state == "waiting" => {
                    state = "idle".into()
                }
                // A first message's turn ended (a missed Stop hook): the next one may go in.
                Event::TurnEnd { .. } | Event::Interrupted { .. } if state == "starting" && handed => {
                    self.runtime(&mut inner, id).start_turn = false;
                }
                Event::ContinuedIn { sid: next, .. } if valid_session_id(&next) => {
                    self.switch_sid(&mut inner, id, &next, None);
                }
                _ => {}
            }
        }
        if state != state_of(&session) {
            if state == "idle" {
                fields.extend([("activity", Value::Null), ("prompt", Value::Null)]);
            }
            fields.push(("state", json!(state)));
        }
        if !fields.is_empty() {
            self.update(&mut inner, id, fields);
        }
    }

    /// The 1 s screen check while working or waiting (or idle and watched): a known dialog on
    /// screen -> `waiting` with it; Claude's input box seen for two checks in a row (one messy
    /// frame is not enough) -> the dialog is gone (`working`, or `idle` for a picker opened from
    /// idle). An unclear frame changes nothing. The input box seen empty settles a withheld draft
    /// (nothing is left on the input line).
    fn capture(&self, id: &str, epoch: u64, proc: &PtyProc, state: &str) {
        if !proc.frame_current() {
            return; // drawn at another size: not read
        }
        let pane = proc.capture(SCREEN);
        let screen = classify(&pane, None);
        let mut inner = self.inner();
        if !Self::still(&inner, id, epoch) {
            return;
        }
        if self.v2() {
            let event = match &screen {
                Screen::Dialog(p, ident) => sm::Event::ScreenDialog(Card::new(p.kind.clone(), Self::prompt_value(p, ident))),
                Screen::Input(text) => {
                    let rt = self.runtime(&mut inner, id);
                    if input_empty(text) && rt.held.is_some() {
                        rt.held = None;
                        proc.clear_residue();
                        (self.log)(&format!("cbox {}: the input box is empty; the unsent text is gone", pty_name(id)));
                    }
                    if input_empty(text) {
                        rt.draft = false;
                    }
                    let composer = input_empty(text) || text.trim() == "!";
                    sm::Event::ScreenInput { empty: composer, spinner: spinner_line(&pane).is_some() }
                }
                Screen::Unclear => sm::Event::ScreenUnclear,
            };
            self.drive(&mut inner, id, event);
            if inner.reg.get(id).is_some_and(|s| state_of(&s) == "working") {
                // The spinner line when the screen shows one, else the live log's line.
                let spinner = spinner_line(&pane);
                let now = self.now();
                let rt = self.runtime(&mut inner, id);
                if spinner.is_some() {
                    rt.spinner_at = now;
                }
                let activity = spinner.or_else(|| rt.live_activity.clone());
                self.update(&mut inner, id, vec![("activity", json!(activity))]);
            }
            if inner.rt.get(id).is_some_and(|rt| rt.held.is_none()) {
                self.kick(&mut inner, id);
            }
            return;
        }
        let mut fields: Vec<(&str, Value)> = Vec::new();
        let mut next = state.to_owned();
        match &screen {
            Screen::Dialog(p, ident) => {
                let rt = self.runtime(&mut inner, id);
                if state != "waiting" {
                    // Only a picker (menu) seen while idle came from typed input (a slash
                    // command); a tool permission means Claude is working.
                    rt.waited_from_idle = state == "idle" && p.kind == "menu";
                    rt.unclear_from = None;
                }
                next = "waiting".into();
                fields.extend([("state", json!("waiting")), ("prompt", Self::prompt_value(p, ident))]);
            }
            Screen::Input(text) => {
                let now = self.now();
                let rt = self.runtime(&mut inner, id);
                if input_empty(text) && rt.held.is_some() {
                    rt.held = None;
                    proc.clear_residue();
                    (self.log)(&format!("cbox {}: the input box is empty; the unsent text is gone", pty_name(id)));
                }
                if input_empty(text) {
                    rt.draft = false; // the draft typed on the PC is gone (sent or cleared)
                }
                if state == "working" && rt.cmd_busy > 0.0 {
                    // A command without hooks ends when Claude's idle composer is back (empty,
                    // or the bare bash-mode `!`), no spinner, on two checks in a row.
                    let composer = (input_empty(text) || text.trim() == "!") && spinner_line(&pane).is_none();
                    rt.cmd_idle = if composer && now - rt.cmd_busy >= 1.0 { rt.cmd_idle.saturating_add(1) } else { 0 };
                    if rt.cmd_idle >= 2 {
                        rt.cmd_busy = 0.0;
                        rt.cmd_idle = 0;
                        next = "idle".into();
                        fields.extend([("state", json!("idle")), ("activity", Value::Null)]);
                    }
                }
                if state == "waiting" {
                    rt.prompt_miss = rt.prompt_miss.saturating_add(1);
                    if rt.prompt_miss >= 2 {
                        next = match rt.unclear_from.take() {
                            Some(before) => before,
                            None if std::mem::take(&mut rt.waited_from_idle) => "idle".into(),
                            None => "working".into(),
                        };
                        rt.unclear_since = 0.0;
                        fields.extend([("state", json!(next.clone())), ("prompt", Value::Null)]);
                    }
                }
            }
            Screen::Unclear => {}
        }
        if next == "working" {
            fields.push(("activity", json!(spinner_line(&pane))));
        }
        if !fields.is_empty() {
            self.update(&mut inner, id, fields);
        }
        if inner.rt.get(id).is_some_and(|rt| rt.held.is_none()) {
            self.kick(&mut inner, id);
        }
    }

    /// What the tree builder needs for a session, and the tree generation it is for.
    fn tree_inputs(&self, inner: &mut Inner, id: &str) -> Option<(TreeInputs, u64)> {
        let session = inner.reg.get(id)?;
        let mut sids: Vec<String> = session["sids"].as_array().into_iter().flatten().filter_map(|s| s.as_str().map(str::to_owned)).collect();
        sids.push(session["sid"].as_str().unwrap_or_default().to_owned());
        let transcripts: Vec<PathBuf> = sids.iter().map(|s| self.transcript_path(&session, Some(s))).collect();
        let current = self.transcript_path(&session, None);
        let rt = self.runtime(inner, id);
        let inputs = TreeInputs {
            session_dir: current.parent().map(Path::to_path_buf).unwrap_or_default(),
            transcripts,
            sids,
            hook_events: rt.hook_events.clone(),
            live: is_live(&session),
            idle: session["state"].as_str() == Some("idle"),
            guard: Some(self.conf.projects_for(&session)),
            ..TreeInputs::default()
        };
        Some((inputs, rt.tree_gen))
    }

    /// Rebuild the tree (outside the lock) and publish it if it changed. A build that started
    /// before a stop or launch is dropped: that one publishes its own.
    pub fn refresh_tree(&self, id: &str, force: bool) {
        let now = self.now();
        let Some((inputs, generation)) = ({
            let mut inner = self.inner();
            let found = self.tree_inputs(&mut inner, id);
            if found.is_some() {
                self.runtime(&mut inner, id).tree_at = now;
            }
            found
        }) else {
            return;
        };
        let nodes: Vec<Value> = build_tree(&inputs, now).into_iter().filter_map(|n| serde_json::to_value(n).ok()).collect();
        self.publish_tree(id, generation, nodes, force, now);
    }

    /// Store and publish a tree built for tree generation `generation` (dropped if stale).
    fn publish_tree(&self, id: &str, generation: u64, nodes: Vec<Value>, force: bool, now: f64) {
        let key = serde_json::to_string(&nodes).unwrap_or_default();
        let mut inner = self.inner();
        let rt = self.runtime(&mut inner, id);
        if rt.tree_gen != generation || (key == rt.tree_key && !force) {
            return;
        }
        let changed = key != rt.tree_key;
        rt.tree = nodes.clone();
        rt.tree_key = key;
        if changed {
            self.bus.publish("tree", json!({"session_id": id, "nodes": nodes, "now": now}));
        }
        let running = nodes.iter().filter(|n| n["state"] == "running").count().max(rt.live_agents);
        if inner.reg.get(id).is_some_and(|s| s["agents_running"].as_u64() != Some(running as u64)) {
            self.update(&mut inner, id, vec![("agents_running", json!(running))]);
        }
    }

    /// pc-agent shutdown: kill every Claude session's process tree (they come back stopped). Chats
    /// hosted in the user's WezTerm mux are left running: the next start re-adopts them.
    pub fn shutdown(&self) {
        self.warm_off();
        let targets: Vec<(String, u64)> = {
            let inner = self.inner();
            inner.reg.sessions().iter().filter(|s| is_active(s)).filter_map(|s| s["id"].as_str().map(str::to_owned))
                .filter(|id| self.host.pane_of(&pty_name(id)).is_none())
                .map(|id| {
                    let epoch = Self::epoch_of(&inner, &id);
                    (id, epoch)
                })
                .collect()
        };
        for (id, epoch) in targets {
            let _ = self.stop(&id, epoch, None, false);
        }
    }

    #[cfg(test)]
    fn set_clock(&self, clock: Box<dyn Fn() -> f64 + Send + Sync>) {
        *self.clock.write().unwrap() = clock;
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::sync::atomic::{AtomicU64, Ordering};

    /// Engine v2 scenarios against the lossy fake Claude (claude_v2.py).
    #[cfg(unix)]
    mod engine_scen {
        include!("engine_scen.rs");
    }

    /// 1.9.0 review fixes: never typed twice, never into a draft.
    #[cfg(unix)]
    mod fx_engine {
        include!("fx_engine_tests.rs");
    }

    /// 1.9.0 review fixes, round 2.
    #[cfg(unix)]
    mod fx_engine2 {
        include!("fx_engine2_tests.rs");
    }

    /// The warm spare Claude (prewarm.rs).
    #[cfg(unix)]
    mod prewarm_tests {
        include!("prewarm_tests.rs");
    }

    /// Mux hosting (WP-C) against a fake mux.
    mod mux_tests {
        include!("mux_tests.rs");
    }

    #[test]
    fn pure_helpers() {
        let pane = "● done\n\n✻ Cogitating… (12s · ↓ 3.4k tokens · esc to interrupt)\n────\n> \n";
        assert_eq!(spinner_line(pane).as_deref(), Some("✻ Cogitating… (12s · ↓ 3.4k tokens)"));
        assert_eq!(spinner_line("✻ Vibing… (running Stop hooks… 0/3 · 2s · ↓ 3 tokens)").as_deref(),
                   Some("✻ Vibing… (running Stop hooks… 0/3 · 2s · ↓ 3 tokens)"));
        assert_eq!(spinner_line("> hello\n│ > Typing… nope"), None);
        assert_eq!(spinner_line("plain text"), None);
        let trust = " Do you trust the files in this folder?\n ❯ 1. Yes, I trust this folder\n   2. No, exit";
        assert_eq!(trust_keys(trust), Some(&b"\r"[..]));
        assert_eq!(trust_keys(&trust.replace('❯', " ")), Some(&b"\x1b[B"[..]));
        assert_eq!(trust_keys("nothing"), None);
        assert!(logged_out("Select login method:\n 1. Claude account"));
        assert!(!logged_out("Claude Max ready"));
        assert!(ready_screen("  ⏵⏵ bypass permissions on (shift+tab to cycle)"));
        assert!(!ready_screen("Yes, I trust this folder ... bypass permissions"));
        assert_eq!(cwd_slug(r"C:\Users\user"), "C--Users-user");
        let id = new_uuid();
        assert!(valid_session_id(&id), "{id}");
        assert_ne!(id, new_uuid());
        assert_eq!(pty_name(&id).len(), 11);
    }

    /// Round-3 P1: the option is found by its id in the screen the writer captures, and its keys
    /// are absolute: the digit for a numbered option, else moves from where the cursor is on that
    /// screen (not on the one the card was built from).
    #[test]
    fn option_keys_come_from_the_screen_at_write_time() {
        let panes = Path::new(env!("CARGO_MANIFEST_DIR")).join("tests/fixtures/cbox/panes");
        let read = |n: &str| std::fs::read_to_string(panes.join(n)).unwrap();
        let (trust, moved) = (read("trust_dialog.txt"), read("trust_dialog_moved.txt"));
        let (_, ident) = dialog_on(&trust).unwrap();
        assert_eq!(dialog_on(&moved).unwrap().1, ident, "the cursor is not part of the identity");
        let down = key_bytes("Down").unwrap().to_vec();
        let enter = key_bytes("Enter").unwrap().to_vec();
        // "Yes, I trust" is p1. Cursor on "No, exit": Down, Enter. Cursor already on it: Enter only.
        let (keys, label) = option_keys(&trust, &ident, "p1").unwrap();
        assert_eq!(keys.iter().map(|k| k.0.clone()).collect::<Vec<_>>(), vec![down, enter.clone()]);
        assert_eq!(label, "Yes, I trust this folder");
        let (keys, _) = option_keys(&moved, &ident, "p1").unwrap();
        assert_eq!(keys.iter().map(|k| k.0.clone()).collect::<Vec<_>>(), vec![enter]);
        assert_eq!(option_keys(&moved, "other dialog", "p1").unwrap_err(), STALE);
        assert_eq!(option_keys(&moved, &ident, "p7").unwrap_err(), STALE);
        // Numbered: the digit alone, wherever the cursor is.
        let bash = read("permission_bash.txt");
        let (_, id2) = dialog_on(&bash).unwrap();
        let (keys, label) = option_keys(&bash, &id2, "4").unwrap();
        assert_eq!((keys.len(), keys[0].0.as_slice(), label.as_str()), (1, b"4".as_slice(), "No"));
    }

    /// Claude's model list (2.1.355): a digit or Enter would save the pick as the default of every
    /// new session, so a pick is moves and `s`; "More models" opens with Enter, and past it the
    /// moves count its row.
    #[test]
    fn a_model_is_picked_for_this_chat_only() {
        let scen = Path::new(env!("CARGO_MANIFEST_DIR")).join("tests/fixtures/cbox/scen");
        let read = |n: &str| std::fs::read_to_string(scen.join(n)).unwrap();
        let named = |pane: &str, id: &str| -> (Vec<String>, String) {
            let (_, ident) = dialog_on(pane).unwrap();
            let (parts, label) = option_keys(pane, &ident, id).unwrap();
            let name = |b: &[u8]| ["Up", "Down", "Enter"].into_iter().find(|n| key_bytes(n).unwrap() == b)
                .map_or_else(|| String::from_utf8_lossy(b).into_owned(), str::to_owned);
            (parts.iter().map(|(b, _)| name(b)).collect(), label)
        };
        let (closed, open) = (read("model_picker_355.txt"), read("model_picker_355_more.txt"));
        // The cursor is on 6 (Opus 5.5, the chat's model).
        assert_eq!(named(&closed, "4").0, ["Up", "Up", "s"]);
        assert_eq!(named(&closed, "6").0, ["s"]);
        assert_eq!(named(&closed, "p6"), (vec!["Down".into(), "Enter".into()], "▸ More models".into()));
        // Opened: the cursor is on the "More models" row, between 5 and 6.
        let (keys, label) = named(&open, "6");
        assert_eq!(keys, ["Down", "s"]);
        assert!(label.starts_with("Opus 5.5"), "{label}");
        assert_eq!(named(&open, "2").0, ["Up", "Up", "Up", "Up", "s"]);
    }

    #[test]
    fn revisions_follow_the_clock_and_always_grow() {
        let a = next_revision(0, 1_800_000_000.0);
        assert_eq!(a, 100_000_000_000);
        assert_eq!(next_revision(a, 1_800_000_000.0), a + 1, "strictly larger within a millisecond");
        // An earlier run that bumped far ahead of its clock is still behind a later run's seed
        // once more milliseconds passed than it bumped.
        assert!(next_revision(0, 1_800_000_001.0) > a + 500);
    }

    #[test]
    fn find_transcript_ignores_folder_case() {
        let dir = tempfile::tempdir().unwrap();
        let sub = dir.path().join("C--Users-user");
        std::fs::create_dir_all(&sub).unwrap();
        std::fs::write(sub.join("abc.jsonl"), "").unwrap();
        assert_eq!(find_transcript(dir.path(), "abc"), Some(sub.join("abc.jsonl")));
        assert_eq!(find_transcript(dir.path(), "zzz"), None);
    }

    #[test]
    fn registry_round_trip_reconcile_prune_and_corrupt() {
        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().join("sessions.json");
        let mut reg = Registry::new(path.clone());
        reg.put(new_session("C:\\u", None, None, 1.0, "aaaaaaaa-0000-4000-8000-000000000001"));
        let mut b = new_session("C:\\u", Some("haiku"), None, 2.0, "bbbbbbbb-0000-4000-8000-000000000002");
        b["state"] = json!("stopped");
        reg.put(b);
        let mut c = new_session("C:\\u", None, None, 3.0, "cccccccc-0000-4000-8000-000000000003");
        c["state"] = json!("archived");
        c["archived_at"] = json!(3.0);
        reg.put(c);
        reg.save().unwrap();
        let mut again = Registry::new(path.clone());
        again.load().unwrap();
        assert_eq!(again.sessions().len(), 3);
        assert_eq!(again.sessions()[1]["model"], "haiku");
        let live: HashSet<String> = ["cb-bbbbbbbb".to_owned()].into();
        let changed = again.reconcile(&live, 10.0);
        assert_eq!(changed.len(), 2);
        assert_eq!(again.get("aaaaaaaa-0000-4000-8000-000000000001").unwrap()["state"], "stopped");
        assert_eq!(again.get("bbbbbbbb-0000-4000-8000-000000000002").unwrap()["state"], "idle");
        assert_eq!(again.prune(3.0 + ARCHIVE_KEEP + 1.0), vec!["cccccccc-0000-4000-8000-000000000003".to_owned()]);
        std::fs::write(&path, b"{oops").unwrap();
        again.load().unwrap();
        assert!(again.sessions().is_empty());
        assert!(!path.exists(), "corrupt file set aside");
        assert!(normalize(json!({"id": ""})).is_none());
        assert!(normalize(json!({"id": "..\\..\\x"})).is_none());
        assert!(normalize(json!({"id": "C:/Windows"})).is_none());
        assert_eq!(normalize(json!({"id": "x", "state": "weird"})).unwrap()["state"], "stopped");
    }

    #[test]
    fn event_bus_cursor_and_reset() {
        let bus = EventBus::new(3);
        assert_eq!(bus.since(None).0, Some(vec![]));
        let start = bus.cursor();
        for i in 0..2 {
            bus.publish("session", json!({"i": i}));
        }
        assert_eq!(bus.since(Some(&start)).0.unwrap().len(), 2);
        for i in 2..6 {
            bus.publish("session", json!({"i": i}));
        }
        assert!(bus.since(Some(&start)).0.is_none(), "fell out of the ring");
        assert!(bus.since(Some("other-1")).0.is_none());
        assert!(bus.since(Some(&format!("{}-99", bus.boot))).0.is_none());
        assert_eq!(bus.since(Some(&bus.cursor())).0.unwrap().len(), 0);
    }

    // ------------------------------------------------------------ manager with a fake claude

    const SID_LEN: usize = 36;

    /// A "claude" for the tests: `start` (shell) runs first, then tests/fixtures/cbox/fake/claude.py
    /// takes over: as lossy as the real one where typing is concerned (Claude's input box drawn
    /// with the text typed into it before the Enter, dialogs drawn on command from `dir`). A
    /// `start` that draws a first screen itself sets NODRAW=1.
    #[cfg(unix)]
    fn claude_script(dir: &Path, start: &str) -> String {
        let fake = Path::new(env!("CARGO_MANIFEST_DIR")).join("tests/fixtures/cbox/fake/claude.py");
        format!("#!/bin/sh\n{start}\nCBOX_SETTINGS=\"$4\" exec python3 '{}' {} '{}' ${{NODRAW:+dialog}}\n", fake.display(),
                super::super::pty::DEFAULT_COLS, dir.display())
    }

    /// A shell "claude": draws the ready screen with its input box and takes typed lines into
    /// its transcript area; no hooks (tests write them).
    #[cfg(unix)]
    fn fake_claude(dir: &Path) -> PathBuf {
        let path = dir.join("fake-claude");
        std::fs::write(&path, claude_script(dir, "")).unwrap();
        use std::os::unix::fs::PermissionsExt;
        std::fs::set_permissions(&path, std::fs::Permissions::from_mode(0o755)).unwrap();
        path
    }
    #[cfg(windows)]
    fn fake_claude(dir: &Path) -> PathBuf {
        let path = dir.join("fake-claude.cmd");
        std::fs::write(&path, "@echo off\r\necho Claude ready\r\ncmd /q /k\r\n").unwrap();
        path
    }

    struct Fixture {
        _dir: tempfile::TempDir,
        root: PathBuf,
        projects: PathBuf,
        home: PathBuf,
        manager: Arc<Manager>,
        windows: Arc<Mutex<Vec<String>>>,
        clock: Arc<AtomicU64>,
    }

    fn fixture() -> Fixture {
        fixture_with(fake_claude)
    }

    fn fixture_with(fake: impl FnOnce(&Path) -> PathBuf) -> Fixture {
        fixture_tuned(fake, |_| {})
    }

    fn fixture_tuned(fake: impl FnOnce(&Path) -> PathBuf, tune: impl FnOnce(&mut CboxConf)) -> Fixture {
        let dir = tempfile::tempdir().unwrap();
        let root = dir.path().join("cbox");
        let home = dir.path().join("home");
        let config = dir.path().join("claude-2");
        let projects = config.join("projects").join("c--home");
        std::fs::create_dir_all(&home).unwrap();
        std::fs::create_dir_all(&projects).unwrap();
        std::fs::create_dir_all(home.join("drop")).unwrap();
        std::fs::write(home.join("drop").join("pic.png"), b"x").unwrap();
        let mut conf = CboxConf::new(root.clone(), home.clone(), fake(dir.path()), config, PathBuf::from("pc-agent.exe"));
        conf.attach_dir = Some(home.join("drop"));
        conf.max_live = 2;
        conf.paste_delay = 0.0;
        conf.paste_enter_delay = Duration::from_millis(10);
        conf.close_timeout = Duration::from_millis(300);
        // `CBOX_TEST_ENGINE=v1 cargo test` runs the session tests against the v1 rollback path.
        conf.engine = Engine::parse(std::env::var("CBOX_TEST_ENGINE").ok().as_deref()).unwrap();
        tune(&mut conf);
        let windows = Arc::new(Mutex::new(Vec::new()));
        let seen = windows.clone();
        let opener: WindowOpener = Arc::new(move |id, _| {
            seen.lock().unwrap().push(id.to_owned());
            Ok(())
        });
        let manager = Manager::new(conf, PtyHost::new(), opener, Arc::new(|_| {}));
        let clock = Arc::new(AtomicU64::new(1000));
        let c = clock.clone();
        manager.set_clock(Box::new(move || c.load(Ordering::SeqCst) as f64));
        Fixture { _dir: dir, root, projects, home, manager, windows, clock }
    }

    impl Fixture {
        fn advance(&self, secs: u64) {
            self.clock.fetch_add(secs, Ordering::SeqCst);
        }
        /// A hook row as the current launch's hook process writes it (with its launch id).
        fn hook(&self, id: &str, mut row: Value) {
            if row.get("launch").is_none() {
                row["launch"] = json!(self.manager.inner().rt.get(id).map(|rt| rt.launch.clone()).unwrap_or_default());
            }
            hook::append(&self.root, id, &row).unwrap();
        }
        fn state(&self, id: &str) -> String {
            self.manager.get(id).unwrap()["state"].as_str().unwrap().to_owned()
        }
        fn screen(&self, id: &str) -> String {
            self.manager.host.get(&pty_name(id)).map(|p| p.capture(50)).unwrap_or_default()
        }
        fn wait_state(&self, id: &str, state: &str) -> bool {
            (0..400).any(|_| {
                std::thread::sleep(Duration::from_millis(25));
                self.state(id) == state
            })
        }
        /// Monitor ticks until the session is in `state` (the pump runs on its own thread).
        fn tick_until(&self, id: &str, state: &str) -> bool {
            (0..400).any(|_| {
                self.manager.tick();
                std::thread::sleep(Duration::from_millis(25));
                self.state(id) == state
            })
        }
        /// Delivery of the message `client_id` as the phone would see it now.
        fn delivery(&self, id: &str, client_id: &str) -> String {
            let all = self.manager.all_messages(id).unwrap();
            let m = all.iter().find(|m| m["client_id"] == client_id).cloned().unwrap_or_default();
            m["delivery"].as_str().unwrap_or("").to_owned()
        }
        /// Waits for a wire delivery state. "delivered" needs Claude's confirmation (its hooks
        /// are read by the monitor tick), so that wait ticks too.
        fn wait_delivery(&self, id: &str, client_id: &str, delivery: &str) -> bool {
            (0..400).any(|_| {
                std::thread::sleep(Duration::from_millis(25));
                if delivery == "delivered" {
                    self.manager.tick();
                }
                self.delivery(id, client_id) == delivery
            })
        }
        fn wait_screen(&self, id: &str, needle: &str) -> bool {
            (0..200).any(|_| {
                std::thread::sleep(Duration::from_millis(25));
                self.screen(id).contains(needle)
            })
        }
    }

    #[test]
    fn argv_appends_the_rendered_session_guide() {
        let py = Arc::new(Mutex::new(PathBuf::new()));
        let p = py.clone();
        let f = fixture_tuned(fake_claude, move |c| {
            c.guide = true;
            let exe = c.root.parent().unwrap().join("python.exe");
            std::fs::write(&exe, b"").unwrap();
            c.python = Some(exe.clone());
            *p.lock().unwrap() = exe;
        });
        let m = &f.manager;
        let py = py.lock().unwrap().clone();
        let id = "0123456789abcdef";
        let session = json!({"id": id, "sid": "11111111-2222-4333-8444-555555555555", "model": "opus"});
        let argv = m.argv(&session, false);
        let at = argv.iter().position(|a| a == "--append-system-prompt-file").expect("guide flag");
        let guide = f.root.join(id).join(super::super::guide::GUIDE_NAME);
        assert_eq!(argv[at + 1], guide.to_string_lossy());
        let text = std::fs::read_to_string(&guide).unwrap();
        let helper = m.conf.data_dir.join(super::super::guide::HELPER_NAME);
        assert!(text.contains(&super::super::guide::video_cmd(&py, &helper)), "{text}");
        assert!(!text.contains("{{"));
        assert_eq!(std::fs::read_to_string(&helper).unwrap(), super::super::guide::HELPER);
        // Resume renders it again (same file, same flag).
        assert!(m.argv(&session, true).contains(&guide.to_string_lossy().into_owned()));
        m.host.kill_all();
    }

    #[test]
    fn argv_guide_degrades_and_never_blocks() {
        let f = fixture_tuned(fake_claude, |c| {
            c.guide = true;
            c.python = Some(c.root.join("missing-python.exe"));
        });
        let m = &f.manager;
        let session = json!({"id": "aaaaaaaaaaaaaaaa", "sid": "s"});
        let argv = m.argv(&session, false);
        let at = argv.iter().position(|a| a == "--append-system-prompt-file").unwrap();
        let text = std::fs::read_to_string(&argv[at + 1]).unwrap();
        assert!(text.ends_with(super::super::guide::NO_VIDEO), "no python: video not set up");
        // The session dir can't be made (a file is in the way): no flag, argv still complete.
        std::fs::create_dir_all(&f.root).unwrap();
        std::fs::write(f.root.join("bbbbbbbbbbbbbbbb"), b"").unwrap();
        let argv = m.argv(&json!({"id": "bbbbbbbbbbbbbbbb", "sid": "s"}), false);
        assert!(!argv.iter().any(|a| a == "--append-system-prompt-file"));
        assert_eq!(argv[1..5], ["--session-id".to_owned(), "s".into(), "--settings".into(), argv[4].clone()]);
        m.host.kill_all();
    }

    #[test]
    fn argv_default_has_only_the_tiny_note() {
        let f = fixture_tuned(fake_claude, |_| {});
        assert!(f.manager.conf.note && !f.manager.conf.guide, "defaults: note on, guide off");
        let argv = f.manager.argv(&json!({"id": "dddddddddddddddd", "sid": "s"}), false);
        let prompts: Vec<usize> = argv.iter().enumerate().filter(|(_, a)| a.contains("system-prompt")).map(|(i, _)| i).collect();
        assert_eq!(prompts.len(), 1, "{argv:?}");
        assert_eq!(argv[prompts[0]], "--append-system-prompt", "append only, never --system-prompt");
        let note = &argv[prompts[0] + 1];
        assert_eq!(note, super::super::guide::NOTE);
        let lower = note.to_lowercase();
        assert!(!note.contains('"'), "{note}");
        assert!(note.contains("[[send:") && note.lines().count() <= 5);
        assert!(!argv.iter().any(|a| a == "--model" || a == "--effort"), "a Default chat passes no model/effort");
        // The full guide replaces the note (one appended prompt, never both).
        let f = fixture_tuned(fake_claude, |c| c.guide = true);
        let argv = f.manager.argv(&json!({"id": "eeeeeeeeeeeeeeee", "sid": "s"}), false);
        assert_eq!(argv.iter().filter(|a| a.contains("system-prompt")).count(), 1, "{argv:?}");
        assert!(argv.iter().any(|a| a == "--append-system-prompt-file"));
        f.manager.host.kill_all();
    }

    #[test]
    fn argv_without_guide_when_off() {
        // The default: no app-added system prompt of any kind, like a plain `claude`.
        let f = fixture_tuned(fake_claude, |c| c.note = false);
        assert!(!f.manager.conf.guide, "the guide is opt-in");
        let argv = f.manager.argv(&json!({"id": "cccccccccccccccc", "sid": "s"}), false);
        assert!(!argv.iter().any(|a| a.contains("system-prompt")), "{argv:?}");
        assert_eq!(argv[1..], ["--session-id".to_owned(), "s".into(), "--settings".into(), argv[4].clone()]);
        assert!(!f.root.join("cccccccccccccccc").join("guide.md").exists());
    }

    #[test]
    fn create_validates_and_limits() {
        let f = fixture();
        let m = &f.manager;
        let home = f.home.to_string_lossy().into_owned();
        assert_eq!(m.create(&json!({"cwd": "/"})).unwrap_err().code, "bad_cwd");
        assert_eq!(m.create(&json!({"cwd": 5})).unwrap_err().code, "bad_cwd");
        assert_eq!(m.create(&json!({"cwd": home, "model": "a b"})).unwrap_err().code, "bad_model");
        assert_eq!(m.create(&json!({"cwd": home, "effort": "ultra"})).unwrap_err().code, "bad_effort");
        assert_eq!(m.create(&json!({"cwd": home, "text": "x", "attachment_ids": ["../secret"]})).unwrap_err().code, "bad_attachment");
        assert_eq!(m.create(&json!({"cwd": home, "text": "x".repeat(MAX_TEXT + 1)})).unwrap_err().code, "too_long");
        let a = m.create(&json!({"cwd": home, "model": "haiku", "effort": "low"})).unwrap()["session"].clone();
        assert_eq!(a["state"], "starting");
        assert_eq!(a["id"].as_str().unwrap().len(), SID_LEN);
        assert!(a["transcript"].as_str().unwrap().ends_with(".jsonl"));
        let stored = m.get(a["id"].as_str().unwrap()).unwrap();
        assert_eq!(stored["config_dir"], json!(m.conf.claude_config_dir.to_string_lossy()), "the launch dir is stored");
        let settings = std::fs::read_to_string(f.root.join(a["id"].as_str().unwrap()).join("settings.json")).unwrap();
        assert!(settings.contains("hook SessionStart"));
        m.create(&json!({"cwd": home})).unwrap();
        assert_eq!(m.create(&json!({"cwd": home})).unwrap_err().code, "too_many");
        m.host.kill_all();
    }

    /// (unix: typing needs the fake that draws Claude's input box; on Windows the real-Claude
    /// smoke covers it.)
    #[cfg(unix)]
    #[test]
    fn lifecycle_with_hooks_transcript_keys_close_resume() {
        let f = fixture();
        let m = &f.manager;
        let home = f.home.to_string_lossy().into_owned();
        let s = m.create(&json!({"cwd": home, "text": "hello there", "attachment_ids": ["pic.png"], "client_id": "c-first"})).unwrap();
        assert_eq!(s["message"]["delivery"], "pending");
        assert_eq!(s["message"]["client_id"], "c-first");
        let id = s["session"]["id"].as_str().unwrap().to_owned();
        assert!(f.wait_screen(&id, "Claude ready"));
        // While starting a send is queued behind the first message (not refused).
        let queued = m.send(&id, &json!({"text": "queued while starting", "client_id": "c-2"})).unwrap();
        assert_eq!(queued["message"]["delivery"], "pending");
        // SessionStart hook → the queued messages are typed in order, then idle.
        let transcript = f.projects.join(format!("{id}.jsonl"));
        f.hook(&id, json!({"event": "SessionStart", "session_id": id, "transcript_path": transcript.to_string_lossy()}));
        assert!(f.tick_until(&id, "idle"), "{} {:?} {}", f.state(&id), m.all_messages(&id).unwrap().iter().map(|x| (x["delivery"].clone(), x["error"].clone(), x["hold"].clone())).collect::<Vec<_>>(), f.screen(&id));
        assert_eq!(m.get(&id).unwrap()["transcript"], json!(transcript.to_string_lossy()));
        assert!(f.wait_screen(&id, "queued while starting"), "{}", f.screen(&id));
        let screen = f.screen(&id);
        assert!(screen.find("hello there").unwrap() < screen.find("queued while starting").unwrap(), "{screen}");
        assert!(screen.contains("[attached:"), "{screen}");
        let pending = m.all_messages(&id).unwrap();
        assert_eq!(pending.len(), 2, "both still synthetic until the transcript has them");
        assert_eq!(pending[0]["delivery"], "delivered");
        assert_eq!(pending[0]["id"], "client-c-first");
        // The transcript drives messages and the title; a user entry makes it working.
        // Claude records the whole typed text, the attachment line included (paired on all of it).
        let typed = pending[0]["text"].as_str().unwrap().to_owned();
        let user = json!({"type": "user", "uuid": "u1", "timestamp": "2026-11-21T22:00:00Z", "sessionId": id,
                          "message": {"role": "user", "content": typed}});
        std::fs::write(&transcript, format!("{user}\n")).unwrap();
        f.hook(&id, json!({"event": "UserPromptSubmit", "session_id": id}));
        m.tick();
        assert_eq!(f.state(&id), "working");
        let msgs = m.all_messages(&id).unwrap();
        assert_eq!(msgs.len(), 2, "{msgs:?}");
        assert_eq!(msgs[0]["role"], "user");
        assert_eq!(msgs[0]["id"], "u1");
        assert_eq!(msgs[0]["client_id"], "c-first", "the transcript entry carries the client id");
        assert_eq!(msgs[1]["id"], "client-c-2");
        let page = m.snapshot(&id, 1, None).unwrap();
        assert_eq!((page["messages"].as_array().unwrap().len(), &page["has_more"]), (1, &json!(true)));
        assert_eq!(page["messages"][0]["id"], "client-c-2", "the newest page");
        assert_eq!(page["session"]["viewer_available"], false);
        assert_eq!(m.snapshot(&id, 10, None).unwrap()["has_more"], false, "always sent");
        assert!(m.get(&id).unwrap()["title"].as_str().unwrap().starts_with("hello there [attached:"));
        // Notification → waiting with a prompt; an allowed key brings it back to working.
        f.hook(&id, json!({"event": "Notification", "message": "Claude needs your permission", "notification_type": "permission_prompt"}));
        m.tick();
        assert_eq!(f.state(&id), "waiting");
        assert!(m.get(&id).unwrap()["prompt"].is_object());
        assert_eq!(m.keys(&id, &json!(["rm -rf"])).unwrap_err().code, "bad_key");
        assert_eq!(m.keys(&id, &json!([])).unwrap_err().code, "bad_key");
        // 1.9.0 review F2: the card's quick keys go out only while its dialog is on screen; the
        // fake shows its input box (no dialog), so they are refused, never typed into the box.
        assert_eq!(m.keys(&id, &json!(["Enter"])).unwrap_err().code, "stale_prompt");
        f.hook(&id, json!({"event": "Stop"}));
        m.tick();
        assert_eq!(f.state(&id), "idle");
        // Subagent hooks feed the tree inputs; the tree call never fails.
        f.hook(&id, json!({"event": "SubagentStart", "agent_id": "a1", "agent_type": "Explore"}));
        m.tick();
        assert!(m.tree(&id).is_ok());
        // Send pastes while live; show opens the PC window through the seam only, and only while
        // the pipe listener is up.
        let sent = m.send(&id, &json!({"text": "second", "client_id": "c-3"})).unwrap();
        assert_eq!(sent["message"]["delivery"], "pending", "the pump types it on its own thread");
        assert!(f.wait_screen(&id, "second"));
        assert!(f.wait_delivery(&id, "c-3", "delivered"));
        std::thread::sleep(Duration::from_millis(200));
        let before = f.screen(&id).matches("second").count();
        let again = m.send(&id, &json!({"text": "second", "client_id": "c-3"})).unwrap();
        assert_eq!(again["message"]["delivery"], "delivered", "same client_id is idempotent");
        std::thread::sleep(Duration::from_millis(200));
        assert_eq!(f.screen(&id).matches("second").count(), before, "not typed twice");
        assert_eq!(m.show(&id).unwrap_err().code, "viewer_unavailable");
        m.viewer_available.store(true, Ordering::SeqCst);
        assert_eq!(m.show(&id).unwrap()["window"], true);
        assert_eq!(f.windows.lock().unwrap().as_slice(), [id.clone()]);
        assert_eq!(m.term_target(&id), Some(pty_name(&id)));
        assert_eq!(m.term_target(&format!("{}ffff", &id[..32])), None);
        // Close: 202 closing; /exit is ignored by the fake → tree killed after the timeout → stopped.
        let closed = m.close(&id).unwrap();
        assert_eq!(closed["state"], "closing");
        assert_eq!(m.term_target(&id), None, "no viewer while closing");
        assert!(f.wait_state(&id, "stopped"));
        assert!(!m.inner().busy.contains(&id), "stopped is only visible once the reservation is gone");
        assert!(m.host.get(&pty_name(&id)).is_none());
        assert_eq!(m.term_target(&id), None);
        assert_eq!(m.interrupt(&id).unwrap_err().code, "not_running");
        // Sending to a stopped session resumes it (pending text pasted after the start).
        let resumed = m.send(&id, &json!({"text": "after resume"})).unwrap();
        assert_eq!(resumed["session"]["state"], "starting");
        assert!(f.wait_screen(&id, "Claude ready"));
        f.hook(&id, json!({"event": "SessionStart", "session_id": id, "transcript_path": transcript.to_string_lossy()}));
        m.tick();
        m.tick();
        assert!(f.wait_screen(&id, "after resume"));
        // /clear: a new sid becomes current, the old one history.
        let new_sid = new_uuid();
        f.hook(&id, json!({"event": "SessionStart", "session_id": new_sid, "transcript_path": f.projects.join(format!("{new_sid}.jsonl")).to_string_lossy()}));
        m.tick();
        let s = m.get(&id).unwrap();
        assert_eq!(s["sid"], json!(new_sid));
        assert_eq!(s["sids"], json!([id]));
        assert_eq!(m.all_messages(&id).unwrap().iter().filter(|x| x["id"] == "u1").count(), 1, "older sid's messages stay");
        // Archive closes; unarchive → stopped; rename.
        assert_eq!(m.patch(&id, &json!({"title": "  my   chat "})).unwrap()["title"], "my chat");
        assert_eq!(m.patch(&id, &json!({"archived": true})).unwrap()["state"], "archived");
        assert_eq!(m.send(&id, &json!({"text": "x"})).unwrap_err().code, "archived");
        assert_eq!(m.patch(&id, &json!({"archived": false})).unwrap()["state"], "stopped");
        assert_eq!(m.patch(&id, &json!({"archived": "yes"})).unwrap_err().code, "bad_request");
    }

    #[test]
    fn exit_is_noticed_and_start_timeout_and_restart_reconcile() {
        let f = fixture();
        let m = &f.manager;
        let home = f.home.to_string_lossy().into_owned();
        let id = m.create(&json!({"cwd": home})).unwrap()["session"]["id"].as_str().unwrap().to_owned();
        assert!(f.wait_screen(&id, "Claude ready"));
        // No hook and no ready prompt: stopped after the start timeout.
        f.advance(61);
        m.tick();
        assert_eq!(f.state(&id), "stopped");
        assert!(m.host.get(&pty_name(&id)).is_none());
        // A live session whose child exits becomes stopped at the next check.
        let id2 = m.create(&json!({"cwd": home})).unwrap()["session"]["id"].as_str().unwrap().to_owned();
        f.hook(&id2, json!({"event": "SessionStart", "session_id": id2}));
        m.tick();
        assert_eq!(f.state(&id2), "idle");
        let proc2 = m.host.get(&pty_name(&id2)).unwrap();
        proc2.kill().unwrap();
        assert!(proc2.wait_exit(Duration::from_secs(5)));
        f.advance(3);
        m.tick();
        assert_eq!(f.state(&id2), "stopped");
        // A restart (new manager on the same registry, no terminals) keeps them stopped.
        m.resume(&id2).unwrap();
        let mut conf = m.conf.clone();
        conf.max_live = 6;
        let fresh = Manager::new(conf, PtyHost::new(), Arc::new(|_, _| Ok(())), Arc::new(|_| {}));
        fresh.start();
        assert_eq!(fresh.get(&id2).unwrap()["state"], "stopped");
        assert_eq!(fresh.sessions(false).unwrap().len(), 2);
        m.host.kill_all();
    }

    #[test]
    fn registry_read_error_blocks_writes_until_it_reads_again() {
        let f = fixture();
        let m = &f.manager;
        let home = f.home.to_string_lossy().into_owned();
        let reg = f.root.join("sessions.json");
        std::fs::create_dir_all(&reg).unwrap(); // exists but cannot be read as a file
        m.start();
        assert_eq!(m.create(&json!({"cwd": home})).unwrap_err().code, "registry_blocked");
        let listed = m.sessions(false).unwrap_err();
        assert_eq!((listed.status, listed.code), (503, "registry_blocked"), "never an empty list");
        f.advance(60);
        m.tick();
        assert!(reg.is_dir(), "a registry we could not read is never overwritten");
        std::fs::remove_dir(&reg).unwrap();
        f.advance(60);
        m.tick(); // the monitor retries the read
        assert_eq!(m.create(&json!({"cwd": home})).unwrap()["session"]["state"], "starting");
        assert!(reg.is_file());
        m.host.kill_all();
    }

    /// Round-3 P2: create with a first message is all or nothing. When the save fails nothing
    /// is left behind (no tab, no queued message, nothing published) and a retry with the same
    /// client_id makes exactly one session.
    #[cfg(unix)]
    #[test]
    fn a_create_whose_save_fails_leaves_nothing_and_the_retry_makes_one_session() {
        let f = fixture();
        let m = &f.manager;
        let home = f.home.to_string_lossy().into_owned();
        m.start();
        // The registry file can't be replaced (a folder sits where it goes): its save fails after
        // the first message was already written to the outbox.
        let reg = f.root.join("sessions.json");
        let _ = std::fs::remove_file(&reg);
        std::fs::create_dir_all(reg.join("x")).unwrap();
        let cursor = m.bus.cursor();
        let body = json!({"cwd": home, "text": "first words", "client_id": "mk-1"});
        let failed = m.create(&body).unwrap_err();
        // The failed launch's process is gone when the error returns: it holds no live slot, so
        // a quick retry is not refused `too_many`.
        assert_eq!(m.active_count(&m.inner()), 0, "the failed launch frees its slot at once");
        std::fs::remove_dir_all(&reg).unwrap();
        assert_eq!((failed.status, failed.code), (500, "save_failed"));
        let leftovers: Vec<_> = std::fs::read_dir(&f.root).unwrap().flatten()
            .filter(|e| e.path().join("outbox.json").exists()).collect();
        assert!(leftovers.is_empty(), "no outbox left on disk");
        assert!(m.sessions(false).unwrap().is_empty(), "no half-made tab");
        assert!(m.inner().rt.values().all(|rt| rt.outbox.is_empty()), "no orphan message");
        let (events, _) = m.bus.since(Some(&cursor));
        assert!(events.unwrap_or_default().is_empty(), "nothing published");
        // The other order (round-3 finding): the session saves, the first message does not.
        m.fail_outbox.store(true, Ordering::SeqCst);
        let failed = m.create(&body).unwrap_err();
        m.fail_outbox.store(false, Ordering::SeqCst);
        assert_eq!((failed.status, failed.code), (500, "save_failed"));
        assert_eq!(m.active_count(&m.inner()), 0, "its slot is free at once too");
        assert!(m.sessions(false).unwrap().is_empty(), "the saved session was rolled back too");
        let (events, _) = m.bus.since(Some(&cursor));
        assert!(events.unwrap_or_default().is_empty(), "nothing published");
        let made = m.create(&body).unwrap();
        assert_eq!(made["message"]["client_id"], "mk-1");
        assert_eq!(m.create(&body).unwrap()["session"]["id"], made["session"]["id"]);
        assert_eq!(m.sessions(false).unwrap().len(), 1);
        m.host.kill_all();
    }

    #[test]
    fn cwd_attachment_and_hook_paths_are_checked() {
        let f = fixture();
        let m = &f.manager;
        let home = f.home.to_string_lossy().into_owned();
        assert_eq!(m.create(&json!({"cwd": "//server/share"})).unwrap_err().code, "bad_cwd");
        assert_eq!(m.create(&json!({"cwd": "\\\\server\\share"})).unwrap_err().code, "bad_cwd");
        #[cfg(unix)]
        {
            std::os::unix::fs::symlink(f.home.join("drop").join("pic.png"), f.home.join("drop").join("link.png")).unwrap();
            let e = m.create(&json!({"cwd": home, "text": "x", "attachment_ids": ["link.png"]})).unwrap_err();
            assert_eq!(e.code, "bad_attachment");
        }
        let sid = "0b1c2d3e-aaaa-4bbb-8ccc-0123456789ab";
        let name = format!("{sid}.jsonl");
        let projects = m.conf.projects_dir();
        let ok = |p: PathBuf| m.valid_transcript(&projects, &p.to_string_lossy(), sid);
        assert!(ok(f.projects.join(&name)));
        assert!(ok(f.projects.parent().unwrap().join("d--other").join(&name)), "any project folder");
        assert!(!ok(f.projects.join("sub").join(&name)), "one folder deep only");
        assert!(!ok(f.projects.join("other-sid.jsonl")), "named for the session");
        assert!(!ok(f.home.join("x").join(&name)), "outside the projects dir");
        assert!(!ok(f.projects.join("..").join("c--home").join(&name)));
        assert!(!m.valid_transcript(&projects, &name, sid), "relative");
        #[cfg(unix)]
        {
            std::fs::write(f.home.join(&name), b"{}").unwrap();
            std::os::unix::fs::symlink(f.home.join(&name), f.projects.join(&name)).unwrap();
            assert!(!ok(f.projects.join(&name)), "a link out of the projects dir");
        }
        // A SessionStart pointing outside is ignored: the transcript stays where it was.
        let id = m.create(&json!({"cwd": home})).unwrap()["session"]["id"].as_str().unwrap().to_owned();
        let before = m.get(&id).unwrap()["transcript"].clone();
        assert!(f.wait_screen(&id, "Claude ready"));
        let outside = f.home.join(format!("{id}.jsonl"));
        f.hook(&id, json!({"event": "SessionStart", "session_id": id, "transcript_path": outside.to_string_lossy()}));
        m.tick();
        assert_eq!(f.state(&id), "idle");
        assert_eq!(m.get(&id).unwrap()["transcript"], before);
        m.host.kill_all();
    }

    #[test]
    fn orphan_box_processes_count_toward_the_cap_and_get_killed() {
        let f = fixture();
        let m = &f.manager;
        let home = f.home.to_string_lossy().into_owned();
        let argv = vec![m.conf.claude_exe.to_string_lossy().into_owned()];
        let orphan = m.host.spawn("cb-deadbeef", "deadbeef-0000-4000-8000-000000000009", Spawn::new(argv, f.home.clone())).unwrap();
        m.create(&json!({"cwd": home})).unwrap();
        assert_eq!(m.create(&json!({"cwd": home})).unwrap_err().code, "too_many", "the orphan holds a slot");
        f.advance(60);
        m.tick();
        assert!((0..200).any(|_| {
            std::thread::sleep(Duration::from_millis(25));
            orphan.exit_code().is_some()
        }));
        assert!(m.host.get("cb-deadbeef").is_none());
        m.create(&json!({"cwd": home})).unwrap();
        m.host.kill_all();
    }

    #[test]
    fn pending_messages_fail_on_stop_and_a_retry_queues_again() {
        let f = fixture();
        let m = &f.manager;
        let home = f.home.to_string_lossy().into_owned();
        let s = m.create(&json!({"cwd": home, "text": "never typed", "client_id": "c-lost"})).unwrap();
        let id = s["session"]["id"].as_str().unwrap().to_owned();
        assert_eq!(m.close(&id).unwrap()["state"], "closing");
        assert_eq!(m.send(&id, &json!({"text": "x"})).unwrap_err().code, "not_running");
        assert!(f.wait_state(&id, "stopped"));
        let msgs = m.all_messages(&id).unwrap();
        assert_eq!(msgs.len(), 1);
        assert_eq!((&msgs[0]["id"], &msgs[0]["delivery"]), (&json!("client-c-lost"), &json!("failed")));
        assert!(msgs[0]["error"].is_string());
        // Same client_id after a failure: queued again (the session resumes).
        let again = m.send(&id, &json!({"text": "never typed", "client_id": "c-lost"})).unwrap();
        assert_eq!(again["session"]["state"], "starting");
        assert_eq!(again["message"]["delivery"], "pending");
        assert_eq!(m.all_messages(&id).unwrap().len(), 1, "one entry per client_id");
        assert_eq!(m.send(&id, &json!({"text": "x", "client_id": "bad id!"})).unwrap_err().code, "bad_client_id");
        m.host.kill_all();
    }

    #[test]
    fn archive_holds_the_reservation_so_nothing_resumes_behind_it() {
        let f = fixture();
        let m = &f.manager;
        let home = f.home.to_string_lossy().into_owned();
        let id = m.create(&json!({"cwd": home})).unwrap()["session"]["id"].as_str().unwrap().to_owned();
        assert!(f.wait_screen(&id, "Claude ready"));
        // While a lifecycle step holds the session, archive and resume both refuse.
        m.inner().busy.insert(id.clone());
        assert_eq!(m.patch(&id, &json!({"archived": true})).unwrap_err().code, "busy");
        m.inner().busy.remove(&id);
        let archived = m.patch(&id, &json!({"archived": true})).unwrap();
        assert_eq!(archived["state"], "archived");
        assert!(m.host.get(&pty_name(&id)).is_none(), "the process is gone before archived is written");
        assert!(m.inner().busy.is_empty(), "reservation released");
        assert_eq!(m.resume(&id).unwrap_err().code, "archived");
        m.host.kill_all();
    }

    #[cfg(unix)]
    #[test]
    fn prompt_card_has_a_revision_and_choose_refuses_stale_answers() {
        let panes = Path::new(env!("CARGO_MANIFEST_DIR")).join("tests/fixtures/cbox/panes");
        let f = fixture_with(|dir| {
            for (n, pane) in [(1, "permission_bash.txt"), (2, "permission_create_file.txt")] {
                std::fs::copy(panes.join(pane), dir.join(format!("p{n}.txt"))).unwrap();
            }
            let path = dir.join("fake-claude");
            let d = dir.to_string_lossy();
            std::fs::write(&path, format!("#!/bin/sh\nprintf 'Claude ready\\n'\nwhile IFS= read -r l; do case \"$l\" in\n\
                *MENU1*) printf '\\033[2J\\033[H'; cat '{d}/p1.txt';;\n*MENU2*) printf '\\033[2J\\033[H'; cat '{d}/p2.txt';;\n\
                *) printf '%s\\n' \"$l\";; esac; done\n")).unwrap();
            use std::os::unix::fs::PermissionsExt;
            std::fs::set_permissions(&path, std::fs::Permissions::from_mode(0o755)).unwrap();
            path
        });
        let m = &f.manager;
        let home = f.home.to_string_lossy().into_owned();
        let id = m.create(&json!({"cwd": home})).unwrap()["session"]["id"].as_str().unwrap().to_owned();
        assert!(f.wait_screen(&id, "Claude ready"));
        f.hook(&id, json!({"event": "SessionStart", "session_id": id}));
        m.tick();
        assert_eq!(f.state(&id), "idle");
        assert_eq!(m.sessions(false).unwrap()[0]["viewer_available"], false, "on every session object");
        let proc = m.host.get(&pty_name(&id)).unwrap();
        let open_menu = |which: &str| {
            proc.write(format!("{which}\n").as_bytes()).unwrap();
            std::thread::sleep(Duration::from_millis(400));
            f.advance(2);
            m.tick();
        };
        f.hook(&id, json!({"event": "UserPromptSubmit"}));
        m.tick();
        open_menu("MENU1");
        let s = m.get(&id).unwrap();
        assert_eq!(s["state"], "waiting", "{}", f.screen(&id));
        let rev = s["prompt"]["revision"].as_u64().expect("every prompt carries a revision");
        let options = s["prompt"]["options"].as_array().unwrap().clone();
        assert!(!options.is_empty() && options.iter().all(|o| o["id"].is_string()), "{options:?}");
        let first = options[0]["id"].as_str().unwrap().to_owned();
        // While the card is open Send is refused (409 prompt_open, never typed into the dialog);
        // only Escape / C-c as raw keys.
        let refused = m.send(&id, &json!({"text": "typed-later", "client_id": "q-1"})).unwrap_err();
        assert_eq!((refused.status, refused.code), (409, "prompt_open"));
        m.tick();
        std::thread::sleep(Duration::from_millis(200));
        assert!(!f.screen(&id).contains("typed-later"), "{}", f.screen(&id));
        assert_eq!(m.keys(&id, &json!(["Enter"])).unwrap_err().code, "prompt_open");
        assert_eq!(m.choose(&id, &json!({"revision": rev + 1, "option_id": first})).unwrap_err().code, "stale_prompt");
        assert_eq!(m.choose(&id, &json!({"revision": rev})).unwrap_err().code, "bad_request");
        assert_eq!(m.choose(&id, &json!({"revision": rev, "option_id": "9"})).unwrap_err().code, "stale_prompt");
        // The screen changed under the card: stale, and the card is replaced with a new revision.
        proc.write(b"MENU2\n").unwrap();
        std::thread::sleep(Duration::from_millis(400));
        assert_eq!(m.choose(&id, &json!({"revision": rev, "option_id": first})).unwrap_err().code, "stale_prompt");
        let s = m.get(&id).unwrap();
        let rev2 = s["prompt"]["revision"].as_u64().unwrap();
        assert!(rev2 > rev, "{rev2} > {rev}");
        let first = s["prompt"]["options"][0]["id"].as_str().unwrap().to_owned();
        let chosen = m.choose(&id, &json!({"revision": rev2, "option_id": first})).unwrap();
        assert_eq!(chosen["state"], "working");
        assert!(chosen["prompt"].is_null());
        assert_eq!(m.choose(&id, &json!({"revision": rev2, "option_id": first})).unwrap_err().code, "stale_prompt", "answered once");
        // A fresh card, then a viewer resize in progress: the screen model may not match Claude's
        // screen, so no answer (409 stale, the card stays).
        open_menu("MENU1"); // redrawn at the bottom (a dialog is read only there)
        let rev = m.get(&id).unwrap()["prompt"]["revision"].as_u64().unwrap();
        let first = m.get(&id).unwrap()["prompt"]["options"][0]["id"].as_str().unwrap().to_owned();
        proc.pause_resize(150);
        let p = proc.clone();
        let slow = std::thread::spawn(move || p.resize(150, 40));
        std::thread::sleep(Duration::from_millis(80));
        assert_eq!(m.choose(&id, &json!({"revision": rev, "option_id": first})).unwrap_err().code, "stale_prompt");
        assert_eq!(m.get(&id).unwrap()["prompt"]["revision"], rev, "refused for the resize, not a new card");
        slow.join().unwrap().unwrap();
        assert_eq!(m.get(&id).unwrap()["state"], "waiting", "nothing was typed into the dialog");
        m.host.kill_all();
    }

    /// Round-3 (found on pc): a slash command typed into an idle session (`/model`) opens a
    /// picker with no hook; the idle screen is watched after input, so it shows as a prompt, a
    /// send meanwhile is refused 409, and once answered the session is idle again (not working).
    #[cfg(unix)]
    #[test]
    fn a_picker_opened_from_idle_is_a_prompt_and_answering_it_returns_to_idle() {
        let f = menu_fixture("printf 'Claude ready\\n'");
        let m = &f.manager;
        let (id, _proc) = f.idle_session();
        m.send(&id, &json!({"text": "/PICK", "client_id": "slash"})).unwrap();
        assert!(f.ticks_until(|| f.state(&id) == "waiting"), "{}", f.screen(&id));
        assert_eq!(m.get(&id).unwrap()["prompt"]["kind"], "menu");
        let refused = m.send(&id, &json!({"text": "later", "client_id": "l-1"})).unwrap_err();
        assert_eq!((refused.status, refused.code), (409, "prompt_open"));
        let s = m.get(&id).unwrap();
        let rev = s["prompt"]["revision"].as_u64().unwrap();
        let first = s["prompt"]["options"][0]["id"].as_str().unwrap().to_owned();
        assert_eq!(m.choose(&id, &json!({"revision": rev, "option_id": first})).unwrap()["state"], "idle");
        // Round 4 (Opus P3-1): a tool permission seen while the card said idle (the turn started
        // before the transcript showed it) is Claude working, not a picker: answered -> working.
        m.host.get(&pty_name(&id)).unwrap().write(b"CLEAR\n").unwrap();
        assert!(f.wait_screen(&id, "Claude ready"));
        m.send(&id, &json!({"text": "MENU1", "client_id": "perm"})).unwrap();
        assert!(f.ticks_until(|| f.state(&id) == "waiting"), "{}", f.screen(&id));
        let s = m.get(&id).unwrap();
        assert_eq!(s["prompt"]["kind"], "permission");
        let rev = s["prompt"]["revision"].as_u64().unwrap();
        let first = s["prompt"]["options"][0]["id"].as_str().unwrap().to_owned();
        assert_eq!(m.choose(&id, &json!({"revision": rev, "option_id": first})).unwrap()["state"], "working");
        m.host.get(&pty_name(&id)).unwrap().write(b"CLEAR\n").unwrap();
        assert!(f.wait_screen(&id, "Claude ready"));
        m.update(&mut m.inner(), &id, vec![("state", json!("idle"))]); // the turn ended
        // With no input for a while the idle screen is no longer read.
        f.advance(60);
        m.tick();
        m.host.get(&pty_name(&id)).unwrap().write(b"MENU3\n").unwrap();
        std::thread::sleep(Duration::from_millis(300));
        for _ in 0..3 {
            f.advance(2);
            m.tick();
        }
        assert_eq!(f.state(&id), "idle");
        m.host.kill_all();
    }

    /// A fake claude that draws dialogs on command: MENU1 (a Bash permission), REDRAW (the same
    /// dialog, a different line above it), MENU3 (the same title and options, another command),
    /// CLEAR (dialog gone); anything else is echoed. `start` is printed first.
    #[cfg(unix)]
    fn menu_fixture(start: &'static str) -> Fixture {
        menu_fixture_tuned(start, |_| {})
    }

    #[cfg(unix)]
    fn menu_fixture_tuned(start: &'static str, tune: impl FnOnce(&mut CboxConf)) -> Fixture {
        let panes = Path::new(env!("CARGO_MANIFEST_DIR")).join("tests/fixtures/cbox/panes");
        fixture_tuned(move |dir| {
            let p1 = std::fs::read_to_string(panes.join("permission_bash.txt")).unwrap();
            std::fs::write(dir.join("p1.txt"), &p1).unwrap();
            std::fs::write(dir.join("p1b.txt"), p1.replace("Brewed for 2s", "Brewed for 9s")).unwrap();
            std::fs::write(dir.join("p3.txt"), p1.replace("touch made.txt", "touch other.txt")).unwrap();
            std::fs::copy(panes.join("plan_approval.txt"), dir.join("p4.txt")).unwrap();
            let path = dir.join("fake-claude");
            let d = dir.to_string_lossy();
            let start = start.replace("{d}", &d);
            std::fs::write(&path, claude_script(dir, &start)).unwrap();
            use std::os::unix::fs::PermissionsExt;
            std::fs::set_permissions(&path, std::fs::Permissions::from_mode(0o755)).unwrap();
            path
        }, tune)
    }

    #[cfg(unix)]
    impl Fixture {
        /// Ticks with the clock moving 2 s each (so screen checks run) until `done`.
        fn ticks_until(&self, done: impl Fn() -> bool) -> bool {
            (0..200).any(|_| {
                self.advance(2);
                self.manager.tick();
                std::thread::sleep(Duration::from_millis(30));
                done()
            })
        }
        fn idle_session(&self) -> (String, Arc<PtyProc>) {
            let home = self.home.to_string_lossy().into_owned();
            let id = self.manager.create(&json!({"cwd": home})).unwrap()["session"]["id"].as_str().unwrap().to_owned();
            assert!(self.wait_screen(&id, "Claude ready"));
            self.hook(&id, json!({"event": "SessionStart", "session_id": id}));
            assert!(self.tick_until(&id, "idle"));
            let proc = self.manager.host.get(&pty_name(&id)).unwrap();
            // Idle comes from the hook; under load the fake draws its input box later, and a
            // paste waits for that box (refused, then the next monitor tick tries again). The
            // session counts as ready once the empty box shows, as a real Claude's does.
            let ready = (0..400).any(|_| {
                std::thread::sleep(Duration::from_millis(25));
                proc.frame_current() && matches!(classify(&proc.capture(SCREEN), None), Screen::Input(t) if input_empty(&t))
            });
            assert!(ready, "no empty input box: {}", self.screen(&id));
            (id, proc)
        }
        /// Waits (ticking, so a refused write is tried again) until `cid` was typed and its Enter
        /// pressed: its `typed` stamp is set. The paste shows in the input box before the Enter and
        /// the stamp comes after it, so a test moves the clock or writes the message's hook only
        /// after this (else the stamp takes the moved clock, or the hook comes before the Enter).
        fn wait_entered(&self, id: &str, cid: &str) -> bool {
            (0..400).any(|_| {
                self.manager.tick();
                std::thread::sleep(Duration::from_millis(25));
                self.rt(id, |rt| rt.outgoing(cid).is_some_and(|e| e.delivery != "pending" && e.typed > 0.0))
            })
        }
        fn rt<T>(&self, id: &str, f: impl FnOnce(&Runtime) -> T) -> T {
            f(self.manager.inner().rt.get(id).unwrap())
        }
    }

    /// Round-3 P1: a dialog that opens during the pause between the paste and the Enter. The
    /// screen is checked again right before the Enter: no Enter, the message fails
    /// `not_submitted` (not retried blindly), the session shows the dialog, later messages are
    /// not glued onto the leftover text, close does not type `/exit` behind it, and a send while
    /// the known prompt is open is refused 409 `prompt_open` (FIX1 contract).
    #[cfg(unix)]
    #[test]
    fn a_dialog_during_the_paste_pause_withholds_the_enter() {
        let f = menu_fixture_tuned("printf 'Claude ready\\n'", |c| c.paste_enter_delay = Duration::from_millis(500));
        let m = &f.manager;
        let (id, proc) = f.idle_session();
        // The first pasted line makes the fake draw a permission dialog while the pause runs.
        m.send(&id, &json!({"text": "MENU1\nrest of it", "client_id": "h-1"})).unwrap();
        assert!(f.ticks_until(|| f.delivery(&id, "h-1") == "failed"), "{}", f.delivery(&id, "h-1"));
        let all = m.all_messages(&id).unwrap();
        let msg = all.iter().find(|x| x["client_id"] == "h-1").unwrap();
        assert_eq!(msg["error"], "not_submitted");
        assert!(proc.residue());
        assert_eq!(f.state(&id), "waiting");
        assert_eq!(m.get(&id).unwrap()["prompt"]["kind"], "permission");
        // A known prompt is open: Send is refused (the phone disables it too).
        let refused = m.send(&id, &json!({"text": "while open", "client_id": "h-2"})).unwrap_err();
        assert_eq!((refused.status, refused.code), (409, "prompt_open"));
        // The dialog goes away but the leftover text may still be on the line: nothing else is typed.
        proc.write(b"CLEAR\n").unwrap();
        assert!(f.ticks_until(|| f.state(&id) == "working" || f.state(&id) == "idle"));
        m.send(&id, &json!({"text": "next one", "client_id": "h-3"})).unwrap();
        for _ in 0..10 {
            m.tick();
            std::thread::sleep(Duration::from_millis(30));
        }
        assert_eq!(f.delivery(&id, "h-3"), "pending", "never glued onto the leftover");
        assert!(!f.screen(&id).contains("next one"));
        // Close: no `/exit` typed behind leftover text; the tree is killed instead.
        m.close(&id).unwrap();
        assert!(f.wait_state(&id, "stopped"), "{}", f.state(&id));
        assert!(!f.screen(&id).contains("/exit"), "{}", f.screen(&id));
        m.host.kill_all();
    }

    /// Round 4 (Opus P1-1): text that reads like a dialog (a numbered list and a footer phrase)
    /// typed into Claude's input box, and later in Claude's transcript area, is never a dialog:
    /// it is typed and submitted, no card appears (so nothing can tap a digit into it), and the
    /// next sends are not stalled by the footer phrase in the last reply.
    #[cfg(unix)]
    #[test]
    fn text_that_reads_like_a_dialog_is_typed_and_never_becomes_a_card() {
        let f = fixture();
        let m = &f.manager;
        let (id, _proc) = f.idle_session();
        let texts = ["1. Express\n2. Custom\nPress Enter to continue", "what does esc to cancel do here?",
                     "pick one:\n1. the red one\n2. the blue one\nEsc to cancel", "Esc to cancel",
                     "it says Press Enter to continue and then hangs", "Run the installer, then press Enter to confirm."];
        for (i, text) in texts.iter().enumerate() {
            let cid = format!("d-{i}");
            m.send(&id, &json!({"text": text, "client_id": cid})).unwrap();
            assert!(f.wait_delivery(&id, &cid, "delivered"), "{text}: {} {}", f.delivery(&id, &cid), f.screen(&id));
            let _ = m.update(&mut m.inner(), &id, vec![("state", json!("working"))]); // Claude works on it
            for _ in 0..3 {
                f.advance(2);
                m.tick();
                std::thread::sleep(Duration::from_millis(30));
            }
            let s = m.get(&id).unwrap();
            assert!(s["prompt"].is_null(), "{text}: no card: {}", s["prompt"]);
            assert_eq!(s["state"], "working");
            assert_eq!(m.choose(&id, &json!({"revision": 1, "option_id": "1"})).unwrap_err().code, "stale_prompt");
            let _ = m.update(&mut m.inner(), &id, vec![("state", json!("idle"))]); // the turn ended
        }
        assert!(f.screen(&id).contains("press Enter to confirm."));
        m.host.kill_all();
    }

    /// FIX5 design (c): a typed message is delivered only once Claude confirms it (here its
    /// UserPromptSubmit hook with the prompt's digest; the fake fires none). Until then it shows
    /// pending and nothing else is typed (design (b): one message in flight).
    #[cfg(unix)]
    #[test]
    fn a_typed_message_is_delivered_only_once_claude_confirms_it() {
        let f = menu_fixture("FAKE_NOHOOKS=1; export FAKE_NOHOOKS; printf 'Claude ready\\n'");
        let m = &f.manager;
        let (id, _proc) = f.idle_session();
        m.send(&id, &json!({"text": "hello there", "client_id": "a-1"})).unwrap();
        assert!(f.wait_screen(&id, "❯ hello there"));
        assert!(f.wait_entered(&id, "a-1"), "{}", f.screen(&id));
        m.send(&id, &json!({"text": "the next one", "client_id": "a-2"})).unwrap();
        for _ in 0..3 {
            f.advance(2);
            m.tick();
            std::thread::sleep(Duration::from_millis(50));
        }
        assert_eq!(f.delivery(&id, "a-1"), "pending", "typed, not confirmed");
        assert!(f.rt(&id, |rt| rt.outgoing("a-1").is_some_and(|e| e.delivery == "submitting" && e.typed > 0.0)));
        assert_eq!(f.delivery(&id, "a-2"), "pending");
        assert!(!f.screen(&id).contains("the next one"), "nothing typed while one is unconfirmed");
        f.hook(&id, json!({"event": "UserPromptSubmit", "prompt_sha": hook::prompt_digest("a different prompt")}));
        f.advance(1);
        m.tick();
        assert_eq!(f.delivery(&id, "a-1"), "pending", "another prompt's digest confirms nothing");
        f.hook(&id, json!({"event": "UserPromptSubmit", "prompt_sha": hook::prompt_digest("hello there")}));
        f.hook(&id, json!({"event": "Stop"}));
        assert!(f.ticks_until(|| f.delivery(&id, "a-1") == "delivered"), "{}", f.delivery(&id, "a-1"));
        assert!(f.wait_screen(&id, "❯ the next one"), "then the next one is typed");
        // The transcript confirms too.
        let transcript = PathBuf::from(m.get(&id).unwrap()["transcript"].as_str().unwrap());
        std::fs::create_dir_all(transcript.parent().unwrap()).unwrap();
        std::fs::write(&transcript, format!("{}\n", json!({"type": "user", "uuid": "u-2", "timestamp": "2026-11-21T22:00:00Z",
            "sessionId": id, "message": {"role": "user", "content": "the next one"}}))).unwrap();
        assert!(f.ticks_until(|| f.delivery(&id, "a-2") == "delivered"), "{}", f.delivery(&id, "a-2"));
        m.host.kill_all();
    }

    // FIX5 F2's "a message Claude never took is typed again" test was replaced by
    // fx_engine::fx1_an_entered_message_without_an_ack_is_never_typed_again (1.9.0 review F1: an
    // entered message is never typed again; it ends `unconfirmed`).

    /// FIX5 F2: first messages of a new session go in only once Claude's empty input box has
    /// shown (the SessionStart hook alone is not enough: under load the box takes no paste yet).
    #[cfg(unix)]
    #[test]
    fn a_first_message_waits_for_claudes_empty_input_box() {
        let f = menu_fixture("printf 'Loading\\n'; NODRAW=1");
        let m = &f.manager;
        let home = f.home.to_string_lossy().into_owned();
        let s = m.create(&json!({"cwd": home, "text": "first-message", "client_id": "c-1"})).unwrap();
        let id = s["session"]["id"].as_str().unwrap().to_owned();
        assert!(f.wait_screen(&id, "Loading"));
        f.hook(&id, json!({"event": "SessionStart", "session_id": id}));
        for _ in 0..3 {
            f.advance(2);
            m.tick();
            std::thread::sleep(Duration::from_millis(30));
        }
        assert_eq!(f.state(&id), "starting");
        assert_eq!(f.delivery(&id, "c-1"), "pending");
        assert!(!f.screen(&id).contains("first-message"));
        m.host.get(&pty_name(&id)).unwrap().write(b"CLEAR\n").unwrap(); // the input box shows
        assert!(f.ticks_until(|| f.delivery(&id, "c-1") == "delivered"), "{} {}", f.delivery(&id, "c-1"), f.screen(&id));
        assert!(f.screen(&id).contains("❯ first-message"));
        assert!(f.ticks_until(|| f.state(&id) == "idle"), "{}", f.state(&id));
        m.host.kill_all();
    }

    /// Round 4: a long paste shows collapsed in the input box (`[Pasted text #1 +N lines]`): it
    /// still counts as showing the message, so its Enter is pressed.
    #[cfg(unix)]
    #[test]
    fn a_long_paste_collapsed_in_the_input_box_is_submitted() {
        let f = fixture();
        let m = &f.manager;
        let (id, _proc) = f.idle_session();
        let text = (1..=8).map(|i| format!("line number {i}")).collect::<Vec<_>>().join("\n");
        m.send(&id, &json!({"text": text, "client_id": "long"})).unwrap();
        assert!(f.wait_delivery(&id, "long", "delivered"), "{} {}", f.delivery(&id, "long"), f.screen(&id));
        assert!(f.wait_screen(&id, "line number 8"));
        m.host.kill_all();
    }

    /// Round 4 (residue): text typed but not submitted stays unsettled until the transcript shows
    /// that very message, or the input box is seen empty. An unrelated user message does not
    /// settle it; nothing else is pasted meanwhile, and the waiting message says why.
    #[cfg(unix)]
    #[test]
    fn a_withheld_draft_settles_only_on_its_own_echo_or_an_empty_input_box() {
        let f = menu_fixture_tuned("printf 'Claude ready\\n'", |c| c.paste_enter_delay = Duration::from_millis(500));
        let m = &f.manager;
        let (id, proc) = f.idle_session();
        let transcript = PathBuf::from(m.get(&id).unwrap()["transcript"].as_str().unwrap());
        std::fs::create_dir_all(transcript.parent().unwrap()).unwrap();
        std::fs::write(&transcript, "").unwrap();
        let user = |uuid: &str, text: &str| format!("{}\n", json!({"type": "user", "uuid": uuid, "timestamp": "2026-11-21T22:00:00Z",
            "sessionId": id, "message": {"role": "user", "content": text}}));
        let append = |line: String| {
            use std::io::Write;
            std::fs::OpenOptions::new().append(true).open(&transcript).unwrap().write_all(line.as_bytes()).unwrap();
        };
        m.send(&id, &json!({"text": "MENU1\nzz-tail", "client_id": "h-1"})).unwrap();
        assert!(f.ticks_until(|| f.delivery(&id, "h-1") == "failed"), "{}", f.delivery(&id, "h-1"));
        assert_eq!(f.rt(&id, |rt| rt.held.clone()).as_deref(), Some("h-1"));
        proc.write(b"CLEAR\n").unwrap();
        assert!(f.ticks_until(|| f.state(&id) != "waiting"));
        f.hook(&id, json!({"event": "Stop"})); // the turn the permission belonged to ended
        assert!(f.ticks_until(|| f.state(&id) == "idle"), "{}", f.state(&id));
        assert!(f.screen(&id).contains("zz-tail"), "the draft is still in the box: {}", f.screen(&id));
        m.send(&id, &json!({"text": "next one", "client_id": "h-3"})).unwrap();
        // An unrelated user message in the transcript: still unsettled.
        append(user("u-other", "something else entirely"));
        for _ in 0..6 {
            f.advance(2);
            m.tick();
            std::thread::sleep(Duration::from_millis(30));
        }
        assert!(proc.residue() && f.rt(&id, |rt| rt.held.is_some()), "an unrelated echo settles nothing");
        assert_eq!(f.delivery(&id, "h-3"), "pending");
        let all = m.all_messages(&id).unwrap();
        let waiting = all.iter().find(|x| x["client_id"] == "h-3").unwrap();
        assert_eq!(waiting["hold"], "unsent_above", "the waiting message says why");
        assert_eq!(m.message_of(&mut m.inner(), &id, "h-3")["hold"], "unsent_above");
        // That transcript message was a turn run from the PC (working); it ends. The user clears
        // the box (Ctrl-U in the PC window): settled, and the next one is typed.
        f.hook(&id, json!({"event": "Stop"}));
        proc.write(b"\x15").unwrap();
        assert!(f.ticks_until(|| f.delivery(&id, "h-3") == "delivered"), "{} {} {:?} {}", f.delivery(&id, "h-3"), f.state(&id), f.rt(&id, |rt| (rt.held.clone(), rt.outbox.iter().map(|e| (e.client_id.clone(), e.delivery, e.error.clone(), e.tries)).collect::<Vec<_>>())), f.screen(&id));
        assert!(!proc.residue() && f.rt(&id, |rt| rt.held.is_none()));
        // Another withheld draft, then the transcript shows that very message (Enter pressed on the
        // PC): settled by its own echo, and it turns delivered.
        m.send(&id, &json!({"text": "MENU1\nyy-tail", "client_id": "h-4"})).unwrap();
        assert!(f.ticks_until(|| f.delivery(&id, "h-4") == "failed"));
        proc.write(b"CLEAR\n").unwrap();
        assert!(f.ticks_until(|| f.state(&id) != "waiting"));
        f.hook(&id, json!({"event": "Stop"}));
        assert!(proc.residue());
        append(user("u-h4", "MENU1\nyy-tail"));
        assert!(f.ticks_until(|| f.delivery(&id, "h-4") == "delivered"), "{}", f.delivery(&id, "h-4"));
        assert!(!proc.residue() && f.rt(&id, |rt| rt.held.is_none()));
        m.host.kill_all();
    }

    /// Round 4: a screen that shows neither the input box nor a known dialog fails closed: a
    /// message waits (saying why) and keys are refused; once the input box is back the message
    /// is typed. 1.9.0 (black screen): however long it lasts, an unclear screen is never a state
    /// (no `waiting` / `unknown` card: the phone opened the raw terminal for it, whose resize made
    /// the screen unclear again). Keys are refused too while a resize has not been drawn yet.
    #[cfg(unix)]
    #[test]
    fn an_unclear_screen_holds_messages_and_keys_but_never_becomes_a_state() {
        let f = menu_fixture("printf 'Claude ready\\n'");
        let m = &f.manager;
        let (id, proc) = f.idle_session();
        proc.write(b"BLANK\n").unwrap();
        assert!(f.wait_screen(&id, "Thinking"));
        assert_eq!(m.keys(&id, &json!(["Enter"])).unwrap_err().code, "screen_unclear");
        m.send(&id, &json!({"text": "held back", "client_id": "u-1"})).unwrap();
        m.tick();
        std::thread::sleep(Duration::from_millis(200));
        assert_eq!(f.delivery(&id, "u-1"), "pending");
        // Long past UNCLEAR_WAIT (the clock moves 2 s a tick; the send is tried on every kick, and
        // one redraw nudge goes out): still idle, no card, the message held for the screen.
        for _ in 0..25 {
            f.advance(2);
            m.tick();
            std::thread::sleep(Duration::from_millis(100));
            let s = m.get(&id).unwrap();
            assert_eq!((s["state"].as_str(), s["prompt"].is_null()), (Some("idle"), true), "never a state: {s}");
        }
        assert_eq!(f.delivery(&id, "u-1"), "pending");
        assert_eq!(m.message_of(&mut m.inner(), &id, "u-1")["hold"], "screen");
        proc.write(b"CLEAR\n").unwrap();
        assert!(f.ticks_until(|| f.delivery(&id, "u-1") == "delivered"), "{}", f.delivery(&id, "u-1"));
        assert!(f.ticks_until(|| f.state(&id) == "idle"), "{}", f.state(&id));
        // A resize not drawn yet: the screen model may not be Claude's screen.
        proc.pause_resize(150);
        let p = proc.clone();
        let slow = std::thread::spawn(move || p.resize(150, 40));
        std::thread::sleep(Duration::from_millis(80));
        assert_eq!(m.keys(&id, &json!(["Enter"])).unwrap_err().code, "screen_unclear");
        slow.join().unwrap().unwrap();
        m.host.kill_all();
    }

    /// Round 4: a clipped card (the dialog is taller than the screen) is not answered from the
    /// phone by cursor moves (1.9.0: an option with its digit is, see
    /// `a_clipped_dialog_carries_its_full_body_and_is_answered_by_its_digit`), and a card stamped
    /// for another launch is stale.
    #[cfg(unix)]
    #[test]
    fn clipped_cards_and_cards_of_another_launch_are_refused() {
        let f = menu_fixture("printf 'Claude ready\\n'");
        let m = &f.manager;
        let (id, _proc) = f.idle_session();
        m.send(&id, &json!({"text": "MENU1", "client_id": "o-1"})).unwrap();
        assert!(f.ticks_until(|| f.state(&id) == "waiting"));
        let s = m.get(&id).unwrap();
        let (rev, first) = (s["prompt"]["revision"].as_u64().unwrap(), s["prompt"]["options"][0]["id"].as_str().unwrap().to_owned());
        {
            let mut inner = m.inner();
            let mut session = inner.reg.get(&id).unwrap();
            session["prompt"]["clipped"] = json!(true);
            session["prompt"]["options"][0]["key"] = json!("Down"); // an option without a digit
            inner.reg.put(session);
        }
        assert_eq!(m.choose(&id, &json!({"revision": rev, "option_id": first})).unwrap_err().code, "prompt_clipped");
        {
            let mut inner = m.inner();
            let mut session = inner.reg.get(&id).unwrap();
            session["prompt"]["clipped"] = json!(false);
            session["prompt"]["options"][0]["key"] = json!("1");
            inner.reg.put(session);
            inner.rt.get_mut(&id).unwrap().epoch += 1; // as if relaunched with the card still up
        }
        assert_eq!(m.choose(&id, &json!({"revision": rev, "option_id": first})).unwrap_err().code, "stale_prompt");
        assert_eq!(f.state(&id), "waiting", "nothing chosen");
        m.host.kill_all();
    }

    /// 1.9.0 (black screen, pc p4.log: `typed but not submitted (screen_unclear)` after a viewer
    /// resize): a resize right as a message goes out leaves a frame not drawn at the new size for
    /// a while. The send waits for the redraw and goes in; the session never turns `waiting`.
    #[cfg(unix)]
    #[test]
    fn a_resize_as_a_message_goes_out_is_waited_out_and_never_becomes_a_state() {
        let f = menu_fixture("printf 'Claude ready\\n'");
        let m = &f.manager;
        let (id, proc) = f.idle_session();
        // The fake never redraws on a resize: the frame is not current for FRAME_WAIT.
        proc.resize(super::super::pty::DEFAULT_COLS, 30).unwrap();
        assert!(!proc.frame_current());
        m.send(&id, &json!({"text": "after the resize", "client_id": "r-1"})).unwrap();
        let delivered = (0..300).any(|_| {
            f.advance(2);
            m.tick();
            std::thread::sleep(Duration::from_millis(30));
            let s = m.get(&id).unwrap();
            assert_ne!(s["state"], "waiting", "never a state: {s}");
            f.delivery(&id, "r-1") == "delivered"
        });
        assert!(delivered, "{} {}", f.delivery(&id, "r-1"), f.screen(&id));
        assert_eq!(f.screen(&id).matches("after the resize").count(), 1, "typed once: {}", f.screen(&id));
        m.host.kill_all();
    }

    /// 1.9.0 (black screen): a start screen that stays unclear (no input box, no known dialog)
    /// keeps the session `starting` (the first message held for the screen), never a card; once
    /// Claude's input box shows, the first message goes in.
    #[cfg(unix)]
    #[test]
    fn an_unclear_start_screen_never_becomes_a_state() {
        let f = menu_fixture("printf 'Warming up\\n'; NODRAW=1");
        let m = &f.manager;
        let home = f.home.to_string_lossy().into_owned();
        let s = m.create(&json!({"cwd": home, "text": "first-message", "client_id": "c-1"})).unwrap();
        let id = s["session"]["id"].as_str().unwrap().to_owned();
        assert!(f.wait_screen(&id, "Warming up"));
        f.hook(&id, json!({"event": "SessionStart", "session_id": id}));
        for _ in 0..40 {
            f.advance(2); // START_UNCLEAR + UNCLEAR_WAIT many times over
            m.tick();
            std::thread::sleep(Duration::from_millis(50));
            let s = m.get(&id).unwrap();
            assert_eq!((s["state"].as_str(), s["prompt"].is_null()), (Some("starting"), true), "never a state: {s}");
        }
        assert_eq!(f.delivery(&id, "c-1"), "pending");
        assert_eq!(m.message_of(&mut m.inner(), &id, "c-1")["hold"], "screen");
        m.host.get(&pty_name(&id)).unwrap().write(b"CLEAR\n").unwrap(); // Claude's input box
        assert!(f.ticks_until(|| f.delivery(&id, "c-1") == "delivered"), "{} {}", f.delivery(&id, "c-1"), f.screen(&id));
        assert!(f.ticks_until(|| f.state(&id) == "idle"), "{}", f.state(&id));
        m.host.kill_all();
    }

    /// 1.9.0 (black screen): a Notification whose screen the parser cannot read makes `waiting`
    /// only when it is a permission prompt: a `permission` card carrying the screen's last lines
    /// (the phone shows them with quick keys); any other notification invents no state. On such a
    /// card the quick keys go out without the input-box check (moves keep the card; an answer
    /// leaves it).
    #[cfg(unix)]
    #[test]
    fn a_notification_on_an_unreadable_screen_waits_only_for_a_permission() {
        let f = menu_fixture("printf 'Claude ready\\n'");
        let m = &f.manager;
        let (id, proc) = f.idle_session();
        m.update(&mut m.inner(), &id, vec![("state", json!("working"))]); // a turn runs
        proc.write(b"BLANK\n").unwrap();
        assert!(f.wait_screen(&id, "Thinking"));
        f.hook(&id, json!({"event": "Notification", "notification_type": "elicitation_dialog", "message": "Claude needs your input"}));
        for _ in 0..3 {
            f.advance(2);
            m.tick();
            std::thread::sleep(Duration::from_millis(30));
            let s = m.get(&id).unwrap();
            assert_eq!((s["state"].as_str(), s["prompt"].is_null()), (Some("working"), true), "no state invented: {s}");
        }
        f.hook(&id, json!({"event": "Notification", "notification_type": "permission_prompt", "message": "Claude needs your permission to use Bash"}));
        m.tick();
        let s = m.get(&id).unwrap();
        assert_eq!(s["state"], "waiting", "{s}");
        let p = &s["prompt"];
        assert_eq!((p["kind"].as_str(), p["title"].as_str()), (Some("permission"), Some("Claude needs your permission to use Bash")), "{p}");
        assert!(p["options"].as_array().is_some_and(|o| o.is_empty()), "{p}");
        assert!(p["lines"].as_array().unwrap().iter().any(|l| l.as_str().is_some_and(|l| l.contains("Thinking"))), "{p}");
        assert!(p.get("full_body").is_none(), "not clipped: {p}");
        // The card's quick keys: not refused for the unreadable screen.
        assert_eq!(m.keys(&id, &json!(["Down"])).unwrap()["state"], "waiting", "a move keeps the card");
        assert_eq!(m.keys(&id, &json!(["1"])).unwrap()["state"], "working", "an answer leaves it");
        // An older Claude's notification without a type, saying it needs a permission.
        f.hook(&id, json!({"event": "Notification", "message": "Claude needs your permission to use Write"}));
        m.tick();
        assert_eq!(m.get(&id).unwrap()["prompt"]["kind"], "permission");
        assert_eq!(m.keys(&id, &json!(["Escape"])).unwrap()["state"], "working");
        // Not waiting: keys still need Claude's input box.
        assert_eq!(m.keys(&id, &json!(["Enter"])).unwrap_err().code, "screen_unclear");
        m.host.kill_all();
    }

    /// 1.9.0 (black screen): a dialog taller than the screen (`clipped`) carries its whole visible
    /// body in `full_body` (the phone's scrollable card) and a numbered option is answered by its
    /// digit (absolute: no cursor moves on a screen that does not show the whole dialog).
    #[cfg(unix)]
    #[test]
    fn a_clipped_dialog_carries_its_full_body_and_is_answered_by_its_digit() {
        let f = menu_fixture("printf 'Claude ready\\n'");
        let m = &f.manager;
        let p1 = std::fs::read_to_string(f._dir.path().join("p1.txt")).unwrap();
        let cmd: Vec<String> = (0..60).map(|i| format!(" echo tall{i}")).collect();
        std::fs::write(f._dir.path().join("p4.txt"), p1.replace(" touch made.txt\n", &format!("{}\n", cmd.join("\n")))).unwrap();
        let (id, _proc) = f.idle_session();
        m.send(&id, &json!({"text": "/PICK", "client_id": "t-1"})).unwrap();
        assert!(f.ticks_until(|| f.state(&id) == "waiting"), "{}", f.screen(&id));
        let s = m.get(&id).unwrap();
        let p = &s["prompt"];
        assert_eq!((p["kind"].as_str(), p["clipped"].as_bool()), (Some("permission"), Some(true)), "{p}");
        let full = p["full_body"].as_array().expect("a clipped prompt has its full body");
        assert!(full.iter().any(|l| l.as_str().is_some_and(|l| l.trim() == "echo tall59")), "{p}");
        assert!(full.len() >= p["body"].as_array().unwrap().len(), "{p}");
        assert_eq!(p["options"][0]["key"], "1");
        let (rev, first) = (p["revision"].as_u64().unwrap(), p["options"][0]["id"].as_str().unwrap().to_owned());
        let chosen = m.choose(&id, &json!({"revision": rev, "option_id": first})).unwrap();
        assert!(chosen["prompt"].is_null(), "answered: {chosen}");
        m.host.kill_all();
    }

    /// Round 4: a create's client_id is saved with the session it made, so a retry (also of an
    /// empty create, which queues no message) returns that session instead of a second one.
    #[cfg(unix)]
    #[test]
    fn a_retried_create_returns_the_session_it_made() {
        let f = fixture();
        let m = &f.manager;
        let home = f.home.to_string_lossy().into_owned();
        let a = m.create(&json!({"cwd": home, "client_id": "mk-1"})).unwrap();
        let b = m.create(&json!({"cwd": home, "client_id": "mk-1"})).unwrap();
        assert_eq!(a["session"]["id"], b["session"]["id"]);
        assert_eq!(m.sessions(false).unwrap().len(), 1);
        let saved = std::fs::read_to_string(f.root.join("sessions.json")).unwrap();
        assert!(saved.contains("\"create_id\": \"mk-1\""), "{saved}");
        let c = m.create(&json!({"cwd": home, "client_id": "mk-2"})).unwrap();
        assert_ne!(a["session"]["id"], c["session"]["id"]);
        m.host.kill_all();
    }

    /// Round 4: while a change waits for its registry write, lists filter the copy the API shows
    /// (the last saved one), not the unsaved one.
    #[cfg(unix)]
    #[test]
    fn lists_filter_the_saved_copy_while_a_change_waits_to_be_saved() {
        use std::os::unix::fs::PermissionsExt;
        let f = fixture();
        let m = &f.manager;
        let (id, _proc) = f.idle_session();
        std::fs::set_permissions(&f.root, std::fs::Permissions::from_mode(0o555)).unwrap();
        let _ = m.update(&mut m.inner(), &id, vec![("state", json!("archived"))]);
        let listed = m.sessions(false).unwrap();
        std::fs::set_permissions(&f.root, std::fs::Permissions::from_mode(0o755)).unwrap();
        assert_eq!(listed.len(), 1, "the saved copy is not archived");
        assert_ne!(listed[0]["state"], "archived");
        assert!(m.all_messages(&id).is_ok());
        m.host.kill_all();
    }

    /// A retry of a `not_submitted` message while its text is still on the line presses only
    /// Enter (a second paste would double it); a transcript user entry clears the leftover state.
    #[cfg(unix)]
    #[test]
    fn retrying_a_not_submitted_message_presses_only_enter() {
        let f = menu_fixture_tuned("printf 'Claude ready\\n'", |c| c.paste_enter_delay = Duration::from_millis(500));
        let m = &f.manager;
        let (id, proc) = f.idle_session();
        m.send(&id, &json!({"text": "MENU1\nzz-tail", "client_id": "r-1"})).unwrap();
        assert!(f.ticks_until(|| f.delivery(&id, "r-1") == "failed"));
        proc.write(b"CLEAR\n").unwrap();
        assert!(f.ticks_until(|| f.state(&id) != "waiting"));
        f.hook(&id, json!({"event": "Stop"})); // the turn the permission belonged to ended
        assert!(m.inner().rt.get(&id).unwrap().outbox.iter().all(|e| !e.resubmit));
        let again = m.send(&id, &json!({"text": "MENU1\nzz-tail", "client_id": "r-1"})).unwrap();
        assert_eq!(again["message"]["delivery"], "pending");
        assert!(f.rt(&id, |rt| rt.outbox.iter().any(|e| e.client_id == "r-1" && e.resubmit)));
        // (Round 2: its paste went in, so the retry first waits LATE_GRACE for a late hook.)
        f.advance(LATE_GRACE as u64 + 1);
        m.tick();
        // Its Enter goes in; Claude's hook confirms it (the fake fires none for a line starting
        // with a dialog command; 1.9.0 review F4: the dialog alone confirms nothing).
        assert!(f.wait_entered(&id, "r-1"), "{}", f.delivery(&id, "r-1"));
        f.hook(&id, json!({"event": "UserPromptSubmit", "prompt_sha": hook::prompt_digest("MENU1\nzz-tail")}));
        assert!(f.ticks_until(|| f.delivery(&id, "r-1") == "delivered"), "{}", f.delivery(&id, "r-1"));
        assert!(!proc.residue());
        assert!(f.screen(&id).matches("zz-tail").count() <= 2, "pasted once (its echo + the fake's copy): {}", f.screen(&id));
        m.host.kill_all();
    }

    /// FIX6 P1-1 (round-5 P2-A): a retry of the withheld draft is queued again at the end, behind
    /// a message sent meanwhile. The pump must still find it (the hold applies to every queued
    /// message, not just the first): the retry goes first, then the newer one; nothing wedges.
    #[cfg(unix)]
    #[test]
    fn a_retry_queued_behind_a_newer_message_goes_first_and_both_deliver() {
        let f = menu_fixture_tuned("printf 'Claude ready\\n'", |c| c.paste_enter_delay = Duration::from_millis(500));
        let m = &f.manager;
        let (id, proc) = f.idle_session();
        m.send(&id, &json!({"text": "MENU1\nzz-tail", "client_id": "r-1"})).unwrap();
        assert!(f.ticks_until(|| f.delivery(&id, "r-1") == "failed"));
        assert!(proc.residue());
        proc.write(b"CLEAR\n").unwrap();
        assert!(f.ticks_until(|| f.state(&id) != "waiting"));
        f.hook(&id, json!({"event": "Stop"}));
        assert!(f.ticks_until(|| f.state(&id) == "idle"), "{}", f.state(&id));
        m.send(&id, &json!({"text": "bee two", "client_id": "b-1"})).unwrap();
        for _ in 0..3 {
            f.advance(2);
            m.tick();
            std::thread::sleep(Duration::from_millis(30));
        }
        assert_eq!(m.message_of(&mut m.inner(), &id, "b-1")["hold"], "unsent_above");
        assert!(!f.screen(&id).contains("bee two"));
        m.send(&id, &json!({"text": "MENU1\nzz-tail", "client_id": "r-1"})).unwrap();
        let order: Vec<String> = f.rt(&id, |rt| rt.outbox.iter().map(|e| e.client_id.clone()).collect());
        assert_eq!(order, ["b-1", "r-1"], "the retry is queued behind the newer message");
        f.advance(LATE_GRACE as u64 + 1); // round 2: its paste went in: LATE_GRACE first
        m.tick();
        // Its Enter goes in first; Claude's hook confirms it (see retrying_a_not_submitted_message_presses_only_enter).
        assert!(f.wait_entered(&id, "r-1"), "wedged: {} {}", f.delivery(&id, "r-1"), f.screen(&id));
        f.hook(&id, json!({"event": "UserPromptSubmit", "prompt_sha": hook::prompt_digest("MENU1\nzz-tail")}));
        assert!(f.ticks_until(|| f.delivery(&id, "r-1") == "delivered"), "wedged: {} {}", f.delivery(&id, "r-1"), f.screen(&id));
        assert_eq!(f.delivery(&id, "b-1"), "pending", "the retry went first");
        // Its Enter opened the dialog again (MENU1): answered on the PC, the turn ends.
        proc.write(b"CLEAR\n").unwrap();
        assert!(f.ticks_until(|| f.state(&id) != "waiting"));
        f.hook(&id, json!({"event": "Stop"}));
        assert!(f.ticks_until(|| f.delivery(&id, "b-1") == "delivered"), "{} {}", f.delivery(&id, "b-1"), f.screen(&id));
        assert!(f.screen(&id).contains("❯ bee two"));
        m.host.kill_all();
    }

    /// FIX6 P2-1 (round-5 P2-B): an Enter Claude never got (the text still in the input box after
    /// CONFIRM_WAIT) holds the queue like a withheld paste does: no other message is tried (no
    /// screen_unclear, no "needs a look" card flapping), close would not type `/exit` behind it,
    /// and its retry presses only Enter (pasted once), then the next message goes.
    #[cfg(unix)]
    #[test]
    fn an_enter_claude_never_got_holds_the_queue_without_a_card_and_its_retry_presses_enter() {
        let f = menu_fixture("printf 'Claude ready\\n'");
        let m = &f.manager;
        let (id, proc) = f.idle_session();
        m.send(&id, &json!({"text": "STUCK one", "client_id": "s-1"})).unwrap();
        assert!(f.wait_screen(&id, "❯ STUCK one"));
        assert!(f.wait_entered(&id, "s-1"));
        f.advance(CONFIRM_WAIT as u64 + 1);
        assert!(f.ticks_until(|| f.delivery(&id, "s-1") == "failed"), "{}", f.delivery(&id, "s-1"));
        assert_eq!(f.rt(&id, |rt| rt.outgoing("s-1").and_then(|e| e.error.clone())).as_deref(), Some("not_submitted"));
        assert_eq!(f.rt(&id, |rt| rt.held.clone()).as_deref(), Some("s-1"));
        assert!(proc.residue(), "close must not type /exit behind it");
        m.send(&id, &json!({"text": "bee two", "client_id": "b-1"})).unwrap();
        for _ in 0..8 {
            f.advance(2);
            m.tick();
            std::thread::sleep(Duration::from_millis(40));
            let s = m.get(&id).unwrap();
            assert_eq!((s["state"].as_str(), s["prompt"].is_null()), (Some("idle"), true), "no card: {s}");
        }
        assert_eq!(f.delivery(&id, "b-1"), "pending");
        assert_eq!(m.message_of(&mut m.inner(), &id, "b-1")["hold"], "unsent_above");
        assert!(!f.screen(&id).contains("bee two"), "{}", f.screen(&id));
        let again = m.send(&id, &json!({"text": "STUCK one", "client_id": "s-1"})).unwrap();
        assert_eq!(again["message"]["delivery"], "pending");
        assert!(f.rt(&id, |rt| rt.outgoing("s-1").is_some_and(|e| e.resubmit)), "Enter only");
        assert!(f.ticks_until(|| f.delivery(&id, "s-1") == "delivered"), "{} {}", f.delivery(&id, "s-1"), f.screen(&id));
        assert_eq!(f.screen(&id).matches("STUCK one").count(), 1, "pasted once: {}", f.screen(&id));
        assert!(f.ticks_until(|| f.delivery(&id, "b-1") == "delivered"), "{} {}", f.delivery(&id, "b-1"), f.screen(&id));
        let screen = f.screen(&id);
        assert!(screen.find("❯ STUCK one").unwrap() < screen.find("❯ bee two").unwrap(), "{screen}");
        m.host.kill_all();
    }

    /// FIX6 P2-1: a draft typed on the PC (not ours) in Claude's input box: a queued message waits
    /// with the steady hold `draft` (never a card, never glued to it), and goes once the box is
    /// empty.
    #[cfg(unix)]
    #[test]
    fn a_draft_typed_on_the_pc_holds_messages_steadily_without_a_card() {
        let f = menu_fixture("printf 'Claude ready\\n'");
        let m = &f.manager;
        let (id, proc) = f.idle_session();
        proc.write(b"typed on pc").unwrap();
        assert!(f.wait_screen(&id, "❯ typed on pc"));
        m.send(&id, &json!({"text": "from phone", "client_id": "p-1"})).unwrap();
        for _ in 0..8 {
            f.advance(2);
            m.tick();
            std::thread::sleep(Duration::from_millis(40));
            let s = m.get(&id).unwrap();
            assert_eq!((s["state"].as_str(), s["prompt"].is_null()), (Some("idle"), true), "no card: {s}");
        }
        assert_eq!(f.delivery(&id, "p-1"), "pending");
        assert_eq!(m.message_of(&mut m.inner(), &id, "p-1")["hold"], "draft");
        assert!(!f.screen(&id).contains("from phone"), "{}", f.screen(&id));
        proc.write(b"\x15").unwrap(); // cleared on the PC
        assert!(f.ticks_until(|| f.delivery(&id, "p-1") == "delivered"), "{} {}", f.delivery(&id, "p-1"), f.screen(&id));
        assert!(f.screen(&id).contains("❯ from phone"));
        m.host.kill_all();
    }

    /// FIX6 P2-2 (round-5 P3): a dialog of the start phase (e.g. "New MCP server found") answered
    /// from the phone goes back to `starting` (the start phase goes on and types the first
    /// message), never `working`. A Stop drops a stale "go back to starting".
    #[cfg(unix)]
    #[test]
    fn answering_a_start_up_dialog_goes_back_to_starting() {
        let f = menu_fixture("cat '{d}/p1.txt'; NODRAW=1");
        let m = &f.manager;
        let home = f.home.to_string_lossy().into_owned();
        let s = m.create(&json!({"cwd": home, "text": "first-message", "client_id": "c-1"})).unwrap();
        let id = s["session"]["id"].as_str().unwrap().to_owned();
        assert!(f.wait_screen(&id, "Esc to cancel"));
        f.hook(&id, json!({"event": "SessionStart", "session_id": id}));
        assert!(f.ticks_until(|| f.state(&id) == "waiting"), "{}", f.state(&id));
        assert_eq!(f.rt(&id, |rt| rt.unclear_from.clone()).as_deref(), Some("starting"));
        let s = m.get(&id).unwrap();
        let rev = s["prompt"]["revision"].as_u64().unwrap();
        let first = s["prompt"]["options"][0]["id"].as_str().unwrap().to_owned();
        assert_eq!(m.choose(&id, &json!({"revision": rev, "option_id": first})).unwrap()["state"], "starting");
        let proc = m.host.get(&pty_name(&id)).unwrap();
        proc.write(b"CLEAR\n").unwrap(); // the dialog is gone: Claude's input box
        assert!(f.ticks_until(|| f.delivery(&id, "c-1") == "delivered"), "{} {}", f.delivery(&id, "c-1"), f.screen(&id));
        assert!(f.ticks_until(|| f.state(&id) == "idle"), "{}", f.state(&id));
        // A stale "go back to starting" is dropped by a Stop.
        {
            let mut inner = m.inner();
            m.runtime(&mut inner, &id).unclear_from = Some("starting".into());
            m.update(&mut inner, &id, vec![("state", json!("waiting")), ("prompt", json!({"kind": "unknown", "title": "x", "lines": [], "options": []}))]);
        }
        f.hook(&id, json!({"event": "Stop"}));
        assert!(f.ticks_until(|| f.state(&id) == "idle"));
        assert!(f.rt(&id, |rt| rt.unclear_from.is_none()));
        for _ in 0..3 {
            f.advance(2);
            m.tick();
        }
        assert_eq!(f.state(&id), "idle");
        m.host.kill_all();
    }

    /// FIX6 P1 (round 5, verified): the same text sent again after an `unconfirmed` copy. The
    /// hook (and the transcript row) is the new message's: it confirms the one being typed, not
    /// the old copy, and the new one is never typed a second time.
    #[cfg(unix)]
    #[test]
    fn the_same_text_sent_again_is_confirmed_once_and_never_typed_twice() {
        let f = menu_fixture("FAKE_NOHOOKS=1; export FAKE_NOHOOKS; printf 'Claude ready\\n'");
        let m = &f.manager;
        let (id, _proc) = f.idle_session();
        m.send(&id, &json!({"text": "yes", "client_id": "y-1"})).unwrap();
        assert!(f.wait_screen(&id, "❯ yes"));
        assert!(f.ticks_until(|| f.rt(&id, |rt| rt.outgoing("y-1").is_some_and(|e| e.typed > 0.0))));
        {
            // y-1 ended unconfirmed (what CONFIRM_WAIT gives when the screen could not tell).
            let mut inner = m.inner();
            let e = m.runtime(&mut inner, &id).outbox.iter_mut().find(|e| e.client_id == "y-1").unwrap();
            e.delivery = "failed";
            e.error = Some("unconfirmed".into());
        }
        m.send(&id, &json!({"text": "yes", "client_id": "y-2"})).unwrap();
        assert!((0..200).any(|_| {
            m.tick();
            std::thread::sleep(Duration::from_millis(25));
            f.screen(&id).matches("❯ yes").count() == 2
        }), "{}", f.screen(&id));
        assert!(f.wait_entered(&id, "y-2"), "{}", f.screen(&id));
        f.hook(&id, json!({"event": "UserPromptSubmit", "prompt_sha": hook::prompt_digest("yes")}));
        f.hook(&id, json!({"event": "Stop"}));
        assert!(f.ticks_until(|| f.delivery(&id, "y-2") == "delivered"), "{}", f.delivery(&id, "y-2"));
        assert_eq!(f.delivery(&id, "y-1"), "failed", "the hook was the new message's");
        f.advance(CONFIRM_WAIT as u64 + 1);
        for _ in 0..6 {
            f.advance(2);
            m.tick();
            std::thread::sleep(Duration::from_millis(30));
        }
        assert_eq!(f.screen(&id).matches("❯ yes").count(), 2, "never typed again: {}", f.screen(&id));
        m.host.kill_all();
    }

    /// FIX6 P1: the transcript side — a typed copy pairs before an older failed copy of the same text.
    #[test]
    fn a_typed_message_pairs_before_an_older_unsure_copy_of_the_same_text() {
        let mut outbox = vec![outgoing("yes", "failed", Some("unconfirmed"), 0), outgoing("yes", "submitting", None, 0)];
        outbox[1].client_id = "c2".into();
        let msgs = vec![json!({"id": "u1", "role": "user", "text": "yes", "seq": 1})];
        assert!(Manager::match_outbox(&mut outbox, &keyed(&msgs)));
        assert_eq!((outbox[0].matched.as_deref(), outbox[1].matched.as_deref()), (None, Some("u1")));
        assert_eq!(outbox[1].delivery, "delivered");
        // With nothing typed, the unsure copy still pairs.
        let mut outbox = vec![outgoing("yes", "failed", Some("unconfirmed"), 0)];
        assert!(Manager::match_outbox(&mut outbox, &keyed(&msgs)));
        assert_eq!(outbox[0].delivery, "delivered");
    }

    /// FIX6 P2-C: a second first message waits until the turn the first one started has ended
    /// (never typed into a running turn while the session is still starting).
    #[cfg(unix)]
    #[test]
    fn a_second_first_message_waits_for_the_first_turn_to_end() {
        let f = menu_fixture("FAKE_NOHOOKS=1; export FAKE_NOHOOKS; printf 'Claude ready\\n'");
        let m = &f.manager;
        let home = f.home.to_string_lossy().into_owned();
        let s = m.create(&json!({"cwd": home, "text": "first one", "client_id": "c-1"})).unwrap();
        let id = s["session"]["id"].as_str().unwrap().to_owned();
        m.send(&id, &json!({"text": "second one", "client_id": "c-2"})).unwrap();
        assert!(f.wait_screen(&id, "Claude ready"));
        f.hook(&id, json!({"event": "SessionStart", "session_id": id}));
        assert!(f.ticks_until(|| f.screen(&id).contains("❯ first one")), "{}", f.screen(&id));
        assert!(f.wait_entered(&id, "c-1"), "{}", f.screen(&id));
        f.hook(&id, json!({"event": "UserPromptSubmit", "prompt_sha": hook::prompt_digest("first one")}));
        assert!(f.ticks_until(|| f.delivery(&id, "c-1") == "delivered"));
        for _ in 0..5 {
            f.advance(2);
            m.tick();
            std::thread::sleep(Duration::from_millis(30));
        }
        assert_eq!(f.delivery(&id, "c-2"), "pending");
        assert!(!f.screen(&id).contains("second one"), "typed into the running turn: {}", f.screen(&id));
        f.hook(&id, json!({"event": "Stop"}));
        assert!(f.ticks_until(|| f.screen(&id).contains("❯ second one")), "{}", f.screen(&id));
        m.host.kill_all();
    }

    /// FIX6 P3: a bash-mode line (`!…`: the box's prompt turns `!`) is submitted and confirmed
    /// once the box lets go of it; a command with no hook (`/compact`) keeps the session working
    /// until Claude's idle composer is back, so the next message waits for it.
    #[cfg(unix)]
    #[test]
    fn bang_lines_submit_and_hookless_commands_keep_the_session_busy() {
        let f = menu_fixture("printf 'Claude ready\\n'");
        let m = &f.manager;
        let (id, proc) = f.idle_session();
        m.send(&id, &json!({"text": "!echo hi", "client_id": "b-1"})).unwrap();
        assert!(f.ticks_until(|| f.delivery(&id, "b-1") == "delivered"), "{} {}", f.delivery(&id, "b-1"), f.screen(&id));
        assert!(f.screen(&id).contains("! echo hi"));
        assert!(f.ticks_until(|| f.state(&id) == "idle"), "{}", f.state(&id));
        m.send(&id, &json!({"text": "/compact", "client_id": "c-1"})).unwrap();
        assert!(f.ticks_until(|| f.delivery(&id, "c-1") == "delivered"), "{} {}", f.delivery(&id, "c-1"), f.screen(&id));
        assert_eq!(f.state(&id), "working");
        m.send(&id, &json!({"text": "after it", "client_id": "a-1"})).unwrap();
        for _ in 0..5 {
            f.advance(2);
            m.tick();
            std::thread::sleep(Duration::from_millis(30));
        }
        assert_eq!(f.state(&id), "working", "{}", f.screen(&id));
        assert_eq!(f.delivery(&id, "a-1"), "pending");
        proc.write(b"CLEAR\n").unwrap(); // compacted: the spinner is gone
        assert!(f.ticks_until(|| f.delivery(&id, "a-1") == "delivered"), "{} {} {}", f.delivery(&id, "a-1"), f.state(&id), f.screen(&id));
        m.host.kill_all();
    }

    /// FIX6 F4: a message confirmed without a transcript row (a slash command) is listed where it
    /// was sent, not below newer transcript messages.
    #[cfg(unix)]
    #[test]
    fn a_confirmed_message_without_a_transcript_row_sorts_by_send_time() {
        let f = fixture();
        let m = &f.manager;
        let (id, _proc) = f.idle_session();
        let transcript = PathBuf::from(m.get(&id).unwrap()["transcript"].as_str().unwrap());
        std::fs::create_dir_all(transcript.parent().unwrap()).unwrap();
        let user = |uuid: &str, ts: &str, text: &str| json!({"type": "user", "uuid": uuid, "timestamp": ts,
            "sessionId": id, "message": {"role": "user", "content": text}}).to_string();
        std::fs::write(&transcript, format!("{}\n{}\n", user("u-1", "2026-11-21T22:00:00Z", "older"),
            user("u-3", "2026-11-21T22:10:00Z", "newer"))).unwrap();
        let sent = m.all_messages(&id).unwrap()[0]["created"].as_f64().unwrap() + 300.0;
        {
            let mut inner = m.inner();
            let now = m.now();
            let mut e = outgoing("/model", "delivered", None, 0);
            (e.client_id, e.typed, e.created, e.changed) = ("slash".into(), sent, sent, now);
            m.runtime(&mut inner, &id).outbox.push(e);
        }
        let all = m.all_messages(&id).unwrap();
        let ids: Vec<&str> = all.iter().map(|x| x["id"].as_str().unwrap()).collect();
        assert_eq!(ids, ["u-1", "client-slash", "u-3"]);
        let key = |x: &Value| (x["seq"].as_i64().unwrap(), x["created"].as_f64().unwrap());
        assert!(key(&all[0]) < key(&all[1]) && key(&all[1]) < key(&all[2]), "the phone's (seq, created) order agrees");
        m.host.kill_all();
    }

    // ------------------------------------------------------------------ FIX7 (round-6 reviews)

    /// Transcript rows the session tests write (Claude's format, as the reader takes it).
    /// Inbox delivery (WP-B): records every post, answers with `reply` (None = Ok).
    struct FakeInbox {
        posts: Mutex<Vec<(String, String)>>,
        reply: Option<super::super::inbox::PostError>,
        /// When set, an Ok post plays Claude taking it into its queue: the `queue-operation`
        /// enqueue record goes into this transcript at once (idle or mid-turn, as Claude does).
        enqueue_to: Mutex<Option<PathBuf>>,
    }

    impl super::super::inbox::Inbox for FakeInbox {
        fn post(&self, socket: &str, token: &str, sid: &str, text: &str, msg_id: &str) -> std::result::Result<(), super::super::inbox::PostError> {
            assert!(super::super::inbox::valid_pipe_name(socket) && token == "tok", "the record's socket and token");
            self.posts.lock().unwrap().push((text.to_owned(), msg_id.to_owned()));
            if let Some(e) = self.reply.clone() {
                return Err(e);
            }
            if let Some(path) = self.enqueue_to.lock().unwrap().as_ref() {
                t_append(path, &json!({"type": "queue-operation", "operation": "enqueue", "timestamp": "2026-11-30T01:22:41.000Z",
                    "sessionId": sid, "content": text}).to_string());
            }
            Ok(())
        }
    }

    /// Ticks (moving the clock `step` s each) until `done`.
    fn ib_until(f: &Fixture, step: u64, done: impl Fn() -> bool) -> bool {
        (0..200).any(|_| {
            f.advance(step);
            f.manager.tick();
            std::thread::sleep(Duration::from_millis(30));
            done()
        })
    }

    /// `cid` left the queue and got its `typed` stamp (posted or typed).
    fn ib_entered(f: &Fixture, id: &str, cid: &str) -> bool {
        ib_until(f, 0, || f.manager.inner().rt.get(id).and_then(|rt| rt.outgoing(cid)).is_some_and(|e| e.delivery != "pending" && e.typed > 0.0))
    }

    /// An idle phone chat with a live hook record and a fake inbox.
    fn inbox_session(f: &Fixture, reply: Option<super::super::inbox::PostError>) -> (String, Arc<FakeInbox>) {
        use super::super::registry::{HookRegistry, tests::{Procs, rec}};
        let fake = Arc::new(FakeInbox { posts: Mutex::new(Vec::new()), reply, enqueue_to: Mutex::new(None) });
        let registry = Arc::new(HookRegistry::new(f.root.parent().unwrap().join("records")));
        let procs = Arc::new(Procs(HashMap::from([(4242, 77)])));
        f.manager.set_inbox(super::super::inbox::InboxLink { inbox: fake.clone(), registry: registry.clone(), procs });
        let home = f.home.to_string_lossy().into_owned();
        let id = f.manager.create(&json!({"cwd": home})).unwrap()["session"]["id"].as_str().unwrap().to_owned();
        assert!(f.wait_screen(&id, "Claude ready"));
        f.hook(&id, json!({"event": "SessionStart", "session_id": id}));
        assert!(f.tick_until(&id, "idle"));
        let sid = f.manager.inner().reg.get(&id).unwrap()["sid"].as_str().unwrap().to_owned();
        let mut r = rec(&sid, 4242, Some(77), None);
        r.chat_id = Some(id.clone());
        registry.write(&r).unwrap();
        (id, fake)
    }

    // WP-B (1): a phone message to a chat with a live hook record goes through the inbox, posted
    // once with its client id, never typed, and turns delivered only on its transcript row (the
    // peer record Claude writes for it, unwrapped by transcript.rs).
    #[test]
    fn inbox_message_is_posted_not_typed_and_delivered_by_its_transcript_row() {
        let f = fixture();
        let m = &f.manager;
        let (id, inbox) = inbox_session(&f, None);
        m.send(&id, &json!({"text": "build it please", "client_id": "ib-1"})).unwrap();
        assert!(ib_entered(&f, &id, "ib-1"));
        assert_eq!(*inbox.posts.lock().unwrap(), [("build it please".to_owned(), "ib-1".to_owned())]);
        for _ in 0..5 {
            m.tick();
            std::thread::sleep(Duration::from_millis(30));
        }
        assert_eq!(f.delivery(&id, "ib-1"), "pending", "not delivered before its transcript row");
        assert!(!f.screen(&id).contains("build it please"), "never typed: {}", f.screen(&id));
        let transcript = PathBuf::from(m.get(&id).unwrap()["transcript"].as_str().unwrap());
        let row = json!({"type": "user", "uuid": "u-ib1", "timestamp": "2026-11-21T22:00:00Z", "isMeta": true,
            "promptSource": "system", "turnOrigin": "peer", "origin": {"kind": "peer", "from": "pc-agent"},
            "message": {"role": "user", "content": "Another Claude session sent a message:\nbuild it please\n\nThis came from another Claude session — not typed by your user."}});
        t_append(&transcript, &row.to_string());
        assert!(f.wait_delivery(&id, "ib-1", "delivered"), "{}", f.delivery(&id, "ib-1"));
        assert_eq!(inbox.posts.lock().unwrap().len(), 1);
        m.host.kill_all();
    }

    // WP-B (3): slash commands and `!bash` are run only when typed: never posted.
    #[test]
    fn a_slash_command_with_a_record_is_not_posted() {
        let f = fixture();
        let m = &f.manager;
        let (id, inbox) = inbox_session(&f, None);
        m.send(&id, &json!({"text": "/compact", "client_id": "ib-3"})).unwrap();
        m.send(&id, &json!({"text": "!dir", "client_id": "ib-3b"})).unwrap();
        for _ in 0..15 {
            m.tick();
            std::thread::sleep(Duration::from_millis(30));
        }
        assert!(inbox.posts.lock().unwrap().is_empty(), "{:?}", inbox.posts.lock().unwrap());
        m.host.kill_all();
    }

    // WP-B (5): a post that may have gone out (`Unknown`) with no transcript row within the
    // confirm window fails `unconfirmed` and is never posted (or typed) again by itself.
    #[test]
    fn an_unknown_post_without_its_row_turns_unconfirmed_and_is_not_posted_again() {
        let f = fixture();
        let m = &f.manager;
        let (id, inbox) = inbox_session(&f, Some(super::super::inbox::PostError::Unknown("write timeout".into())));
        m.send(&id, &json!({"text": "maybe sent", "client_id": "ib-5"})).unwrap();
        assert!(ib_entered(&f, &id, "ib-5"));
        f.advance(CONFIRM_WAIT as u64 + 1);
        assert!(ib_until(&f, 2, || f.delivery(&id, "ib-5") == "failed"), "{}", f.delivery(&id, "ib-5"));
        let all = m.all_messages(&id).unwrap();
        assert_eq!(all.iter().find(|x| x["client_id"] == "ib-5").unwrap()["error"], "unconfirmed");
        for _ in 0..10 {
            m.tick();
            std::thread::sleep(Duration::from_millis(30));
        }
        assert_eq!(inbox.posts.lock().unwrap().len(), 1, "never posted again");
        assert!(!f.screen(&id).contains("maybe sent"), "never typed");
        m.host.kill_all();
    }

    /// An inbox chat in the middle of a turn (UserPromptSubmit came, no Stop yet).
    fn inbox_working(f: &Fixture, reply: Option<super::super::inbox::PostError>) -> (String, Arc<FakeInbox>, PathBuf) {
        let (id, inbox) = inbox_session(f, reply);
        let transcript = PathBuf::from(f.manager.get(&id).unwrap()["transcript"].as_str().unwrap());
        t_append(&transcript, &t_user(&id, "u-turn", "2026-11-30T01:22:00Z", "run the long job"));
        *inbox.enqueue_to.lock().unwrap() = Some(transcript.clone());
        f.hook(&id, json!({"event": "UserPromptSubmit", "session_id": id}));
        assert!(f.tick_until(&id, "working"));
        (id, inbox, transcript)
    }

    // inbox-now (1): a phone message to a working chat is posted at once (Claude queues it like a
    // message typed mid-turn), confirmed by its enqueue record while the turn still runs, and the
    // next one follows right behind it. Claude takes it at a tool boundary as a `queued_command`
    // attachment: it pairs with that row (one message, with its client id). Nothing is typed.
    #[test]
    fn inbox_now_a_message_goes_in_mid_turn_without_waiting_for_idle() {
        let f = fixture();
        let m = &f.manager;
        let (id, inbox, transcript) = inbox_working(&f, None);
        m.send(&id, &json!({"text": "also check the logs", "client_id": "in-1"})).unwrap();
        assert!(f.wait_delivery(&id, "in-1", "delivered"), "{}", f.delivery(&id, "in-1"));
        assert_eq!(f.state(&id), "working", "the turn still runs: it did not wait for idle");
        m.send(&id, &json!({"text": "and the tests", "client_id": "in-2"})).unwrap();
        assert!(f.wait_delivery(&id, "in-2", "delivered"), "{}", f.delivery(&id, "in-2"));
        assert_eq!(f.state(&id), "working");
        let posts: Vec<String> = inbox.posts.lock().unwrap().iter().map(|(t, _)| t.clone()).collect();
        assert_eq!(posts, ["also check the logs", "and the tests"], "once each, in order");
        assert!(!f.screen(&id).contains("also check the logs"), "never typed: {}", f.screen(&id));
        let queued = json!({"type": "attachment", "uuid": "q-in1", "timestamp": "2026-11-30T01:22:51.690Z", "sessionId": id,
            "attachment": {"type": "queued_command", "prompt": "also check the logs", "commandMode": "prompt", "isMeta": true,
                           "origin": {"kind": "peer", "from": "pc-agent", "selfSent": true}}});
        t_append(&transcript, &queued.to_string());
        let paired = ib_until(&f, 0, || {
            let all = m.all_messages(&id).unwrap();
            all.iter().filter(|x| x["text"] == "also check the logs").count() == 1
                && all.iter().any(|x| x["id"] == "q-in1" && x["client_id"] == "in-1")
        });
        assert!(paired, "{:?}", m.all_messages(&id).unwrap());
        m.host.kill_all();
    }

    // inbox-now (2): a slash command is typed, never posted, so it still waits for Claude to be
    // idle (never typed into a running turn).
    #[test]
    fn inbox_now_a_command_still_waits_for_idle() {
        let f = fixture();
        let m = &f.manager;
        let (id, inbox, _) = inbox_working(&f, None);
        m.send(&id, &json!({"text": "/compact", "client_id": "in-3"})).unwrap();
        for _ in 0..15 {
            m.tick();
            std::thread::sleep(Duration::from_millis(30));
        }
        assert_eq!(f.delivery(&id, "in-3"), "pending");
        assert!(!f.screen(&id).contains("/compact"), "not typed into the turn: {}", f.screen(&id));
        f.hook(&id, json!({"event": "Stop"}));
        assert!(f.tick_until(&id, "idle"));
        // Typing needs Claude's input box on screen: the unix fake draws one, the Windows one
        // (plain cmd) does not.
        #[cfg(unix)]
        assert!(ib_until(&f, 0, || f.screen(&id).contains("/compact")), "typed once idle: {}", f.screen(&id));
        assert!(inbox.posts.lock().unwrap().is_empty(), "{:?}", inbox.posts.lock().unwrap());
        m.host.kill_all();
    }

    // inbox-now (3): a post refused mid-turn (`Unsent`: surely not delivered) is not typed into
    // the turn: it waits for idle, then is typed exactly once.
    #[test]
    fn inbox_now_a_refused_mid_turn_post_is_typed_only_once_idle() {
        let f = fixture();
        let m = &f.manager;
        let (id, inbox, _) = inbox_working(&f, Some(super::super::inbox::PostError::Unsent("connect: refused".into())));
        m.send(&id, &json!({"text": "type me later", "client_id": "in-4"})).unwrap();
        assert!(ib_until(&f, 0, || !inbox.posts.lock().unwrap().is_empty()), "tried the inbox first");
        for _ in 0..15 {
            m.tick();
            std::thread::sleep(Duration::from_millis(30));
        }
        assert_eq!(f.delivery(&id, "in-4"), "pending");
        assert!(!f.screen(&id).contains("type me later"), "not typed into the turn: {}", f.screen(&id));
        let tries = inbox.posts.lock().unwrap().len();
        assert_eq!(tries, 1, "a refusing inbox is not hammered mid-turn");
        f.hook(&id, json!({"event": "Stop"}));
        assert!(f.tick_until(&id, "idle"));
        #[cfg(unix)]
        {
            assert!(ib_until(&f, 0, || f.screen(&id).contains("type me later")), "typed once idle: {}", f.screen(&id));
            let screen = f.screen(&id);
            assert_eq!(screen.matches("type me later").count(), 1, "typed once: {screen}");
        }
        m.host.kill_all();
    }

    // inbox-now (4): the enqueue record alone confirms a posted message (no user row yet, no
    // hook): delivered, not `unconfirmed` after the confirm window.
    #[test]
    fn inbox_now_an_enqueue_record_confirms_a_post() {
        let f = fixture();
        let m = &f.manager;
        let (id, _inbox) = inbox_session(&f, None);
        let transcript = PathBuf::from(m.get(&id).unwrap()["transcript"].as_str().unwrap());
        *_inbox.enqueue_to.lock().unwrap() = Some(transcript);
        m.send(&id, &json!({"text": "queued for later", "client_id": "in-5"})).unwrap();
        assert!(f.wait_delivery(&id, "in-5", "delivered"), "{}", f.delivery(&id, "in-5"));
        f.advance(CONFIRM_WAIT as u64 + 1);
        for _ in 0..5 {
            m.tick();
            std::thread::sleep(Duration::from_millis(30));
        }
        assert_eq!(f.delivery(&id, "in-5"), "delivered");
        m.host.kill_all();
    }

    // stop-live: after the phone's stop (Esc) Claude holds inbox posts until a prompt is typed in
    // its box (measured on pc, 2026-12-05): the next message is never posted; it waits for idle
    // and is typed (which also releases the hold).
    #[test]
    fn after_a_phone_stop_the_next_message_is_typed_not_posted() {
        let f = fixture();
        let m = &f.manager;
        let (id, inbox, _) = inbox_working(&f, None);
        m.interrupt(&id).unwrap();
        m.send(&id, &json!({"text": "after the stop", "client_id": "ps-1"})).unwrap();
        for _ in 0..15 {
            m.tick();
            std::thread::sleep(Duration::from_millis(30));
        }
        assert_eq!(f.delivery(&id, "ps-1"), "pending", "waits for idle, not posted mid-turn");
        f.hook(&id, json!({"event": "Stop"}));
        assert!(f.tick_until(&id, "idle"));
        #[cfg(unix)]
        assert!(ib_until(&f, 0, || f.screen(&id).contains("after the stop")), "typed once idle: {}", f.screen(&id));
        #[cfg(not(unix))]
        for _ in 0..15 {
            m.tick();
            std::thread::sleep(Duration::from_millis(30));
        }
        assert!(inbox.posts.lock().unwrap().is_empty(), "never posted after the stop: {:?}", inbox.posts.lock().unwrap());
        m.host.kill_all();
    }

    fn t_user(id: &str, uuid: &str, ts: &str, text: &str) -> String {
        json!({"type": "user", "uuid": uuid, "timestamp": ts, "sessionId": id,
               "message": {"role": "user", "content": text}}).to_string()
    }
    fn t_turn_end(id: &str, uuid: &str, ts: &str) -> String {
        let a = json!({"type": "assistant", "uuid": uuid, "timestamp": ts, "sessionId": id,
            "message": {"id": format!("m-{uuid}"), "role": "assistant", "model": "claude-x",
                        "content": [{"type": "text", "text": "ok"}], "stop_reason": "end_turn"}});
        let s = json!({"type": "system", "subtype": "turn_duration", "uuid": format!("sy-{uuid}"), "timestamp": ts});
        format!("{a}\n{s}")
    }
    fn t_append(path: &Path, rows: &str) {
        std::fs::create_dir_all(path.parent().unwrap()).unwrap();
        let mut f = std::fs::OpenOptions::new().create(true).append(true).open(path).unwrap();
        std::io::Write::write_all(&mut f, format!("{rows}\n").as_bytes()).unwrap();
    }

    /// FIX7 P1-A (Opus round 6, regression of fix6): a first message's turn while a second first
    /// message waits. The start phase ends when that turn starts (`working`), so the turn's
    /// permission dialog reaches the phone (the Notification hook and the screen check); the
    /// second message is not typed into the turn, and goes once Claude is idle.
    #[cfg(unix)]
    #[test]
    fn fix7_p1a_a_first_turn_dialog_shows_while_a_second_first_message_waits() {
        let f = menu_fixture("FAKE_NOHOOKS=1; export FAKE_NOHOOKS; printf 'Claude ready\\n'");
        let m = &f.manager;
        let home = f.home.to_string_lossy().into_owned();
        let s = m.create(&json!({"cwd": home, "text": "first one", "client_id": "c-1"})).unwrap();
        let id = s["session"]["id"].as_str().unwrap().to_owned();
        m.send(&id, &json!({"text": "second one", "client_id": "c-2"})).unwrap();
        assert!(f.wait_screen(&id, "Claude ready"));
        f.hook(&id, json!({"event": "SessionStart", "session_id": id}));
        assert!(f.ticks_until(|| f.screen(&id).contains("❯ first one")), "{}", f.screen(&id));
        assert!(f.wait_entered(&id, "c-1"), "{}", f.screen(&id));
        f.hook(&id, json!({"event": "UserPromptSubmit", "prompt_sha": hook::prompt_digest("first one")}));
        assert!(f.ticks_until(|| f.delivery(&id, "c-1") == "delivered"));
        assert_eq!(f.state(&id), "working", "the start phase ended with the first turn");
        let proc = m.host.get(&pty_name(&id)).unwrap();
        proc.write(b"MENU1\n").unwrap();
        assert!(f.wait_screen(&id, "Esc to cancel"), "{}", f.screen(&id));
        f.hook(&id, json!({"event": "Notification", "notification_type": "permission_prompt", "message": "Claude needs your permission to use Bash"}));
        assert!(f.ticks_until(|| f.state(&id) == "waiting"), "{}", f.state(&id));
        let s = m.get(&id).unwrap();
        assert!(s["prompt"].is_object(), "the dialog reached the phone: {s}");
        assert_eq!(f.delivery(&id, "c-2"), "pending");
        proc.write(b"CLEAR\n").unwrap(); // answered on the PC: the turn goes on
        assert!(f.ticks_until(|| f.state(&id) == "working"), "{}", f.state(&id));
        for _ in 0..4 {
            f.advance(2);
            m.tick();
            std::thread::sleep(Duration::from_millis(40));
        }
        assert!(!f.screen(&id).contains("second one"), "never typed into the running turn: {}", f.screen(&id));
        assert_eq!(f.delivery(&id, "c-2"), "pending");
        f.hook(&id, json!({"event": "Stop"}));
        assert!(f.ticks_until(|| f.screen(&id).contains("❯ second one")), "{} {}", f.state(&id), f.screen(&id));
        assert!(f.wait_entered(&id, "c-2"), "{}", f.screen(&id));
        f.hook(&id, json!({"event": "UserPromptSubmit", "prompt_sha": hook::prompt_digest("second one")}));
        assert!(f.ticks_until(|| f.delivery(&id, "c-2") == "delivered"), "{}", f.delivery(&id, "c-2"));
        m.host.kill_all();
    }

    /// FIX7 P2-B (Opus) = adversarial P2-1: a draft typed on the PC during the first turn while a
    /// second first message waits. Once the box is cleared on the PC the message goes (it never
    /// wedges in `starting` with the draft hold).
    #[cfg(unix)]
    #[test]
    fn fix7_p2b_a_pc_draft_during_the_first_turn_clears_and_the_next_first_message_goes() {
        let f = menu_fixture("FAKE_NOHOOKS=1; export FAKE_NOHOOKS; printf 'Claude ready\\n'");
        let m = &f.manager;
        let home = f.home.to_string_lossy().into_owned();
        let s = m.create(&json!({"cwd": home, "text": "first one", "client_id": "c-1"})).unwrap();
        let id = s["session"]["id"].as_str().unwrap().to_owned();
        m.send(&id, &json!({"text": "second one", "client_id": "c-2"})).unwrap();
        assert!(f.wait_screen(&id, "Claude ready"));
        f.hook(&id, json!({"event": "SessionStart", "session_id": id}));
        assert!(f.ticks_until(|| f.screen(&id).contains("❯ first one")), "{}", f.screen(&id));
        assert!(f.wait_entered(&id, "c-1"), "{}", f.screen(&id));
        f.hook(&id, json!({"event": "UserPromptSubmit", "prompt_sha": hook::prompt_digest("first one")}));
        assert!(f.ticks_until(|| f.delivery(&id, "c-1") == "delivered"));
        let proc = m.host.get(&pty_name(&id)).unwrap();
        proc.write(b"typed on pc").unwrap();
        assert!(f.wait_screen(&id, "❯ typed on pc"));
        f.hook(&id, json!({"event": "Stop"}));
        assert!(f.ticks_until(|| f.rt(&id, |rt| rt.draft)), "draft never set: {} {}", f.state(&id), f.screen(&id));
        assert_eq!(m.message_of(&mut m.inner(), &id, "c-2")["hold"], "draft");
        assert!(!f.screen(&id).contains("second one"));
        proc.write(b"\x15").unwrap(); // cleared on the PC
        assert!(f.ticks_until(|| f.screen(&id).contains("❯ second one")),
                "WEDGED: state={} draft={} {}", f.state(&id), f.rt(&id, |rt| rt.draft), f.screen(&id));
        assert!(f.wait_entered(&id, "c-2"), "{}", f.screen(&id));
        f.hook(&id, json!({"event": "UserPromptSubmit", "prompt_sha": hook::prompt_digest("second one")}));
        assert!(f.ticks_until(|| f.delivery(&id, "c-2") == "delivered"), "{}", f.delivery(&id, "c-2"));
        m.host.kill_all();
    }

    /// FIX7 P2-B, the start-phase half: a draft typed on the PC while the session is still
    /// `starting` (a first message that started no turn: a slash command) holds the next first
    /// message; the start phase itself sees the box empty again and lets it go.
    #[cfg(unix)]
    #[test]
    fn fix7_p2b_a_pc_draft_while_still_starting_clears_on_an_empty_box() {
        let f = menu_fixture("FAKE_NOHOOKS=1; export FAKE_NOHOOKS; printf 'Claude ready\\n'");
        let m = &f.manager;
        let home = f.home.to_string_lossy().into_owned();
        let s = m.create(&json!({"cwd": home, "text": "/xyz", "client_id": "c-1"})).unwrap();
        let id = s["session"]["id"].as_str().unwrap().to_owned();
        m.send(&id, &json!({"text": "second one", "client_id": "c-2"})).unwrap();
        assert!(f.wait_screen(&id, "Claude ready"));
        f.hook(&id, json!({"event": "SessionStart", "session_id": id}));
        // The tick that hands the first messages over kicks the pump; no tick until it typed c-1.
        assert!(f.ticks_until(|| f.rt(&id, |rt| rt.start_pump)));
        let typed = (0..200).any(|_| {
            std::thread::sleep(Duration::from_millis(10));
            f.rt(&id, |rt| rt.outgoing("c-1").is_some_and(|e| e.typed > 0.0))
        });
        assert!(typed, "{}", f.screen(&id));
        let proc = m.host.get(&pty_name(&id)).unwrap();
        proc.write(b"typed on pc").unwrap();
        assert!(f.wait_screen(&id, "❯ typed on pc"));
        assert!(f.ticks_until(|| f.rt(&id, |rt| rt.draft)), "draft never set: {} {}", f.state(&id), f.screen(&id));
        assert_eq!(f.delivery(&id, "c-1"), "delivered", "the box let go of the slash command");
        assert_eq!(f.state(&id), "starting");
        assert!(!f.screen(&id).contains("second one"));
        proc.write(b"\x15").unwrap(); // cleared on the PC
        assert!(f.ticks_until(|| f.screen(&id).contains("❯ second one")),
                "WEDGED: state={} draft={} {}", f.state(&id), f.rt(&id, |rt| rt.draft), f.screen(&id));
        assert!(f.wait_entered(&id, "c-2"), "{}", f.screen(&id));
        f.hook(&id, json!({"event": "UserPromptSubmit", "prompt_sha": hook::prompt_digest("second one")}));
        assert!(f.ticks_until(|| f.delivery(&id, "c-2") == "delivered"), "{}", f.delivery(&id, "c-2"));
        m.host.kill_all();
    }

    /// FIX7 P3-C (Opus) = adversarial P3-1: the first message's transcript row is read (by the
    /// pump a phone send kicks) before its UserPromptSubmit hook: the turn started all the same,
    /// so the next message is not typed into it. With no hooks at all, the transcript alone
    /// ends the start phase (`working`) and its turn end lets the next message go.
    #[cfg(unix)]
    #[test]
    fn fix7_p3c_a_first_messages_transcript_row_starts_its_turn_even_before_the_hook() {
        let f = menu_fixture("FAKE_NOHOOKS=1; export FAKE_NOHOOKS; printf 'Claude ready\\n'");
        let m = &f.manager;
        let home = f.home.to_string_lossy().into_owned();
        let s = m.create(&json!({"cwd": home, "text": "first one", "client_id": "c-1"})).unwrap();
        let id = s["session"]["id"].as_str().unwrap().to_owned();
        assert!(f.wait_screen(&id, "Claude ready"));
        f.hook(&id, json!({"event": "SessionStart", "session_id": id}));
        assert!(f.ticks_until(|| f.screen(&id).contains("❯ first one")), "{}", f.screen(&id));
        let transcript = PathBuf::from(m.get(&id).unwrap()["transcript"].as_str().unwrap());
        assert!(f.wait_entered(&id, "c-1"), "{}", f.screen(&id));
        f.hook(&id, json!({"event": "UserPromptSubmit", "prompt_sha": hook::prompt_digest("first one")}));
        t_append(&transcript, &t_user(&id, "u-1", "2026-11-21T22:00:00Z", "first one"));
        m.send(&id, &json!({"text": "second one", "client_id": "c-2"})).unwrap(); // kicks the pump, no tick
        let typed = (0..80).any(|_| {
            std::thread::sleep(Duration::from_millis(25));
            f.screen(&id).contains("❯ second one")
        });
        assert!(!typed, "second message typed into the running first turn: {}", f.screen(&id));
        assert_eq!((f.state(&id).as_str(), f.delivery(&id, "c-1").as_str()), ("working", "delivered"));
        m.host.kill_all();

        // No hooks at all (only SessionStart): the transcript drives it.
        let f = menu_fixture("FAKE_NOHOOKS=1; export FAKE_NOHOOKS; printf 'Claude ready\\n'");
        let m = &f.manager;
        let home = f.home.to_string_lossy().into_owned();
        let s = m.create(&json!({"cwd": home, "text": "first one", "client_id": "c-1"})).unwrap();
        let id = s["session"]["id"].as_str().unwrap().to_owned();
        m.send(&id, &json!({"text": "second one", "client_id": "c-2"})).unwrap();
        assert!(f.wait_screen(&id, "Claude ready"));
        f.hook(&id, json!({"event": "SessionStart", "session_id": id}));
        assert!(f.ticks_until(|| f.screen(&id).contains("❯ first one")), "{}", f.screen(&id));
        let transcript = PathBuf::from(m.get(&id).unwrap()["transcript"].as_str().unwrap());
        t_append(&transcript, &t_user(&id, "u-1", "2026-11-21T22:00:00Z", "first one"));
        assert!(f.ticks_until(|| f.state(&id) == "working"), "{}", f.state(&id));
        assert_eq!(f.delivery(&id, "c-1"), "delivered");
        for _ in 0..4 {
            f.advance(2);
            m.tick();
            std::thread::sleep(Duration::from_millis(40));
        }
        assert!(!f.screen(&id).contains("second one"), "{}", f.screen(&id));
        t_append(&transcript, &t_turn_end(&id, "a-1", "2026-11-21T22:00:05Z"));
        assert!(f.ticks_until(|| f.screen(&id).contains("❯ second one")), "{} {}", f.state(&id), f.screen(&id));
        m.host.kill_all();
    }

    /// FIX7 P3-D (Opus) = adversarial P3-2: a confirmed message with no transcript row shares the
    /// seq of the transcript message before it. A page never starts inside such a run (paging by
    /// `seq < oldest` would drop the rest for good), the live event of that message carries the
    /// same seq as the snapshot, and the rows below the transcript never reuse its last seq.
    #[cfg(unix)]
    #[test]
    fn fix7_p3d_pages_never_split_a_seq_and_live_events_agree_with_snapshots() {
        let f = fixture();
        let m = &f.manager;
        let (id, _proc) = f.idle_session();
        let transcript = PathBuf::from(m.get(&id).unwrap()["transcript"].as_str().unwrap());
        t_append(&transcript, &format!("{}\n{}", t_user(&id, "u-1", "2026-11-21T22:00:00Z", "older"),
                                       t_user(&id, "u-3", "2026-11-21T22:10:00Z", "newer")));
        m.tick(); // the monitor reads the transcript (live events use its readers)
        let sent = m.all_messages(&id).unwrap()[0]["created"].as_f64().unwrap() + 300.0;
        {
            let mut inner = m.inner();
            let now = m.now();
            let mut e = outgoing("/model", "delivered", None, 0);
            (e.client_id, e.typed, e.created, e.changed) = ("slash".into(), sent, sent, now);
            m.runtime(&mut inner, &id).outbox.push(e);
            let mut q = outgoing("queued", "pending", None, 0);
            (q.client_id, q.created, q.changed) = ("q-1".into(), now, now);
            q.floor_sid = None;
            m.runtime(&mut inner, &id).outbox.push(q);
        }
        let all = m.all_messages(&id).unwrap();
        let ids: Vec<&str> = all.iter().map(|x| x["id"].as_str().unwrap()).collect();
        assert_eq!(ids, ["u-1", "client-slash", "u-3", "client-q-1"]);
        let seqs: Vec<i64> = all.iter().map(|x| x["seq"].as_i64().unwrap()).collect();
        assert_eq!(seqs[0], seqs[1], "placed: the seq of the message before it");
        assert!(seqs[3] > seqs[2], "below the transcript: never its last seq ({seqs:?})");
        for (cid, i) in [("slash", 1), ("q-1", 3)] {
            let live = m.message_of(&mut m.inner(), &id, cid);
            assert_eq!((&live["seq"], &live["created"]), (&all[i]["seq"], &all[i]["created"]), "live event of {cid} = snapshot");
        }
        // The phone pages back with `before` = the oldest seq it has: every message arrives once.
        for limit in 1..=4 {
            let mut got: Vec<String> = Vec::new();
            let mut before = None;
            for _ in 0..10 {
                let page = m.snapshot(&id, limit, before).unwrap();
                let msgs = page["messages"].as_array().unwrap().clone();
                got.extend(msgs.iter().map(|x| x["id"].as_str().unwrap().to_owned()));
                if page["has_more"] != true {
                    break;
                }
                before = msgs.iter().filter_map(|x| x["seq"].as_i64()).min();
            }
            got.sort();
            assert_eq!(got, ["client-q-1", "client-slash", "u-1", "u-3"], "limit {limit}");
        }
        m.host.kill_all();
    }

    /// FIX7 P3-E (Opus): a retry tapped for a `not_submitted` message just before Claude's late
    /// UserPromptSubmit hook (or transcript row) for the earlier copy arrives: that copy reached
    /// Claude, so the retry is settled as delivered and never typed (or Entered) a second time.
    #[cfg(unix)]
    #[test]
    fn fix7_p3e_a_late_hook_or_row_after_a_retry_tap_settles_it_without_typing_again() {
        let f = menu_fixture("printf 'Claude ready\\n'");
        let m = &f.manager;
        let (id, proc) = f.idle_session();
        let fail = |text: &str, cid: &str| {
            m.send(&id, &json!({"text": text, "client_id": cid})).unwrap();
            assert!(f.wait_screen(&id, &format!("❯ {text}")));
            assert!(f.wait_entered(&id, cid));
            f.advance(CONFIRM_WAIT as u64 + 1);
            assert!(f.ticks_until(|| f.delivery(&id, cid) == "failed"), "{}", f.delivery(&id, cid));
            assert_eq!(f.rt(&id, |rt| rt.outgoing(cid).and_then(|e| e.error.clone())).as_deref(), Some("not_submitted"));
        };
        // 1. The text is still in the box: the retry would press Enter; the late hook comes first.
        fail("STUCK one", "s-1");
        let again = m.send(&id, &json!({"text": "STUCK one", "client_id": "s-1"})).unwrap();
        assert_eq!(again["message"]["delivery"], "pending");
        f.hook(&id, json!({"event": "UserPromptSubmit", "prompt_sha": hook::prompt_digest("STUCK one")}));
        assert!(f.ticks_until(|| f.delivery(&id, "s-1") == "delivered"), "{}", f.delivery(&id, "s-1"));
        for _ in 0..4 {
            f.advance(2);
            m.tick();
            std::thread::sleep(Duration::from_millis(40));
        }
        assert!(matches!(classify(&proc.capture(SCREEN), None), Screen::Input(t) if input_shows(&t, "STUCK one")),
                "no second Enter: {}", f.screen(&id));
        assert!(f.rt(&id, |rt| rt.held.is_none()) && !proc.residue());
        proc.write(b"\x15").unwrap();
        f.hook(&id, json!({"event": "Stop"}));
        assert!(f.ticks_until(|| f.state(&id) == "idle"));
        // 2. The box was emptied (Claude took it): the retry would paste it whole; the earlier
        // copy's transcript row comes first.
        fail("STUCK two", "s-2");
        proc.write(b"\x15").unwrap();
        assert!(f.ticks_until(|| f.rt(&id, |rt| rt.held.is_none())), "the empty box settles the hold");
        m.send(&id, &json!({"text": "STUCK two", "client_id": "s-2"})).unwrap();
        let transcript = PathBuf::from(m.get(&id).unwrap()["transcript"].as_str().unwrap());
        t_append(&transcript, &t_user(&id, "u-2", "2026-11-21T22:00:00Z", "STUCK two"));
        assert!(f.ticks_until(|| f.delivery(&id, "s-2") == "delivered"), "{}", f.delivery(&id, "s-2"));
        for _ in 0..4 {
            f.advance(2);
            m.tick();
            std::thread::sleep(Duration::from_millis(40));
        }
        assert!(!f.screen(&id).contains("STUCK two"), "never pasted again: {}", f.screen(&id));
        let all = m.all_messages(&id).unwrap();
        assert_eq!(all.iter().filter(|x| x["text"] == "STUCK two").count(), 1, "shown once (paired): {all:?}");
        m.host.kill_all();
    }

    /// FIX8 N1 (Opus round 7): a sighting of a text (hook or transcript row) that already
    /// confirmed another message (the same text sent again as a new message) never settles a
    /// retry of an older failed copy: the retry is typed.
    #[cfg(unix)]
    #[test]
    fn fix8_n1_a_sighting_claimed_by_another_message_never_settles_a_retry() {
        for hooks in [true, false] {
            let f = menu_fixture(if hooks { "printf 'Claude ready\\n'" } else { "FAKE_NOHOOKS=1; export FAKE_NOHOOKS; printf 'Claude ready\\n'" });
            let m = &f.manager;
            let (id, proc) = f.idle_session();
            let transcript = PathBuf::from(m.get(&id).unwrap()["transcript"].as_str().unwrap());
            // (1.9.0 review F1, round 2: a retry is typed only on a transcript read whole, which
            // needs the file.)
            t_append(&transcript, "");
            let typed = |cid: &str| (0..200).any(|_| {
                std::thread::sleep(Duration::from_millis(10));
                f.rt(&id, |rt| rt.outgoing(cid).is_some_and(|e| e.typed > 0.0 && e.delivery != "pending"))
            });
            // c-1 fails `not_submitted` (its Enter is lost) and the box is cleared.
            m.send(&id, &json!({"text": "STUCK yes", "client_id": "c-1"})).unwrap();
            assert!(f.wait_screen(&id, "❯ STUCK yes"));
            assert!(f.wait_entered(&id, "c-1"));
            f.advance(CONFIRM_WAIT as u64 + 1);
            assert!(f.ticks_until(|| f.delivery(&id, "c-1") == "failed"), "{}", f.delivery(&id, "c-1"));
            proc.write(b"\x15").unwrap();
            assert!(f.ticks_until(|| f.rt(&id, |rt| rt.held.is_none())));
            // The same text sent again as a new message: typed, Claude takes it (its hook, or
            // its transcript row and turn end).
            m.send(&id, &json!({"text": "STUCK yes", "client_id": "c-2"})).unwrap();
            assert!(typed("c-2"), "{}", f.screen(&id));
            if !hooks {
                std::thread::sleep(Duration::from_millis(200));
                t_append(&transcript, &t_user(&id, "u-2", "2026-11-21T22:00:00Z", "STUCK yes"));
                t_append(&transcript, &t_turn_end(&id, "a-2", "2026-11-21T22:00:01Z"));
            }
            assert!(f.ticks_until(|| f.delivery(&id, "c-2") == "delivered" && f.state(&id) == "idle"),
                    "{} {}", f.delivery(&id, "c-2"), f.state(&id));
            // The retry of c-1: that sighting was c-2's, so c-1 is typed (after LATE_GRACE).
            m.send(&id, &json!({"text": "STUCK yes", "client_id": "c-1"})).unwrap();
            assert!(f.ticks_until(|| f.rt(&id, |rt| rt.outgoing("c-1").is_some_and(|e| e.typed > 0.0)) || f.delivery(&id, "c-1") == "delivered"));
            if !hooks {
                std::thread::sleep(Duration::from_millis(200));
                t_append(&transcript, &t_user(&id, "u-1", "2026-11-21T22:00:02Z", "STUCK yes"));
            }
            assert!(f.ticks_until(|| f.delivery(&id, "c-1") == "delivered"), "{}", f.delivery(&id, "c-1"));
            for _ in 0..3 {
                f.advance(2);
                m.tick();
                std::thread::sleep(Duration::from_millis(40));
            }
            let screen = f.screen(&id);
            assert_eq!(screen.matches("❯ STUCK yes").count(), 2, "hooks={hooks}: the retry was typed: {screen}");
            m.host.kill_all();
        }
    }

    /// Round 8 F1: a picker (a slash command's menu, e.g. `/model`) that a first message opened
    /// while starting is not a turn (a slash command fires no hook and leaves no row): once it
    /// is answered the session goes back to the start phase and the next first message is typed,
    /// with hooks or without (N2 keeps `working` only for a permission dialog of a typed turn).
    #[cfg(unix)]
    #[test]
    fn r8_f1_a_picker_as_the_first_message_goes_back_to_starting_and_the_next_one_is_typed() {
        for hooks in [true, false] {
            let f = menu_fixture(if hooks { "printf 'Claude ready\\n'" } else { "FAKE_NOHOOKS=1; export FAKE_NOHOOKS; printf 'Claude ready\\n'" });
            let m = &f.manager;
            let home = f.home.to_string_lossy().into_owned();
            let s = m.create(&json!({"cwd": home, "text": "/PICK", "client_id": "c-1"})).unwrap();
            let id = s["session"]["id"].as_str().unwrap().to_owned();
            m.send(&id, &json!({"text": "second one", "client_id": "c-2"})).unwrap();
            assert!(f.wait_screen(&id, "Claude ready"));
            f.hook(&id, json!({"event": "SessionStart", "session_id": id})); // the fake fires none
            assert!(f.ticks_until(|| f.state(&id) == "waiting"), "hooks={hooks} {} {}", f.state(&id), f.screen(&id));
            let s = m.get(&id).unwrap();
            assert_eq!(s["prompt"]["kind"], "menu", "hooks={hooks}");
            let rev = s["prompt"]["revision"].as_u64().unwrap();
            let first = s["prompt"]["options"][0]["id"].as_str().unwrap().to_owned();
            let after = m.choose(&id, &json!({"revision": rev, "option_id": first})).unwrap()["state"].clone();
            assert_eq!(after, "starting", "hooks={hooks}: the picker was no turn");
            m.host.get(&pty_name(&id)).unwrap().write(b"CLEAR\n").unwrap(); // the picker closes
            assert!(f.ticks_until(|| f.screen(&id).contains("❯ second one")),
                    "hooks={hooks} stuck: {} {} {}", f.state(&id), f.delivery(&id, "c-2"), f.screen(&id));
            m.host.kill_all();
        }
    }

    /// P2-1 (pinned in round 8): a free hook sighting of the last launch is cleared when the
    /// session launches again: a queued retry of an older copy with that text is typed in the
    /// new launch, never settled by a hook the new process did not fire.
    #[cfg(unix)]
    #[test]
    fn r8_a_free_hook_sighting_of_the_last_launch_never_settles_a_retry_after_a_relaunch() {
        let f = menu_fixture("FAKE_NOHOOKS=1; export FAKE_NOHOOKS; printf 'Claude ready\\n'");
        let m = &f.manager;
        let (id, proc) = f.idle_session();
        m.host.kill_exact(&proc).unwrap();
        assert!(f.ticks_until(|| f.state(&id) == "stopped"), "{}", f.state(&id));
        let now = m.now();
        {
            let mut inner = m.inner();
            let rt = m.runtime(&mut inner, &id);
            // The last launch read a hook for "yes" that settled nothing (free) after the retry
            // below was queued: in that launch it would have settled the retry.
            rt.saw_prompt(hook::prompt_digest("yes"), now, true);
            let mut e = outgoing("yes", "pending", None, 0);
            // (Its transcript is this session's: 1.9.0 review F1 types a retry only when that
            // transcript is read whole without the earlier copy.)
            (e.client_id, e.retry_of, e.created, e.floor_sid) = ("y-1".into(), now - 1.0, now - 10.0, Some(id.clone()));
            rt.outbox.push(e);
        }
        t_append(&PathBuf::from(m.get(&id).unwrap()["transcript"].as_str().unwrap()), ""); // it exists (round 2)
        m.resume(&id).unwrap();
        assert!(f.wait_screen(&id, "Claude ready"));
        f.hook(&id, json!({"event": "SessionStart", "session_id": id}));
        assert!(f.ticks_until(|| f.screen(&id).contains("❯ yes")), "the retry is typed: {} {} {}",
                f.state(&id), f.delivery(&id, "y-1"), f.screen(&id));
        m.host.kill_all();
    }

    /// Round 8 F2: a UserPromptSubmit hook read after the writer pressed a message's Enter but
    /// before the pump stamped its `typed` is that message's (not an older `unconfirmed` copy's
    /// with the same text); one read before the Enter (the message picked, not entered yet) is
    /// still the older copy's late hook (never settles a message Claude has not got).
    #[cfg(unix)]
    #[test]
    fn r8_f2_a_hook_between_the_enter_and_the_typed_stamp_is_the_new_messages() {
        for entered in [true, false] {
            let f = menu_fixture("printf 'Claude ready\\n'");
            let m = &f.manager;
            let (id, _proc) = f.idle_session();
            let now = m.now();
            {
                let mut inner = m.inner();
                let rt = m.runtime(&mut inner, &id);
                let mut c1 = outgoing("yes", "failed", Some("unconfirmed"), 0);
                (c1.client_id, c1.typed, c1.floor_sid) = ("c-1".into(), now - 30.0, None);
                let mut c2 = outgoing("yes", "submitting", None, 0);
                (c2.client_id, c2.floor_sid) = ("c-2".into(), None);
                rt.outbox.push(c1);
                rt.outbox.push(c2);
                // The writer's Enter passed its guard (or not yet); the pump has not stamped.
                let at = Arc::new(AtomicU64::new(if entered { now.to_bits() } else { 0 }));
                rt.entering = Some(("c-2".into(), at));
            }
            f.hook(&id, json!({"event": "UserPromptSubmit", "prompt_sha": hook::prompt_digest("yes")}));
            for _ in 0..3 {
                m.tick();
                std::thread::sleep(Duration::from_millis(40));
            }
            let (c1, c2) = (f.delivery(&id, "c-1"), f.delivery(&id, "c-2"));
            if entered {
                assert_eq!((c1.as_str(), c2.as_str()), ("failed", "delivered"), "the hook is the entered message's");
                assert_eq!(f.rt(&id, |rt| rt.outgoing("c-2").map(|e| e.typed)), Some(now), "stamped with its Enter");
            } else {
                assert_eq!((c1.as_str(), c2.as_str()), ("delivered", "pending"), "not entered: the old copy's late hook");
            }
            m.host.kill_all();
        }
    }

    /// FIX8 row-before-hook: a newer message with the same text as an older failed copy is
    /// confirmed first by its transcript row (or by the dialog its turn opened); its own hook,
    /// arriving later, is that message's and never settles the older copy (never submitted).
    #[cfg(unix)]
    #[test]
    fn fix8_a_late_hook_of_a_message_already_confirmed_never_settles_an_older_failed_copy() {
        for by_row in [true, false] {
            let f = menu_fixture("FAKE_NOHOOKS=1; export FAKE_NOHOOKS; printf 'Claude ready\\n'");
            let m = &f.manager;
            let (id, proc) = f.idle_session();
            let transcript = PathBuf::from(m.get(&id).unwrap()["transcript"].as_str().unwrap());
            // c-1 fails `not_submitted` (its Enter is lost) and the box is cleared.
            m.send(&id, &json!({"text": "STUCK yes", "client_id": "c-1"})).unwrap();
            assert!(f.wait_screen(&id, "❯ STUCK yes"));
            assert!(f.wait_entered(&id, "c-1"));
            f.advance(CONFIRM_WAIT as u64 + 1);
            assert!(f.ticks_until(|| f.delivery(&id, "c-1") == "failed"), "{}", f.delivery(&id, "c-1"));
            proc.write(b"\x15").unwrap();
            assert!(f.ticks_until(|| f.rt(&id, |rt| rt.held.is_none())));
            // c-2, the same text, is submitted and confirmed before its hook comes.
            m.send(&id, &json!({"text": "STUCK yes", "client_id": "c-2"})).unwrap();
            assert!((0..200).any(|_| {
                std::thread::sleep(Duration::from_millis(10));
                f.rt(&id, |rt| rt.outgoing("c-2").is_some_and(|e| e.typed > 0.0))
            }), "{}", f.screen(&id));
            std::thread::sleep(Duration::from_millis(200));
            if by_row {
                t_append(&transcript, &t_user(&id, "u-2", "2026-11-21T22:00:00Z", "STUCK yes"));
            } else {
                // 1.9.0 review F4: a dialog alone no longer confirms it; its hook does (below).
                proc.write(b"MENU1\n").unwrap(); // its turn asks for a permission
                assert!(f.wait_screen(&id, "Esc to cancel"), "{}", f.screen(&id));
                f.hook(&id, json!({"event": "UserPromptSubmit", "prompt_sha": hook::prompt_digest("STUCK yes")}));
            }
            assert!(f.ticks_until(|| f.delivery(&id, "c-2") == "delivered"), "{}", f.delivery(&id, "c-2"));
            // c-2's own hook, late (without the row it was the hook that confirmed c-2 above).
            if by_row {
                f.hook(&id, json!({"event": "UserPromptSubmit", "prompt_sha": hook::prompt_digest("STUCK yes")}));
            }
            for _ in 0..4 {
                f.advance(2);
                m.tick();
                std::thread::sleep(Duration::from_millis(40));
            }
            let (delivery, error) = f.rt(&id, |rt| rt.outgoing("c-1").map(|e| (e.delivery, e.error.clone())).unwrap());
            assert_eq!((delivery, error.as_deref()), ("failed", Some("not_submitted")), "by_row={by_row}");
            m.host.kill_all();
        }
    }

    /// FIX8 N2 (Opus round 7): hooks and transcript both silent, a first message is confirmed
    /// only by the dialog of the turn it started. That dialog seen while still `starting` goes
    /// back to `working` once answered (a turn runs), so the next first message is never typed
    /// into it.
    #[cfg(unix)]
    #[test]
    fn fix8_n2_a_dialog_after_a_first_message_was_typed_goes_back_to_working() {
        let f = menu_fixture("FAKE_NOHOOKS=1; export FAKE_NOHOOKS; printf 'Claude ready\\n'");
        let m = &f.manager;
        let home = f.home.to_string_lossy().into_owned();
        let s = m.create(&json!({"cwd": home, "text": "first one", "client_id": "c-1"})).unwrap();
        let id = s["session"]["id"].as_str().unwrap().to_owned();
        m.send(&id, &json!({"text": "second one", "client_id": "c-2"})).unwrap();
        assert!(f.wait_screen(&id, "Claude ready"));
        f.hook(&id, json!({"event": "SessionStart", "session_id": id}));
        assert!(f.ticks_until(|| f.screen(&id).contains("❯ first one")), "{}", f.screen(&id));
        let proc = m.host.get(&pty_name(&id)).unwrap();
        proc.write(b"MENU1\n").unwrap(); // the first message's turn asks for a permission
        assert!(f.wait_screen(&id, "Esc to cancel"), "{}", f.screen(&id));
        assert!(f.ticks_until(|| f.state(&id) == "waiting"), "{}", f.state(&id));
        // 1.9.0 review F4: a dialog alone confirms no ordinary message (only its row or hook).
        assert_ne!(f.delivery(&id, "c-1"), "delivered", "{:?}", m.all_messages(&id).unwrap());
        assert_eq!(f.delivery(&id, "c-2"), "pending");
        proc.write(b"CLEAR\n").unwrap(); // answered on the PC: the turn goes on
        assert!(f.ticks_until(|| f.state(&id) != "waiting"), "{}", f.state(&id));
        assert_eq!(f.state(&id), "working", "a turn runs, not the start phase");
        for _ in 0..4 {
            f.advance(2);
            m.tick();
            std::thread::sleep(Duration::from_millis(40));
        }
        assert!(!f.screen(&id).contains("second one"), "never typed into the running turn: {}", f.screen(&id));
        assert_eq!(f.delivery(&id, "c-2"), "pending");
        m.host.kill_all();
    }

    /// FIX8 P2-1 (adversarial round 7, ported from its probe): after a pc-agent restart, a retry
    /// of an `unconfirmed` message whose text also appears EARLIER in the history (another,
    /// long-delivered message) is typed: the fresh reader's history rows never settle it.
    #[cfg(unix)]
    #[test]
    fn fix8_p2_1_a_retry_after_a_restart_is_not_settled_by_old_history() {
        let f = menu_fixture("printf 'Claude ready\\n'");
        let id = "cccccccc-0000-4000-8000-000000000007";
        let transcript = f.projects.join(format!("{id}.jsonl"));
        let session = json!({"id": id, "sid": id, "cwd": f.home.to_string_lossy(), "state": "idle", "created": 1.0,
                             "transcript": transcript.to_string_lossy()});
        std::fs::create_dir_all(&f.root).unwrap();
        std::fs::write(f.root.join("sessions.json"), json!({"version": 1, "sessions": [session]}).to_string()).unwrap();
        std::fs::create_dir_all(f.root.join(id)).unwrap();
        // "yes" #2 was typed (typed=999) and awaited Claude's hook when pc-agent died; the
        // transcript already had 2 messages (an older "yes" and Claude's reply).
        std::fs::write(f.root.join(id).join("outbox.json"), json!({"version": 1, "outbox": [
            {"client_id": "y-2", "text": "yes", "delivery": "submitting", "error": null, "created": 990.0, "changed": 999.0,
             "floor": 2, "floor_sid": id, "matched": null, "typed": 999.0}]}).to_string()).unwrap();
        std::fs::write(&transcript, format!("{}\n{}\n", t_user(id, "u1", "2026-11-21T22:00:00Z", "yes"),
                                            t_turn_end(id, "a1", "2026-11-21T22:00:05Z"))).unwrap();
        let m = &f.manager;
        m.start();
        assert_eq!((f.delivery(id, "y-2").as_str(), m.get(id).unwrap()["state"].as_str().unwrap()), ("failed", "stopped"));
        m.resume(id).unwrap();
        assert!(f.wait_screen(id, "Claude ready"));
        f.hook(id, json!({"event": "SessionStart", "session_id": id}));
        assert!(f.ticks_until(|| f.state(id) == "idle"), "{}", f.state(id));
        // The user taps retry on the unconfirmed "yes": it waits LATE_GRACE, then it is typed.
        m.send(id, &json!({"text": "yes", "client_id": "y-2"})).unwrap();
        assert!(f.ticks_until(|| f.delivery(id, "y-2") == "delivered"), "{}", f.delivery(id, "y-2"));
        for _ in 0..3 {
            f.advance(2);
            m.tick();
            std::thread::sleep(Duration::from_millis(40));
        }
        assert!(f.screen(id).contains("❯ yes"), "shown delivered but never typed: {}", f.screen(id));
        m.host.kill_all();
    }

    /// FIX8 P3-1 (adversarial round 7): a queued retry still waiting on an earlier copy that may
    /// have reached Claude, stopped before it was typed, stays `unconfirmed` (with that copy's
    /// typing time): a later retry still waits for that copy's echo instead of typing it twice.
    #[cfg(unix)]
    #[test]
    fn fix8_p3_1_a_queued_retry_stopped_before_typing_stays_unconfirmed() {
        let f = menu_fixture("printf 'Claude ready\\n'");
        let m = &f.manager;
        let (id, proc) = f.idle_session();
        m.send(&id, &json!({"text": "STUCK late", "client_id": "c-1"})).unwrap();
        assert!(f.wait_screen(&id, "❯ STUCK late"));
        assert!(f.wait_entered(&id, "c-1"));
        f.advance(CONFIRM_WAIT as u64 + 1);
        assert!(f.ticks_until(|| f.delivery(&id, "c-1") == "failed"), "{}", f.delivery(&id, "c-1"));
        proc.write(b"\x15").unwrap();
        assert!(f.ticks_until(|| f.rt(&id, |rt| rt.held.is_none())));
        let typed_at = f.rt(&id, |rt| rt.outgoing("c-1").unwrap().typed);
        assert!(typed_at > 0.0);
        m.send(&id, &json!({"text": "STUCK late", "client_id": "c-1"})).unwrap();
        assert!(f.rt(&id, |rt| rt.outgoing("c-1").unwrap().late_copy()), "queued, waiting LATE_GRACE");
        m.close(&id).unwrap();
        assert!(f.wait_state(&id, "stopped"), "{}", f.state(&id));
        let (delivery, error, typed) = f.rt(&id, |rt| {
            let e = rt.outgoing("c-1").unwrap();
            (e.delivery, e.error.clone(), e.typed)
        });
        assert_eq!((delivery, error.as_deref(), typed), ("failed", Some("unconfirmed"), typed_at));
        m.host.kill_all();
    }

    /// FIX8 P3-2 (adversarial round 7): a UserPromptSubmit hook while a dialog is on show keeps
    /// the card (no flicker until the next screen check brings it back).
    #[cfg(unix)]
    #[test]
    fn fix8_p3_2_a_prompt_hook_while_waiting_keeps_the_card() {
        let f = menu_fixture("printf 'Claude ready\\n'");
        let m = &f.manager;
        let (id, proc) = f.idle_session();
        f.hook(&id, json!({"event": "UserPromptSubmit"}));
        assert!(f.ticks_until(|| f.state(&id) == "working"));
        proc.write(b"MENU1\n").unwrap();
        assert!(f.wait_screen(&id, "Esc to cancel"), "{}", f.screen(&id));
        assert!(f.ticks_until(|| f.state(&id) == "waiting"), "{}", f.state(&id));
        let rev = m.get(&id).unwrap()["prompt"]["revision"].as_u64().unwrap();
        f.hook(&id, json!({"event": "UserPromptSubmit"}));
        for _ in 0..3 {
            m.tick(); // the clock stands still: no screen check brings a lost card back
            std::thread::sleep(Duration::from_millis(40));
        }
        let s = m.get(&id).unwrap();
        assert_eq!((s["state"].as_str(), s["prompt"]["revision"].as_u64()), (Some("waiting"), Some(rev)), "{s}");
        proc.write(b"CLEAR\n").unwrap();
        assert!(f.ticks_until(|| f.state(&id) == "working"), "{}", f.state(&id));
        assert!(m.get(&id).unwrap()["prompt"].is_null());
        m.host.kill_all();
    }

    /// FIX7 adversarial P2-2: Claude's prompt suggestions (grey text in the idle input box; a
    /// screen capture loses the grey) are off for cbox sessions, by the environment and by the
    /// settings file each, so a queued message never waits on one as if it were a PC draft.
    #[cfg(unix)]
    #[test]
    fn fix7_p2_2_prompt_suggestions_are_off_so_messages_never_wait_on_them() {
        for start in ["FAKE_SUGGEST=1; export FAKE_SUGGEST; printf 'Claude ready\\n'",
                      "unset CLAUDE_CODE_ENABLE_PROMPT_SUGGESTION; FAKE_SUGGEST=1; export FAKE_SUGGEST; printf 'Claude ready\\n'"] {
            let f = menu_fixture(start);
            let m = &f.manager;
            let (id, _proc) = f.idle_session();
            m.send(&id, &json!({"text": "one", "client_id": "o-1"})).unwrap();
            assert!(f.ticks_until(|| f.delivery(&id, "o-1") == "delivered" && f.state(&id) == "idle"), "{}", f.screen(&id));
            m.send(&id, &json!({"text": "two", "client_id": "o-2"})).unwrap();
            assert!(f.ticks_until(|| f.delivery(&id, "o-2") == "delivered"),
                    "{start}: {} hold={} {}", f.delivery(&id, "o-2"), m.message_of(&mut m.inner(), &id, "o-2")["hold"], f.screen(&id));
            assert!(!f.screen(&id).contains("run the tests"), "{}", f.screen(&id));
            m.host.kill_all();
        }
    }

    /// FIX7 adversarial P3-3: Claude turns `\` + Enter into a new line. A message ending in `\`
    /// (a Windows path) is typed with a space after it, so its Enter submits it.
    #[cfg(unix)]
    #[test]
    fn fix7_p3_3_a_message_ending_in_a_backslash_submits() {
        let f = menu_fixture("printf 'Claude ready\\n'");
        let m = &f.manager;
        let (id, _proc) = f.idle_session();
        m.send(&id, &json!({"text": r"look in C:\Users\user\", "client_id": "b-1"})).unwrap();
        assert!(f.ticks_until(|| f.delivery(&id, "b-1") == "delivered"), "{} {}", f.delivery(&id, "b-1"), f.screen(&id));
        assert!(f.screen(&id).contains(r"❯ look in C:\Users\user\"), "{}", f.screen(&id));
        m.host.kill_all();
    }

    /// FIX7 adversarial P3-4: close with a draft typed on the PC in Claude's input box never
    /// types `/exit` behind it (that would send "<draft>/exit" as a message): the process tree
    /// is killed instead.
    #[cfg(unix)]
    #[test]
    fn fix7_p3_4_close_never_types_exit_behind_a_pc_draft() {
        let f = menu_fixture("printf 'Claude ready\\n'");
        let m = &f.manager;
        let (id, proc) = f.idle_session();
        proc.write(b"typed on pc").unwrap();
        assert!(f.wait_screen(&id, "❯ typed on pc"));
        m.close(&id).unwrap();
        assert!(f.wait_state(&id, "stopped"), "{}", f.state(&id));
        let hooks = std::fs::read_to_string(f.root.join(&id).join("hooks.jsonl")).unwrap_or_default();
        assert!(!hooks.contains(&hook::prompt_digest("typed on pc/exit")), "sent as a message: {hooks}");
        assert!(!hooks.contains("UserPromptSubmit"), "{hooks}");
        m.host.kill_all();
    }

    #[cfg(unix)]
    #[test]
    fn a_dialog_on_screen_keeps_messages_queued_and_shows_the_prompt() {
        let f = menu_fixture("printf 'Claude ready\\n'");
        let m = &f.manager;
        let (id, proc) = f.idle_session();
        // A dialog the monitor has not seen yet (the session is idle, no prompt cached).
        proc.write(b"MENU1\n").unwrap();
        assert!(f.wait_screen(&id, "Esc to cancel"));
        assert_eq!(m.keys(&id, &json!(["Enter"])).unwrap_err().code, "prompt_open", "keys read the screen too");
        assert!(m.keys(&id, &json!(["Escape"])).is_ok(), "Escape is always allowed");
        proc.write(b"MENU1\n").unwrap(); // Escape went to the fake: draw it again
        std::thread::sleep(Duration::from_millis(300));
        // Round 4 (Codex): a send while a dialog is visible on screen is refused 409 (nothing
        // queued behind a dialog the phone has not shown yet), and the card shows it.
        let refused = m.send(&id, &json!({"text": "after-dialog", "client_id": "q-1"})).unwrap_err();
        assert_eq!((refused.status, refused.code), (409, "prompt_open"));
        assert_eq!(f.state(&id), "waiting");
        assert_eq!(m.get(&id).unwrap()["prompt"]["kind"], "permission");
        assert!(f.rt(&id, |rt| rt.outgoing("q-1").is_none()), "not queued");
        assert!(!f.screen(&id).contains("after-dialog"), "{}", f.screen(&id));
        // The dialog goes away (answered on the PC): the input box shows twice, the card clears
        // (a permission belongs to a running turn: working). A message waits for the turn to end
        // (design (b): never typed into a running turn), then is typed and confirmed.
        proc.write(b"CLEAR\n").unwrap();
        assert!(f.ticks_until(|| f.state(&id) != "waiting"), "{}", f.state(&id));
        assert_eq!(f.state(&id), "working");
        m.send(&id, &json!({"text": "after-dialog", "client_id": "q-1"})).unwrap();
        for _ in 0..3 {
            f.advance(2);
            m.tick();
        }
        assert_eq!(f.delivery(&id, "q-1"), "pending", "not typed into a running turn");
        assert!(!f.screen(&id).contains("after-dialog"));
        f.hook(&id, json!({"event": "Stop"}));
        assert!(f.ticks_until(|| f.delivery(&id, "q-1") == "delivered"), "{}", f.delivery(&id, "q-1"));
        assert!(f.wait_screen(&id, "after-dialog"));
        m.host.kill_all();
    }

    #[cfg(unix)]
    #[test]
    fn the_startup_pump_reads_the_screen_too() {
        let f = menu_fixture("cat '{d}/p1.txt'; NODRAW=1");
        let m = &f.manager;
        let home = f.home.to_string_lossy().into_owned();
        let s = m.create(&json!({"cwd": home, "text": "first-message", "client_id": "c-1"})).unwrap();
        let id = s["session"]["id"].as_str().unwrap().to_owned();
        assert!(f.wait_screen(&id, "Esc to cancel"));
        f.hook(&id, json!({"event": "SessionStart", "session_id": id}));
        assert!(f.ticks_until(|| f.state(&id) == "waiting"), "{}", f.state(&id));
        assert_eq!(f.delivery(&id, "c-1"), "pending");
        assert!(!f.screen(&id).contains("first-message"));
        m.host.kill_all();
    }

    #[cfg(unix)]
    #[test]
    fn prompt_revision_survives_redraws_and_a_messy_frame_but_not_a_new_dialog() {
        let f = menu_fixture("printf 'Claude ready\\n'");
        let m = &f.manager;
        let (id, proc) = f.idle_session();
        f.hook(&id, json!({"event": "UserPromptSubmit"}));
        m.tick();
        proc.write(b"MENU1\n").unwrap();
        assert!(f.ticks_until(|| f.state(&id) == "waiting"));
        let rev = || m.get(&id).unwrap()["prompt"]["revision"].as_u64().unwrap();
        let r1 = rev();
        assert!(r1 > 1000, "revisions start from the clock, so they never repeat across restarts: {r1}");
        proc.write(b"REDRAW\n").unwrap();
        assert!(f.wait_screen(&id, "Brewed for 9s"));
        f.ticks_until(|| false);
        assert_eq!(rev(), r1, "a redraw above the dialog is the same dialog");
        // One frame without the dialog does not clear it; two do.
        proc.write(b"CLEAR\n").unwrap();
        assert!(f.wait_screen(&id, "Claude ready"));
        f.advance(2);
        m.tick();
        assert_eq!(f.state(&id), "waiting", "one messy read is not a change");
        proc.write(b"REDRAW\n").unwrap();
        assert!(f.wait_screen(&id, "Esc to cancel"));
        f.advance(2);
        m.tick();
        assert_eq!(rev(), r1);
        // Same title and options, another command: a new dialog, a new revision.
        proc.write(b"MENU3\n").unwrap();
        assert!(f.wait_screen(&id, "touch other.txt"));
        assert!(f.ticks_until(|| rev() != r1));
        let r3 = rev();
        // choose: a frame caught mid-redraw is read again before refusing.
        proc.write(b"CLEAR\n").unwrap();
        assert!(f.wait_screen(&id, "Claude ready"));
        let p = proc.clone();
        let redraw = std::thread::spawn(move || {
            std::thread::sleep(Duration::from_millis(40));
            p.write(b"MENU3\n").unwrap();
        });
        let chosen = m.choose(&id, &json!({"revision": r3, "option_id": "1"}));
        redraw.join().unwrap();
        assert_eq!(chosen.unwrap()["state"], "working");
        m.host.kill_all();
    }

    #[cfg(unix)]
    #[test]
    fn close_seals_input_before_anything_else() {
        let f = fixture();
        let m = &f.manager;
        let home = f.home.to_string_lossy().into_owned();
        let id = m.create(&json!({"cwd": home})).unwrap()["session"]["id"].as_str().unwrap().to_owned();
        f.hook(&id, json!({"event": "SessionStart", "session_id": id}));
        assert!(f.tick_until(&id, "idle"));
        let proc = m.host.get(&pty_name(&id)).unwrap();
        let reply = m.close(&id).unwrap();
        assert_eq!(reply["state"], "closing");
        assert!(proc.sealed(), "sealed in the same step that marks it closing");
        assert!(proc.write(b"late input\r").is_err());
        assert_eq!(m.send(&id, &json!({"text": "x"})).unwrap_err().code, "not_running");
        assert!(f.wait_state(&id, "stopped"));
        assert!(m.get(&id).unwrap()["close_error"].is_null());
        m.host.kill_all();
    }

    #[test]
    fn outbox_recovery_reconciles_submitting_messages_with_the_transcript() {
        let f = fixture();
        let id = "cccccccc-0000-4000-8000-000000000003";
        let transcript = f.projects.join(format!("{id}.jsonl"));
        let session = json!({"id": id, "sid": id, "cwd": f.home.to_string_lossy(), "state": "idle", "created": 1.0,
                             "transcript": transcript.to_string_lossy()});
        std::fs::create_dir_all(&f.root).unwrap();
        std::fs::write(f.root.join("sessions.json"), json!({"version": 1, "sessions": [session]}).to_string()).unwrap();
        let entry = |cid: &str, text: &str, delivery: &str, floor: usize| json!({"client_id": cid, "text": text, "delivery": delivery,
            "error": null, "created": 999.0, "changed": 999.0, "floor": floor, "matched": null});
        std::fs::create_dir_all(f.root.join(id)).unwrap();
        // "again" was being typed when the transcript already had 2 messages, the last of them the
        // same text: that old row (seq 2 == floor) is not its echo (the round-3 off-by-one).
        std::fs::write(f.root.join(id).join("outbox.json"), json!({"version": 1, "outbox": [
            entry("typed", "hello there", "submitting", 0), entry("lost", "never typed", "submitting", 0),
            entry("again", "same words", "submitting", 2), entry("queued", "still queued", "pending", 0)]}).to_string()).unwrap();
        let user = |uuid: &str, text: &str| json!({"type": "user", "uuid": uuid, "timestamp": "2026-11-21T22:00:00Z", "sessionId": id,
                          "message": {"role": "user", "content": text}});
        std::fs::write(&transcript, format!("{}\n{}\n", user("u1", "hello there"), user("u2", "same words"))).unwrap();
        let m = &f.manager;
        m.start();
        let all = m.all_messages(id).unwrap();
        let by = |cid: &str| all.iter().find(|m| m["client_id"] == cid).cloned().unwrap_or_default();
        assert_eq!((by("typed")["id"].as_str(), by("typed")["delivery"].as_str()), (Some("u1"), Some("delivered")), "{all:?}");
        // Being typed but not in the transcript: it may still have reached Claude (unconfirmed, no
        // blind retry); still queued: surely never typed (agent_restarted).
        assert_eq!((by("lost")["delivery"].as_str(), by("lost")["error"].as_str()), (Some("failed"), Some("unconfirmed")));
        assert_eq!((by("again")["delivery"].as_str(), by("again")["error"].as_str()), (Some("failed"), Some("unconfirmed")), "{all:?}");
        assert_eq!((by("queued")["delivery"].as_str(), by("queued")["error"].as_str()), (Some("failed"), Some("agent_restarted")));
        let saved = std::fs::read_to_string(f.root.join(id).join("outbox.json")).unwrap();
        assert!(!saved.contains("submitting") && !saved.contains("\"pending\""), "{saved}");
        assert!(saved.contains(&format!("\"floor_sid\":\"{id}\"")), "the legacy floor counts in the only transcript: {saved}");
        assert_eq!(m.get(id).unwrap()["state"], "stopped");
    }

    /// `[[send:]]` lines in Claude's reply reach the phone as attachments (copied into the
    /// attachments folder under their id), both in the pushed `message` and in the history read;
    /// a refused path still gets its "not sending" note. The video helper's cache is sendable.
    #[test]
    fn send_lines_reach_the_phone_as_attachments() {
        let f = fixture();
        let m = &f.manager;
        let id = m.create(&json!({"cwd": f.home.to_string_lossy()})).unwrap()["session"]["id"].as_str().unwrap().to_owned();
        assert!(f.wait_screen(&id, "Claude ready"));
        let transcript = f.projects.join(format!("{id}.jsonl"));
        f.hook(&id, json!({"event": "SessionStart", "session_id": id, "transcript_path": transcript.to_string_lossy()}));
        assert!(f.tick_until(&id, "idle"), "{}", f.state(&id));
        let put = |rel: &str, bytes: &[u8]| {
            let p = f.home.join(rel);
            std::fs::create_dir_all(p.parent().unwrap()).unwrap();
            std::fs::write(&p, bytes).unwrap();
            p
        };
        let pic = put("work/chart.png", b"\x89PNG fake");
        let frame = put("AppData/Local/cbox-video/v1/frames/f_000012.jpg", b"jpeg");
        let key = put(".ssh/id.png", b"nope");
        let cursor = m.bus.cursor();
        let user = json!({"type": "user", "uuid": "u1", "timestamp": "2026-11-21T22:00:00Z", "sessionId": id,
                          "message": {"role": "user", "content": "show me"}});
        let body = format!("Here:\n[[send:{}]]\n[[send:{}]]\n[[send:{}]]", pic.display(), frame.display(), key.display());
        let reply = json!({"type": "assistant", "uuid": "a1", "timestamp": "2026-11-21T22:00:01Z", "sessionId": id,
                           "message": {"id": "m-a1", "role": "assistant", "content": [{"type": "text", "text": body}], "stop_reason": "end_turn"}});
        std::fs::write(&transcript, format!("{user}\n{reply}\n")).unwrap();
        m.tick();
        let check = |msg: &Value| {
            let a = msg["attachments"].as_array().cloned().unwrap_or_default();
            assert_eq!(a.len(), 2, "{msg}");
            assert_eq!((a[0]["name"].as_str(), a[0]["mime"].as_str(), a[0]["kind"].as_str(), a[0]["size"].as_u64()),
                       (Some("chart.png"), Some("image/png"), Some("image"), Some(9)), "{msg}");
            let copied = f.home.join("drop").join(a[0]["id"].as_str().unwrap());
            assert_eq!(std::fs::read(&copied).unwrap(), b"\x89PNG fake");
            assert_eq!((a[1]["name"].as_str(), a[1]["mime"].as_str()), (Some("f_000012.jpg"), Some("image/jpeg")), "{msg}");
            assert!(msg["activity"].as_array().unwrap().iter().any(|x| x == "⛔ not sending id.png"), "{msg}");
            assert!(!msg["text"].as_str().unwrap().contains("[[send:"), "{msg}");
        };
        let (events, _) = m.bus.since(Some(&cursor));
        let pushed: Vec<Value> = events.unwrap().into_iter().filter(|(_, kind, _)| kind == "message")
            .map(|(_, _, p)| serde_json::from_str::<Value>(&p).unwrap()["message"].clone())
            .filter(|msg| msg["role"] == "assistant").collect();
        check(pushed.last().expect("the reply was pushed"));
        let all = m.all_messages(&id).unwrap();
        check(all.iter().rfind(|msg| msg["role"] == "assistant").unwrap());
        assert_eq!(std::fs::read_dir(f.home.join("drop")).unwrap().count(), 3, "pic.png + one copy each, no duplicates");
        m.host.kill_all();
    }

    /// 1.8.2: the monitor ticks fast only while a message is on its way in.
    #[test]
    fn monitor_ticks_fast_only_while_a_message_is_on_its_way_in() {
        let pending = [outgoing("a", "pending", None, 0)];
        let typing = [outgoing("a", "submitting", None, 0)];
        let done = [outgoing("a", "delivered", None, 0), outgoing("b", "failed", Some("x"), 0)];
        assert!(!delivering([]), "nothing open");
        assert!(!delivering([("idle", &done[..]), ("working", &[][..])]), "nothing waiting");
        assert!(delivering([("idle", &pending[..])]), "idle: the pump types it now");
        assert!(delivering([("starting", &pending[..])]), "a first message");
        assert!(delivering([("working", &typing[..])]), "typed: waiting for UserPromptSubmit");
        assert!(!delivering([("working", &pending[..]), ("waiting", &pending[..])]), "queued behind a turn or a prompt");
        assert!(delivering([("working", &pending[..]), ("idle", &typing[..])]), "any session");
    }

    /// 1.8.3 (review P3): a message the pump can't type (a PC draft in the box, residue, a busy
    /// box) must not keep the monitor at 100 ms forever.
    #[test]
    fn fast_ticks_are_capped_while_nothing_moves() {
        let mut since = None;
        assert!(fast_for(true, &mut since, 0.0, 100.0), "a fresh stretch is fast");
        assert!(fast_for(true, &mut since, 0.0, 109.0));
        assert!(!fast_for(true, &mut since, 0.0, 110.5), "stuck 10 s: usual pace");
        assert!(fast_for(true, &mut since, 111.0, 112.0), "the outbox moved (typed/confirmed): fast again");
        assert!(!fast_for(true, &mut since, 111.0, 121.5));
        assert!(!fast_for(false, &mut since, 111.0, 122.0), "not eligible: slow, stretch reset");
        assert_eq!(since, None);
        assert!(fast_for(true, &mut since, 0.0, 130.0), "a new stretch starts fast");
    }

    /// A draft typed on the PC holds a pending phone message: the monitor stays at the usual pace.
    #[test]
    fn a_pc_draft_holding_a_message_does_not_tick_fast() {
        let f = fixture();
        let m = &f.manager;
        let id = "0123456789abcdef0123456789abcdef".to_owned();
        let fast = m.conf.poll.min(FAST_POLL);
        assert!(fast < m.conf.poll, "the fixture's poll is slower than FAST_POLL");
        {
            let mut inner = m.inner();
            inner.reg.sessions.insert(id.clone(), json!({"id": id, "state": "idle"}));
            let rt = m.runtime(&mut inner, &id);
            rt.outbox.push(outgoing("a", "pending", None, 0));
            rt.draft = true;
        }
        assert_eq!(m.pace(), m.conf.poll, "held by the draft: usual pace");
        m.runtime(&mut m.inner(), &id).draft = false;
        assert_eq!(m.pace(), fast, "the box is empty: the pump types it now, fast");
        f.advance(11);
        assert_eq!(m.pace(), m.conf.poll, "nothing moved for 10 s: usual pace");
        m.runtime(&mut m.inner(), &id).outbox[0].changed = 1011.0;
        assert_eq!(m.pace(), fast, "it moved: fast again");
    }

    /// 1.9.2 (the user: "new session should be faster"): a starting session keeps the monitor fast, so
    /// each start step (trust key, SessionStart read, idle) waits ~0.1 s for its tick, not 0.5 s;
    /// a start that hangs falls back to the usual pace.
    #[test]
    fn a_starting_session_ticks_fast() {
        let f = fixture();
        let m = &f.manager;
        let id = "0123456789abcdef0123456789abcdef".to_owned();
        let fast = m.conf.poll.min(FAST_POLL);
        assert!(fast < m.conf.poll);
        {
            let now = m.now();
            let mut inner = m.inner();
            inner.reg.sessions.insert(id.clone(), json!({"id": id, "state": "starting"}));
            m.runtime(&mut inner, &id).launched = now;
        }
        assert_eq!(m.pace(), fast, "starting: fast");
        f.advance(START_FAST_S as u64 + 1);
        assert_eq!(m.pace(), m.conf.poll, "a start that hangs: usual pace");
        f.advance(1);
        m.inner().reg.sessions.insert(id.clone(), json!({"id": id, "state": "idle"}));
        m.runtime(&mut m.inner(), &id).launched = m.now();
        assert_eq!(m.pace(), m.conf.poll, "idle with nothing to send: usual pace");
    }

    /// 1.9.2: the trust dialog's keys. The first waits only [`TRUST_SETTLE`]; the Enter after a Down
    /// that took goes at once; the same key again waits [`TRUST_RETRY`]; six tries at most.
    #[test]
    fn trust_keys_go_without_fixed_waits() {
        let (down, enter): (&[u8], &[u8]) = (b"\x1b[B", b"\r");
        assert!(!trust_due(down, None, 100.0, 0.0, 0, 100.2), "the dialog is still drawing");
        assert!(trust_due(down, None, 100.0, 0.0, 0, 100.5), "settled: 0.5 s, not 1.5 s");
        assert!(trust_due(enter, Some(down), 100.0, 100.5, 1, 100.6), "the Down took: Enter at once");
        assert!(!trust_due(down, Some(down), 100.0, 100.5, 1, 100.6), "the Down did not show yet: never doubled");
        assert!(trust_due(down, Some(down), 100.0, 100.5, 1, 101.4), "a lost Down is typed again");
        assert!(!trust_due(enter, Some(enter), 100.0, 100.6, 2, 101.0));
        assert!(!trust_due(enter, Some(down), 100.0, 100.5, 6, 110.0), "six tries at most");
    }

    /// 1.9.2: a first message waits for Claude's empty input box held `paste_delay` (F2) — once,
    /// not after a blind `paste_delay` from SessionStart as well (1.9.1 waited both, 2 x 1.5 s).
    #[cfg(unix)]
    #[test]
    fn a_first_message_waits_for_the_input_box_only_once() {
        let f = fixture_tuned(fake_claude, |c| c.paste_delay = 2.0);
        let m = &f.manager;
        let home = f.home.to_string_lossy().into_owned();
        let s = m.create(&json!({"cwd": home, "text": "hello fast", "client_id": "c-fast"})).unwrap();
        let id = s["session"]["id"].as_str().unwrap().to_owned();
        assert!(f.wait_screen(&id, "Claude ready"));
        std::thread::sleep(Duration::from_millis(300)); // a current frame
        f.hook(&id, json!({"event": "SessionStart", "session_id": id}));
        m.tick(); // started; the empty box is seen now
        assert!(!f.screen(&id).contains("hello fast"));
        f.advance(2);
        m.tick(); // held 2 s: typed
        assert!(f.wait_screen(&id, "hello fast"), "{:?} {}", m.all_messages(&id).unwrap(), f.screen(&id));
        m.host.kill_all();
    }

    fn outgoing(text: &str, delivery: &'static str, error: Option<&str>, floor: usize) -> Outgoing {
        Outgoing { client_id: "c".into(), text: text.into(), delivery, error: error.map(str::to_owned), created: 0.0,
                   changed: 0.0, floor, floor_sid: Some("s".into()), matched: None, resubmit: false, typed: 0.0, tries: 0,
                   retry_of: 0.0, posted: false, byte_floor: 0 }
    }

    /// Transcript messages of sid "s", keyed by their `seq`.
    fn keyed(msgs: &[Value]) -> Vec<(&str, usize, &Value)> {
        msgs.iter().map(|m| ("s", m["seq"].as_u64().unwrap() as usize, m)).collect()
    }

    /// Round 4: the floor counts in one transcript; rows of another sid (or with an unknown
    /// floor) never pair, whatever their seq.
    #[test]
    fn the_floor_is_per_transcript() {
        let mut outbox = vec![outgoing("hello", "delivered", None, 2)];
        let old = json!({"role": "user", "seq": 5, "id": "o5", "text": "hello"});
        assert!(!Manager::match_outbox(&mut outbox, &[("other", 5, &old)]), "another sid's history");
        let new = json!({"role": "user", "seq": 3, "id": "n3", "text": "hello"});
        assert!(Manager::match_outbox(&mut outbox, &[("other", 5, &old), ("s", 3, &new)]));
        assert_eq!(outbox[0].matched.as_deref(), Some("n3"));
        let mut unknown = vec![outgoing("hello", "delivered", None, 0)];
        unknown[0].floor_sid = None;
        assert!(!Manager::match_outbox(&mut unknown, &[("s", 3, &new)]), "unknown floor: never pairs");
    }

    #[test]
    fn a_message_echoed_while_it_is_being_typed_is_still_paired() {
        // The floor is taken before the paste, so an echo the monitor reads before the writer
        // confirms is paired (no duplicate bubble). Transcript seqs are one-based like the real
        // reader's: one message existed (seq 1), so the floor is 1 and the echo is seq 2.
        let mut outbox = vec![outgoing("hello", "submitting", None, 1)];
        let msgs = vec![json!({"role": "user", "seq": 1, "id": "u1", "text": "hello"}),
                        json!({"role": "user", "seq": 2, "id": "u2", "text": "hello"})];
        assert!(Manager::match_outbox(&mut outbox, &keyed(&msgs)));
        assert_eq!(outbox[0].matched.as_deref(), Some("u2"), "not the older identical message at the floor");
    }

    #[test]
    fn the_last_old_message_never_counts_as_the_new_delivery() {
        // Round-3 bug: `seq >= floor` let the last row that existed before the paste (seq == floor,
        // one-based) pass as its echo, so an unsent message looked delivered.
        let mut outbox = vec![outgoing("hello", "submitting", None, 3)];
        let old = vec![json!({"role": "user", "seq": 3, "id": "u3", "text": "hello"})];
        assert!(!Manager::match_outbox(&mut outbox, &keyed(&old)), "seq 3 existed when it was typed");
        assert_eq!(outbox[0].matched, None);
        // A shared prefix is not the same message.
        let mut outbox = vec![outgoing("yes", "delivered", None, 0)];
        let other = vec![json!({"role": "user", "seq": 1, "id": "u1", "text": "yes, and delete everything"})];
        assert!(!Manager::match_outbox(&mut outbox, &keyed(&other)));
        // Whitespace differences still match.
        let same = vec![json!({"role": "user", "seq": 1, "id": "u1", "text": "  yes \n"})];
        assert!(Manager::match_outbox(&mut outbox, &keyed(&same)));
        // A failed message that may have reached Claude turns delivered when the transcript shows
        // it; one that surely never left (agent_restarted while queued) does not pair.
        let mut outbox = vec![outgoing("typed", "failed", Some("not_submitted"), 0), outgoing("lost", "failed", Some("agent_restarted"), 0)];
        outbox[1].client_id = "d".into();
        let echoed = vec![json!({"role": "user", "seq": 1, "id": "u1", "text": "typed"}),
                          json!({"role": "user", "seq": 2, "id": "u2", "text": "lost"})];
        assert!(Manager::match_outbox(&mut outbox, &keyed(&echoed)));
        assert_eq!((outbox[0].delivery, outbox[0].error.as_deref()), ("delivered", None));
        assert_eq!((outbox[1].delivery, outbox[1].matched.as_deref()), ("failed", None));
    }

    #[cfg(unix)]
    #[test]
    fn hook_rows_from_another_launch_are_ignored_and_epochs_grow() {
        let f = fixture();
        let m = &f.manager;
        let home = f.home.to_string_lossy().into_owned();
        let s = m.create(&json!({"cwd": home, "client_id": "make-1", "text": "hi"})).unwrap();
        let again = m.create(&json!({"cwd": home, "client_id": "make-1", "text": "hi"})).unwrap();
        assert_eq!(again["session"]["id"], s["session"]["id"], "a retried create is the same session");
        let s = m.create(&json!({"cwd": home})).unwrap();
        let id = s["session"]["id"].as_str().unwrap().to_owned();
        let e0 = s["session"]["epoch"].as_u64().unwrap();
        assert!(e0 > 0);
        assert!(f.wait_screen(&id, "Claude ready"));
        f.hook(&id, json!({"event": "SessionStart", "session_id": id, "launch": "0123456789abcdef"}));
        f.hook(&id, json!({"event": "SessionStart", "session_id": id, "launch": null}));
        for _ in 0..5 {
            m.tick();
        }
        assert_eq!(f.state(&id), "starting", "rows of an older launch (or none) are not this process");
        f.hook(&id, json!({"event": "SessionStart", "session_id": id}));
        assert!(f.tick_until(&id, "idle"));
        let e1 = m.get(&id).unwrap()["epoch"].as_u64().unwrap();
        assert!(e1 > e0, "every state change bumps the epoch: {e1} > {e0}");
        let snap = m.snapshot(&id, 10, None).unwrap();
        assert_eq!(snap["epoch"], snap["session"]["epoch"]);
        m.host.kill_all();
    }

    #[cfg(unix)]
    #[test]
    fn gets_are_read_only() {
        let f = fixture();
        let m = &f.manager;
        let home = f.home.to_string_lossy().into_owned();
        let id = m.create(&json!({"cwd": home})).unwrap()["session"]["id"].as_str().unwrap().to_owned();
        f.hook(&id, json!({"event": "SessionStart", "session_id": id}));
        assert!(f.tick_until(&id, "idle"));
        let transcript = PathBuf::from(m.get(&id).unwrap()["transcript"].as_str().unwrap());
        std::fs::create_dir_all(transcript.parent().unwrap()).unwrap();
        let user = json!({"type": "user", "uuid": "u1", "timestamp": "2026-11-21T22:00:00Z", "sessionId": id,
                          "message": {"role": "user", "content": "typed on the PC"}});
        std::fs::write(&transcript, format!("{user}\n")).unwrap();
        let cursor = m.bus.cursor();
        m.inner().rt.get_mut(&id).unwrap().tree_key.clear();
        let snap = m.snapshot(&id, 10, None).unwrap();
        assert_eq!(snap["messages"][0]["id"], "u1");
        assert!(m.tree(&id).is_ok());
        assert_eq!(m.bus.cursor(), cursor, "a GET publishes nothing");
        assert_eq!(f.rt(&id, |rt| (rt.ev_idx.values().sum::<usize>(), rt.tree_key.is_empty())), (0, true), "nor moves the monitor");
        m.tick();
        assert_eq!(f.state(&id), "working", "the monitor still sees the new user entry");
        m.host.kill_all();
    }

    #[cfg(unix)]
    #[test]
    fn a_stale_reconcile_or_tree_build_cannot_undo_a_stop_or_an_archive() {
        let f = fixture();
        let m = &f.manager;
        let home = f.home.to_string_lossy().into_owned();
        let id = m.create(&json!({"cwd": home})).unwrap()["session"]["id"].as_str().unwrap().to_owned();
        f.hook(&id, json!({"event": "SessionStart", "session_id": id}));
        assert!(f.tick_until(&id, "idle"));
        let epoch = Manager::epoch_of(&m.inner(), &id);
        let (_, generation) = m.tree_inputs(&mut m.inner(), &id).unwrap();
        assert_eq!(m.patch(&id, &json!({"archived": true})).unwrap()["state"], "archived");
        // A stop from a listing taken before the archive changes nothing.
        assert_eq!(m.stop(&id, epoch, None, false).unwrap()["state"], "archived");
        assert_eq!(f.state(&id), "archived");
        // A tree built before the stop is dropped.
        let cursor = m.bus.cursor();
        m.publish_tree(&id, generation, vec![json!({"id": "ghost", "state": "running"})], true, 0.0);
        assert!(!f.rt(&id, |rt| rt.tree_key.contains("ghost")));
        assert_eq!(m.bus.cursor(), cursor);
        m.host.kill_all();
    }

    #[cfg(unix)]
    #[test]
    fn the_start_deadline_holds_through_a_trust_dialog_after_session_start() {
        let f = menu_fixture("printf ' > No, exit\\n   Yes, I trust this folder\\n'; NODRAW=1");
        let m = &f.manager;
        let home = f.home.to_string_lossy().into_owned();
        let id = m.create(&json!({"cwd": home})).unwrap()["session"]["id"].as_str().unwrap().to_owned();
        assert!(f.wait_screen(&id, "Yes, I trust"));
        f.hook(&id, json!({"event": "SessionStart", "session_id": id}));
        m.tick();
        assert_eq!(f.state(&id), "starting");
        f.advance(61);
        m.tick();
        assert_eq!((f.state(&id).as_str(), m.get(&id).unwrap()["error"].as_str()), ("stopped", Some("start_timeout")));
        m.host.kill_all();
    }

    /// s193: Claude Code's trust dialog as pc really draws it (captured 2026-11-23 from the
    /// Claude on the user's PC): "No, exit" first and selected, the pointer an ASCII `>`. One Down puts
    /// it on "Yes, I trust this folder", then Enter; never Enter on the first screen ("No, exit").
    #[test]
    fn trust_keys_on_the_real_windows_dialog() {
        let panes = Path::new(env!("CARGO_MANIFEST_DIR")).join("tests/fixtures/cbox/panes");
        let read = |n: &str| std::fs::read_to_string(panes.join(n)).unwrap();
        let (boot, down) = (read("trust_dialog_win.txt"), read("trust_dialog_win_down.txt"));
        assert!(boot.contains(" > No, exit"), "the fixture is the first screen");
        assert_eq!(trust_keys(&boot), Some(&b"\x1b[B"[..]), "first screen: Down, never Enter on No");
        assert_eq!(trust_keys(&down), Some(&b"\r"[..]), "after the Down: Enter");
        assert_eq!(trust_keys(&boot.replace("\n", "\r\n")), Some(&b"\x1b[B"[..]), "ConPTY line ends");
        assert!(!ready_screen(&boot) && !ready_screen(&down));
        assert!(!logged_out(&boot));
    }

    /// s193 (pc, cb-55fdf4f2): a cold start (no spare to adopt) in a folder Claude asks about
    /// gets past the real trust dialog with exactly Down + Enter and then has its first message
    /// typed. The fake redraws 0.3 s (real) after the Down, like a loaded PC.
    #[cfg(unix)]
    #[test]
    fn a_cold_start_passes_the_real_trust_dialog_and_types_its_first_message() {
        let panes = Path::new(env!("CARGO_MANIFEST_DIR")).join("tests/fixtures/cbox/panes");
        let f = fixture_tuned(
            |dir| {
                let (boot, down) = (panes.join("trust_dialog_win.txt"), panes.join("trust_dialog_win_down.txt"));
                let start = format!(
                    "printf '\\033[2J\\033[H'; cat '{}'\nstty raw -echo\ndd bs=1 count=3 >/dev/null 2>&1\nsleep 0.3\n\
                     printf '\\033[2J\\033[H'; sed 's/$/\\r/' '{}'\ndd bs=1 count=1 >/dev/null 2>&1",
                    boot.display(), down.display());
                let path = dir.join("fake-claude");
                std::fs::write(&path, claude_script(dir, &start)).unwrap();
                use std::os::unix::fs::PermissionsExt;
                std::fs::set_permissions(&path, std::fs::Permissions::from_mode(0o755)).unwrap();
                path
            },
            |_| {},
        );
        let m = &f.manager;
        let home = f.home.to_string_lossy().into_owned();
        let made = m.create(&json!({"cwd": home, "text": "hello trust", "client_id": "c-trust"})).unwrap();
        let id = made["session"]["id"].as_str().unwrap().to_owned();
        assert!(f.wait_screen(&id, "Yes, I trust"));
        let tries = || f.rt(&id, |rt| rt.trust_tries);
        let past = (0..200).any(|_| {
            f.advance(1);
            let (sent, before) = (tries(), f.screen(&id));
            m.tick();
            if tries() > sent {
                let _ = (0..200).any(|_| {
                    std::thread::sleep(Duration::from_millis(25));
                    f.screen(&id) != before
                });
            }
            std::thread::sleep(Duration::from_millis(30));
            !f.screen(&id).contains("Yes, I trust")
        });
        assert!(past, "{}", f.screen(&id));
        assert_eq!(tries(), 2, "Down + Enter, nothing more");
        assert_eq!(f.rt(&id, |rt| rt.trust_key), Some(&b"\r"[..]));
        assert!(f.wait_screen(&id, "Claude ready"), "Claude went on (not \"No, exit\"): {}", f.screen(&id));
        std::thread::sleep(Duration::from_millis(300)); // a current frame
        f.hook(&id, json!({"event": "SessionStart", "session_id": id}));
        let typed = (0..40).any(|_| {
            m.tick();
            std::thread::sleep(Duration::from_millis(50));
            f.advance(1);
            f.screen(&id).contains("hello trust")
        });
        assert!(typed, "{:?} {}", m.all_messages(&id).unwrap(), f.screen(&id));
        m.host.kill_all();
    }

    #[cfg(unix)]
    #[test]
    fn a_change_that_failed_to_save_is_published_only_after_a_save() {
        let f = fixture();
        let m = &f.manager;
        let home = f.home.to_string_lossy().into_owned();
        let id = m.create(&json!({"cwd": home})).unwrap()["session"]["id"].as_str().unwrap().to_owned();
        f.hook(&id, json!({"event": "SessionStart", "session_id": id}));
        assert!(f.tick_until(&id, "idle"));
        let reg = f.root.join("sessions.json");
        std::fs::remove_file(&reg).unwrap();
        std::fs::create_dir_all(reg.join("x")).unwrap(); // the next save fails
        let cursor = m.bus.cursor();
        let proc = m.host.get(&pty_name(&id)).unwrap();
        proc.kill().unwrap();
        f.advance(3);
        m.tick();
        assert_eq!(m.inner().reg.get(&id).unwrap()["state"], "stopped", "known inside");
        // Round-3 P2: replies and GETs show the last saved copy until the change is on disk.
        assert_eq!(f.state(&id), "idle");
        assert_eq!(m.sessions(false).unwrap()[0]["state"], "idle");
        assert_eq!(m.outward(m.inner().reg.get(&id).unwrap())["state"], "idle");
        let events = |c: &str| m.bus.since(Some(c)).0.unwrap();
        assert!(!events(&cursor).iter().any(|(_, kind, data)| kind != "tree" && data.contains("stopped")), "{:?}", events(&cursor));
        std::fs::remove_dir_all(&reg).unwrap();
        m.tick();
        assert!(reg.is_file());
        assert_eq!(f.state(&id), "stopped", "shown once saved");
        assert!(events(&cursor).iter().any(|(_, kind, data)| kind == "session" && data.contains("stopped")));
        m.host.kill_all();
    }

    /// The box uses the user's `c` dir (`.claude-2`): `CLAUDE_CONFIG_DIR` is stripped, then set to it.
    #[test]
    fn claude_config_dir_is_users_c_dir() {
        let f = fixture_tuned(fake_claude, |c| c.claude_config_dir = c.home.join(".claude-2"));
        let m = &f.manager;
        let (native, logged_in) = (f.home.join(".claude"), f.home.join(".claude-2"));
        assert_eq!(m.conf.known_dirs(), vec![logged_in.clone(), native.clone()]);
        let mut session = new_session(&f.home.to_string_lossy(), None, None, 0.0, "eeeeeeee-0000-4000-8000-000000000007");
        assert_eq!(m.conf.config_for(&session), logged_in, "nothing on disk yet: the configured dir");
        session["transcript"] = json!(m.conf.projects_dir().join("c--home").join("x.jsonl").to_string_lossy());
        let mut inner = m.inner();
        let plan = m.reserve_launch(&mut inner, &session, false).unwrap();
        Manager::end_launch(&mut inner, &plan.id);
        assert!(plan.spec.env_remove.iter().any(|k| k == "CLAUDE_CONFIG_DIR"), "an inherited value never leaks in");
        let set: Vec<&String> = plan.spec.env.iter().filter(|(k, _)| k == "CLAUDE_CONFIG_DIR").map(|(_, v)| v).collect();
        assert_eq!(set, vec![&logged_in.to_string_lossy().into_owned()]);
    }

    /// Codex P2: cbox.json moved from one custom dir to another: a chat keeps its own dir (stored, or
    /// recovered from its transcript under a trusted root) for resume, history and the env.
    #[test]
    fn a_config_dir_change_keeps_old_chats_in_their_dir() {
        let dir = tempfile::tempdir().unwrap();
        let home = dir.path().join("home");
        let (a, b) = (home.join("custom-a"), home.join("custom-b"));
        let mut conf = CboxConf::new(dir.path().join("cbox"), home.clone(), PathBuf::from("claude"), a.clone(), PathBuf::from("x"));
        let transcript = a.join("projects").join("c--home").join("s.jsonl");
        let mut session = new_session(&home.to_string_lossy(), None, None, 0.0, "s");
        session["config_dir"] = json!(a.to_string_lossy());
        session["transcript"] = json!(transcript.to_string_lossy());
        conf.claude_config_dir = b.clone();
        assert_eq!(conf.config_for(&session), a, "the stored launch dir");
        assert_eq!(conf.projects_for(&session), a.join("projects"));
        let mut old = session.clone();
        old.as_object_mut().unwrap().remove("config_dir");
        assert_eq!(conf.config_for(&old), a, "an old record: recovered from its transcript");
        session["config_dir"] = json!(dir.path().join("elsewhere").to_string_lossy());
        assert_eq!(conf.config_for(&session), a, "an untrusted stored dir is ignored");
        session["config_dir"] = json!(home.join("..").join("x").to_string_lossy());
        assert_eq!(conf.config_for(&session), a, "no `..`");
        old["transcript"] = json!(dir.path().join("outside").join("projects").join("c").join("s.jsonl").to_string_lossy());
        assert_eq!(conf.config_for(&old), b, "a transcript outside the trusted roots: the configured dir");
    }

    /// cbox.json pointed at `.claude`: `CLAUDE_CONFIG_DIR` is removed for a chat in `~/.claude` and
    /// set for a chat that lives in `.claude-2` (found by its transcript path or sid).
    #[test]
    fn claude_dir_override_and_claude_2_chats() {
        let f = fixture_tuned(fake_claude, |c| c.claude_config_dir = c.home.join(".claude"));
        let m = &f.manager;
        let (native, old) = (f.home.join(".claude"), f.home.join(".claude-2"));
        assert_eq!(m.conf.known_dirs(), vec![native.clone(), old.clone()]);
        let sid = "eeeeeeee-0000-4000-8000-000000000005";
        let old_proj = old.join("projects").join("c--home");
        std::fs::create_dir_all(&old_proj).unwrap();
        std::fs::write(old_proj.join(format!("{sid}.jsonl")), "{}\n").unwrap();
        let at = |dir: &Path| json!(dir.join("projects").join("c--home").join(format!("{sid}.jsonl")).to_string_lossy());
        assert_eq!(m.conf.config_for(&json!({"transcript": at(&native)})), native);
        assert_eq!(m.conf.config_for(&json!({"transcript": at(&old)})), old);
        assert_eq!(m.conf.projects_for(&json!({"transcript": at(&old)})), old.join("projects"));
        let elsewhere = f.home.join("x").join("y").join(format!("{sid}.jsonl"));
        assert_eq!(m.conf.config_for(&json!({"transcript": elsewhere.to_string_lossy()})), native, "an unknown dir");
        assert_eq!(m.conf.config_for(&json!({"sid": sid})), old, "no stored path: found by its sid");
        assert_eq!(m.conf.config_for(&json!({"sid": "ffffffff-0000-4000-8000-000000000006"})), native);
        let env_of = |session: &Value| {
            let mut inner = m.inner();
            let plan = m.reserve_launch(&mut inner, session, true).unwrap();
            Manager::end_launch(&mut inner, &plan.id);
            assert!(plan.spec.env_remove.iter().any(|k| k == "CLAUDE_CONFIG_DIR"), "an inherited value never leaks in");
            plan.spec.env.iter().find(|(k, _)| k == "CLAUDE_CONFIG_DIR").map(|(_, v)| PathBuf::from(v))
        };
        let mut session = new_session(&f.home.to_string_lossy(), None, None, 0.0, sid);
        session["transcript"] = at(&native);
        assert_eq!(env_of(&session), None, "default Claude: no override");
        session["transcript"] = at(&old);
        assert_eq!(env_of(&session), Some(old.clone()), "an old chat resumes in its own dir");
    }

    #[cfg(unix)]
    #[test]
    fn transcript_links_are_refused() {
        let f = fixture();
        let m = &f.manager;
        let sid = "dddddddd-0000-4000-8000-000000000004";
        let outside = f.home.join("outside");
        std::fs::create_dir_all(&outside).unwrap();
        let projects = m.conf.projects_dir();
        std::os::unix::fs::symlink(&outside, projects.join("linked")).unwrap();
        let path = projects.join("linked").join(format!("{sid}.jsonl"));
        assert!(!m.valid_transcript(&projects, &path.to_string_lossy(), sid), "a linked folder, file not written yet");
        std::fs::write(outside.join(format!("{sid}.jsonl")), "{}\n").unwrap();
        assert!(!m.valid_transcript(&projects, &path.to_string_lossy(), sid));
        assert_eq!(find_transcript(&projects, sid), None, "the search skips linked folders");
        let real = f.projects.join(format!("{sid}.jsonl"));
        assert!(m.valid_transcript(&projects, &real.to_string_lossy(), sid));
    }

    #[cfg(unix)]
    #[test]
    fn trust_dialog_waits_then_presses_down() {
        let f = fixture();
        let script = f.home.join("trust");
        std::fs::write(&script, "#!/bin/sh\nprintf ' > No, exit\\n   Yes, I trust this folder\\n'\nexec cat\n").unwrap();
        use std::os::unix::fs::PermissionsExt;
        std::fs::set_permissions(&script, std::fs::Permissions::from_mode(0o755)).unwrap();
        let mut conf = f.manager.conf.clone();
        conf.claude_exe = script;
        let tm = Manager::new(conf, PtyHost::new(), Arc::new(|_, _| Ok(())), Arc::new(|_| {}));
        let clock = f.clock.clone();
        tm.set_clock(Box::new(move || clock.load(Ordering::SeqCst) as f64));
        let id = tm.create(&json!({"cwd": f.home.to_string_lossy()})).unwrap()["session"]["id"].as_str().unwrap().to_owned();
        let screen = |tm: &Manager| tm.host.get(&pty_name(&id)).map(|p| p.capture(20)).unwrap_or_default();
        assert!((0..200).any(|_| { std::thread::sleep(Duration::from_millis(20)); screen(&tm).contains("Yes, I trust") }));
        tm.tick();
        tm.tick(); // 1.9.2: settles TRUST_SETTLE (0.5 s), not 1.5 s
        std::thread::sleep(Duration::from_millis(300));
        assert!(!screen(&tm).contains("^[[B"), "no key while the dialog is still drawing");
        f.advance(1);
        tm.tick();
        assert!((0..100).any(|_| { std::thread::sleep(Duration::from_millis(20)); screen(&tm).contains("^[[B") }), "{}", screen(&tm));
        assert_eq!(state_of(&tm.get(&id).unwrap()), "starting");
        tm.host.kill_all();
    }

    #[cfg(unix)]
    #[test]
    fn logged_out_screen_stops_with_an_error() {
        let f = fixture();
        let script = f.home.join("logged-out");
        std::fs::write(&script, "#!/bin/sh\nprintf 'Select login method:\\n'\nexec cat\n").unwrap();
        use std::os::unix::fs::PermissionsExt;
        std::fs::set_permissions(&script, std::fs::Permissions::from_mode(0o755)).unwrap();
        let mut conf = f.manager.conf.clone();
        conf.claude_exe = script;
        let lm = Manager::new(conf, PtyHost::new(), Arc::new(|_, _| Ok(())), Arc::new(|_| {}));
        let cursor = lm.bus.cursor();
        let id = lm.create(&json!({"cwd": f.home.to_string_lossy()})).unwrap()["session"]["id"].as_str().unwrap().to_owned();
        for _ in 0..100 {
            lm.tick();
            if state_of(&lm.get(&id).unwrap()) == "stopped" {
                break;
            }
            std::thread::sleep(Duration::from_millis(30));
        }
        let s = lm.get(&id).unwrap();
        assert_eq!(s["state"], "stopped");
        assert_eq!(s["error"], "logged_out");
        // Round 4: the logged-out card goes out with the stop's status, carrying its epoch.
        assert_eq!(s["prompt"]["title"], LOGGED_OUT);
        let (events, _) = lm.bus.since(Some(&cursor));
        let statuses: Vec<Value> = events.unwrap().into_iter().filter(|(_, kind, _)| kind == "status")
            .map(|(_, _, data)| serde_json::from_str(&data).unwrap()).collect();
        let last = statuses.last().unwrap();
        assert_eq!((last["prompt"]["title"].as_str(), last["epoch"].as_u64()), (Some(LOGGED_OUT), s["epoch"].as_u64()), "{statuses:?}");
        assert!(lm.host.get(&pty_name(&id)).is_none());
    }

    /// Real claude.exe on pc (haiku, one tiny prompt). Run by hand:
    /// `K2_SMOKE_HOOK_EXE=<built pc-agent.exe> cargo test real_claude_smoke -- --ignored --nocapture`.
    #[cfg(windows)]
    #[test]
    #[ignore = "starts the real claude.exe; run by hand on pc"]
    fn real_claude_smoke() {
        let profile = PathBuf::from(std::env::var_os("USERPROFILE").unwrap());
        let hook_exe = PathBuf::from(std::env::var_os("K2_SMOKE_HOOK_EXE").expect("K2_SMOKE_HOOK_EXE"));
        let dir = tempfile::tempdir().unwrap();
        let mut conf = CboxConf::new(dir.path().join("cbox"), profile.clone(), profile.join(".local").join("bin").join("claude.exe"),
                                     profile.join(".claude-2"), hook_exe);
        conf.paste_delay = 1.5;
        // A throwaway working dir (goes through the trust dialog).
        let work = dir.path().join("work");
        std::fs::create_dir_all(&work).unwrap();
        conf.cwds = vec![work.to_string_lossy().into_owned()];
        let logs = Arc::new(Mutex::new(Vec::<String>::new()));
        let sink = logs.clone();
        let m = Manager::new(conf, PtyHost::new(), Arc::new(|_, _| Ok(())), Arc::new(move |l| sink.lock().unwrap().push(l.to_owned())));
        let s = m.create(&json!({"cwd": work.to_string_lossy(), "model": "haiku", "text": "Reply with exactly: k2 smoke ok",
                                 "client_id": "smoke-1"})).unwrap();
        let id = s["session"]["id"].as_str().unwrap().to_owned();
        eprintln!("session {id} cwd {}", work.display());
        let started = std::time::Instant::now();
        let mut seen = Vec::new();
        let mut answered = false;
        while started.elapsed() < Duration::from_secs(120) {
            m.tick();
            let st = state_of(&m.get(&id).unwrap()).to_owned();
            if seen.last() != Some(&st) {
                eprintln!("{:>5.1}s state {st}", started.elapsed().as_secs_f64());
                seen.push(st.clone());
            }
            if st == "stopped" {
                break;
            }
            let msgs = m.all_messages(&id).unwrap();
            if st == "idle" && msgs.iter().any(|x| x["role"] == "assistant" && x["text"].as_str().unwrap_or("").contains("smoke ok")) {
                answered = true;
                break;
            }
            std::thread::sleep(Duration::from_millis(500));
        }
        let session = m.get(&id).unwrap();
        let hooks = std::fs::read_to_string(m.conf.root.join(&id).join("hooks.jsonl")).unwrap_or_default();
        eprintln!("states {seen:?}\ntranscript {}\nhook events {:?}", session["transcript"],
                  hooks.lines().filter_map(|l| serde_json::from_str::<Value>(l).ok()).map(|v| v["event"].clone()).collect::<Vec<_>>());
        eprintln!("screen:\n{}", m.host.get(&pty_name(&id)).map(|p| p.capture(40)).unwrap_or_default());
        let user_text = m.all_messages(&id).unwrap().iter().find(|x| x["role"] == "user").map(|x| x["text"].clone());
        eprintln!("first user text {user_text:?}");
        let first = m.all_messages(&id).unwrap().into_iter().find(|x| x["role"] == "user").unwrap_or_default();
        eprintln!("first user delivery {} client_id {}", first["delivery"], first["client_id"]);
        let pid = m.host.get(&pty_name(&id)).and_then(|p| p.pid());
        m.close(&id).unwrap();
        let closed = (0..200).find_map(|_| {
            std::thread::sleep(Duration::from_millis(100));
            m.get(&id).ok().filter(|s| s["state"] != "closing")
        }).unwrap_or_else(|| m.get(&id).unwrap());
        eprintln!("closed {} pid {pid:?} logs {:?}", closed["state"], logs.lock().unwrap());
        assert!(answered, "no answer");
        // The stray-key bug put a character in front of the first message right after the trust dialog.
        assert_eq!(user_text, Some(json!("Reply with exactly: k2 smoke ok")), "first message altered");
        assert!(hooks.contains("SessionStart"), "hook sink not reached");
        assert_eq!((&first["client_id"], &first["delivery"]), (&json!("smoke-1"), &json!("delivered")));
        assert_eq!(closed["state"], "stopped");
        assert!(m.host.get(&pty_name(&id)).is_none());
    }

    /// Real claude.exe on pc: `/model` opens a picker; the session shows it as a prompt and a
    /// send meanwhile is refused 409 `prompt_open` (never typed into the picker). Run by hand like
    /// [`real_claude_smoke`].
    #[cfg(windows)]
    #[test]
    #[ignore = "starts the real claude.exe; run by hand on pc"]
    fn real_claude_menu_refuses_send() {
        let profile = PathBuf::from(std::env::var_os("USERPROFILE").unwrap());
        let hook_exe = PathBuf::from(std::env::var_os("K2_SMOKE_HOOK_EXE").expect("K2_SMOKE_HOOK_EXE"));
        let dir = tempfile::tempdir().unwrap();
        let mut conf = CboxConf::new(dir.path().join("cbox"), profile.clone(), profile.join(".local").join("bin").join("claude.exe"),
                                     profile.join(".claude-2"), hook_exe);
        let work = dir.path().join("work");
        std::fs::create_dir_all(&work).unwrap();
        conf.cwds = vec![work.to_string_lossy().into_owned()];
        let m = Manager::new(conf, PtyHost::new(), Arc::new(|_, _| Ok(())), Arc::new(|_| {}));
        let id = m.create(&json!({"cwd": work.to_string_lossy(), "model": "haiku"})).unwrap()["session"]["id"].as_str().unwrap().to_owned();
        let screen = |m: &Manager| m.host.get(&pty_name(&id)).map(|p| p.capture(40)).unwrap_or_default();
        let started = std::time::Instant::now();
        while started.elapsed() < Duration::from_secs(60) && state_of(&m.get(&id).unwrap()) != "idle" {
            m.tick();
            std::thread::sleep(Duration::from_millis(500));
        }
        m.send(&id, &json!({"text": "/model", "client_id": "menu-1"})).unwrap();
        let mut waiting = false;
        for _ in 0..40 {
            m.tick();
            std::thread::sleep(Duration::from_millis(500));
            if state_of(&m.get(&id).unwrap()) == "waiting" {
                waiting = true;
                break;
            }
        }
        let pane = screen(&m);
        eprintln!("screen:\n{pane}\nparsed {:?}", dialog_on(&pane).map(|(p, _)| (p.kind, p.title, p.options.len())));
        let refused = m.send(&id, &json!({"text": "typed while the menu is open", "client_id": "menu-2"}));
        eprintln!("prompt {}\nsend while open: {:?}", m.get(&id).unwrap()["prompt"], refused.as_ref().map_err(|e| (e.status, e.code)));
        m.close(&id).unwrap();
        std::thread::sleep(Duration::from_secs(6));
        let transcript = std::fs::read_to_string(m.get(&id).unwrap()["transcript"].as_str().unwrap_or_default()).unwrap_or_default();
        assert!(waiting, "the picker never showed as a prompt");
        assert_eq!(refused.unwrap_err().code, "prompt_open");
        assert!(!transcript.contains("typed while the menu"), "never typed");
    }

    /// Diagnostic for the stray first character: idle screen before any paste, then send().
    #[cfg(windows)]
    #[test]
    #[ignore = "starts the real claude.exe; run by hand on pc"]
    fn real_claude_input_line() {
        let profile = PathBuf::from(std::env::var_os("USERPROFILE").unwrap());
        let hook_exe = PathBuf::from(std::env::var_os("K2_SMOKE_HOOK_EXE").expect("K2_SMOKE_HOOK_EXE"));
        let dir = tempfile::tempdir().unwrap();
        let conf = CboxConf::new(dir.path().join("cbox"), profile.clone(), profile.join(".local").join("bin").join("claude.exe"),
                                 profile.join(".claude-2"), hook_exe);
        let m = Manager::new(conf, PtyHost::new(), Arc::new(|_, _| Ok(())), Arc::new(|_| {}));
        let id = m.create(&json!({"cwd": profile.to_string_lossy(), "model": "haiku"})).unwrap()["session"]["id"].as_str().unwrap().to_owned();
        let input_lines = |m: &Manager| m.host.get(&pty_name(&id)).map(|p| p.capture(60)).unwrap_or_default()
            .lines().filter(|l| l.trim_start().starts_with('>') || l.trim_start().starts_with('❯')).map(|l| format!("{:?}", l.trim_end())).collect::<Vec<_>>();
        let started = std::time::Instant::now();
        while started.elapsed() < Duration::from_secs(60) && state_of(&m.get(&id).unwrap()) != "idle" {
            m.tick();
            eprintln!("{:>5.1}s {} input {:?}", started.elapsed().as_secs_f64(), state_of(&m.get(&id).unwrap()), input_lines(&m));
            std::thread::sleep(Duration::from_millis(500));
        }
        for _ in 0..6 {
            m.tick();
            std::thread::sleep(Duration::from_millis(500));
        }
        eprintln!("idle+3s input {:?}", input_lines(&m));
        m.send(&id, &json!({"text": "Reply with exactly: k2 diag ok"})).unwrap();
        let mut answered = false;
        for _ in 0..120 {
            m.tick();
            std::thread::sleep(Duration::from_millis(500));
            let msgs = m.all_messages(&id).unwrap();
            if let Some(u) = msgs.iter().find(|x| x["role"] == "user") {
                eprintln!("user text {:?}", u["text"]);
                if msgs.iter().any(|x| x["role"] == "assistant" && x["text"].as_str().unwrap_or("").contains("diag ok")) {
                    answered = true;
                    break;
                }
            }
        }
        m.close(&id).unwrap();
        std::thread::sleep(Duration::from_secs(8));
        assert!(answered);
    }

    // ------------------------------------------------------------ K9 (1.6.4): End session, input_raced

    /// ⋮ → End session (reference app `end`): the tree is killed at once (no `/exit`, even with a long close
    /// timeout), the viewer leaves with it, the chat is archived with `window` false, the
    /// reservation is released, and End again (also on a stopped chat) succeeds.
    #[cfg(unix)]
    #[test]
    fn end_kills_at_once_archives_and_is_idempotent() {
        let f = fixture_tuned(fake_claude, |c| c.close_timeout = Duration::from_secs(20));
        let m = &f.manager;
        let home = f.home.to_string_lossy().into_owned();
        let id = m.create(&json!({"cwd": home})).unwrap()["session"]["id"].as_str().unwrap().to_owned();
        assert!(f.wait_screen(&id, "Claude ready"));
        let proc = m.host.get(&pty_name(&id)).unwrap();
        {
            // As if Show had opened the PC viewer (no viewer server in tests).
            let mut inner = m.inner();
            m.update(&mut inner, &id, vec![("window", json!(true))]);
        }
        let (_, _rx, viewer) = proc.attach();
        let released = std::thread::spawn({
            let proc = proc.clone();
            move || {
                // The relay drops its guard once it sees the exit (as viewer.rs does).
                while proc.exit_code().is_none() {
                    std::thread::sleep(Duration::from_millis(10));
                }
                drop(viewer);
            }
        });
        let cursor = m.bus.cursor();
        let started = std::time::Instant::now();
        let ended = m.end(&id).unwrap();
        assert!(started.elapsed() < Duration::from_secs(5), "killed at once, not after /exit + close_timeout");
        released.join().unwrap();
        assert_eq!(ended["state"], "archived");
        assert_eq!(ended["window"], false);
        assert!(ended["archived_at"].as_f64().is_some());
        assert!(proc.exit_code().is_some(), "claude is gone");
        assert_eq!(proc.viewers(), 0, "the viewer left before End answered");
        assert!(m.host.get(&pty_name(&id)).is_none());
        assert!(m.inner().busy.is_empty(), "reservation released");
        assert!(!f.screen(&id).contains("/exit"), "nothing typed: End kills");
        let (events, _) = m.bus.since(Some(&cursor));
        assert!(events.unwrap().iter().any(|e| e.1 == "session" && e.2.contains("\"archived\"")), "every client hears it");
        assert!(m.sessions(false).unwrap().iter().all(|s| s["id"] != id.as_str()), "the tab goes");
        assert!(m.sessions(true).unwrap().iter().any(|s| s["id"] == id.as_str()), "History keeps it");
        // Idempotent.
        assert_eq!(m.end(&id).unwrap()["state"], "archived");
        assert_eq!(m.resume(&id).unwrap_err().code, "archived");
        // A stopped chat is only archived.
        let other = m.create(&json!({"cwd": home})).unwrap()["session"]["id"].as_str().unwrap().to_owned();
        assert!(f.wait_screen(&other, "Claude ready"));
        let epoch = Manager::epoch_of(&m.inner(), &other);
        assert_eq!(m.stop(&other, epoch, None, false).unwrap()["state"], "stopped");
        assert_eq!(m.end(&other).unwrap()["state"], "archived");
        assert!(m.end("no-such-session").is_err());
        m.host.kill_all();
    }

    /// End waits for a lifecycle step in flight instead of refusing it, and gives up with 409
    /// `busy` only when the step never finishes.
    #[cfg(unix)]
    #[test]
    fn end_waits_for_a_step_in_flight() {
        let f = fixture();
        let m = &f.manager;
        let home = f.home.to_string_lossy().into_owned();
        let id = m.create(&json!({"cwd": home})).unwrap()["session"]["id"].as_str().unwrap().to_owned();
        assert!(f.wait_screen(&id, "Claude ready"));
        m.inner().busy.insert(id.clone());
        let me = m.me.upgrade().unwrap();
        let freer = std::thread::spawn({
            let (me, id) = (me.clone(), id.clone());
            move || {
                std::thread::sleep(Duration::from_millis(300));
                me.inner().busy.remove(&id);
            }
        });
        assert_eq!(m.end(&id).unwrap()["state"], "archived");
        freer.join().unwrap();
        // Held for good (close_timeout 300 ms + 3 s): refused, nothing changed.
        let other = m.create(&json!({"cwd": home})).unwrap()["session"]["id"].as_str().unwrap().to_owned();
        assert!(f.wait_screen(&other, "Claude ready"));
        m.inner().busy.insert(other.clone());
        let refused = m.end(&other).unwrap_err();
        assert_eq!((refused.status, refused.code), (409, "busy"));
        assert_ne!(f.state(&other), "archived");
        m.inner().busy.remove(&other);
        m.host.kill_all();
    }

    /// End on a close already in flight (its /exit wait still running): the tree is killed once
    /// (not again every 50 ms lap while End waits), then the chat is archived once the close's
    /// own stop lands.
    #[cfg(unix)]
    #[test]
    fn end_kills_a_close_in_flight_once() {
        let f = fixture();
        let m = &f.manager;
        let home = f.home.to_string_lossy().into_owned();
        let id = m.create(&json!({"cwd": home})).unwrap()["session"]["id"].as_str().unwrap().to_owned();
        assert!(f.wait_screen(&id, "Claude ready"));
        let proc = m.host.get(&pty_name(&id)).unwrap();
        // As a close does: reserve, mark closing; its stop lands 400 ms later.
        let epoch = {
            let mut inner = m.inner();
            inner.busy.insert(id.clone());
            m.begin_close(&mut inner, &id)
        };
        let me = m.me.upgrade().unwrap();
        let closer = std::thread::spawn({
            let (me, id) = (me.clone(), id.clone());
            move || {
                std::thread::sleep(Duration::from_millis(400));
                let _ = me.stop(&id, epoch, None, true);
            }
        });
        let ended = m.end(&id).unwrap();
        closer.join().unwrap();
        assert_eq!(ended["state"], "archived");
        assert!(proc.exit_code().is_some());
        // One kill from End's wait loop, one from the close's own stop: not one per lap.
        assert_eq!(proc.kill_calls(), 2);
        assert!(m.inner().busy.is_empty());
        m.host.kill_all();
    }

    /// The kill not confirmed: 500 `close_failed`, the chat stays `closing` with the archive
    /// pending and no reservation; the monitor's retried stop then kills it and archives it.
    #[cfg(unix)]
    #[test]
    fn end_with_a_failed_kill_archives_after_the_monitor_retry() {
        let f = fixture();
        let m = &f.manager;
        let (id, proc) = f.idle_session();
        proc.refuse_kills(1);
        let failed = m.end(&id).unwrap_err();
        assert_eq!((failed.status, failed.code), (500, "close_failed"));
        let session = m.get(&id).unwrap();
        assert_eq!(session["state"], "closing");
        assert_eq!(session["error"], "close_failed");
        assert!(proc.exit_code().is_none(), "nothing was killed");
        assert!(m.inner().rt.get(&id).is_some_and(|rt| rt.archive_pending), "the archive waits for the retry");
        assert!(m.inner().busy.is_empty(), "reservation released");
        // The monitor's process check (every check_interval in tick) retries the stop.
        m.check_procs();
        assert_eq!(f.state(&id), "archived");
        assert!(proc.exit_code().is_some(), "the retry killed it");
        assert_eq!(m.get(&id).unwrap()["window"], false);
        m.host.kill_all();
    }

    /// A stopped chat whose process somehow outlived it: End kills the leftover too. Its kill
    /// failing → 500 `close_failed`, the process stays tracked, nothing archived; End again
    /// kills it and archives.
    #[cfg(unix)]
    #[test]
    fn end_kills_a_leftover_process_of_a_stopped_chat() {
        let f = fixture();
        let m = &f.manager;
        let home = f.home.to_string_lossy().into_owned();
        let id = m.create(&json!({"cwd": home})).unwrap()["session"]["id"].as_str().unwrap().to_owned();
        assert!(f.wait_screen(&id, "Claude ready"));
        let proc = m.host.get(&pty_name(&id)).unwrap();
        {
            // A stop that lost track of its process: the chat reads stopped, claude still runs.
            let mut inner = m.inner();
            m.update(&mut inner, &id, vec![("state", json!("stopped"))]);
        }
        proc.refuse_kills(1);
        let failed = m.end(&id).unwrap_err();
        assert_eq!((failed.status, failed.code), (500, "close_failed"));
        assert_eq!(f.state(&id), "stopped", "not archived while it runs");
        assert!(m.inner().rt.get(&id).and_then(|rt| rt.proc.clone()).is_some_and(|p| Arc::ptr_eq(&p, &proc)), "still tracked");
        assert!(m.inner().busy.is_empty());
        assert!(proc.exit_code().is_none());
        assert_eq!(m.end(&id).unwrap()["state"], "archived");
        assert!(proc.exit_code().is_some(), "the leftover is gone");
        assert!(m.inner().rt.get(&id).is_none_or(|rt| rt.proc.is_none()));
        m.host.kill_all();
    }

    /// r164-d P3-1: a stopped chat whose main process exited while something it started still
    /// runs (same process group / job): End kills the tree anyway (killing an already-dead tree is
    /// a no-op), so nothing of it is left behind.
    #[cfg(unix)]
    #[test]
    fn end_kills_the_tree_of_a_stopped_chat_whose_main_process_exited() {
        let f = fixture_with(|dir| {
            let path = dir.join("fake-claude");
            let start = format!("(trap '' HUP; exec sleep 300) &\necho $! > '{}'", dir.join("child.pid").display());
            std::fs::write(&path, claude_script(dir, &start)).unwrap();
            use std::os::unix::fs::PermissionsExt;
            std::fs::set_permissions(&path, std::fs::Permissions::from_mode(0o755)).unwrap();
            path
        });
        let m = &f.manager;
        let home = f.home.to_string_lossy().into_owned();
        let id = m.create(&json!({"cwd": home})).unwrap()["session"]["id"].as_str().unwrap().to_owned();
        assert!(f.wait_screen(&id, "Claude ready"));
        let proc = m.host.get(&pty_name(&id)).unwrap();
        let pid_file = f.root.parent().unwrap().join("child.pid");
        let child: i32 = std::fs::read_to_string(&pid_file).unwrap().trim().parse().unwrap();
        let alive = |pid: i32| unsafe { libc::kill(pid, 0) } == 0;
        assert!(alive(child));
        {
            // The chat reads stopped and only its main process is gone (no tree kill happened).
            let mut inner = m.inner();
            m.update(&mut inner, &id, vec![("state", json!("stopped"))]);
        }
        unsafe { libc::kill(proc.pid().unwrap() as i32, libc::SIGKILL) };
        assert!(proc.wait_exit(Duration::from_secs(5)), "main process exited");
        assert!(alive(child), "its child still runs");
        let kills = proc.kill_calls();
        assert_eq!(m.end(&id).unwrap()["state"], "archived");
        assert_eq!(proc.kill_calls(), kills + 1, "the exited proc's tree is killed, not skipped");
        assert!((0..100).any(|_| { std::thread::sleep(Duration::from_millis(20)); !alive(child) }), "the child is gone");
        assert!(m.host.get(&pty_name(&id)).is_none(), "forgotten by the host");
        assert!(m.inner().rt.get(&id).is_none_or(|rt| rt.proc.is_none()));
        // End again on the archived chat: nothing left to kill, still fine.
        assert_eq!(m.end(&id).unwrap()["state"], "archived");
        m.host.kill_all();
    }

    /// The archive can't be saved: 500 `save_failed`, the chat is rolled back to what it was (and
    /// the reservation released); End again once the registry saves archives it.
    #[cfg(unix)]
    #[test]
    fn end_rolls_back_when_the_archive_is_not_saved() {
        let f = fixture();
        let m = &f.manager;
        let home = f.home.to_string_lossy().into_owned();
        let id = m.create(&json!({"cwd": home})).unwrap()["session"]["id"].as_str().unwrap().to_owned();
        assert!(f.wait_screen(&id, "Claude ready"));
        let epoch = Manager::epoch_of(&m.inner(), &id);
        assert_eq!(m.stop(&id, epoch, None, false).unwrap()["state"], "stopped");
        // The registry file can't be replaced (a folder sits where it goes).
        let reg = f.root.join("sessions.json");
        let _ = std::fs::remove_file(&reg);
        std::fs::create_dir_all(reg.join("x")).unwrap();
        let failed = m.end(&id).unwrap_err();
        std::fs::remove_dir_all(&reg).unwrap();
        assert_eq!((failed.status, failed.code), (500, "save_failed"));
        let session = m.get(&id).unwrap();
        assert_eq!(session["state"], "stopped", "rolled back");
        assert!(session["archived_at"].is_null());
        assert!(m.inner().busy.is_empty());
        assert_eq!(m.end(&id).unwrap()["state"], "archived");
        m.host.kill_all();
    }

    /// reference app `prompt_raced`: a dialog that opens during the paste pause (Enter withheld) only shows
    /// its prompt card; no `input_raced` goes out (reference app sends that only when input actually reached
    /// a dialog) and nothing more is typed.
    #[cfg(unix)]
    #[test]
    fn a_dialog_during_the_paste_pause_shows_the_card_without_input_raced() {
        let f = menu_fixture_tuned("printf 'Claude ready\\n'", |c| c.paste_enter_delay = Duration::from_millis(500));
        let m = &f.manager;
        let (id, _proc) = f.idle_session();
        let cursor = m.bus.cursor();
        m.send(&id, &json!({"text": "MENU1\nrest of it", "client_id": "r-1"})).unwrap();
        assert!(f.ticks_until(|| f.delivery(&id, "r-1") == "failed"), "{}", f.delivery(&id, "r-1"));
        let (events, _) = m.bus.since(Some(&cursor));
        let events = events.unwrap();
        assert!(events.iter().all(|e| e.1 != "input_raced"), "no input_raced: {events:?}");
        assert!(f.ticks_until(|| m.get(&id).unwrap()["prompt"].is_object()), "the dialog's card shows");
        m.host.kill_all();
    }

    /// A fake claude whose screen reads unclear once a paste lands (the user's pc, after a PTY
    /// resize: the Enter guard read the screen as unclear while the text really sat in Claude's
    /// box, and only a later resize made it readable; simulated here by drawing the paste over the
    /// box's bottom rule). A width change makes it redraw everything (like Claude Code's
    /// `syncTerminalSize`), which shows the box with the text again. Enter submits (with hooks).
    #[cfg(unix)]
    const STALE_FAKE: &str = r#"import hashlib, json, os, signal, time, tty
hist = ["Claude ready"]
draft = ""
pasting = False
def out(s):
    os.write(1, s.encode())
def cols():
    try:
        return os.get_terminal_size(1).columns
    except OSError:
        return 120
def draw():
    rule = "─" * cols()
    out("\x1b[2J\x1b[H" + "\r\n".join(hist) + "\r\n" + rule + "\r\n❯ " + draft + "\x1b7\r\n" + rule + "\r\n  medium /effort\x1b8")
def stale():
    out("\x1b[%d;1H\x1b[2K❯ %s" % (len(hist) + 3, draft))
def hooks(text):
    settings = os.environ.get("CBOX_SETTINGS", "")
    root = os.environ.get("HOME_HUB_CBOX_ROOT", "")
    if not settings or not root:
        return
    chat = os.path.basename(os.path.dirname(settings))
    digest = hashlib.sha256(" ".join(text.split()).encode()).hexdigest()[:16]
    launch = os.environ.get("HOME_HUB_CBOX_LAUNCH", "")
    with open(os.path.join(root, chat, "hooks.jsonl"), "a", encoding="utf-8") as f:
        for row in ({"event": "UserPromptSubmit", "prompt_sha": digest}, {"event": "Stop"}):
            row.update({"ts": time.time(), "launch": launch})
            f.write(json.dumps(row) + "\n")
signal.signal(signal.SIGWINCH, lambda *_: draw())
tty.setraw(0)
draw()
pending = ""
while True:
    data = os.read(0, 4096)
    if not data:
        break
    pending += data.decode("utf-8", "replace")
    while pending:
        if pending.startswith("\x1b[200~"):
            pasting, pending = True, pending[6:]
        elif pending.startswith("\x1b[201~"):
            pasting, pending = False, pending[6:]
            stale()
        elif pending[0] == "\x1b":
            if len(pending) < 6:
                break
            pending = pending[1:]
        else:
            c, pending = pending[0], pending[1:]
            if c == "\r" and not pasting:
                if draft:
                    hist.append("❯ " + draft)
                    hooks(draft)
                    draft = ""
                draw()
            elif c >= " ":
                draft += c
"#;

    /// the user 2026-11-22 ("has to send a few times until it actually sends"): the paste reached
    /// Claude's input box but pc-agent's screen model read unclear right before the Enter (a stale
    /// model after a resize), so the Enter was withheld (`not_submitted`) and every retry waited
    /// until a phone terminal tab resized the PTY. Now the Enter guard makes Claude redraw (a
    /// one-column resize there and back) and presses Enter once the box shows that very text:
    /// delivered on the first send, typed once, submitted once, the size as it was.
    #[cfg(unix)]
    #[test]
    fn a_stale_screen_before_the_enter_is_redrawn_and_the_message_goes_on_the_first_send() {
        let f = fixture_with(|dir| {
            let py = dir.join("stale-claude.py");
            std::fs::write(&py, STALE_FAKE).unwrap();
            let path = dir.join("fake-claude");
            std::fs::write(&path, format!("#!/bin/sh\nCBOX_SETTINGS=\"$4\" exec python3 '{}'\n", py.display())).unwrap();
            use std::os::unix::fs::PermissionsExt;
            std::fs::set_permissions(&path, std::fs::Permissions::from_mode(0o755)).unwrap();
            path
        });
        let m = &f.manager;
        let (id, proc) = f.idle_session();
        let size = proc.size();
        m.send(&id, &json!({"text": "what files are in this folder", "client_id": "st-1"})).unwrap();
        assert!(f.ticks_until(|| matches!(f.delivery(&id, "st-1").as_str(), "delivered" | "failed")), "{}", f.delivery(&id, "st-1"));
        assert_eq!(f.delivery(&id, "st-1"), "delivered", "{}", f.screen(&id));
        let screen = f.screen(&id);
        assert_eq!(screen.matches("❯ what files are in this folder").count(), 1, "submitted once: {screen}");
        let hooks = std::fs::read_to_string(f.root.join(&id).join("hooks.jsonl")).unwrap_or_default();
        assert_eq!(hooks.matches("UserPromptSubmit").count(), 1, "{hooks}");
        assert!((0..100).any(|_| { std::thread::sleep(Duration::from_millis(20)); proc.size() == size && !proc.resizing() }), "size restored: {:?}", proc.size());
        m.host.kill_all();
    }
}
