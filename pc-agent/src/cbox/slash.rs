//! The "/" command list for a Claude box session (port of the Python prototype's cbox/slash.py, reference app 0.10.1 T4): what
//! Claude Code's own "/" popup offers.
//!
//! `GET /api/cbox/sessions/{id}/commands[?fresh=1]` -> `{commands: [Command], cwd, cached_at}`.
//! Command: `{name, description, source, argument_hint, menu}`:
//!   - name: without the "/" (`model`, `compact`, `superpowers:brainstorming`); always a token the send
//!     path types as a slash command;
//!   - source: builtin | user | project | plugin | skill (user/project skills) | plugin-skill;
//!   - argument_hint: Claude Code's hint (`<path>`, `[name]`) or null. A `<required>` hint means the phone
//!     puts "/name " in the field instead of sending it right away;
//!   - menu: the command opens an interactive picker in Claude Code (/model, /config ...). The phone then
//!     shows the menu parsed off the screen (`prompts`) as a sheet; nothing new here for that.
//!
//! Built-ins: the reference app's list (Claude Code 2.1.330's own table, minus what makes no sense from the phone or
//! breaks the box: /exit, /restart, /login, /logout, installers, terminal-only ones). Custom: the Claude
//! config dir's (`%USERPROFILE%\.claude-2`, the user's `c` dir) commands/**/*.md and skills/*/SKILL.md, `<cwd>\.claude\commands|skills`,
//! and the commands/skills of the plugins enabled in its settings.json (installed_plugins.json gives their
//! paths), named `plugin:name`. Read-only; nothing here writes the config dir. Cached per cwd for
//! [`CACHE_TTL`]. Platform-neutral (std::fs only): no Windows-specific code.

use super::sessions::Manager;
use crate::term::api_error;
use axum::{
    Json, Router,
    extract::{Path as UrlPath, Query, State},
    http::StatusCode,
    response::{IntoResponse, Response},
    routing::get,
};
use serde_json::{Value, json};
use std::collections::{HashMap, HashSet};
use std::io::Read;
use std::path::{Path, PathBuf};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

pub const CACHE_TTL: Duration = Duration::from_secs(60);
/// Per scanned root: a huge commands tree can't stall the request.
const MAX_FILES: usize = 400;
/// Directory entries looked at per root (the walk stops here even before [`MAX_FILES`] are sorted).
const MAX_WALK: usize = 4000;
const MAX_DEPTH: usize = 8;
/// Bytes of a command/skill file read for its frontmatter.
const MAX_HEAD: u64 = 8 * 1024;
const MAX_CACHED: usize = 64;

/// `(name, description, argument_hint, menu)`; order = what the popup shows first with an empty filter.
pub const BUILTINS: &[(&str, &str, Option<&str>, bool)] = &[
    ("model", "Set the AI model for Claude Code", None, true),
    ("effort", "Set the model's effort level", None, true),
    ("compact", "Free up context by summarizing the conversation so far", Some("<optional custom summarization instructions>"), false),
    ("clear", "Start a new session with empty context; the old one stays in /resume", Some("[name]"), false),
    ("context", "Show current context usage", None, false),
    ("usage", "Show session cost, plan usage, and activity stats", None, true),
    ("config", "Open settings", Some("[key=value]"), true),
    ("resume", "Resume a conversation", None, true),
    ("rename", "Rename the current conversation", Some("[name]"), false),
    ("plan", "Turn on plan mode or view the plan", Some("[open|<description>]"), false),
    ("btw", "Ask a side question without interrupting Claude", Some("[question]"), false),
    ("memory", "Edit CLAUDE.md files and memory settings", None, true),
    ("permissions", "Manage allow and deny tool permission rules", None, true),
    ("mcp", "Manage MCP servers", Some("[reconnect|enable|disable [<server>|all]]"), true),
    ("hooks", "View hook configurations for tool events", None, true),
    ("plugin", "Manage Claude Code plugins", None, true),
    ("skills", "List available skills", None, true),
    ("tasks", "View and manage this session's background work", None, true),
    ("status", "Show version, account, model, MCP servers, and setup warnings", None, true),
    ("output-style", "List output styles or switch to one", Some("[style]"), true),
    ("theme", "Change the theme", None, true),
    ("export", "Export this session to a file or clipboard", Some("[filename]"), true),
    ("branch", "Create a branch of the current conversation at this point", Some("[name]"), false),
    ("add-dir", "Add a working directory", Some("<path>"), false),
    ("cd", "Move this session to a new working directory", Some("<path>"), false),
    ("init", "Initialize a new CLAUDE.md file with codebase documentation", None, false),
    ("code-review", "Review the current diff for correctness bugs", Some("[low|medium|high] [target]"), false),
    ("simplify", "Review the changed code for reuse and simplification, then apply the fixes", None, false),
    ("security-review", "Complete a security review of the pending changes on the current branch", None, false),
    ("recap", "Generate a one-line session recap now", None, false),
    ("insights", "Generate a report analyzing your Claude Code sessions", None, false),
    ("skill-doctor", "Show which loaded skills are unused and costing context", None, false),
    ("reload-skills", "Pick up skills added or changed on disk during this session", None, false),
    ("reload-plugins", "Activate pending plugin changes in the current session", Some("[--force]"), false),
    ("help", "Show help and available commands", Some("[command]"), true),
    ("version", "Show this session's version", None, false),
];

