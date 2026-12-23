//! `/api/cbox/*` routes (port of the Python prototype's cbox/routes.py + the events.py SSE stream) and the
//! `%LOCALAPPDATA%\home-hub\cbox.json` settings. Mount inside the bearer layer (K5 wiring).
//!
//! Every handler runs the synchronous [`Manager`] call on a blocking thread. Errors are the
//! `{"error": code, "message": text}` shape the phone already reads.

use super::computer::{self, ComputerManager};
use super::sessions::{ApiError, CboxConf, Manager};
use crate::term::{TermSettings, api_error};
use axum::{
    Json, Router,
    body::{Body, Bytes},
    extract::{DefaultBodyLimit, Path as UrlPath, Query, State},
    http::{HeaderMap, StatusCode, header},
    response::{IntoResponse, Response},
    routing::{get, post},
};
use serde::Deserialize;
use serde_json::{Value, json};
use std::collections::HashMap;
use std::convert::Infallible;
use std::path::{Path, PathBuf};
use std::sync::Arc;
use std::sync::atomic::Ordering;
use std::time::Duration;
use tokio::sync::{OwnedSemaphorePermit, Semaphore};

pub const HEARTBEAT: Duration = Duration::from_secs(15);
pub const MAX_STREAMS: usize = 8;
pub const MAX_BODY: usize = 256 * 1024;

// ------------------------------------------------------------------ settings

/// `%LOCALAPPDATA%\home-hub\cbox.json` (all optional). Unknown keys are refused, so a typo is loud.
#[derive(Debug, Default, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct CboxSettings {
    pub enabled: Option<bool>,
    /// Default `%USERPROFILE%\.claude-2`: the same dir as the user's `c` command (the logged-in one).
    /// `%USERPROFILE%\.claude` = Claude's own default (then `CLAUDE_CONFIG_DIR` is left unset).
    pub claude_config_dir: Option<PathBuf>,
    pub claude_exe: Option<PathBuf>,
    pub cwds: Option<Vec<String>>,
    pub max_live: Option<usize>,
    /// Python for the Claude box video helper (default: the first python on PATH).
    pub python_exe: Option<PathBuf>,
    /// Append the phone-mirror guide (`--append-system-prompt-file`) to every box chat. Default
    /// off: a box chat gets no app-added system prompt, exactly like the user's plain `claude`.
    pub session_guide: Option<bool>,
    /// The tiny phone-app note (`--append-system-prompt`, a few lines: [[send:]] and visual
    /// fences). Default on; false = no appended prompt at all.
    pub session_note: Option<bool>,
    /// Session engine: `"v2"` (default: explicit state machine + transcript-acked delivery) or
    /// `"v1"` (the 1.8.x screen-derived path, kept one release as a rollback). Anything else is
    /// refused like any other invalid setting.
    pub engine: Option<String>,
    /// Kill switch for remote control of the user's own PC chats (computer sessions): `false` = every
    /// computer-session write answers 409, reads/list stay. Absent = true. Anything but a JSON
    /// bool (`"false"`, `null`, 0) fails safe: logged, PC writes off, everything else unchanged.
    #[serde(default, deserialize_with = "keep_null")]
    pub computer_send: Option<Value>,
    /// One warm spare Claude for the next Default chat while the phone app is in use (see
    /// `cbox/prewarm.rs`). Absent = on; `false` = every new chat cold-starts (1.9.1 behaviour).
    /// 1.9.2+ only: an older agent refuses the unknown key (and turns the Claude box off).
    /// Anything but a JSON bool fails safe like `computer_send`: logged, prewarm off, box on.
    #[serde(default, deserialize_with = "keep_null")]
    pub prewarm: Option<Value>,
    /// Where phone chats run: `"mux"` = panes in the user's WezTerm mux (Windows default, 1.9.4),
    /// `"conpty"` = the in-process ConPTY (the rollback; always on Linux). Anything else: logged,
    /// conpty.
    #[serde(default, deserialize_with = "keep_null")]
    pub hosting: Option<Value>,
    /// How phone messages reach Claude: `"inbox"` (default) or `"type"` (typing only). Anything
    /// else: logged, inbox.
    #[serde(default, deserialize_with = "keep_null")]
    pub delivery: Option<Value>,
    /// Live state from Claude's hook event logs (`hook ev`, live.rs). Absent = on; `"off"` or
    /// `false` = the logs are ignored (the old derivation exactly: the kill switch). Anything else
    /// fails safe: logged, off. Absent by default: an older agent refuses the unknown key (and
    /// turns the Claude box off), so a rollback to one must remove it.
    #[serde(default, deserialize_with = "keep_null")]
    pub live: Option<Value>,
    #[serde(default)]
    pub term: TermSettings,
}

/// cbox.json `hosting`.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Hosting {
    ConPty,
    Mux,
}

/// cbox.json `delivery`.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Delivery {
    Inbox,
    Type,
}

/// A present key as `Some(value)`, an explicit `null` included (serde's default maps it to None).
fn keep_null<'de, D: serde::Deserializer<'de>>(d: D) -> Result<Option<Value>, D::Error> {
    Value::deserialize(d).map(Some)
}

impl CboxSettings {
    /// `computer_send` as a switch: absent = on, a bool = itself, anything else = off (fail safe).
    pub fn computer_send(&self) -> bool {
        match &self.computer_send {
            None => true,
            Some(Value::Bool(on)) => *on,
            Some(_) => false,
        }
    }

    /// `prewarm` as a switch: absent = on, a bool = itself, anything else = off (fail safe).
    pub fn prewarm(&self) -> bool {
        match &self.prewarm {
            None => true,
            Some(Value::Bool(on)) => *on,
            Some(_) => false,
        }
    }

    /// `hosting` on this OS: Windows = mux unless `"conpty"`; Linux = always conpty; a bad value =
    /// conpty (the known-good path).
    pub fn hosting(&self) -> Hosting {
        self.hosting_on(cfg!(windows))
    }

    fn hosting_on(&self, windows: bool) -> Hosting {
        match self.hosting.as_ref() {
            _ if !windows => Hosting::ConPty,
            None => Hosting::Mux,
            Some(Value::String(s)) if s == "mux" => Hosting::Mux,
            Some(_) => Hosting::ConPty,
        }
    }

    /// `delivery`: absent or a bad value = inbox.
    pub fn delivery(&self) -> Delivery {
        match self.delivery.as_ref() {
            Some(Value::String(s)) if s == "type" => Delivery::Type,
            _ => Delivery::Inbox,
        }
    }

    /// `live`: absent, `true` or `"on"` = on; `false` or `"off"` = off; anything else = off.
    pub fn live(&self) -> bool {
        match &self.live {
            None => true,
            Some(Value::Bool(on)) => *on,
            Some(Value::String(s)) => s == "on",
            Some(_) => false,
        }
    }

    /// Settings that loaded but were not understood (each line for the agent log).
    pub fn warnings(&self) -> Vec<String> {
        let mut out = Vec::new();
        if let Some(other) = self.live.as_ref().filter(|v| !v.is_boolean() && !matches!(v.as_str(), Some("on" | "off"))) {
            out.push(format!("cbox.json: live must be \"on\" or \"off\", got {other}: live state from hooks is off"));
        }
        if let Some(other) = self.hosting.as_ref().filter(|v| !matches!(v.as_str(), Some("mux" | "conpty"))) {
            out.push(format!("cbox.json: hosting must be \"mux\" or \"conpty\", got {other}: chats run in the ConPTY"));
        }
        if let Some(other) = self.delivery.as_ref().filter(|v| !matches!(v.as_str(), Some("inbox" | "type"))) {
            out.push(format!("cbox.json: delivery must be \"inbox\" or \"type\", got {other}: messages go through the inbox"));
        }
        if let Some(other) = self.computer_send.as_ref().filter(|v| !v.is_boolean()) {
            out.push(format!("cbox.json: computer_send must be true or false, got {other}: sending to PC chats is off"));
        }
        if let Some(other) = self.prewarm.as_ref().filter(|v| !v.is_boolean()) {
            out.push(format!("cbox.json: prewarm must be true or false, got {other}: no warm spare Claude"));
        }
        out
    }

    /// Missing file = defaults; unreadable/invalid = error (the caller logs it and disables cbox).
    pub fn load(path: &Path) -> Result<Self, String> {
        match std::fs::read(path) {
            Err(e) if e.kind() == std::io::ErrorKind::NotFound => Ok(Self::default()),
            Err(e) => Err(format!("{}: {e}", path.display())),
            Ok(raw) => {
                let settings: Self = serde_json::from_slice(&raw).map_err(|e| format!("{}: {e}", path.display()))?;
                crate::cbox::state::Engine::parse(settings.engine.as_deref()).map_err(|e| format!("{}: {e}", path.display()))?;
                Ok(settings)
            }
        }
    }

    pub fn enabled(&self) -> bool {
        self.enabled.unwrap_or(true)
    }

    /// The manager config for this machine. `local` = %LOCALAPPDATA%, `profile` = %USERPROFILE%.
    pub fn conf(&self, local: &Path, profile: &Path, hook_exe: PathBuf) -> CboxConf {
        let claude_exe = self.claude_exe.clone().unwrap_or_else(|| profile.join(".local").join("bin").join("claude.exe"));
        let config = self.claude_config_dir.clone().unwrap_or_else(|| profile.join(".claude-2"));
        let mut conf = CboxConf::new(local.join("home-hub").join("cbox"), profile.to_path_buf(), claude_exe, config, hook_exe);
        if let Some(cwds) = self.cwds.as_ref().filter(|c| !c.is_empty()) {
            conf.cwds = cwds.clone();
        }
        if let Some(max) = self.max_live {
            conf.max_live = max.clamp(1, 12);
        }
        conf.python = self.python_exe.clone();
        conf.guide = self.session_guide.unwrap_or(false);
        conf.note = self.session_note.unwrap_or(true);
        // load() already refused a bad value; a hand-built CboxSettings with one falls back to the default.
        conf.engine = crate::cbox::state::Engine::parse(self.engine.as_deref()).unwrap_or_default();
        conf.computer_send = self.computer_send();
        conf.prewarm = self.prewarm();
        let drop = profile.join("PhoneDrop");
        conf.attach_dir = Some(drop);
        conf
    }
}

// ------------------------------------------------------------------ routes

#[derive(Clone)]
struct Cbox {
    manager: Arc<Manager>,
    /// Computer sessions (the user's own WezTerm chats); None = off (tests, cbox disabled).
    computer: Option<Arc<ComputerManager>>,
    /// Phone-only replay for streams that did not opt in (only when computer sessions exist).
    phone_ring: Option<Arc<PhoneRing>>,
    streams: Arc<Semaphore>,
    heartbeat: Duration,
}

fn reply(error: ApiError) -> Response {
    let status = StatusCode::from_u16(error.status).unwrap_or(StatusCode::INTERNAL_SERVER_ERROR);
    api_error(status, error.code, &error.message)
}

/// Run a manager call off the async runtime; `status` on success, the API error otherwise.
async fn call<F>(manager: &Arc<Manager>, status: StatusCode, work: F) -> Response
where
    F: FnOnce(&Manager) -> Result<Value, ApiError> + Send + 'static,
{
    let manager = manager.clone();
    match tokio::task::spawn_blocking(move || work(&manager)).await {
        Ok(Ok(body)) => (status, Json(body)).into_response(),
        Ok(Err(error)) => reply(error),
        Err(_) => api_error(StatusCode::INTERNAL_SERVER_ERROR, "internal", "The request failed"),
    }
}

fn object(body: &Bytes) -> Result<Value, Response> {
    match serde_json::from_slice::<Value>(body) {
        Ok(value) if value.is_object() => Ok(value),
        Ok(_) => Err(api_error(StatusCode::BAD_REQUEST, "bad_request", "A JSON object is required")),
        Err(_) => Err(api_error(StatusCode::BAD_REQUEST, "bad_request", "A JSON body is required")),
    }
}

fn object_or_empty(body: &Bytes) -> Result<Value, Response> {
    if body.iter().all(u8::is_ascii_whitespace) { Ok(json!({})) } else { object(body) }
}

/// An action reply: the session, and its `epoch` at the top level (the phone drops replies older
/// than what it already has).
fn boxed(m: &Manager, session: Value) -> Value {
    json!({ "epoch": session["epoch"], "session": phone(m.outward(session)) })
}

/// A box session as the API shows it from 1.9.0: `source: "phone"` added (absent = phone for
/// older apps; nothing else changes).
fn phone(mut session: Value) -> Value {
    if session.is_object() {
        session["source"] = json!("phone");
    }
    session
}

