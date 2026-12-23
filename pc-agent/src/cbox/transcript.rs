//! Claude Code transcript (jsonl) -> [`Message`]s. Pure: no network, no child processes.
//!
//! Rust port of web-app's `the Python prototype's cbox/transcript.py` + `activity.py`; it must pass the same golden
//! fixtures (`tests/fixtures/cbox/transcript/`, Windows paths).
//!
//! Incremental: a byte offset plus the partial last line are kept between polls, so a line that is
//! half-written when we read is parsed on the next poll. Messages are upserted by id; `poll()`
//! returns only the ones whose JSON changed since the last poll.
//!
//! Rules (spec "Transcript -> messages"):
//! - user Message = type:user, string/text-block content, not isMeta / sidechain / tool_result /
//!   `<task-notification>` / `<command-...>` / `<local-command-...>`. Slash commands become a
//!   "⌘ /name args" activity line on the next assistant message; pasted images become "🖼 image".
//! - assistant Message = every assistant entry up to the next user Message, merged.
//! - `[[send:/abs]]` lines outside code fences are removed from the text and copied through the
//!   injected [`SendFiles`] (refusal list in [`send_blocked`]); `[[site:/abs]]` lines are removed and
//!   reported as [`Event::Site`] for the caller to publish.

use std::collections::{HashMap, HashSet};
use std::fs::File;
use std::io::{Read, Seek, SeekFrom};
use std::path::{Component, Path, PathBuf};
use std::sync::Arc;

use serde_json::{Map, Value};

use super::model::{Event, Message, basename, collapse_ws, iso_ts, text_or_empty, truthy};

pub const INTERRUPT_PREFIX: &str = "[Request interrupted by user";
/// A turn is over once Claude Code writes one of these after the assistant entries.
const TURN_END_SUBTYPES: [&str; 2] = ["stop_hook_summary", "turn_duration"];
pub const MAX_SENDS: usize = 10;
const TITLE_MAX: usize = 60;
/// Claude Code's synthetic stand-in for a turn that ended with no text.
const NO_RESPONSE: &str = "No response requested.";
const READ_CHUNK: usize = 4 * 1024 * 1024;
const IMAGE_LINE: &str = "🖼 image";

/// Copies an already-vetted, resolved regular file into the uploads dir.
/// Returns the attachment object (C2File fields, must include "id").
pub trait SendFiles: Send + Sync {
    fn copy(&self, path: &Path, chat_id: &str) -> Result<Value, Box<dyn std::error::Error + Send + Sync>>;
    /// A message holding `attachment` (from [`copy`](Self::copy)) is read again: a copy that
    /// failed in the background may be tried again. Must be cheap; never adds an attachment.
    fn recheck(&self, _attachment: &Value) {}
}

// ---- [[send:]] -> PhoneDrop ----

/// Largest file `[[send:]]` copies (the `/api/files` download cap).
pub const MAX_SEND_BYTES: u64 = 2 * 1024 * 1024 * 1024;
/// Most bytes all `[[send:]]` copies in PhoneDrop may hold together (copies under way included):
/// past it a send is refused (nothing is ever deleted from PhoneDrop).
pub const MAX_SEND_TOTAL_BYTES: u64 = 8 * 1024 * 1024 * 1024;

/// `mime` / `kind` of a sent file, by extension (images are what the apps show inline).
pub fn send_mime(name: &str) -> (&'static str, &'static str) {
    let ext = Path::new(name).extension().map(|e| e.to_string_lossy().to_lowercase()).unwrap_or_default();
    let image = |m| (m, "image");
    match ext.as_str() {
        "png" => image("image/png"),
        "jpg" | "jpeg" => image("image/jpeg"),
        "gif" => image("image/gif"),
        "webp" => image("image/webp"),
        "heic" => image("image/heic"),
        "pdf" => ("application/pdf", "file"),
        "mp4" | "m4v" => ("video/mp4", "file"),
        "webm" => ("video/webm", "file"),
        "mov" => ("video/quicktime", "file"),
        "txt" | "log" | "md" | "csv" => ("text/plain", "file"),
        "json" => ("application/json", "file"),
        "zip" => ("application/zip", "file"),
        _ => ("application/octet-stream", "file"),
    }
}

/// The PhoneDrop name of a sent file: `<stem>-<8 hex>[.<ext>]`, the hex from (path, size, mtime),
/// so reading the same transcript again reuses the copy. Always a valid `/api/files` name.
pub fn drop_name(path: &Path, size: u64, mtime: u128) -> String {
    use sha2::{Digest, Sha256};
    let clean = |s: &str, max: usize| -> String {
        s.chars().map(|c| if c < ' ' || r#"\/:*?"<>|"#.contains(c) { '_' } else { c }).take(max).collect()
    };
    let stem = path.file_stem().map(|s| clean(&s.to_string_lossy(), 80)).unwrap_or_default();
    let stem = stem.trim_start_matches(['.', ' ']).trim_end_matches(['.', ' ']);
    let stem = if stem.is_empty() { "file" } else { stem };
    let ext = path.extension().map(|e| e.to_string_lossy().into_owned()).unwrap_or_default();
    let ext = if !ext.is_empty() && ext.len() <= 16 && ext.chars().all(|c| c.is_ascii_alphanumeric()) { format!(".{ext}") } else { String::new() };
    let mut h = Sha256::new();
    h.update(path.to_string_lossy().as_bytes());
    h.update(size.to_le_bytes());
    h.update(mtime.to_le_bytes());
    let hex: String = h.finalize().iter().take(4).map(|b| format!("{b:02x}")).collect();
    format!("{stem}-{hex}{ext}")
}

/// [`SendFiles`] into the folder `GET /api/files/{name}` serves (PhoneDrop). The attachment's id
/// is the PhoneDrop name (as for the phone's own uploads); `name` is the original file name.
pub struct DropFiles {
    pub dir: PathBuf,
    /// Files up to this size are copied before `copy` returns; bigger ones on a thread of their
    /// own, so a reader polled under the session manager's lock never holds it for a long copy.
    pub sync_max: u64,
    /// See [`MAX_SEND_TOTAL_BYTES`].
    pub total_max: u64,
}

/// [`DropFiles::sync_max`] by default: well under a second on any disk.
pub const SYNC_SEND_BYTES: u64 = 32 * 1024 * 1024;

impl DropFiles {
    pub fn new(dir: PathBuf) -> Self {
        DropFiles { dir, sync_max: SYNC_SEND_BYTES, total_max: MAX_SEND_TOTAL_BYTES }
    }
}

/// Copies `src` to `dest` through a hidden temp file in `dir` (the upload prefix keeps a
/// half-written copy out of `/api/files`, listing and download). Exactly `size` bytes (the size
/// the attachment reports) or nothing: a source that grew or shrank meanwhile is refused, and at
/// most `size + 1` bytes are ever written.
fn write_copy(src: &Path, dir: &Path, dest: &Path, size: u64) -> std::io::Result<()> {
    use std::io::Read;
    let mut tmp = tempfile::Builder::new().prefix(".hub-upload-").tempfile_in(dir)?;
    let copied = std::io::copy(&mut File::open(src)?.take(size + 1), &mut tmp)?;
    if copied != size {
        return Err(std::io::Error::other("the file changed while it was copied"));
    }
    tmp.persist(dest).map_err(|e| e.error)?;
    Ok(())
}

/// Bytes of background copies under way (not in PhoneDrop yet), by PhoneDrop folder.
fn pending() -> std::sync::MutexGuard<'static, HashMap<PathBuf, u64>> {
    static MAP: std::sync::OnceLock<std::sync::Mutex<HashMap<PathBuf, u64>>> = std::sync::OnceLock::new();
    MAP.get_or_init(Default::default).lock().unwrap_or_else(std::sync::PoisonError::into_inner)
}

fn add_pending(dir: &Path, size: u64, add: bool) {
    let mut map = pending();
    let n = map.entry(dir.to_owned()).or_default();
    *n = if add { n.saturating_add(size) } else { n.saturating_sub(size) };
    if *n == 0 {
        map.remove(dir);
    }
}

/// Bytes of `[[send:]]` copies in `dir` (names from [`drop_name`]) plus copies under way.
fn sent_bytes(dir: &Path) -> u64 {
    let tagged = |s: &str| {
        let b = s.as_bytes();
        b.len() > 9 && b[b.len() - 9] == b'-' && b[b.len() - 8..].iter().all(|c| matches!(c, b'0'..=b'9' | b'a'..=b'f'))
    };
    let ours = |name: &str| {
        !name.starts_with('.') && (tagged(name) || Path::new(name).file_stem().is_some_and(|s| tagged(&s.to_string_lossy())))
    };
    let on_disk: u64 = std::fs::read_dir(dir).into_iter().flatten().flatten()
        .filter(|e| ours(&e.file_name().to_string_lossy()))
        .filter_map(|e| e.metadata().ok().filter(|m| m.is_file()).map(|m| m.len()))
        .sum();
    on_disk.saturating_add(pending().get(dir).copied().unwrap_or(0))
}

/// Background copies under way (by destination): a second read of the same send waits for the
/// first copy instead of starting another.
fn copying() -> std::sync::MutexGuard<'static, std::collections::HashSet<PathBuf>> {
    static SET: std::sync::OnceLock<std::sync::Mutex<std::collections::HashSet<PathBuf>>> = std::sync::OnceLock::new();
    SET.get_or_init(Default::default).lock().unwrap_or_else(std::sync::PoisonError::into_inner)
}

/// Background copies that failed (by destination), so a later read of the message tries again.
struct Failed {
    src: PathBuf,
    dir: PathBuf,
    size: u64,
    /// Failed attempts so far.
    tries: u32,
    /// No new attempt before this.
    next: std::time::Instant,
}

/// Tries after a failed background copy (disk full, locked file), 5 s, 10 s, 20 s apart.
pub const SEND_RETRIES: u32 = 3;

fn failed() -> std::sync::MutexGuard<'static, HashMap<PathBuf, Failed>> {
    static MAP: std::sync::OnceLock<std::sync::Mutex<HashMap<PathBuf, Failed>>> = std::sync::OnceLock::new();
    MAP.get_or_init(Default::default).lock().unwrap_or_else(std::sync::PoisonError::into_inner)
}

fn note_copy(dest: &Path, src: PathBuf, dir: PathBuf, size: u64, ok: bool) {
    let mut map = failed();
    if ok {
        map.remove(dest);
        return;
    }
    let now = std::time::Instant::now();
    let f = map.entry(dest.to_owned()).or_insert(Failed { src, dir, size, tries: 0, next: now });
    f.tries += 1;
    f.next = now + std::time::Duration::from_secs(5 << (f.tries - 1).min(8));
}

/// The attachment is handed out at once; its bytes appear under `dest` when the copy is done
/// (a failed copy leaves nothing behind, so the download is a 404 until a retry lands; see
/// [`SendFiles::recheck`]). After a failure, a new attempt waits its turn and at most
/// [`SEND_RETRIES`] are made.
fn copy_in_background(src: PathBuf, dir: PathBuf, dest: PathBuf, size: u64) {
    if let Some(f) = failed().get(&dest) {
        if f.tries > SEND_RETRIES || std::time::Instant::now() < f.next {
            return;
        }
    }
    if !copying().insert(dest.clone()) {
        return;
    }
    let (key, src2, dir2) = (dest.clone(), src.clone(), dir.clone());
    add_pending(&dir, size, true);
    let spawned = std::thread::Builder::new().name("cbox-send-copy".into()).spawn(move || {
        let ok = write_copy(&src, &dir, &dest, size).is_ok();
        add_pending(&dir, size, false);
        note_copy(&dest, src, dir, size, ok);
        copying().remove(&dest);
    });
    if spawned.is_err() {
        add_pending(&dir2, size, false);
        note_copy(&key, src2, dir2, size, false);
        copying().remove(&key);
    }
}

/// Windows: a cloud-only file (OneDrive Files On-Demand and the like): reading it, or even
/// opening it, downloads it first.
fn cloud_only(meta: &std::fs::Metadata) -> bool {
    #[cfg(windows)]
    {
        use std::os::windows::fs::MetadataExt;
        const OFFLINE: u32 = 0x1000;
        const RECALL_ON_OPEN: u32 = 0x40000;
        const RECALL_ON_DATA_ACCESS: u32 = 0x400000;
        meta.file_attributes() & (OFFLINE | RECALL_ON_OPEN | RECALL_ON_DATA_ACCESS) != 0
    }
    #[cfg(not(windows))]
    {
        let _ = meta;
        false
    }
}

/// A network path (`\\server\share\...`, `\\?\UNC\...`, either slash): resolving it can wait out
/// the SMB timeout. `\\?\C:\...` and `\\.\...` are local.
fn remote_path(path: &Path) -> bool {
    let s = path.to_string_lossy();
    let sep = |c: char| c == '\\' || c == '/';
    let mut chars = s.chars();
    if !(chars.next().is_some_and(sep) && chars.next().is_some_and(sep)) {
        return false;
    }
    let rest = &s[2..];
    match rest.strip_prefix(['?', '.']) {
        Some(r) if r.starts_with(sep) => r[1..].get(..4).is_some_and(|u| u.eq_ignore_ascii_case("UNC\\") || u.eq_ignore_ascii_case("UNC/")),
        _ => true,
    }
}

impl SendFiles for DropFiles {
    fn copy(&self, path: &Path, _chat_id: &str) -> Result<Value, Box<dyn std::error::Error + Send + Sync>> {
        let meta = std::fs::metadata(path)?;
        if !meta.is_file() || meta.len() > MAX_SEND_BYTES {
            return Err("not a regular file within the size cap".into());
        }
        let mtime = meta.modified().ok().and_then(|t| t.duration_since(std::time::UNIX_EPOCH).ok()).map_or(0, |d| d.as_nanos());
        let id = drop_name(path, meta.len(), mtime);
        let dest = self.dir.join(&id);
        let reuse = std::fs::symlink_metadata(&dest).is_ok_and(|m| m.is_file() && m.len() == meta.len());
        if !reuse {
            if !copying().contains(&dest) && sent_bytes(&self.dir).saturating_add(meta.len()) > self.total_max {
                return Err("PhoneDrop already holds the most sent files allowed".into());
            }
            std::fs::create_dir_all(&self.dir)?;
            if meta.len() <= self.sync_max && !cloud_only(&meta) {
                write_copy(path, &self.dir, &dest, meta.len())?;
            } else {
                copy_in_background(path.to_owned(), self.dir.clone(), dest, meta.len());
            }
        }
        let name = basename(&path.to_string_lossy());
        let (mime, kind) = send_mime(&name);
        Ok(serde_json::json!({"id": id, "name": name, "mime": mime, "size": meta.len(), "kind": kind}))
    }

    fn recheck(&self, attachment: &Value) {
        let Some(id) = attachment.get("id").and_then(Value::as_str) else { return };
        let dest = self.dir.join(id);
        let Some((src, dir, size)) = failed().get(&dest).map(|f| (f.src.clone(), f.dir.clone(), f.size)) else { return };
        if std::fs::symlink_metadata(&dest).is_ok() {
            failed().remove(&dest);
            return;
        }
        copy_in_background(src, dir, dest, size);
    }
}

// ---- activity wording (ported from claude-app's prompt.tool_activity; must stay identical) ----

/// `short()`: collapse whitespace, cap at `n` characters with "…".
pub fn short(text: &str, n: usize) -> String {
    let text = collapse_ws(text);
    if text.chars().count() <= n {
        return text;
    }
    let mut out: String = text.chars().take(n.saturating_sub(1)).collect();
    out.push('…');
    out
}

/// The verb of a context-library tool (`mcp__context__<verb>`, or the plugin's
/// `mcp__plugin_context_context__<verb>` that the user's sessions use).
fn library_verb(name: &str) -> Option<&str> {
    name.strip_prefix("mcp__context__").or_else(|| name.strip_prefix("mcp__plugin_context_context__"))
}

/// The action of a Playwright browser tool (`mcp__playwright-chrome__browser_click` -> `click`;
/// any server whose name holds "playwright").
fn browser_action(name: &str) -> Option<&str> {
    let rest = name.strip_prefix("mcp__")?;
    let (server, tool) = rest.split_once("__")?;
    let tool = tool.rsplit("__").next().unwrap_or(tool);
    if server.contains("playwright") { tool.strip_prefix("browser_") } else { None }
}

/// The first of `keys` with a truthy value, as text.
fn first_of(inp: &Map<String, Value>, keys: &[&str]) -> String {
    keys.iter().find(|k| truthy(inp.get(**k))).map(|k| text_or_empty(inp.get(*k))).unwrap_or_default()
}

fn no_scheme(url: &str) -> &str {
    url.strip_prefix("http://").or_else(|| url.strip_prefix("https://")).unwrap_or(url)
}

/// A path with the user's home folder written `~` (`C:\Users\<name>\x` -> `~\x`, `/home/<name>/x`).
pub fn home_short(path: &str) -> String {
    let b = path.as_bytes();
    let win = b.len() > 9 && b[0].is_ascii_alphabetic() && b[1] == b':' && (b[2] == b'\\' || b[2] == b'/')
        && path[3..].get(..6).is_some_and(|u| u.eq_ignore_ascii_case("users\\") || u.eq_ignore_ascii_case("users/"));
    let rest = if win {
        Some(&path[9..])
    } else {
        path.strip_prefix("/home/").or_else(|| path.strip_prefix("/Users/"))
    };
    match rest.and_then(|r| r.find(['\\', '/']).map(|i| &r[i..])) {
        Some(tail) => format!("~{tail}"),
        None => path.to_string(),
    }
}

