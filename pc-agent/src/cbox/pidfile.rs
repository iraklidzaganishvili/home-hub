//! Claude Code's per-session pid files (`%USERPROFILE%\.claude-2\sessions\<pid>.json` and
//! `.claude\sessions\<pid>.json`): which Claude chats are running on the PC right now.
//!
//! Read side only. Every field is optional (Claude adds and drops fields between versions); a field of
//! the wrong type reads as absent instead of losing the whole file. The `<pid>.<hash>.key` files next
//! to them hold peer tokens and are never opened: only names ending in exactly `.json` are read.
//! Files of dead pids linger, so [`alive`] checks the pid AND its creation time (`procStart`, a
//! Windows FILETIME) against the live process table ([`ProcTable`], faked in tests).
#![allow(dead_code)] // wired into sessions/routes in wave 2

use std::collections::HashMap;
use std::path::{Path, PathBuf};

use serde_json::Value;

/// The config dirs whose `sessions\` folders are scanned, in order.
pub const CONFIG_DIRS: [&str; 2] = [".claude-2", ".claude"];
/// A pid file bigger than this is not a pid file (they are ~600 bytes).
const MAX_PIDFILE: u64 = 64 * 1024;

/// One parsed pid file.
#[derive(Clone, Debug, Default, PartialEq)]
pub struct PidEntry {
    /// The file it came from.
    pub file: PathBuf,
    /// The config dir it sits in (`<home>\.claude-2` or `<home>\.claude`).
    pub config_dir: PathBuf,
    pub pid: Option<u32>,
    pub session_id: Option<String>,
    pub cwd: Option<String>,
    /// Unix ms.
    pub started_at: Option<u64>,
    /// Process creation time as a Windows FILETIME (100 ns since 1601); a string in the file.
    pub proc_start: Option<u64>,
    pub version: Option<String>,
    /// `interactive` | `bg`.
    pub kind: Option<String>,
    /// `cli` | `sdk-cli`.
    pub entrypoint: Option<String>,
    pub name: Option<String>,
    /// `idle` | `busy` | `shell` …
    pub status: Option<String>,
    /// e.g. `input needed` | `dialog open`.
    pub waiting_for: Option<String>,
    /// Unix ms.
    pub updated_at: Option<u64>,
    /// Unix ms.
    pub status_updated_at: Option<u64>,
}

fn s(v: &Value, k: &str) -> Option<String> {
    v.get(k).and_then(Value::as_str).map(str::to_string)
}

/// A u64 given as a JSON number or a decimal string.
fn n(v: &Value, k: &str) -> Option<u64> {
    match v.get(k)? {
        Value::Number(x) => x.as_u64().or_else(|| x.as_f64().filter(|f| *f >= 0.0).map(|f| f as u64)),
        Value::String(x) => x.trim().parse().ok(),
        _ => None,
    }
}

/// Parse one pid file's text. None = not a JSON object.
pub fn parse(text: &str, file: &Path, config_dir: &Path) -> Option<PidEntry> {
    let v: Value = serde_json::from_str(text).ok()?;
    if !v.is_object() {
        return None;
    }
    Some(PidEntry {
        file: file.to_path_buf(),
        config_dir: config_dir.to_path_buf(),
        pid: n(&v, "pid").and_then(|p| u32::try_from(p).ok()),
        session_id: s(&v, "sessionId"),
        cwd: s(&v, "cwd"),
        started_at: n(&v, "startedAt"),
        proc_start: n(&v, "procStart"),
        version: s(&v, "version"),
        kind: s(&v, "kind"),
        entrypoint: s(&v, "entrypoint"),
        name: s(&v, "name"),
        status: s(&v, "status"),
        waiting_for: s(&v, "waitingFor"),
        updated_at: n(&v, "updatedAt"),
        status_updated_at: n(&v, "statusUpdatedAt"),
    })
}

/// True for a file name this module may open: `<anything>.json`, never `.key` or anything else.
pub fn is_pidfile_name(name: &str) -> bool {
    name.len() > 5 && name.ends_with(".json") && !name.contains(".key")
}

/// Every readable pid file under `<home>\.claude-2\sessions` and `<home>\.claude\sessions`.
/// Missing dirs, unreadable or malformed files are skipped. Sorted by (dir order, file name).
pub fn read_all(home: &Path) -> Vec<PidEntry> {
    let mut out = Vec::new();
    for dir in CONFIG_DIRS {
        let config_dir = home.join(dir);
        let Ok(rd) = std::fs::read_dir(config_dir.join("sessions")) else { continue };
        let mut files: Vec<PathBuf> = rd
            .flatten()
            .filter(|e| e.file_name().to_str().is_some_and(is_pidfile_name))
            .filter(|e| e.file_type().is_ok_and(|t| t.is_file()))
            .map(|e| e.path())
            .collect();
        files.sort();
        for file in files {
            if std::fs::metadata(&file).map_or(true, |m| m.len() > MAX_PIDFILE) {
                continue;
            }
            if let Ok(text) = std::fs::read_to_string(&file)
                && let Some(e) = parse(&text, &file, &config_dir)
            {
                out.push(e);
            }
        }
    }
    out
}

// ------------------------------------------------------------------ processes

/// One row of the process table.
#[derive(Clone, Debug, Default, PartialEq)]
pub struct ProcInfo {
    pub pid: u32,
    pub ppid: u32,
    /// Executable file name, e.g. `claude.exe`.
    pub name: String,
}