/// 409 of every computer-session write while remote control of PC chats is switched off
/// (cbox.json `"computer_send": false`); the 1.9.0 app already shows this code for pc- writes.
pub const SEND_OFF: &str = "computer_send_not_ready";

/// Computer sessions go only to clients that ask for them (`?computer=1` on the list and the
/// event stream, the 1.9.0 app). Older apps get exactly the 1.8.2 list and events: a PC chat's
/// card would send them to their raw screen, which a `pc-` id can't open.
fn wants_computer(query: &HashMap<String, String>) -> bool {
    query.get("computer").map(String::as_str) == Some("1")
}

/// How long the very first list waits for the first discovery pass (later lists never wait:
/// they get the cached rows and the refresh runs in the background).
const FIRST_PASS_WAIT: Duration = Duration::from_millis(1500);

/// An event about a computer session (`session_id` / `session.id` = `pc-…`).
fn computer_event(data: &str) -> bool {
    if !data.contains("\"pc-") {
        return false;
    }
    let Ok(v) = serde_json::from_str::<Value>(data) else { return false };
    [&v["session_id"], &v["session"]["id"]].iter().any(|id| id.as_str().is_some_and(computer::is_computer_id))
}

fn not_found() -> Response {
    api_error(StatusCode::NOT_FOUND, "not_found", "No such session")
}

/// `?computer=1` in a raw query string.
fn opted_in(query: Option<&str>) -> bool {
    query.is_some_and(|q| form_urlencoded::parse(q.as_bytes()).any(|(k, v)| k == "computer" && v == "1"))
}

/// `GET /api/cbox/sessions/pc-…/commands` (the slash router) only for the app that asked for PC
/// chats: without `?computer=1` a PC chat's id is unknown (404), its cwd never shown.
/// 1.9.0 review round 3: checked on the route's `{id}` as the handler reads it (percent-decoded),
/// never on the raw path (`pc%2D…` is the same chat). An id that cannot be read: 404.
async fn pc_reads_need_opt_in(
    UrlPath(params): UrlPath<HashMap<String, String>>,
    request: axum::extract::Request,
    next: axum::middleware::Next,
) -> Response {
    let pc = params.get("id").is_none_or(|id| computer::is_computer_id(id));
    if pc && !opted_in(request.uri().query()) {
        return not_found();
    }
    next.run(request).await
}

/// What a computer session never offers: close/resume/rename, and off tmux also end and show on PC
/// (`computer_not_supported`). Send, keys, prompt and interrupt go to [`computer_write`].
fn computer_refused(_write: &str) -> Response {
    api_error(StatusCode::CONFLICT, computer::NOT_SUPPORTED, "Not available for a chat running on the PC")
}

/// Run a computer-session write off the async runtime (it talks to `wezterm cli`).
async fn computer_write<F>(cb: &Cbox, status: StatusCode, work: F) -> Response
where
    F: FnOnce(&Arc<ComputerManager>) -> Result<Value, ApiError> + Send + 'static,
{
    let Some(pc) = cb.computer.clone() else {
        return api_error(StatusCode::NOT_FOUND, "not_found", "No such session");
    };
    // Kill switch (cbox.json `computer_send: false`): refused before anything runs `wezterm cli`.
    if !cb.manager.conf.computer_send {
        return api_error(StatusCode::CONFLICT, SEND_OFF, "Sending to chats running on the PC is turned off on the PC");
    }
    pc.touch();
    match tokio::task::spawn_blocking(move || {
        pc.refresh_if_stale();
        work(&pc)
    })
    .await
    {
        Ok(Ok(body)) => (status, Json(body)).into_response(),
        Ok(Err(error)) => reply(error),
        Err(_) => api_error(StatusCode::INTERNAL_SERVER_ERROR, "internal", "The request failed"),
    }
}

/// Run a computer-manager read off the async runtime (after one fresh pass if the last is old).
async fn computer_call<F>(cb: &Cbox, work: F) -> Response
where
    F: FnOnce(&ComputerManager, &Manager) -> Result<Value, ApiError> + Send + 'static,
{
    let Some(pc) = cb.computer.clone() else {
        return api_error(StatusCode::NOT_FOUND, "not_found", "No such session");
    };
    pc.touch();
    let manager = cb.manager.clone();
    match tokio::task::spawn_blocking(move || {
        pc.refresh_if_stale();
        work(&pc, &manager)
    })
    .await
    {
        Ok(Ok(body)) => (StatusCode::OK, Json(body)).into_response(),
        Ok(Err(error)) => reply(error),
        Err(_) => api_error(StatusCode::INTERNAL_SERVER_ERROR, "internal", "The request failed"),
    }
}

async fn list(State(cb): State<Cbox>, Query(query): Query<HashMap<String, String>>) -> Response {
    let archived = query.get("archived").map(String::as_str) == Some("1");
    let opted = wants_computer(&query);
    // The archived list (history) never has running PC chats.
    let pc = cb.computer.clone().filter(|_| opted && !archived);
    if let Some(pc) = &pc {
        pc.touch();
        // Never hold the list (phone rows included) behind a discovery pass: the cached rows go
        // out now, the refresh runs in the background (single-flight: `tick` skips while one
        // runs; changes reach the app as `session` events). Only the very first list waits a little,
        // and so does the first one after discovery paused (no app client for ACTIVE_FOR): its
        // cached rows are as old as the pause, so the app came back to PC chats the user closed since
        // still listed and those he opened missing until the pass's events came.
        let first = pc.passes() == 0 || pc.paused();
        let bg = pc.clone();
        let refresh = tokio::task::spawn_blocking(move || bg.refresh_if_stale());
        if first {
            let _ = tokio::time::timeout(FIRST_PASS_WAIT, refresh).await;
        }
    }
    call(&cb.manager, StatusCode::OK, move |m| {
        let mut sessions = m.sessions(archived)?;
        if opted {
            sessions = sessions.into_iter().map(phone).collect();
        }
        if let Some(pc) = pc {
            sessions.extend(pc.sessions());
        }
        let mut reply = json!({"sessions": sessions, "cwds": m.cwd_choices(),
                  "limits": {"live": m.conf.max_live}, "viewer_available": m.viewer_available.load(Ordering::SeqCst),
                  "now": super::pty::now()});
        // 1.9.0 additions only for the app that asked (older apps get the exact 1.8.2 shape).
        if opted {
            reply["computer_send"] = json!(m.conf.computer_send);
        }
        Ok(reply)
    })
    .await
}

async fn create(State(cb): State<Cbox>, body: Bytes) -> Response {
    let body = match object(&body) {
        Ok(body) => body,
        Err(response) => return response,
    };
    call(&cb.manager, StatusCode::CREATED, move |m| m.create(&body)).await
}

async fn snapshot(State(cb): State<Cbox>, UrlPath(id): UrlPath<String>, Query(query): Query<HashMap<String, String>>) -> Response {
    let parse = |key: &str| query.get(key).map(|v| v.parse::<i64>());
    let (limit, before) = match (parse("limit").transpose(), parse("before").transpose()) {
        (Ok(limit), Ok(before)) => (limit.unwrap_or(200).clamp(1, 500) as usize, before),
        _ => return api_error(StatusCode::BAD_REQUEST, "bad_request", "before/limit must be integers"),
    };
    let opted = wants_computer(&query);
    if computer::is_computer_id(&id) {
        // A PC chat is read only by the app that asked for PC chats (`?computer=1`).
        if !opted {
            return not_found();
        }
        return computer_call(&cb, move |pc, m| pc.snapshot(&id, limit, before, m.viewer_available.load(Ordering::SeqCst))).await;
    }
    if let Some(pc) = cb.computer.as_ref().filter(|_| opted) {
        pc.touch();
    }
    call(&cb.manager, StatusCode::OK, move |m| {
        m.snapshot(&id, limit, before).map(|mut v| {
            if opted {
                v["session"] = phone(v["session"].take());
            }
            v
        })
    })
    .await
}

/// A phone session's transcripts, newest first (its current sid, then the older ones), as the
/// session layer finds them, and the projects folder they must stay inside.
fn box_transcripts(m: &Manager, session: &Value) -> (Vec<PathBuf>, PathBuf) {
    let projects = m.conf.projects_for(session);
    let sid = session["sid"].as_str().unwrap_or_default();
    let mut sids = vec![sid.to_owned()];
    sids.extend(session["sids"].as_array().into_iter().flatten().rev().filter_map(Value::as_str).map(str::to_owned));
    let paths = sids.iter().filter(|s| !s.is_empty()).map(|s| match session["transcript"].as_str().filter(|p| !p.is_empty() && s == sid) {
        Some(path) => PathBuf::from(path),
        None => super::sessions::find_transcript(&projects, s).unwrap_or_else(|| {
            projects.join(super::sessions::cwd_slug(session["cwd"].as_str().unwrap_or_default())).join(format!("{s}.jsonl"))
        }),
    }).collect();
    (paths, projects)
}

fn no_tool() -> ApiError {
    ApiError { status: 404, code: "not_found", message: "No such tool call".into() }
}

/// Plan 4.1: `GET /api/cbox/sessions/{id}/tools/{tool_use_id}`: one tool call of the session in
/// full (input, output up to 256 KB, diff up to 1000 lines), read from that session's own
/// transcript (contained in its projects folder) on tap; message events carry only a preview.
/// A PC chat needs `?computer=1` like its snapshot. 404 for an unknown session or call.
async fn tool(State(cb): State<Cbox>, UrlPath((id, tool_id)): UrlPath<(String, String)>, Query(query): Query<HashMap<String, String>>) -> Response {
    if !super::transcript::valid_tool_id(&tool_id) {
        return reply(no_tool());
    }
    let found = |hit: std::io::Result<Option<Value>>| match hit {
        Ok(Some(v)) => Ok(v),
        _ => Err(no_tool()),
    };
    if computer::is_computer_id(&id) {
        if !wants_computer(&query) {
            return not_found();
        }
        return computer_call(&cb, move |pc, _| {
            let path = pc.transcript(&id).ok_or_else(|| ApiError { status: 404, code: "not_found", message: "No such session".into() })?;
            // The folder the chat's reader is held to: the projects folder above the cwd's.
            let projects = path.parent().and_then(Path::parent).map(Path::to_path_buf);
            found(super::transcript::tool_detail(projects.as_deref(), &path, &tool_id))
        })
        .await;
    }
    call(&cb.manager, StatusCode::OK, move |m| {
        let session = m.get(&id)?;
        let (paths, projects) = box_transcripts(m, &session);
        for path in paths {
            if let Ok(Some(v)) = super::transcript::tool_detail(Some(&projects), &path, &tool_id) {
                return Ok(v);
            }
        }
        Err(no_tool())
    })
    .await
}

/// `GET /api/cbox/usage`: weekly usage (account files) and each listed chat's diagnostics from
/// its status-line file (`cbox/usage.rs`). Phone chats by their current Claude sid, PC chats as
/// last discovered (no discovery pass here: never held behind `wezterm cli`). Missing or garbled
/// files are nulls; a registry that can't be read only leaves the phone chats out.
async fn usage(State(cb): State<Cbox>) -> Response {
    let pc = cb.computer.clone();
    call(&cb.manager, StatusCode::OK, move |m| {
        let mut rows = m.sessions(false).unwrap_or_default();
        if let Some(pc) = pc {
            rows.extend(pc.sessions());
        }
        let chats: Vec<(String, String)> = rows
            .iter()
            .filter_map(|s| Some((s["id"].as_str()?.to_owned(), s["sid"].as_str().filter(|sid| !sid.is_empty())?.to_owned())))
            .collect();
        let home = super::usage::claude_home();
        super::usage::gc_when_due(home.as_deref());
        Ok(super::usage::report(home.as_deref(), super::pty::now(), &chats))
    })
    .await
}

async fn patch(State(cb): State<Cbox>, UrlPath(id): UrlPath<String>, body: Bytes) -> Response {
    if computer::is_computer_id(&id) {
        return computer_refused("patch");
    }
    let body = match object(&body) {
        Ok(body) => body,
        Err(response) => return response,
    };
    call(&cb.manager, StatusCode::OK, move |m| m.patch(&id, &body).map(|s| boxed(m, s))).await
}

async fn send(State(cb): State<Cbox>, UrlPath(id): UrlPath<String>, body: Bytes) -> Response {
    let body = match object(&body) {
        Ok(body) => body,
        Err(response) => return response,
    };
    if computer::is_computer_id(&id) {
        return computer_write(&cb, StatusCode::ACCEPTED, move |pc| pc.send(&id, &body)).await;
    }
    call(&cb.manager, StatusCode::ACCEPTED, move |m| {
        m.send(&id, &body).map(|mut v| {
            v["session"] = phone(m.outward(v["session"].take()));
            v
        })
    })
    .await
}