/// What a browser tool acts on: `navigate example.com/x`, `click Next button`, ...
fn browser_view(action: &str, inp: &Map<String, Value>) -> String {
    let get = |k: &str| text_or_empty(inp.get(k));
    let what = match action {
        "navigate" => no_scheme(&get("url")).to_string(),
        "click" | "hover" | "select_option" | "drag" => first_of(inp, &["element", "startElement", "target", "ref"]),
        "type" => {
            let into = first_of(inp, &["element", "target"]);
            format!("\"{}\"{}", short(&get("text"), 40), if into.is_empty() { String::new() } else { format!(" into {into}") })
        }
        "press_key" => get("key"),
        "tabs" => first_of(inp, &["action"]),
        "wait_for" => match first_of(inp, &["text", "textGone"]) {
            t if !t.is_empty() => t,
            _ => inp.get("time").map(|t| format!("{t} s")).unwrap_or_default(),
        },
        "fill_form" => inp.get("fields").and_then(Value::as_array).map(|f| format!("{} fields", f.len())).unwrap_or_default(),
        "evaluate" | "run_code_unsafe" | "run_code" => {
            let code = first_of(inp, &["function", "code"]);
            code.lines().map(str::trim).find(|l| !l.is_empty()).unwrap_or("").to_string()
        }
        "network_request" | "network_requests" => first_of(inp, &["url", "filter", "id"]),
        "file_upload" => inp.get("paths").and_then(Value::as_array).map(|p| format!("{} files", p.len())).unwrap_or_default(),
        _ => String::new(),
    };
    let verb = match action {
        "take_screenshot" => "screenshot",
        "navigate_back" => "back",
        "run_code_unsafe" | "run_code" | "evaluate" => "run script",
        "network_request" => "network request",
        "network_requests" => "network requests",
        "console_messages" => "console",
        other => other,
    };
    let verb = verb.replace('_', " ");
    if what.is_empty() { verb } else { format!("{verb} {what}") }
}

/// A row's wording for a tool call, without glyphs: (label, summary, description). `label` is a
/// short name (Bash, PowerShell, Read, Edit, Search, Library, Browser, Agent, ...); `summary` what
/// it acts on (the command, the path, the doc, the url; may be empty), ≤ [`SUMMARY_MAX`] chars,
/// whitespace collapsed; `description` Claude's own words for a command/agent, if any.
pub fn tool_view(name: &str, input: &Value) -> (String, String, Option<String>) {
    let name = if name.is_empty() { "tool" } else { name };
    let empty = Map::new();
    let inp = input.as_object().unwrap_or(&empty);
    let get = |k: &str| text_or_empty(inp.get(k));
    let path = |keys: &[&str]| home_short(&first_of(inp, keys));
    let desc = || Some(get("description")).filter(|d| !d.is_empty()).map(|d| short(&d, 120));
    let (label, what, description): (String, String, Option<String>) = match name {
        "Bash" | "PowerShell" => (name.into(), get("command"), desc()),
        "Read" => (name.into(), path(&["file_path"]), None),
        "Edit" | "MultiEdit" | "NotebookEdit" => ("Edit".into(), path(&["file_path", "notebook_path"]), None),
        "Write" => (name.into(), path(&["file_path"]), None),
        "Grep" | "Glob" => {
            let within = path(&["path"]);
            let what = if within.is_empty() { get("pattern") } else { format!("{} in {within}", get("pattern")) };
            ("Search".into(), what, None)
        }
        "WebFetch" => ("Fetch".into(), no_scheme(&get("url")).to_string(), None),
        "WebSearch" => ("Web search".into(), get("query"), None),
        "Task" | "Agent" => {
            let kind = get("subagent_type");
            let what = if kind.is_empty() { get("description") } else { format!("{kind} · {}", get("description")) };
            ("Agent".into(), what, None)
        }
        "Skill" => {
            let args = get("args");
            (name.into(), if args.is_empty() { get("skill") } else { format!("{} {}", get("skill"), short(&args, 80)) }, None)
        }
        "Workflow" => (name.into(), first_of(inp, &["name", "workflow", "script", "path", "description"]), None),
        "ToolSearch" => ("Load tools".into(), get("query").trim_start_matches("select:").replace(',', ", "), None),
        "Monitor" => {
            let what = first_of(inp, &["description", "command"]);
            (name.into(), what.lines().next().unwrap_or("").to_string(), None)
        }
        "SendMessage" => (
            "Message".into(),
            format!("to {}: {}", get("to"), first_of(inp, &["summary", "message"])),
            None,
        ),
        "TaskStop" => ("Stop task".into(), first_of(inp, &["task_id", "shell_id"]), None),
        "TaskOutput" | "BashOutput" => ("Task output".into(), first_of(inp, &["task_id", "bash_id"]), None),
        "TodoWrite" => (
            "Todos".into(),
            inp.get("todos").and_then(Value::as_array).map(|t| format!("{} items", t.len())).unwrap_or_default(),
            None,
        ),
        "AskUserQuestion" => (
            "Question".into(),
            inp.get("questions").and_then(|q| q.get(0)).and_then(|q| q.get("question")).and_then(Value::as_str).unwrap_or("").to_string(),
            None,
        ),
        _ if library_verb(name).is_some() => {
            let verb = library_verb(name).unwrap_or_default();
            let what = first_of(inp, &["path", "query", "pattern", "directory", "from"]);
            let what = what.strip_prefix("user/").unwrap_or(&what);
            let verb = verb.trim_end_matches("_doc").trim_end_matches("_docs").replace('_', " ");
            ("Library".into(), format!("{verb} {what}").trim_end().to_string(), None)
        }
        _ if browser_action(name).is_some() => ("Browser".into(), browser_view(browser_action(name).unwrap_or_default(), inp), None),
        _ if name.starts_with("mcp__") => {
            let parts: Vec<&str> = name.split("__").collect();
            if parts.len() >= 3 {
                // `plugin_context7_context7` -> `context7`
                let server = parts[1].strip_prefix("plugin_").map_or(parts[1], |s| s.rsplit('_').next().unwrap_or(s));
                (server.to_string(), parts[parts.len() - 1].replace('_', " "), None)
            } else {
                (name.to_string(), String::new(), None)
            }
        }
        _ => (name.to_string(), String::new(), None),
    };
    (label, short(&what, SUMMARY_MAX), description)
}

/// Longest `summary` of a tool row (the whole input is in the lazy tool route).
pub const SUMMARY_MAX: usize = 300;

/// One-line activity wording for a tool call (the old `activity` lines, kept for app builds
/// before `blocks`; the live status line uses it too). Glyph first: 💻 📖 ✏️ 🔎 🌐 🤖 📚 🔌 ⚙️.
pub fn tool_activity(name: &str, input: &Value) -> String {
    let name = if name.is_empty() { "tool" } else { name };
    let empty = Map::new();
    let inp = input.as_object().unwrap_or(&empty);
    let get = |k: &str| inp.get(k);
    let base = |k: &str| basename(&text_or_empty(get(k)));
    match name {
        "Bash" | "PowerShell" => {
            let what = if truthy(get("description")) {
                text_or_empty(get("description"))
            } else {
                text_or_empty(get("command")).split('\n').next().unwrap_or("").to_string()
            };
            format!("💻 {}", short(&what, 60))
        }
        "Read" => format!("📖 reading {}", base("file_path")),
        "Edit" | "Write" | "NotebookEdit" | "MultiEdit" => {
            let file = base("file_path");
            let file = if file.is_empty() { base("notebook_path") } else { file };
            format!("✏️ {} {}", if name == "Write" { "writing" } else { "editing" }, file)
        }
        "Glob" | "Grep" => format!("🔎 searching `{}`", short(&text_or_empty(get("pattern")), 40)),
        "WebFetch" => format!("🌐 opening {}", short(no_scheme(&text_or_empty(get("url"))), 50)),
        "WebSearch" => format!("🌐 searching the web: {}", short(&text_or_empty(get("query")), 45)),
        "Task" | "Agent" => format!("🤖 agent: {}", short(&text_or_empty(get("description")), 50)),
        "ToolSearch" => "🧰 loading tools".to_string(),
        _ if library_verb(name).is_some() => {
            let what = first_of(inp, &["path", "query", "pattern", "directory"]);
            let verb = match library_verb(name).unwrap_or_default() {
                "read_doc" => "reading doc",
                "search_docs" | "grep_docs" => "searching docs",
                "edit_doc" => "editing doc",
                "write_doc" => "writing doc",
                "doc_outline" => "outline of",
                "list_docs" => "listing docs",
                _ => "library",
            };
            let what = what.strip_prefix("user/").unwrap_or(&what);
            format!("📚 {verb} {}", short(what, 45)).trim_end().to_string()
        }
        _ if browser_action(name).is_some() => {
            format!("🌐 {}", short(&browser_view(browser_action(name).unwrap_or_default(), inp), 60))
        }
        _ if name.starts_with("mcp__") => {
            let parts: Vec<&str> = name.split("__").collect();
            if parts.len() >= 3 {
                format!("🔌 {}: {}", parts[1], parts[parts.len() - 1])
            } else {
                format!("🔌 {name}")
            }
        }
        "Skill" | "Workflow" | "Monitor" | "SendMessage" => {
            let (label, what, _) = tool_view(name, input);
            format!("⚙️ {label}: {}", short(&what, 55)).trim_end_matches([':', ' ']).to_string()
        }
        _ => format!("⚙️ {name}"),
    }
}

// ---- [[send:]] refusal list ----

fn norm(s: &str) -> String {
    if cfg!(windows) { s.to_lowercase() } else { s.to_string() }
}

fn parts(path: &Path) -> Vec<String> {
    path.components()
        .filter(|c| !matches!(c, Component::CurDir))
        .map(|c| norm(&c.as_os_str().to_string_lossy()))
        .collect()
}

fn starts_with_parts(path: &[String], root: &[String]) -> bool {
    path.len() >= root.len() && path[..root.len()] == *root
}

/// The running agent's own state dirs (`--dir`), as given and resolved: see [`block_agent_dir`].
fn agent_dirs() -> std::sync::MutexGuard<'static, Vec<PathBuf>> {
    static DIRS: std::sync::OnceLock<std::sync::Mutex<Vec<PathBuf>>> = std::sync::OnceLock::new();
    DIRS.get_or_init(Default::default).lock().unwrap_or_else(std::sync::PoisonError::into_inner)
}

/// Refuse `[[send:]]` of anything in the agent's own state dir (`.token`, `cbox.json`, logs,
/// `cbox/`) except its `PhoneDrop`. The laptop agent calls this with `--dir` at startup (pc's
/// `%LOCALAPPDATA%\home-hub` is already in the fixed list).
pub fn block_agent_dir(dir: &Path) {
    let mut dirs = agent_dirs();
    let resolved = resolve_strict(dir).ok();
    for d in std::iter::once(dir.to_owned()).chain(resolved) {
        if !dirs.contains(&d) {
            dirs.push(d);
        }
    }
}

/// claude-app's refusal list, adapted to pc (and still right on Linux), plus the agent dirs
/// registered with [`block_agent_dir`]. The caller checks both the raw and the resolved path.
/// Comparisons ignore case on Windows.
pub fn send_blocked(path: &Path, home: &Path) -> bool {
    let dirs = agent_dirs().clone();
    send_blocked_with(path, home, &dirs)
}

fn send_blocked_with(path: &Path, home: &Path, agent_dirs: &[PathBuf]) -> bool {
    let p = parts(path);
    if agent_dirs.iter().any(|d| starts_with_parts(&p, &parts(d)) && !starts_with_parts(&p, &parts(&d.join("PhoneDrop")))) {
        return true;
    }
    if p.iter().any(|part| {
        let low = part.to_lowercase();
        low.starts_with(".env") || low.starts_with(".credentials") || low.contains("secret")
    }) {
        return true;
    }
    let exact = [
        home.join(".netrc"),
        home.join(".claude.json"),
        home.join("_netrc"),
        PathBuf::from("/etc/shadow"),
        PathBuf::from("/etc/gshadow"),
    ];
    if exact.iter().any(|x| parts(x) == p) {
        return true;
    }
    let roots = [
        PathBuf::from("/proc"),
        PathBuf::from("/sys"),
        home.join(".ssh"),
        home.join(".gnupg"),
        home.join(".claude"),
        home.join(".claude-2"),
        home.join(".config").join("gh"),
        home.join(".config").join("web-app"),
        home.join(".config").join("claude-app"),
        home.join(".password-store"),
        home.join("AppData").join("Local").join("home-hub"),
        home.join("AppData").join("Roaming").join("GitHub CLI"),
        home.join("AppData").join("Roaming").join("gnupg"),
    ];
    roots.iter().any(|r| starts_with_parts(&p, &parts(r)))
}

/// `Path.resolve(strict=True)` without Windows' `\\?\` verbatim prefix, so it compares with `home`.
fn resolve_strict(path: &Path) -> std::io::Result<PathBuf> {
    let resolved = std::fs::canonicalize(path)?;
    #[cfg(windows)]
    {
        let s = resolved.to_string_lossy();
        if let Some(rest) = s.strip_prefix(r"\\?\UNC\") {
            return Ok(PathBuf::from(format!(r"\\{rest}")));
        }
        if let Some(rest) = s.strip_prefix(r"\\?\") {
            return Ok(PathBuf::from(rest));
        }
    }
    Ok(resolved)
}

/// The user's home: `%USERPROFILE%` on Windows, `$HOME` elsewhere.
pub fn home_dir() -> PathBuf {
    let var = if cfg!(windows) { "USERPROFILE" } else { "HOME" };
    std::env::var_os(var).map(PathBuf::from).unwrap_or_default()
}

// ---- directives (fence logic ported from claude-app prompt.py, visual renderer variant) ----

/// `(`{3,}|~{3,})(.*)` fullmatch -> (opening run, rest).
fn fence(content: &str) -> Option<(&str, &str)> {
    let first = content.chars().next()?;
    if first != '`' && first != '~' {
        return None;
    }
    let run = content.len() - content.trim_start_matches(first).len();
    if run < 3 || content[run..].contains('\n') {
        return None;
    }
    Some((&content[..run], &content[run..]))
}

/// `([-*+•]|\d{1,3}[.)])( +)` match at the start -> (bullet chars, padding len).
fn list_marker(content: &str) -> Option<(usize, usize)> {
    let mut chars = content.char_indices();
    let (_, c) = chars.next()?;
    let bullet_end = if matches!(c, '-' | '*' | '+' | '•') {
        c.len_utf8()
    } else {
        let d = content.bytes().take_while(u8::is_ascii_digit).count();
        if d == 0 || d > 3 || !matches!(content.as_bytes().get(d), Some(b'.') | Some(b')')) {
            return None;
        }
        d + 1
    };
    let pad = content[bullet_end..].bytes().take_while(|b| *b == b' ').count();
    if pad == 0 {
        return None;
    }
    Some((content[..bullet_end].chars().count(), pad))
}

/// Per line, whether it sits inside a code fence (matches the app's renderer).
fn visual_fences(lines: &[&str]) -> Vec<bool> {
    let mut out = Vec::with_capacity(lines.len());
    let mut list_indents: Vec<usize> = Vec::new();
    let mut marker: Option<String> = None;
    let mut list_indent = 0usize;
    for line in lines {
        let content = line.trim_start_matches(' ');
        let spaces = line.len() - content.len();
        let blank = content.trim().is_empty();
        if let Some(m) = &marker {
            if spaces >= list_indent || blank {
                if spaces <= list_indent + 3 {
                    if let Some((closing, rest)) = fence(content) {
                        let same = closing.starts_with(&m[..1]);
                        if same && closing.len() >= m.len() && rest.trim_matches([' ', '\t']).is_empty() {
                            marker = None;
                        }
                    }
                }
                out.push(true);
                continue;
            }
        }
        marker = None;
        if !blank {
            while list_indents.last().is_some_and(|top| spaces < *top) {
                list_indents.pop();
            }
        }
        list_indent = list_indents.last().copied().unwrap_or(0);
        if spaces <= list_indent + 3 {
            if let Some((opening, info)) = fence(content) {
                if !opening.starts_with('`') || !info.contains('`') {
                    marker = Some(opening.to_string());
                    out.push(true);
                    continue;
                }
            }
            if let Some((bullet, pad)) = list_marker(content) {
                list_indents.push(spaces + bullet + if pad <= 4 { pad } else { 1 });
            }
        }
        out.push(false);
    }
    out
}

/// `^\s*\[\[<tag>:\s*(.+?)\s*\]\]\s*$` fullmatch -> the path.
fn directive<'a>(line: &'a str, tag: &str) -> Option<&'a str> {
    let t = line.trim();
    let inner = t.strip_prefix("[[")?.strip_prefix(tag)?.strip_prefix(':')?.strip_suffix("]]")?;
    if inner.is_empty() {
        return None;
    }
    let trimmed = inner.trim();
    if trimmed.is_empty() {
        // `(.+?)` still takes one whitespace character (the last one) here.
        let last = inner.char_indices().last()?.0;
        return Some(&inner[last..]);
    }
    Some(trimmed)
}

