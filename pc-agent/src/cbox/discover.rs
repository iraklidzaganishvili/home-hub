//! "Computer sessions": Claude chats the user started themselves in their WezTerm on the PC.
//!
//! = pid-file entries ([`super::pidfile`]) with `kind=interactive`, `entrypoint=cli`, alive, not one
//! of the box's own pids, whose process chain reaches `wezterm-mux-server.exe`. Each is mapped to a
//! WezTerm pane ([`super::wezpane`]) by title: the pane title is `✳ ` (or a spinner glyph) + the
//! transcript's latest `ai-title` (or `custom-title`). A title shared by several chats/panes, or no
//! title, falls back to finding the chat's last prompt (`last-prompt` record) in the pane's text.
//! Unmatched chats are still listed, with `attach = read_only`.
#![allow(dead_code)] // wired into sessions/routes in wave 2

use std::collections::{HashMap, HashSet};
use std::io::{Read, Seek, SeekFrom};
use std::path::{Path, PathBuf};

use serde::Serialize;
use serde_json::Value;

use super::pidfile::{self, PidEntry, ProcInfo, ProcTable};
use super::wezpane::{self, CliRunner, Pane, Wez};

/// The process a computer session's chain must reach (claude ← pwsh ← this).
pub const TERMINAL_HOST: &str = "wezterm-mux-server.exe";
/// How far up the parent chain to look.
const MAX_HOPS: usize = 8;
/// Pane lines compared in the last-prompt fallback.
const FALLBACK_LINES: usize = 60;
/// At most this many panes are read with get-text per discovery (fallback only).
const MAX_GET_TEXT: usize = 16;
/// One deadline for all fallback get-text reads of a discovery pass (each read has its own CLI
/// timeout too): a pass never stacks 16 slow reads. Panes not read in time stay unmapped this pass.
pub const READ_BUDGET: std::time::Duration = std::time::Duration::from_secs(4);

#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize)]
#[serde(rename_all = "snake_case")]
pub enum Attach {
    /// Mapped to a pane: send/interrupt/answer can work (wave 3).
    Ok,
    /// No pane found: chat readable from the transcript, composer disabled.
    ReadOnly,
}

impl Attach {
    pub fn as_str(self) -> &'static str {
        match self {
            Attach::Ok => "ok",
            Attach::ReadOnly => "read_only",
        }
    }
}

/// One Claude chat running in the user's WezTerm.
#[derive(Clone, Debug, PartialEq, Serialize)]
pub struct ComputerSession {
    /// `"pc-" + sessionId`.
    pub id: String,
    pub session_id: String,
    pub pid: u32,
    /// custom-title → ai-title → pid-file `name` → "Claude chat".
    pub name: String,
    pub cwd: String,
    /// Unix ms (pid file `startedAt`).
    pub started_at: Option<u64>,
    /// Unix ms (pid file `updatedAt`).
    pub updated_at: Option<u64>,
    /// Pid file `status` (idle | busy | shell …).
    pub status: Option<String>,
    /// Pid file `waitingFor` (e.g. "input needed").
    pub waiting_for: Option<String>,
    /// Unix ms (pid file `statusUpdatedAt`): the live state's fallbacks compare it with hook rows.
    #[serde(skip)]
    pub status_updated_at: Option<u64>,
    pub pane_id: Option<u64>,
    pub attach: Attach,
    pub transcript: PathBuf,
    /// `#rrggbb` of its kitty tab on the PC (tmux mode, tabcolor.rs).
    #[serde(skip)]
    pub tab_color: Option<String>,
}

// ------------------------------------------------------------------ transcript titles

/// What discovery needs from a transcript.
#[derive(Clone, Debug, Default, PartialEq)]
pub struct TitleInfo {
    pub ai_title: Option<String>,
    pub custom_title: Option<String>,
    pub last_prompt: Option<String>,
}

impl TitleInfo {
    /// The title the pane shows: custom (a /rename) wins over the AI title.
    pub fn title(&self) -> Option<&str> {
        self.custom_title.as_deref().or(self.ai_title.as_deref()).filter(|t| !t.trim().is_empty())
    }
}

#[derive(Default)]
struct Tail {
    offset: u64,
    partial: Vec<u8>,
    info: TitleInfo,
}

