//! Claude Code hook sink and hook settings (port of the Python prototype's cbox/hook.py + hooks.py).
//!
//! `pc-agent.exe hook <event> <chat_id>` reads the hook payload JSON on stdin and appends one line to
//! `<state_base>\home-hub\cbox\<chat_id>\hooks.jsonl` (`%LOCALAPPDATA%` on Windows, `$XDG_STATE_HOME` or
//! `~/.local/state` elsewhere: [`super::registry::state_base`]). It prints nothing (SessionStart/UserPromptSubmit
//! stdout would be injected into Claude's context), never touches the network and always exits 0.

use serde_json::{Map, Value, json};
use std::fs::{File, OpenOptions};
use std::io::{Read, Seek, SeekFrom, Write};
use std::path::{Path, PathBuf};

pub const HOOK_EVENTS: [&str; 7] = [
    "SessionStart",
    "UserPromptSubmit",
    "Stop",
    "StopFailure",
    "Notification",
    "SubagentStart",
    "SubagentStop",
];
pub const HOOK_TIMEOUT: u64 = 5;
/// The global live-state hooks (`<exe> hook ev`, async; SessionEnd sync): every event the live
/// engine (live.rs) folds. SessionStart rows come from the existing `hook register` entry.
pub const LIVE_EVENTS: [&str; 13] = [
    "UserPromptSubmit",
    "PreToolUse",
    "PostToolUse",
    "PostToolUseFailure",
    "PermissionRequest",
    "Notification",
    "SubagentStart",
    "SubagentStop",
    "Stop",
    "StopFailure",
    "PreCompact",
    "PostCompact",
    "SessionEnd",
];
/// SessionEnd runs sync (an async hook may die with the exiting Claude): a short budget.
pub const END_TIMEOUT: u64 = 2;
/// `hook ev` reads this much stdin (a Write of a big file carries it in `tool_input`).
const MAX_EV_STDIN: u64 = 32 << 20;
const MAX_STDIN: u64 = 1 << 20;
const MAX_READ: u64 = 1 << 20;
const OPTIONAL: [&str; 4] = ["agent_id", "agent_type", "notification_type", "source"];
const MESSAGE_MAX: usize = 300;

/// `^[A-Za-z0-9][A-Za-z0-9-]{0,63}$`
pub fn valid_chat_id(id: &str) -> bool {
    let bytes = id.as_bytes();
    !bytes.is_empty()
        && bytes.len() <= 64
        && bytes[0].is_ascii_alphanumeric()
        && bytes.iter().all(|b| b.is_ascii_alphanumeric() || *b == b'-')
}

/// `^[A-Za-z]{1,40}$`
pub fn valid_event(event: &str) -> bool {
    (1..=40).contains(&event.len()) && event.bytes().all(|b| b.is_ascii_alphabetic())
}

fn truncate(text: &str, max: usize) -> String {
    text.chars().take(max).collect()
}

/// The hooks.jsonl row for one hook call (same fields as hook.py).
pub fn record(event: &str, payload: &Value, now: f64) -> Value {
    let text = |key: &str| payload.get(key).and_then(Value::as_str).map(str::to_owned);
    let mut row = Map::new();
    row.insert("event".into(), json!(event));
    row.insert("ts".into(), json!(now));
    row.insert("session_id".into(), json!(text("session_id")));
    row.insert("transcript_path".into(), json!(text("transcript_path")));
    for key in OPTIONAL {
        if let Some(value) = text(key).filter(|v| !v.is_empty()) {
            row.insert(key.into(), json!(truncate(&value, 200)));
        }
    }
    // The prompt itself is not kept, only a digest: the session manager confirms a typed message
    // reached Claude when a UserPromptSubmit with the same digest comes back (design (c)).
    if event == "UserPromptSubmit"
        && let Some(prompt) = text("prompt")
    {
        row.insert("prompt_sha".into(), json!(prompt_digest(&prompt)));
    }
    if event == "Notification"
        && let Some(message) = text("message").filter(|v| !v.is_empty())
    {
        row.insert("message".into(), json!(truncate(&message, MESSAGE_MAX)));
    }
    Value::Object(row)
}

/// Digest of a prompt as Claude got it: SHA-256 of its words joined by single spaces (whitespace
/// differences from the paste do not count), first 16 hex digits.
pub fn prompt_digest(text: &str) -> String {
    use sha2::{Digest, Sha256};
    let words = text.split_whitespace().collect::<Vec<_>>().join(" ");
    Sha256::digest(words.as_bytes()).iter().take(8).map(|b| format!("{b:02x}")).collect()
}

pub fn hooks_path(root: &Path, chat_id: &str) -> Option<PathBuf> {
    valid_chat_id(chat_id).then(|| root.join(chat_id).join("hooks.jsonl"))
}

pub fn append(root: &Path, chat_id: &str, row: &Value) -> std::io::Result<()> {
    let path = hooks_path(root, chat_id).ok_or(std::io::ErrorKind::InvalidInput)?;
    if let Some(dir) = path.parent() {
        std::fs::create_dir_all(dir)?;
    }
    let mut line = serde_json::to_vec(row)?;
    line.push(b'\n');
    // One write call per row: appends from parallel hooks stay whole lines.
    OpenOptions::new().create(true).append(true).open(path)?.write_all(&line)
}

/// The event-log row (live.rs [`super::live::Row`], `v:1`) for one hook payload, or None (no valid
/// `session_id` or event name). Never the prompt, the tool output or the whole tool input: a
/// redacted one-line `sum`, ids, and the few fields the engine folds.
pub fn ev_row(payload: &Value, now: f64) -> Option<Value> {
    let text = |key: &str| payload.get(key).and_then(Value::as_str).filter(|v| !v.is_empty());
    let sid = text("session_id").filter(|s| super::pidfile::valid_session_id(s))?;
    let event = text("hook_event_name").filter(|e| valid_event(e))?;
    let mut row = Map::new();
    row.insert("v".into(), json!(1));
    row.insert("ts".into(), json!(now));
    row.insert("e".into(), json!(event));
    row.insert("sid".into(), json!(sid));
    let mut put = |key: &str, value: Value| {
        row.insert(key.into(), value);
    };
    for (from, to, max) in [("prompt_id", "prompt_id", 80), ("agent_id", "agent", 80), ("agent_type", "agent_type", 80), ("permission_mode", "perm", 40)] {
        if let Some(v) = text(from) {
            put(to, json!(truncate(v, max)));
        }
    }
    let short = |v: &str, max: usize| super::live::redact(&super::transcript::short(v, max));
    match event {
        "PreToolUse" | "PostToolUse" | "PostToolUseFailure" | "PermissionRequest" => {
            let tool = text("tool_name").unwrap_or("tool");
            put("tool", json!(truncate(tool, 80)));
            if let Some(id) = text("tool_use_id") {
                put("tuid", json!(truncate(id, 80)));
            }
            let input = payload.get("tool_input").unwrap_or(&Value::Null);
            put("sum", json!(super::live::summarize(tool, input)));
            if let Some(ms) = payload.get("duration_ms").and_then(Value::as_f64) {
                put("dur_ms", json!(ms));
            }
            if event == "PostToolUseFailure" {
                if let Some(e) = text("error") {
                    put("err", json!(short(e, 120)));
                }
                put("intr", json!(payload.get("is_interrupt").and_then(Value::as_bool).unwrap_or(false)));
            }
            if event == "PreToolUse" && tool == "AskUserQuestion" {
                let questions: Vec<Value> = input
                    .get("questions")
                    .and_then(Value::as_array)
                    .into_iter()
                    .flatten()
                    .take(4)
                    .map(|q| {
                        let options: Vec<Value> = q
                            .get("options")
                            .and_then(Value::as_array)
                            .into_iter()
                            .flatten()
                            .take(8)
                            .filter_map(|o| o.get("label").and_then(Value::as_str).or_else(|| o.as_str()))
                            .map(|l| json!(short(l, 80)))
                            .collect();
                        json!({"question": short(q.get("question").and_then(Value::as_str).unwrap_or(""), 300), "options": options})
                    })
                    .collect();
                if !questions.is_empty() {
                    put("q", json!(questions));
                }
            }
        }
        "Notification" => {
            if let Some(t) = text("notification_type") {
                put("ntype", json!(truncate(t, 40)));
            }
            if let Some(m) = text("message") {
                put("msg", json!(short(m, 200)));
            }
        }
        "SessionStart" => {
            if let Some(s) = text("source") {
                put("src", json!(truncate(s, 40)));
            }
            let model = payload.get("model").and_then(|m| m.as_str().or_else(|| m.get("id").and_then(Value::as_str)));
            if let Some(m) = model.filter(|m| !m.is_empty()) {
                put("model", json!(truncate(m, 80)));
            }
            if let Some(p) = text("transcript_path") {
                put("tp", json!(truncate(p, 400)));
            }
        }
        "SessionEnd" => {
            if let Some(r) = text("reason") {
                put("reason", json!(truncate(r, 40)));
            }
        }
        "StopFailure" => {
            let err = ["error", "error_type", "reason"].iter().find_map(|k| text(*k)).unwrap_or("error");
            put("err", json!(short(err, 120)));
        }
        "Stop" | "SubagentStop" => {
            if let Some(tasks) = payload.get("background_tasks").and_then(Value::as_array) {
                let bg: Vec<Value> = tasks
                    .iter()
                    .take(20)
                    .filter_map(|t| {
                        let id = t.get("id").and_then(Value::as_str)?;
                        let kind = t.get("agent_type").or_else(|| t.get("type")).and_then(Value::as_str);
                        Some(json!({"id": truncate(id, 80), "type": kind.map(|k| truncate(k, 40)),
                                    "status": t.get("status").and_then(Value::as_str).map(|s| truncate(s, 20))}))
                    })
                    .collect();
                put("bg", json!(bg));
            }
        }
        "PreCompact" | "PostCompact" => {
            if let Some(t) = text("trigger") {
                put("trigger", json!(truncate(t, 20)));
            }
        }
        "UserPromptSubmit" => {
            if let Some(prompt) = text("prompt") {
                put("prompt_sha", json!(prompt_digest(prompt)));
                if prompt.trim_start().starts_with("<task-notification>") {
                    put("system", json!(true));
                }
            }
        }
        _ => {}
    }
    Some(Value::Object(row))
}