/// A reply's separate text entries for the wire `parts`: each cleaned as [`extract_directives`]
/// cleans the whole `text`, blank ones dropped; empty unless there are 2+ and they join (with a
/// blank line) to exactly `text` (cleaning part by part can differ, e.g. a fence spanning parts).
fn text_parts(texts: &[String], text: &str) -> Vec<String> {
    let parts: Vec<String> = texts.iter().map(|t| extract_directives(t).0).filter(|t| !t.trim().is_empty()).collect();
    if parts.len() >= 2 && parts.join("\n\n") == text { parts } else { Vec::new() }
}

/// Remove `[[send:]]` / `[[site:]]` lines outside fences. Returns (clean, sends, sites); ≤ 10 each, deduped.
pub fn extract_directives(text: &str) -> (String, Vec<String>, Vec<String>) {
    let text = text.replace("\r\n", "\n");
    let lines: Vec<&str> = text.split('\n').collect();
    let fences = visual_fences(&lines);
    let (mut kept, mut sends, mut sites) = (Vec::new(), Vec::<String>::new(), Vec::<String>::new());
    for (line, in_fence) in lines.iter().zip(fences) {
        if !in_fence {
            let hit = if let Some(p) = directive(line, "send") {
                Some((p, &mut sends))
            } else {
                directive(line, "site").map(|p| (p, &mut sites))
            };
            if let Some((p, found)) = hit {
                if !found.iter().any(|f| f == p) && found.len() < MAX_SENDS {
                    found.push(p.to_string());
                }
                continue;
            }
        }
        kept.push(*line);
    }
    (kept.join("\n").trim_matches('\n').to_string(), sends, sites)
}

// ---- helpers ----

fn ts(value: Option<&Value>) -> f64 {
    match value {
        Some(Value::String(s)) if !s.is_empty() => iso_ts(s).unwrap_or(0.0),
        _ => 0.0,
    }
}

fn blocks(content: Option<&Value>) -> Vec<Map<String, Value>> {
    match content {
        Some(Value::String(s)) => {
            let mut m = Map::new();
            m.insert("type".into(), Value::String("text".into()));
            m.insert("text".into(), Value::String(s.clone()));
            vec![m]
        }
        Some(Value::Array(a)) => a.iter().filter_map(|b| b.as_object().cloned()).collect(),
        _ => Vec::new(),
    }
}

fn btype(b: &Map<String, Value>) -> Option<&str> {
    b.get("type").and_then(Value::as_str)
}

fn texts(blocks: &[Map<String, Value>]) -> Vec<String> {
    blocks
        .iter()
        .filter(|b| btype(b) == Some("text"))
        .map(|b| b.get("text").and_then(Value::as_str).unwrap_or("").to_string())
        .collect()
}

/// First `<tag>...</tag>` body, trimmed (`<tag>\s*(.*?)\s*</tag>`, DOTALL).
fn tag_body<'a>(text: &'a str, tag: &str) -> Option<&'a str> {
    let open = format!("<{tag}>");
    let close = format!("</{tag}>");
    let start = text.find(&open)? + open.len();
    let end = text[start..].find(&close)? + start;
    Some(text[start..end].trim())
}

/// `'<command-name>/model</command-name>...<command-args>sonnet</command-args>'` -> `'⌘ /model sonnet'`.
/// A user record Claude wrote for an inbox message from pc-agent: `origin: {kind: "peer", from: "pc-agent"}`.
fn from_pc_agent(e: &Map<String, Value>) -> bool {
    let origin = e.get("origin");
    origin.and_then(|o| o.get("kind")).and_then(Value::as_str) == Some("peer")
        // = inbox::FROM (spelled out: tests/ include this file without the inbox module)
        && origin.and_then(|o| o.get("from")).and_then(Value::as_str) == Some("pc-agent")
}

/// The text inside Claude's peer wrapper ("Another Claude session sent a message[ while you were
/// working]:\n<text>\n\nThis came from another Claude session …"), or inside a
/// mod's mid-turn rewrite ("The user (from their phone) sent a new message while you were
/// working:\n<text>\n\nAddress the message above as you continue this turn.", in or out of a
/// `<system-reminder>`); the whole text if it is wrapped neither way. The rewrite was shown whole on
/// the phone next to the phone's own bubble of the same message (the user, 12-03).
fn unwrap_peer(text: &str) -> &str {
    const PEER_HEADS: [&str; 2] =
        ["Another Claude session sent a message:\n", "Another Claude session sent a message while you were working:\n"];
    const PEER_TAIL: &str = "\n\nThis came from another Claude session";
    const PHONE_HEAD: &str = "The user (the user, from his phone) sent a new message while you were working:\n";
    const PHONE_TAIL: &str = "\n\nAddress the message above as you continue this turn.";
    let t = text.trim();
    let t = t
        .strip_prefix("<system-reminder>")
        .and_then(|r| r.strip_suffix("</system-reminder>"))
        .map_or(t, str::trim);
    if let Some(rest) = t.strip_prefix(PHONE_HEAD) {
        return rest.strip_suffix(PHONE_TAIL).unwrap_or(rest);
    }
    let Some(rest) = PEER_HEADS.iter().find_map(|h| text.trim_start().strip_prefix(h)) else { return text };
    rest.rfind(PEER_TAIL).map_or(rest, |end| &rest[..end])
}

/// The text the user sent, of a record pc-agent's inbox post made ([`from_pc_agent`]): Claude's own
/// `origin.body` (the bare text; Claude Code 2.1.337, live post 12-07), else the record's text with
/// Claude's wrappers taken off ([`unwrap_peer`], then a bare `<cross-session-message>`).
fn peer_text(e: &Map<String, Value>, joined: &str) -> String {
    if let Some(body) = e.get("origin").and_then(|o| o.get("body")).and_then(Value::as_str) {
        return body.to_owned();
    }
    let t = unwrap_peer(joined);
    strip_cross_session(t).unwrap_or(t).to_owned()
}

/// The inner text of `<cross-session-message from="pc-agent" …>\n<text>\n</cross-session-message>`
/// (attributes `name="value"` in any order; `from` must be pc-agent). None = not that wrapper.
fn strip_cross_session(text: &str) -> Option<&str> {
    let mut rest = text.trim().strip_prefix("<cross-session-message")?;
    let mut from = None;
    loop {
        let r = rest.trim_start_matches(' ');
        if let Some(r) = r.strip_prefix('>') {
            rest = r;
            break;
        }
        if r.len() == rest.len() {
            return None; // an attribute needs a space before it
        }
        let (name, r) = r.split_once("=\"")?;
        if name.is_empty() || !name.bytes().all(|b| b.is_ascii_lowercase() || b == b'-') {
            return None;
        }
        let (value, r) = r.split_once('"')?;
        if name == "from" {
            from = Some(value);
        }
        rest = r;
    }
    if from != Some("pc-agent") {
        return None;
    }
    rest.strip_prefix('\n')?.strip_suffix("\n</cross-session-message>")
}

fn command_line(text: &str) -> Option<String> {
    if let Some(name) = tag_body(text, "command-name") {
        let name = if name.starts_with('/') { name.to_string() } else { format!("/{name}") };
        let args = tag_body(text, "command-args").unwrap_or("");
        return Some(short(format!("⌘ {name} {args}").trim_end(), 80));
    }
    tag_body(text, "bash-input").map(|cmd| format!("💻 {}", short(cmd.split('\n').next().unwrap_or(""), 60)))
}

/// One piece of a reply, in the order Claude Code wrote it (the wire `blocks`).
#[derive(Debug, Clone)]
enum Block {
    Text(String),
    /// An activity line that is no tool call: a slash command, a bash-mode line, a pasted image.
    Note(String),
    Tool(Box<Tool>),
    /// Seconds Claude thought before what follows (0 = not known).
    Thinking(f64),
    /// The conversation was compacted here (`compact_boundary`).
    Compacted { tokens: Option<i64>, trigger: Option<String> },
    /// Claude Code's "while you were away" recap (`away_summary`).
    Recap(String),
}

#[derive(Debug, Clone)]
struct Tool {
    id: String,
    name: String,
    label: String,
    summary: String,
    desc: Option<String>,
    /// From the paired `tool_result` (by `tool_use_id`); None = no result yet.
    result: Option<ToolResult>,
}

/// What the phone gets of a tool's result: already capped when the result is read (the whole
/// output stays in the transcript, served by [`tool_detail`]).
#[derive(Debug, Clone, Default)]
struct ToolResult {
    error: bool,
    /// Errors: the first non-blank line of the output.
    error_line: Option<String>,
    /// The first [`PREVIEW_LINES`] lines of the output (tools where the output says something).
    preview: Vec<String>,
    /// Lines in the whole output.
    lines: usize,
    /// One line in Claude Code's words: "Read 214 lines", "Found 12 files", "Added 3 lines, removed 1".
    note: Option<String>,
    /// Edit / Write: a compact structured patch (see [`diff_view`]).
    diff: Option<Value>,
}

#[derive(Debug)]
struct Msg {
    id: String,
    seq: u64,
    role: &'static str,
    created: f64,
    texts: Vec<String>,
    /// Assistant: the reply in order (texts and activity are kept for the old wire fields).
    blocks: Vec<Block>,
    /// Assistant: seconds the turn took (`turn_duration.durationMs`).
    worked: Option<f64>,
    activity: Vec<String>,
    model: Option<String>,
    error: Option<String>,
    interrupted: bool,
    ended: bool,
    /// raw path -> attachment, None = refused; insertion order kept.
    sends: Vec<(String, Option<Value>)>,
    /// raw path -> the result of a send resolved on a thread of its own (see [`slow_send`]).
    waiting: Vec<(String, Slot)>,
    refused: Vec<String>,
    sites: Vec<String>,
}

/// Where a background send leaves its attachment (None = refused).
type Slot = Arc<std::sync::OnceLock<Option<Value>>>;

enum Sent {
    Now(Option<Value>),
    Later(Slot),
}

/// Sends resolving in the background, by (home, chat, path): a second reader of the same
/// message waits for the same thread instead of starting another.
fn resolving() -> std::sync::MutexGuard<'static, HashMap<(PathBuf, String, PathBuf), Slot>> {
    static MAP: std::sync::OnceLock<std::sync::Mutex<HashMap<(PathBuf, String, PathBuf), Slot>>> = std::sync::OnceLock::new();
    MAP.get_or_init(Default::default).lock().unwrap_or_else(std::sync::PoisonError::into_inner)
}

/// A send that may block on the network or a download (a UNC path, a cloud-only file): it is
/// resolved, vetted and copied off the caller's thread (which may hold the session lock).
fn slow_send(original: &Path) -> bool {
    remote_path(original) || (cfg!(windows) && std::fs::symlink_metadata(original).is_ok_and(|m| cloud_only(&m)))
}

/// `~`-expanded send path.
fn send_path(raw: &str, home: &Path) -> PathBuf {
    if raw == "~" {
        home.to_owned()
    } else if let Some(rest) = raw.strip_prefix("~/").or_else(|| raw.strip_prefix("~\\")) {
        home.join(rest)
    } else {
        PathBuf::from(raw)
    }
}

/// Refusal list on the path as written and as resolved, then the copy. None = not sent.
fn vet_and_copy(files: &dyn SendFiles, home: &Path, chat_id: &str, original: &Path) -> Option<Value> {
    if !original.is_absolute() {
        return None;
    }
    // Resolve every symlink before the denylist check.
    let resolved = resolve_strict(original).ok()?;
    if send_blocked(original, home) || send_blocked(&resolved, home) {
        return None;
    }
    if !resolved.is_file() {
        return None;
    }
    // Never echo error text (it may hold paths or contents).
    let result = files.copy(&resolved, chat_id).ok()?;
    truthy(result.get("id")).then_some(result).filter(Value::is_object)
}

impl Msg {
    fn new(id: String, role: &'static str, created: f64) -> Self {
        Msg {
            id,
            seq: 0,
            role,
            created,
            texts: Vec::new(),
            blocks: Vec::new(),
            worked: None,
            activity: Vec::new(),
            model: None,
            error: None,
            interrupted: false,
            ended: false,
            sends: Vec::new(),
            waiting: Vec::new(),
            refused: Vec::new(),
            sites: Vec::new(),
        }
    }
}

/// Tail one transcript file. Not thread-safe; call `poll()` from one place.
pub struct TranscriptReader {
    pub path: PathBuf,
    pub chat_id: String,
    files: Option<Arc<dyn SendFiles>>,
    pub home: PathBuf,
    /// None = infer from turn-end markers; the session layer sets true/false from hooks.
    pub working: Option<bool>,
    pub events: Vec<Event>,
    offset: u64,
    partial: Vec<u8>,
    msgs: Vec<Msg>,
    by_id: HashMap<String, usize>,
    emitted: HashMap<String, String>,
    dirty: HashSet<String>,
    last_polled: Option<String>,
    /// Activity lines waiting for the next assistant message.
    pending: Vec<String>,
    /// Blocks waiting for the next assistant message (the same notes, a compaction or recap
    /// before any reply).
    pending_blocks: Vec<Block>,
    /// tool_use_id -> (message index, block index) of its tool block, for pairing the result.
    tools: HashMap<String, (usize, usize)>,
    /// Timestamp of the last main-chain entry read (thinking time is measured from it).
    last_ts: f64,
    /// Index of the assistant message being built.
    current: Option<usize>,
    pub ai_title: Option<String>,
    pub custom_title: Option<String>,
    pub continued_in: Option<String>,
    /// The projects folder the file must stay inside; checked before every open.
    pub guard: Option<PathBuf>,
    /// The last read worked (the file was read to its end, or does not exist yet); false after
    /// a refused or failed read (counts derived from it may be short).
    pub ok: bool,
    /// The last read opened the file (it exists). With `ok` and no half-written last line this is
    /// a read that can prove a row absent ([`whole`](Self::whole)); a missing file cannot.
    found: bool,
    /// Live state (live.rs): model and `usage` of the newest main-chain assistant record.
    pub last_usage: Option<(Option<String>, Value)>,
}

/// A link of any kind: symlink, or (Windows) any reparse point such as a junction.
fn is_link(meta: &std::fs::Metadata) -> bool {
    #[cfg(windows)]
    {
        use std::os::windows::fs::MetadataExt;
        if meta.file_attributes() & 0x400 != 0 {
            return true;
        }
    }
    meta.file_type().is_symlink()
}

/// Read-time containment for a transcript under `projects`: Ok(true) = safe to open,
/// Ok(false) = not written yet, Err = refuse (a link in the file or its folder, a metadata error,
/// or a resolved path outside `projects`). Fails closed.
pub fn contained(projects: &Path, path: &Path) -> std::io::Result<bool> {
    use std::io::{Error, ErrorKind};
    let refuse = |why: &str| Err(Error::new(ErrorKind::PermissionDenied, why.to_string()));
    let folder = path.parent().ok_or_else(|| Error::new(ErrorKind::InvalidInput, "no folder"))?;
    for (p, want_file) in [(folder, false), (path, true)] {
        match std::fs::symlink_metadata(p) {
            Err(e) if e.kind() == ErrorKind::NotFound => return Ok(false),
            Err(e) => return Err(e),
            Ok(m) if is_link(&m) => return refuse("link"),
            Ok(m) if m.is_file() != want_file || (!want_file && !m.is_dir()) => return refuse("type"),
            Ok(_) => {}
        }
    }
    let (file, root) = (std::fs::canonicalize(path)?, std::fs::canonicalize(projects)?);
    if file.starts_with(&root) { Ok(true) } else { refuse("outside") }
}

/// A folder to enumerate under `projects`: Ok(true) = a real folder (not a link) whose resolved
/// path is inside `projects`; Ok(false) = missing; Err = refuse. Fails closed.
pub fn dir_contained(projects: &Path, dir: &Path) -> std::io::Result<bool> {
    use std::io::{Error, ErrorKind};
    match std::fs::symlink_metadata(dir) {
        Err(e) if e.kind() == ErrorKind::NotFound => return Ok(false),
        Err(e) => return Err(e),
        Ok(m) if is_link(&m) || !m.is_dir() => return Err(Error::new(ErrorKind::PermissionDenied, "link or type")),
        Ok(_) => {}
    }
    let (real, root) = (std::fs::canonicalize(dir)?, std::fs::canonicalize(projects)?);
    if real.starts_with(&root) { Ok(true) } else { Err(Error::new(ErrorKind::PermissionDenied, "outside")) }
}

/// Open `path` for reading if it is inside `projects` ([`contained`]), then check the opened
/// handle itself: it is a regular file whose final path (Windows: GetFinalPathNameByHandleW;
/// unix: /proc/self/fd) is under the canonical `projects`. A swap between the check and the open
/// is caught on the handle. Ok(None) = not written yet. Fails closed.
pub fn open_contained(projects: &Path, path: &Path) -> std::io::Result<Option<File>> {
    use std::io::{Error, ErrorKind};
    if !contained(projects, path)? {
        return Ok(None);
    }
    let fh = match File::open(path) {
        Err(e) if e.kind() == ErrorKind::NotFound => return Ok(None),
        r => r?,
    };
    if !fh.metadata()?.is_file() {
        return Err(Error::new(ErrorKind::PermissionDenied, "type"));
    }
    let root = std::fs::canonicalize(projects)?;
    let real = handle_path(&fh)?;
    if real.starts_with(&root) { Ok(Some(fh)) } else { Err(Error::new(ErrorKind::PermissionDenied, "outside")) }
}

