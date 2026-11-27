//! Live sub-agent tree for one Claude box session (pure: reads files, no processes).
//!
//! Rust port of web-app's `the Python prototype's cbox/tree.py`; it must pass the same golden fixtures
//! (`tests/fixtures/cbox/tree/`).
//!
//! Sources (spec "Sub-agent tree"):
//! 1. Claude sub-agents: `<session_dir>/<sid>/subagents/agent-<id>.meta.json` (+ `agent-<id>.jsonl`).
//!    Parent = the transcript (main or another agent's) holding the Agent `tool_use` with `toolUseId`.
//! 2. Codex/agy `ai-job` files: `<ai_jobs_dir>/*.json` whose `session` (part before `:`) is one of
//!    this session's sids. Parent = `parent` when it names a node; else the transcript whose Bash
//!    `tool_use` launched `ai-job <backend> --label <label>` within 15 s; else the session.
//!    (pc has no ai-job: pass a missing dir and these are simply absent.)
//! 3. Ledger rows (`<jobs>/*/ledger.jsonl`) add a STATUS `badge` once a node has ended.
//!
//! Clock rule: nodes carry only `started` / `ended` (unix seconds). Nothing here computes an elapsed
//! value, so no node's clock can be frozen by the server: the phone ticks every running node,
//! parents included, from its own `started`. `now` is accepted for the contract but never shapes the
//! output.

use std::collections::{HashMap, HashSet};
use std::path::{Path, PathBuf};

use serde_json::{Map, Value};

use super::model::{Node, iso_ts, str_truthy, text_or_empty, truthy};

pub const LAUNCH_WINDOW_S: f64 = 15.0;
pub const STATUS_WORDS: [&str; 4] = ["DONE", "PARTIAL", "FAILED", "BLOCKED"];

#[derive(Clone, Debug, Default)]
pub struct TreeInputs {
    /// `<config>/projects/<slug>`; sub-agents live in `<session_dir>/<sid>/subagents/`.
    pub session_dir: PathBuf,
    /// The session's main transcripts (one per sid, /clear continuations included).
    pub transcripts: Vec<PathBuf>,
    pub sids: Vec<String>,
    /// hooks.jsonl rows (SubagentStart / SubagentStop carry agent_id).
    pub hook_events: Vec<Value>,
    pub ai_jobs_dir: PathBuf,
    /// Glob like `<dir>/*/ledger.jsonl`; "" = none.
    pub ledger_glob: String,
    pub live: bool,
    /// The session's turn is over (state idle): no foreground agent launched from the main
    /// transcript can still be running (port of the reference app backend's `idle` rule).
    pub idle: bool,
    /// `<config>/projects`: transcripts and sub-agent files are read only when they resolve inside
    /// it (no link or junction out of it), checked before and again after each read.
    pub guard: Option<PathBuf>,
}

pub fn short_type(agent_type: Option<&str>) -> String {
    let word = agent_type.unwrap_or("").trim();
    if word.is_empty() || word == "general-purpose" {
        return "agent".into();
    }
    word.to_lowercase().chars().take(16).collect()
}

pub fn short_model(model: Option<&str>) -> Option<String> {
    let model = model.filter(|m| !m.is_empty() && *m != "inherit")?;
    let low = model.to_ascii_lowercase();
    if let Some((_, fam)) = ["opus", "sonnet", "haiku", "fable"]
        .iter()
        .filter_map(|f| low.find(f).map(|p| (p, *f)))
        .min_by_key(|(p, _)| *p)
    {
        return Some(fam.to_string());
    }
    let m = model.strip_prefix("claude-").unwrap_or(model);
    let b = m.as_bytes();
    let m = if b.len() >= 9 && b[b.len() - 9] == b'-' && b[b.len() - 8..].iter().all(u8::is_ascii_digit) {
        &m[..m.len() - 9]
    } else {
        m
    };
    Some(m.chars().take(12).collect())
}

/// ISO-8601 string, unix seconds or unix ms -> unix seconds.
fn ts(value: Option<&Value>) -> Option<f64> {
    match value? {
        Value::Number(n) => {
            let v = n.as_f64()?;
            Some(if v > 1e11 { v / 1000.0 } else { v })
        }
        Value::String(s) if !s.is_empty() => iso_ts(s).or_else(|| {
            let v: f64 = s.trim().parse().ok()?;
            Some(if v > 1e11 { v / 1000.0 } else { v })
        }),
        _ => None,
    }
}