/// Incremental reader of the title/last-prompt records, per transcript path (appends only are read
/// again; a shrunk file is re-read from the start). Keep one across discovery calls.
#[derive(Default)]
pub struct TitleCache {
    tails: HashMap<PathBuf, Tail>,
}

impl TitleCache {
    pub fn new() -> Self {
        Self::default()
    }

    /// Titles of the transcript at `path` (default/empty if it does not exist yet).
    pub fn get(&mut self, path: &Path) -> TitleInfo {
        let tail = self.tails.entry(path.to_path_buf()).or_default();
        let Ok(mut f) = std::fs::File::open(path) else { return tail.info.clone() };
        let len = f.metadata().map(|m| m.len()).unwrap_or(0);
        if len < tail.offset {
            *tail = Tail::default();
        }
        if len > tail.offset && f.seek(SeekFrom::Start(tail.offset)).is_ok() {
            let mut buf = Vec::new();
            if f.take(len - tail.offset).read_to_end(&mut buf).is_ok() {
                tail.offset += buf.len() as u64;
                let mut data = std::mem::take(&mut tail.partial);
                data.extend_from_slice(&buf);
                let mut start = 0;
                for (i, b) in data.iter().enumerate() {
                    if *b == b'\n' {
                        scan_line(&data[start..i], &mut tail.info);
                        start = i + 1;
                    }
                }
                tail.partial = data[start..].to_vec();
            }
        }
        tail.info.clone()
    }

    /// Forget transcripts not in `keep` (call after a discovery pass).
    pub fn retain(&mut self, keep: &HashSet<PathBuf>) {
        self.tails.retain(|p, _| keep.contains(p));
    }
}

fn scan_line(line: &[u8], info: &mut TitleInfo) {
    // Cheap pre-filter: only these three record types are parsed.
    let hit = |needle: &[u8]| line.windows(needle.len()).any(|w| w == needle);
    if !(hit(b"\"ai-title\"") || hit(b"\"custom-title\"") || hit(b"\"last-prompt\"")) {
        return;
    }
    let Ok(v) = serde_json::from_slice::<Value>(line) else { return };
    let s = |k: &str| v.get(k).and_then(Value::as_str).map(str::to_string);
    match v.get("type").and_then(Value::as_str) {
        Some("ai-title") => info.ai_title = s("aiTitle").or(info.ai_title.take()),
        Some("custom-title") => info.custom_title = s("customTitle").or(info.custom_title.take()),
        Some("last-prompt") => info.last_prompt = s("lastPrompt").or(info.last_prompt.take()),
        _ => {}
    }
}

// ------------------------------------------------------------------ filters

/// `kind=interactive`, `entrypoint=cli` (excludes `bg` daemons and `sdk-cli` remote-control children).
pub fn is_interactive_cli(e: &PidEntry) -> bool {
    e.kind.as_deref() == Some("interactive") && e.entrypoint.as_deref() == Some("cli")
}

/// Does `pid`'s parent chain reach [`TERMINAL_HOST`] within [`MAX_HOPS`]? A parent created after its
/// child is a reused pid and stops the walk.
pub fn under_wezterm(pid: u32, table: &HashMap<u32, &ProcInfo>, procs: &dyn ProcTable) -> bool {
    under_host(pid, table, procs, TERMINAL_HOST)
}

/// Does `pid`'s parent chain reach a process named `host` within [`MAX_HOPS`]? (See [`under_wezterm`].)
pub fn under_host(pid: u32, table: &HashMap<u32, &ProcInfo>, procs: &dyn ProcTable, host: &str) -> bool {
    let mut cur = pid;
    let mut child_created = procs.created(pid);
    for _ in 0..MAX_HOPS {
        let Some(row) = table.get(&cur) else { return false };
        let parent = row.ppid;
        if parent == 0 || parent == cur {
            return false;
        }
        let Some(prow) = table.get(&parent) else { return false };
        let pc = procs.created(parent);
        if let (Some(p), Some(c)) = (pc, child_created)
            && p > c
        {
            return false;
        }
        if prow.name.eq_ignore_ascii_case(host) {
            return true;
        }
        cur = parent;
        child_created = pc;
    }
    false
}