/// The final path of an open file.
#[cfg(windows)]
pub fn handle_path(fh: &File) -> std::io::Result<PathBuf> {
    use std::os::windows::ffi::OsStringExt;
    use std::os::windows::io::AsRawHandle;
    use windows::Win32::Foundation::HANDLE;
    use windows::Win32::Storage::FileSystem::{FILE_NAME_NORMALIZED, GetFinalPathNameByHandleW};
    let handle = HANDLE(fh.as_raw_handle() as _);
    let mut buf = vec![0u16; 1024];
    loop {
        let n = unsafe { GetFinalPathNameByHandleW(handle, &mut buf, FILE_NAME_NORMALIZED) } as usize;
        if n == 0 {
            return Err(std::io::Error::last_os_error());
        }
        if n < buf.len() {
            // Same form as std::fs::canonicalize (\\?\C:\...), so starts_with compares like for like.
            return Ok(PathBuf::from(std::ffi::OsString::from_wide(&buf[..n])));
        }
        buf.resize(n + 1, 0);
    }
}

/// The final path of an open file.
#[cfg(unix)]
pub fn handle_path(fh: &File) -> std::io::Result<PathBuf> {
    use std::os::unix::io::AsRawFd;
    std::fs::read_link(format!("/proc/self/fd/{}", fh.as_raw_fd()))
}

impl TranscriptReader {
    /// `home` defaults to [`home_dir`].
    pub fn new(
        path: impl Into<PathBuf>,
        chat_id: impl Into<String>,
        files: Option<Arc<dyn SendFiles>>,
        home: Option<PathBuf>,
    ) -> Self {
        TranscriptReader {
            path: path.into(),
            chat_id: chat_id.into(),
            files,
            home: home.unwrap_or_else(home_dir),
            working: None,
            events: Vec::new(),
            offset: 0,
            partial: Vec::new(),
            msgs: Vec::new(),
            by_id: HashMap::new(),
            emitted: HashMap::new(),
            dirty: HashSet::new(),
            last_polled: None,
            pending: Vec::new(),
            pending_blocks: Vec::new(),
            tools: HashMap::new(),
            last_ts: 0.0,
            current: None,
            ai_title: None,
            custom_title: None,
            continued_in: None,
            guard: None,
            ok: true,
            found: false,
            last_usage: None,
        }
    }

    /// 1.9.0 review F1: the last read is proof of what the file holds: it opened the file, read
    /// it to its end, and no last line is half written. A missing transcript (not written yet, or
    /// moved) or a row still being written is not proof that a row is absent: unknown.
    pub fn whole(&self) -> bool {
        self.ok && self.found && self.partial.is_empty()
    }

    fn reset(&mut self) {
        self.offset = 0;
        self.partial.clear();
        self.msgs.clear();
        self.by_id.clear();
        self.emitted.clear();
        self.dirty.clear();
        self.last_polled = None;
        self.pending.clear();
        self.pending_blocks.clear();
        self.tools.clear();
        self.last_ts = 0.0;
        self.current = None;
        self.ai_title = None;
        self.custom_title = None;
        self.continued_in = None;
    }

    // ---- public ----

    pub fn title(&self) -> Option<String> {
        if let Some(t) = self.custom_title.as_ref().filter(|t| !t.is_empty()) {
            return Some(t.clone());
        }
        if let Some(t) = self.ai_title.as_ref().filter(|t| !t.is_empty()) {
            return Some(t.clone());
        }
        self.msgs
            .iter()
            .filter(|m| m.role == "user")
            .map(|m| collapse_ws(&m.texts.join("\n\n")))
            .find(|t| !t.is_empty())
            .map(|t| short(&t, TITLE_MAX))
    }

    /// Changed/new messages since the last poll (upsert by id).
    pub fn poll(&mut self) -> Vec<Message> {
        self.read();
        if let Some(last) = self.msgs.last() {
            self.dirty.insert(last.id.clone());
        }
        if let Some(lp) = self.last_polled.clone() {
            self.dirty.insert(lp);
        }
        for m in self.msgs.iter().filter(|m| !m.waiting.is_empty()) {
            self.dirty.insert(m.id.clone());
        }
        let mut changed = Vec::new();
        for i in 0..self.msgs.len() {
            if !self.dirty.contains(&self.msgs[i].id) {
                continue;
            }
            let snap = self.snapshot(i);
            let key = serde_json::to_string(&snap).unwrap_or_default();
            if self.emitted.get(&snap.id) != Some(&key) {
                self.emitted.insert(snap.id.clone(), key);
                changed.push(snap);
            }
        }
        self.dirty.clear();
        self.last_polled = self.msgs.last().map(|m| m.id.clone());
        changed
    }

    pub fn messages(&mut self) -> Vec<Message> {
        (0..self.msgs.len()).map(|i| self.snapshot(i)).collect()
    }

    /// (seq, created) of every message read so far, in order (cheap: no text is built).
    pub fn timeline(&self) -> Vec<(u64, f64)> {
        self.msgs.iter().map(|m| (m.seq, m.created)).collect()
    }

    // ---- reading ----

    fn read(&mut self) {
        self.ok = false;
        self.found = false;
        let opened = match &self.guard {
            Some(guard) => open_contained(guard, &self.path),
            None => match File::open(&self.path) {
                Err(e) if e.kind() == std::io::ErrorKind::NotFound => Ok(None),
                r => r.map(Some),
            },
        };
        let mut fh = match opened {
            Ok(Some(fh)) => {
                self.found = true;
                fh
            }
            Ok(None) => {
                self.ok = true; // not written yet
                return;
            }
            Err(_) => return,
        };
        let Ok(meta) = fh.metadata() else { return };
        let size = meta.len();
        if size < self.offset {
            // Truncated or replaced: start over. Already-emitted ids re-emit only if they changed.
            let emitted = std::mem::take(&mut self.emitted);
            self.reset();
            self.dirty = emitted.keys().cloned().collect();
            self.emitted = emitted;
        }
        if size == self.offset {
            self.ok = true;
            return;
        }
        if fh.seek(SeekFrom::Start(self.offset)).is_err() {
            return;
        }
        let mut chunk = vec![0u8; READ_CHUNK];
        loop {
            let n = match fh.read(&mut chunk) {
                Ok(0) => {
                    self.ok = true;
                    break;
                }
                Err(_) => break,
                Ok(n) => n,
            };
            self.offset += n as u64;
            let mut data = std::mem::take(&mut self.partial);
            data.extend_from_slice(&chunk[..n]);
            let mut start = 0;
            while let Some(pos) = data[start..].iter().position(|b| *b == b'\n') {
                let line = data[start..start + pos].to_vec();
                self.line(&line);
                start += pos + 1;
            }
            self.partial = data[start..].to_vec();
        }
    }

    fn line(&mut self, raw: &[u8]) {
        let raw = raw.trim_ascii();
        if raw.is_empty() {
            return;
        }
        if let Ok(Value::Object(entry)) = serde_json::from_slice::<Value>(raw) {
            self.entry(&entry);
        }
    }

    // ---- entries ----

    fn entry(&mut self, e: &Map<String, Value>) {
        self.entry_kind(e);
        let t = ts(e.get("timestamp"));
        if t > 0.0 && !truthy(e.get("isSidechain")) {
            self.last_ts = t;
        }
    }

    /// An activity line for the next assistant message (old `activity` and a note block).
    fn note(&mut self, line: String) {
        self.pending_blocks.push(Block::Note(line.clone()));
        self.pending.push(line);
    }

    /// A marker block: on the reply being built (or the last one, between turns), else on the
    /// next reply.
    fn marker(&mut self, block: Block) {
        match self.current {
            Some(i) => {
                self.msgs[i].blocks.push(block);
                self.dirty.insert(self.msgs[i].id.clone());
            }
            None => self.pending_blocks.push(block),
        }
    }

    fn entry_kind(&mut self, e: &Map<String, Value>) {
        let kind = e.get("type").and_then(Value::as_str);
        let s = |k: &str| e.get(k).and_then(Value::as_str).map(str::to_string);
        if kind == Some("ai-title") && s("aiTitle").is_some() {
            let t = s("aiTitle").unwrap_or_default();
            self.ai_title = Some(t.clone());
            self.events.push(Event::Title { title: t, source: "ai".into() });
        } else if kind == Some("custom-title") && s("customTitle").is_some() {
            let t = s("customTitle").unwrap_or_default();
            self.custom_title = Some(t.clone());
            self.events.push(Event::Title { title: t, source: "custom".into() });
        } else if kind == Some("continued-in") && s("continuedInSessionId").is_some() {
            let sid = s("continuedInSessionId").unwrap_or_default();
            self.continued_in = Some(sid.clone());
            self.events.push(Event::ContinuedIn { sid, ts: ts(e.get("timestamp")) });
        } else if truthy(e.get("isSidechain")) {
        } else if kind == Some("user") {
            self.user(e);
        } else if kind == Some("attachment") {
            // inbox-now: a pc-agent inbox message Claude took mid-turn (at a tool boundary) is no
            // user record but a `queued_command` attachment with the bare text and the peer
            // origin: shown as the user's message like the idle-case peer record (so the outbox pairs it).
            // Plan 3.4: what the user types on the PC while Claude works lands the same way with
            // `origin: {kind: "human"}` (no wrapper): shown too. Each record is one message (the
            // text is never also written as a user record), and a phone message pc-agent typed
            // into a PC chat's pane is such a record: the outbox pairs it by text, so it is shown
            // once. Task notifications and other sessions' peer messages stay hidden.
            let Some(a) = e.get("attachment").and_then(Value::as_object) else { return };
            let human = a.get("origin").and_then(|o| o.get("kind")).and_then(Value::as_str) == Some("human");
            if a.get("type").and_then(Value::as_str) != Some("queued_command") || !(human || from_pc_agent(a)) {
                return;
            }
            if a.get("commandMode").and_then(Value::as_str).is_some_and(|m| m != "prompt") {
                return;
            }
            let Some(prompt) = a.get("prompt").filter(|p| p.is_string() || p.is_array()) else { return };
            let mut row = Map::new();
            row.insert("type".into(), Value::from("user"));
            for k in ["uuid", "timestamp"] {
                if let Some(v) = e.get(k) {
                    row.insert(k.into(), v.clone());
                }
            }
            if let Some(o) = a.get("origin") {
                row.insert("origin".into(), o.clone());
            }
            if !human {
                row.insert("isMeta".into(), Value::Bool(true));
            }
            row.insert("message".into(), serde_json::json!({"role": "user", "content": prompt}));
            self.user(&row);
        } else if kind == Some("assistant") {
            self.assistant(e);
        } else if kind == Some("system") {
            self.system(e);
        }
    }

    fn system(&mut self, e: &Map<String, Value>) {
        let subtype = e.get("subtype").and_then(Value::as_str).unwrap_or("");
        if TURN_END_SUBTYPES.contains(&subtype) {
            if let Some(i) = self.current {
                if subtype == "turn_duration"
                    && let Some(ms) = e.get("durationMs").and_then(Value::as_f64).filter(|ms| *ms >= 0.0)
                {
                    self.msgs[i].worked = Some(ms / 1000.0);
                    self.dirty.insert(self.msgs[i].id.clone());
                }
                if !self.msgs[i].ended {
                    self.msgs[i].ended = true;
                    let id = self.msgs[i].id.clone();
                    self.dirty.insert(id.clone());
                    self.events.push(Event::TurnEnd { id, ts: ts(e.get("timestamp")) });
                }
            }
        } else if subtype == "local_command" {
            if let Some(line) = e.get("content").and_then(Value::as_str).and_then(command_line) {
                self.note(line);
            }
        } else if subtype == "compact_boundary" {
            let meta = e.get("compactMetadata");
            let tokens = meta.and_then(|m| m.get("preTokens")).and_then(Value::as_i64);
            let trigger = meta.and_then(|m| m.get("trigger")).and_then(Value::as_str).map(str::to_owned);
            self.marker(Block::Compacted { tokens, trigger });
        } else if subtype == "away_summary" {
            let text = e.get("content").and_then(Value::as_str).unwrap_or("").trim();
            let text = text.strip_suffix("(turn off recaps in /config)").unwrap_or(text).trim_end();
            if !text.is_empty() {
                self.marker(Block::Recap(short(text, RECAP_MAX)));
            }
        }
    }

    fn user(&mut self, e: &Map<String, Value>) {
        // A message pc-agent posted through Claude's inbox (the user's, from the phone) lands as a meta
        // peer record with Claude's wrapper around it: shown as the user's own message, unwrapped.
        let peer = from_pc_agent(e);
        if !peer && (truthy(e.get("isMeta")) || truthy(e.get("isCompactSummary")) || truthy(e.get("isVisibleInTranscriptOnly"))) {
            return;
        }
        let blocks = blocks(e.get("message").and_then(|m| m.get("content")));
        let results: Vec<&Map<String, Value>> = blocks.iter().filter(|b| btype(b) == Some("tool_result")).collect();
        if !results.is_empty() {
            // `toolUseResult` describes the record's one result; with several it can't be told apart.
            let extra = if results.len() == 1 { e.get("toolUseResult") } else { None };
            for r in results {
                self.tool_result(r, extra);
            }
            return;
        }
        let joined = texts(&blocks).join("\n\n");
        let joined = if peer { peer_text(e, &joined) } else { joined };
        let head = joined.trim_start();
        let images = blocks.iter().filter(|b| btype(b) == Some("image")).count();
        if head.starts_with(INTERRUPT_PREFIX) {
            let target = self.current;
            if let Some(i) = target {
                self.msgs[i].interrupted = true;
                self.dirty.insert(self.msgs[i].id.clone());
            }
            self.events.push(Event::Interrupted {
                id: target.map(|i| self.msgs[i].id.clone()),
                ts: ts(e.get("timestamp")),
            });
            return;
        }
        if head.starts_with("<task-notification>") {
            return;
        }
        if ["<command-", "<local-command-", "<bash-input>", "<bash-stdout>", "<bash-stderr>"]
            .iter()
            .any(|p| head.starts_with(p))
        {
            if let Some(line) = command_line(&joined) {
                self.note(line);
            }
            return;
        }
        if joined.trim().is_empty() && images == 0 {
            return;
        }
        let Some(uid) = e.get("uuid").and_then(Value::as_str) else { return };
        if self.by_id.contains_key(uid) {
            return;
        }
        let mut msg = Msg::new(uid.to_string(), "user", ts(e.get("timestamp")));
        msg.texts = if joined.trim().is_empty() {
            vec![IMAGE_LINE.to_string()]
        } else {
            vec![joined.trim_matches('\n').to_string()]
        };
        for _ in 0..images {
            self.note(IMAGE_LINE.to_string());
        }
        let created = msg.created;
        self.add(msg);
        self.current = None;
        self.events.push(Event::User { id: uid.to_string(), ts: created });
    }

