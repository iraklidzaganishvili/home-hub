//! Live session state from Claude Code's own hook events (design: the live-state notes
//! sections B and C).
//!
//! `pc-agent.exe hook ev` (global async hooks, [`super::hook::ev_main`]) appends one compact row per
//! hook event to `<state_base>\home-hub\events\<session_id>.jsonl` (`%LOCALAPPDATA%` on Windows). [`Live`] folds one session's rows
//! into what Claude is doing (pure and replayable: folding row by row equals folding all at once).
//! [`Live::view`] adds the pid-file / transcript fallbacks without touching the fold. [`LiveHub`]
//! tails the files for the managers (PC chats in computer.rs, phone chats in sessions.rs); a new
//! hub folds a whole file from its start, so a pc-agent restart sees the session as it is (F4).
//!
//! Nothing here may panic on odd input: every row field is optional, unknown events change nothing.

use std::collections::{BTreeMap, HashMap, HashSet, VecDeque};
use std::ffi::OsString;
use std::fs::File;
use std::io::{Read, Seek, SeekFrom, Write};
use std::path::{Path, PathBuf};

use serde_json::{Value, json};

/// Absolute path that overrides the events dir (tests, the isolated pre-deploy check).
pub const EVENTS_ENV: &str = "HOME_HUB_EVENTS_DIR";
/// A log over this is renamed to `<sid>.prev.jsonl` by the next hook before it appends.
pub const ROTATE_AT: u64 = 4 << 20;
/// Longest tool summary kept on disk.
pub const SUM_MAX: usize = 160;
/// Logs of sessions that are not running are deleted after this.
pub const KEEP_FOR: f64 = 7.0 * 86400.0;
/// A hub forgets a session it was not asked about for this long (the file stays).
const FORGET_AFTER: f64 = 600.0;
/// Tool ids whose Post came before their Pre (async hooks race): remembered, newest last.
const DONE_MAX: usize = 128;
/// Agents listed on the wire (newest first); `agents_running` counts them all.
const AGENTS_SHOWN: usize = 5;
/// Most bytes one poll reads.
const MAX_POLL: u64 = 16 << 20;
/// A pid-file `idle` this much newer than the newest row ends a turn whose Stop never came (F1).
pub const PID_IDLE_GRACE: f64 = 1.5;
/// The same while a tool is still in flight (its Post hook was lost with the interrupt).
pub const PID_IDLE_GRACE_TOOL: f64 = 5.0;
/// A pid-file `busy` this much newer than a wait ends the wait (answered on the PC, Post lost).
pub const WAIT_STUCK: f64 = 2.0;
/// Seconds of clock skew between the transcript and the hook rows.
const SKEW: f64 = 0.5;

/// `$HOME_HUB_EVENTS_DIR` when absolute, else `<state_base>\home-hub\events` ([`super::registry::state_base`]).
pub fn events_dir_from(env_dir: Option<OsString>, local: Option<OsString>) -> Option<PathBuf> {
    env_dir
        .map(PathBuf::from)
        .filter(|p| p.is_absolute())
        .or_else(|| local.map(|l| PathBuf::from(l).join("home-hub").join("events")))
}

pub fn events_dir() -> Option<PathBuf> {
    events_dir_from(std::env::var_os(EVENTS_ENV), super::registry::state_base())
}

/// `<dir>\<sid>.jsonl`; None for a session id that is no safe file name.
pub fn events_path(dir: &Path, sid: &str) -> Option<PathBuf> {
    super::pidfile::valid_session_id(sid).then(|| dir.join(format!("{sid}.jsonl")))
}

/// `<dir>\<sid>.prev.jsonl` (the rotated older half).
pub fn prev_path(dir: &Path, sid: &str) -> Option<PathBuf> {
    super::pidfile::valid_session_id(sid).then(|| dir.join(format!("{sid}.prev.jsonl")))
}

// ------------------------------------------------------------------ summaries

/// One-line summary of a tool call for the event log and the phone: the transcript's own tool
/// wording ([`super::transcript::tool_activity`]), secrets masked, at most [`SUM_MAX`] chars.
pub fn summarize(tool: &str, input: &Value) -> String {
    let raw = super::transcript::tool_activity(tool, input);
    let once = redact(&super::transcript::short(&raw, SUM_MAX * 3));
    super::transcript::short(&once, SUM_MAX)
}

const SECRET_WORDS: [&str; 7] = ["token", "secret", "password", "api_key", "api-key", "apikey", "bearer"];

/// Mask what follows a secret-looking word (`token`, `secret`, `password`, `api[_-]?key`, `bearer`,
/// any case): `TOKEN=abc` -> `TOKEN=***`, `--password hunter2` -> `--password ***`,
/// `Bearer eyJ..` -> `Bearer ***` (the regex of the design, without a regex crate).
pub fn redact(text: &str) -> String {
    let chars: Vec<char> = text.chars().collect();
    let lower: Vec<char> = chars.iter().map(|c| c.to_ascii_lowercase()).collect();
    let starts = |at: usize, word: &str| {
        let w: Vec<char> = word.chars().collect();
        lower.len() >= at + w.len() && lower[at..at + w.len()] == w[..]
    };
    let mut out = String::with_capacity(text.len());
    let mut i = 0;
    while i < chars.len() {
        let Some(word) = SECRET_WORDS.iter().find(|w| starts(i, w)) else {
            out.push(chars[i]);
            i += 1;
            continue;
        };
        let mut j = i + word.chars().count();
        // The rest of the word up to the first `=`/`:` in it (`_KEY=`, `s:`), then the separators.
        while j < chars.len() && !chars[j].is_whitespace() && chars[j] != '=' && chars[j] != ':' {
            j += 1;
        }
        let mut k = j;
        while k < chars.len() && matches!(chars[k], '=' | ':' | ' ') {
            k += 1;
        }
        let mut end = k;
        while end < chars.len() && !chars[end].is_whitespace() {
            end += 1;
        }
        out.extend(&chars[i..k]);
        if k > j && end > k {
            out.push_str("***");
            i = end;
        } else {
            i = k.max(i + 1);
        }
    }
    out
}

/// `{used, window, pct}` of a context window.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct Ctx {
    pub used: u64,
    pub window: u64,
    pub pct: u64,
}

/// The context use of the last main-chain assistant message: input + cache creation + cache read
/// tokens, over 1M when the model id ends in `[1m]` or the count is over 200k, else 200k.
pub fn ctx_from_usage(model: Option<&str>, usage: &Value) -> Option<Ctx> {
    let n = |k: &str| usage.get(k).and_then(Value::as_u64).unwrap_or(0);
    let used = n("input_tokens").saturating_add(n("cache_creation_input_tokens")).saturating_add(n("cache_read_input_tokens"));
    if used == 0 {
        return None;
    }
    let window = if model.is_some_and(|m| m.ends_with("[1m]")) || used > 200_000 { 1_000_000 } else { 200_000 };
    Some(Ctx { used, window, pct: (used.saturating_mul(100) / window).min(100) })
}

// ------------------------------------------------------------------ rows

/// One `background_tasks` entry of a Stop row.
#[derive(Clone, Debug, Default, PartialEq)]
pub struct Bg {
    pub id: String,
    pub kind: Option<String>,
    pub status: Option<String>,
}

/// One event-log row (`v:1`), every field optional but the event name.
#[derive(Clone, Debug, Default, PartialEq)]
pub struct Row {
    pub ts: f64,
    pub e: String,
    pub sid: Option<String>,
    pub prompt_id: Option<String>,
    /// Set when the event happened inside a subagent.
    pub agent: Option<String>,
    pub agent_type: Option<String>,
    pub tool: Option<String>,
    pub tuid: Option<String>,
    pub sum: Option<String>,
    pub err: Option<String>,
    /// PostToolUseFailure `is_interrupt`: Esc during the tool.
    pub intr: bool,
    pub ntype: Option<String>,
    pub src: Option<String>,
    pub model: Option<String>,
    pub reason: Option<String>,
    pub bg: Option<Vec<Bg>>,
    pub q: Option<Value>,
    /// A UserPromptSubmit Claude made itself (`<task-notification>`), not the user.
    pub system: bool,
}

fn text(v: &Value, k: &str) -> Option<String> {
    v.get(k).and_then(Value::as_str).filter(|s| !s.is_empty()).map(str::to_owned)
}