/// The pid-file entries that are computer sessions (before pane mapping), on Windows: under WezTerm.
pub fn candidates(entries: &[PidEntry], own_pids: &HashSet<u32>, procs: &dyn ProcTable) -> Vec<PidEntry> {
    candidates_in(entries, own_pids, procs, Some(TERMINAL_HOST))
}

/// [`candidates`] whose chain reaches a process named `host`; None = any terminal (Linux: kitty,
/// tmux, anything; the pane comes from the process chain, see `tmuxpane::chain_bind`).
pub fn candidates_in(entries: &[PidEntry], own_pids: &HashSet<u32>, procs: &dyn ProcTable, host: Option<&str>) -> Vec<PidEntry> {
    let rows = procs.processes();
    let table = pidfile::by_pid(&rows);
    let mut seen = HashSet::new();
    entries
        .iter()
        .filter(|e| is_interactive_cli(e))
        .filter(|e| e.pid.is_some_and(|p| !own_pids.contains(&p)))
        .filter(|e| e.session_id.as_deref().is_some_and(pidfile::valid_session_id))
        .filter(|e| pidfile::alive(e, &table, procs))
        .filter(|e| host.is_none_or(|h| under_host(e.pid.unwrap_or(0), &table, procs, h)))
        .filter(|e| seen.insert(e.session_id.clone()))
        .cloned()
        .collect()
}

// ------------------------------------------------------------------ pane mapping

/// Whitespace-collapsed text for the fallback compare.
fn squash(s: &str) -> String {
    s.split_whitespace().collect::<Vec<_>>().join(" ")
}

/// The part of a last prompt looked for in the pane: its first non-empty line, squashed, ≤60 chars
/// (long prompts wrap in the terminal). None if shorter than 3 chars (too weak to match on).
pub fn prompt_probe(prompt: &str) -> Option<String> {
    let line = prompt.lines().map(squash).find(|l| !l.is_empty())?;
    let probe: String = line.chars().take(60).collect();
    (probe.chars().count() >= 3).then_some(probe)
}

/// Map chats to panes. `titles[i]` belongs to `chats[i]`; `text(pane)` reads a pane's bottom lines
/// (only called for the fallback). Returns one `Option<pane_id>` per chat; a pane is used once.
pub fn map_panes(titles: &[TitleInfo], panes: &[Pane], text: &mut dyn FnMut(u64) -> Option<String>) -> Vec<Option<u64>> {
    map_panes_within(titles, panes, text, READ_BUDGET)
}

/// [`map_panes`] with the fallback reads cut off once `budget` (from the call) is spent.
pub fn map_panes_within(
    titles: &[TitleInfo],
    panes: &[Pane],
    text: &mut dyn FnMut(u64) -> Option<String>,
    budget: std::time::Duration,
) -> Vec<Option<u64>> {
    let deadline = std::time::Instant::now() + budget;
    let mut out = vec![None; titles.len()];
    let mut used: HashSet<u64> = HashSet::new();
    // 1. Unique title on both sides.
    let mut by_title: HashMap<&str, Vec<u64>> = HashMap::new();
    for p in panes {
        by_title.entry(wezpane::strip_glyph(&p.title)).or_default().push(p.pane_id);
    }
    let mut chats_by_title: HashMap<&str, usize> = HashMap::new();
    for t in titles {
        if let Some(t) = t.title() {
            *chats_by_title.entry(t.trim()).or_default() += 1;
        }
    }
    for (i, t) in titles.iter().enumerate() {
        let Some(title) = t.title().map(str::trim) else { continue };
        if let Some(ids) = by_title.get(title)
            && ids.len() == 1
            && chats_by_title.get(title) == Some(&1)
        {
            out[i] = Some(ids[0]);
            used.insert(ids[0]);
        }
    }
    // 2. Fallback for the rest: the chat's last prompt seen in exactly one remaining pane, and that
    //    pane matched by no other remaining chat. Pool = panes sharing the chat's title, or every
    //    unused pane when the chat has no title / no pane has it.
    let mut texts: HashMap<u64, Option<String>> = HashMap::new();
    let mut reads = 0usize;
    // (chat, panes showing its prompt, every candidate pane was read): a match is unique only if
    // nothing was skipped (read cap, deadline) or failed; otherwise the chat stays read-only.
    let mut found: Vec<(usize, Vec<u64>, bool)> = Vec::new();
    for (i, t) in titles.iter().enumerate() {
        if out[i].is_some() {
            continue;
        }
        let Some(probe) = t.last_prompt.as_deref().and_then(prompt_probe) else { continue };
        let pool: Vec<u64> = match t.title().map(str::trim).and_then(|x| by_title.get(x)) {
            Some(ids) => ids.iter().copied().filter(|id| !used.contains(id)).collect(),
            None => panes.iter().map(|p| p.pane_id).filter(|id| !used.contains(id)).collect(),
        };
        let mut hits = Vec::new();
        let mut complete = true;
        for id in pool {
            if !texts.contains_key(&id) {
                if reads >= MAX_GET_TEXT || std::time::Instant::now() >= deadline {
                    complete = false;
                    continue;
                }
                reads += 1;
                texts.insert(id, text(id).map(|s| squash(&s)));
            }
            match texts[&id].as_deref() {
                None => complete = false,
                Some(s) if s.contains(&probe) => hits.push(id),
                Some(_) => {}
            }
        }
        found.push((i, hits, complete));
    }
    let mut claims: HashMap<u64, usize> = HashMap::new();
    for (_, hits, _) in &found {
        for id in hits {
            *claims.entry(*id).or_default() += 1;
        }
    }
    for (i, hits, complete) in found {
        if complete
            && let [id] = hits[..]
            && claims.get(&id) == Some(&1)
            && used.insert(id)
        {
            out[i] = Some(id);
        }
    }
    out
}