    fn assistant(&mut self, e: &Map<String, Value>) {
        let empty = Map::new();
        let message = e.get("message").and_then(Value::as_object).unwrap_or(&empty);
        // Claude Code writes a `<synthetic>` "No response requested." when a turn ends with no text
        // (a background-task notification Claude chose not to answer). It is filler, not a reply:
        // shown, it lands at the bottom of the last real reply (notification turns don't start a
        // message). Skipped whole; the turn's end still comes from `turn_duration`.
        if message.get("model").and_then(Value::as_str) == Some("<synthetic>") {
            let blocks = blocks(message.get("content"));
            let texts = texts(&blocks);
            if !texts.is_empty()
                && texts.iter().all(|t| t.trim() == NO_RESPONSE)
                && !blocks.iter().any(|b| btype(b) == Some("tool_use"))
            {
                return;
            }
        }
        let i = match self.current {
            Some(i) => i,
            None => {
                let Some(uid) = e.get("uuid").and_then(Value::as_str) else { return };
                if self.by_id.contains_key(uid) {
                    return;
                }
                let mut msg = Msg::new(uid.to_string(), "assistant", ts(e.get("timestamp")));
                msg.activity = std::mem::take(&mut self.pending);
                msg.blocks = std::mem::take(&mut self.pending_blocks);
                self.add(msg);
                let i = self.msgs.len() - 1;
                self.current = Some(i);
                i
            }
        };
        let id = self.msgs[i].id.clone();
        self.dirty.insert(id.clone());
        let blocks = blocks(message.get("content"));
        let texts: Vec<String> = texts(&blocks).into_iter().filter(|t| !t.trim().is_empty()).collect();
        let model = message.get("model").and_then(Value::as_str);
        let synthetic_error = model == Some("<synthetic>") && texts.iter().any(|t| t.starts_with("API Error"));
        if truthy(e.get("isApiErrorMessage")) || synthetic_error {
            let joined = texts.join(" ");
            let what = if !joined.is_empty() {
                joined
            } else if truthy(e.get("error")) {
                text_or_empty(e.get("error"))
            } else {
                "API error".to_string()
            };
            let err = short(&what, 300);
            self.msgs[i].error = Some(err.clone());
            self.events.push(Event::Assistant { id, error: Some(err), stop_reason: None, ts: ts(e.get("timestamp")) });
            return;
        }
        if let Some(usage) = message.get("usage").filter(|u| u.is_object()) {
            self.last_usage = Some((model.filter(|m| !m.is_empty() && *m != "<synthetic>").map(str::to_owned), usage.clone()));
        }
        let msg = &mut self.msgs[i];
        if let Some(m) = model.filter(|m| !m.is_empty() && *m != "<synthetic>") {
            msg.model = Some(m.to_string());
        }
        if !texts.is_empty() {
            msg.error = None; // a later real reply supersedes an earlier error (retry)
        }
        msg.texts.extend(texts);
        // Thinking time: from the entry before this one (a prompt or a tool result) to this one.
        let at = ts(e.get("timestamp"));
        let mut thought = if at > 0.0 && self.last_ts > 0.0 { (at - self.last_ts).clamp(0.0, 3600.0) } else { 0.0 };
        let mut new_tools = Vec::new();
        for block in &blocks {
            match btype(block) {
                Some("text") => {
                    let t = block.get("text").and_then(Value::as_str).unwrap_or("");
                    if !t.trim().is_empty() {
                        msg.blocks.push(Block::Text(t.to_string()));
                    }
                }
                Some("tool_use") => {
                    let name = if truthy(block.get("name")) { text_or_empty(block.get("name")) } else { "tool".into() };
                    let input = block.get("input").filter(|v| truthy(Some(v))).cloned().unwrap_or(Value::Object(Map::new()));
                    msg.activity.push(tool_activity(&name, &input));
                    let (label, summary, desc) = tool_view(&name, &input);
                    let id = block.get("id").and_then(Value::as_str).unwrap_or("").to_string();
                    if !id.is_empty() {
                        new_tools.push((id.clone(), msg.blocks.len()));
                    }
                    msg.blocks.push(Block::Tool(Box::new(Tool { id, name, label, summary, desc, result: None })));
                }
                Some("thinking" | "redacted_thinking") => {
                    // Consecutive thinking reads as one "Thought for Ns".
                    if let Some(Block::Thinking(secs)) = msg.blocks.last_mut() {
                        *secs += thought;
                    } else {
                        msg.blocks.push(Block::Thinking(thought));
                    }
                    thought = 0.0;
                }
                _ => {}
            }
        }
        for (id, at) in new_tools {
            self.tools.insert(id, (i, at));
        }
        let stop = message.get("stop_reason").cloned().unwrap_or(Value::Null);
        self.events.push(Event::Assistant { id, error: None, stop_reason: Some(stop), ts: ts(e.get("timestamp")) });
    }

    /// A `tool_result` block: its capped view goes on the tool block with the same id (a result
    /// whose tool_use was never read, e.g. a sidechain's or one before the file's start, is dropped).
    fn tool_result(&mut self, r: &Map<String, Value>, extra: Option<&Value>) {
        let Some(id) = r.get("tool_use_id").and_then(Value::as_str) else { return };
        let Some(&(mi, bi)) = self.tools.get(id) else { return };
        let Some(Block::Tool(tool)) = self.msgs.get_mut(mi).and_then(|m| m.blocks.get_mut(bi)) else { return };
        tool.result = Some(result_view(&tool.name, r, extra));
        self.dirty.insert(self.msgs[mi].id.clone());
    }

    fn add(&mut self, mut msg: Msg) {
        msg.seq = self.msgs.len() as u64 + 1;
        self.dirty.insert(msg.id.clone());
        self.by_id.insert(msg.id.clone(), self.msgs.len());
        self.msgs.push(msg);
    }

    // ---- output ----

    fn status(&self, i: usize) -> &'static str {
        let msg = &self.msgs[i];
        if msg.interrupted {
            return "stopped";
        }
        if msg.error.is_some() {
            return "error";
        }
        let last = i + 1 == self.msgs.len();
        let working = self.working.unwrap_or(!msg.ended);
        if last && working { "streaming" } else { "done" }
    }

    fn directives(&mut self, i: usize, text: &str) -> String {
        let (clean, sends, sites) = extract_directives(text);
        for raw in sends {
            if self.msgs[i].sends.iter().any(|(r, _)| *r == raw) {
                continue;
            }
            let attachment = match self.msgs[i].waiting.iter().position(|(r, _)| *r == raw) {
                Some(at) => match self.msgs[i].waiting[at].1.get().cloned() {
                    Some(done) => {
                        self.msgs[i].waiting.remove(at);
                        done
                    }
                    None => continue,
                },
                None => match self.send(&raw) {
                    Sent::Now(attachment) => attachment,
                    Sent::Later(slot) => {
                        self.msgs[i].waiting.push((raw, slot));
                        continue;
                    }
                },
            };
            if attachment.is_none() {
                self.msgs[i].refused.push(format!("⛔ not sending {}", basename(&raw)));
            }
            self.msgs[i].sends.push((raw, attachment));
        }
        for raw in sites {
            if !self.msgs[i].sites.contains(&raw) {
                self.msgs[i].sites.push(raw.clone());
                self.events.push(Event::Site { id: self.msgs[i].id.clone(), path: raw });
            }
        }
        if let Some(files) = &self.files {
            for attachment in self.msgs[i].sends.iter().filter_map(|(_, a)| a.as_ref()) {
                files.recheck(attachment);
            }
        }
        clean
    }

    fn send(&self, raw: &str) -> Sent {
        let Some(files) = self.files.clone() else { return Sent::Now(None) };
        let original = send_path(raw, &self.home);
        if !slow_send(&original) {
            return Sent::Now(vet_and_copy(&*files, &self.home, &self.chat_id, &original));
        }
        let key = (self.home.clone(), self.chat_id.clone(), original);
        let mut map = resolving();
        if let Some(slot) = map.get(&key) {
            return Sent::Later(slot.clone());
        }
        let slot: Slot = Arc::default();
        map.insert(key.clone(), slot.clone());
        drop(map);
        let (done, k) = (slot.clone(), key.clone());
        let spawned = std::thread::Builder::new().name("cbox-send-resolve".into()).spawn(move || {
            let _ = done.set(vet_and_copy(&*files, &k.0, &k.1, &k.2));
            resolving().remove(&k);
        });
        if spawned.is_err() {
            resolving().remove(&key);
            let _ = slot.set(None);
        }
        Sent::Later(slot)
    }

    fn snapshot(&mut self, i: usize) -> Message {
        let mut text = self.msgs[i].texts.join("\n\n");
        let mut parts = Vec::new();
        if self.msgs[i].role == "assistant" {
            text = self.directives(i, &text);
            parts = text_parts(&self.msgs[i].texts, &text);
        }
        let status = if self.msgs[i].role == "user" { "done" } else { self.status(i) };
        let msg = &self.msgs[i];
        let blocks = if msg.role == "assistant" { blocks_wire(&msg.blocks, &msg.refused, status) } else { Vec::new() };
        Message {
            id: msg.id.clone(),
            chat_id: self.chat_id.clone(),
            seq: msg.seq,
            role: msg.role.to_string(),
            text,
            parts,
            status: status.to_string(),
            activity: msg.activity.iter().chain(&msg.refused).cloned().collect(),
            attachments: msg.sends.iter().filter_map(|(_, a)| a.clone()).collect(),
            created: msg.created,
            model: msg.model.clone(),
            error: msg.error.clone(),
            agents: Vec::new(),
            sites: Vec::new(),
            blocks,
            worked_secs: msg.worked.map(|s| s.round() as u64),
        }
    }
}

// ---- blocks: the wire form (plan 3.1, 3.5, 4.1-4.4; contract in blocks-contract.md) ----

/// Output lines a tool row previews.
pub const PREVIEW_LINES: usize = 3;
/// Longest previewed output line, diff line, error line (chars).
pub const LINE_MAX: usize = 160;
/// Diff lines a tool row carries (all hunks together).
pub const DIFF_LINES: usize = 20;
/// Longest recap text.
const RECAP_MAX: usize = 600;
/// Bytes the non-text blocks of one message may take on the wire. Past it, the oldest tools
/// lose their diff, then their preview, then whole old tool rows fold into one `elided` block.
pub const BLOCKS_BUDGET: usize = 24 * 1024;

/// `s` cut to `n` chars with "…" (whitespace kept, unlike [`short`]).
fn cut(s: &str, n: usize) -> String {
    if s.chars().count() <= n {
        return s.to_string();
    }
    let mut out: String = s.chars().take(n.saturating_sub(1)).collect();
    out.push('…');
    out
}

/// The text of a `tool_result`'s content (a string, or text blocks) and its image count.
fn result_text(r: &Map<String, Value>) -> (String, usize) {
    match r.get("content") {
        Some(Value::String(s)) => (s.clone(), 0),
        Some(Value::Array(a)) => {
            let texts: Vec<&str> = a.iter().filter(|b| b.get("type").and_then(Value::as_str) == Some("text"))
                .filter_map(|b| b.get("text").and_then(Value::as_str)).collect();
            let images = a.iter().filter(|b| b.get("type").and_then(Value::as_str) == Some("image")).count();
            (texts.join("\n"), images)
        }
        _ => (String::new(), 0),
    }
}

/// Tool output as lines: CRLF folded, Claude Code's `<tool_use_error>` wrapper dropped, trailing
/// blank lines dropped.
fn output_lines(text: &str) -> Vec<&str> {
    let text = text.trim_end();
    let text = text.strip_prefix("<tool_use_error>").map_or(text, |t| t.strip_suffix("</tool_use_error>").unwrap_or(t));
    text.lines().map(|l| l.strip_suffix('\r').unwrap_or(l)).collect()
}

/// A compact structured patch of an Edit/Write result: `{added, removed, hunks: [{old_start,
/// new_start, lines}], truncated?}`; lines keep their `+`/`-`/` ` prefix, ≤ [`DIFF_LINES`] in all,
/// each ≤ [`LINE_MAX`] chars. A new file (`type: create`) is all `+` lines. None = no patch.
fn diff_view(extra: Option<&Value>) -> Option<Value> {
    diff_view_n(extra, DIFF_LINES, LINE_MAX)
}

fn diff_view_n(extra: Option<&Value>, max_lines: usize, line_max: usize) -> Option<Value> {
    let x = extra?.as_object()?;
    let mut hunks: Vec<(i64, i64, Vec<String>)> = Vec::new();
    if let Some(patch) = x.get("structuredPatch").and_then(Value::as_array).filter(|p| !p.is_empty()) {
        for h in patch {
            let lines = h.get("lines").and_then(Value::as_array).map(|l| l.iter().filter_map(Value::as_str).map(str::to_owned).collect()).unwrap_or_default();
            let n = |k: &str| h.get(k).and_then(Value::as_i64).unwrap_or(0);
            hunks.push((n("oldStart"), n("newStart"), lines));
        }
    } else if x.get("type").and_then(Value::as_str) == Some("create") {
        let content = x.get("content").and_then(Value::as_str)?;
        hunks.push((0, 1, output_lines(content).iter().map(|l| format!("+{l}")).collect()));
    } else {
        return None;
    }
    let count = |c: char| hunks.iter().flat_map(|h| &h.2).filter(|l| l.starts_with(c)).count();
    let (added, removed) = (count('+'), count('-'));
    let (mut left, mut truncated, mut out) = (max_lines, false, Vec::new());
    for (old_start, new_start, lines) in hunks {
        if left == 0 {
            truncated = true;
            break;
        }
        truncated |= lines.len() > left;
        let kept: Vec<String> = lines.iter().take(left).map(|l| cut(l, line_max)).collect();
        left -= kept.len();
        out.push(serde_json::json!({"old_start": old_start, "new_start": new_start, "lines": kept}));
    }
    let mut v = serde_json::json!({"added": added, "removed": removed, "hunks": out});
    if truncated {
        v["truncated"] = Value::Bool(true);
    }
    Some(v)
}

fn plural(n: usize, one: &str) -> String {
    format!("{n} {one}{}", if n == 1 { "" } else { "s" })
}

/// The capped view of one tool result (plan 4.1 output, 4.2 error, 4.3 diff).
fn result_view(name: &str, r: &Map<String, Value>, extra: Option<&Value>) -> ToolResult {
    let (text, images) = result_text(r);
    let lines = output_lines(&text);
    let error = truthy(r.get("is_error"));
    let first = |n: usize| -> Vec<String> {
        lines.iter().skip_while(|l| l.trim().is_empty()).take(n).map(|l| cut(l, LINE_MAX)).collect()
    };
    let mut v = ToolResult { error, lines: lines.len(), ..Default::default() };
    if error {
        v.error_line = first(1).pop();
        v.preview = first(PREVIEW_LINES);
        return v;
    }
    let num = |k: &str| extra.and_then(|x| x.get(k)).and_then(Value::as_u64).map(|n| n as usize);
    match name {
        "Read" => {
            let n = extra.and_then(|x| x.get("file")).and_then(|f| f.get("numLines")).and_then(Value::as_u64).map_or(lines.len(), |n| n as usize);
            v.note = Some(if images > 0 { "Read image".into() } else { format!("Read {}", plural(n, "line")) });
        }
        "Edit" | "MultiEdit" | "Write" | "NotebookEdit" => {
            v.diff = diff_view(extra);
            v.note = v.diff.as_ref().map(|d| {
                let (a, r) = (d["added"].as_u64().unwrap_or(0) as usize, d["removed"].as_u64().unwrap_or(0) as usize);
                match (a, r) {
                    (a, 0) => format!("Added {}", plural(a, "line")),
                    (0, r) => format!("Removed {}", plural(r, "line")),
                    (a, r) => format!("Added {}, removed {r}", plural(a, "line")),
                }
            });
        }
        "Grep" | "Glob" => {
            let mode = extra.and_then(|x| x.get("mode")).and_then(Value::as_str);
            v.note = match (mode, num("numFiles"), num("numLines")) {
                (Some("content"), _, Some(n)) => Some(format!("Found {}", plural(n, "line"))),
                (_, Some(n), _) => Some(format!("Found {}", plural(n, "file"))),
                _ => None,
            };
            v.preview = first(PREVIEW_LINES);
        }
        _ => {
            v.preview = first(PREVIEW_LINES);
            if v.preview.is_empty() && images > 0 {
                v.note = Some(plural(images, "image"));
            }
        }
    }
    v
}

fn block_wire(block: &Block, status: &str) -> Option<Value> {
    use serde_json::json;
    Some(match block {
        Block::Text(t) => {
            let clean = extract_directives(t).0;
            if clean.trim().is_empty() {
                return None;
            }
            json!({"kind": "text", "text": clean})
        }
        Block::Note(line) => json!({"kind": "note", "text": line}),
        Block::Thinking(secs) => {
            let mut v = json!({"kind": "thinking"});
            if *secs >= 1.0 {
                v["secs"] = json!(secs.round() as u64);
            }
            v
        }
        Block::Compacted { tokens, trigger } => {
            let mut v = json!({"kind": "compacted"});
            if let Some(t) = tokens {
                v["tokens"] = json!(t);
            }
            if let Some(t) = trigger {
                v["trigger"] = json!(t);
            }
            v
        }
        Block::Recap(text) => json!({"kind": "recap", "text": text}),
        Block::Tool(tool) => {
            let state = match &tool.result {
                Some(r) if r.error => "error",
                Some(_) => "ok",
                // No result: still running while the reply streams; else it never finished.
                None if status == "streaming" => "running",
                None => "stopped",
            };
            let mut v = json!({"kind": "tool", "id": tool.id, "name": tool.name, "label": tool.label,
                               "summary": tool.summary, "status": state});
            if let Some(d) = &tool.desc {
                v["desc"] = json!(d);
            }
            if let Some(r) = &tool.result {
                if let Some(e) = &r.error_line {
                    v["error_line"] = json!(e);
                }
                if let Some(n) = &r.note {
                    v["note"] = json!(n);
                }
                if !r.preview.is_empty() {
                    v["output_preview"] = json!(r.preview);
                }
                v["output_lines"] = json!(r.lines);
                if let Some(d) = &r.diff {
                    v["diff"] = d.clone();
                }
            }
            v
        }
    })
}

/// A message's blocks on the wire, refused sends as notes at the end, fitted to [`BLOCKS_BUDGET`].
fn blocks_wire(blocks: &[Block], refused: &[String], status: &str) -> Vec<Value> {
    let mut out: Vec<Value> = blocks.iter().filter_map(|b| block_wire(b, status)).collect();
    out.extend(refused.iter().map(|r| serde_json::json!({"kind": "note", "text": r})));
    fit_blocks(&mut out, BLOCKS_BUDGET);
    out
}

fn wire_len(v: &Value) -> usize {
    serde_json::to_string(v).map_or(0, |s| s.len())
}