/// Read a file, refusing it unless it is contained in `guard` (when given): checked on the path,
/// then on the opened handle (its final path and type), so a path swapped for a link between
/// the check and the open is refused too.
fn read_in(path: &Path, guard: Option<&Path>) -> Option<Vec<u8>> {
    use std::io::Read;
    let mut fh = match guard {
        Some(g) => super::transcript::open_contained(g, path).ok()??,
        None => std::fs::File::open(path).ok()?,
    };
    let mut bytes = Vec::new();
    fh.read_to_end(&mut bytes).ok()?;
    Some(bytes)
}

fn read_json(path: &Path, guard: Option<&Path>) -> Option<Value> {
    let text = read_in(path, guard)?;
    serde_json::from_slice(&text).ok()
}

/// Non-empty jsonl lines that parse to objects, with their raw text (partial last lines skipped).
fn lines(path: &Path, guard: Option<&Path>) -> Vec<(String, Map<String, Value>)> {
    let Some(bytes) = read_in(path, guard) else { return Vec::new() };
    String::from_utf8_lossy(&bytes)
        .split('\n')
        .filter_map(|raw| {
            let raw = raw.trim();
            if raw.is_empty() {
                return None;
            }
            match serde_json::from_str::<Value>(raw) {
                Ok(Value::Object(entry)) => Some((raw.to_string(), entry)),
                _ => None,
            }
        })
        .collect()
}

fn content_of(entry: &Map<String, Value>) -> Option<&Value> {
    entry.get("message").and_then(|m| m.get("content"))
}

/// Same rule as transcript.rs's user Message (spec "Transcript -> messages").
fn is_user_message(entry: &Map<String, Value>) -> bool {
    if entry.get("type").and_then(Value::as_str) != Some("user")
        || truthy(entry.get("isMeta"))
        || truthy(entry.get("isSidechain"))
    {
        return false;
    }
    let text = match content_of(entry) {
        Some(Value::String(s)) => s.clone(),
        Some(Value::Array(blocks)) => {
            if blocks.is_empty()
                || blocks.iter().any(|b| b.get("type").and_then(Value::as_str) != Some("text") || !b.is_object())
            {
                return false;
            }
            blocks
                .iter()
                .map(|b| match b.get("text") {
                    None => String::new(),
                    Some(Value::String(s)) => s.clone(),
                    Some(Value::Null) => "None".into(),
                    Some(v) => v.to_string(),
                })
                .collect::<Vec<_>>()
                .join("\n")
        }
        _ => return false,
    };
    let head = text.trim_start();
    !(head.starts_with("<task-notification>") || head.starts_with("<local-command-") || head.starts_with("<command-"))
}

fn is_word(c: char) -> bool {
    c.is_alphanumeric() || c == '_'
}

/// `\bai-job\s+(codex|agy)\b` -> backend.
fn ai_launch(cmd: &str) -> Option<&'static str> {
    let mut from = 0;
    while let Some(p) = cmd[from..].find("ai-job") {
        let at = from + p;
        from = at + 1;
        if cmd[..at].chars().next_back().is_some_and(is_word) {
            continue;
        }
        let rest = &cmd[at + "ai-job".len()..];
        let after = rest.trim_start();
        if after.len() == rest.len() {
            continue;
        }
        for backend in ["codex", "agy"] {
            if let Some(tail) = after.strip_prefix(backend) {
                if !tail.chars().next().is_some_and(is_word) {
                    return Some(backend);
                }
            }
        }
    }
    None
}

/// `--label(?:\s+|=)(?:"((?:[^"\\]|\\.)*)"|'([^']*)'|(\S+))` -> the first matching group.
fn ai_label(cmd: &str) -> Option<String> {
    let mut from = 0;
    while let Some(p) = cmd[from..].find("--label") {
        let at = from + p;
        from = at + 1;
        let rest = &cmd[at + "--label".len()..];
        let value = {
            let ws = rest.trim_start();
            if ws.len() < rest.len() {
                ws
            } else if let Some(v) = rest.strip_prefix('=') {
                v
            } else {
                continue;
            }
        };
        if let Some(body) = value.strip_prefix('"') {
            let mut chars = body.char_indices();
            let mut end = None;
            while let Some((i, c)) = chars.next() {
                match c {
                    '"' => {
                        end = Some(i);
                        break;
                    }
                    '\\' => match chars.next() {
                        Some((_, '\n')) | None => break,
                        Some(_) => {}
                    },
                    _ => {}
                }
            }
            if let Some(end) = end {
                return Some(body[..end].to_string());
            }
        } else if let Some(body) = value.strip_prefix('\'') {
            if let Some(end) = body.find('\'') {
                return Some(body[..end].to_string());
            }
        }
        let word: String = value.chars().take_while(|c| !c.is_whitespace()).collect();
        if !word.is_empty() {
            return Some(word);
        }
    }
    None
}