/// `^[A-Za-z][\w:-]{0,79}$` (ASCII): a token the send path types as a slash command.
pub fn is_name(name: &str) -> bool {
    let b = name.as_bytes();
    !b.is_empty()
        && b.len() <= 80
        && b[0].is_ascii_alphabetic()
        && b.iter().all(|c| c.is_ascii_alphanumeric() || matches!(c, b'_' | b':' | b'-'))
}

pub fn command(name: &str, description: &str, source: &str, hint: Option<&str>, menu: bool) -> Value {
    json!({"name": name, "description": description, "source": source, "argument_hint": hint, "menu": menu})
}

pub fn builtins() -> Vec<Value> {
    BUILTINS.iter().map(|(n, d, h, m)| command(n, d, "builtin", *h, *m)).collect()
}

/// `(frontmatter body, rest of the text)` when `text` opens with a `---` block (slash.py `_FM_RE`).
fn split_frontmatter(text: &str) -> Option<(&str, &str)> {
    fn fence(line: &str) -> bool {
        line.strip_suffix('\r').unwrap_or(line).strip_prefix("---").is_some_and(|r| r.chars().all(|c| c == ' ' || c == '\t'))
    }
    let first_end = text.find('\n')?;
    if !fence(&text[..first_end]) {
        return None;
    }
    let body_start = first_end + 1;
    // The closing fence needs a line break before it, so it is never the line right after the opening one.
    let mut pos = body_start;
    let mut index = 0;
    while pos <= text.len() {
        let end = text[pos..].find('\n').map(|i| pos + i);
        let line = &text[pos..end.unwrap_or(text.len())];
        if index > 0 && fence(line) {
            let body = text[body_start..pos - 1].strip_suffix('\r').unwrap_or(&text[body_start..pos - 1]);
            let rest = end.map(|e| &text[e + 1..]).unwrap_or("");
            return Some((body, rest));
        }
        match end {
            Some(e) => pos = e + 1,
            None => break,
        }
        index += 1;
    }
    None
}

/// The simple `key: value` lines of a YAML frontmatter block (quotes stripped, keys lower-cased). Enough
/// for Claude Code's command/skill fields (name, description, argument-hint, user-invocable).
pub fn frontmatter(text: &str) -> HashMap<String, String> {
    let mut out = HashMap::new();
    let Some((body, _)) = split_frontmatter(text) else { return out };
    for line in body.lines() {
        if line.is_empty() || line.starts_with([' ', '\t', '#', '-']) {
            continue;
        }
        let Some((key, value)) = line.split_once(':') else { continue };
        let mut value = value.trim();
        let v = value.as_bytes();
        if v.len() >= 2 && v[0] == v[v.len() - 1] && matches!(v[0], b'"' | b'\'') {
            value = &value[1..value.len() - 1];
        }
        out.insert(key.trim().to_lowercase(), value.to_owned());
    }
    out
}

fn head(path: &Path) -> String {
    let mut buf = Vec::new();
    match std::fs::File::open(path) {
        Ok(f) => {
            let _ = f.take(MAX_HEAD).read_to_end(&mut buf);
            // A UTF-8 BOM (Windows editors) would hide the frontmatter fence.
            let text = String::from_utf8_lossy(&buf);
            text.strip_prefix('\u{FEFF}').unwrap_or(&text).to_owned()
        }
        Err(_) => String::new(),
    }
}

fn first_line(text: &str) -> String {
    let body = split_frontmatter(text).map(|(_, rest)| rest).unwrap_or(text);
    for line in body.lines() {
        let line = line.trim().trim_start_matches('#').trim();
        if !line.is_empty() {
            return line.chars().take(200).collect();
        }
    }
    String::new()
}

fn clean(desc: &str) -> String {
    desc.split_whitespace().collect::<Vec<_>>().join(" ").chars().take(300).collect()
}