impl Row {
    /// None = not a row (no event name); wrong-typed fields read as absent.
    pub fn parse(v: &Value) -> Option<Row> {
        let e = text(v, "e")?;
        let bg = v.get("bg").and_then(Value::as_array).map(|items| {
            items
                .iter()
                .filter_map(|b| Some(Bg { id: text(b, "id")?, kind: text(b, "type"), status: text(b, "status") }))
                .collect()
        });
        Some(Row {
            ts: v.get("ts").and_then(Value::as_f64).filter(|t| t.is_finite()).unwrap_or(0.0),
            e,
            sid: text(v, "sid"),
            prompt_id: text(v, "prompt_id"),
            agent: text(v, "agent"),
            agent_type: text(v, "agent_type"),
            tool: text(v, "tool"),
            tuid: text(v, "tuid"),
            sum: text(v, "sum"),
            err: text(v, "err"),
            intr: v.get("intr").and_then(Value::as_bool).unwrap_or(false),
            ntype: text(v, "ntype"),
            src: text(v, "src"),
            model: text(v, "model"),
            reason: text(v, "reason"),
            bg,
            q: v.get("q").filter(|q| q.is_array()).cloned(),
            system: v.get("system").and_then(Value::as_bool).unwrap_or(false),
        })
    }

    /// Every row of a log's text; garbage and half lines are skipped.
    pub fn parse_lines(bytes: &[u8]) -> Vec<Row> {
        bytes
            .split(|b| *b == b'\n')
            .filter_map(|line| serde_json::from_slice::<Value>(line).ok())
            .filter_map(|v| Row::parse(&v))
            .collect()
    }
}

// ------------------------------------------------------------------ the fold

#[derive(Clone, Copy, Debug, Default, PartialEq, Eq, Hash)]
pub enum Phase {
    #[default]
    Starting,
    Working,
    Waiting,
    Idle,
    Stopped,
    /// Alive, but nothing tells what it does (no event log, no pid status).
    Unknown,
}

impl Phase {
    pub fn as_str(self) -> &'static str {
        match self {
            Phase::Starting => "starting",
            Phase::Working => "working",
            Phase::Waiting => "waiting",
            Phase::Idle => "idle",
            Phase::Stopped => "stopped",
            Phase::Unknown => "unknown",
        }
    }
}

#[derive(Clone, Debug, Default, PartialEq)]
pub struct Turn {
    /// The prompt id (`prompt_id` of the hook payloads).
    pub id: Option<String>,
    pub started_at: f64,
    pub system: bool,
    pub tools_done: u32,
}

#[derive(Clone, Debug, Default, PartialEq)]
pub struct Tool {
    pub name: String,
    pub sum: Option<String>,
    pub started_at: f64,
}

impl Tool {
    fn of(row: &Row) -> Tool {
        Tool { name: row.tool.clone().unwrap_or_else(|| "tool".into()), sum: row.sum.clone(), started_at: row.ts }
    }

    fn label(&self) -> String {
        self.sum.clone().unwrap_or_else(|| self.name.clone())
    }

    fn json(&self) -> Value {
        json!({"name": self.name, "summary": self.label(), "started_at": self.started_at})
    }
}

#[derive(Clone, Debug, Default, PartialEq)]
pub struct Agent {
    pub kind: Option<String>,
    pub started_at: f64,
    /// The subagent's own tool in flight.
    pub tool: Option<Tool>,
}

/// A `background_tasks` type that is not an agent: a background shell, a Monitor, an MCP task.
/// They are listed as `tasks`, never counted as agents (the user 12-03: the app said "1 agent running"
/// for every background shell).
fn is_task_kind(kind: Option<&str>) -> bool {
    matches!(kind, Some("shell" | "local_bash" | "bash" | "monitor" | "MCP task" | "mcp_task"))
}

/// The short noun of a task kind, for the activity line.
fn task_noun(kind: Option<&str>) -> &'static str {
    match kind {
        Some("shell" | "local_bash" | "bash") => "shell",
        Some("monitor") => "monitor",
        _ => "task",
    }
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum WaitKind {
    Question,
    Plan,
    Permission,
    Elicitation,
}

impl WaitKind {
    pub fn as_str(self) -> &'static str {
        match self {
            WaitKind::Question => "question",
            WaitKind::Plan => "plan",
            WaitKind::Permission => "permission",
            WaitKind::Elicitation => "elicitation",
        }
    }
}

#[derive(Clone, Debug, PartialEq)]
pub struct Wait {
    pub kind: WaitKind,
    pub since: f64,
    /// The tool call it belongs to (AskUserQuestion / ExitPlanMode): its Post ends the wait.
    pub tuid: Option<String>,
    /// The tool a permission is for (PermissionRequest): a Post of that tool ends it.
    pub tool: Option<String>,
    /// AskUserQuestion's `[{question, options:[label]}]`.
    pub q: Option<Value>,
}

/// One Claude session (`session_id`), built only by folding its rows.
#[derive(Clone, Debug, Default, PartialEq)]
pub struct Live {
    pub started: Option<f64>,
    pub source: Option<String>,
    pub ended: Option<(f64, String)>,
    pub turn: Option<Turn>,
    /// Main-thread tools in flight, by tool_use_id.
    pub tools: BTreeMap<String, Tool>,
    /// Running subagents, by id.
    pub agents: BTreeMap<String, Agent>,
    /// Running background shells / monitors / MCP tasks, by id ([`is_task_kind`]).
    pub tasks: BTreeMap<String, Agent>,
    pub wait: Option<Wait>,
    pub compacting: Option<f64>,
    /// StopFailure's error, shown until the next prompt.
    pub last_error: Option<(f64, String)>,
    /// Newest row time.
    pub last_at: f64,
    /// A row other than SessionStart / SessionEnd was seen: the live hooks are installed (the
    /// global SessionStart `register` hook alone writes SessionStart rows too).
    pub rich: bool,
    pub model: Option<String>,
    pub rows: u64,
    done: VecDeque<String>,
    key: (Phase, Option<&'static str>),
    since: f64,
}

impl Live {
    fn end_turn(&mut self) {
        self.turn = None;
        self.tools.clear();
        self.wait = None;
        self.compacting = None;
    }

    fn done(&mut self, tuid: &str) {
        if self.done.len() >= DONE_MAX {
            self.done.pop_front();
        }
        self.done.push_back(tuid.to_owned());
    }