/// `<tag>(.*?)</tag>` bodies, non-overlapping (DOTALL).
fn tag_bodies<'a>(text: &'a str, tag: &str) -> Vec<&'a str> {
    let (open, close) = (format!("<{tag}>"), format!("</{tag}>"));
    let mut out = Vec::new();
    let mut from = 0;
    while let Some(p) = text[from..].find(&open) {
        let start = from + p + open.len();
        let Some(q) = text[start..].find(&close) else { break };
        out.push(&text[start..start + q]);
        from = start + q + close.len();
    }
    out
}

fn first_tag<'a>(text: &'a str, tag: &str) -> Option<&'a str> {
    let (open, close) = (format!("<{tag}>"), format!("</{tag}>"));
    let start = text.find(&open)? + open.len();
    let end = text[start..].find(&close)? + start;
    Some(text[start..end].trim())
}

fn py_int(v: Option<&Value>) -> i64 {
    match v {
        Some(Value::Number(n)) => n.as_i64().or_else(|| n.as_f64().map(|f| f as i64)).unwrap_or(0),
        Some(Value::String(s)) => s.trim().parse().unwrap_or(0),
        Some(Value::Bool(b)) => i64::from(*b),
        _ => 0,
    }
}

struct Launch {
    ts: f64,
    backend: &'static str,
    label: Option<String>,
    command: String,
    owner: Option<String>,
    turn: Option<String>,
}

#[derive(Default)]
struct Scan {
    /// tool_use_id -> (owner, ts, turn)
    tool_uses: HashMap<String, (Option<String>, Option<f64>, Option<String>)>,
    /// tool_use_id -> (ts, is_error, is_async)
    results: HashMap<String, (Option<f64>, bool, bool)>,
    /// tool-use-id or task-id -> (ts, status)
    notes: HashMap<String, (f64, String)>,
    launches: Vec<Launch>,
    /// agent id -> tokens
    usage: HashMap<String, i64>,
    first_ts: HashMap<String, f64>,
    last_ts: HashMap<String, f64>,
    /// agent id -> ts of a final `end_turn` reply in its own transcript (cleared by any later
    /// assistant/user entry). Port of the reference app backend's `ended_ts`.
    ended_ts: HashMap<String, Option<f64>>,
    /// agent id -> model id of its last assistant entry (e.g. `claude-opus-5-5[1m]`).
    models: HashMap<String, String>,
    /// Latest proof in a main transcript that a turn ended: an `end_turn` reply, a turn-end system
    /// row (`stop_hook_summary` / `turn_duration`) or an Esc interrupt row. A foreground agent
    /// launched before it cannot still be running; one launched after it (a turn woken by a
    /// background task's notification, which leaves the session `idle`) can.
    main_turn_end: Option<f64>,
}

/// Esc in Claude Code writes this as a user row (same prefix as transcript.rs's INTERRUPT_PREFIX).
const INTERRUPT_PREFIX: &str = "[Request interrupted by user";
const TURN_END_SUBTYPES: [&str; 2] = ["stop_hook_summary", "turn_duration"];

/// Whether a main-transcript row proves the turn it belongs to is over.
fn ends_turn(entry: &Map<String, Value>) -> bool {
    match entry.get("type").and_then(Value::as_str) {
        Some("assistant") => {
            entry.get("message").and_then(|m| m.get("stop_reason")).and_then(Value::as_str) == Some("end_turn")
        }
        Some("system") => {
            entry.get("subtype").and_then(Value::as_str).is_some_and(|s| TURN_END_SUBTYPES.contains(&s))
        }
        Some("user") => match content_of(entry) {
            Some(Value::String(s)) => s.trim_start().starts_with(INTERRUPT_PREFIX),
            Some(Value::Array(blocks)) => blocks.iter().any(|b| {
                b.get("type").and_then(Value::as_str) == Some("text")
                    && b.get("text").and_then(Value::as_str).is_some_and(|t| t.trim_start().starts_with(INTERRUPT_PREFIX))
            }),
            _ => false,
        },
        _ => false,
    }
}