fn hidden(fm: &HashMap<String, String>) -> bool {
    fm.get("user-invocable").is_some_and(|v| v.eq_ignore_ascii_case("false"))
}

fn hint(fm: &HashMap<String, String>) -> Option<&str> {
    fm.get("argument-hint").map(String::as_str).filter(|h| !h.is_empty())
}

/// Every `*.md` file under `root` (symlinks skipped: a linked file or folder could point anywhere on the PC and
/// its first line would show as a description), sorted, at most [`MAX_FILES`].
fn markdown_files(root: &Path) -> Vec<PathBuf> {
    let mut found = Vec::new();
    let mut stack = vec![(root.to_path_buf(), 0usize)];
    let mut seen = 0usize;
    while let Some((dir, depth)) = stack.pop() {
        let Ok(entries) = std::fs::read_dir(&dir) else { continue };
        for entry in entries.flatten() {
            seen += 1;
            if seen > MAX_WALK {
                break;
            }
            let Ok(kind) = entry.file_type() else { continue };
            if kind.is_symlink() {
                continue;
            }
            let path = entry.path();
            if kind.is_dir() {
                if depth < MAX_DEPTH {
                    stack.push((path, depth + 1));
                }
            } else if kind.is_file() && path.extension().is_some_and(|e| e.eq_ignore_ascii_case("md")) {
                found.push(path);
            }
        }
    }
    found.sort();
    found.truncate(MAX_FILES);
    found
}

/// `<root>/**/*.md` as commands. Claude Code names a command by its file stem; a subfolder only shows in the
/// description ("(user:frontend)"); a plugin's are `plugin:stem`.
pub fn scan_commands(root: &Path, source: &str, prefix: &str) -> Vec<Value> {
    let mut out = Vec::new();
    if !root.is_dir() {
        return out;
    }
    for f in markdown_files(root) {
        if !f.is_file() {
            continue;
        }
        let Some(stem) = f.file_stem().and_then(|s| s.to_str()) else { continue };
        let name = format!("{prefix}{stem}");
        if !is_name(&name) {
            continue;
        }
        let text = head(&f);
        let fm = frontmatter(&text);
        if hidden(&fm) {
            continue;
        }
        let mut desc = clean(fm.get("description").map(String::as_str).filter(|d| !d.is_empty()).unwrap_or(&first_line(&text)));
        let sub = f
            .parent()
            .and_then(|p| p.strip_prefix(root).ok())
            .map(|p| p.components().map(|c| c.as_os_str().to_string_lossy().into_owned()).collect::<Vec<_>>().join("/"))
            .unwrap_or_default();
        if !sub.is_empty() {
            desc = format!("{desc} ({source}:{sub})").trim().to_owned();
        }
        out.push(command(&name, &desc, source, hint(&fm), false));
    }
    out
}

/// `<root>/<skill>/SKILL.md` as `/skill` commands (frontmatter `name`, else the folder name).
pub fn scan_skills(root: &Path, source: &str, prefix: &str) -> Vec<Value> {
    let mut out = Vec::new();
    let Ok(entries) = std::fs::read_dir(root) else { return out };
    // The walk bound counts every entry looked at, not only the folders among them.
    let mut dirs: Vec<PathBuf> = entries.flatten().take(MAX_WALK).map(|e| e.path()).filter(|p| p.is_dir()).collect();
    dirs.sort();
    dirs.truncate(MAX_FILES);
    for d in dirs {
        let f = d.join("SKILL.md");
        // SKILL.md itself must be a real file: a link could point at any file on the PC.
        if !std::fs::symlink_metadata(&f).is_ok_and(|m| m.file_type().is_file()) {
            continue;
        }
        let text = head(&f);
        let fm = frontmatter(&text);
        if hidden(&fm) {
            continue;
        }
        let base = match fm.get("name").filter(|n| !n.is_empty()) {
            Some(n) => n.clone(),
            None => d.file_name().map(|n| n.to_string_lossy().into_owned()).unwrap_or_default(),
        };
        let name = format!("{prefix}{base}");
        if !is_name(&name) {
            continue;
        }
        let desc = clean(fm.get("description").map(String::as_str).filter(|d| !d.is_empty()).unwrap_or(&first_line(&text)));
        out.push(command(&name, &desc, source, hint(&fm), false));
    }
    out
}

fn read_json(path: &Path) -> Value {
    std::fs::read(path).ok().and_then(|raw| serde_json::from_slice(&raw).ok()).unwrap_or(Value::Null)
}