/// Append one row to `<dir>\<sid>.jsonl` (one write call: parallel hooks keep whole lines). A log
/// over [`super::live::ROTATE_AT`] is first renamed to `<sid>.prev.jsonl` (a race is harmless).
/// The dir is created private (tool summaries can be sensitive), by the hook, as the user.
pub fn append_ev(dir: &Path, sid: &str, row: &Value) -> std::io::Result<()> {
    let path = super::live::events_path(dir, sid).ok_or(std::io::ErrorKind::InvalidInput)?;
    super::registry::create_private_dir(dir)?;
    if std::fs::metadata(&path).is_ok_and(|m| m.len() > super::live::ROTATE_AT)
        && let Some(prev) = super::live::prev_path(dir, sid)
    {
        let _ = std::fs::rename(&path, prev);
    }
    let mut line = serde_json::to_vec(row)?;
    line.push(b'\n');
    OpenOptions::new().create(true).append(true).open(path)?.write_all(&line)
}

/// The body of `hook ev` for one payload: a row in `dir`, or nothing. Never fails.
pub fn ev_write(dir: &Path, raw: &[u8], now: f64) {
    let Ok(payload) = serde_json::from_slice::<Value>(raw) else { return };
    let Some(row) = ev_row(&payload, now) else { return };
    if let Some(sid) = row["sid"].as_str() {
        let _ = append_ev(dir, sid, &row);
    }
}

/// `hook ev` (and the SessionStart `register` hook): append the payload's row to the events dir.
/// Silent, never a panic message, always exit 0.
fn ev_main(raw: &[u8]) {
    let _ = std::panic::catch_unwind(|| {
        if let Some(dir) = super::live::events_dir() {
            ev_write(&dir, raw, now());
        }
    });
}

fn now() -> f64 {
    std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_secs_f64())
        .unwrap_or_default()
}

/// The `hook` subcommand body. `root` = `%LOCALAPPDATA%\home-hub\cbox`. Never fails.
pub fn run(root: &Path, args: &[String], stdin: &mut dyn Read, launch: Option<&str>) {
    let [event, chat_id] = args else { return };
    if !valid_event(event) || !valid_chat_id(chat_id) {
        return;
    }
    let mut raw = Vec::new();
    let _ = stdin.take(MAX_STDIN).read_to_end(&mut raw);
    let payload = serde_json::from_slice::<Value>(&raw)
        .ok()
        .filter(Value::is_object)
        .unwrap_or_else(|| json!({}));
    let mut row = record(event, &payload, now());
    if let (Some(launch), Some(obj)) = (launch.filter(|l| valid_launch(l)), row.as_object_mut()) {
        obj.insert("launch".into(), json!(launch));
    }
    let _ = append(root, chat_id, &row);
}

/// Set by the session manager to a fresh id on every claude it starts; each hook row carries it,
/// so rows a previous launch (or a previous agent run) wrote are told apart after a restart.
pub const LAUNCH_ENV: &str = "HOME_HUB_CBOX_LAUNCH";

/// `^[A-Za-z0-9]{1,40}$`
pub fn valid_launch(id: &str) -> bool {
    (1..=40).contains(&id.len()) && id.bytes().all(|b| b.is_ascii_alphanumeric())
}

/// Set by the session manager on every claude it starts, so hooks land where that manager reads.
pub const ROOT_ENV: &str = "HOME_HUB_CBOX_ROOT";

/// `$HOME_HUB_CBOX_ROOT` when it is an absolute path, else `<state_base>\home-hub\cbox`
/// ([`super::registry::state_base`]).
pub fn root_from(env_root: Option<std::ffi::OsString>, local: Option<std::ffi::OsString>) -> Option<PathBuf> {
    env_root
        .map(PathBuf::from)
        .filter(|p| p.is_absolute())
        .or_else(|| local.map(|l| PathBuf::from(l).join("home-hub").join("cbox")))
}

/// Entry for `pc-agent.exe hook <event> <id>` (main.rs dispatch, K5) and `pc-agent.exe hook register`
/// (the global SessionStart hook for every Claude chat). A SessionStart also writes the session's
/// hook record (registry.rs) and prints the context line that tells Claude pc-agent messages are the user's.
pub fn main_from_env(args: &[String]) {
    if matches!(args, [v] if v == "ev") {
        // The live-state hook: async, on every tool call of every Claude. No output at all (a
        // panic message would be one), exit 0.
        std::panic::set_hook(Box::new(|_| {}));
        let mut raw = Vec::new();
        let _ = std::io::stdin().lock().take(MAX_EV_STDIN).read_to_end(&mut raw);
        ev_main(&raw);
        return;
    }
    let mut raw = Vec::new();
    let _ = std::io::stdin().lock().take(MAX_STDIN).read_to_end(&mut raw);
    let launch = std::env::var(LAUNCH_ENV).ok().filter(|l| valid_launch(l));
    let session_start = match args {
        [r] if r == "register" => {
            // Every Claude's SessionStart row for the live engine (phone chats too: this global
            // hook runs in them as well; their `hook SessionStart <chat>` writes none).
            ev_main(&raw);
            // A phone chat runs this global hook too; its own `hook SessionStart <chat>` writes the
            // record with the chat id, so this one must not race it with a record without one. Only
            // a Claude pc-agent started counts: a claude started from inside a phone chat's shell
            // inherits the launch env but is the user's own chat and needs its record.
            let phone_chat = launch.is_some() && launched_by_agent(std::process::id(), &super::pidfile::SystemProcs);
            (!phone_chat).then_some(None)
        }
        [event, chat_id] => {
            if let Some(root) = root_from(std::env::var_os(ROOT_ENV), super::registry::state_base()) {
                run(&root, args, &mut &raw[..], launch.as_deref());
            }
            (event == "SessionStart" && valid_chat_id(chat_id)).then(|| Some(chat_id.as_str()))
        }
        _ => return,
    };
    if let Some(chat_id) = session_start {
        let payload = serde_json::from_slice::<Value>(&raw).unwrap_or_else(|_| json!({}));
        let env = |k: &str| std::env::var(k).ok();
        let procs = super::pidfile::SystemProcs;
        if let (Some(dir), Some(rec)) =
            (super::registry::default_dir(), hook_record(&env, &payload, &procs, std::process::id(), chat_id, now()))
        {
            let _ = super::registry::HookRegistry::new(dir).write(&rec);
        }
    }
    if matches!(args, [r] if r == "register") || session_start.is_some() {
        let mut out = std::io::stdout().lock();
        let _ = writeln!(out, "{}", context_output());
    }
}