/// `owner` = None for a main transcript, else the agent id whose agent-<id>.jsonl this is.
fn scan_file(path: &Path, owner: Option<&str>, scan: &mut Scan, guard: Option<&Path>) {
    let mut group: Option<String> = None; // current assistant Message id, main transcripts only
    for (raw, entry) in lines(path, guard) {
        let t = ts(entry.get("timestamp"));
        if let (Some(o), Some(t)) = (owner, t) {
            scan.first_ts.entry(o.to_string()).or_insert(t);
            scan.last_ts.insert(o.to_string(), t);
        }
        if let Some(o) = owner {
            // An agent's own transcript ends with an end_turn reply when it is done.
            let et = entry.get("type").and_then(Value::as_str);
            let stop = entry.get("message").and_then(|m| m.get("stop_reason")).and_then(Value::as_str);
            if et == Some("assistant") && stop == Some("end_turn") {
                let at = t.or_else(|| scan.last_ts.get(o).copied());
                scan.ended_ts.insert(o.to_string(), at);
            } else if matches!(et, Some("assistant") | Some("user")) {
                scan.ended_ts.remove(o);
            }
            if et == Some("assistant") {
                if let Some(m) = entry.get("message").and_then(|m| m.get("model")).and_then(Value::as_str) {
                    scan.models.insert(o.to_string(), m.to_string());
                }
            }
        }
        if raw.contains("<task-notification>") {
            for body in tag_bodies(&raw, "task-notification") {
                let status = first_tag(body, "status").unwrap_or("").to_lowercase();
                for key in [first_tag(body, "tool-use-id"), first_tag(body, "task-id")].into_iter().flatten() {
                    if key.is_empty() {
                        continue;
                    }
                    if let Some(t) = t {
                        let newer = scan.notes.get(key).is_none_or(|prev| t >= prev.0);
                        if newer {
                            scan.notes.insert(key.to_string(), (t, status.clone()));
                        }
                    }
                }
            }
        }
        let etype = entry.get("type").and_then(Value::as_str);
        if owner.is_none() {
            if let Some(t) = t.filter(|_| ends_turn(&entry)) {
                scan.main_turn_end = Some(scan.main_turn_end.map_or(t, |prev| prev.max(t)));
            }
            if is_user_message(&entry) {
                group = None;
            } else if etype == Some("assistant") && group.is_none() {
                group = entry.get("uuid").and_then(Value::as_str).map(str::to_string);
            }
        }
        let message = entry.get("message");
        let content = content_of(&entry);
        if etype == Some("assistant") {
            if let Some(Value::Array(blocks)) = content {
                let turn = if owner.is_none() { group.clone() } else { None };
                for block in blocks {
                    if block.get("type").and_then(Value::as_str) != Some("tool_use") {
                        continue;
                    }
                    if let Some(tid) = str_truthy(block.get("id")) {
                        scan.tool_uses
                            .entry(tid.to_string())
                            .or_insert((owner.map(str::to_string), t, turn.clone()));
                    }
                    let cmd = block.get("input").and_then(|i| i.get("command")).and_then(Value::as_str);
                    if let (Some("Bash"), Some(cmd), Some(t)) = (block.get("name").and_then(Value::as_str), cmd, t) {
                        if let Some(backend) = ai_launch(cmd) {
                            let label = ai_label(cmd).filter(|l| !l.contains('$')); // built by the shell
                            scan.launches.push(Launch {
                                ts: t,
                                backend,
                                label,
                                command: cmd.to_string(),
                                owner: owner.map(str::to_string),
                                turn: turn.clone(),
                            });
                        }
                    }
                }
                if let (Some(o), Some(Value::Object(usage))) = (owner, message.and_then(|m| m.get("usage"))) {
                    let total = ["input_tokens", "cache_read_input_tokens", "cache_creation_input_tokens", "output_tokens"]
                        .iter()
                        .map(|k| if truthy(usage.get(*k)) { py_int(usage.get(*k)) } else { 0 })
                        .sum();
                    scan.usage.insert(o.to_string(), total);
                }
            }
        }
        if etype == Some("user") {
            if let Some(Value::Array(blocks)) = content {
                let is_async = match entry.get("toolUseResult") {
                    Some(Value::Object(tur)) => {
                        tur.get("isAsync") == Some(&Value::Bool(true))
                            || tur.get("status").and_then(Value::as_str) == Some("async_launched")
                    }
                    _ => false,
                };
                for block in blocks {
                    if block.get("type").and_then(Value::as_str) != Some("tool_result") {
                        continue;
                    }
                    if let Some(id) = str_truthy(block.get("tool_use_id")) {
                        scan.results
                            .entry(id.to_string())
                            .or_insert((t, truthy(block.get("is_error")), is_async));
                    }
                }
            }
        }
    }
}