    /// The table of design B2.
    pub fn apply(&mut self, row: &Row) {
        self.rows += 1;
        if row.ts > self.last_at {
            self.last_at = row.ts;
        }
        if !matches!(row.e.as_str(), "SessionStart" | "SessionEnd") {
            self.rich = true;
        }
        let ts = row.ts;
        match row.e.as_str() {
            "SessionStart" if row.src.as_deref() == Some("compact") => self.compacting = None,
            "SessionStart" => {
                self.end_turn();
                self.ended = None;
                self.last_error = None;
                self.started = Some(ts);
                self.source = row.src.clone();
                if row.src.as_deref() != Some("resume") {
                    self.agents.clear();
                    self.tasks.clear();
                }
                if row.model.is_some() {
                    self.model = row.model.clone();
                }
            }
            "UserPromptSubmit" => {
                self.tools.clear();
                self.wait = None;
                self.turn = Some(Turn { id: row.prompt_id.clone(), started_at: ts, system: row.system, tools_done: 0 });
                self.last_error = None;
            }
            "PreToolUse" => match &row.agent {
                Some(agent) => {
                    let a = self.agents.entry(agent.clone()).or_insert_with(|| Agent { kind: row.agent_type.clone(), started_at: ts, tool: None });
                    a.tool = Some(Tool::of(row));
                }
                None => {
                    let tuid = row.tuid.clone().unwrap_or_else(|| format!("?{ts}"));
                    if self.done.contains(&tuid) {
                        return self.settle(ts);
                    }
                    self.turn.get_or_insert_with(|| Turn { id: row.prompt_id.clone(), started_at: ts, system: false, tools_done: 0 });
                    self.tools.insert(tuid.clone(), Tool::of(row));
                    let kind = match row.tool.as_deref() {
                        Some("AskUserQuestion") => Some(WaitKind::Question),
                        Some("ExitPlanMode") => Some(WaitKind::Plan),
                        _ => None,
                    };
                    if let Some(kind) = kind {
                        self.wait = Some(Wait { kind, since: ts, tuid: Some(tuid), tool: row.tool.clone(), q: row.q.clone() });
                    }
                }
            },
            "PostToolUse" | "PostToolUseFailure" => match &row.agent {
                Some(agent) => {
                    if let Some(a) = self.agents.get_mut(agent) {
                        a.tool = None;
                    }
                }
                None => {
                    if let Some(tuid) = &row.tuid
                        && self.tools.remove(tuid).is_none()
                    {
                        self.done(tuid);
                    }
                    if let Some(turn) = self.turn.as_mut() {
                        turn.tools_done = turn.tools_done.saturating_add(1);
                    }
                    let ends_wait = self.wait.as_ref().is_some_and(|w| match &w.tuid {
                        Some(t) => row.tuid.as_ref() == Some(t),
                        None => w.tool.is_none() || w.tool == row.tool,
                    });
                    if ends_wait {
                        self.wait = None;
                    }
                    if row.intr {
                        self.end_turn(); // Esc during a tool: no Stop follows
                    }
                }
            },
            "PermissionRequest" => {
                if self.wait.as_ref().is_none_or(|w| w.kind == WaitKind::Permission) {
                    self.wait = Some(Wait { kind: WaitKind::Permission, since: ts, tuid: None, tool: row.tool.clone(), q: None });
                }
            }
            "Notification" => match row.ntype.as_deref() {
                Some("permission_prompt") | Some("elicitation_dialog") if self.wait.is_none() => {
                    let kind = if row.ntype.as_deref() == Some("permission_prompt") { WaitKind::Permission } else { WaitKind::Elicitation };
                    self.wait = Some(Wait { kind, since: ts, tuid: None, tool: None, q: None });
                }
                Some("idle_prompt") if self.tools.is_empty() => self.end_turn(),
                _ => {}
            },
            "SubagentStart" => {
                if let Some(agent) = &row.agent {
                    self.agents.entry(agent.clone()).or_insert_with(|| Agent { kind: row.agent_type.clone(), started_at: ts, tool: None });
                }
            }
            "SubagentStop" => {
                // Its own `background_tasks` still lists it as running: not reconciled here.
                if let Some(agent) = &row.agent {
                    self.agents.remove(agent);
                }
            }
            "Stop" | "StopFailure" => {
                self.end_turn();
                if let Some(bg) = &row.bg {
                    let running: Vec<&Bg> = bg.iter().filter(|b| b.status.as_deref() == Some("running")).collect();
                    let (tasks, agents): (Vec<&Bg>, Vec<&Bg>) = running.into_iter().partition(|b| is_task_kind(b.kind.as_deref()));
                    for (map, list) in [(&mut self.agents, agents), (&mut self.tasks, tasks)] {
                        map.retain(|id, _| list.iter().any(|b| &b.id == id));
                        for b in list {
                            map.entry(b.id.clone()).or_insert_with(|| Agent { kind: b.kind.clone(), started_at: ts, tool: None });
                        }
                    }
                }
                if row.e == "StopFailure" {
                    self.last_error = Some((ts, row.err.clone().unwrap_or_else(|| "error".into())));
                }
            }
            "PreCompact" => self.compacting = Some(ts),
            "PostCompact" => self.compacting = None,
            "SessionEnd" => {
                self.end_turn();
                self.agents.clear();
                self.tasks.clear();
                self.ended =Some((ts, row.reason.clone().unwrap_or_else(|| "other".into())));
            }
            _ => {}
        }
        self.settle(ts);
    }

    /// Remember when the folded phase last changed.
    fn settle(&mut self, ts: f64) {
        let key = self.base();
        if key != self.key || self.rows == 1 {
            self.key = key;
            self.since = ts;
        }
    }

    /// Phase and detail from the fold alone.
    pub fn base(&self) -> (Phase, Option<&'static str>) {
        if self.ended.is_some() {
            return (Phase::Stopped, None);
        }
        if let Some(w) = &self.wait {
            return (Phase::Waiting, Some(w.kind.as_str()));
        }
        if self.compacting.is_some() {
            return (Phase::Working, Some("compacting"));
        }
        if !self.tools.is_empty() {
            let agent = self.tools.values().all(|t| matches!(t.name.as_str(), "Agent" | "Task"));
            return (Phase::Working, Some(if agent { "agent" } else { "tool" }));
        }
        if self.turn.is_some() {
            return (Phase::Working, Some("thinking"));
        }
        if self.rows == 0 {
            return (Phase::Starting, None);
        }
        if !self.agents.is_empty() || !self.tasks.is_empty() {
            return (Phase::Idle, Some("background"));
        }
        if self.last_error.is_some() {
            return (Phase::Idle, Some("error"));
        }
        (Phase::Idle, None)
    }

    fn newest_tool(&self) -> Option<Tool> {
        self.tools.values().max_by(|a, b| a.started_at.total_cmp(&b.started_at)).cloned()
    }

    /// The view the managers publish: the fold, then the fallbacks of design B2 (never mutating).
    pub fn view(&self, fb: &Fallback) -> LiveView {
        let (phase, detail) = self.base();
        let mut agents: Vec<(String, Agent)> = self.agents.iter().map(|(k, v)| (k.clone(), v.clone())).collect();
        agents.sort_by(|a, b| b.1.started_at.total_cmp(&a.1.started_at));
        agents.truncate(AGENTS_SHOWN);
        let mut tasks: Vec<(String, Agent)> = self.tasks.iter().map(|(k, v)| (k.clone(), v.clone())).collect();
        tasks.sort_by(|a, b| b.1.started_at.total_cmp(&a.1.started_at));
        tasks.truncate(AGENTS_SHOWN);
        let mut v = LiveView {
            phase,
            detail,
            since: self.since,
            source: "hooks",
            turn: self.turn.clone(),
            tool: self.newest_tool(),
            tools_running: self.tools.len(),
            agents,
            agents_running: self.agents.len(),
            tasks,
            tasks_running: self.tasks.len(),
            wait: self.wait.clone(),
            error: self.last_error.clone(),
            context: fb.ctx,
            model: fb.model.clone().or_else(|| self.model.clone()),
            updated_at: self.last_at,
            fallback: None,
        };
        if fb.gone || self.ended.is_some() {
            v.stop(self.ended.as_ref().map_or(self.last_at, |e| e.0));
            if self.ended.is_none() {
                v.fallback = Some("process_gone");
            }
            return v;
        }
        let status = fb.pid_status.as_deref().map(str::trim);
        let waiting_for = fb.waiting_for.as_deref().map(str::trim).filter(|w| !w.is_empty());
        if !self.rich && (status == Some("busy") || waiting_for.is_some()) {
            // Only SessionStart rows (the live hooks are not installed for this session): the old rule.
            return LiveView::from_pidfile(fb);
        }
        let pid_at = fb.pid_at.unwrap_or(0.0);
        match v.phase {
            Phase::Working if self.compacting.is_none() && self.wait.is_none() => {
                let turn_at = self.turn.as_ref().map_or(0.0, |t| t.started_at);
                let grace = if self.tools.is_empty() { PID_IDLE_GRACE } else { PID_IDLE_GRACE_TOOL };
                let pid_idle = status == Some("idle") && waiting_for.is_none() && pid_at > self.last_at + grace && pid_at > turn_at;
                let interrupted = self.tools.is_empty() && turn_at > 0.0 && fb.interrupt_at.is_some_and(|t| t + SKEW >= turn_at);
                if pid_idle || interrupted {
                    v.phase = Phase::Idle;
                    v.detail = Some("interrupted");
                    v.since = if pid_idle { pid_at } else { fb.interrupt_at.unwrap_or(pid_at) };
                    v.turn = None;
                    v.tool = None;
                    v.tools_running = 0;
                    v.fallback = Some(if pid_idle { "pid_idle" } else { "transcript_interrupt" });
                }
            }
            Phase::Waiting => {
                let since = self.wait.as_ref().map_or(0.0, |w| w.since);
                if status == Some("busy") && waiting_for.is_none() && pid_at > since + WAIT_STUCK {
                    v.phase = Phase::Working;
                    v.detail = Some(if self.tools.is_empty() { "thinking" } else { "tool" });
                    v.since = pid_at;
                    v.wait = None;
                    v.fallback = Some("pid_busy");
                }
            }
            _ => {}
        }
        // A dialog no hook reports (a picker, a slash-command dialog): the pid file's `waitingFor`.
        if let Some(w) = waiting_for
            && matches!(v.phase, Phase::Idle | Phase::Working)
        {
            let lower = w.to_lowercase();
            v.phase = Phase::Waiting;
            v.detail = Some(if lower.contains("permission") || lower.contains("approve") { "permission" } else { "dialog" });
            v.since = fb.pid_at.unwrap_or(v.since);
            v.fallback = Some("pid_waiting");
        }
        v
    }
}

/// What the caller knows besides the event log (pid file, transcript, process table).
#[derive(Clone, Debug, Default, PartialEq)]
pub struct Fallback {
    /// The Claude process is gone.
    pub gone: bool,
    /// Pid-file `status` (idle | busy | …).
    pub pid_status: Option<String>,
    /// Pid-file `statusUpdatedAt` (else `updatedAt`), seconds.
    pub pid_at: Option<f64>,
    /// Pid-file `waitingFor`.
    pub waiting_for: Option<String>,
    /// The transcript shows an interrupt at this time (seconds).
    pub interrupt_at: Option<f64>,
    pub ctx: Option<Ctx>,
    pub model: Option<String>,
}

/// What a session is doing, as published (design section C).
#[derive(Clone, Debug, PartialEq)]
pub struct LiveView {
    pub phase: Phase,
    pub detail: Option<&'static str>,
    pub since: f64,
    /// `hooks` | `pidfile`.
    pub source: &'static str,
    pub turn: Option<Turn>,
    pub tool: Option<Tool>,
    pub tools_running: usize,
    /// Newest first, at most [`AGENTS_SHOWN`].
    pub agents: Vec<(String, Agent)>,
    pub agents_running: usize,
    /// Background shells / monitors / MCP tasks, newest first, at most [`AGENTS_SHOWN`].
    pub tasks: Vec<(String, Agent)>,
    pub tasks_running: usize,
    pub wait: Option<Wait>,
    pub error: Option<(f64, String)>,
    pub context: Option<Ctx>,
    pub model: Option<String>,
    pub updated_at: f64,
    /// The fallback rule that decided the phase (logged once per turn by the managers).
    pub fallback: Option<&'static str>,
}

impl LiveView {
    /// No event log (or hooks not installed): what the pid file says, `source = "pidfile"`.
    pub fn from_pidfile(fb: &Fallback) -> LiveView {
        let waiting = fb.waiting_for.as_deref().is_some_and(|w| !w.trim().is_empty());
        let (phase, detail) = match fb.pid_status.as_deref().map(str::trim) {
            _ if fb.gone => (Phase::Stopped, None),
            _ if waiting => (Phase::Waiting, Some("dialog")),
            Some("busy") => (Phase::Working, None),
            Some("idle") => (Phase::Idle, None),
            _ => (Phase::Unknown, None),
        };
        LiveView {
            phase,
            detail,
            since: fb.pid_at.unwrap_or(0.0),
            source: "pidfile",
            turn: None,
            tool: None,
            tools_running: 0,
            agents: Vec::new(),
            agents_running: 0,
            tasks: Vec::new(),
            tasks_running: 0,
            wait: None,
            error: None,
            context: fb.ctx,
            model: fb.model.clone(),
            updated_at: fb.pid_at.unwrap_or(0.0),
            fallback: None,
        }
    }