async fn keys(State(cb): State<Cbox>, UrlPath(id): UrlPath<String>, body: Bytes) -> Response {
    let body = match object(&body) {
        Ok(body) => body,
        Err(response) => return response,
    };
    if computer::is_computer_id(&id) {
        // 1.9.0 review round 3 (P1): the PC chat takes the tapped card's revision too (the same
        // reading as below; not a number = never a live revision): a key goes only while that
        // card is live and its dialog is positively on the PC screen, else 409 `stale_prompt`.
        let card_rev = match &body["card_rev"] {
            Value::Null => None,
            v => Some(v.as_u64().unwrap_or(0)),
        };
        return computer_write(&cb, StatusCode::OK, move |pc| pc.keys_for(&id, &body["keys"], card_rev)).await;
    }
    // 1.9.0 review F2 (round 2): a quick-key tap carries the revision of the card it was tapped
    // on (additive; an older app sends none). One that is not a revision number never matches a
    // card (0 is never a live revision): 409 `stale_prompt`, nothing typed.
    let card_rev = match &body["card_rev"] {
        Value::Null => None,
        v => Some(v.as_u64().unwrap_or(0)),
    };
    call(&cb.manager, StatusCode::OK, move |m| m.keys_for(&id, &body["keys"], card_rev).map(|s| boxed(m, s))).await
}

/// Answer the open prompt card: `{revision, option_id}` (409 `stale_prompt` if it changed).
async fn prompt(State(cb): State<Cbox>, UrlPath(id): UrlPath<String>, body: Bytes) -> Response {
    let body = match object(&body) {
        Ok(body) => body,
        Err(response) => return response,
    };
    if computer::is_computer_id(&id) {
        return computer_write(&cb, StatusCode::OK, move |pc| pc.choose(&id, &body)).await;
    }
    call(&cb.manager, StatusCode::OK, move |m| m.choose(&id, &body).map(|s| boxed(m, s))).await
}

async fn action(State(cb): State<Cbox>, UrlPath((id, name)): UrlPath<(String, String)>, body: Bytes) -> Response {
    if let Err(response) = object_or_empty(&body) {
        return response;
    }
    let work: fn(&Manager, &str) -> Result<Value, ApiError> = match name.as_str() {
        "interrupt" => |m, id| m.interrupt(id),
        "show" => |m, id| m.show(id),
        "close" => |m, id| m.close(id),
        "resume" => |m, id| m.resume(id),
        // ⋮ → End session: tree killed, viewer gone, archived (reference app `end`).
        "end" => |m, id| m.end(id),
        _ => return api_error(StatusCode::NOT_FOUND, "not_found", "No such action"),
    };
    if computer::is_computer_id(&id) {
        if name == "interrupt" {
            return computer_write(&cb, StatusCode::OK, move |pc| pc.interrupt(&id)).await;
        }
        // Mux hosting: Show on PC activates the user's own chat's pane (nothing is typed).
        if name == "show" && cb.manager.mux().is_some() {
            return computer_call(&cb, move |pc, m| match m.mux() {
                Some(mux) => pc.show(&id, &mux),
                None => Err(ApiError { status: 409, code: "viewer_unavailable", message: "The PC window is not available right now".into() }),
            })
            .await;
        }
        // tmux (pc-arch `--linux-pc`, design §6; no mux off Windows): Show on PC selects the user's
        // own chat's window and pane in place after a full `Tmux::check`; nothing is typed. A chat
        // with no pane (plain kitty) is refused there (409 `computer_read_only`).
        if name == "show" && cb.computer.as_ref().is_some_and(|pc| pc.tmux_mode()) {
            return computer_call(&cb, move |pc, _| pc.show_tmux(&id)).await;
        }
        // tmux: End chat closes the chat's own pane, like Alt+Q on the PC. A write, so the
        // `computer_send: false` kill switch refuses it too.
        if name == "end" && cb.computer.as_ref().is_some_and(|pc| pc.tmux_mode()) {
            return computer_write(&cb, StatusCode::OK, move |pc| pc.end_tmux(&id)).await;
        }
        return computer_refused(&name);
    }
    // close answers 202: the session is `closing` and finishes in the background.
    let status = if name == "close" { StatusCode::ACCEPTED } else { StatusCode::OK };
    call(&cb.manager, status, move |m| work(m, &id).map(|s| boxed(m, s))).await
}

fn frame(id: &str, kind: &str, data: &str) -> Bytes {
    Bytes::from(format!("id: {id}\nevent: {kind}\ndata: {data}\n\n"))
}

// ------------------------------------------------------------------ phone-only replay

/// The replay history of streams that did not ask for PC chats (1.8.2 apps): the bus's phone
/// events only, same `boot-seq` cursors (bus sequence numbers, so a snapshot's cursor works
/// here too), its own capacity. PC traffic in the shared bus ring can't push phone events out of
/// it, so an old app reconnecting after a burst of PC events resumes instead of resetting.
/// 1.9.0 review round 3: appended to as each event is published (a bus tap, under the bus lock),
/// never by a task catching up afterwards: no burst can outrun it.
struct PhoneRing {
    inner: std::sync::Mutex<PhoneRingInner>,
    size: usize,
}

struct PhoneRingInner {
    /// Bus sequence seen up to.
    head: u64,
    /// Cursors older than this may have missed a phone event (evicted).
    floor: u64,
    events: std::collections::VecDeque<(u64, String, String)>,
}

fn cursor_seq(cursor: &str) -> Option<(&str, u64)> {
    cursor.rsplit_once('-').and_then(|(boot, raw)| Some((boot, raw.parse::<u64>().ok()?)))
}

impl PhoneRing {
    /// A ring the bus feeds from now on (while the ring exists).
    fn attach(bus: &super::sessions::EventBus, size: usize) -> Arc<Self> {
        let ring = Arc::new(Self { inner: std::sync::Mutex::new(PhoneRingInner { head: 0, floor: 0, events: Default::default() }), size });
        let fed = Arc::downgrade(&ring);
        let start = |seq: u64| {
            let mut r = ring.lock();
            (r.head, r.floor) = (seq, seq);
        };
        bus.add_tap(start, Box::new(move |seq, kind, data| {
            if let Some(ring) = fed.upgrade() {
                ring.push(seq, kind, data);
            }
        }));
        ring
    }

    fn lock(&self) -> std::sync::MutexGuard<'_, PhoneRingInner> {
        self.inner.lock().unwrap_or_else(|e| e.into_inner())
    }

    /// One published event (in bus order): kept if it is a phone event.
    fn push(&self, seq: u64, kind: &str, data: &str) {
        let mut ring = self.lock();
        ring.head = seq;
        if computer_event(data) {
            return;
        }
        ring.events.push_back((seq, kind.to_owned(), data.to_owned()));
        if ring.events.len() > self.size
            && let Some((gone, _, _)) = ring.events.pop_front()
        {
            ring.floor = gone;
        }
    }

    /// Like [`super::sessions::EventBus::since`], over the phone events.
    fn since(&self, boot: &str, cursor: Option<&str>) -> (Option<Vec<(u64, String, String)>>, String) {
        let ring = self.lock();
        let now = format!("{boot}-{}", ring.head);
        let Some(cursor) = cursor.filter(|c| !c.is_empty()) else { return (Some(Vec::new()), now) };
        match cursor_seq(cursor) {
            Some((b, seq)) if b == boot && seq <= ring.head && seq >= ring.floor => {
                (Some(ring.events.iter().filter(|e| e.0 > seq).cloned().collect()), now)
            }
            _ => (None, now),
        }
    }
}

struct Stream {
    manager: Arc<Manager>,
    /// An open stream keeps computer-session discovery running. None = the client did not ask
    /// for computer sessions (`?computer=1`): their events are left out.
    computer: Option<Arc<ComputerManager>>,
    /// Set for a stream that did not opt in while PC chats exist: it reads the phone-only ring.
    phone_ring: Option<Arc<PhoneRing>>,
    cursor: Option<String>,
    first: bool,
    wake: tokio::sync::watch::Receiver<u64>,
    heartbeat: Duration,
    _permit: OwnedSemaphorePermit,
}

impl Stream {
    /// Everything new since our cursor, or a reset frame (the phone refetches the snapshot).
    fn drain(&mut self) -> Bytes {
        let bus = &self.manager.bus;
        let mut out = Vec::new();
        let (events, now) = match &self.phone_ring {
            Some(ring) => ring.since(&bus.boot, self.cursor.as_deref()),
            None => bus.since(self.cursor.as_deref()),
        };
        match events {
            // Any gap (unknown or too old cursor, ring overflow, agent restart) is a reset.
            None => out.extend_from_slice(&frame(&now, "reset", "{}")),
            Some(events) => {
                for (seq, kind, data) in events {
                    if self.computer.is_none() && computer_event(&data) {
                        continue;
                    }
                    let id = format!("{}-{seq}", bus.boot);
                    out.extend_from_slice(&frame(&id, &kind, &data));
                }
            }
        }
        // The cursor comes from the same read as the events, so nothing in between is skipped.
        self.cursor = Some(now);
        Bytes::from(out)
    }

    async fn next(mut self) -> Option<(Result<Bytes, Infallible>, Self)> {
        // An open stream is the Claude screen in the foreground (the app closes it when put
        // away): it keeps the phone app "in use" for the warm spare, at least every heartbeat.
        self.manager.touch();
        if let Some(pc) = &self.computer {
            pc.touch();
        }
        if self.first {
            self.first = false;
            self.wake.mark_unchanged();
            let mut out = b"retry: 3000\n\n".to_vec();
            out.extend_from_slice(&self.drain());
            return Some((Ok(Bytes::from(out)), self));
        }
        loop {
            match tokio::time::timeout(self.heartbeat, self.wake.changed()).await {
                Err(_) => return Some((Ok(Bytes::from_static(b": hb\n\n")), self)),
                Ok(Err(_)) => return None,
                Ok(Ok(())) => {
                    let data = self.drain();
                    if !data.is_empty() {
                        return Some((Ok(data), self));
                    }
                }
            }
        }
    }
}

async fn events(State(cb): State<Cbox>, Query(query): Query<HashMap<String, String>>, headers: HeaderMap) -> Response {
    let Ok(permit) = cb.streams.clone().try_acquire_owned() else {
        return api_error(StatusCode::TOO_MANY_REQUESTS, "too_many", "Too many open event streams");
    };
    let cursor = query
        .get("after")
        .cloned()
        .or_else(|| headers.get("last-event-id").and_then(|v| v.to_str().ok()).map(str::to_owned))
        .filter(|c| !c.is_empty() && c.len() <= 64);
    let stream = Stream {
        wake: cb.manager.bus.subscribe(),
        manager: cb.manager.clone(),
        computer: cb.computer.clone().filter(|_| wants_computer(&query)),
        phone_ring: cb.phone_ring.clone().filter(|_| !wants_computer(&query)),
        cursor,
        first: true,
        heartbeat: cb.heartbeat,
        _permit: permit,
    };
    let body = Body::from_stream(futures_util::stream::unfold(stream, Stream::next));
    (
        [
            (header::CONTENT_TYPE, "text/event-stream"),
            (header::CACHE_CONTROL, "no-cache"),
            (header::HeaderName::from_static("x-accel-buffering"), "no"),
        ],
        body,
    )
        .into_response()
}

/// Every `/api/cbox` request (all behind the bearer layer) but a usage read: the phone app is in
/// use, so the warm spare Claude may run ([`Manager::touch`], lock-free).
async fn in_use(State(manager): State<Arc<Manager>>, request: axum::extract::Request, next: axum::middleware::Next) -> Response {
    if request.uri().path() != USAGE_PATH {
        manager.touch();
    }
    next.run(request).await
}

/// The usage numbers are also read by the app's 15-minute background check (usage alerts, the
/// widget) with the app put away: counted as "in use", it kept a spare Claude running all day,
/// re-made each time it was dropped (agent.log 12-03: 83 of 207 "phone app idle" drops followed
/// by a new spare within 10 s, one spare after another all day on 12-03). The Claude screen
/// itself lists and streams, so it still counts.
const USAGE_PATH: &str = "/api/cbox/usage";