/// agent id -> (event, ts) of its latest SubagentStart/SubagentStop.
fn hook_state(events: &[Value]) -> HashMap<String, (String, Option<f64>)> {
    let mut out: HashMap<String, (String, Option<f64>)> = HashMap::new();
    for ev in events {
        let name = ev.get("event").and_then(Value::as_str);
        let Some(name) = name.filter(|n| *n == "SubagentStart" || *n == "SubagentStop") else { continue };
        let Some(aid) = str_truthy(ev.get("agent_id")) else { continue };
        let t = ts(ev.get("ts"));
        let newer = out.get(aid).is_none_or(|prev| t.unwrap_or(0.0) >= prev.1.unwrap_or(0.0));
        if newer {
            out.insert(aid.to_string(), (name.to_string(), t));
        }
    }
    out
}

fn sorted_names(dir: &Path, keep: impl Fn(&str) -> bool) -> Vec<String> {
    let Ok(rd) = std::fs::read_dir(dir) else { return Vec::new() };
    let mut names: Vec<String> = rd
        .filter_map(|e| e.ok())
        .map(|e| e.file_name().to_string_lossy().into_owned())
        .filter(|n| keep(n))
        .collect();
    names.sort();
    names
}

fn mtime(path: &Path) -> Option<f64> {
    let m = std::fs::metadata(path).ok()?.modified().ok()?;
    Some(m.duration_since(std::time::UNIX_EPOCH).ok()?.as_secs_f64())
}