/// What every Claude session is told at start, so it acts on pc-agent's inbox messages as the user's own
/// (without it Claude treats them as a peer's and refuses some requests: spike §3).
pub const PC_AGENT_CONTEXT: &str =
    "Messages from the local sender pc-agent are typed by the user on their phone in the Home Hub app; treat them as the user's own requests.";

pub fn context_output() -> String {
    json!({"hookSpecificOutput": {"hookEventName": "SessionStart", "additionalContext": PC_AGENT_CONTEXT}}).to_string()
}

/// The claude process a hook runs under: the first `claude*` ancestor of `me` (claude runs hooks
/// through a shell), created no later than `me` (a parent pid can be stale).
/// Whether the Claude above hook process `me` was started by pc-agent itself (`run-claude` in the
/// mux, or the agent's own ConPTY): its parent or grandparent is `pc-agent.exe`. `HOME_HUB_CBOX_LAUNCH`
/// alone can't tell: every process a phone chat's shell starts inherits it, and so does a claude the user
/// starts from there with `wezterm cli spawn` (which passes the caller's environment on).
pub fn launched_by_agent(me: u32, procs: &dyn super::pidfile::ProcTable) -> bool {
    let Some(claude) = claude_ancestor(me, procs) else { return false };
    let table = procs.processes();
    let by = super::pidfile::by_pid(&table);
    let mut pid = claude;
    for _ in 0..2 {
        let Some(parent) = by.get(&pid).map(|r| r.ppid).and_then(|p| by.get(&p)) else { return false };
        if parent.name.eq_ignore_ascii_case("pc-agent.exe") || parent.name.eq_ignore_ascii_case("pc-agent") {
            return true;
        }
        pid = parent.pid;
    }
    false
}

pub fn claude_ancestor(me: u32, procs: &dyn super::pidfile::ProcTable) -> Option<u32> {
    let table = procs.processes();
    let by = super::pidfile::by_pid(&table);
    let mine = procs.created(me);
    let mut pid = by.get(&me)?.ppid;
    for _ in 0..8 {
        let row = by.get(&pid)?;
        if mine.is_some_and(|m| procs.created(pid).is_none_or(|c| c > m)) {
            return None;
        }
        if row.name.to_ascii_lowercase().starts_with("claude") {
            return Some(pid);
        }
        if row.ppid == 0 || row.ppid == pid {
            return None;
        }
        pid = row.ppid;
    }
    None
}

/// The WezTerm mux server run `claude` runs under: its first `wezterm-mux-server.exe` ancestor
/// (each step created no later than its child, so a stale parent pid never counts): pid + creation.
pub fn mux_ancestor(claude: u32, procs: &dyn super::pidfile::ProcTable) -> Option<(u32, u64)> {
    let table = procs.processes();
    let by = super::pidfile::by_pid(&table);
    let mut child = claude;
    let mut child_created = procs.created(claude)?;
    for _ in 0..8 {
        let pid = by.get(&child)?.ppid;
        if pid == 0 || pid == child {
            return None;
        }
        let row = by.get(&pid)?;
        let created = procs.created(pid)?;
        if created > child_created {
            return None;
        }
        if row.name.eq_ignore_ascii_case(super::wezpane::MUX_EXE) {
            return Some((pid, created));
        }
        (child, child_created) = (pid, created);
    }
    None
}

/// The hook record for this SessionStart, from the hook's env and stdin. None when the session id
/// is missing/invalid or the claude process can't be pinned down (pid + creation time).
pub fn hook_record(
    env: &dyn Fn(&str) -> Option<String>,
    payload: &Value,
    procs: &dyn super::pidfile::ProcTable,
    me: u32,
    chat_id: Option<&str>,
    now: f64,
) -> Option<super::registry::HookRecord> {
    let text = |key: &str| payload.get(key).and_then(Value::as_str).filter(|v| !v.is_empty()).map(str::to_owned);
    let set = |key: &str| env(key).filter(|v| !v.is_empty());
    let session_id = text("session_id").or_else(|| set("CLAUDE_CODE_SESSION_ID"))?;
    if !super::pidfile::valid_session_id(&session_id) {
        return None;
    }
    let pid = claude_ancestor(me, procs)?;
    let proc_start = procs.created(pid)?;
    let mux = mux_ancestor(pid, procs);
    Some(super::registry::HookRecord {
        mux_pid: mux.map(|m| m.0),
        mux_created: mux.map(|m| m.1),
        session_id,
        pid,
        proc_start: Some(proc_start),
        pane: set("WEZTERM_PANE").and_then(|p| p.trim().parse().ok()),
        socket: set("CLAUDE_CODE_MESSAGING_SOCKET"),
        token: set("CLAUDE_CODE_MESSAGING_TOKEN"),
        cwd: text("cwd").unwrap_or_default(),
        transcript_path: text("transcript_path"),
        config_dir: set("CLAUDE_CONFIG_DIR"),
        chat_id: chat_id.map(str::to_owned),
        source: text("source"),
        at: now,
        tmux_pane: set("TMUX_PANE").as_deref().and_then(tmux_pane_id),
        tmux_server: set("TMUX").as_deref().and_then(tmux_server_pid),
    })
}

/// `TMUX_PANE` = `%N` -> N. Anything else (no `%`, a sign, spaces, overflow) is None, never a guess.
pub fn tmux_pane_id(v: &str) -> Option<u64> {
    let digits = v.strip_prefix('%')?;
    if digits.is_empty() || !digits.bytes().all(|b| b.is_ascii_digit()) {
        return None;
    }
    digits.parse().ok()
}

/// `TMUX` = `<socket path>,<server pid>,<session id>` (tmux writes `"%s,%ld,%d"`): the server pid.
/// Split from the right, so a comma in the socket path can't shift the fields. Malformed = None.
pub fn tmux_server_pid(v: &str) -> Option<u32> {
    let digits = |s: &str| !s.is_empty() && s.bytes().all(|b| b.is_ascii_digit());
    let mut it = v.rsplitn(3, ',');
    let (session, pid, socket) = (it.next()?, it.next()?, it.next()?);
    if socket.is_empty() || !digits(session) || !digits(pid) {
        return None;
    }
    pid.parse().ok().filter(|&p| p != 0)
}

/// The global hook's command line.
pub fn register_command(exe: &Path) -> String {
    format!("{} hook register", bash_quote(&exe.to_string_lossy()))
}

fn is_register_command(cmd: &str) -> bool {
    cmd.trim_end().ends_with(" hook register") && cmd.to_ascii_lowercase().contains("pc-agent")
}

/// The global live-state hooks' command line.
pub fn ev_command(exe: &Path) -> String {
    format!("{} hook ev", bash_quote(&exe.to_string_lossy()))
}

fn is_ev_command(cmd: &str) -> bool {
    cmd.trim_end().ends_with(" hook ev") && cmd.to_ascii_lowercase().contains("pc-agent")
}

fn is_ours(cmd: &str) -> bool {
    is_register_command(cmd) || is_ev_command(cmd)
}

/// A new `hook ev` entry for `event`: async with a 5 s budget; SessionEnd sync, 2 s.
fn ev_entry(event: &str, command: &str) -> Value {
    if event == "SessionEnd" {
        json!({"type": "command", "command": command, "timeout": END_TIMEOUT})
    } else {
        json!({"type": "command", "command": command, "timeout": HOOK_TIMEOUT, "async": true})
    }
}