/// (plugin name, install path) for every plugin that is installed and enabled in `settings.json`.
pub fn enabled_plugins(claude_dir: &Path) -> Vec<(String, PathBuf)> {
    let settings = read_json(&claude_dir.join("settings.json"));
    let installed = read_json(&claude_dir.join("plugins").join("installed_plugins.json"));
    let (Some(enabled), Some(plugins)) = (settings["enabledPlugins"].as_object(), installed["plugins"].as_object()) else {
        return Vec::new();
    };
    let mut out = Vec::new();
    for (key, on) in enabled {
        if on != &Value::Bool(true) {
            continue;
        }
        let Some(path) = plugins.get(key).and_then(Value::as_array).and_then(|a| a.first()).and_then(|e| e["installPath"].as_str())
        else {
            continue;
        };
        if !path.is_empty() {
            let name = key.split('@').next().unwrap_or(key).to_owned();
            out.push((name, PathBuf::from(path)));
        }
    }
    out
}

fn same_dir(a: &Path, b: &Path) -> bool {
    let canon = |p: &Path| std::fs::canonicalize(p).unwrap_or_else(|_| p.to_path_buf());
    canon(a) == canon(b)
}

/// Built-ins, then project, user and plugin commands/skills. A later duplicate name is dropped (Claude Code:
/// built-ins win, then project over user). `claude_dir` = the Claude config dir (on pc the same dir as the user's `c`: `.claude-2`).
pub fn collect(claude_dir: &Path, cwd: Option<&str>) -> Vec<Value> {
    let mut found = builtins();
    if let Some(cwd) = cwd.filter(|c| !c.is_empty()) {
        let proj = Path::new(cwd).join(".claude");
        if !same_dir(&proj, claude_dir) {
            found.extend(scan_commands(&proj.join("commands"), "project", ""));
            found.extend(scan_skills(&proj.join("skills"), "project", ""));
        }
    }
    found.extend(scan_commands(&claude_dir.join("commands"), "user", ""));
    found.extend(scan_skills(&claude_dir.join("skills"), "skill", ""));
    for (plugin, path) in enabled_plugins(claude_dir) {
        let prefix = format!("{plugin}:");
        found.extend(scan_commands(&path.join("commands"), "plugin", &prefix));
        found.extend(scan_skills(&path.join("skills"), "plugin-skill", &prefix));
    }
    let mut seen = HashSet::new();
    found.into_iter().filter(|c| seen.insert(c["name"].as_str().unwrap_or_default().to_owned())).collect()
}

type Entry = (Instant, f64, Arc<Vec<Value>>);

/// Per-cwd cache in front of [`collect`] (it reads a few dozen small files).
pub struct SlashCatalog {
    pub claude_dir: PathBuf,
    pub ttl: Duration,
    cache: Mutex<HashMap<String, Entry>>,
}

impl SlashCatalog {
    pub fn new(claude_dir: PathBuf) -> Self {
        Self { claude_dir, ttl: CACHE_TTL, cache: Mutex::new(HashMap::new()) }
    }

    /// The list for `cwd` and when it was read (unix seconds). `fresh` skips the cache.
    pub fn get(&self, cwd: Option<&str>, fresh: bool) -> (Arc<Vec<Value>>, f64) {
        let key = cwd.unwrap_or_default().to_owned();
        let now = Instant::now();
        {
            let cache = self.cache.lock().unwrap_or_else(|e| e.into_inner());
            if let Some((_, stamp, list)) = cache.get(&key).filter(|(at, _, _)| !fresh && now.duration_since(*at) < self.ttl) {
                return (list.clone(), *stamp);
            }
        }
        // A panic while scanning never fails the popup: the built-ins still help.
        let claude_dir = self.claude_dir.clone();
        let list = std::panic::catch_unwind(|| collect(&claude_dir, cwd)).unwrap_or_else(|_| builtins());
        let list = Arc::new(list);
        let stamp = super::pty::now();
        let mut cache = self.cache.lock().unwrap_or_else(|e| e.into_inner());
        cache.insert(key, (now, stamp, list.clone()));
        let oldest = (cache.len() > MAX_CACHED).then(|| cache.iter().min_by_key(|(_, (at, _, _))| *at).map(|(k, _)| k.clone())).flatten();
        if let Some(oldest) = oldest {
            cache.remove(&oldest);
        }
        (list, stamp)
    }
}

#[derive(Clone)]
struct Slash {
    manager: Arc<Manager>,
    computer: Option<Arc<super::computer::ComputerManager>>,
    catalog: Arc<SlashCatalog>,
}