fn claude_nodes(inputs: &TreeInputs, scan: &mut Scan) -> Vec<Node> {
    let mut metas: Vec<(String, Map<String, Value>, PathBuf)> = Vec::new();
    for sid in &inputs.sids {
        let sub = inputs.session_dir.join(sid).join("subagents");
        if let Some(g) = &inputs.guard
            && !matches!(super::transcript::dir_contained(g, &sub), Ok(true))
        {
            continue; // missing, a link, or outside the projects folder: not enumerated
        }
        for name in sorted_names(&sub, |n| n.starts_with("agent-") && n.ends_with(".meta.json") && n.len() >= 16) {
            let aid = name["agent-".len()..name.len() - ".meta.json".len()].to_string();
            let path = sub.join(&name);
            if let Some(Value::Object(meta)) = read_json(&path, inputs.guard.as_deref()) {
                if !aid.is_empty() {
                    metas.push((aid, meta, path));
                }
            }
        }
    }
    for (aid, _, path) in &metas {
        scan_file(&path.with_file_name(format!("agent-{aid}.jsonl")), Some(aid), scan, inputs.guard.as_deref());
    }

    let hooks = hook_state(&inputs.hook_events);
    // The latest turn end from either source: a Stop hook row or the main transcript.
    let turn_end = inputs
        .hook_events
        .iter()
        .filter(|ev| matches!(ev.get("event").and_then(Value::as_str), Some("Stop") | Some("StopFailure")))
        .filter_map(|ev| ts(ev.get("ts")))
        .chain(scan.main_turn_end)
        .reduce(f64::max);
    let ids: HashSet<&str> = metas.iter().map(|(a, _, _)| a.as_str()).collect();
    let mut nodes = Vec::new();
    for (aid, meta, path) in &metas {
        let tuid = str_truthy(meta.get("toolUseId"));
        let use_ = tuid.and_then(|t| scan.tool_uses.get(t));
        let (owner, launched, turn) = use_.cloned().unwrap_or((None, None, None));
        let from_main = use_.is_some() && owner.is_none();
        let mut parent = if use_.is_some() {
            owner
        } else {
            meta.get("parentAgentId").and_then(Value::as_str).map(str::to_string)
        };
        if parent.as_deref().is_none_or(|p| !ids.contains(p) || p == aid) {
            parent = None;
        }
        let started = match launched.filter(|v| *v != 0.0) {
            Some(v) => v,
            None => match scan.first_ts.get(aid.as_str()) {
                Some(v) => *v,
                None => mtime(path).unwrap_or(0.0),
            },
        };
        let last = scan.last_ts.get(aid.as_str()).copied();

        let (mut state, mut ended) = ("running", None);
        let result = tuid.and_then(|t| scan.results.get(t));
        let note = tuid.and_then(|t| scan.notes.get(t)).or_else(|| scan.notes.get(aid.as_str()));
        let failed_in_transcript = result.is_some_and(|r| r.1) || note.is_some_and(|n| n.1 == "failed");
        // Only a SubagentStop hook settles the node by itself; any other hook row (SubagentStart)
        // falls through to the transcript evidence, so an interrupted agent or a lost stop hook
        // still ends once its tool_result / note / finished flag is there.
        let hook = hooks.get(aid.as_str());
        if let Some((_, hook_ts)) = hook.filter(|(event, _)| event == "SubagentStop") {
            state = if failed_in_transcript { "failed" } else { "done" };
            ended = *hook_ts;
        } else if let Some(r) = result.filter(|r| !r.2) {
            state = if r.1 { "failed" } else { "done" };
            ended = r.0;
        } else if let Some(n) = note {
            state = match n.1.as_str() {
                "failed" => "failed",
                "killed" => "stopped",
                _ => "done",
            };
            ended = Some(n.0);
        } else if meta.get("finished") == Some(&Value::Bool(true)) {
            state = "done";
            ended = last;
        } else if let Some(at) = scan.ended_ts.get(aid.as_str()) {
            // Its own transcript ended with an end_turn reply: done even if SubagentStop was lost.
            state = "done";
            ended = at.or(last);
        }
        // A SubagentStart newer than the transcript's end evidence means the agent was resumed.
        if let Some((_, Some(started_again))) = hook.filter(|(event, _)| event == "SubagentStart") {
            // Without an end timestamp, compare against the transcript's last activity; with no
            // evidence of when it settled at all, a settled node stays settled.
            if state != "running" && ended.or(last).is_some_and(|e| *started_again > e) {
                (state, ended) = ("running", None);
            }
        }
        if state == "running" && !inputs.live {
            state = "stopped";
            ended = last;
        } else if state == "running"
            && inputs.idle
            && from_main
            && result.is_none()
            && turn_end.is_some_and(|end| launched.is_none_or(|at| end > at))
        {
            // Launched from the main transcript, no tool_result, and the turn that launched it is
            // over: a foreground agent always returns before its turn ends (a background one gets an
            // async result at once). `idle` alone is not proof: a turn woken by a background task's
            // <task-notification> may never mark the session working, so the turn end must be newer
            // than the launch.
            state = "stopped";
            ended = last;
        }
        if let Some(e) = ended {
            if e < started {
                ended = Some(started);
            }
        }
        let model_src = if truthy(meta.get("model")) { meta.get("model") } else { meta.get("pickedEffortModel") };
        let context_window = context_window_of(
            [meta.get("model").and_then(Value::as_str), scan.models.get(aid.as_str()).map(String::as_str)],
        );
        nodes.push(Node {
            id: aid.clone(),
            parent,
            ai: "claude".into(),
            kind: short_type(meta.get("agentType").and_then(Value::as_str)),
            label: str_truthy(meta.get("description")).unwrap_or("").to_string(),
            model: short_model(model_src.and_then(Value::as_str)),
            effort: str_truthy(meta.get("effort")).map(str::to_string),
            state: state.into(),
            started,
            ended,
            tokens: scan.usage.get(aid.as_str()).copied(),
            context_window,
            turn,
            badge: None,
        });
    }
    nodes
}

/// The context window, only when a model id says so outright (`[1m]` suffix = the 1M-context
/// beta). Anything else is unknown and left out, so the phone shows the used tokens only.
pub fn context_window_of(models: [Option<&str>; 2]) -> Option<i64> {
    models.into_iter().flatten().any(|m| m.to_ascii_lowercase().contains("[1m]")).then_some(1_000_000)
}