/// Bound the non-text blocks to `budget` bytes, newest first: a block keeps its detail while it
/// fits; past that it goes without `diff` and `output_preview`; once even that does not fit, it
/// and every older non-text block fold into one `{kind: "elided", tools: n}` where the oldest one
/// was. Text is never cut (it is the reply itself, also in `text`).
fn fit_blocks(out: &mut Vec<Value>, budget: usize) {
    let is_text = |v: &Value| v["kind"] == "text";
    if out.iter().filter(|v| !is_text(v)).map(wire_len).sum::<usize>() <= budget {
        return;
    }
    let (mut total, mut cut_from) = (0usize, None);
    for (i, v) in out.iter_mut().enumerate().rev() {
        if is_text(v) {
            continue;
        }
        let full = wire_len(v);
        if total + full <= budget {
            total += full;
            continue;
        }
        if let Some(obj) = v.as_object_mut() {
            obj.remove("diff");
            obj.remove("output_preview");
        }
        let slim = wire_len(v);
        if total + slim <= budget {
            total += slim;
            continue;
        }
        cut_from = Some(i);
        break;
    }
    let Some(last) = cut_from else { return };
    let (mut tools, mut at, mut kept) = (0usize, None, Vec::with_capacity(out.len()));
    for (i, v) in out.drain(..).enumerate() {
        if i <= last && !is_text(&v) {
            tools += usize::from(v["kind"] == "tool");
            at.get_or_insert(kept.len());
            continue;
        }
        kept.push(v);
    }
    kept.insert(at.unwrap_or(0), serde_json::json!({"kind": "elided", "tools": tools}));
    *out = kept;
}

// ---- one tool call in full (the lazy route, plan 4.1) ----

/// Most bytes of a tool's output [`tool_detail`] returns.
pub const DETAIL_OUTPUT_MAX: usize = 256 * 1024;
/// Most bytes of a tool's input (as JSON) [`tool_detail`] returns whole; a bigger one comes as
/// cut text in `input_text`.
pub const DETAIL_INPUT_MAX: usize = 64 * 1024;
/// Diff lines [`tool_detail`] returns.
pub const DETAIL_DIFF_LINES: usize = 1000;

/// A tool_use id as Claude Code writes them (`toolu_…`): 1-128 of `[A-Za-z0-9_-]`. Anything else
/// is never looked up.
pub fn valid_tool_id(id: &str) -> bool {
    (1..=128).contains(&id.len()) && id.bytes().all(|b| b.is_ascii_alphanumeric() || b == b'_' || b == b'-')
}

/// `s` cut to at most `max` bytes on a char boundary.
fn cut_bytes(s: &str, max: usize) -> (&str, bool) {
    if s.len() <= max {
        return (s, false);
    }
    let mut end = max;
    while !s.is_char_boundary(end) {
        end -= 1;
    }
    (&s[..end], true)
}

/// Plan 4.1: one tool call of a transcript in full (capped), found by its tool_use id: `{id,
/// name, label, summary, input | input_text, status: ok|error|pending, output, output_truncated,
/// output_lines, images, diff?}`. Ok(None) = the file holds no such call. Reads only `path`
/// (opened through [`open_contained`] when `projects` is given) and returns only what that
/// transcript holds about this one call.
pub fn tool_detail(projects: Option<&Path>, path: &Path, tool_use_id: &str) -> std::io::Result<Option<Value>> {
    use std::io::{BufRead, BufReader};
    if !valid_tool_id(tool_use_id) {
        return Ok(None);
    }
    let file = match projects {
        Some(p) => open_contained(p, path)?,
        None => match File::open(path) {
            Err(e) if e.kind() == std::io::ErrorKind::NotFound => None,
            r => Some(r?),
        },
    };
    let Some(file) = file else { return Ok(None) };
    let needle = format!("\"{tool_use_id}\"");
    let needle = needle.as_bytes();
    let (mut call, mut result): (Option<(String, Value)>, Option<(Map<String, Value>, Option<Value>)>) = (None, None);
    for line in BufReader::new(file).split(b'\n') {
        let line = line?;
        if !line.windows(needle.len()).any(|w| w == needle) {
            continue;
        }
        let Ok(Value::Object(e)) = serde_json::from_slice::<Value>(line.trim_ascii()) else { continue };
        let content = blocks(e.get("message").and_then(|m| m.get("content")));
        match e.get("type").and_then(Value::as_str) {
            Some("assistant") => {
                if let Some(b) = content.iter().find(|b| btype(b) == Some("tool_use") && b.get("id").and_then(Value::as_str) == Some(tool_use_id)) {
                    let name = text_or_empty(b.get("name"));
                    call = Some((if name.is_empty() { "tool".into() } else { name }, b.get("input").cloned().unwrap_or(Value::Null)));
                }
            }
            Some("user") => {
                let results: Vec<&Map<String, Value>> = content.iter().filter(|b| btype(b) == Some("tool_result")).collect();
                if let Some(r) = results.iter().find(|r| r.get("tool_use_id").and_then(Value::as_str) == Some(tool_use_id)) {
                    let extra = if results.len() == 1 { e.get("toolUseResult").cloned() } else { None };
                    result = Some(((*r).clone(), extra));
                }
            }
            _ => {}
        }
    }
    if call.is_none() && result.is_none() {
        return Ok(None);
    }
    let (name, input) = call.unwrap_or_else(|| ("tool".into(), Value::Null));
    let (label, summary, _) = tool_view(&name, &input);
    let mut v = serde_json::json!({"id": tool_use_id, "name": name, "label": label, "summary": summary});
    let raw = serde_json::to_string(&input).unwrap_or_default();
    if raw.len() <= DETAIL_INPUT_MAX {
        v["input"] = input;
    } else {
        v["input_text"] = Value::String(cut_bytes(&raw, DETAIL_INPUT_MAX).0.to_string());
    }
    match result {
        None => v["status"] = "pending".into(),
        Some((r, extra)) => {
            let (text, images) = result_text(&r);
            let (output, cut) = cut_bytes(&text, DETAIL_OUTPUT_MAX);
            v["status"] = (if truthy(r.get("is_error")) { "error" } else { "ok" }).into();
            v["output"] = output.into();
            v["output_truncated"] = cut.into();
            v["output_lines"] = output_lines(&text).len().into();
            v["images"] = images.into();
            if let Some(d) = diff_view_n(extra.as_ref(), DETAIL_DIFF_LINES, 400) {
                v["diff"] = d;
            }
        }
    }
    Ok(Some(v))
}

#[cfg(test)]
mod drop_tests {
    use super::*;
    use serde_json::json;
    use std::io::Write;

    #[test]
    fn image_kinds_and_mimes() {
        for (n, m) in [("a.png", "image/png"), ("b.JPG", "image/jpeg"), ("c.jpeg", "image/jpeg"), ("d.gif", "image/gif"), ("e.webp", "image/webp"), ("f.heic", "image/heic")] {
            assert_eq!(send_mime(n), (m, "image"), "{n}");
        }
        assert_eq!(send_mime("r.pdf"), ("application/pdf", "file"));
        assert_eq!(send_mime("x.svg"), ("application/octet-stream", "file"));
        assert_eq!(send_mime("noext"), ("application/octet-stream", "file"));
    }

    #[test]
    fn drop_names_are_valid_and_stable() {
        let a = drop_name(Path::new("/x/plot.png"), 10, 5);
        assert!(a.starts_with("plot-") && a.ends_with(".png") && a.len() == "plot-".len() + 8 + 4, "{a}");
        assert_eq!(a, drop_name(Path::new("/x/plot.png"), 10, 5));
        assert_ne!(a, drop_name(Path::new("/x/plot.png"), 11, 5));
        assert_ne!(a, drop_name(Path::new("/y/plot.png"), 10, 5));
        for raw in ["/x/a:b*c?.png", "/x/.hub-upload-x", "/x/...", "/x/con.txt", "/x/f.not-an-ext!"] {
            let n = drop_name(Path::new(raw), 1, 1);
            assert!(!n.starts_with('.') && !n.contains([':', '*', '?']), "{raw} -> {n}");
            assert!(!n.to_lowercase().starts_with("con."), "{raw} -> {n}");
        }
    }

    fn reader_with(dir: &Path, body: &str) -> TranscriptReader {
        let path = dir.join("t.jsonl");
        let mut fh = File::create(&path).unwrap();
        for v in [
            json!({"type": "user", "uuid": "u1", "timestamp": "2026-11-21T10:00:00Z", "message": {"role": "user", "content": "show"}}),
            json!({"type": "assistant", "uuid": "a1", "timestamp": "2026-11-21T10:00:01Z",
                   "message": {"id": "m-a1", "role": "assistant", "content": [{"type": "text", "text": body}], "stop_reason": "end_turn"}}),
        ] {
            writeln!(fh, "{v}").unwrap();
        }
        let files: Arc<dyn SendFiles> = Arc::new(DropFiles::new(dir.join("PhoneDrop")));
        TranscriptReader::new(&path, "chat-1", Some(files), Some(dir.join("home")))
    }

    #[test]
    fn send_copies_into_phonedrop_once_with_image_kind() {
        let tmp = tempfile::tempdir().unwrap();
        let pic = tmp.path().join("work").join("chart.png");
        std::fs::create_dir_all(pic.parent().unwrap()).unwrap();
        std::fs::write(&pic, b"\x89PNG fake").unwrap();
        let body = format!("Here:\n[[send:{}]]", pic.display());
        let drop = tmp.path().join("PhoneDrop");
        let mut ids = Vec::new();
        for _ in 0..2 {
            // A fresh reader each time (as all_messages makes): the copy is reused, not duplicated.
            let msgs = reader_with(tmp.path(), &body).poll();
            let a = &msgs.last().unwrap().attachments;
            assert_eq!(a.len(), 1, "{msgs:?}");
            assert_eq!((a[0]["name"].as_str(), a[0]["mime"].as_str(), a[0]["kind"].as_str(), a[0]["size"].as_u64()),
                       (Some("chart.png"), Some("image/png"), Some("image"), Some(9)));
            assert_eq!(std::fs::read(drop.join(a[0]["id"].as_str().unwrap())).unwrap(), b"\x89PNG fake");
            ids.push(a[0]["id"].clone());
        }
        assert_eq!(ids[0], ids[1]);
        assert_eq!(std::fs::read_dir(&drop).unwrap().count(), 1);
    }

    /// The video helper's frame cache (`%LOCALAPPDATA%\cbox-video`) is sendable; pc-agent's own
    /// data folder (`%LOCALAPPDATA%\home-hub`) is not.
    #[test]
    fn send_blocked_allows_the_video_cache_only() {
        let home = Path::new("/u/the user");
        let local = home.join("AppData").join("Local");
        assert!(!send_blocked(&local.join("cbox-video").join("abc123").join("frames").join("f_000012.jpg"), home));
        assert!(!send_blocked(&local.join("cbox-video").join("abc123").join("sheet.jpg"), home));
        assert!(send_blocked(&local.join("home-hub").join("cbox_video.py"), home));
        assert!(send_blocked(&local.join("home-hub").join("cbox").join("x").join("guide.md"), home));
    }

    /// The agent's own state dir (`--dir`: `.token`, `cbox.json`, `agent.log`, `cbox/`) is never
    /// sent, on any machine; its `PhoneDrop` (attachments) stays sendable.
    #[test]
    fn send_blocked_covers_the_agent_dir_but_not_its_phonedrop() {
        let home = Path::new("/home/u");
        let dir = home.join("home-hub").join("laptop-agent");
        let dirs = [dir.clone()];
        for f in [".token", "cbox.json", "agent.log", "pc-agent"] {
            assert!(send_blocked_with(&dir.join(f), home, &dirs), "{f} must be refused");
        }
        assert!(send_blocked_with(&dir.join("cbox").join("abc").join("settings.json"), home, &dirs));
        assert!(!send_blocked_with(&dir.join("PhoneDrop").join("photo-1a2b3c4d.jpg"), home, &dirs));
        assert!(!send_blocked_with(&home.join("hub-sessions").join("out.png"), home, &dirs));
        assert!(!send_blocked_with(&dir.join(".token"), home, &[]), "no agent dir registered = old list");
    }

    /// End to end: once the agent registers its dir, `[[send:]]` of `.token` (as written and via a
    /// symlink) is refused while a PhoneDrop file still goes through.
    #[cfg(unix)]
    #[test]
    fn registered_agent_dir_refuses_the_token() {
        let tmp = tempfile::tempdir().unwrap();
        let dir = tmp.path().join("laptop-agent");
        let drop = dir.join("PhoneDrop");
        std::fs::create_dir_all(&drop).unwrap();
        std::fs::write(dir.join(".token"), "sekrit").unwrap();
        std::fs::write(drop.join("pic.png"), "png").unwrap();
        let outside = tmp.path().join("work");
        std::fs::create_dir_all(&outside).unwrap();
        std::os::unix::fs::symlink(dir.join(".token"), outside.join("t.txt")).unwrap();
        block_agent_dir(&dir);
        let files = DropFiles::new(tmp.path().join("out"));
        let home = tmp.path().join("home");
        assert!(vet_and_copy(&files, &home, "c", &dir.join(".token")).is_none());
        assert!(vet_and_copy(&files, &home, "c", &outside.join("t.txt")).is_none(), "symlink resolved");
        assert!(vet_and_copy(&files, &home, "c", &drop.join("pic.png")).is_some());
    }

    /// A file over `sync_max` is copied on a thread of its own (the caller may hold the session
    /// lock): the attachment comes back at once and the copy shows up complete, once.
    #[test]
    fn large_sends_copy_off_the_callers_thread() {
        let tmp = tempfile::tempdir().unwrap();
        let big = tmp.path().join("clip.mp4");
        std::fs::write(&big, vec![7u8; 4096]).unwrap();
        let drop = tmp.path().join("PhoneDrop");
        let files = DropFiles { dir: drop.clone(), sync_max: 1024, total_max: MAX_SEND_TOTAL_BYTES };
        let a = files.copy(&big, "c").unwrap();
        let again = files.copy(&big, "c").unwrap();
        assert_eq!(a, again, "same id while the copy runs");
        assert_eq!((a["size"].as_u64(), a["mime"].as_str(), a["kind"].as_str()), (Some(4096), Some("video/mp4"), Some("file")));
        let dest = drop.join(a["id"].as_str().unwrap());
        assert!((0..200).any(|_| {
            std::thread::sleep(std::time::Duration::from_millis(10));
            std::fs::metadata(&dest).is_ok_and(|m| m.len() == 4096)
        }), "the copy never landed");
        assert_eq!(std::fs::read(&dest).unwrap(), vec![7u8; 4096]);
        std::thread::sleep(std::time::Duration::from_millis(50));
        let names: Vec<String> = std::fs::read_dir(&drop).unwrap().map(|e| e.unwrap().file_name().to_string_lossy().into_owned()).collect();
        assert_eq!(names.len(), 1, "no temp leftovers or duplicates: {names:?}");
        // At or under the cap: copied before copy() returns.
        let small = tmp.path().join("s.png");
        std::fs::write(&small, b"png").unwrap();
        let s = DropFiles::new(drop.clone()).copy(&small, "c").unwrap();
        assert_eq!(std::fs::read(drop.join(s["id"].as_str().unwrap())).unwrap(), b"png");
    }

    /// Review the user P1: sent copies are bounded together (phone uploads don't count), and a copy is
    /// exactly the size the attachment reports: a source that grew is refused, nothing left behind.
    #[test]
    fn sends_have_an_aggregate_cap_and_an_exact_size() {
        let tmp = tempfile::tempdir().unwrap();
        let drop = tmp.path().join("PhoneDrop");
        std::fs::create_dir_all(&drop).unwrap();
        std::fs::write(drop.join("old-0a1b2c3d.mp4"), vec![1u8; 3000]).unwrap();
        std::fs::write(drop.join("phone upload.jpg"), vec![1u8; 10_000]).unwrap();
        assert_eq!(sent_bytes(&drop), 3000);
        let files = DropFiles { dir: drop.clone(), sync_max: 1 << 20, total_max: 4096 };
        let (big, small) = (tmp.path().join("big.bin"), tmp.path().join("small.bin"));
        std::fs::write(&big, vec![2u8; 2000]).unwrap();
        std::fs::write(&small, vec![3u8; 1000]).unwrap();
        assert!(files.copy(&big, "c").is_err(), "3000 + 2000 is over 4096");
        let ok = files.copy(&small, "c").unwrap();
        assert_eq!(std::fs::metadata(drop.join(ok["id"].as_str().unwrap())).unwrap().len(), 1000);
        assert!(files.copy(&small, "c").is_ok(), "an existing copy is reused, not counted twice");
        // The source grew after its size was read: refused, no copy and no temp file.
        let dest = drop.join("grown-00000000.bin");
        assert!(write_copy(&big, &drop, &dest, 1500).is_err());
        assert!(write_copy(&big, &drop, &dest, 2500).is_err(), "shrank");
        assert!(!dest.exists());
        assert!(std::fs::read_dir(&drop).unwrap().all(|e| !e.unwrap().file_name().to_string_lossy().starts_with(".hub-upload-")));
        write_copy(&big, &drop, &dest, 2000).unwrap();
        assert_eq!(std::fs::metadata(&dest).unwrap().len(), 2000);
    }

    fn poll_until(reader: &mut TranscriptReader, ok: impl Fn(&Message) -> bool) -> Message {
        for _ in 0..300 {
            if let Some(m) = reader.poll().into_iter().find(|m| m.role == "assistant").filter(|m| ok(m)) {
                return m;
            }
            std::thread::sleep(std::time::Duration::from_millis(10));
        }
        panic!("never: {:?}", reader.messages());
    }