/// `GET /sessions/{id}/commands`: any session the registry knows, live or not. A computer chat
/// (`pc-…`, read-only): the same list for its cwd, or an empty list when it is not known (never 404).
async fn commands(State(st): State<Slash>, UrlPath(id): UrlPath<String>, Query(query): Query<HashMap<String, String>>) -> Response {
    let fresh = query.get("fresh").map(String::as_str) == Some("1");
    let work = move || -> Result<Value, super::sessions::ApiError> {
        if super::computer::is_computer_id(&id) {
            let cwd = st.computer.as_ref().and_then(|pc| pc.cwd(&id));
            let Some(cwd) = cwd else {
                return Ok(json!({"commands": [], "cwd": null, "cached_at": super::pty::now()}));
            };
            let (list, stamp) = st.catalog.get(Some(&cwd), fresh);
            return Ok(json!({"commands": *list, "cwd": cwd, "cached_at": stamp}));
        }
        let session = st.manager.get(&id)?;
        let cwd = session["cwd"].as_str().map(str::to_owned);
        let (list, stamp) = st.catalog.get(cwd.as_deref(), fresh);
        Ok(json!({"commands": *list, "cwd": cwd, "cached_at": stamp}))
    };
    match tokio::task::spawn_blocking(work).await {
        Ok(Ok(body)) => (StatusCode::OK, Json(body)).into_response(),
        Ok(Err(e)) => api_error(StatusCode::from_u16(e.status).unwrap_or(StatusCode::INTERNAL_SERVER_ERROR), e.code, &e.message),
        Err(_) => api_error(StatusCode::INTERNAL_SERVER_ERROR, "internal", "The request failed"),
    }
}

/// The route, merged into `routes::build` (inside the bearer layer like every `/api/cbox/*` route).
pub fn router<S: Clone + Send + Sync + 'static>(manager: Arc<Manager>) -> Router<S> {
    router_with(manager, None)
}

/// [`router`] that also answers for computer chats (`pc-…`).
pub fn router_with<S: Clone + Send + Sync + 'static>(manager: Arc<Manager>, computer: Option<Arc<super::computer::ComputerManager>>) -> Router<S> {
    let catalog = Arc::new(SlashCatalog::new(manager.conf.claude_config_dir.clone()));
    Router::new().route("/api/cbox/sessions/{id}/commands", get(commands)).with_state(Slash { manager, computer, catalog })
}

#[cfg(test)]
mod tests {
    use super::*;

    fn write(path: &Path, text: &str) {
        std::fs::create_dir_all(path.parent().unwrap()).unwrap();
        std::fs::write(path, text).unwrap();
    }

    fn names(list: &[Value]) -> Vec<&str> {
        list.iter().map(|c| c["name"].as_str().unwrap()).collect()
    }

    #[test]
    fn builtins_are_valid_names_and_menus_match_the_reference_app() {
        let b = builtins();
        assert_eq!(b.len(), 36);
        assert!(b.iter().all(|c| is_name(c["name"].as_str().unwrap()) && c["source"] == "builtin"));
        assert_eq!(&names(&b)[..3], ["model", "effort", "compact"]);
        let menus: Vec<&str> = b.iter().filter(|c| c["menu"] == true).map(|c| c["name"].as_str().unwrap()).collect();
        assert!(menus.contains(&"model") && menus.contains(&"config") && !menus.contains(&"compact"));
        assert!(!names(&b).iter().any(|n| matches!(*n, "exit" | "login" | "logout" | "restart")));
        assert_eq!(b[2]["argument_hint"], "<optional custom summarization instructions>");
        assert_eq!(b[0]["argument_hint"], Value::Null);
    }

    #[test]
    fn names_follow_the_command_token() {
        for ok in ["model", "a", "superpowers:brainstorming", "code-review", "x_1"] {
            assert!(is_name(ok), "{ok}");
        }
        for bad in ["", "1abc", "-x", "has space", "tmp/x", "é", &"a".repeat(81)] {
            assert!(!is_name(bad), "{bad}");
        }
        assert!(is_name(&"a".repeat(80)));
    }

    #[test]
    fn frontmatter_simple_keys_quotes_and_edges() {
        let fm = frontmatter("---\nname: \"x\"\nDescription: hi: there\n  nested: no\n# c\n- l\nargument-hint: '<path>'\n---\nbody");
        assert_eq!(fm["name"], "x");
        assert_eq!(fm["description"], "hi: there");
        assert_eq!(fm["argument-hint"], "<path>");
        assert!(!fm.contains_key("nested"));
        assert_eq!(frontmatter("---\r\na: 1\r\n---\r\n")["a"], "1");
        assert_eq!(frontmatter("---  \na: 1\n---")["a"], "1");
        assert!(frontmatter("no fm\n---\na: 1\n---").is_empty());
        // slash.py's regex needs a line between the fences, and a closing fence at all.
        assert!(frontmatter("---\n---\na: 1\n").is_empty());
        assert!(frontmatter("---\na: 1\n").is_empty());
        assert_eq!(first_line("---\na: 1\n---\n\n## Do the thing\nmore"), "Do the thing");
        assert_eq!(first_line("   \n# Title  \n"), "Title");
        assert_eq!(clean("  a \n b\t c "), "a b c");
    }