    fn stop(&mut self, at: f64) {
        self.phase = Phase::Stopped;
        self.detail = None;
        self.since = at;
        self.turn = None;
        self.tool = None;
        self.tools_running = 0;
        self.agents.clear();
        self.agents_running = 0;
        self.tasks.clear();
        self.tasks_running = 0;
        self.wait = None;
    }

    /// "2 agents · 1 shell running": agents first, then each task noun in a fixed order.
    fn background_text(&self) -> Option<String> {
        fn count(n: usize, noun: &str) -> String {
            if n == 1 { format!("1 {noun}") } else { format!("{n} {noun}s") }
        }
        let mut parts = Vec::new();
        if self.agents_running > 0 {
            parts.push(count(self.agents_running, "agent"));
        }
        // Counted over the shown tasks; any unshown rest is called "task".
        for noun in ["shell", "monitor", "task"] {
            let mut n = self.tasks.iter().filter(|(_, t)| task_noun(t.kind.as_deref()) == noun).count();
            if noun == "task" {
                n += self.tasks_running.saturating_sub(self.tasks.len());
            }
            if n > 0 {
                parts.push(count(n, noun));
            }
        }
        (!parts.is_empty()).then(|| format!("{} running", parts.join(" · ")))
    }

    /// The old 5-value wire `state` (design B3); None = not decided by hooks (the caller's old rule).
    pub fn wire_state(&self) -> Option<&'static str> {
        if self.source != "hooks" {
            return None;
        }
        match self.phase {
            Phase::Unknown => None,
            p => Some(p.as_str()),
        }
    }

    /// The `activity` line (design B4).
    pub fn activity_text(&self) -> Option<String> {
        if self.source != "hooks" {
            return None;
        }
        match self.phase {
            Phase::Working => Some(match self.detail {
                Some("compacting") => "Compacting…".to_owned(),
                Some("tool" | "agent") => match &self.tool {
                    Some(t) if self.tools_running > 1 => format!("{} (+{})", t.label(), self.tools_running - 1),
                    Some(t) => t.label(),
                    None => "Thinking…".to_owned(),
                },
                _ => "Thinking…".to_owned(),
            }),
            Phase::Waiting => Some(format!("Waiting: {}", self.detail.unwrap_or("input"))),
            Phase::Idle => self.background_text(),
            _ => None,
        }
    }

    /// What a `status` event is published for: phase, detail, source, the newest tool, the tool
    /// and agent counts, the wait and the error (a context change alone rides with the next one).
    pub fn key(&self) -> String {
        format!(
            "{}|{:?}|{}|{:?}|{}|{}|{:?}|{:?}|{:?}",
            self.phase.as_str(),
            self.detail,
            self.source,
            self.tool.as_ref().map(|t| (t.started_at.to_bits(), t.label())),
            self.tools_running,
            self.agents_running,
            self.background_text(),
            self.wait.as_ref().map(|w| (w.kind, w.since.to_bits())),
            self.error.as_ref().map(|e| e.0.to_bits()),
        )
    }

    /// The wire `live` object (design section C).
    pub fn wire_json(&self) -> Value {
        let agents: Vec<Value> = self
            .agents
            .iter()
            .map(|(id, a)| json!({"id": id, "type": a.kind, "started_at": a.started_at, "tool": a.tool.as_ref().map(Tool::json)}))
            .collect();
        let tasks: Vec<Value> = self.tasks.iter().map(|(id, t)| json!({"id": id, "type": t.kind, "started_at": t.started_at})).collect();
        json!({
            "v": 1,
            "phase": self.phase.as_str(),
            "detail": self.detail,
            "since": self.since,
            "source": self.source,
            "turn": self.turn.as_ref().map(|t| json!({"id": t.id, "started_at": t.started_at, "system": t.system, "tools_done": t.tools_done})),
            "tool": self.tool.as_ref().map(Tool::json),
            "tools_running": self.tools_running,
            "agents": agents,
            "agents_running": self.agents_running,
            "tasks": tasks,
            "tasks_running": self.tasks_running,
            "wait": self.wait.as_ref().map(|w| json!({"kind": w.kind.as_str(), "since": w.since, "questions": w.q})),
            "error": self.error.as_ref().map(|(at, kind)| json!({"kind": kind, "at": at})),
            "context": self.context.map(|c| json!({"used": c.used, "window": c.window, "pct": c.pct})),
            "updated_at": self.updated_at,
        })
    }
}

// ------------------------------------------------------------------ the hub

/// Incremental reader of one event log (complete new lines only; survives truncation and rotation).
struct EvTail {
    path: PathBuf,
    prev: PathBuf,
    offset: u64,
    partial: Vec<u8>,
    first: bool,
    exists: bool,
}