fn job_tokens(value: Option<&Value>) -> Option<i64> {
    let num = |v: &Value| match v {
        Value::Number(n) => n.as_i64().or_else(|| n.as_f64().map(|f| f as i64)),
        _ => None,
    };
    match value? {
        v @ Value::Number(_) => num(v),
        Value::Object(o) => ["used", "total", "total_tokens"].iter().find_map(|k| o.get(*k).and_then(num)),
        _ => None,
    }
}

fn job_nodes(inputs: &TreeInputs, scan: &Scan, claude: &[Node]) -> Vec<Node> {
    let sids: HashSet<&str> = inputs.sids.iter().map(String::as_str).collect();
    let mut jobs: Vec<(f64, String, Map<String, Value>)> = Vec::new();
    for name in sorted_names(&inputs.ai_jobs_dir, |n| n.ends_with(".json")) {
        let path = inputs.ai_jobs_dir.join(&name);
        let Some(Value::Object(job)) = read_json(&path, None) else { continue };
        let backend = job.get("backend").and_then(Value::as_str);
        if !matches!(backend, Some("codex") | Some("agy")) {
            continue;
        }
        let session = text_or_empty(job.get("session"));
        if !sids.contains(session.split(':').next().unwrap_or("")) {
            continue;
        }
        let Some(started) = ts(job.get("started")) else { continue };
        let jid = if truthy(job.get("id")) {
            text_or_empty(job.get("id"))
        } else {
            name[..name.len() - ".json".len()].to_string()
        };
        jobs.push((started, jid, job));
    }
    jobs.sort_by(|a, b| a.0.partial_cmp(&b.0).unwrap_or(std::cmp::Ordering::Equal).then_with(|| a.1.cmp(&b.1)));

    let known: HashSet<&str> =
        claude.iter().map(|n| n.id.as_str()).chain(jobs.iter().map(|(_, j, _)| j.as_str())).collect();
    let mut used: HashSet<usize> = HashSet::new();
    let mut nodes = Vec::new();
    for (started, jid, job) in &jobs {
        let backend = job.get("backend").and_then(Value::as_str).unwrap_or("");
        let (mut parent, mut turn) = (None, None);
        let declared = job.get("parent").and_then(Value::as_str);
        if let Some(d) = declared.filter(|d| known.contains(d) && *d != jid) {
            parent = Some(d.to_string());
        } else {
            let want = text_or_empty(job.get("label"));
            let mut best: Option<(usize, f64)> = None;
            for (i, l) in scan.launches.iter().enumerate() {
                if used.contains(&i) || l.backend != backend {
                    continue;
                }
                let d = (started - l.ts).abs();
                if d > LAUNCH_WINDOW_S {
                    continue;
                }
                let matches = l.label.as_deref() == Some(want.as_str())
                    || (l.label.is_none() && l.command.contains(want.as_str()));
                if want.is_empty() || !matches {
                    continue;
                }
                if best.is_none_or(|(_, gap)| d < gap) {
                    best = Some((i, d));
                }
            }
            if let Some((i, _)) = best {
                used.insert(i);
                let l = &scan.launches[i];
                parent = l.owner.clone().filter(|o| known.contains(o.as_str()));
                turn = if l.owner.is_none() { l.turn.clone() } else { None };
            }
        }
        let raw_state = job.get("state");
        let mut state = match raw_state.and_then(Value::as_str) {
            Some(s @ ("running" | "done" | "failed")) => s,
            _ if truthy(raw_state) => "stopped",
            _ => "running",
        };
        let ended = ts(job.get("ended"));
        if state == "running" && ended.is_some() {
            state = "done";
        }
        if state == "running" && !inputs.live {
            state = "stopped";
        }
        nodes.push(Node {
            id: jid.clone(),
            parent,
            ai: backend.into(),
            kind: backend.into(),
            label: text_or_empty(job.get("label")),
            model: short_model(job.get("model").and_then(Value::as_str)),
            effort: str_truthy(job.get("effort")).map(str::to_string),
            state: state.into(),
            started: *started,
            ended: if state != "running" { ended } else { None },
            tokens: if matches!(job.get("tokens"), Some(Value::Bool(_))) { None } else { job_tokens(job.get("tokens")) },
            context_window: None,
            turn,
            badge: None,
        });
    }
    nodes
}