fn build<S: Clone + Send + Sync + 'static>(manager: Arc<Manager>, computer: Option<Arc<ComputerManager>>, heartbeat: Duration) -> Router<S> {
    // Old apps' streams replay phone events from their own ring once PC chats share the bus.
    let phone_ring = computer.as_ref().map(|_| PhoneRing::attach(&manager.bus, super::sessions::RING));
    let state = Cbox { manager, computer, phone_ring, streams: Arc::new(Semaphore::new(MAX_STREAMS)), heartbeat };
    Router::new()
        .route("/api/cbox/sessions", get(list).post(create))
        .route("/api/cbox/sessions/{id}", get(snapshot).patch(patch))
        .route("/api/cbox/sessions/{id}/send", post(send))
        .route("/api/cbox/sessions/{id}/keys", post(keys))
        .route("/api/cbox/sessions/{id}/prompt", post(prompt))
        .route("/api/cbox/sessions/{id}/{action}", post(action))
        .route("/api/cbox/sessions/{id}/tools/{tool_id}", get(tool))
        .route(USAGE_PATH, get(usage))
        .route("/api/cbox/events", get(events))
        // K8: GET /api/cbox/sessions/{id}/commands
        .merge(super::slash::router_with(state.manager.clone(), state.computer.clone()).layer(axum::middleware::from_fn(pc_reads_need_opt_in)))
        .layer(axum::middleware::from_fn_with_state(state.manager.clone(), in_use))
        .layer(DefaultBodyLimit::max(MAX_BODY))
        .with_state(state)
}

/// `/api/cbox/*`. `enabled = false` → no routes (404). Mount inside the bearer layer.
pub fn router<S: Clone + Send + Sync + 'static>(manager: Arc<Manager>, enabled: bool) -> Router<S> {
    router_with(manager, None, enabled)
}