impl EvTail {
    fn poll(&mut self) -> Vec<Row> {
        let mut rows = Vec::new();
        if std::mem::take(&mut self.first)
            && let Ok(f) = File::open(&self.prev)
        {
            // The rotated older half first (a restart folds the whole session).
            let mut bytes = Vec::new();
            if f.take(MAX_POLL).read_to_end(&mut bytes).is_ok() {
                rows.extend(Row::parse_lines(&bytes));
            }
        }
        let Ok(mut file) = File::open(&self.path) else {
            self.exists = false;
            self.offset = 0;
            self.partial.clear();
            return rows;
        };
        self.exists = true;
        let len = file.metadata().map(|m| m.len()).unwrap_or(0);
        if len < self.offset {
            self.offset = 0; // rotated or truncated: the new file from its start
            self.partial.clear();
        }
        let mut data = Vec::new();
        if file.seek(SeekFrom::Start(self.offset)).is_err() || file.take(MAX_POLL).read_to_end(&mut data).is_err() {
            return rows;
        }
        self.offset += data.len() as u64;
        let mut buffer = std::mem::take(&mut self.partial);
        buffer.extend_from_slice(&data);
        let cut = buffer.iter().rposition(|b| *b == b'\n').map_or(0, |i| i + 1);
        rows.extend(Row::parse_lines(&buffer[..cut]));
        self.partial = buffer[cut..].to_vec();
        if self.partial.len() as u64 > MAX_POLL {
            self.partial.clear(); // a "line" longer than a whole poll is junk: don't let it grow forever
        }
        rows
    }
}

struct Slot {
    tail: EvTail,
    live: Live,
    polled: f64,
}

/// The event logs of the sessions a manager watches.
pub struct LiveHub {
    dir: PathBuf,
    slots: HashMap<String, Slot>,
}

impl LiveHub {
    pub fn new(dir: PathBuf) -> Self {
        Self { dir, slots: HashMap::new() }
    }

    /// Fold the new rows of session `sid`; returns the session and the rows just folded (on the
    /// first poll: the whole log). None = no event log for it (hooks not installed, or a session
    /// started before they were).
    pub fn poll(&mut self, sid: &str, now: f64) -> Option<(&Live, Vec<Row>)> {
        let path = events_path(&self.dir, sid)?;
        let prev = prev_path(&self.dir, sid)?;
        let slot = self.slots.entry(sid.to_owned()).or_insert_with(|| Slot {
            tail: EvTail { path, prev, offset: 0, partial: Vec::new(), first: true, exists: false },
            live: Live::default(),
            polled: now,
        });
        slot.polled = now;
        let rows = slot.tail.poll();
        for row in &rows {
            slot.live.apply(row);
        }
        (slot.tail.exists || slot.live.rows > 0).then_some((&slot.live, rows))
    }

    /// Forget sessions nobody asked about for a while, and delete logs older than [`KEEP_FOR`]
    /// whose session is not running (`alive`: session ids of live Claude processes).
    pub fn gc(&mut self, alive: &HashSet<String>, now: f64) {
        self.slots.retain(|_, s| now - s.polled < FORGET_AFTER);
        let Ok(rd) = std::fs::read_dir(&self.dir) else { return };
        for entry in rd.flatten() {
            let name = entry.file_name().to_string_lossy().into_owned();
            let Some(stem) = name.strip_suffix(".jsonl") else { continue };
            let sid = stem.strip_suffix(".prev").unwrap_or(stem);
            if alive.contains(sid) || !super::pidfile::valid_session_id(sid) {
                continue;
            }
            let old = entry.metadata().and_then(|m| m.modified()).ok().and_then(|t| t.elapsed().ok()).is_some_and(|age| age.as_secs_f64() >= KEEP_FOR);
            if old {
                let _ = std::fs::remove_file(entry.path());
            }
        }
    }
}

/// `pc-agent.exe live-replay <events.jsonl>`: the phase timeline of one log, one line per row.
pub fn replay_main(args: &[String], out: &mut dyn Write) -> i32 {
    let [path] = args else {
        let _ = writeln!(out, "usage: pc-agent live-replay <events.jsonl>");
        return 64;
    };
    let bytes = match std::fs::read(path) {
        Ok(b) => b,
        Err(e) => {
            let _ = writeln!(out, "{path}: {e}");
            return 1;
        }
    };
    let mut live = Live::default();
    for row in Row::parse_lines(&bytes) {
        live.apply(&row);
        let v = live.view(&Fallback::default());
        let _ = writeln!(
            out,
            "{:.3} {:<18} {}/{} agents={} {}",
            row.ts,
            row.e,
            v.phase.as_str(),
            v.detail.unwrap_or("-"),
            v.agents_running,
            v.activity_text().unwrap_or_default()
        );
    }
    0
}

#[cfg(test)]
mod tests {
    use super::super::hook::ev_row;
    use super::*;

    /// A probe capture (raw hook payloads with `_ts`) as event-log rows.
    fn probe(text: &str) -> Vec<Row> {
        text.lines()
            .filter_map(|l| serde_json::from_str::<Value>(l).ok())
            .filter_map(|p| ev_row(&p, p["_ts"].as_f64().unwrap_or(0.0)))
            .filter_map(|r| Row::parse(&r))
            .collect()
    }

    fn row(ts: f64, e: &str, extra: Value) -> Row {
        let mut v = json!({"v": 1, "ts": ts, "e": e, "sid": "s1"});
        if let (Some(o), Some(x)) = (v.as_object_mut(), extra.as_object()) {
            o.extend(x.clone());
        }
        Row::parse(&v).unwrap()
    }

    fn fold(rows: &[Row]) -> Live {
        let mut l = Live::default();
        for r in rows {
            l.apply(r);
        }
        l
    }

    fn pv(live: &Live) -> (&'static str, Option<&'static str>) {
        let v = live.view(&Fallback::default());
        (v.phase.as_str(), v.detail)
    }

    fn start() -> Vec<Row> {
        vec![row(1.0, "SessionStart", json!({"src": "startup"}))]
    }

    #[test]
    fn probe_run2_background_agent_finishes_after_stop_with_a_hidden_turn() {
        let rows = probe(include_str!("../../tests/fixtures/cbox/hooks/probe-run2-async.jsonl"));
        assert_eq!(rows.len(), 14, "every payload is a row (PostToolBatch too: folded as nothing)");
        let mut l = Live::default();
        let mut seen = Vec::new();
        for r in &rows {
            l.apply(r);
            let v = l.view(&Fallback::default());
            seen.push((r.e.clone(), v.phase.as_str(), v.detail, v.agents_running, v.activity_text()));
        }
        let at = |e: &str, n: usize| seen.iter().filter(|s| s.0 == e).nth(n).cloned().unwrap();
        assert_eq!(at("SessionStart", 0).1, "idle");
        assert_eq!((at("UserPromptSubmit", 0).1, at("UserPromptSubmit", 0).2), ("working", Some("thinking")));
        assert_eq!((at("PreToolUse", 0).1, at("PreToolUse", 0).2), ("working", Some("agent")));
        let stop = at("Stop", 0);
        assert_eq!((stop.1, stop.2, stop.3), ("idle", Some("background"), 1));
        assert_eq!(stop.4.as_deref(), Some("1 agent running"));
        // The subagent's own Bash (before the main Stop) is no main-thread tool.
        let sub = at("PreToolUse", 1);
        assert_eq!((sub.1, sub.2, sub.3), ("working", Some("thinking"), 1));
        assert_eq!((at("SubagentStop", 0).1, at("SubagentStop", 0).3), ("idle", 0));
        let hidden = at("UserPromptSubmit", 1);
        assert_eq!((hidden.1, hidden.2), ("working", Some("thinking")));
        assert_eq!(at("Stop", 1).1, "idle");
        assert_eq!(at("SessionEnd", 0).1, "stopped");
        // The hidden turn is marked as Claude's own.
        let mut l = Live::default();
        for r in rows.iter().take_while(|r| r.e != "Stop" || r.ts < 1796055513.5) {
            l.apply(r);
        }
        assert!(l.turn.as_ref().is_some_and(|t| t.system), "{:?}", l.turn);
    }

    #[test]
    fn probe_run1_tools_subagent_and_a_failing_bash() {
        let rows = probe(include_str!("../../tests/fixtures/cbox/hooks/probe-run1-sync.jsonl"));
        let mut l = Live::default();
        let mut bash = false;
        for r in &rows {
            l.apply(r);
            let v = l.view(&Fallback::default());
            if r.e == "PreToolUse" && r.agent.is_none() && r.tool.as_deref() == Some("Bash") {
                assert_eq!((v.phase, v.detail), (Phase::Working, Some("tool")));
                assert_eq!(v.tool.as_ref().map(|t| t.name.as_str()), Some("Bash"));
                bash = true;
            }
            if r.e == "PostToolUseFailure" {
                assert_eq!(v.tools_running, 0);
                assert_eq!(v.phase, Phase::Working, "a failed tool (not an interrupt) keeps the turn");
            }
        }
        assert!(bash);
        assert_eq!(l.base().0, Phase::Stopped);
        assert_eq!(l.ended.as_ref().map(|e| e.1.as_str()), Some("other"));
    }