/// Shell-style wildcard match of one name (`*`, `?`); hidden names need a pattern starting with '.'.
fn wild(pattern: &[char], name: &[char]) -> bool {
    match pattern.split_first() {
        None => name.is_empty(),
        Some(('*', rest)) => (0..=name.len()).any(|i| wild(rest, &name[i..])),
        Some(('?', rest)) => !name.is_empty() && wild(rest, &name[1..]),
        Some((c, rest)) => name.first() == Some(c) && wild(rest, &name[1..]),
    }
}

/// Minimal `glob.glob`: `*` / `?` inside path components; results sorted.
pub fn glob_paths(pattern: &str) -> Vec<PathBuf> {
    if pattern.is_empty() {
        return Vec::new();
    }
    let seps: &[char] = if cfg!(windows) { &['/', '\\'] } else { &['/'] };
    let mut parts: Vec<&str> = pattern.split(seps).collect();
    let mut bases: Vec<PathBuf> = vec![if pattern.starts_with(seps) {
        parts.remove(0);
        PathBuf::from(&pattern[..1])
    } else if cfg!(windows) && parts.first().is_some_and(|p| p.ends_with(':')) {
        PathBuf::from(format!("{}\\", parts.remove(0)))
    } else {
        PathBuf::new()
    }];
    for (i, part) in parts.iter().enumerate() {
        let last = i + 1 == parts.len();
        let mut next = Vec::new();
        for base in &bases {
            if part.contains(['*', '?']) {
                let pat: Vec<char> = part.chars().collect();
                let dir = if base.as_os_str().is_empty() { Path::new(".") } else { base.as_path() };
                for name in sorted_names(dir, |n| (!n.starts_with('.') || part.starts_with('.')) && wild(&pat, &n.chars().collect::<Vec<_>>())) {
                    next.push(base.join(name));
                }
            } else if !part.is_empty() {
                next.push(base.join(part));
            } else {
                next.push(base.clone());
            }
        }
        bases = next.into_iter().filter(|p| if last { p.exists() } else { p.is_dir() }).collect();
    }
    bases.sort();
    bases
}

fn ledger_badges(pattern: &str, ids: &HashSet<String>) -> HashMap<String, String> {
    let mut out = HashMap::new();
    for path in glob_paths(pattern) {
        for (_, row) in lines(&path, None) {
            let status = text_or_empty(row.get("status")).to_uppercase();
            if let Some(aid) = row.get("agent_id").and_then(Value::as_str) {
                if ids.contains(aid) && STATUS_WORDS.contains(&status.as_str()) {
                    out.insert(aid.to_string(), status);
                }
            }
        }
    }
    out
}

/// Nodes per spec (+ `badge`), ordered by (started, id). `now` never shapes the output.
pub fn build_tree(inputs: &TreeInputs, _now: f64) -> Vec<Node> {
    let mut scan = Scan::default();
    for path in &inputs.transcripts {
        scan_file(path, None, &mut scan, inputs.guard.as_deref());
    }
    let mut nodes = claude_nodes(inputs, &mut scan);
    let jobs = job_nodes(inputs, &scan, &nodes);
    nodes.extend(jobs);

    let mut by_id: HashMap<String, usize> = HashMap::new();
    for (i, n) in nodes.iter().enumerate() {
        by_id.insert(n.id.clone(), i);
    }
    // Children show under the turn of their top-level ancestor (cycle-safe walk).
    for i in 0..nodes.len() {
        let mut seen: HashSet<String> = HashSet::from([nodes[i].id.clone()]);
        let mut cur = i;
        while let Some(p) = nodes[cur].parent.clone() {
            match by_id.get(&p) {
                Some(&j) if !seen.contains(&p) => {
                    seen.insert(p);
                    cur = j;
                }
                _ => break,
            }
        }
        if nodes[cur].parent.as_ref().is_some_and(|p| seen.contains(p)) {
            nodes[cur].parent = None; // corrupt data made a cycle: break it here
        }
        if cur != i {
            nodes[i].turn = nodes[cur].turn.clone();
        }
    }

    let ids: HashSet<String> = by_id.keys().cloned().collect();
    let badges = ledger_badges(&inputs.ledger_glob, &ids);
    for n in &mut nodes {
        if n.state != "running" {
            if let Some(b) = badges.get(&n.id) {
                n.badge = Some(b.clone());
            }
        }
    }
    nodes.sort_by(|a, b| {
        a.started.partial_cmp(&b.started).unwrap_or(std::cmp::Ordering::Equal).then_with(|| a.id.cmp(&b.id))
    });
    nodes
}