/// [`router`] with computer sessions (the user's own WezTerm chats) listed and readable.
pub fn router_with<S: Clone + Send + Sync + 'static>(manager: Arc<Manager>, computer: Option<Arc<ComputerManager>>, enabled: bool) -> Router<S> {
    if !enabled {
        return Router::new();
    }
    build(manager, computer, HEARTBEAT)
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::cbox::pty::PtyHost;
    use crate::term::testkit;

    fn manager(dir: &Path) -> Arc<Manager> {
        manager_with(dir, true)
    }

    /// `computer_send` = cbox.json's kill switch for PC-chat writes.
    fn manager_with(dir: &Path, computer_send: bool) -> Arc<Manager> {
        let home = dir.join("home");
        std::fs::create_dir_all(&home).unwrap();
        let mut conf = CboxConf::new(dir.join("cbox"), home, dir.join("no-claude"), dir.join("cfg"), PathBuf::from("pc-agent.exe"));
        conf.max_live = 3;
        // Same switch as the session tests: `CBOX_TEST_ENGINE=v1` runs the route tests (phone rows next
        // to computer rows included) against the v1 rollback path.
        conf.engine = crate::cbox::state::Engine::parse(std::env::var("CBOX_TEST_ENGINE").ok().as_deref()).unwrap();
        conf.computer_send = computer_send;
        Manager::new(conf, PtyHost::new(), Arc::new(|_, _| Ok(())), Arc::new(|_| {}))
    }

    #[test]
    fn settings_python_and_data_dir() {
        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().join("cbox.json");
        let conf = CboxSettings::load(&path).unwrap().conf(Path::new("L"), Path::new("P"), PathBuf::from("x.exe"));
        assert_eq!((conf.data_dir, conf.python, conf.guide), (Path::new("L").join("home-hub"), None, false));
        std::fs::write(&path, r#"{"python_exe": "C:\\Python313\\python.exe"}"#).unwrap();
        let conf = CboxSettings::load(&path).unwrap().conf(Path::new("L"), Path::new("P"), PathBuf::from("x.exe"));
        assert_eq!(conf.python, Some(PathBuf::from(r"C:\Python313\python.exe")));
        assert!(!conf.guide, "no app-added system prompt unless cbox.json opts in");
        std::fs::write(&path, r#"{"session_guide": true}"#).unwrap();
        assert!(CboxSettings::load(&path).unwrap().conf(Path::new("L"), Path::new("P"), PathBuf::from("x.exe")).guide);
        assert!(conf.note, "the tiny note is on by default");
        std::fs::write(&path, r#"{"session_note": false}"#).unwrap();
        assert!(!CboxSettings::load(&path).unwrap().conf(Path::new("L"), Path::new("P"), PathBuf::from("x.exe")).note);
    }

    #[test]
    fn settings_defaults_overrides_and_typos() {
        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().join("cbox.json");
        let s = CboxSettings::load(&path).unwrap();
        assert!(s.enabled());
        let conf = s.conf(Path::new("L"), Path::new("P"), PathBuf::from("x.exe"));
        assert_eq!(conf.root, Path::new("L").join("home-hub").join("cbox"));
        assert_eq!(conf.claude_config_dir, Path::new("P").join(".claude-2"), "the same dir as the user's `c`");
        assert_eq!(conf.claude_exe, Path::new("P").join(".local").join("bin").join("claude.exe"));
        assert_eq!(conf.cwds, vec!["P".to_owned()]);
        std::fs::write(&path, r#"{"max_live": 99, "cwds": ["D:\\work"], "term": {"targets": {"pc": {"enabled": false}}}}"#).unwrap();
        let s = CboxSettings::load(&path).unwrap();
        let conf = s.conf(Path::new("L"), Path::new("P"), PathBuf::from("x.exe"));
        assert_eq!(conf.max_live, 12);
        assert_eq!(conf.cwds, vec![r"D:\work".to_owned()]);
        assert_eq!(s.term.targets["pc"].enabled, Some(false));
        std::fs::write(&path, r#"{"max_liev": 2}"#).unwrap();
        assert!(CboxSettings::load(&path).is_err());
    }

    #[test]
    fn settings_engine_default_v2_v1_rollback_and_typo() {
        use crate::cbox::state::Engine;
        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().join("cbox.json");
        let conf = |p: &Path| CboxSettings::load(p).unwrap().conf(Path::new("L"), Path::new("P"), PathBuf::from("x.exe"));
        assert_eq!(conf(&path).engine, Engine::V2, "no cbox.json = v2");
        std::fs::write(&path, r#"{"engine": "v2"}"#).unwrap();
        assert_eq!(conf(&path).engine, Engine::V2);
        std::fs::write(&path, r#"{"engine": "v1"}"#).unwrap();
        assert_eq!(conf(&path).engine, Engine::V1, "v1 = the 1.8.x rollback");
        std::fs::write(&path, r#"{"engine": "v3"}"#).unwrap();
        let err = CboxSettings::load(&path).unwrap_err();
        assert!(err.contains("engine"), "{err}");
    }

    #[test]
    fn settings_computer_send_default_on_false_and_typo() {
        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().join("cbox.json");
        let conf = |p: &Path| CboxSettings::load(p).unwrap().conf(Path::new("L"), Path::new("P"), PathBuf::from("x.exe"));
        assert!(conf(&path).computer_send, "no cbox.json = remote control on");
        std::fs::write(&path, r#"{"engine": "v2"}"#).unwrap();
        assert!(conf(&path).computer_send, "key absent = on");
        std::fs::write(&path, r#"{"computer_send": false}"#).unwrap();
        assert!(!conf(&path).computer_send);
        std::fs::write(&path, r#"{"computer_send": true}"#).unwrap();
        assert!(conf(&path).computer_send);
        assert!(CboxSettings::load(&path).unwrap().warnings().is_empty());
        // Not a bool: the box still loads (consoles, cwds, everything else kept), only PC writes
        // go off, and the agent log says why.
        for bad in [r#""false""#, r#""no""#, "null", "0", "1"] {
            std::fs::write(&path, format!(r#"{{"computer_send": {bad}, "max_live": 2}}"#)).unwrap();
            let settings = CboxSettings::load(&path).unwrap_or_else(|e| panic!("{bad}: {e}"));
            let c = settings.conf(Path::new("L"), Path::new("P"), PathBuf::from("x.exe"));
            assert!(!c.computer_send, "{bad} fails safe");
            assert_eq!(c.max_live, 2, "{bad}: other settings kept");
            assert!(settings.enabled(), "{bad}: the box stays on");
            assert!(settings.warnings().iter().any(|w| w.contains("computer_send")), "{bad} is logged");
        }
        std::fs::write(&path, r#"{"computer_sned": false}"#).unwrap();
        assert!(CboxSettings::load(&path).is_err(), "typo refused");
    }

    #[test]
    fn settings_prewarm_default_on_false_and_bad_values() {
        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().join("cbox.json");
        let load = |p: &Path| CboxSettings::load(p).unwrap();
        let conf = |s: &CboxSettings| s.conf(Path::new("L"), Path::new("P"), PathBuf::from("x.exe"));
        assert!(conf(&load(&path)).prewarm, "no cbox.json = prewarm on");
        std::fs::write(&path, r#"{"engine": "v2", "computer_send": false}"#).unwrap();
        assert!(conf(&load(&path)).prewarm, "key absent = on");
        std::fs::write(&path, r#"{"prewarm": false}"#).unwrap();
        assert!(!conf(&load(&path)).prewarm);
        std::fs::write(&path, r#"{"prewarm": true}"#).unwrap();
        assert!(conf(&load(&path)).prewarm);
        assert!(!CboxConf::new("r".into(), "h".into(), "c".into(), "d".into(), "x".into()).prewarm, "hand-built confs: off");
        for bad in [r#""false""#, r#""yes""#, "null", "0", "1"] {
            std::fs::write(&path, format!(r#"{{"prewarm": {bad}, "max_live": 2}}"#)).unwrap();
            let settings = CboxSettings::load(&path).unwrap_or_else(|e| panic!("{bad}: {e}"));
            let c = conf(&settings);
            assert!(!c.prewarm, "{bad} fails safe (off)");
            assert_eq!(c.max_live, 2, "{bad}: other settings kept");
            assert!(settings.enabled(), "{bad}: the box stays on");
            assert!(settings.warnings().iter().any(|w| w.contains("prewarm")), "{bad} is logged");
        }
        std::fs::write(&path, r#"{"prewarm": true, "computer_send": true}"#).unwrap();
        assert!(load(&path).warnings().is_empty());
        std::fs::write(&path, r#"{"pre_warm": true}"#).unwrap();
        assert!(CboxSettings::load(&path).is_err(), "typo refused");
    }

    #[tokio::test(flavor = "multi_thread", worker_threads = 2)]
    async fn every_cbox_request_marks_the_app_in_use() {
        let dir = tempfile::tempdir().unwrap();
        let m = manager(dir.path());
        assert_eq!(m.used_at(), 0.0);
        let addr = testkit::serve(router(m.clone(), true)).await;
        assert_eq!(testkit::http(addr, "GET", "/api/cbox/sessions", "").await.0, 200);
        let first = m.used_at();
        assert!(first > 0.0, "a list marks it");
        assert_eq!(testkit::http(addr, "GET", "/api/cbox/sessions/nope", "").await.0, 404);
        assert!(m.used_at() >= first, "any cbox request, a 404 included");
        // Routes outside /api/cbox (or a disabled box) never do.
        let m2 = manager(&dir.path().join("two"));
        let addr = testkit::serve(router(m2.clone(), false)).await;
        assert_eq!(testkit::http(addr, "GET", "/api/cbox/sessions", "").await.0, 404);
        assert_eq!(m2.used_at(), 0.0);
    }

    #[tokio::test(flavor = "multi_thread", worker_threads = 2)]
    async fn routes_shapes_errors_and_disabled() {
        let dir = tempfile::tempdir().unwrap();
        let m = manager(dir.path());
        let addr = testkit::serve(router(m.clone(), false)).await;
        assert_eq!(testkit::http(addr, "GET", "/api/cbox/sessions", "").await.0, 404);
        let addr = testkit::serve(router(m.clone(), true)).await;
        let (status, body) = testkit::http(addr, "GET", "/api/cbox/sessions", "").await;
        assert_eq!(status, 200, "{body}");
        let v: Value = serde_json::from_str(&body).unwrap();
        assert_eq!(v["limits"]["live"], 3);
        assert!(v["sessions"].as_array().unwrap().is_empty());
        assert_eq!(v["cwds"].as_array().unwrap().len(), 1);
        let (status, body) = testkit::http(addr, "POST", "/api/cbox/sessions", "[1]").await;
        assert_eq!((status, body.contains("\"bad_request\"")), (400, true), "{body}");
        let (status, body) = testkit::http(addr, "POST", "/api/cbox/sessions", r#"{"cwd": "/definitely/not"}"#).await;
        assert_eq!((status, body.contains("\"bad_cwd\"")), (400, true), "{body}");
        let id = "aaaaaaaa-0000-4000-8000-000000000001";
        let (status, body) = testkit::http(addr, "GET", &format!("/api/cbox/sessions/{id}"), "").await;
        assert_eq!((status, body.contains("\"not_found\"")), (404, true), "{body}");
        assert_eq!(testkit::http(addr, "GET", &format!("/api/cbox/sessions/{id}?limit=x"), "").await.0, 400);
        assert_eq!(testkit::http(addr, "POST", &format!("/api/cbox/sessions/{id}/close"), "{}").await.0, 404);
        assert_eq!(testkit::http(addr, "POST", &format!("/api/cbox/sessions/{id}/close"), "").await.0, 404);
        assert_eq!(testkit::http(addr, "POST", &format!("/api/cbox/sessions/{id}/explode"), "{}").await.0, 404);
        // End session is a route (an unknown session, not an unknown action).
        let (status, body) = testkit::http(addr, "POST", &format!("/api/cbox/sessions/{id}/end"), "{}").await;
        assert_eq!((status, body.contains("No such action")), (404, false), "{body}");
        let big = format!("{{\"text\": \"{}\"}}", "x".repeat(MAX_BODY + 10));
        assert_eq!(testkit::http(addr, "POST", &format!("/api/cbox/sessions/{id}/send"), &big).await.0, 413);
        // A registry that can't be read: the list is 503 `registry_blocked`, never empty.
        let reg = m.conf.root.join("sessions.json");
        std::fs::create_dir_all(&reg).unwrap();
        m.start();
        let (status, body) = testkit::http(addr, "GET", "/api/cbox/sessions", "").await;
        assert_eq!((status, body.contains("\"registry_blocked\"")), (503, true), "{body}");
    }

    /// A box with one stopped phone session in its registry, and one computer chat running in
    /// the user's WezTerm (fakes: process table, `wezterm cli`, pid file, transcript).
    type WithComputer = (Arc<Manager>, Arc<ComputerManager>, Arc<computer::testkit::FakeProcs>, Arc<computer::testkit::FakeCli>, PathBuf);

    fn with_computer(dir: &Path) -> WithComputer {
        with_computer_send(dir, true)
    }

    fn with_computer_send(dir: &Path, computer_send: bool) -> WithComputer {
        use crate::cbox::computer::testkit as ck;
        let m = manager_with(dir, computer_send);
        std::fs::create_dir_all(&m.conf.root).unwrap();
        std::fs::write(
            m.conf.root.join("sessions.json"),
            json!({"version": 1, "sessions": [{"id": PHONE, "title": "phone chat", "cwd": "C:\\x", "state": "stopped", "created": 1.0}]}).to_string(),
        )
        .unwrap();
        m.start();
        let home = ck::home().keep();
        let procs = ck::FakeProcs::wezterm();
        procs.chat(30852, 5000);
        ck::pidfile(&home, 30852, PC_SID, 5000, json!({}));
        ck::append(&home, PC_SID, &[ck::user(PC_SID, "hello pc", "2026-11-23T03:00:00.000Z"), ck::title(PC_SID, "Home Hub fixes"),
                                    ck::assistant(PC_SID, "hi from pc", "2026-11-23T03:00:05.000Z")]);
        let cli = Arc::new(ck::FakeCli::default());
        cli.panes(&[(1, "✳ Home Hub fixes")]);
        let pc = ck::manager(&home, procs.clone(), cli.clone(), std::collections::HashSet::new(), m.bus.clone());
        (m, pc, procs, cli, home)
    }

    const PHONE: &str = "aaaaaaaa-0000-4000-8000-0000000000aa";
    const PC_SID: &str = "92fbf4a6-4538-45f2-8b0f-23d031b0ea06";

    /// 1.9.0 review round 3 (P1): a PC quick key's `card_rev` reaches the computer chat: another
    /// revision, one that is not a number, or none (an answer key) is 409 `stale_prompt` with
    /// nothing pressed; the live card's goes.
    #[tokio::test(flavor = "multi_thread", worker_threads = 2)]
    async fn computer_quick_keys_carry_the_card_revision() {
        use crate::cbox::computer::testkit as ck;
        let dir = tempfile::tempdir().unwrap();
        let (m, pc, _procs, cli, home) = with_computer(dir.path());
        let addr = testkit::serve(router_with(m.clone(), Some(pc.clone()), true)).await;
        cli.set_text(1, &ck::tall_dialog("a"));
        ck::pidfile(&home, 30852, PC_SID, 5000, json!({"status": "busy", "waitingFor": "approve Bash"}));
        pc.tick();
        let id = format!("pc-{PC_SID}");
        let s = pc.get(&id).unwrap();
        assert_eq!((s["state"].as_str(), s["prompt"]["clipped"].as_bool()), (Some("waiting"), Some(true)), "{s}");
        let rev = s["prompt"]["revision"].as_u64().unwrap();
        let keys = format!("/api/cbox/sessions/{id}/keys");
        for body in [json!({"keys": ["Down"], "card_rev": rev + 1}), json!({"keys": ["Down"], "card_rev": "x"}), json!({"keys": ["Down"]})] {
            let (status, reply) = testkit::http(addr, "POST", &keys, &body.to_string()).await;
            assert_eq!((status, reply.contains("\"stale_prompt\"")), (409, true), "{body}: {reply}");
        }
        assert!(!cli.wrote(), "nothing pressed");
        let (status, reply) = testkit::http(addr, "POST", &keys, &json!({"keys": ["Down"], "card_rev": rev}).to_string()).await;
        assert_eq!(status, 200, "{reply}");
        assert_eq!(cli.writes().1, vec![b"\x1b[B".to_vec()]);
        let _ = std::fs::remove_dir_all(home);
    }

    /// Plan 4.1: one tool call in full, from that chat's own transcript only: a PC chat needs
    /// `?computer=1`; an unknown session, an unknown call or a malformed id is a 404.
    #[tokio::test(flavor = "multi_thread", worker_threads = 2)]
    async fn tool_route_serves_one_call_of_the_chats_transcript() {
        use crate::cbox::computer::testkit as ck;
        let dir = tempfile::tempdir().unwrap();
        let (m, pc, _procs, _cli, home) = with_computer(dir.path());
        ck::append(&home, PC_SID, &[
            json!({"type": "assistant", "uuid": "a9", "sessionId": PC_SID, "timestamp": "2026-11-23T03:00:06.000Z",
                   "message": {"id": "m9", "role": "assistant", "content": [{"type": "tool_use", "id": "toolu_01Q", "name": "PowerShell", "input": {"command": "Get-Date"}}]}}),
            json!({"type": "user", "uuid": "r9", "sessionId": PC_SID, "timestamp": "2026-11-23T03:00:07.000Z",
                   "message": {"role": "user", "content": [{"type": "tool_result", "tool_use_id": "toolu_01Q", "content": "Monday, 23 November"}]}}),
        ]);
        pc.tick();
        let addr = testkit::serve(router_with(m.clone(), Some(pc.clone()), true)).await;
        let id = format!("pc-{PC_SID}");
        let (status, body) = testkit::http(addr, "GET", &format!("/api/cbox/sessions/{id}/tools/toolu_01Q?computer=1"), "").await;
        assert_eq!(status, 200, "{body}");
        let v: Value = serde_json::from_str(&body).unwrap();
        assert_eq!((v["status"].as_str(), v["output"].as_str(), v["label"].as_str()), (Some("ok"), Some("Monday, 23 November"), Some("PowerShell")));
        assert_eq!(testkit::http(addr, "GET", &format!("/api/cbox/sessions/{id}/tools/toolu_01Q"), "").await.0, 404, "PC chats need the opt-in");
        assert_eq!(testkit::http(addr, "GET", &format!("/api/cbox/sessions/{id}/tools/toolu_nope?computer=1"), "").await.0, 404);
        assert_eq!(testkit::http(addr, "GET", &format!("/api/cbox/sessions/{id}/tools/..%2F..%2Fx?computer=1"), "").await.0, 404);
        assert_eq!(testkit::http(addr, "GET", &format!("/api/cbox/sessions/{PHONE}/tools/toolu_01Q"), "").await.0, 404, "another chat's call");
        assert_eq!(testkit::http(addr, "GET", "/api/cbox/sessions/nope/tools/toolu_01Q", "").await.0, 404);
        let _ = std::fs::remove_dir_all(home);
    }

    /// `GET /api/cbox/usage`: the account block and one diag per listed chat that has a line file,
    /// keyed by the id the app uses (a phone chat by its Claude sid, a PC chat as `pc-<sid>`).
    #[tokio::test(flavor = "multi_thread", worker_threads = 2)]
    async fn usage_route_maps_line_files_to_chat_ids() {
        use crate::cbox::computer::testkit as ck;
        const PHONE_SID: &str = "5d1a8c2e-0000-4000-8000-00000000beef";
        let dir = tempfile::tempdir().unwrap();
        let m = manager(dir.path());
        std::fs::create_dir_all(&m.conf.root).unwrap();
        std::fs::write(
            m.conf.root.join("sessions.json"),
            json!({"version": 1, "sessions": [
                {"id": PHONE, "sid": PHONE_SID, "title": "phone chat", "cwd": "C:\\x", "state": "stopped", "created": 1.0},
                {"id": "cb-nosid", "title": "fresh", "cwd": "C:\\x", "state": "stopped", "created": 2.0}]})
            .to_string(),
        )
        .unwrap();
        m.start();
        let home = ck::home().keep();
        let procs = ck::FakeProcs::wezterm();
        procs.chat(30852, 5000);
        ck::pidfile(&home, 30852, PC_SID, 5000, json!({}));
        ck::append(&home, PC_SID, &[ck::user(PC_SID, "hello pc", "2026-11-23T03:00:00.000Z")]);
        let cli = Arc::new(ck::FakeCli::default());
        cli.panes(&[(1, "✳ pc chat")]);
        let pc = ck::manager(&home, procs, cli, std::collections::HashSet::new(), m.bus.clone());
        pc.tick();
        // The Claude home: a reading, and line files for both chats plus one for no listed chat.
        let claude = dir.path().join("claude-home");
        let lines = crate::cbox::usage::line_dir(&claude);
        std::fs::create_dir_all(&lines).unwrap();
        std::fs::create_dir_all(claude.join(".claude-2")).unwrap();
        std::fs::write(claude.join(".claude-2/rate-limits.json"), r#"{"at": 1796071486.1, "seven_day": {"used_percentage": 88, "resets_at": 1796079600}}"#).unwrap();
        for (sid, usd) in [(PHONE_SID, 1.0), (PC_SID, 2.0), ("0f0f0f0f-0000-4000-8000-000000000000", 3.0)] {
            std::fs::write(lines.join(format!("{sid}.json")), json!({"at": 1.0, "profile": ".claude-2", "model": "Opus 5.5", "cost": {"usd": usd}}).to_string()).unwrap();
        }
        // SAFETY: the only test that sets it, and only `/api/cbox/usage` reads it.
        unsafe { std::env::set_var("HOME_HUB_CLAUDE_HOME", &claude) };
        let addr = testkit::serve(router_with(m.clone(), Some(pc.clone()), true)).await;
        let (status, body) = testkit::http(addr, "GET", "/api/cbox/usage", "").await;
        assert_eq!(status, 200, "{body}");
        let v: Value = serde_json::from_str(&body).unwrap();
        assert_eq!((v["v"].as_i64(), v["account"]["profile"].as_str()), (Some(1), Some(".claude-2")));
        assert_eq!(v["account"]["seven_day"], json!({"pct": 88, "resets_at": 1796079600}));
        let mut keys: Vec<&String> = v["sessions"].as_object().unwrap().keys().collect();
        keys.sort();
        let pc_id = format!("pc-{PC_SID}");
        let mut want = vec![PHONE.to_owned(), pc_id.clone()];
        want.sort();
        assert_eq!(keys, want.iter().collect::<Vec<_>>(), "{body}");
        assert_eq!((v["sessions"][PHONE]["cost"]["usd"].as_f64(), v["sessions"][&pc_id]["cost"]["usd"].as_f64()), (Some(1.0), Some(2.0)));
        assert_eq!(v["sessions"][PHONE]["cost"]["pts"], Value::Null, "no usage-cache.json: points unknown");
        let _ = std::fs::remove_dir_all(home);
    }

    #[tokio::test(flavor = "multi_thread", worker_threads = 2)]
    async fn computer_sessions_are_listed_readable_and_remote_controlled() {
        let dir = tempfile::tempdir().unwrap();
        let (m, pc, procs, cli, home) = with_computer(dir.path());
        let addr = testkit::serve(router_with(m.clone(), Some(pc.clone()), true)).await;
        // List: the phone session in its 1.8.2 shape + `source`, then the computer chat.
        let (status, body) = testkit::http(addr, "GET", "/api/cbox/sessions?computer=1", "").await;
        assert_eq!(status, 200, "{body}");
        let v: Value = serde_json::from_str(&body).unwrap();
        let list = v["sessions"].as_array().unwrap();
        assert_eq!(list.len(), 2, "{body}");
        let mut phone_row = list[0].clone();
        assert_eq!(phone_row["source"], "phone");
        phone_row.as_object_mut().unwrap().remove("source");
        assert_eq!(phone_row, m.sessions(false).unwrap()[0], "phone rows unchanged except `source`");
        assert_eq!(v["computer_send"], true, "remote control on by default");
        let id = format!("pc-{PC_SID}");
        let row = &list[1];
        assert_eq!((row["id"].as_str(), row["source"].as_str(), row["attach"].as_str()), (Some(id.as_str()), Some("computer"), Some("ok")));
        assert_eq!((row["title"].as_str(), row["state"].as_str()), (Some("Home Hub fixes"), Some("idle")));
        assert_eq!(row["cwd"], computer::testkit::CWD);
        for key in ["sid", "sids", "created", "last_active", "epoch", "prompt", "window", "agents_running"] {
            assert!(row.get(key).is_some(), "computer row has {key}: {row}");
        }
        // Open: the chat screen's snapshot comes from the transcript.
        let (status, body) = testkit::http(addr, "GET", &format!("/api/cbox/sessions/{id}?computer=1"), "").await;
        assert_eq!(status, 200, "{body}");
        let snap: Value = serde_json::from_str(&body).unwrap();
        let texts: Vec<&str> = snap["messages"].as_array().unwrap().iter().map(|m| m["text"].as_str().unwrap()).collect();
        assert_eq!(texts, ["hello pc", "hi from pc"]);
        assert_eq!((snap["session"]["source"].as_str(), snap["has_more"].as_bool()), (Some("computer"), Some(false)));
        assert!(snap["tree"].as_array().unwrap().is_empty() && snap["cursor"].is_string() && snap["epoch"].is_u64(), "{snap}");
        let (_, body) = testkit::http(addr, "GET", &format!("/api/cbox/sessions/{id}?limit=1&computer=1"), "").await;
        let page: Value = serde_json::from_str(&body).unwrap();
        assert_eq!((page["messages"].as_array().unwrap().len(), page["has_more"].as_bool()), (1, Some(true)), "{page}");
        // The phone session's snapshot carries `source: phone`.
        let (status, body) = testkit::http(addr, "GET", &format!("/api/cbox/sessions/{PHONE}?computer=1"), "").await;
        assert_eq!(status, 200, "{body}");
        assert_eq!(serde_json::from_str::<Value>(&body).unwrap()["session"]["source"], "phone");
        // Never offered for a PC chat: end, close, show, resume, rename.
        for (method, path, body) in [("POST", "end", "{}"), ("POST", "close", ""), ("POST", "show", "{}"), ("POST", "resume", "{}")] {
            let (status, reply) = testkit::http(addr, method, &format!("/api/cbox/sessions/{id}/{path}"), body).await;
            assert_eq!((status, reply.contains(&format!("\"{}\"", computer::NOT_SUPPORTED))), (409, true), "{path}: {reply}");
        }
        let (status, reply) = testkit::http(addr, "PATCH", &format!("/api/cbox/sessions/{id}"), r#"{"title": "x"}"#).await;
        assert_eq!((status, reply.contains(computer::NOT_SUPPORTED)), (409, true), "{reply}");
        // Remote control writes, refused while they make no sense (Claude idle, no card).
        computer::testkit::sim(&cli, 1, &home, PC_SID, computer::testkit::Sim::default());
        for (path, body, want, code) in [
            ("keys", r#"{"keys": ["esc"]}"#, 400, "bad_key"),
            ("keys", r#"{"keys": ["Enter"]}"#, 409, computer::NOT_WAITING),
            ("prompt", r#"{"revision": 1, "option_id": "1"}"#, 409, "stale_prompt"),
            ("interrupt", "{}", 409, computer::PC_IDLE),
        ] {
            let (status, reply) = testkit::http(addr, "POST", &format!("/api/cbox/sessions/{id}/{path}"), body).await;
            assert_eq!(status, want, "{path}: {reply}");
            assert!(reply.contains(&format!("\"{code}\"")), "{path}: {reply}");
        }
        assert!(!cli.wrote(), "nothing was sent to a pane yet");
        // the user's draft in the box: 409 pc_draft. Empty box: 202, queued, then delivered.
        cli.set_text(1, &computer::testkit::claude_screen("the user typing"));
        let (status, reply) = testkit::http(addr, "POST", &format!("/api/cbox/sessions/{id}/send"), r#"{"text": "hi", "client_id": "k1"}"#).await;
        assert_eq!((status, reply.contains("\"pc_draft\"")), (409, true), "{reply}");
        assert!(!cli.wrote());
        cli.set_text(1, &computer::testkit::claude_screen(""));
        let (status, reply) = testkit::http(addr, "POST", &format!("/api/cbox/sessions/{id}/send"), r#"{"text": "hi from the phone", "client_id": "k1"}"#).await;
        assert_eq!(status, 202, "{reply}");
        let v: Value = serde_json::from_str(&reply).unwrap();
        assert_eq!((v["message"]["client_id"].as_str(), v["message"]["delivery"].as_str()), (Some("k1"), Some("pending")), "{v}");
        let end = std::time::Instant::now() + Duration::from_secs(20);
        loop {
            let (_, body) = testkit::http(addr, "GET", &format!("/api/cbox/sessions/{id}?computer=1"), "").await;
            let snap: Value = serde_json::from_str(&body).unwrap();
            let row = snap["messages"].as_array().unwrap().iter().find(|m| m["client_id"] == "k1").cloned().unwrap_or_default();
            if row["delivery"] == "delivered" {
                assert_eq!(row["text"], "hi from the phone");
                break;
            }
            assert!(std::time::Instant::now() < end, "never delivered: {body}");
            tokio::time::sleep(Duration::from_millis(50)).await;
        }
        assert_eq!(cli.writes().0, ["hi from the phone"], "typed once");
        // Slash commands for a PC chat: the list for its cwd; an unknown pc- id: empty, never 404.
        let (status, body) = testkit::http(addr, "GET", &format!("/api/cbox/sessions/{id}/commands?computer=1"), "").await;
        assert_eq!(status, 200, "{body}");
        let v: Value = serde_json::from_str(&body).unwrap();
        assert!(!v["commands"].as_array().unwrap().is_empty() && v["cwd"] == computer::testkit::CWD, "{v}");
        let (status, body) = testkit::http(addr, "GET", "/api/cbox/sessions/pc-unknown/commands?computer=1", "").await;
        assert_eq!(status, 200, "{body}");
        assert!(serde_json::from_str::<Value>(&body).unwrap()["commands"].as_array().unwrap().is_empty());
        // The chat's process exits: it leaves the list and its id is gone.
        procs.remove(30852);
        pc.tick();
        let (_, body) = testkit::http(addr, "GET", "/api/cbox/sessions?computer=1", "").await;
        let v: Value = serde_json::from_str(&body).unwrap();
        assert_eq!(v["sessions"].as_array().unwrap().len(), 1, "{body}");
        assert_eq!(testkit::http(addr, "GET", &format!("/api/cbox/sessions/{id}?computer=1"), "").await.0, 404);
        let _ = std::fs::remove_dir_all(home);
    }

    #[tokio::test(flavor = "multi_thread", worker_threads = 2)]
    async fn computer_send_off_refuses_every_pc_write_and_never_runs_wezterm() {
        let dir = tempfile::tempdir().unwrap();
        let (m, pc, _procs, cli, home) = with_computer_send(dir.path(), false);
        let addr = testkit::serve(router_with(m.clone(), Some(pc.clone()), true)).await;
        // Reads stay: the PC chat is listed and opens; the list says remote control is off.
        let (status, body) = testkit::http(addr, "GET", "/api/cbox/sessions?computer=1", "").await;
        assert_eq!(status, 200, "{body}");
        let v: Value = serde_json::from_str(&body).unwrap();
        assert_eq!(v["computer_send"], false, "{v}");
        let id = format!("pc-{PC_SID}");
        assert!(v["sessions"].as_array().unwrap().iter().any(|s| s["id"] == id.as_str()), "{body}");
        assert_eq!(testkit::http(addr, "GET", &format!("/api/cbox/sessions/{id}?computer=1"), "").await.0, 200);
        assert_eq!(testkit::http(addr, "GET", &format!("/api/cbox/sessions/{id}/commands?computer=1"), "").await.0, 200);
        // An empty box and a waiting chat: everything a write would need, yet nothing runs.
        computer::testkit::sim(&cli, 1, &home, PC_SID, computer::testkit::Sim::default());
        cli.set_text(1, &computer::testkit::claude_screen(""));
        let calls = cli.calls.lock().unwrap().len();
        for (path, body) in [
            ("send", r#"{"text": "hi", "client_id": "k1"}"#),
            ("keys", r#"{"keys": ["Enter"]}"#),
            ("prompt", r#"{"revision": 1, "option_id": "1"}"#),
            ("interrupt", "{}"),
        ] {
            let (status, reply) = testkit::http(addr, "POST", &format!("/api/cbox/sessions/{id}/{path}"), body).await;
            assert_eq!(status, 409, "{path}: {reply}");
            let reply: Value = serde_json::from_str(&reply).unwrap();
            assert_eq!(reply["error"], SEND_OFF, "{path}: {reply}");
            assert!(reply["message"].as_str().is_some_and(|t| !t.is_empty()), "{reply}");
        }
        assert_eq!(cli.calls.lock().unwrap().len(), calls, "wezterm cli never invoked by a refused write");
        assert!(!cli.wrote(), "nothing typed");
        // Phone sessions are not affected by the switch.
        let (_, reply) = testkit::http(addr, "POST", &format!("/api/cbox/sessions/{PHONE}/keys"), r#"{"keys": ["Enter"]}"#).await;
        assert!(!reply.contains(SEND_OFF), "{reply}");
        let _ = std::fs::remove_dir_all(home);
    }

    #[tokio::test(flavor = "multi_thread", worker_threads = 2)]
    async fn old_apps_never_see_computer_sessions_in_the_list_or_the_events() {
        let dir = tempfile::tempdir().unwrap();
        let (m, pc, _procs, _cli, home) = with_computer(dir.path());
        let addr = testkit::serve(router_with(m.clone(), Some(pc.clone()), true)).await;
        let start = m.bus.since(None).1;
        pc.tick();
        m.bus.publish("status", json!({"session_id": PHONE, "state": "stopped"}));
        // 1.8.2 app (no opt-in): the exact 1.8.2 list, the phone event, no pc- anything, no discovery.
        let (status, body) = testkit::http(addr, "GET", "/api/cbox/sessions", "").await;
        assert_eq!(status, 200, "{body}");
        let v: Value = serde_json::from_str(&body).unwrap();
        assert_eq!(v["sessions"].as_array().unwrap().len(), 1, "{body}");
        assert!(!body.contains("pc-"), "{body}");
        assert_eq!(v["sessions"][0], m.sessions(false).unwrap()[0], "rows exactly as 1.8.2 (no `source`)");
        let keys: Vec<&str> = v.as_object().unwrap().keys().map(String::as_str).collect();
        assert_eq!(keys, ["cwds", "limits", "now", "sessions", "viewer_available"], "top level exactly as 1.8.2");
        // Nor can it read a PC chat it learned about some other way.
        let id = format!("pc-{PC_SID}");
        let (status, reply) = testkit::http(addr, "GET", &format!("/api/cbox/sessions/{id}"), "").await;
        assert_eq!((status, reply.contains("not_found")), (404, true), "{reply}");
        let (status, reply) = testkit::http(addr, "GET", &format!("/api/cbox/sessions/{id}/commands"), "").await;
        assert_eq!((status, reply.contains(computer::testkit::CWD)), (404, false), "{reply}");
        let (status, body) = testkit::http(addr, "GET", &format!("/api/cbox/sessions/{PHONE}"), "").await;
        assert_eq!(status, 200, "{body}");
        assert!(serde_json::from_str::<Value>(&body).unwrap()["session"].get("source").is_none(), "{body}");
        let (_, events) = testkit::stream(addr, &format!("/api/cbox/events?after={start}"), Duration::from_millis(300)).await;
        assert!(events.contains(PHONE), "{events}");
        assert!(!events.contains("pc-"), "{events}");
        assert!(!pc.active(), "an old app keeps discovery off");
        // 1.9.0 app (`?computer=1`): both.
        let (_, body) = testkit::http(addr, "GET", "/api/cbox/sessions?computer=1", "").await;
        assert!(body.contains(&format!("pc-{PC_SID}")), "{body}");
        assert_eq!(testkit::http(addr, "GET", &format!("/api/cbox/sessions/{id}?computer=1"), "").await.0, 200);
        assert_eq!(testkit::http(addr, "GET", &format!("/api/cbox/sessions/{id}/commands?computer=1"), "").await.0, 200);
        let (_, body) = testkit::http(addr, "GET", "/api/cbox/sessions?archived=1&computer=1", "").await;
        assert!(!body.contains("pc-"), "history never lists running PC chats: {body}");
        let (_, events) = testkit::stream(addr, &format!("/api/cbox/events?after={start}&computer=1"), Duration::from_millis(300)).await;
        assert!(events.contains(&format!("pc-{PC_SID}")) && events.contains(PHONE), "{events}");
        let _ = std::fs::remove_dir_all(home);
    }

    #[tokio::test(flavor = "multi_thread", worker_threads = 2)]
    async fn a_burst_of_pc_events_never_pushes_an_old_apps_phone_events_out() {
        let dir = tempfile::tempdir().unwrap();
        let (m, pc, _procs, _cli, home) = with_computer(dir.path());
        let addr = testkit::serve(router_with(m.clone(), Some(pc.clone()), true)).await;
        // The old app's cursor comes from a snapshot (a bus cursor), then it goes away.
        let (_, body) = testkit::http(addr, "GET", &format!("/api/cbox/sessions/{PHONE}"), "").await;
        let start = serde_json::from_str::<Value>(&body).unwrap()["cursor"].as_str().unwrap().to_owned();
        m.bus.publish("status", json!({"session_id": PHONE, "state": "stopped", "epoch": 77}));
        // More PC events than the shared ring holds, at a realistic (non-instant) pace.
        let n = crate::cbox::sessions::RING + 200;
        for i in 0..n {
            m.bus.publish("status", json!({"session_id": format!("pc-{PC_SID}"), "state": "idle", "epoch": i}));
            if i % 100 == 99 {
                tokio::time::sleep(Duration::from_millis(5)).await;
            }
        }
        tokio::time::sleep(Duration::from_millis(50)).await;
        // The shared ring lost the phone event: a 1.9.0 app on that cursor resets.
        let (_, events) = testkit::stream(addr, &format!("/api/cbox/events?after={start}&computer=1"), Duration::from_millis(300)).await;
        assert!(events.contains("event: reset"), "the shared ring overflowed: {}", &events[..events.len().min(400)]);
        // The old app resumes with its phone event, no reset, no PC traffic.
        let (_, events) = testkit::stream(addr, &format!("/api/cbox/events?after={start}"), Duration::from_millis(300)).await;
        assert!(!events.contains("event: reset"), "{events}");
        assert!(events.contains(PHONE) && events.contains("\"epoch\":77"), "{events}");
        assert!(!events.contains("pc-"), "{events}");
        // Its new cursor keeps working after more traffic of both kinds.
        let now = events.lines().filter_map(|l| l.strip_prefix("id: ")).last().unwrap().to_owned();
        m.bus.publish("status", json!({"session_id": format!("pc-{PC_SID}"), "state": "busy"}));
        m.bus.publish("status", json!({"session_id": PHONE, "state": "idle", "epoch": 78}));
        let (_, events) = testkit::stream(addr, &format!("/api/cbox/events?after={now}"), Duration::from_millis(300)).await;
        assert!(!events.contains("event: reset") && events.contains("\"epoch\":78") && !events.contains("\"epoch\":77"), "{events}");
        // An unknown cursor still resets.
        let (_, events) = testkit::stream(addr, "/api/cbox/events?after=dead-1", Duration::from_millis(200)).await;
        assert!(events.contains("event: reset"), "{events}");
        let _ = std::fs::remove_dir_all(home);
    }

    /// Round 3 (routes.rs:479): PC events published faster than any task could keep up (here: on
    /// a one-thread runtime, with no await in between) still never push an old app's phone event
    /// out: the phone ring is appended to as each event is published, not by a feeder.
    #[tokio::test]
    async fn a_pc_burst_with_no_pause_still_leaves_the_phone_history_whole() {
        let dir = tempfile::tempdir().unwrap();
        let (m, pc, _procs, _cli, home) = with_computer(dir.path());
        let addr = testkit::serve(router_with(m.clone(), Some(pc.clone()), true)).await;
        let start = m.bus.since(None).1;
        m.bus.publish("status", json!({"session_id": PHONE, "state": "stopped", "epoch": 77}));
        for i in 0..crate::cbox::sessions::RING + 200 {
            m.bus.publish("status", json!({"session_id": format!("pc-{PC_SID}"), "state": "idle", "epoch": i}));
        }
        m.bus.publish("status", json!({"session_id": PHONE, "state": "idle", "epoch": 78}));
        let (_, events) = testkit::stream(addr, &format!("/api/cbox/events?after={start}"), Duration::from_millis(300)).await;
        assert!(!events.contains("event: reset"), "{}", &events[..events.len().min(400)]);
        assert!(events.contains("\"epoch\":77") && events.contains("\"epoch\":78") && !events.contains("pc-"), "{events}");
        let _ = std::fs::remove_dir_all(home);
    }

    /// Round 3 (routes.rs:222): the `/commands` opt-in is checked on the id the handler reads
    /// (percent-decoded), so an encoded `pc-` id is not a way around it.
    #[tokio::test(flavor = "multi_thread", worker_threads = 2)]
    async fn an_encoded_pc_id_still_needs_the_opt_in_for_commands() {
        let dir = tempfile::tempdir().unwrap();
        let (m, pc, _procs, _cli, home) = with_computer(dir.path());
        let addr = testkit::serve(router_with(m.clone(), Some(pc.clone()), true)).await;
        pc.tick();
        for id in [format!("pc%2D{PC_SID}"), format!("%70c-{PC_SID}"), format!("pc-{PC_SID}")] {
            let (status, reply) = testkit::http(addr, "GET", &format!("/api/cbox/sessions/{id}/commands"), "").await;
            assert_eq!(status, 404, "{id}: {reply}");
            let (status, reply) = testkit::http(addr, "GET", &format!("/api/cbox/sessions/{id}/commands?computer=1"), "").await;
            assert_eq!((status, serde_json::from_str::<Value>(&reply).unwrap()["cwd"] == computer::testkit::CWD), (200, true), "{id}: {reply}");
        }
        let _ = std::fs::remove_dir_all(home);
    }

    /// `wezterm cli` that answers like [`computer::testkit::FakeCli`], after `delay`.
    struct SlowCli {
        inner: Arc<computer::testkit::FakeCli>,
        delay: std::sync::Mutex<Duration>,
    }

    impl crate::cbox::wezpane::CliRunner for SlowCli {
        fn run(&self, socket: &Path, args: &[&str]) -> Result<String, String> {
            std::thread::sleep(*self.delay.lock().unwrap());
            self.inner.run(socket, args)
        }
    }

    #[tokio::test(flavor = "multi_thread", worker_threads = 2)]
    async fn a_slow_discovery_never_holds_the_list() {
        let dir = tempfile::tempdir().unwrap();
        let (m, _, procs, cli, home) = with_computer(dir.path());
        let slow = Arc::new(SlowCli { inner: cli, delay: std::sync::Mutex::new(Duration::ZERO) });
        let pc = ComputerManager::new(home.clone(), procs, slow.clone(), Arc::new(std::collections::HashSet::new), m.bus.clone());
        let addr = testkit::serve(router_with(m.clone(), Some(pc.clone()), true)).await;
        // The first list waits (briefly) for the first pass.
        let (_, body) = testkit::http(addr, "GET", "/api/cbox/sessions?computer=1", "").await;
        assert!(body.contains(&format!("pc-{PC_SID}")), "{body}");
        let passes = pc.passes();
        assert_eq!(passes, 1);
        // The cache goes stale and every wezterm call turns slow: the list still answers at once
        // with the cached rows, phone rows included; two lists start one background pass.
        tokio::time::sleep(Duration::from_millis(3100)).await;
        *slow.delay.lock().unwrap() = Duration::from_millis(1500);
        let started = std::time::Instant::now();
        for _ in 0..2 {
            let (status, body) = testkit::http(addr, "GET", "/api/cbox/sessions?computer=1", "").await;
            assert_eq!(status, 200, "{body}");
            assert!(body.contains(&format!("pc-{PC_SID}")) && body.contains(PHONE), "cached rows served: {body}");
        }
        assert!(started.elapsed() < Duration::from_millis(1000), "list waited for discovery: {:?}", started.elapsed());
        let end = std::time::Instant::now() + Duration::from_secs(15);
        while pc.passes() == passes {
            assert!(std::time::Instant::now() < end, "background pass never finished");
            tokio::time::sleep(Duration::from_millis(50)).await;
        }
        tokio::time::sleep(Duration::from_millis(300)).await;
        assert_eq!(pc.passes(), passes + 1, "single-flight: one pass, not one per list");
        let _ = std::fs::remove_dir_all(home);
    }

    // the user 12-03, sync after opening/closing chats on the PC: discovery pauses with no app client,
    // so the first list after a pause served rows as old as the pause (a closed chat still listed
    // as live and sendable). That list waits for a fresh pass, like the very first one.
    #[tokio::test(flavor = "multi_thread", worker_threads = 2)]
    async fn the_first_list_after_a_pause_never_shows_a_pc_chat_closed_meanwhile() {
        let dir = tempfile::tempdir().unwrap();
        let (m, _, procs, cli, home) = with_computer(dir.path());
        let slow = Arc::new(SlowCli { inner: cli, delay: std::sync::Mutex::new(Duration::ZERO) });
        let pc = ComputerManager::new(home.clone(), procs.clone(), slow.clone(), Arc::new(std::collections::HashSet::new), m.bus.clone());
        let addr = testkit::serve(router_with(m.clone(), Some(pc.clone()), true)).await;
        let (_, body) = testkit::http(addr, "GET", "/api/cbox/sessions?computer=1", "").await;
        assert!(body.contains(&format!("pc-{PC_SID}")), "{body}");
        // The app goes away; the user closes the chat on the PC; the app comes back after the pause.
        procs.remove(30852);
        pc.age_last_pass(computer::ACTIVE_FOR);
        *slow.delay.lock().unwrap() = Duration::from_millis(150);
        let (status, body) = testkit::http(addr, "GET", "/api/cbox/sessions?computer=1", "").await;
        assert_eq!(status, 200, "{body}");
        assert!(!body.contains(&format!("pc-{PC_SID}")) && body.contains(PHONE), "the closed chat was listed: {body}");
        let _ = std::fs::remove_dir_all(home);
    }

    #[tokio::test(flavor = "multi_thread", worker_threads = 2)]
    async fn a_usage_read_alone_never_keeps_the_spare_running() {
        let dir = tempfile::tempdir().unwrap();
        let m = manager(dir.path());
        let addr = testkit::serve(router(m.clone(), true)).await;
        let _ = testkit::http(addr, "GET", "/api/cbox/usage", "").await;
        assert_eq!(m.used_at(), 0.0, "the app's background usage check is no sign of the Claude screen");
        assert_eq!(testkit::http(addr, "GET", "/api/cbox/sessions", "").await.0, 200);
        assert!(m.used_at() > 0.0, "a list still is");
    }

    #[tokio::test(flavor = "multi_thread", worker_threads = 2)]
    async fn discovery_runs_only_while_an_app_client_is_active() {
        let dir = tempfile::tempdir().unwrap();
        let (m, pc, procs, _cli, home) = with_computer(dir.path());
        let addr = testkit::serve(router_with(m.clone(), Some(pc.clone()), true)).await;
        assert!(!pc.maybe_tick(), "no client yet: the loop does nothing");
        assert_eq!((pc.passes(), procs.calls.load(std::sync::atomic::Ordering::SeqCst)), (0, 0));
        // An event stream counts as a client.
        let _ = testkit::stream(addr, "/api/cbox/events?computer=1", Duration::from_millis(100)).await;
        assert!(pc.active());
        assert!(pc.maybe_tick());
        assert_eq!(pc.passes(), 1);
        let _ = std::fs::remove_dir_all(home);
    }

    #[test]
    fn computer_ids_without_a_computer_manager_are_unknown() {
        let rt = tokio::runtime::Builder::new_multi_thread().worker_threads(1).enable_all().build().unwrap();
        rt.block_on(async {
            let dir = tempfile::tempdir().unwrap();
            let addr = testkit::serve(router(manager(dir.path()), true)).await;
            assert_eq!(testkit::http(addr, "GET", &format!("/api/cbox/sessions/pc-{PC_SID}"), "").await.0, 404);
            assert_eq!(testkit::http(addr, "POST", &format!("/api/cbox/sessions/pc-{PC_SID}/send"), r#"{"text":"x"}"#).await.0, 404);
        });
    }

    /// Live, read-only check on pc (`cargo test live_comp_computer -- --ignored --nocapture`):
    /// the real process table and `wezterm cli --no-auto-start` (list/get-text only) behind a
    /// test server on 127.0.0.1; GETs only. Prints counts and states, never chat text.
    #[tokio::test(flavor = "multi_thread", worker_threads = 2)]
    #[ignore]
    async fn live_comp_computer() {
        let dir = tempfile::tempdir().unwrap();
        let m = manager(dir.path());
        let home = PathBuf::from(std::env::var_os(if cfg!(windows) { "USERPROFILE" } else { "HOME" }).unwrap());
        let pc = ComputerManager::new(
            home,
            Arc::new(crate::cbox::pidfile::SystemProcs),
            Arc::new(crate::cbox::wezpane::RealCli::default()),
            Arc::new(std::collections::HashSet::new),
            m.bus.clone(),
        );
        let addr = testkit::serve(router_with(m.clone(), Some(pc.clone()), true)).await;
        let (status, body) = testkit::http(addr, "GET", "/api/cbox/sessions?computer=1", "").await;
        println!("LIVE list status={status}");
        let v: Value = serde_json::from_str(&body).unwrap();
        let list = v["sessions"].as_array().cloned().unwrap_or_default();
        println!("LIVE computer sessions: {}", list.iter().filter(|s| s["source"] == "computer").count());
        for s in list.iter().filter(|s| s["source"] == "computer") {
            let id = s["id"].as_str().unwrap();
            let (st, snap) = testkit::http(addr, "GET", &format!("/api/cbox/sessions/{id}?limit=500&computer=1"), "").await;
            let snap: Value = serde_json::from_str(&snap).unwrap_or_default();
            println!(
                "LIVE {id} state={} attach={} title_len={} cwd_set={} snapshot={st} messages={} prompt={}",
                s["state"], s["attach"], s["title"].as_str().map_or(0, |t| t.chars().count()), s["cwd"].as_str().is_some_and(|c| !c.is_empty()),
                snap["messages"].as_array().map_or(0, Vec::len), s["prompt"]["kind"]
            );
        }
        println!("LIVE passes={}", pc.passes());
    }

    /// LIVE WRITE test on pc, only ever run by hand with the OK (`send-live.ps1`):
    /// `HUB_LIVE_SEND_PANE=<GUI pane id> cargo test live_comp_send -- --ignored --nocapture`.
    /// A test server on 127.0.0.1 with the real process table and `wezterm cli`; sends ONE
    /// message (`HUB_LIVE_SEND_TEXT`, default a harmless question) to the chat in that pane, waits
    /// for it to be delivered, then ONE Esc once Claude works on it. Prints states, never chat text.
    #[tokio::test(flavor = "multi_thread", worker_threads = 2)]
    #[ignore]
    async fn live_comp_send() {
        let Some(pane) = std::env::var("HUB_LIVE_SEND_PANE").ok().and_then(|p| p.parse::<u64>().ok()) else {
            println!("LIVE set HUB_LIVE_SEND_PANE to the pane id (wezterm cli --no-auto-start list); nothing sent");
            return;
        };
        let text = std::env::var("HUB_LIVE_SEND_TEXT").unwrap_or_else(|_| "Remote control test from the phone: reply with just OK.".into());
        let dir = tempfile::tempdir().unwrap();
        let m = manager(dir.path());
        let home = PathBuf::from(std::env::var_os(if cfg!(windows) { "USERPROFILE" } else { "HOME" }).unwrap());
        let pc = ComputerManager::new(
            home,
            Arc::new(crate::cbox::pidfile::SystemProcs),
            Arc::new(crate::cbox::wezpane::RealCli::default()),
            Arc::new(std::collections::HashSet::new),
            m.bus.clone(),
        );
        let addr = testkit::serve(router_with(m.clone(), Some(pc.clone()), true)).await;
        let (_, body) = testkit::http(addr, "GET", "/api/cbox/sessions?computer=1", "").await;
        let v: Value = serde_json::from_str(&body).unwrap();
        let ids: Vec<String> = v["sessions"].as_array().cloned().unwrap_or_default().iter().filter(|s| s["source"] == "computer").filter_map(|s| s["id"].as_str().map(str::to_owned)).collect();
        let Some(id) = ids.iter().find(|id| pc.attach(id).is_some_and(|(_, p)| p == Some(pane))).cloned() else {
            println!("LIVE no attached Claude chat in pane {pane} ({} PC chats); nothing sent", ids.len());
            return;
        };
        let state = |s: &Value| s["session"]["state"].as_str().or(s["state"].as_str()).unwrap_or("?").to_owned();
        let (_, snap) = testkit::http(addr, "GET", &format!("/api/cbox/sessions/{id}?computer=1"), "").await;
        println!("LIVE chat {id} attach={:?} state={}", pc.attach(&id).map(|a| a.0), state(&serde_json::from_str(&snap).unwrap_or_default()));
        let cid = format!("live-{}", std::process::id());
        let (status, reply) = testkit::http(addr, "POST", &format!("/api/cbox/sessions/{id}/send"), &json!({"text": text, "client_id": cid}).to_string()).await;
        let reply: Value = serde_json::from_str(&reply).unwrap_or_default();
        println!("LIVE send status={status} code={} delivery={}", reply["code"], reply["message"]["delivery"]);
        if status != 202 {
            return;
        }
        let end = std::time::Instant::now() + Duration::from_secs(40);
        let mut last = String::new();
        loop {
            let (_, snap) = testkit::http(addr, "GET", &format!("/api/cbox/sessions/{id}?computer=1"), "").await;
            let snap: Value = serde_json::from_str(&snap).unwrap_or_default();
            let row = snap["messages"].as_array().cloned().unwrap_or_default().into_iter().find(|m| m["client_id"] == cid.as_str()).unwrap_or_default();
            let now = format!("delivery={} error={} state={}", row["delivery"], row["error"], state(&snap));
            if now != last {
                println!("LIVE {now}");
                last = now;
            }
            if row["delivery"] == "failed" {
                return;
            }
            if row["delivery"] == "delivered" && state(&snap) != "idle" {
                break;
            }
            if std::time::Instant::now() > end {
                println!("LIVE gave up waiting (no Esc sent)");
                return;
            }
            tokio::time::sleep(Duration::from_millis(250)).await;
        }
        let (status, reply) = testkit::http(addr, "POST", &format!("/api/cbox/sessions/{id}/interrupt"), "{}").await;
        let reply: Value = serde_json::from_str(&reply).unwrap_or_default();
        println!("LIVE interrupt (Esc) status={status} code={}", reply["code"]);
        tokio::time::sleep(Duration::from_secs(3)).await;
        let (_, snap) = testkit::http(addr, "GET", &format!("/api/cbox/sessions/{id}?computer=1"), "").await;
        println!("LIVE after Esc state={}", state(&serde_json::from_str(&snap).unwrap_or_default()));
    }

    #[test]
    fn action_replies_carry_the_session_epoch_at_the_top() {
        let dir = tempfile::tempdir().unwrap();
        let m = manager(dir.path());
        let v = boxed(&m, json!({"id": "x", "epoch": 1234}));
        assert_eq!((v["epoch"].as_u64(), v["session"]["epoch"].as_u64()), (Some(1234), Some(1234)));
    }

    /// Review P3: an open event stream (the Claude screen in the foreground) keeps the app "in use"
    /// for the warm spare, at least every heartbeat, without any other request.
    #[tokio::test]
    async fn an_open_stream_keeps_the_app_in_use() {
        let dir = tempfile::tempdir().unwrap();
        let m = manager(dir.path());
        let stream = Stream {
            wake: m.bus.subscribe(),
            manager: m.clone(),
            computer: None,
            phone_ring: None,
            cursor: None,
            first: false,
            heartbeat: Duration::from_millis(50),
            _permit: Arc::new(Semaphore::new(1)).try_acquire_owned().unwrap(),
        };
        assert_eq!(m.used_at(), 0.0);
        let (beat, stream) = stream.next().await.unwrap();
        assert_eq!(&beat.unwrap()[..], b": hb\n\n");
        let first = m.used_at();
        assert!(first > 0.0, "a heartbeat of an open stream counts as use");
        std::thread::sleep(Duration::from_millis(20));
        let _ = stream.next().await.unwrap();
        assert!(m.used_at() > first, "and keeps counting while it stays open");
    }

    #[tokio::test]
    async fn stream_cursor_follows_reads_and_resets_after_a_gap() {
        let dir = tempfile::tempdir().unwrap();
        let m = manager(dir.path());
        let mut stream = Stream {
            wake: m.bus.subscribe(),
            manager: m.clone(),
            computer: None,
            phone_ring: None,
            cursor: None,
            first: false,
            heartbeat: Duration::from_secs(1),
            _permit: Arc::new(Semaphore::new(1)).try_acquire_owned().unwrap(),
        };
        let text = |b: Bytes| String::from_utf8(b.to_vec()).unwrap();
        assert_eq!(text(stream.drain()), "", "no cursor: only what comes next");
        m.bus.publish("status", json!({"n": 1}));
        let out = text(stream.drain());
        assert!(out.contains("event: status") && !out.contains("reset"), "{out}");
        assert_eq!(text(stream.drain()), "", "nothing twice");
        // The ring overflows while this stream is behind: one reset, then live again.
        for n in 0..crate::cbox::sessions::RING + 5 {
            m.bus.publish("status", json!({"n": n}));
        }
        let out = text(stream.drain());
        assert!(out.starts_with("id: ") && out.contains("event: reset") && !out.contains("event: status"), "{}", &out[..80.min(out.len())]);
        assert_eq!(stream.cursor.as_deref(), Some(m.bus.cursor().as_str()));
        m.bus.publish("message", json!({"n": "after"}));
        let out = text(stream.drain());
        assert!(out.contains("event: message") && !out.contains("reset"), "{out}");
    }

    #[tokio::test(flavor = "multi_thread", worker_threads = 2)]
    async fn sse_live_events_resume_reset_heartbeat_and_cap() {
        let dir = tempfile::tempdir().unwrap();
        let m = manager(dir.path());
        let addr = testkit::serve(build(m.clone(), None, Duration::from_millis(150))).await;
        let start = m.bus.cursor();
        let bus = m.bus.clone();
        let publisher = tokio::spawn(async move {
            tokio::time::sleep(Duration::from_millis(100)).await;
            bus.publish("status", json!({"session_id": "s1", "state": "idle"}));
        });
        let (status, body) = testkit::stream(addr, "/api/cbox/events", Duration::from_millis(500)).await;
        publisher.await.unwrap();
        assert_eq!(status, 200);
        assert!(body.contains("text/event-stream"), "{body}");
        assert!(body.contains("event: status\ndata: {"), "{body}");
        assert!(body.contains(": hb"), "{body}");
        // Resume from the old cursor replays the event; a foreign cursor resets.
        let (_, body) = testkit::stream(addr, &format!("/api/cbox/events?after={start}"), Duration::from_millis(200)).await;
        assert!(body.contains("event: status"), "{body}");
        assert!(!body.contains("event: reset"), "{body}");
        let (_, body) = testkit::stream(addr, "/api/cbox/events?after=dead-1", Duration::from_millis(200)).await;
        assert!(body.contains("event: reset\ndata: {}"), "{body}");
        // At most MAX_STREAMS at once.
        let held: Vec<_> = (0..MAX_STREAMS)
            .map(|_| tokio::spawn(testkit::stream(addr, "/api/cbox/events", Duration::from_millis(800))))
            .collect();
        tokio::time::sleep(Duration::from_millis(300)).await;
        let (status, _) = testkit::stream(addr, "/api/cbox/events", Duration::from_millis(100)).await;
        assert_eq!(status, 429);
        for h in held {
            h.await.unwrap();
        }
        let (status, _) = testkit::stream(addr, "/api/cbox/events", Duration::from_millis(100)).await;
        assert_eq!(status, 200, "permits come back when streams end");
    }
}