    #[test]
    fn a_normal_turn_with_parallel_tools() {
        let mut rows = start();
        rows.push(row(2.0, "UserPromptSubmit", json!({"prompt_id": "p1"})));
        rows.push(row(3.0, "PreToolUse", json!({"tool": "Bash", "tuid": "t1", "sum": "💻 npm test"})));
        rows.push(row(3.1, "PreToolUse", json!({"tool": "Read", "tuid": "t2", "sum": "📖 reading a.rs"})));
        let l = fold(&rows);
        let v = l.view(&Fallback::default());
        assert_eq!((v.phase, v.detail, v.tools_running), (Phase::Working, Some("tool"), 2));
        assert_eq!(v.activity_text().as_deref(), Some("📖 reading a.rs (+1)"));
        assert_eq!(v.wire_state(), Some("working"));
        rows.push(row(4.0, "PostToolUse", json!({"tool": "Read", "tuid": "t2"})));
        rows.push(row(5.0, "PostToolUse", json!({"tool": "Bash", "tuid": "t1"})));
        let l = fold(&rows);
        assert_eq!(pv(&l), ("working", Some("thinking")));
        assert_eq!(l.turn.as_ref().unwrap().tools_done, 2);
        assert_eq!(l.view(&Fallback::default()).activity_text().as_deref(), Some("Thinking…"));
        rows.push(row(6.0, "Stop", json!({"bg": []})));
        let l = fold(&rows);
        assert_eq!(pv(&l), ("idle", None));
        assert_eq!(l.view(&Fallback::default()).since, 6.0);
        assert_eq!(l.view(&Fallback::default()).activity_text(), None);
    }

    #[test]
    fn esc_mid_tool_ends_the_turn_without_a_stop() {
        let mut rows = start();
        rows.push(row(2.0, "UserPromptSubmit", json!({})));
        rows.push(row(3.0, "PreToolUse", json!({"tool": "Bash", "tuid": "t1"})));
        rows.push(row(9.0, "PostToolUseFailure", json!({"tool": "Bash", "tuid": "t1", "intr": true, "err": "interrupted"})));
        assert_eq!(pv(&fold(&rows)), ("idle", None));
    }

    #[test]
    fn esc_while_thinking_is_idle_once_the_pid_file_says_so() {
        let mut rows = start();
        rows.push(row(2.0, "UserPromptSubmit", json!({})));
        let l = fold(&rows);
        // The pid file's idle predates the prompt (or is within the grace): still working.
        for at in [1.5, 2.5, 3.4] {
            let fb = Fallback { pid_status: Some("idle".into()), pid_at: Some(at), ..Fallback::default() };
            assert_eq!(l.view(&fb).phase, Phase::Working, "pid idle at {at}");
        }
        let fb = Fallback { pid_status: Some("idle".into()), pid_at: Some(4.0), ..Fallback::default() };
        let v = l.view(&fb);
        assert_eq!((v.phase, v.detail, v.fallback), (Phase::Idle, Some("interrupted"), Some("pid_idle")));
        assert_eq!(v.wire_state(), Some("idle"));
        // The transcript's interrupt row does it too.
        let fb = Fallback { pid_status: Some("busy".into()), pid_at: Some(2.1), interrupt_at: Some(2.5), ..Fallback::default() };
        assert_eq!(l.view(&fb).fallback, Some("transcript_interrupt"));
        // ...but not an interrupt of the previous turn.
        let fb = Fallback { interrupt_at: Some(1.0), ..Fallback::default() };
        assert_eq!(l.view(&fb).phase, Phase::Working);
        // A busy pid file never ends it.
        let fb = Fallback { pid_status: Some("busy".into()), pid_at: Some(100.0), ..Fallback::default() };
        assert_eq!(l.view(&fb).phase, Phase::Working);
    }

    #[test]
    fn a_long_tool_with_no_rows_stays_working() {
        let mut rows = start();
        rows.push(row(2.0, "UserPromptSubmit", json!({})));
        rows.push(row(3.0, "PreToolUse", json!({"tool": "Bash", "tuid": "t1", "sum": "💻 sleep 462"})));
        let l = fold(&rows);
        let fb = Fallback { pid_status: Some("busy".into()), pid_at: Some(3.0), ..Fallback::default() };
        let v = l.view(&fb);
        assert_eq!((v.phase, v.detail), (Phase::Working, Some("tool")));
        assert_eq!(v.activity_text().as_deref(), Some("💻 sleep 462"));
        // An idle stamped before the tool's row is the previous turn's.
        let fb = Fallback { pid_status: Some("idle".into()), pid_at: Some(1.9), ..Fallback::default() };
        assert_eq!(l.view(&fb).phase, Phase::Working);
        // A lost Post (Esc killed the hook): a fresh idle well after the last row ends it.
        let fb = Fallback { pid_status: Some("idle".into()), pid_at: Some(3.0 + PID_IDLE_GRACE_TOOL + 1.0), ..Fallback::default() };
        assert_eq!(l.view(&fb).phase, Phase::Idle);
    }

    #[test]
    fn post_before_pre_leaves_no_tool_in_flight() {
        let mut rows = start();
        rows.push(row(2.0, "UserPromptSubmit", json!({})));
        rows.push(row(3.0, "PostToolUse", json!({"tool": "Bash", "tuid": "t1"})));
        rows.push(row(2.9, "PreToolUse", json!({"tool": "Bash", "tuid": "t1"})));
        let l = fold(&rows);
        assert!(l.tools.is_empty());
        assert_eq!(pv(&l), ("working", Some("thinking")));
    }

    #[test]
    fn ask_user_question_waits_with_the_questions_until_answered() {
        let q = json!([{"question": "Which?", "options": ["A", "B"]}]);
        let mut rows = start();
        rows.push(row(2.0, "UserPromptSubmit", json!({})));
        rows.push(row(3.0, "PreToolUse", json!({"tool": "AskUserQuestion", "tuid": "q1", "q": q})));
        let v = fold(&rows).view(&Fallback::default());
        assert_eq!((v.phase, v.detail), (Phase::Waiting, Some("question")));
        assert_eq!(v.wire_json()["wait"]["questions"], q);
        assert_eq!(v.activity_text().as_deref(), Some("Waiting: question"));
        rows.push(row(8.0, "PostToolUse", json!({"tool": "AskUserQuestion", "tuid": "q1"})));
        assert_eq!(pv(&fold(&rows)), ("working", Some("thinking")));
        // Answered on the PC with the Post lost: a fresh busy pid file ends the wait.
        rows.pop();
        let fb = Fallback { pid_status: Some("busy".into()), pid_at: Some(6.0), ..Fallback::default() };
        let v = fold(&rows).view(&fb);
        assert_eq!((v.phase, v.fallback), (Phase::Working, Some("pid_busy")));
        let fb = Fallback { pid_status: Some("busy".into()), pid_at: Some(4.0), ..Fallback::default() };
        assert_eq!(fold(&rows).view(&fb).phase, Phase::Waiting);
    }

    #[test]
    fn permission_request_then_post() {
        let mut rows = start();
        rows.push(row(2.0, "UserPromptSubmit", json!({})));
        rows.push(row(3.0, "PreToolUse", json!({"tool": "Bash", "tuid": "t1"})));
        rows.push(row(3.1, "PermissionRequest", json!({"tool": "Bash"})));
        assert_eq!(pv(&fold(&rows)), ("waiting", Some("permission")));
        rows.push(row(3.2, "Notification", json!({"ntype": "permission_prompt"})));
        assert_eq!(pv(&fold(&rows)), ("waiting", Some("permission")));
        rows.push(row(5.0, "PostToolUse", json!({"tool": "Bash", "tuid": "t1"})));
        assert_eq!(pv(&fold(&rows)), ("working", Some("thinking")));
    }