    /// Review J P2: a UNC path (a dead host waits out the SMB timeout) is resolved, vetted and
    /// copied on a thread of its own; the attachment (or refusal) arrives on a later poll.
    #[test]
    fn unc_sends_resolve_off_the_callers_thread() {
        for unc in [r"\\server\share\a.png", r"\\?\UNC\server\share\a.png", "//server/share/a.png", r"\/srv\x"] {
            assert!(remote_path(Path::new(unc)), "{unc}");
        }
        for local in [r"\\?\C:\Users\a.png", r"\\.\C:\a.png", r"C:\Users\a.png", "/tmp/a.png", "/"] {
            assert!(!remote_path(Path::new(local)), "{local}");
        }
        let tmp = tempfile::tempdir().unwrap();
        let pic = tmp.path().join("work").join("chart.png");
        std::fs::create_dir_all(pic.parent().unwrap()).unwrap();
        std::fs::write(&pic, b"\x89PNG fake").unwrap();
        // On Linux `//tmp/...` is a local path that looks like a UNC one: it takes the slow road.
        // Windows has no local path that looks like UNC (`/C:\...` is not even absolute there), so
        // the picture goes as Claude writes it (`C:\...`, sent at once) and only the UNC send waits.
        let shown = if cfg!(windows) { pic.display().to_string() } else { format!("/{}", pic.display()) };
        let body = format!("Here:\n[[send:{shown}]]\n[[send:\\\\server\\share\\gone.png]]");
        let mut reader = reader_with(tmp.path(), &body);
        let first = reader.poll().into_iter().find(|m| m.role == "assistant").unwrap();
        assert!(first.activity.is_empty(), "the UNC refusal comes later: {first:?}");
        if cfg!(windows) {
            assert_eq!(first.attachments.len(), 1, "a C:\\ path sends at once: {first:?}");
        } else {
            assert!(first.attachments.is_empty(), "nothing yet: {first:?}");
        }
        assert!(!first.text.contains("[[send:"), "{first:?}");
        let done = poll_until(&mut reader, |m| m.attachments.len() == 1 && !m.activity.is_empty());
        assert_eq!(done.attachments[0]["name"].as_str(), Some("chart.png"));
        assert_eq!(done.activity, vec!["⛔ not sending gone.png".to_string()]);
        let id = done.attachments[0]["id"].as_str().unwrap();
        assert_eq!(std::fs::read(tmp.path().join("PhoneDrop").join(id)).unwrap(), b"\x89PNG fake");
        assert!(reader.poll().into_iter().all(|m| m.role != "assistant"), "settled: not emitted again");
        assert_eq!(reader.messages().last().unwrap().attachments.len(), 1, "one attachment per send");
    }

    /// Review J P2: a background copy that failed (disk full, locked file) is tried again when
    /// the message is read again and the copy is still missing: same attachment id, at most
    /// SEND_RETRIES more times, with a pause between tries.
    #[cfg(unix)]
    #[test]
    fn a_failed_background_copy_is_retried_under_the_same_id() {
        use std::os::unix::fs::PermissionsExt;
        let tmp = tempfile::tempdir().unwrap();
        let clip = tmp.path().join("clip.mp4");
        std::fs::write(&clip, vec![5u8; 2048]).unwrap();
        std::fs::set_permissions(&clip, std::fs::Permissions::from_mode(0o000)).unwrap();
        let path = tmp.path().join("t.jsonl");
        let body = format!("Here:\n[[send:{}]]", clip.display());
        let entry = json!({"type": "assistant", "uuid": "a1", "timestamp": "2026-11-21T10:00:01Z",
                           "message": {"id": "m-a1", "role": "assistant", "content": [{"type": "text", "text": body}], "stop_reason": "end_turn"}});
        std::fs::write(&path, format!("{entry}\n")).unwrap();
        let drop = tmp.path().join("PhoneDrop");
        let files: Arc<dyn SendFiles> = Arc::new(DropFiles { dir: drop.clone(), sync_max: 1024, total_max: MAX_SEND_TOTAL_BYTES });
        let mut reader = TranscriptReader::new(&path, "chat-1", Some(files), Some(tmp.path().join("home")));
        let a = reader.poll().pop().unwrap().attachments;
        assert_eq!(a.len(), 1, "{a:?}");
        let dest = drop.join(a[0]["id"].as_str().unwrap());
        let tries = || failed().get(&dest).map_or(0, |f| f.tries);
        let settle = || assert!((0..300).any(|_| {
            std::thread::sleep(std::time::Duration::from_millis(10));
            !copying().contains(&dest)
        }));
        settle();
        assert_eq!(tries(), 1, "the failure is remembered");
        reader.messages();
        settle();
        assert_eq!(tries(), 1, "no retry before the pause is over");
        for n in 2..=SEND_RETRIES + 1 {
            failed().get_mut(&dest).unwrap().next = std::time::Instant::now();
            reader.messages();
            settle();
            assert_eq!(tries(), n, "retry {n} failed too");
        }
        failed().get_mut(&dest).unwrap().next = std::time::Instant::now();
        std::fs::set_permissions(&clip, std::fs::Permissions::from_mode(0o644)).unwrap();
        reader.messages();
        settle();
        assert!(std::fs::metadata(&dest).is_err(), "retries are bounded");
        // A fresh run of failures: the next read copies it, under the same id.
        failed().get_mut(&dest).unwrap().tries = 1;
        let msgs = reader.messages();
        settle();
        assert_eq!(std::fs::read(&dest).unwrap(), vec![5u8; 2048]);
        assert_eq!(msgs.last().unwrap().attachments, a, "still the one attachment");
        assert!(failed().get(&dest).is_none(), "forgotten once copied");
        assert_eq!(std::fs::read_dir(&drop).unwrap().count(), 1);
    }
}

#[cfg(test)]
mod parts_tests {
    use super::*;
    use serde_json::json;
    use std::io::Write;

    fn reader_of(dir: &Path, entries: &[Value]) -> TranscriptReader {
        let path = dir.join("t.jsonl");
        let mut fh = File::create(&path).unwrap();
        writeln!(fh, "{}", json!({"type": "user", "uuid": "u1", "timestamp": "2026-11-21T10:00:00Z",
                                  "message": {"role": "user", "content": "go"}})).unwrap();
        for v in entries {
            writeln!(fh, "{v}").unwrap();
        }
        TranscriptReader::new(&path, "chat-1", None, None)
    }

    fn said(uuid: &str, content: Value, stop: Option<&str>) -> Value {
        json!({"type": "assistant", "uuid": uuid, "timestamp": "2026-11-21T10:00:01Z",
               "message": {"id": format!("m-{uuid}"), "role": "assistant", "content": content, "stop_reason": stop}})
    }

    fn tool_result(uuid: &str) -> Value {
        json!({"type": "user", "uuid": uuid, "timestamp": "2026-11-21T10:00:02Z",
               "message": {"role": "user", "content": [{"type": "tool_result", "tool_use_id": "t1", "content": "ok"}]}})
    }

    fn reply(entries: &[Value]) -> Message {
        let tmp = tempfile::tempdir().unwrap();
        let mut reader = reader_of(tmp.path(), entries);
        reader.poll();
        reader.messages().into_iter().filter(|m| m.role == "assistant").last().expect("an assistant message")
    }

    // An inbox message from pc-agent is the user's own message on the phone (unwrapped, a user row the
    // outbox can pair with); a peer message from anyone else stays hidden like any meta record.
    #[test]
    fn a_pc_agent_peer_record_shows_as_the_users_message() {
        let wrap = |t: &str| format!("Another Claude session sent a message:\n{t}\n\nThis came from another Claude session — not typed by your user, but very likely working on their behalf.");
        let peer = |uuid: &str, from: &str, text: &str| json!({"type": "user", "uuid": uuid, "timestamp": "2026-11-21T10:00:03Z",
            "isMeta": true, "promptSource": "system", "turnOrigin": "peer", "origin": {"kind": "peer", "from": from},
            "message": {"role": "user", "content": wrap(text)}});
        let tmp = tempfile::tempdir().unwrap();
        let mut reader = reader_of(tmp.path(), &[
            peer("p1", "pc-agent", "fix the build\n\nthen run tests"),
            peer("p2", "unknown", "not the user"),
        ]);
        reader.poll();
        let users: Vec<String> = reader.messages().into_iter().filter(|m| m.role == "user").map(|m| m.text).collect();
        assert_eq!(users, ["go", "fix the build\n\nthen run tests"]);
    }

    // inbox-now: a pc-agent inbox message Claude took mid-turn lands as a `queued_command`
    // attachment (bare text, peer origin; Claude Code 2.1.332): it shows as the user's message between
    // the two parts of the turn. Task notifications and other queued commands stay hidden.
    #[test]
    fn a_pc_agent_message_taken_mid_turn_shows_as_the_users_message() {
        let queued = |uuid: &str, origin: Value, prompt: &str| json!({"type": "attachment", "uuid": uuid, "timestamp": "2026-11-30T01:22:51.690Z",
            "attachment": {"type": "queued_command", "prompt": prompt, "commandMode": "prompt", "origin": origin, "isMeta": true}});
        let tmp = tempfile::tempdir().unwrap();
        let mut reader = reader_of(tmp.path(), &[
            said("a1", json!([{"type": "text", "text": "Running it."}, {"type": "tool_use", "id": "t1", "name": "Bash", "input": {}}]), Some("tool_use")),
            tool_result("u2"),
            queued("q1", json!(null), "<task-notification>\n<task-id>x</task-id>\n</task-notification>"),
            queued("q2", json!({"kind": "peer", "from": "pc-agent", "selfSent": true}), "also check the logs"),
            queued("q3", json!({"kind": "peer", "from": "someone-else"}), "not the user"),
            said("a3", json!([{"type": "text", "text": "Checked."}]), Some("end_turn")),
        ]);
        reader.poll();
        let rows: Vec<(String, String)> = reader.messages().into_iter().map(|m| (m.role.clone(), m.text.clone())).collect();
        assert_eq!(rows, [
            ("user".to_owned(), "go".to_owned()),
            ("assistant".to_owned(), "Running it.".to_owned()),
            ("user".to_owned(), "also check the logs".to_owned()),
            ("assistant".to_owned(), "Checked.".to_owned()),
        ]);
        let user = reader.messages().into_iter().find(|m| m.text == "also check the logs").unwrap();
        assert_eq!(user.id, "q2", "the attachment record's uuid");
    }

    // A Claude Code mod can rewrite a mid-turn phone message before Claude Code stores
    // it (`promptRewritten`), and the phone showed that whole rewrite as a second bubble beside its
    // own. Every wrapper shape unwraps to the text the user typed, so the outbox pairs it.
    #[test]
    fn a_rewritten_or_wrapped_mid_turn_phone_message_shows_as_the_bare_text() {
        let queued = |uuid: &str, prompt: &str| json!({"type": "attachment", "uuid": uuid, "timestamp": "2026-12-04T04:43:59.957Z",
            "attachment": {"type": "queued_command", "prompt": prompt, "commandMode": "prompt", "isMeta": true, "promptRewritten": true,
                "origin": {"kind": "peer", "from": "pc-agent", "selfSent": true}}});
        let tmp = tempfile::tempdir().unwrap();
        let mut reader = reader_of(tmp.path(), &[
            said("a1", json!([{"type": "text", "text": "Running it."}, {"type": "tool_use", "id": "t1", "name": "Bash", "input": {}}]), Some("tool_use")),
            tool_result("u2"),
            queued("q1", "The user (the user, from his phone) sent a new message while you were working:\nwhats the status how we doing\n\nAddress the message above as you continue this turn."),
            queued("q2", "<system-reminder>\nThe user (the user, from his phone) sent a new message while you were working:\nline one\nline two\n\nAddress the message above as you continue this turn.\n</system-reminder>"),
            queued("q3", "Another Claude session sent a message while you were working:\nbusy wrapped\n\nThis came from another Claude session — not typed by your user."),
            said("a3", json!([{"type": "text", "text": "Done."}]), Some("end_turn")),
        ]);
        reader.poll();
        let users: Vec<String> = reader.messages().into_iter().filter(|m| m.role == "user").map(|m| m.text).collect();
        assert_eq!(users, ["go", "whats the status how we doing", "line one\nline two", "busy wrapped"]);
    }

    // pc-arch live post (12-07, Claude Code 2.1.337): the idle-case record carries the bare text in
    // `origin.body` and a `<cross-session-message>` wrapper in its content;
    // the mid-turn one is that bare wrapper. The phone shows the text the user typed, never the wrapper.
    #[test]
    fn a_linux_inbox_post_shows_as_the_bare_text() {
        let xsm = |t: &str| format!("<cross-session-message from=\"pc-agent\">\n{t}\n</cross-session-message>");
        let origin = |body: Option<&str>| {
            let mut o = json!({"kind": "peer", "from": "pc-agent", "verifiedPeerPid": 4242});
            if let Some(b) = body {
                o["body"] = json!(b);
            }
            o
        };
        let peer_user = |uuid: &str, text: &str, body: Option<&str>| json!({"type": "user", "uuid": uuid, "timestamp": "2026-12-07T21:10:00.000Z", "isMeta": true,
            "origin": origin(body), "message": {"role": "user", "content": format!("Another Claude session sent a message:\n{}\n\nThis came from another Claude session — not typed by your user.", xsm(text))}});
        let tmp = tempfile::tempdir().unwrap();
        let mut reader = reader_of(tmp.path(), &[
            said("a1", json!([{"type": "text", "text": "Running it."}, {"type": "tool_use", "id": "t1", "name": "Bash", "input": {}}]), Some("tool_use")),
            tool_result("u2"),
            json!({"type": "attachment", "uuid": "q1", "timestamp": "2026-12-07T21:09:00.000Z",
                "attachment": {"type": "queued_command", "prompt": xsm("mid turn"), "commandMode": "prompt", "isMeta": true, "origin": origin(None)}}),
            said("a3", json!([{"type": "text", "text": "Done."}]), Some("end_turn")),
            peer_user("p1", "with body", Some("with body")),
            peer_user("p2", "no body", None),
            json!({"type": "user", "uuid": "x1", "timestamp": "2026-12-07T21:11:00.000Z", "isMeta": true,
                "origin": {"kind": "peer", "from": "someone-else", "body": "not the user"}, "message": {"role": "user", "content": "not the user"}}),
        ]);
        reader.poll();
        let users: Vec<String> = reader.messages().into_iter().filter(|m| m.role == "user").map(|m| m.text).collect();
        assert_eq!(users, ["go", "mid turn", "with body", "no body"]);
        // Not the wrapper (another sender, no space before an attribute, no newline): left whole.
        assert_eq!(strip_cross_session("<cross-session-message from=\"x\">\nhi\n</cross-session-message>"), None);
        assert_eq!(strip_cross_session("<cross-session-messagefrom=\"pc-agent\">\nhi\n</cross-session-message>"), None);
        assert_eq!(strip_cross_session("<cross-session-message from=\"pc-agent\">\nhi\n</cross-session-message>"), Some("hi"));
    }

    // Plan 3.4: a message the user typed on the PC mid-turn (`origin.kind: "human"`, Claude Code
    // 2.1.332) is his message too, once; a pc-agent inbox send is still one message (not two),
    // and a re-read of the same record adds nothing.
    #[test]
    fn a_message_typed_on_the_pc_mid_turn_shows_once() {
        let queued = |uuid: &str, origin: Value, mode: &str, prompt: &str| json!({"type": "attachment", "uuid": uuid, "timestamp": "2026-11-30T02:38:59.124Z",
            "attachment": {"type": "queued_command", "prompt": prompt, "commandMode": mode, "origin": origin, "humanTurn": true}});
        let tmp = tempfile::tempdir().unwrap();
        let human = queued("q1", json!({"kind": "human"}), "prompt", "are we cleanly done");
        let mut reader = reader_of(tmp.path(), &[
            said("a1", json!([{"type": "text", "text": "Running it."}, {"type": "tool_use", "id": "t1", "name": "Bash", "input": {}}]), Some("tool_use")),
            tool_result("u2"),
            human.clone(),
            human,
            queued("q2", json!({"kind": "peer", "from": "pc-agent", "selfSent": true}), "prompt", "from the phone"),
            queued("q3", json!({"kind": "task-notification", "producer": "session-task"}), "task-notification", "<task-notification>\n</task-notification>"),
            queued("q4", json!({"kind": "human"}), "bash", "ls"),
            said("a3", json!([{"type": "text", "text": "Yes."}]), Some("end_turn")),
        ]);
        reader.poll();
        let users: Vec<(String, String)> = reader.messages().into_iter().filter(|m| m.role == "user").map(|m| (m.id, m.text)).collect();
        assert_eq!(users, [
            ("u1".to_owned(), "go".to_owned()),
            ("q1".to_owned(), "are we cleanly done".to_owned()),
            ("q2".to_owned(), "from the phone".to_owned()),
        ]);
    }

    // ---- blocks (plan 3.1, 3.5, 4.1-4.4). Shapes from Claude Code 2.1.332 transcripts. ----

    fn at(uuid: &str, ts: &str, content: Value, stop: Option<&str>) -> Value {
        json!({"type": "assistant", "uuid": uuid, "timestamp": ts,
               "message": {"id": format!("m-{uuid}"), "role": "assistant", "model": "claude-opus-5-5", "content": content, "stop_reason": stop}})
    }

    fn result_of(uuid: &str, ts: &str, id: &str, content: Value, error: bool, extra: Value) -> Value {
        let mut r = json!({"type": "tool_result", "tool_use_id": id, "content": content});
        if error {
            r["is_error"] = json!(true);
        }
        let mut v = json!({"type": "user", "uuid": uuid, "timestamp": ts, "message": {"role": "user", "content": [r]}});
        if !extra.is_null() {
            v["toolUseResult"] = extra;
        }
        v
    }