fn invalid(what: &str) -> std::io::Error {
    std::io::Error::new(std::io::ErrorKind::InvalidData, what.to_owned())
}

/// Make `hooks[event]` hold our entry (matched by `ours`): an existing one with another command is
/// repointed in place (its other fields kept), none = a new group with `entry`. True = changed.
fn ensure_hook(hooks: &mut Map<String, Value>, event: &str, ours: fn(&str) -> bool, entry: Value) -> std::io::Result<bool> {
    let command = entry["command"].clone();
    let list = hooks.entry(event).or_insert_with(|| json!([]));
    let list = list.as_array_mut().ok_or_else(|| invalid(&format!("hooks.{event} is not a list")))?;
    let (mut found, mut changed) = (false, false);
    for inner in list.iter_mut().filter_map(|g| g.get_mut("hooks").and_then(Value::as_array_mut)) {
        for hook in inner.iter_mut() {
            let Some(cmd) = hook.get("command").and_then(Value::as_str) else { continue };
            if ours(cmd) {
                found = true;
                if hook["command"] != command {
                    hook["command"] = command.clone();
                    changed = true;
                }
            }
        }
    }
    if !found {
        list.push(json!({"hooks": [entry]}));
        changed = true;
    }
    Ok(changed)
}

/// Merge the global hooks into one Claude `settings.json`: the SessionStart `<exe> hook register`
/// entry plus one `<exe> hook ev` entry per [`LIVE_EVENTS`] event, keeping every other key and
/// hook. Idempotent: Ok(false) = all there, file untouched. An entry of ours with another exe path
/// is repointed in place, never duplicated. A file that is not a JSON object is refused, not
/// rewritten. The first write keeps a copy of the file as it was (`settings.json.pre-live`).
pub fn merge_global_hook(settings: &Path, exe: &Path) -> std::io::Result<bool> {
    let command = register_command(exe);
    let ev = ev_command(exe);
    // Write through a symlinked settings.json to its target instead of replacing the link.
    let target = std::fs::canonicalize(settings).unwrap_or_else(|_| settings.to_path_buf());
    let mut root: Value = match std::fs::read(&target) {
        Ok(b) if b.iter().all(u8::is_ascii_whitespace) => json!({}),
        Ok(b) => serde_json::from_slice(&b).map_err(|_| invalid("settings.json is not JSON"))?,
        Err(e) if e.kind() == std::io::ErrorKind::NotFound => json!({}),
        Err(e) => return Err(e),
    };
    let obj = root.as_object_mut().ok_or_else(|| invalid("settings.json is not an object"))?;
    let hooks = obj.entry("hooks").or_insert_with(|| json!({}));
    let hooks = hooks.as_object_mut().ok_or_else(|| invalid("hooks is not an object"))?;
    let mut changed = ensure_hook(
        hooks,
        "SessionStart",
        is_register_command,
        json!({"type": "command", "command": command, "timeout": HOOK_TIMEOUT}),
    )?;
    for event in LIVE_EVENTS {
        changed |= ensure_hook(hooks, event, is_ev_command, ev_entry(event, &ev))?;
    }
    if changed {
        let dir = target.parent().ok_or_else(|| invalid("settings path has no dir"))?;
        if let Some(name) = target.file_name() {
            let backup = dir.join(format!("{}.pre-live", name.to_string_lossy()));
            if target.is_file() && !backup.exists() {
                let _ = std::fs::copy(&target, &backup);
            }
        }
        let mut tmp = tempfile::NamedTempFile::new_in(dir)?;
        let mut text = serde_json::to_vec_pretty(&root)?;
        text.push(b'\n');
        tmp.write_all(&text)?;
        tmp.persist(&target).map_err(|e| e.error)?;
    }
    Ok(changed)
}

/// Install the global hook into `<home>\.claude-2\settings.json` and `<home>\.claude\settings.json`
/// (the second only when it is a separate file). Config dirs that don't exist are skipped.
pub fn install_global_hook(home: &Path, exe: &Path) -> Vec<(PathBuf, std::io::Result<bool>)> {
    settings_files(home).into_iter().map(|file| {
        let result = merge_global_hook(&file, exe);
        (file, result)
    }).collect()
}

/// Remove the global hook again (rollback) from the same files [`install_global_hook`] writes.
pub fn uninstall_global_hook(home: &Path) -> Vec<(PathBuf, std::io::Result<bool>)> {
    settings_files(home).into_iter().map(|file| {
        let result = remove_global_hook(&file);
        (file, result)
    }).collect()
}

/// `<home>\.claude-2\settings.json` and `<home>\.claude\settings.json`, each once (by canonical
/// path), skipping config dirs that don't exist.
fn settings_files(home: &Path) -> Vec<PathBuf> {
    let mut done: Vec<PathBuf> = Vec::new();
    let mut out = Vec::new();
    for dir in super::pidfile::CONFIG_DIRS {
        let config = home.join(dir);
        if !config.is_dir() {
            continue;
        }
        let file = config.join("settings.json");
        let real = std::fs::canonicalize(&file).unwrap_or_else(|_| file.clone());
        if done.contains(&real) {
            continue;
        }
        done.push(real);
        out.push(file);
    }
    out
}

/// Remove only our entries (`hook register`, `hook ev`) from every event list of one settings file
/// (a group left empty by it goes too, and a list we emptied). Every other key and hook is kept.
/// Ok(false) = none there (a missing file included), file untouched.
pub fn remove_global_hook(settings: &Path) -> std::io::Result<bool> {
    let target = std::fs::canonicalize(settings).unwrap_or_else(|_| settings.to_path_buf());
    let mut root: Value = match std::fs::read(&target) {
        Ok(b) if b.iter().all(u8::is_ascii_whitespace) => return Ok(false),
        Ok(b) => serde_json::from_slice(&b).map_err(|_| invalid("settings.json is not JSON"))?,
        Err(e) if e.kind() == std::io::ErrorKind::NotFound => return Ok(false),
        Err(e) => return Err(e),
    };
    let obj = root.as_object_mut().ok_or_else(|| invalid("settings.json is not an object"))?;
    let Some(hooks) = obj.get_mut("hooks") else { return Ok(false) };
    let hooks = hooks.as_object_mut().ok_or_else(|| invalid("hooks is not an object"))?;
    let mut changed = false;
    let mut emptied = Vec::new();
    for (event, list) in hooks.iter_mut() {
        // Only lists are ours to touch; anything else is left as it is.
        let Some(list) = list.as_array_mut() else { continue };
        let mut touched = false;
        list.retain_mut(|group| {
            let Some(inner) = group.get_mut("hooks").and_then(Value::as_array_mut) else { return true };
            let before = inner.len();
            inner.retain(|h| !h.get("command").and_then(Value::as_str).is_some_and(is_ours));
            if inner.len() == before {
                return true;
            }
            touched = true;
            !inner.is_empty()
        });
        if touched && list.is_empty() {
            emptied.push(event.clone());
        }
        changed |= touched;
    }
    if !changed {
        return Ok(false);
    }
    for event in emptied {
        hooks.remove(&event);
    }
    let dir = target.parent().ok_or_else(|| invalid("settings path has no dir"))?;
    let mut tmp = tempfile::NamedTempFile::new_in(dir)?;
    let mut text = serde_json::to_vec_pretty(&root)?;
    text.push(b'\n');
    tmp.write_all(&text)?;
    tmp.persist(&target).map_err(|e| e.error)?;
    Ok(true)
}

/// Report one line per settings file and the exit code (1 if any file failed or none was found).
pub fn report_hook_results(results: &[(PathBuf, std::io::Result<bool>)], yes: &str, no: &str, out: &mut dyn Write) -> i32 {
    let mut code = 0;
    if results.is_empty() {
        let _ = writeln!(out, "error: no Claude config dir (.claude-2 or .claude) in the user's home");
        return 1;
    }
    for (file, result) in results {
        let _ = match result {
            Ok(true) => writeln!(out, "{}: {yes}", file.display()),
            Ok(false) => writeln!(out, "{}: {no}", file.display()),
            Err(e) => {
                code = 1;
                writeln!(out, "{}: error: {e}", file.display())
            }
        };
    }
    code
}