    #[test]
    fn scans_commands_skills_hidden_and_subfolders() {
        let dir = tempfile::tempdir().unwrap();
        let root = dir.path().join("commands");
        write(&root.join("deploy.md"), "---\ndescription: Ship it\nargument-hint: <env>\n---\nx");
        write(&root.join("frontend").join("lint.md"), "# Lint the UI\n");
        write(&root.join("secret.md"), "---\nuser-invocable: false\n---\n");
        write(&root.join("bad name.md"), "x");
        write(&root.join("notes.txt"), "x");
        let cmds = scan_commands(&root, "user", "");
        assert_eq!(names(&cmds), ["deploy", "lint"]);
        assert_eq!(cmds[0]["argument_hint"], "<env>");
        assert_eq!(cmds[0]["description"], "Ship it");
        assert_eq!(cmds[1]["description"], "Lint the UI (user:frontend)");
        assert_eq!(names(&scan_commands(&root, "plugin", "p:")), ["p:deploy", "p:lint"]);
        assert!(scan_commands(&dir.path().join("missing"), "user", "").is_empty());

        let skills = dir.path().join("skills");
        write(&skills.join("alpha").join("SKILL.md"), "---\nname: alpha-x\ndescription: \"Does alpha\"\n---\n");
        write(&skills.join("beta").join("SKILL.md"), "Beta first line\n");
        write(&skills.join("gamma").join("SKILL.md"), "---\nuser-invocable: FALSE\n---\n");
        std::fs::create_dir_all(skills.join("empty")).unwrap();
        let s = scan_skills(&skills, "skill", "");
        assert_eq!(names(&s), ["alpha-x", "beta"]);
        assert_eq!(s[0]["description"], "Does alpha");
        assert_eq!(s[1]["description"], "Beta first line");
        assert_eq!(s[1]["source"], "skill");
    }

    #[test]
    fn a_bom_keeps_the_frontmatter_and_a_huge_file_reads_only_its_head() {
        let dir = tempfile::tempdir().unwrap();
        let root = dir.path().join("commands");
        write(&root.join("win.md"), "\u{FEFF}---\r\ndescription: Saved on Windows\r\nargument-hint: <x>\r\n---\r\nbody");
        write(&root.join("big.md"), &format!("---\ndescription: Big one\n---\n{}", "x".repeat(5 * 1024 * 1024)));
        let skills = dir.path().join("skills");
        write(&skills.join("bom").join("SKILL.md"), "\u{FEFF}---\nname: bom-skill\ndescription: With a BOM\n---\n");
        let cmds = scan_commands(&root, "user", "");
        assert_eq!(names(&cmds), ["big", "win"]);
        assert_eq!(cmds[0]["description"], "Big one");
        assert_eq!(cmds[1]["description"], "Saved on Windows");
        assert_eq!(cmds[1]["argument_hint"], "<x>");
        let s = scan_skills(&skills, "skill", "");
        assert_eq!(names(&s), ["bom-skill"]);
        assert_eq!(s[0]["description"], "With a BOM");
        // Only the head is read: a body past MAX_HEAD never makes it into the text.
        assert!(head(&root.join("big.md")).len() as u64 <= MAX_HEAD);
        assert!(!head(&root.join("win.md")).starts_with('\u{FEFF}'));
    }

    #[cfg(unix)]
    #[test]
    fn symlinks_in_commands_and_skills_are_skipped() {
        use std::os::unix::fs::symlink;
        let dir = tempfile::tempdir().unwrap();
        let outside = dir.path().join("outside");
        write(&outside.join("secret.txt"), "TOKEN=hunter2\n");
        write(&outside.join("folder").join("leak.md"), "# leaked folder\n");
        let root = dir.path().join("commands");
        write(&root.join("real.md"), "# Real one\n");
        symlink(outside.join("secret.txt"), root.join("token.md")).unwrap();
        symlink(outside.join("folder"), root.join("linked")).unwrap();
        let cmds = scan_commands(&root, "user", "");
        assert_eq!(names(&cmds), ["real"]);
        assert!(!cmds.iter().any(|c| c["description"].as_str().unwrap().contains("hunter2")));

        let skills = dir.path().join("skills");
        write(&skills.join("ok").join("SKILL.md"), "OK skill\n");
        std::fs::create_dir_all(skills.join("sneaky")).unwrap();
        symlink(outside.join("secret.txt"), skills.join("sneaky").join("SKILL.md")).unwrap();
        let s = scan_skills(&skills, "skill", "");
        assert_eq!(names(&s), ["ok"]);
    }