// ------------------------------------------------------------------ discovery

/// Every computer session, mapped to panes where possible. `own_pids` = the box's own claude pids.
/// Re-resolves the WezTerm socket on every call; if WezTerm is unreachable every chat is
/// `read_only`. Never starts WezTerm, never writes to a pane.
pub fn discover(
    home: &Path,
    own_pids: &HashSet<u32>,
    procs: &dyn ProcTable,
    cli: &dyn CliRunner,
    titles: &mut TitleCache,
) -> Vec<ComputerSession> {
    let chats = candidates(&pidfile::read_all(home), own_pids, procs);
    if chats.is_empty() {
        titles.retain(&HashSet::new());
        return Vec::new();
    }
    let paths: Vec<PathBuf> = chats.iter().map(|e| pidfile::transcript_path(home, e).unwrap_or_default()).collect();
    let infos: Vec<TitleInfo> = paths.iter().map(|p| titles.get(p)).collect();
    titles.retain(&paths.iter().cloned().collect());
    let wez = Wez::connect(home, procs, cli);
    let panes = wez.as_ref().and_then(|w| w.list().ok()).unwrap_or_default();
    let mut text = |id: u64| wez.as_ref().and_then(|w| w.get_text(id, FALLBACK_LINES).ok()).map(|l| l.join("\n"));
    let mapped = map_panes(&infos, &panes, &mut text);
    chats.iter().zip(&infos).zip(paths).zip(mapped).map(|(((e, info), transcript), pane_id)| session_of(e, info, transcript, pane_id)).collect()
}

/// The [`ComputerSession`] of pid-file entry `e` (titles `info`, transcript at `transcript`), mapped to
/// `pane_id` (None = `read_only`).
pub fn session_of(e: &PidEntry, info: &TitleInfo, transcript: PathBuf, pane_id: Option<u64>) -> ComputerSession {
    let sid = e.session_id.clone().unwrap_or_default();
    let name = info.title().map(str::to_string).or_else(|| e.name.clone().filter(|n| !n.is_empty())).unwrap_or_else(|| "Claude chat".into());
    ComputerSession {
        id: format!("pc-{sid}"),
        session_id: sid,
        pid: e.pid.unwrap_or(0),
        name,
        cwd: e.cwd.clone().unwrap_or_default(),
        started_at: e.started_at,
        updated_at: e.updated_at,
        status: e.status.clone(),
        waiting_for: e.waiting_for.clone(),
        status_updated_at: e.status_updated_at,
        pane_id,
        attach: if pane_id.is_some() { Attach::Ok } else { Attach::ReadOnly },
        transcript,
        tab_color: None,
    }
}