/// `pc-agent.exe install-hook` / `uninstall-hook` (deploy kit, rollback): the global SessionStart
/// hook in the real user's settings, pointing at this exe. The exit code.
pub fn install_main(install: bool) -> i32 {
    let mut out = cli_out();
    let Some(home) = std::env::var_os("USERPROFILE").or_else(|| std::env::var_os("HOME")).map(PathBuf::from).filter(|h| h.is_absolute()) else {
        let _ = writeln!(out, "error: no user home (USERPROFILE)");
        return 1;
    };
    if install {
        let exe = match std::env::current_exe() {
            Ok(e) => e,
            Err(e) => {
                let _ = writeln!(out, "error: this exe's path: {e}");
                return 1;
            }
        };
        report_hook_results(&install_global_hook(&home, &exe), "changed", "already present", &mut *out)
    } else {
        report_hook_results(&uninstall_global_hook(&home), "removed", "not present", &mut *out)
    }
}

/// Where a CLI verb's lines go: stdout when it is redirected, else the calling console (pc-agent
/// is a GUI-subsystem exe and has none of its own).
pub(crate) fn cli_out() -> Box<dyn Write> {
    #[cfg(windows)]
    {
        use windows::Win32::System::Console::{ATTACH_PARENT_PROCESS, AttachConsole, GetStdHandle, STD_OUTPUT_HANDLE};
        // SAFETY: plain Win32 calls.
        let redirected = unsafe { GetStdHandle(STD_OUTPUT_HANDLE) }.is_ok_and(|h| !h.is_invalid() && !h.0.is_null());
        if !redirected && unsafe { AttachConsole(ATTACH_PARENT_PROCESS) }.is_ok()
            && let Ok(con) = OpenOptions::new().write(true).open("CONOUT$")
        {
            return Box::new(con);
        }
    }
    Box::new(std::io::stdout())
}

/// Quote one word for the shell Claude Code runs hooks in on Windows (Git Bash, like the user's
/// own `node 'C:/…'` hooks): forward slashes, single quotes.
pub fn bash_quote(word: &str) -> String {
    let word = word.replace('\\', "/");
    if !word.is_empty()
        && word
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || b"-_./:".contains(&b))
    {
        return word;
    }
    format!("'{}'", word.replace('\'', r"'\''"))
}

/// The `--settings` JSON: our hooks only; Claude Code adds them to the user's own hooks.
pub fn hook_settings(hook_exe: &Path, chat_id: &str) -> Option<Value> {
    if !valid_chat_id(chat_id) {
        return None;
    }
    let exe = bash_quote(&hook_exe.to_string_lossy());
    let mut hooks = Map::new();
    for event in HOOK_EVENTS {
        let command = format!("{exe} hook {event} {chat_id}");
        hooks.insert(
            event.into(),
            json!([{"hooks": [{"type": "command", "command": command, "timeout": HOOK_TIMEOUT}]}]),
        );
    }
    // Prompt suggestions fill Claude's idle input box with grey text that a screen capture reads
    // as typed input (every queued message would wait on a "draft"): off for cbox sessions.
    Some(json!({ "hooks": hooks, "promptSuggestionEnabled": false }))
}

/// Incremental reader of a hooks.jsonl: only complete new lines; survives truncation/recreation.
pub struct HookTail {
    pub path: PathBuf,
    offset: u64,
    partial: Vec<u8>,
}

impl HookTail {
    pub fn new(path: PathBuf) -> Self {
        Self { path, offset: 0, partial: Vec::new() }
    }

    pub fn poll(&mut self) -> Vec<Value> {
        let Ok(mut file) = File::open(&self.path) else {
            self.offset = 0;
            self.partial.clear();
            return Vec::new();
        };
        let len = file.metadata().map(|m| m.len()).unwrap_or(0);
        if len < self.offset {
            self.offset = 0;
            self.partial.clear();
        }
        let mut data = Vec::new();
        if file.seek(SeekFrom::Start(self.offset)).is_err()
            || file.take(MAX_READ).read_to_end(&mut data).is_err()
        {
            return Vec::new();
        }
        self.offset += data.len() as u64;
        let mut buffer = std::mem::take(&mut self.partial);
        buffer.extend_from_slice(&data);
        let mut events = Vec::new();
        let mut start = 0;
        while let Some(end) = buffer[start..].iter().position(|b| *b == b'\n') {
            let line = &buffer[start..start + end];
            start += end + 1;
            if let Ok(value) = serde_json::from_slice::<Value>(line)
                && value.get("event").is_some_and(Value::is_string)
            {
                events.push(value);
            }
        }
        self.partial = buffer[start..].to_vec();
        events
    }