/// The live process table (real: Toolhelp snapshot + GetProcessTimes; tests: a fake).
pub trait ProcTable {
    /// Every running process (pid, parent pid, exe name). Cheap: no handles opened.
    fn processes(&self) -> Vec<ProcInfo>;
    /// The process's creation time as a FILETIME; None if gone or not queryable.
    fn created(&self, pid: u32) -> Option<u64>;
}

/// pid → row.
pub fn by_pid(table: &[ProcInfo]) -> HashMap<u32, &ProcInfo> {
    table.iter().map(|p| (p.pid, p)).collect()
}

/// Is the pid file's process still running? pid present in `table` AND its creation time equals
/// `procStart`. A file without `procStart` (older Claude) counts only if the pid is a `claude*` exe.
pub fn alive(entry: &PidEntry, table: &HashMap<u32, &ProcInfo>, procs: &dyn ProcTable) -> bool {
    let Some(pid) = entry.pid else { return false };
    let Some(row) = table.get(&pid) else { return false };
    match entry.proc_start {
        Some(want) => procs.created(pid) == Some(want),
        None => row.name.to_ascii_lowercase().starts_with("claude"),
    }
}

/// The real process table of this machine. Off Windows it is empty (computer sessions are a
/// Windows feature; Linux tests use fakes).
pub struct SystemProcs;

#[cfg(windows)]
impl ProcTable for SystemProcs {
    fn processes(&self) -> Vec<ProcInfo> {
        use windows::Win32::Foundation::CloseHandle;
        use windows::Win32::System::Diagnostics::ToolHelp::{
            CreateToolhelp32Snapshot, PROCESSENTRY32W, Process32FirstW, Process32NextW, TH32CS_SNAPPROCESS,
        };
        let mut out = Vec::new();
        // SAFETY: the snapshot handle is closed below; the entry struct is sized via dwSize.
        unsafe {
            let Ok(snap) = CreateToolhelp32Snapshot(TH32CS_SNAPPROCESS, 0) else { return out };
            let mut entry = PROCESSENTRY32W { dwSize: std::mem::size_of::<PROCESSENTRY32W>() as u32, ..Default::default() };
            let mut more = Process32FirstW(snap, &mut entry).is_ok();
            while more {
                let len = entry.szExeFile.iter().position(|c| *c == 0).unwrap_or(entry.szExeFile.len());
                if entry.th32ProcessID != 0 {
                    out.push(ProcInfo {
                        pid: entry.th32ProcessID,
                        ppid: entry.th32ParentProcessID,
                        name: String::from_utf16_lossy(&entry.szExeFile[..len]),
                    });
                }
                more = Process32NextW(snap, &mut entry).is_ok();
            }
            let _ = CloseHandle(snap);
        }
        out
    }

    fn created(&self, pid: u32) -> Option<u64> {
        use windows::Win32::Foundation::{CloseHandle, FILETIME};
        use windows::Win32::System::Threading::{GetProcessTimes, OpenProcess, PROCESS_QUERY_LIMITED_INFORMATION};
        // SAFETY: the handle is checked and closed; out-pointers live on this frame.
        unsafe {
            let h = OpenProcess(PROCESS_QUERY_LIMITED_INFORMATION, false, pid).ok()?;
            let (mut c, mut e, mut k, mut u) = (FILETIME::default(), FILETIME::default(), FILETIME::default(), FILETIME::default());
            let r = GetProcessTimes(h, &mut c, &mut e, &mut k, &mut u);
            let _ = CloseHandle(h);
            r.ok()?;
            Some((u64::from(c.dwHighDateTime) << 32) | u64::from(c.dwLowDateTime))
        }
    }
}

#[cfg(not(windows))]
impl ProcTable for SystemProcs {
    fn processes(&self) -> Vec<ProcInfo> {
        Vec::new()
    }
    fn created(&self, _pid: u32) -> Option<u64> {
        None
    }
}

// ------------------------------------------------------------------ transcript path

/// Claude Code's project folder name for a cwd: every non-ASCII-alphanumeric char → `-`
/// (`C:\Users\User\Desktop` → `C--Users-User-Desktop`; same rule as `sessions::cwd_slug`).
pub fn cwd_slug(cwd: &str) -> String {
    cwd.chars().map(|c| if c.is_ascii_alphanumeric() { c } else { '-' }).collect()
}

/// A sessionId safe to use as a file name (uuid-like).
pub fn valid_session_id(id: &str) -> bool {
    (1..=64).contains(&id.len()) && id.bytes().all(|b| b.is_ascii_alphanumeric() || b == b'-' || b == b'_')
}

/// The transcript of a pid-file session: `<home>\.claude\projects\<slug>\<sessionId>.jsonl`
/// (`.claude-2\projects` is a junction to it on pc). If that file does not exist but one under
/// the pid file's own config dir does, that one. None = no cwd / bad sessionId.
pub fn transcript_path(home: &Path, entry: &PidEntry) -> Option<PathBuf> {
    let sid = entry.session_id.as_deref().filter(|s| valid_session_id(s))?;
    let slug = cwd_slug(entry.cwd.as_deref().filter(|c| !c.is_empty())?);
    let file = format!("{sid}.jsonl");
    let main = home.join(".claude").join("projects").join(&slug).join(&file);
    if main.is_file() {
        return Some(main);
    }
    let own = entry.config_dir.join("projects").join(&slug).join(&file);
    Some(if own.is_file() { own } else { main })
}