    #[test]
    fn collect_orders_dedupes_and_reads_enabled_plugins() {
        let dir = tempfile::tempdir().unwrap();
        let claude = dir.path().join(".claude-2");
        let cwd = dir.path().join("proj");
        write(&cwd.join(".claude").join("commands").join("shared.md"), "Project shared\n");
        write(&cwd.join(".claude").join("commands").join("model.md"), "Not the built-in\n");
        write(&claude.join("commands").join("shared.md"), "User shared\n");
        write(&claude.join("commands").join("mine.md"), "Mine\n");
        write(&claude.join("skills").join("sk").join("SKILL.md"), "Skill\n");
        let plug = dir.path().join("plugins").join("sp");
        write(&plug.join("skills").join("brainstorming").join("SKILL.md"), "Brainstorm\n");
        write(&plug.join("commands").join("go.md"), "Go\n");
        let off = dir.path().join("plugins").join("off");
        write(&off.join("commands").join("never.md"), "x\n");
        write(&claude.join("settings.json"), r#"{"enabledPlugins": {"superpowers@market": true, "off@market": false, "ghost@m": true}}"#);
        let installed = json!({"plugins": {
            "superpowers@market": [{"installPath": plug.to_string_lossy()}],
            "off@market": [{"installPath": off.to_string_lossy()}],
        }});
        write(&claude.join("plugins").join("installed_plugins.json"), &installed.to_string());
        assert_eq!(enabled_plugins(&claude), vec![("superpowers".to_owned(), plug.clone())]);

        let all = collect(&claude, Some(cwd.to_str().unwrap()));
        let n = names(&all);
        assert_eq!(&n[..BUILTINS.len()], &names(&builtins())[..]);
        assert_eq!(&n[BUILTINS.len()..], ["shared", "mine", "sk", "superpowers:go", "superpowers:brainstorming"]);
        let shared = all.iter().find(|c| c["name"] == "shared").unwrap();
        assert_eq!((shared["source"].as_str(), shared["description"].as_str()), (Some("project"), Some("Project shared")));
        assert_eq!(all.iter().find(|c| c["name"] == "model").unwrap()["source"], "builtin");
        assert_eq!(all.iter().find(|c| c["name"] == "superpowers:brainstorming").unwrap()["source"], "plugin-skill");
        // No cwd, a broken settings.json: built-ins and user commands still come back.
        write(&claude.join("settings.json"), "{not json");
        let n2 = collect(&claude, None);
        assert_eq!(&names(&n2)[BUILTINS.len()..], ["mine", "shared", "sk"]);
        // A session whose `<cwd>\.claude` is the config dir itself scans it once, as the user's.
        let same = collect(&cwd.join(".claude"), Some(cwd.to_str().unwrap()));
        assert_eq!(&names(&same)[BUILTINS.len()..], ["shared"]);
        assert_eq!(same.last().unwrap()["source"], "user");
    }

    #[test]
    fn catalog_caches_per_cwd_and_fresh_rereads() {
        let dir = tempfile::tempdir().unwrap();
        let claude = dir.path().join("cfg");
        let cat = SlashCatalog::new(claude.clone());
        let (a, t1) = cat.get(None, false);
        assert_eq!(a.len(), BUILTINS.len());
        write(&claude.join("commands").join("new.md"), "New\n");
        let (b, t2) = cat.get(None, false);
        assert_eq!((b.len(), t2), (BUILTINS.len(), t1), "cached within the ttl");
        let (c, _) = cat.get(Some("other"), false);
        assert_eq!(c.len(), BUILTINS.len() + 1, "another cwd is its own entry");
        let (d, _) = cat.get(None, true);
        assert_eq!(d.len(), BUILTINS.len() + 1, "fresh skips the cache");
        let mut short = SlashCatalog::new(claude);
        short.ttl = Duration::ZERO;
        short.get(None, false);
        write(&dir.path().join("cfg").join("commands").join("two.md"), "Two\n");
        assert_eq!(short.get(None, false).0.len(), BUILTINS.len() + 2, "expired entries are re-read");
    }

    #[tokio::test(flavor = "multi_thread", worker_threads = 2)]
    async fn route_lists_commands_for_a_known_session_and_404s_others() {
        use super::super::pty::PtyHost;
        use super::super::sessions::{CboxConf, Registry, new_session};
        use crate::term::testkit;
        let dir = tempfile::tempdir().unwrap();
        let home = dir.path().join("home");
        let cfg = dir.path().join("cfg");
        write(&cfg.join("commands").join("hello.md"), "---\ndescription: Say hi\n---\n");
        write(&home.join(".claude").join("commands").join("proj.md"), "Project one\n");
        let conf = CboxConf::new(dir.path().join("cbox"), home.clone(), dir.path().join("no-claude"), cfg, PathBuf::from("pc-agent.exe"));
        let id = "aaaaaaaa-0000-4000-8000-000000000001";
        let mut reg = Registry::new(conf.root.join("sessions.json"));
        reg.put(new_session(home.to_str().unwrap(), None, None, 1.0, id));
        reg.save().unwrap();
        let m = Manager::new(conf, PtyHost::new(), Arc::new(|_, _| Ok(())), Arc::new(|_| {}));
        m.start();
        let addr = testkit::serve(super::super::routes::router(m.clone(), true)).await;
        let (status, body) = testkit::http(addr, "GET", &format!("/api/cbox/sessions/{id}/commands"), "").await;
        assert_eq!(status, 200, "{body}");
        let v: Value = serde_json::from_str(&body).unwrap();
        let list = v["commands"].as_array().unwrap();
        assert_eq!(list[0]["name"], "model");
        assert_eq!(&names(list)[BUILTINS.len()..], ["proj", "hello"]);
        assert_eq!(v["cwd"], home.to_str().unwrap());
        assert!(v["cached_at"].as_f64().unwrap() > 0.0);
        assert_eq!(testkit::http(addr, "GET", &format!("/api/cbox/sessions/{id}/commands?fresh=1"), "").await.0, 200);
        let other = "bbbbbbbb-0000-4000-8000-000000000002";
        let (status, body) = testkit::http(addr, "GET", &format!("/api/cbox/sessions/{other}/commands"), "").await;
        assert_eq!((status, body.contains("\"not_found\"")), (404, true), "{body}");
        // The POST actions on the same path shape still route to `{action}`.
        assert_eq!(testkit::http(addr, "POST", &format!("/api/cbox/sessions/{other}/close"), "{}").await.0, 404);
    }

    #[tokio::test]
    async fn the_commands_route_needs_the_bearer_token() {
        use super::super::pty::PtyHost;
        use super::super::sessions::{CboxConf, Registry, new_session};
        use crate::term::testkit;
        use tokio::io::{AsyncReadExt, AsyncWriteExt};
        let dir = tempfile::tempdir().unwrap();
        let home = dir.path().join("home");
        let conf = CboxConf::new(dir.path().join("cbox"), home.clone(), dir.path().join("no-claude"), dir.path().join("cfg"), PathBuf::from("pc-agent.exe"));
        let id = "aaaaaaaa-0000-4000-8000-000000000001";
        let mut reg = Registry::new(conf.root.join("sessions.json"));
        reg.put(new_session(home.to_str().unwrap(), None, None, 1.0, id));
        reg.save().unwrap();
        let m = Manager::new(conf, PtyHost::new(), Arc::new(|_, _| Ok(())), Arc::new(|_| {}));
        m.start();
        // The production check (server.rs `auth` wraps every cbox route with `protocol::authorized`).
        let app = super::super::routes::router(m.clone(), true).layer(axum::middleware::from_fn(
            |req: axum::extract::Request, next: axum::middleware::Next| async move {
                if crate::protocol::authorized(req.headers(), req.uri(), "secret") {
                    next.run(req).await
                } else {
                    axum::http::StatusCode::UNAUTHORIZED.into_response()
                }
            },
        ));
        let addr = testkit::serve(app).await;
        let path = format!("/api/cbox/sessions/{id}/commands");
        assert_eq!(testkit::http(addr, "GET", &path, "").await.0, 401, "no token");
        assert_eq!(testkit::http(addr, "GET", &format!("{path}?token=secret"), "").await.0, 401, "query tokens are Control-only");
        let get = |auth: &'static str| {
            let path = path.clone();
            async move {
                let mut s = tokio::net::TcpStream::connect(addr).await.unwrap();
                let req = format!("GET {path} HTTP/1.1\r\nHost: x\r\nAuthorization: {auth}\r\nConnection: close\r\n\r\n");
                s.write_all(req.as_bytes()).await.unwrap();
                let mut out = String::new();
                s.read_to_string(&mut out).await.unwrap();
                out
            }
        };
        assert!(get("Bearer wrong").await.starts_with("HTTP/1.1 401"));
        let ok = get("Bearer secret").await;
        assert!(ok.starts_with("HTTP/1.1 200"), "{ok}");
        assert!(ok.contains("\"commands\""));
    }
}