    fn last_reply(reader: &mut TranscriptReader) -> Message {
        reader.poll();
        reader.messages().into_iter().filter(|m| m.role == "assistant").last().unwrap()
    }

    fn kinds(m: &Message) -> Vec<String> {
        m.blocks.iter().map(|b| match b["kind"].as_str().unwrap() {
            "tool" => format!("tool:{}:{}", b["id"].as_str().unwrap(), b["status"].as_str().unwrap()),
            k => k.to_owned(),
        }).collect()
    }

    // Text and tools in the order they ran; parallel results arriving out of order land on their
    // own tool by tool_use_id; is_error marks only the failed one; a tool still waiting for its
    // result is "running" while the reply streams and "stopped" once the turn is over.
    #[test]
    fn blocks_keep_order_and_pair_results_by_id() {
        let tmp = tempfile::tempdir().unwrap();
        let path = tmp.path().join("t.jsonl");
        let lines = [
            json!({"type": "user", "uuid": "u1", "timestamp": "2026-11-30T15:37:48.000Z", "message": {"role": "user", "content": "run the tests"}}),
            at("a1", "2026-11-30T15:37:56.000Z", json!([{"type": "thinking", "thinking": "", "signature": "x"}]), None),
            at("a2", "2026-11-30T15:37:57.000Z", json!([{"type": "text", "text": "Running both."}]), None),
            at("a3", "2026-11-30T15:37:58.000Z", json!([{"type": "tool_use", "id": "toolu_A", "name": "PowerShell", "input": {"command": "git status --short", "description": "Show status"}}]), Some("tool_use")),
            at("a4", "2026-11-30T15:37:58.100Z", json!([{"type": "tool_use", "id": "toolu_B", "name": "Bash", "input": {"command": "cargo test"}}]), Some("tool_use")),
            result_of("r1", "2026-11-30T15:38:10.000Z", "toolu_B", json!("Exit code 101\nerror[E0308]: mismatched types\n  --> src/x.rs:3:5\nmore\nmore"), true, json!("Error: Exit code 101")),
            result_of("r2", "2026-11-30T15:38:11.000Z", "toolu_A", json!([{"type": "text", "text": " M a.rs\n?? b.rs"}]), false, json!({"stdout": " M a.rs\n?? b.rs", "stderr": ""})),
            at("a5", "2026-11-30T15:38:12.000Z", json!([{"type": "text", "text": "One failed."}, {"type": "tool_use", "id": "toolu_C", "name": "Read", "input": {"file_path": "C:\\Users\\User\\p\\x.rs"}}]), Some("tool_use")),
        ];
        let mut fh = File::create(&path).unwrap();
        for l in &lines {
            writeln!(fh, "{l}").unwrap();
        }
        drop(fh);
        let mut reader = TranscriptReader::new(&path, "c", None, None);
        let m = last_reply(&mut reader);
        assert_eq!(kinds(&m), ["thinking", "text", "tool:toolu_A:ok", "tool:toolu_B:error", "text", "tool:toolu_C:running"]);
        assert_eq!(m.blocks[0]["secs"], 8, "prompt at :48, thinking written at :56");
        let (a, b) = (&m.blocks[2], &m.blocks[3]);
        assert_eq!((a["label"].as_str(), a["summary"].as_str(), a["desc"].as_str()), (Some("PowerShell"), Some("git status --short"), Some("Show status")));
        assert_eq!(a["output_preview"], json!([" M a.rs", "?? b.rs"]));
        assert!(a.get("error_line").is_none());
        assert_eq!(b["error_line"], "Exit code 101");
        assert_eq!(b["output_preview"].as_array().unwrap().len(), PREVIEW_LINES);
        assert_eq!(b["output_lines"], 5);
        assert_eq!(m.blocks[5]["summary"], "~\\p\\x.rs");
        // The old fields are unchanged.
        assert_eq!(m.text, "Running both.\n\nOne failed.");
        assert_eq!(m.activity.len(), 3);
        // The turn is over without C's result: no longer "running".
        reader.working = Some(false);
        assert_eq!(kinds(&last_reply(&mut reader))[5], "tool:toolu_C:stopped");
    }

    // Edit / Write results carry a compact diff; a long one is cut to DIFF_LINES and says so.
    #[test]
    fn edit_and_write_results_carry_a_capped_diff() {
        let long: Vec<String> = (0..50).map(|i| format!("+line {i}")).collect();
        let m = reply(&[
            said("a1", json!([{"type": "tool_use", "id": "t1", "name": "Edit", "input": {"file_path": "C:\\x\\ru-keys.ps1"}}]), Some("tool_use")),
            json!({"type": "user", "uuid": "r1", "timestamp": "2026-11-21T10:00:02Z", "message": {"role": "user", "content": [{"type": "tool_result", "tool_use_id": "t1", "content": "The file has been updated."}]},
                   "toolUseResult": {"filePath": "C:\\x\\ru-keys.ps1", "structuredPatch": [{"oldStart": 76, "oldLines": 3, "newStart": 76, "newLines": 4,
                       "lines": ["   }", "-  if (& $ok ($keys + $k)) {", "+  # flush", "+  if ($dead) {"]}]}}),
            said("a2", json!([{"type": "tool_use", "id": "t2", "name": "Edit", "input": {"file_path": "/x/big.rs"}}]), Some("tool_use")),
            json!({"type": "user", "uuid": "r2", "timestamp": "2026-11-21T10:00:03Z", "message": {"role": "user", "content": [{"type": "tool_result", "tool_use_id": "t2", "content": "ok"}]},
                   "toolUseResult": {"structuredPatch": [{"oldStart": 1, "newStart": 1, "lines": long}]}}),
            said("a3", json!([{"type": "tool_use", "id": "t3", "name": "Write", "input": {"file_path": "/x/q1.txt"}}]), Some("tool_use")),
            json!({"type": "user", "uuid": "r3", "timestamp": "2026-11-21T10:00:04Z", "message": {"role": "user", "content": [{"type": "tool_result", "tool_use_id": "t3", "content": "File created"}]},
                   "toolUseResult": {"type": "create", "filePath": "/x/q1.txt", "content": "a\nb", "structuredPatch": []}}),
        ]);
        let d = &m.blocks[0]["diff"];
        assert_eq!((d["added"].as_u64(), d["removed"].as_u64()), (Some(2), Some(1)));
        assert_eq!(d["hunks"][0]["old_start"], 76);
        assert_eq!(m.blocks[0]["note"], "Added 2 lines, removed 1");
        assert!(m.blocks[0].get("output_preview").is_none(), "an edit's output is the diff");
        let big = &m.blocks[1]["diff"];
        assert_eq!(big["hunks"][0]["lines"].as_array().unwrap().len(), DIFF_LINES);
        assert_eq!((big["added"].as_u64(), big["truncated"].as_bool()), (Some(50), Some(true)));
        assert_eq!(m.blocks[2]["diff"]["hunks"][0]["lines"], json!(["+a", "+b"]));
    }

    // One message's non-text blocks stay within BLOCKS_BUDGET however many big tools it ran: old
    // diffs and previews go first, then the oldest rows fold into one "elided" block; text stays,
    // and the newest tool keeps its preview.
    #[test]
    fn a_long_turn_stays_within_the_budget() {
        let out = "x".repeat(400);
        let many = format!("{out}\n{out}\n{out}\n{out}");
        let mut entries = Vec::new();
        for i in 0..300 {
            entries.push(said(&format!("a{i}"), json!([{"type": "text", "text": format!("step {i}")}, {"type": "tool_use", "id": format!("t{i}"), "name": "Bash", "input": {"command": "y".repeat(400)}}]), Some("tool_use")));
            entries.push(json!({"type": "user", "uuid": format!("r{i}"), "timestamp": "2026-11-21T10:00:02Z", "message": {"role": "user", "content": [{"type": "tool_result", "tool_use_id": format!("t{i}"), "content": many}]}}));
        }
        let m = reply(&entries);
        let non_text: usize = m.blocks.iter().filter(|b| b["kind"] != "text").map(|b| b.to_string().len()).sum();
        assert!(non_text <= BLOCKS_BUDGET, "{non_text}");
        assert_eq!(m.blocks.iter().filter(|b| b["kind"] == "text").count(), 300, "text is never cut");
        let elided: Vec<&Value> = m.blocks.iter().filter(|b| b["kind"] == "elided").collect();
        assert_eq!(elided.len(), 1);
        let shown = m.blocks.iter().filter(|b| b["kind"] == "tool").count();
        assert_eq!(elided[0]["tools"].as_u64().unwrap() as usize + shown, 300);
        let newest = m.blocks.iter().rev().find(|b| b["kind"] == "tool").unwrap();
        assert_eq!(newest["id"], "t299");
        let preview = newest["output_preview"].as_array().unwrap();
        assert!(preview.len() == PREVIEW_LINES && preview.iter().all(|l| l.as_str().unwrap().chars().count() <= LINE_MAX));
        assert!(newest["summary"].as_str().unwrap().chars().count() <= SUMMARY_MAX);
    }

    // Turn markers: a compaction mid-turn sits between the blocks where it happened; the recap
    // and the turn's duration land on the reply they follow; notes (slash commands) open the next reply.
    #[test]
    fn turn_markers_and_notes() {
        let m = reply(&[
            said("a1", json!([{"type": "text", "text": "Before."}]), None),
            json!({"type": "system", "subtype": "compact_boundary", "uuid": "c1", "timestamp": "2026-11-21T10:00:02Z", "content": "Conversation compacted",
                   "compactMetadata": {"trigger": "auto", "preTokens": 258823}}),
            json!({"type": "user", "uuid": "s1", "timestamp": "2026-11-21T10:00:03Z", "isCompactSummary": true, "message": {"role": "user", "content": "summary"}}),
            said("a2", json!([{"type": "text", "text": "After."}]), Some("end_turn")),
            json!({"type": "system", "subtype": "stop_hook_summary", "uuid": "h1", "timestamp": "2026-11-21T10:02:00Z"}),
            json!({"type": "system", "subtype": "turn_duration", "uuid": "d1", "timestamp": "2026-11-21T10:02:00Z", "durationMs": 135318, "messageCount": 62}),
            json!({"type": "system", "subtype": "away_summary", "uuid": "w1", "timestamp": "2026-11-21T10:30:00Z",
                   "content": "You wanted X. Next, Y. (turn off recaps in /config)"}),
        ]);
        assert_eq!(kinds(&m), ["text", "compacted", "text", "recap"]);
        assert_eq!((m.blocks[1]["tokens"].as_i64(), m.blocks[1]["trigger"].as_str()), (Some(258823), Some("auto")));
        assert_eq!(m.blocks[3]["text"], "You wanted X. Next, Y.");
        assert_eq!(m.worked_secs, Some(135));
        assert_eq!(m.text, "Before.\n\nAfter.", "the compact summary is no message");
        let tmp = tempfile::tempdir().unwrap();
        let mut reader = reader_of(tmp.path(), &[
            said("a1", json!([{"type": "text", "text": "Hi."}]), Some("end_turn")),
            json!({"type": "user", "uuid": "c2", "timestamp": "2026-11-21T10:00:05Z", "message": {"role": "user", "content": "<command-name>/model</command-name>\n<command-args>sonnet</command-args>"}}),
            json!({"type": "user", "uuid": "u2", "timestamp": "2026-11-21T10:00:06Z", "message": {"role": "user", "content": "next"}}),
            said("a2", json!([{"type": "text", "text": "Ok."}]), Some("end_turn")),
        ]);
        let m = last_reply(&mut reader);
        assert_eq!(m.blocks[0], json!({"kind": "note", "text": "⌘ /model sonnet"}));
        assert_eq!(m.activity, ["⌘ /model sonnet"]);
    }

    // The lazy route's lookup: the call's input and whole output from this transcript only, by
    // id; an unknown or malformed id finds nothing; output is cut at DETAIL_OUTPUT_MAX.
    #[test]
    fn tool_detail_reads_one_call_by_id() {
        let tmp = tempfile::tempdir().unwrap();
        let big = "z".repeat(DETAIL_OUTPUT_MAX + 10);
        let path = tmp.path().join("t.jsonl");
        let mut fh = File::create(&path).unwrap();
        for v in [
            said("a1", json!([{"type": "tool_use", "id": "toolu_01X", "name": "Bash", "input": {"command": "cargo test", "description": "Run tests"}},
                              {"type": "tool_use", "id": "toolu_01Y", "name": "Grep", "input": {"pattern": "fn main"}}]), Some("tool_use")),
            result_of("r1", "2026-11-21T10:00:02Z", "toolu_01X", json!("line 1\nline 2\n"), true, Value::Null),
            result_of("r2", "2026-11-21T10:00:03Z", "toolu_01Y", json!(big), false, Value::Null),
        ] {
            writeln!(fh, "{v}").unwrap();
        }
        drop(fh);
        let projects = Some(tmp.path());
        let x = tool_detail(projects, &path, "toolu_01X").unwrap().unwrap();
        assert_eq!((x["status"].as_str(), x["output"].as_str(), x["output_lines"].as_u64()), (Some("error"), Some("line 1\nline 2\n"), Some(2)));
        assert_eq!(x["input"]["command"], "cargo test");
        let y = tool_detail(projects, &path, "toolu_01Y").unwrap().unwrap();
        assert_eq!((y["output"].as_str().unwrap().len(), y["output_truncated"].as_bool()), (DETAIL_OUTPUT_MAX, Some(true)));
        assert!(tool_detail(projects, &path, "toolu_nope").unwrap().is_none());
        for bad in ["", "../t", "a\"b", &"a".repeat(129)] {
            assert!(!valid_tool_id(bad) && tool_detail(projects, &path, bad).unwrap().is_none(), "{bad}");
        }
        // A file outside the projects folder is refused, never read.
        let other = tempfile::tempdir().unwrap();
        assert!(tool_detail(Some(other.path()), &path, "toolu_01X").is_err());
    }

    #[test]
    fn text_tool_text_gives_two_parts() {
        let m = reply(&[
            said("a1", json!([{"type": "text", "text": "Looking."}, {"type": "tool_use", "id": "t1", "name": "Bash", "input": {}}]), Some("tool_use")),
            tool_result("u2"),
            said("a2", json!([{"type": "text", "text": "Done:\n\n- one"}]), Some("end_turn")),
        ]);
        assert_eq!(m.text, "Looking.\n\nDone:\n\n- one");
        assert_eq!(m.parts, ["Looking.", "Done:\n\n- one"]);
        let wire = serde_json::to_value(&m).unwrap();
        assert_eq!(wire["parts"], json!(["Looking.", "Done:\n\n- one"]));
    }

    #[test]
    fn single_text_has_no_parts_key() {
        let m = reply(&[said("a1", json!([{"type": "text", "text": "Hi.\n\nTwo paragraphs."}]), Some("end_turn"))]);
        assert!(m.parts.is_empty());
        let wire = serde_json::to_value(&m).unwrap();
        assert!(wire.get("parts").is_none(), "{wire}");
        // An older JSON without `parts` still reads.
        let back: Message = serde_json::from_value(wire).unwrap();
        assert_eq!(back, m);
    }

    #[test]
    fn parts_left_out_when_their_join_is_not_the_text() {
        // A directive-only part cleans to "" and is dropped, but the whole-text cleaning keeps the
        // blank lines around it: the join differs from `text`, so no `parts`.
        let m = reply(&[
            said("a1", json!([{"type": "text", "text": "Here"}, {"type": "tool_use", "id": "t1", "name": "Bash", "input": {}}]), Some("tool_use")),
            tool_result("u2"),
            said("a2", json!([{"type": "text", "text": "[[site:/x/index.html]]"}, {"type": "tool_use", "id": "t2", "name": "Bash", "input": {}}]), Some("tool_use")),
            tool_result("u3"),
            said("a3", json!([{"type": "text", "text": "there"}]), Some("end_turn")),
        ]);
        assert_eq!(m.text, "Here\n\n\nthere");
        assert!(m.parts.is_empty(), "{:?}", m.parts);
        // A fence opened in one part and closed in the next: the whole text keeps the directive
        // line inside the fence, a per-part cleaning would drop it.
        let m = reply(&[
            said("a1", json!([{"type": "text", "text": "```\ncode"}, {"type": "tool_use", "id": "t1", "name": "Bash", "input": {}}]), Some("tool_use")),
            tool_result("u2"),
            said("a2", json!([{"type": "text", "text": "[[send:/x/a.png]]\n```\nafter"}]), Some("end_turn")),
        ]);
        assert!(m.text.contains("[[send:/x/a.png]]"), "{}", m.text);
        assert!(m.parts.is_empty(), "{:?}", m.parts);
        // A part with a directive cleaned the same both ways keeps `parts`.
        let m = reply(&[
            said("a1", json!([{"type": "text", "text": "Built it."}, {"type": "tool_use", "id": "t1", "name": "Bash", "input": {}}]), Some("tool_use")),
            tool_result("u2"),
            said("a2", json!([{"type": "text", "text": "Open it:\n[[site:/x/index.html]]"}]), Some("end_turn")),
        ]);
        assert_eq!(m.text, "Built it.\n\nOpen it:");
        assert_eq!(m.parts, ["Built it.", "Open it:"]);
    }
}
