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

/// One-line activity wording for a tool call.
pub fn tool_activity(name: &str, input: &Value) -> String {
    let name = if name.is_empty() { "tool" } else { name };
    let empty = Map::new();
    let inp = input.as_object().unwrap_or(&empty);
    let get = |k: &str| inp.get(k);
    let base = |k: &str| basename(&text_or_empty(get(k)));
    match name {
        "Bash" => {
            let what = if truthy(get("description")) {
                text_or_empty(get("description"))
            } else {
                text_or_empty(get("command")).split('\n').next().unwrap_or("").to_string()
            };
            format!("💻 {}", short(&what, 60))
        }
        "Read" => format!("📖 reading {}", base("file_path")),
        "Edit" | "Write" | "NotebookEdit" => {
            let file = base("file_path");
            let file = if file.is_empty() { base("notebook_path") } else { file };
            format!("✏️ {} {}", if name == "Write" { "writing" } else { "editing" }, file)
        }
        "Glob" | "Grep" => format!("🔎 searching `{}`", short(&text_or_empty(get("pattern")), 40)),
        "WebFetch" => {
            let url = text_or_empty(get("url"));
            let url = url.strip_prefix("http://").or_else(|| url.strip_prefix("https://")).unwrap_or(&url);
            format!("🌐 opening {}", short(url, 50))
        }
        "WebSearch" => format!("🌐 searching the web: {}", short(&text_or_empty(get("query")), 45)),
        "Task" | "Agent" => format!("🤖 agent: {}", short(&text_or_empty(get("description")), 50)),
        "ToolSearch" => "🧰 loading tools".to_string(),
        _ if name.starts_with("mcp__context__") => {
            let what = ["path", "query", "directory"]
                .iter()
                .find(|k| truthy(get(k)))
                .map(|k| text_or_empty(get(k)))
                .unwrap_or_default();
            let verb = match &name["mcp__context__".len()..] {
                "read_doc" => "reading doc",
                "search_docs" => "searching docs",
                "edit_doc" => "editing doc",
                "write_doc" => "writing doc",
                _ => "library",
            };
            let what = what.strip_prefix("user/").unwrap_or(&what);
            format!("📚 {verb} {}", short(what, 45)).trim_end().to_string()
        }
        _ if name.starts_with("mcp__") => {
            let parts: Vec<&str> = name.split("__").collect();
            if parts.len() >= 3 {
                format!("🔌 {}: {}", parts[1], parts[parts.len() - 1])
            } else {
                format!("🔌 {name}")
            }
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

/// The text inside Claude's peer wrapper ("Another Claude session sent a message:\n<text>\n\nThis
/// came from another Claude session …"); the whole text if it is not wrapped that way.
fn unwrap_peer(text: &str) -> &str {
    const HEAD: &str = "Another Claude session sent a message:\n";
    const TAIL: &str = "\n\nThis came from another Claude session";
    let Some(rest) = text.trim_start().strip_prefix(HEAD) else { return text };
    rest.rfind(TAIL).map_or(rest, |end| &rest[..end])
}

fn command_line(text: &str) -> Option<String> {
    if let Some(name) = tag_body(text, "command-name") {
        let name = if name.starts_with('/') { name.to_string() } else { format!("/{name}") };
        let args = tag_body(text, "command-args").unwrap_or("");
        return Some(short(format!("⌘ {name} {args}").trim_end(), 80));
    }
    tag_body(text, "bash-input").map(|cmd| format!("💻 {}", short(cmd.split('\n').next().unwrap_or(""), 60)))
}

#[derive(Debug)]
struct Msg {
    id: String,
    seq: u64,
    role: &'static str,
    created: f64,
    texts: Vec<String>,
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
            current: None,
            ai_title: None,
            custom_title: None,
            continued_in: None,
            guard: None,
            ok: true,
            found: false,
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
                if !self.msgs[i].ended {
                    self.msgs[i].ended = true;
                    let id = self.msgs[i].id.clone();
                    self.dirty.insert(id.clone());
                    self.events.push(Event::TurnEnd { id, ts: ts(e.get("timestamp")) });
                }
            }
        } else if subtype == "local_command" {
            if let Some(line) = e.get("content").and_then(Value::as_str).and_then(command_line) {
                self.pending.push(line);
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
        if blocks.iter().any(|b| btype(b) == Some("tool_result")) {
            return;
        }
        let joined = texts(&blocks).join("\n\n");
        let joined = if peer { unwrap_peer(&joined).to_owned() } else { joined };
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
                self.pending.push(line);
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
        self.pending.extend(std::iter::repeat_n(IMAGE_LINE.to_string(), images));
        let created = msg.created;
        self.add(msg);
        self.current = None;
        self.events.push(Event::User { id: uid.to_string(), ts: created });
    }

    fn assistant(&mut self, e: &Map<String, Value>) {
        let empty = Map::new();
        let message = e.get("message").and_then(Value::as_object).unwrap_or(&empty);
        let i = match self.current {
            Some(i) => i,
            None => {
                let Some(uid) = e.get("uuid").and_then(Value::as_str) else { return };
                if self.by_id.contains_key(uid) {
                    return;
                }
                let mut msg = Msg::new(uid.to_string(), "assistant", ts(e.get("timestamp")));
                msg.activity = std::mem::take(&mut self.pending);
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
        let msg = &mut self.msgs[i];
        if let Some(m) = model.filter(|m| !m.is_empty() && *m != "<synthetic>") {
            msg.model = Some(m.to_string());
        }
        if !texts.is_empty() {
            msg.error = None; // a later real reply supersedes an earlier error (retry)
        }
        msg.texts.extend(texts);
        for block in &blocks {
            if btype(block) == Some("tool_use") {
                let name = if truthy(block.get("name")) { text_or_empty(block.get("name")) } else { "tool".into() };
                let input = block.get("input").filter(|v| truthy(Some(v))).cloned().unwrap_or(Value::Object(Map::new()));
                msg.activity.push(tool_activity(&name, &input));
            }
        }
        let stop = message.get("stop_reason").cloned().unwrap_or(Value::Null);
        self.events.push(Event::Assistant { id, error: None, stop_reason: Some(stop), ts: ts(e.get("timestamp")) });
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
        }
    }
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