    #[test]
    fn compaction_shows_and_ends() {
        let mut rows = start();
        rows.push(row(2.0, "PreCompact", json!({"trigger": "manual"})));
        assert_eq!(pv(&fold(&rows)), ("working", Some("compacting")));
        assert_eq!(fold(&rows).view(&Fallback::default()).activity_text().as_deref(), Some("Compacting…"));
        rows.push(row(30.0, "SessionStart", json!({"src": "compact"})));
        assert_eq!(pv(&fold(&rows)), ("idle", None));
        rows.push(row(30.1, "PostCompact", json!({"trigger": "manual"})));
        assert_eq!(pv(&fold(&rows)), ("idle", None));
        // Auto-compaction inside a turn: the turn goes on.
        let mut rows = start();
        rows.push(row(2.0, "UserPromptSubmit", json!({})));
        rows.push(row(3.0, "PreCompact", json!({"trigger": "auto"})));
        rows.push(row(9.0, "PostCompact", json!({})));
        assert_eq!(pv(&fold(&rows)), ("working", Some("thinking")));
    }

    #[test]
    fn stop_failure_shows_the_error_until_the_next_prompt() {
        let mut rows = start();
        rows.push(row(2.0, "UserPromptSubmit", json!({})));
        rows.push(row(3.0, "StopFailure", json!({"err": "rate_limit"})));
        let v = fold(&rows).view(&Fallback::default());
        assert_eq!((v.phase, v.detail), (Phase::Idle, Some("error")));
        assert_eq!(v.wire_json()["error"], json!({"kind": "rate_limit", "at": 3.0}));
        rows.push(row(4.0, "UserPromptSubmit", json!({})));
        assert!(fold(&rows).view(&Fallback::default()).error.is_none());
    }

    #[test]
    fn session_end_and_a_gone_process_are_stopped() {
        let mut rows = start();
        rows.push(row(2.0, "UserPromptSubmit", json!({})));
        let l = fold(&rows);
        let v = l.view(&Fallback { gone: true, ..Fallback::default() });
        assert_eq!((v.phase, v.fallback, v.wire_state()), (Phase::Stopped, Some("process_gone"), Some("stopped")));
        rows.push(row(3.0, "SessionEnd", json!({"reason": "prompt_input_exit"})));
        let v = fold(&rows).view(&Fallback::default());
        assert_eq!((v.phase, v.since), (Phase::Stopped, 3.0));
        // A resume after it is a new start.
        rows.push(row(9.0, "SessionStart", json!({"src": "resume"})));
        assert_eq!(pv(&fold(&rows)), ("idle", None));
    }

    #[test]
    fn a_dialog_only_the_pid_file_knows_is_waiting() {
        let mut rows = start();
        rows.push(row(2.0, "UserPromptSubmit", json!({})));
        rows.push(row(3.0, "Stop", json!({})));
        let fb = Fallback { pid_status: Some("idle".into()), waiting_for: Some("dialog open".into()), pid_at: Some(5.0), ..Fallback::default() };
        let v = fold(&rows).view(&fb);
        assert_eq!((v.phase, v.detail, v.wire_state()), (Phase::Waiting, Some("dialog"), Some("waiting")));
    }

    #[test]
    fn only_session_start_rows_defer_to_the_pid_file() {
        // The global register hook writes SessionStart rows even before the live hooks are installed.
        let l = fold(&start());
        assert!(!l.rich);
        let fb = Fallback { pid_status: Some("busy".into()), pid_at: Some(5.0), ..Fallback::default() };
        let v = l.view(&fb);
        assert_eq!((v.source, v.wire_state(), v.activity_text()), ("pidfile", None, None));
        let fb = Fallback { pid_status: Some("idle".into()), ..Fallback::default() };
        assert_eq!(l.view(&fb).wire_state(), Some("idle"));
        // No log at all.
        assert_eq!(LiveView::from_pidfile(&Fallback::default()).phase, Phase::Unknown);
        assert_eq!(LiveView::from_pidfile(&Fallback { pid_status: Some("busy".into()), ..Fallback::default() }).wire_state(), None);
    }

    #[test]
    fn stop_reconciles_background_agents() {
        let mut rows = start();
        rows.push(row(2.0, "UserPromptSubmit", json!({})));
        rows.push(row(2.5, "SubagentStart", json!({"agent": "a1", "agent_type": "Explore"})));
        rows.push(row(2.6, "SubagentStart", json!({"agent": "a2", "agent_type": "general-purpose"})));
        rows.push(row(3.0, "Stop", json!({"bg": [{"id": "a2", "type": "subagent", "status": "running"},
                                                  {"id": "b9", "type": "local_bash", "status": "running"},
                                                  {"id": "a1", "status": "completed"}]})));
        let l = fold(&rows);
        assert_eq!(l.agents.keys().cloned().collect::<Vec<_>>(), vec!["a2".to_string()]);
        assert_eq!(l.tasks.keys().cloned().collect::<Vec<_>>(), vec!["b9".to_string()], "a background shell is no agent");
        let v = l.view(&Fallback::default());
        assert_eq!((v.agents_running, v.tasks_running), (1, 1));
        assert_eq!(v.activity_text().as_deref(), Some("1 agent · 1 shell running"));
        assert_eq!(v.wire_json()["tasks"][0]["id"], "b9");
        // A Stop without the field (older Claude) keeps them.
        rows.push(row(4.0, "Stop", json!({})));
        assert_eq!((fold(&rows).agents.len(), fold(&rows).tasks.len()), (1, 1));
    }

    #[test]
    fn background_shells_and_monitors_are_not_agents() {
        // The `type`s Claude Code really writes (pc's event logs, 12-03).
        let mut rows = start();
        rows.push(row(2.0, "UserPromptSubmit", json!({})));
        rows.push(row(3.0, "Stop", json!({"bg": [{"id": "s1", "type": "shell", "status": "running"},
                                                  {"id": "m1", "type": "monitor", "status": "running"},
                                                  {"id": "s2", "type": "shell", "status": "running"}]})));
        let v = fold(&rows).view(&Fallback::default());
        assert_eq!((v.phase, v.detail, v.agents_running, v.tasks_running), (Phase::Idle, Some("background"), 0, 3));
        assert_eq!(v.activity_text().as_deref(), Some("2 shells · 1 monitor running"));
        assert_eq!(v.wire_json()["agents_running"], 0);
        // A real agent next to them still counts.
        rows.push(row(4.0, "UserPromptSubmit", json!({"system": true})));
        rows.push(row(5.0, "Stop", json!({"bg": [{"id": "s1", "type": "shell", "status": "completed"},
                                                  {"id": "x", "type": "general-purpose", "status": "running"},
                                                  {"id": "q", "type": "MCP task", "status": "running"}]})));
        let v = fold(&rows).view(&Fallback::default());
        assert_eq!((v.agents_running, v.tasks_running), (1, 1));
        assert_eq!(v.activity_text().as_deref(), Some("1 agent · 1 task running"));
        // Everything done: plain idle.
        rows.push(row(6.0, "Stop", json!({"bg": []})));
        let v = fold(&rows).view(&Fallback::default());
        assert_eq!((v.detail, v.activity_text()), (None, None));
    }

    #[test]
    fn folding_one_by_one_equals_folding_all_and_view_is_pure() {
        let rows = probe(include_str!("../../tests/fixtures/cbox/hooks/probe-run2-async.jsonl"));
        let all = fold(&rows);
        let mut step = Live::default();
        for r in &rows {
            let mut copy = step.clone();
            copy.apply(r);
            step.apply(r);
            assert_eq!(copy, step);
        }
        assert_eq!(all, step);
        let fb = Fallback { pid_status: Some("idle".into()), pid_at: Some(1.0), ..Fallback::default() };
        assert_eq!(all.view(&fb), all.view(&fb));
    }