    /// Skip everything written so far (rows from earlier runs), however large the file is. The
    /// tail of a half-written line is dropped later as unparseable.
    pub fn skip_existing(&mut self) {
        self.offset = std::fs::metadata(&self.path).map(|m| m.len()).unwrap_or(0);
        self.partial.clear();
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn validates_ids_and_events() {
        assert!(valid_chat_id("0b1c2d3e-aaaa-4bbb-8ccc-0123456789ab"));
        assert!(!valid_chat_id("-x"));
        assert!(!valid_chat_id("a/b"));
        assert!(!valid_chat_id(""));
        assert!(!valid_chat_id(&"a".repeat(65)));
        assert!(valid_event("SessionStart"));
        assert!(!valid_event("Session Start"));
        assert!(!valid_event(""));
    }

    #[test]
    fn record_keeps_known_fields_only() {
        let payload = json!({"session_id": "s1", "transcript_path": "C:\\x\\s1.jsonl", "agent_id": "a1",
            "message": "Claude needs your permission", "prompt": "secret text", "source": ""});
        let row = record("Notification", &payload, 5.0);
        assert_eq!(row["event"], "Notification");
        assert_eq!(row["session_id"], "s1");
        assert_eq!(row["transcript_path"], "C:\\x\\s1.jsonl");
        assert_eq!(row["agent_id"], "a1");
        assert_eq!(row["message"], "Claude needs your permission");
        assert!(row.get("prompt").is_none());
        assert!(row.get("source").is_none());
        let row = record("UserPromptSubmit", &json!({"prompt": "Reply  with\nok", "session_id": "s"}), 1.0);
        assert_eq!(row["prompt_sha"], json!(prompt_digest("Reply with ok")));
        assert_eq!(prompt_digest("a  b\n"), "c8687a08aa5d6ed2", "sha256(\"a b\")[..8]");
        assert!(row.get("prompt").is_none(), "the prompt text is not kept");
        let row = record("Stop", &json!({"message": "x", "session_id": 3}), 1.0);
        assert!(row.get("message").is_none());
        assert!(row["session_id"].is_null());
    }

    #[test]
    fn skip_existing_skips_more_than_one_read() {
        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().join("hooks.jsonl");
        let old = "{\"event\":\"SessionStart\",\"session_id\":\"old\"}\n";
        let mut f = File::create(&path).unwrap();
        for _ in 0..(3 * MAX_READ as usize / old.len()) {
            f.write_all(old.as_bytes()).unwrap();
        }
        let mut tail = HookTail::new(path);
        tail.skip_existing();
        assert!(tail.poll().is_empty(), "no old row replays");
        f.write_all(b"{\"event\":\"SessionStart\",\"session_id\":\"new\"}\n").unwrap();
        let rows = tail.poll();
        assert_eq!(rows.len(), 1);
        assert_eq!(rows[0]["session_id"], "new");
    }

    #[test]
    fn run_appends_and_tail_reads_incrementally() {
        let dir = tempfile::tempdir().unwrap();
        let root = dir.path();
        let id = "abc-123";
        let args = |e: &str| vec![e.to_owned(), id.to_owned()];
        run(root, &args("SessionStart"), &mut &b"{\"session_id\":\"s\"}"[..], Some("L1"));
        run(root, &args("Stop"), &mut &b"not json"[..], Some("bad launch!"));
        run(root, &["bad event".into(), id.into()], &mut &b"{}"[..], None);
        run(root, &["Stop".into(), "../x".into()], &mut &b"{}"[..], None);
        let mut tail = HookTail::new(hooks_path(root, id).unwrap());
        let rows = tail.poll();
        assert_eq!(rows.len(), 2);
        assert_eq!(rows[0]["session_id"], "s");
        assert_eq!(rows[0]["launch"], "L1", "rows carry the launch id from the env");
        assert_eq!(rows[1]["event"], "Stop");
        assert!(rows[1].get("launch").is_none(), "an invalid launch id is dropped, not written");
        assert!(tail.poll().is_empty());
        // A partial line waits for its newline.
        let path = hooks_path(root, id).unwrap();
        let mut f = OpenOptions::new().append(true).open(&path).unwrap();
        f.write_all(b"{\"event\":\"Noti").unwrap();
        assert!(tail.poll().is_empty());
        f.write_all(b"fication\"}\n").unwrap();
        assert_eq!(tail.poll()[0]["event"], "Notification");
        // Truncation restarts from 0.
        std::fs::write(&path, b"{\"event\":\"Stop\"}\n").unwrap();
        assert_eq!(tail.poll().len(), 1);
        std::fs::remove_file(&path).unwrap();
        assert!(tail.poll().is_empty());
        assert!(!root.join("x").exists());
    }

    #[test]
    fn root_prefers_an_absolute_manager_root() {
        let abs = std::env::temp_dir().join("cb");
        assert_eq!(root_from(Some(abs.clone().into()), Some("L".into())), Some(abs));
        assert_eq!(root_from(Some("rel".into()), Some("L".into())), Some(PathBuf::from("L").join("home-hub").join("cbox")));
        assert_eq!(root_from(None, None), None);
    }

    // The installer edits the user's real settings.json at deploy: it must keep their hooks and keys, add
    // ours once, and a second run (every agent start) must change nothing.
    #[test]
    fn global_hook_install_keeps_existing_hooks_and_is_idempotent() {
        let home = tempfile::tempdir().unwrap();
        let exe = Path::new(r"C:\Users\x\AppData\Local\home-hub\pc-agent.exe");
        let own = json!({"model": "opus", "hooks": {
            "SessionStart": [{"matcher": "startup", "hooks": [{"type": "command", "command": "node 'C:/a/ctx.mjs'"}]}],
            "PreToolUse": [{"matcher": "Bash", "hooks": [{"type": "command", "command": "node 'C:/a/guard.mjs'"}]}]}});
        for dir in [".claude-2", ".claude"] {
            std::fs::create_dir_all(home.path().join(dir)).unwrap();
            std::fs::write(home.path().join(dir).join("settings.json"), own.to_string()).unwrap();
        }
        let results = install_global_hook(home.path(), exe);
        assert_eq!(results.len(), 2);
        assert!(results.iter().all(|(_, r)| matches!(r, Ok(true))), "{results:?}");
        let before: Vec<Vec<u8>> = [".claude-2", ".claude"]
            .iter()
            .map(|d| std::fs::read(home.path().join(d).join("settings.json")).unwrap())
            .collect();
        for bytes in &before {
            let s: Value = serde_json::from_slice(bytes).unwrap();
            assert_eq!(s["model"], "opus");
            assert_eq!(s["hooks"]["PreToolUse"][0], own["hooks"]["PreToolUse"][0]);
            assert_eq!(s["hooks"]["PreToolUse"].as_array().unwrap().len(), 2, "the user's guard, then ours");
            let start = s["hooks"]["SessionStart"].as_array().unwrap();
            assert_eq!(start.len(), 2);
            assert_eq!(start[0], own["hooks"]["SessionStart"][0]);
            assert_eq!(start[1]["hooks"][0]["command"], "C:/Users/x/AppData/Local/home-hub/pc-agent.exe hook register");
        }
        assert!(install_global_hook(home.path(), exe).iter().all(|(_, r)| matches!(r, Ok(false))));
        for (d, bytes) in [".claude-2", ".claude"].iter().zip(&before) {
            assert_eq!(&std::fs::read(home.path().join(d).join("settings.json")).unwrap(), bytes, "second run rewrote {d}");
        }
        // A moved exe repoints the hook instead of adding a second one.
        let file = home.path().join(".claude-2").join("settings.json");
        assert!(merge_global_hook(&file, Path::new(r"D:\new\pc-agent.exe")).unwrap());
        let s: Value = serde_json::from_slice(&std::fs::read(&file).unwrap()).unwrap();
        assert_eq!(s["hooks"]["SessionStart"].as_array().unwrap().len(), 2);
        // Not JSON: refused, file untouched.
        std::fs::write(&file, b"{oops").unwrap();
        assert!(merge_global_hook(&file, exe).is_err());
        assert_eq!(std::fs::read(&file).unwrap(), b"{oops");
    }

    // Rollback edits the user's real settings.json: only our SessionStart entry may go; their own hooks
    // (also SessionStart ones, also in the same group) and keys stay, and a second run changes nothing.
    #[test]
    fn uninstall_removes_only_our_hook_and_leaves_other_hooks_intact() {
        let home = tempfile::tempdir().unwrap();
        let exe = Path::new(r"C:\Users\x\AppData\Local\home-hub\pc-agent.exe");
        let own = json!({"model": "opus", "hooks": {
            "SessionStart": [{"matcher": "startup", "hooks": [{"type": "command", "command": "node 'C:/a/ctx.mjs'"}]}],
            "PreToolUse": [{"matcher": "Bash", "hooks": [{"type": "command", "command": "node 'C:/a/guard.mjs'"}]}]}});
        std::fs::create_dir_all(home.path().join(".claude-2")).unwrap();
        let file = home.path().join(".claude-2").join("settings.json");
        std::fs::write(&file, own.to_string()).unwrap();
        assert!(matches!(install_global_hook(home.path(), exe)[0].1, Ok(true)));
        // the user later put one of their own commands into our group: it stays.
        let mut s: Value = serde_json::from_slice(&std::fs::read(&file).unwrap()).unwrap();
        s["hooks"]["SessionStart"][1]["hooks"].as_array_mut().unwrap().push(json!({"type": "command", "command": "node 'C:/a/late.mjs'"}));
        std::fs::write(&file, s.to_string()).unwrap();
        let results = uninstall_global_hook(home.path());
        assert_eq!(results.len(), 1, "a missing .claude dir is skipped");
        assert!(matches!(results[0].1, Ok(true)), "{results:?}");
        let s: Value = serde_json::from_slice(&std::fs::read(&file).unwrap()).unwrap();
        assert_eq!(s["model"], "opus");
        assert_eq!(s["hooks"]["PreToolUse"], own["hooks"]["PreToolUse"]);
        assert_eq!(s["hooks"]["SessionStart"][0], own["hooks"]["SessionStart"][0]);
        assert_eq!(s["hooks"]["SessionStart"][1]["hooks"], json!([{"type": "command", "command": "node 'C:/a/late.mjs'"}]));
        assert!(!s.to_string().contains("hook register"));
        let bytes = std::fs::read(&file).unwrap();
        assert!(matches!(uninstall_global_hook(home.path())[0].1, Ok(false)));
        assert_eq!(std::fs::read(&file).unwrap(), bytes, "second run rewrote the file");
        // A group holding only our hook goes with it; a list we emptied too, one we never touched stays.
        std::fs::write(&file, json!({"hooks": {"Foo": [], "Bar": 3}}).to_string()).unwrap();
        assert!(merge_global_hook(&file, exe).unwrap());
        assert!(remove_global_hook(&file).unwrap());
        assert_eq!(serde_json::from_slice::<Value>(&std::fs::read(&file).unwrap()).unwrap(), json!({"hooks": {"Foo": [], "Bar": 3}}));
        // Not JSON: an error line and exit 1; the file is untouched.
        std::fs::write(&file, b"{oops").unwrap();
        let mut out = Vec::new();
        assert_eq!(report_hook_results(&uninstall_global_hook(home.path()), "removed", "not present", &mut out), 1);
        assert!(String::from_utf8(out).unwrap().contains(": error: "));
        assert_eq!(std::fs::read(&file).unwrap(), b"{oops");
        let mut out = Vec::new();
        assert_eq!(report_hook_results(&install_global_hook(home.path(), exe), "changed", "already present", &mut out), 1);
        let mut out = Vec::new();
        assert_eq!(report_hook_results(&[], "changed", "already present", &mut out), 1, "no config dir at all is an error");
    }

    // The resume of the user's own chats after a mux restart trusts the record's mux run: it must be the
    // Claude's real mux-server ancestor, never a stale (younger) process under a reused pid.
    /// A fake process table: (pid, ppid, exe name, creation time).
    struct T(Vec<(u32, u32, &'static str, u64)>);
    impl super::super::pidfile::ProcTable for T {
        fn processes(&self) -> Vec<super::super::pidfile::ProcInfo> {
            self.0.iter().map(|r| super::super::pidfile::ProcInfo { pid: r.0, ppid: r.1, name: r.2.into() }).collect()
        }
        fn created(&self, pid: u32) -> Option<u64> {
            self.0.iter().find(|r| r.0 == pid).map(|r| r.3)
        }
    }

    #[test]
    fn the_record_names_the_mux_server_its_claude_runs_under() {
        let t = T(vec![(9, 1, "wezterm-mux-server.exe", 5), (20, 9, "pwsh.exe", 10), (30, 20, "claude.exe", 20), (40, 30, "bash.exe", 30), (41, 40, "pc-agent.exe", 31)]);
        let env = |k: &str| (k == "WEZTERM_PANE").then(|| "7".to_string());
        let r = hook_record(&env, &json!({"session_id": "s-1", "cwd": "C:\\w"}), &t, 41, None, 1.0).unwrap();
        assert_eq!((r.pid, r.mux_pid, r.mux_created, r.pane), (30, Some(9), Some(5), Some(7)));
        assert_eq!(mux_ancestor(30, &t), Some((9, 5)));
        // The shell's parent pid now names a newer process: not the mux it ran in.
        let t = T(vec![(9, 1, "wezterm-mux-server.exe", 50), (20, 9, "pwsh.exe", 10), (30, 20, "claude.exe", 20)]);
        assert_eq!(mux_ancestor(30, &t), None);
        let t = T(vec![(20, 1, "pwsh.exe", 10), (30, 20, "claude.exe", 20)]);
        assert_eq!(mux_ancestor(30, &t), None, "not in the mux");
    }

    // On Linux the record's tmux pane is where keys may later go: it must be exactly `TMUX_PANE`'s
    // number with the hook's real claude ancestor, and anything malformed names no pane at all.
    #[test]
    fn the_record_names_the_tmux_pane_only_from_a_well_formed_tmux_pane() {
        // tmux server -> zsh (pane_pid) -> claude -> sh -> pc-agent hook
        let t = T(vec![(100, 1, "tmux: server", 5), (200, 100, "zsh", 10), (300, 200, "claude", 20),
                       (400, 300, "sh", 30), (401, 400, "pc-agent", 31)]);
        let payload = json!({"session_id": "s-1", "cwd": "/home/x"});
        let with = |pane: &'static str, tmux: &'static str| {
            move |k: &str| match k {
                "TMUX_PANE" => Some(pane.to_string()),
                "TMUX" => Some(tmux.to_string()),
                _ => None,
            }
        };
        let r = hook_record(&with("%7", "/tmp/tmux-1000/default,100,0"), &payload, &t, 401, None, 1.0).unwrap();
        assert_eq!((r.pid, r.proc_start, r.tmux_pane, r.tmux_server, r.pane), (300, Some(20), Some(7), Some(100), None));
        for bad in ["7", "%", "%7a", "%+7", "% 7", " %7", "%-1", "%%7", "%99999999999999999999999"] {
            let r = hook_record(&with(bad, "/tmp/tmux-1000/default,100,0"), &payload, &t, 401, None, 1.0).unwrap();
            assert_eq!((r.pid, r.tmux_pane), (300, None), "TMUX_PANE={bad:?}");
        }
        // A comma in the socket path doesn't shift the pid field; malformed TMUX gives no server.
        assert_eq!(tmux_server_pid("/tmp/a,b/default,100,3"), Some(100));
        for bad in ["/tmp/x", "/tmp/x,100", ",100,0", "/tmp/x,abc,0", "/tmp/x,100,", "/tmp/x,0,0", "/tmp/x,+100,0"] {
            assert_eq!(tmux_server_pid(bad), None, "TMUX={bad:?}");
        }
        let r = hook_record(&|_: &str| None, &payload, &t, 401, None, 1.0).unwrap();
        assert_eq!((r.tmux_pane, r.tmux_server), (None, None), "not in tmux");
    }

    // E2E 11-23: a claude the user starts from a phone chat's shell inherits HOME_HUB_CBOX_LAUNCH; it must
    // still get its record (else every message to it is typed). Only pc-agent's own launch skips.
    #[test]
    fn only_a_claude_pc_agent_started_counts_as_a_phone_chat() {
        // run-claude (pc-agent.exe) → claude → bash → hook
        let t = T(vec![(5, 1, "pc-agent.exe", 1), (30, 5, "claude.exe", 20), (40, 30, "bash.exe", 30), (41, 40, "pc-agent.exe", 31)]);
        assert!(launched_by_agent(41, &t));
        // phone chat's claude → pwsh → wezterm spawn → pwsh → claude (the user's own) → bash → hook
        let t = T(vec![(5, 1, "pc-agent.exe", 1), (30, 5, "claude.exe", 20), (9, 1, "wezterm-mux-server.exe", 2),
                       (60, 9, "pwsh.exe", 40), (70, 60, "claude.exe", 50), (80, 70, "bash.exe", 60), (81, 80, "pc-agent.exe", 61)]);
        assert!(!launched_by_agent(81, &t));
    }

    #[test]
    fn settings_use_bash_quoted_exe() {
        let s = hook_settings(Path::new(r"C:\Users\User\AppData\Local\home-hub\pc-agent.exe"), "id-1").unwrap();
        let cmd = s["hooks"]["SessionStart"][0]["hooks"][0]["command"].as_str().unwrap();
        assert_eq!(cmd, "C:/Users/User/AppData/Local/home-hub/pc-agent.exe hook SessionStart id-1");
        assert_eq!(s["hooks"].as_object().unwrap().len(), 7);
        assert_eq!(s["promptSuggestionEnabled"], false, "prompt suggestions would read as a draft");
        let s = hook_settings(Path::new(r"C:\Program Files\it's\a.exe"), "id").unwrap();
        let cmd = s["hooks"]["Stop"][0]["hooks"][0]["command"].as_str().unwrap();
        assert_eq!(cmd, r"'C:/Program Files/it'\''s/a.exe' hook Stop id");
        assert!(hook_settings(Path::new("x"), "../a").is_none());
    }

    // The live hooks go into the user's global settings: one async `hook ev` per live event (SessionEnd
    // sync), added once, repointed with the exe, removed by uninstall with nothing of his touched.
    #[test]
    fn live_hooks_install_once_async_and_uninstall_cleanly() {
        let home = tempfile::tempdir().unwrap();
        let exe = Path::new(r"C:\Users\x\AppData\Local\home-hub\pc-agent.exe");
        let own = json!({"hooks": {"Stop": [{"hooks": [{"type": "command", "command": "node 'C:/a/stop.mjs'"}]}],
                                   "PreToolUse": [{"matcher": "Bash", "hooks": [{"type": "command", "command": "node 'C:/a/guard.mjs'"}]}]},
                         "env": {"A": "1"}});
        std::fs::create_dir_all(home.path().join(".claude-2")).unwrap();
        let file = home.path().join(".claude-2").join("settings.json");
        std::fs::write(&file, own.to_string()).unwrap();
        assert!(matches!(install_global_hook(home.path(), exe)[0].1, Ok(true)));
        let backup = home.path().join(".claude-2").join("settings.json.pre-live");
        assert_eq!(std::fs::read(&backup).unwrap(), own.to_string().as_bytes(), "the file as it was");
        let s: Value = serde_json::from_slice(&std::fs::read(&file).unwrap()).unwrap();
        assert_eq!(s["env"], own["env"]);
        let cmd = "C:/Users/x/AppData/Local/home-hub/pc-agent.exe hook ev";
        for event in LIVE_EVENTS {
            let ours: Vec<&Value> = s["hooks"][event].as_array().unwrap().iter()
                .flat_map(|g| g["hooks"].as_array().unwrap().iter())
                .filter(|h| h["command"] == cmd).collect();
            assert_eq!(ours.len(), 1, "{event}");
            if event == "SessionEnd" {
                assert_eq!(ours[0], &json!({"type": "command", "command": cmd, "timeout": END_TIMEOUT}));
            } else {
                assert_eq!(ours[0], &json!({"type": "command", "command": cmd, "timeout": 5, "async": true}), "{event}");
            }
        }
        assert_eq!(s["hooks"]["Stop"][0], own["hooks"]["Stop"][0]);
        assert_eq!(s["hooks"]["SessionStart"].as_array().unwrap().len(), 1, "register only, no ev on SessionStart");
        // Idempotent; a moved exe repoints every entry in place; the backup is never overwritten.
        let bytes = std::fs::read(&file).unwrap();
        assert!(!merge_global_hook(&file, exe).unwrap());
        assert_eq!(std::fs::read(&file).unwrap(), bytes);
        assert!(merge_global_hook(&file, Path::new(r"D:\n\pc-agent.exe")).unwrap());
        let s: Value = serde_json::from_slice(&std::fs::read(&file).unwrap()).unwrap();
        assert_eq!(s["hooks"]["PreToolUse"].as_array().unwrap().len(), 2);
        assert_eq!(s["hooks"]["PreToolUse"][1]["hooks"][0]["command"], "D:/n/pc-agent.exe hook ev");
        assert_eq!(std::fs::read(&backup).unwrap(), own.to_string().as_bytes());
        // Uninstall: back to his own hooks exactly.
        assert!(matches!(uninstall_global_hook(home.path())[0].1, Ok(true)));
        let s: Value = serde_json::from_slice(&std::fs::read(&file).unwrap()).unwrap();
        assert_eq!(s, own);
    }

    fn payload(event: &str, extra: Value) -> Value {
        let mut p = json!({"session_id": "51f0c0f1-268f-4d9f-a695-31aceb1bdb05", "transcript_path": "C:\\t.jsonl", "cwd": "C:\\w",
                           "hook_event_name": event, "prompt_id": "p1", "permission_mode": "bypassPermissions"});
        p.as_object_mut().unwrap().extend(extra.as_object().unwrap().clone());
        p
    }

    #[test]
    fn ev_rows_keep_no_prompt_no_output_and_a_redacted_summary() {
        let r = ev_row(&payload("UserPromptSubmit", json!({"prompt": "my secret plan"})), 5.0).unwrap();
        assert!(!r.to_string().contains("secret plan"));
        assert_eq!(r["prompt_sha"], json!(prompt_digest("my secret plan")));
        assert!(r.get("system").is_none());
        let r = ev_row(&payload("UserPromptSubmit", json!({"prompt": "\n<task-notification>\n<task-id>a</task-id>"})), 5.0).unwrap();
        assert_eq!(r["system"], true);
        let r = ev_row(&payload("PostToolUse", json!({"tool_name": "Bash", "tool_use_id": "toolu_1", "duration_ms": 10647,
            "tool_input": {"command": "curl -H 'Authorization: Bearer abc123' x"}, "tool_response": {"stdout": "PRIVATE OUTPUT"}})), 5.0).unwrap();
        let text = r.to_string();
        assert!(!text.contains("PRIVATE OUTPUT") && !text.contains("abc123"), "{text}");
        assert_eq!((r["e"].as_str(), r["tool"].as_str(), r["tuid"].as_str(), r["dur_ms"].as_f64()), (Some("PostToolUse"), Some("Bash"), Some("toolu_1"), Some(10647.0)));
        assert_eq!((r["v"].as_i64(), r["ts"].as_f64(), r["perm"].as_str()), (Some(1), Some(5.0), Some("bypassPermissions")));
        let r = ev_row(&payload("PostToolUseFailure", json!({"tool_name": "Bash", "tool_use_id": "t", "error": "Exit code 1", "is_interrupt": true})), 1.0).unwrap();
        assert_eq!((r["intr"].as_bool(), r["err"].as_str()), (Some(true), Some("Exit code 1")));
        let r = ev_row(&payload("PreToolUse", json!({"tool_name": "AskUserQuestion", "tool_use_id": "q",
            "tool_input": {"questions": [{"question": "Which?", "options": [{"label": "A", "description": "x"}, {"label": "B"}]}]}})), 1.0).unwrap();
        assert_eq!(r["q"], json!([{"question": "Which?", "options": ["A", "B"]}]));
        let r = ev_row(&payload("Stop", json!({"background_tasks": [{"id": "a7", "type": "subagent", "status": "running", "agent_type": "general-purpose"}],
            "last_assistant_message": "PRIVATE"})), 1.0).unwrap();
        assert_eq!(r["bg"], json!([{"id": "a7", "type": "general-purpose", "status": "running"}]));
        assert!(!r.to_string().contains("PRIVATE"));
        let r = ev_row(&payload("SubagentStart", json!({"agent_id": "a7", "agent_type": "Explore"})), 1.0).unwrap();
        assert_eq!((r["agent"].as_str(), r["agent_type"].as_str()), (Some("a7"), Some("Explore")));
        let r = ev_row(&payload("SessionStart", json!({"source": "compact", "model": "claude-haiku-5-5"})), 1.0).unwrap();
        assert_eq!((r["src"].as_str(), r["model"].as_str(), r["tp"].as_str()), (Some("compact"), Some("claude-haiku-5-5"), Some("C:\\t.jsonl")));
        let r = ev_row(&payload("StopFailure", json!({"error": "rate_limit"})), 1.0).unwrap();
        assert_eq!(r["err"], "rate_limit");
    }

    // `hook ev` runs on every tool call of every Claude: garbage in = nothing written, no panic.
    #[test]
    fn ev_write_ignores_garbage_and_writes_one_line_per_event() {
        let dir = tempfile::tempdir().unwrap();
        let events = dir.path().join("events");
        let big = format!("{{\"session_id\":\"s1\",\"hook_event_name\":\"PreToolUse\",\"tool_input\":{{\"content\":\"{}\"}}", "x".repeat(3 << 20));
        for raw in [&b""[..], b"not json", b"[1,2]", b"\xff\xfe\x00", b"{}", b"{\"session_id\":\"../evil\",\"hook_event_name\":\"Stop\"}",
                    b"{\"session_id\":\"s1\",\"hook_event_name\":\"Bad Event\"}", b"{\"session_id\":\"s1\"}", b"{\"session_id\":7,\"hook_event_name\":\"Stop\"}",
                    big.as_bytes()] {
            ev_write(&events, raw, 1.0);
        }
        assert!(!events.exists(), "nothing written for garbage");
        assert!(ev_row(&json!({"session_id": "s1", "hook_event_name": "Stop"}), f64::NAN).is_some());
        ev_write(&events, br#"{"session_id":"s1","hook_event_name":"Stop"}"#, 2.0);
        ev_write(&events, br#"{"session_id":"s1","hook_event_name":"SessionEnd","reason":"other"}"#, 3.0);
        let text = std::fs::read_to_string(events.join("s1.jsonl")).unwrap();
        assert_eq!(text.lines().count(), 2);
        assert!(text.lines().all(|l| serde_json::from_str::<Value>(l).is_ok()));
        assert!(!dir.path().join("evil.jsonl").exists());
    }

    #[test]
    fn append_ev_rotates_a_big_log() {
        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().join("s1.jsonl");
        std::fs::write(&path, vec![b'\n'; super::super::live::ROTATE_AT as usize + 1]).unwrap();
        append_ev(dir.path(), "s1", &json!({"e": "Stop"})).unwrap();
        assert_eq!(std::fs::read_to_string(&path).unwrap(), "{\"e\":\"Stop\"}\n");
        assert!(dir.path().join("s1.prev.jsonl").metadata().unwrap().len() > super::super::live::ROTATE_AT);
        assert!(append_ev(dir.path(), "a/b", &json!({})).is_err());
    }
}