    #[test]
    fn hub_replays_a_log_from_the_middle_of_a_turn_after_a_restart() {
        let dir = tempfile::tempdir().unwrap();
        let sid = "8db8c43f-c676-4cda-90cb-0ba634c9f056";
        let path = events_path(dir.path(), sid).unwrap();
        let lines = [
            json!({"v": 1, "ts": 1.0, "e": "SessionStart", "sid": sid, "src": "startup"}),
            json!({"v": 1, "ts": 2.0, "e": "UserPromptSubmit", "sid": sid}),
            json!({"v": 1, "ts": 3.0, "e": "PreToolUse", "sid": sid, "tool": "Bash", "tuid": "t1", "sum": "💻 cargo test"}),
        ];
        let text: String = lines.iter().map(|l| format!("{l}\n")).collect();
        std::fs::write(&path, text).unwrap();
        let mut hub = LiveHub::new(dir.path().into());
        assert!(hub.poll("other-session", 0.0).is_none(), "no log");
        assert!(hub.poll("../x", 0.0).is_none(), "not a session id");
        let (live, rows) = hub.poll(sid, 10.0).unwrap();
        assert_eq!(rows.len(), 3);
        assert_eq!(pv(live), ("working", Some("tool")));
        // Incremental: a half line waits for its newline.
        let mut f = std::fs::OpenOptions::new().append(true).open(&path).unwrap();
        f.write_all(br#"{"v":1,"ts":4.0,"e":"PostToolUse","sid":"x","tuid":"t1"#).unwrap();
        assert!(hub.poll(sid, 11.0).unwrap().1.is_empty());
        f.write_all(b"\"}\n").unwrap();
        let (live, rows) = hub.poll(sid, 12.0).unwrap();
        assert_eq!(rows.len(), 1);
        assert_eq!(pv(live), ("working", Some("thinking")));
        // gc keeps a fresh file and forgets nothing polled lately.
        hub.gc(&HashSet::new(), 13.0);
        assert!(path.exists());
        assert!(hub.poll(sid, 14.0).unwrap().1.is_empty());
    }

    #[test]
    fn hub_reads_the_rotated_half_first() {
        let dir = tempfile::tempdir().unwrap();
        let sid = "s-rot";
        std::fs::write(prev_path(dir.path(), sid).unwrap(), "{\"ts\":1,\"e\":\"SessionStart\"}\n{\"ts\":2,\"e\":\"UserPromptSubmit\"}\n").unwrap();
        std::fs::write(events_path(dir.path(), sid).unwrap(), "{\"ts\":3,\"e\":\"PreToolUse\",\"tool\":\"Grep\",\"tuid\":\"g\"}\n").unwrap();
        let mut hub = LiveHub::new(dir.path().into());
        let (live, rows) = hub.poll(sid, 0.0).unwrap();
        assert_eq!(rows.len(), 3);
        assert_eq!(pv(live), ("working", Some("tool")));
        // A later rotation (the file shrinks) reads the new file from its start, the fold goes on.
        std::fs::write(events_path(dir.path(), sid).unwrap(), "{\"ts\":4,\"e\":\"Stop\"}\n").unwrap();
        let (live, _) = hub.poll(sid, 1.0).unwrap();
        assert_eq!(pv(live), ("idle", None));
    }

    #[test]
    fn garbage_truncated_and_odd_rows_never_panic() {
        let mut junk: Vec<u8> = Vec::new();
        junk.extend_from_slice(b"\x00\xff\xfe garbage\n{\"e\":\n[1,2,3]\n\"str\"\nnull\n{\"e\":5}\n{\"e\":\"Stop\",\"ts\":\"x\",\"bg\":\"no\"}\n");
        junk.extend_from_slice(b"{\"e\":\"PreToolUse\",\"ts\":1e308,\"tuid\":7,\"agent\":[]}\n{\"e\":\"PostToolUseFailure\",\"intr\":\"yes\"}\n");
        junk.extend_from_slice(b"{\"e\":\"Stop\",\"bg\":[{\"id\":1},{\"status\":\"running\"},null,{\"id\":\"z\",\"status\":\"running\"}]}\n");
        junk.extend_from_slice(b"{\"e\":\"SubagentStop\"}\n{\"e\":\"Notification\",\"ntype\":\"idle_prompt\"}\n{\"e\":\"PreToolUse\",\"tool\":\"AskUserQuestion\",\"q\":{}}\n");
        junk.extend_from_slice("{\"e\":\"Unknown\u{1F600}\",\"ts\":-1}\n{\"e\":\"PreTool".as_bytes());
        let rows = Row::parse_lines(&junk);
        assert!(rows.len() >= 8, "{}", rows.len());
        let mut l = Live::default();
        for r in &rows {
            l.apply(r);
            let v = l.view(&Fallback { pid_status: Some("idle".into()), pid_at: Some(f64::MAX), ..Fallback::default() });
            let _ = (v.wire_json(), v.activity_text(), v.key(), v.wire_state());
        }
        // Every prefix of a real log parses without a panic too.
        let real = include_bytes!("../../tests/fixtures/cbox/hooks/probe-run1-sync.jsonl");
        for cut in (0..real.len()).step_by(97) {
            let _ = Row::parse_lines(&real[..cut]);
        }
        let dir = tempfile::tempdir().unwrap();
        std::fs::write(dir.path().join("s.jsonl"), &junk).unwrap();
        let mut hub = LiveHub::new(dir.path().into());
        assert!(hub.poll("s", 0.0).is_some());
    }

    #[test]
    fn redaction_masks_secret_values() {
        assert_eq!(redact("curl -H 'Authorization: Bearer abc.def' x"), "curl -H 'Authorization: Bearer *** x");
        assert_eq!(redact("GITHUB_TOKEN=ghp_123 gh pr list"), "GITHUB_TOKEN=*** gh pr list");
        assert_eq!(redact("mysql --password hunter2 -u root"), "mysql --password *** -u root");
        assert_eq!(redact("set API_KEY: sk-1"), "set API_KEY: ***");
        assert_eq!(redact("client_secret=x&y"), "client_secret=***");
        assert_eq!(redact("cargo test -p pc-agent"), "cargo test -p pc-agent");
        assert_eq!(redact("token"), "token");
        assert_eq!(redact("ÄÖ password: ü"), "ÄÖ password: ***");
    }

    #[test]
    fn summaries_are_one_redacted_line() {
        let s = summarize("Bash", &json!({"command": "export TOKEN=abc\nnpm test"}));
        assert!(s.contains("TOKEN=***") && !s.contains("abc") && !s.contains('\n'), "{s}");
        let s = summarize("Bash", &json!({"command": "x".repeat(1000)}));
        assert!(s.chars().count() <= SUM_MAX);
        assert!(!summarize("Read", &json!({"file_path": "C:\\a\\b\\main.rs"})).is_empty());
        assert!(!summarize("mcp__srv__tool", &json!(null)).is_empty());
        assert!(!summarize("", &json!("not an object")).is_empty());
    }

    #[test]
    fn context_from_usage() {
        let u = json!({"input_tokens": 10, "cache_creation_input_tokens": 1000, "cache_read_input_tokens": 99_000});
        assert_eq!(ctx_from_usage(Some("claude-opus-5-5"), &u), Some(Ctx { used: 100_010, window: 200_000, pct: 50 }));
        assert_eq!(ctx_from_usage(Some("claude-opus-5-5[1m]"), &u).unwrap().window, 1_000_000);
        assert_eq!(ctx_from_usage(None, &json!({"input_tokens": 300_000})).unwrap(), Ctx { used: 300_000, window: 1_000_000, pct: 30 });
        assert_eq!(ctx_from_usage(None, &json!({})), None);
        assert_eq!(ctx_from_usage(None, &json!("x")), None);
    }

    #[test]
    fn wire_json_has_the_contract_fields() {
        let mut rows = start();
        rows.push(row(2.0, "UserPromptSubmit", json!({"prompt_id": "p"})));
        rows.push(row(3.0, "PreToolUse", json!({"tool": "Bash", "tuid": "t", "sum": "💻 x"})));
        let fb = Fallback { ctx: Some(Ctx { used: 1, window: 200_000, pct: 0 }), ..Fallback::default() };
        let w = fold(&rows).view(&fb).wire_json();
        for k in ["v", "phase", "detail", "since", "source", "turn", "tool", "tools_running", "agents", "agents_running", "tasks", "tasks_running", "wait", "error", "context", "updated_at"] {
            assert!(w.get(k).is_some(), "{k}");
        }
        assert_eq!(w["turn"]["id"], "p");
        assert_eq!(w["tool"], json!({"name": "Bash", "summary": "💻 x", "started_at": 3.0}));
        assert_eq!(w["context"]["window"], 200_000);
    }

    #[test]
    fn replay_prints_a_timeline() {
        let dir = tempfile::tempdir().unwrap();
        let file = dir.path().join("e.jsonl");
        std::fs::write(&file, "{\"ts\":1,\"e\":\"SessionStart\"}\n{\"ts\":2,\"e\":\"UserPromptSubmit\"}\n").unwrap();
        let mut out = Vec::new();
        assert_eq!(replay_main(&[file.to_string_lossy().into_owned()], &mut out), 0);
        let text = String::from_utf8(out).unwrap();
        assert!(text.contains("working/thinking"), "{text}");
        assert_eq!(replay_main(&[], &mut Vec::new()), 64);
    }
}
