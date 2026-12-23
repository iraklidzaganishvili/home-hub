//! Claude Code's per-session pid files (`%USERPROFILE%\.claude-2\sessions\<pid>.json` and
//! `.claude\sessions\<pid>.json`): which Claude chats are running on the PC right now.
//!
//! Read side only. Every field is optional (Claude adds and drops fields between versions); a field of
//! the wrong type reads as absent instead of losing the whole file. The `<pid>.<hash>.key` files next
//! to them hold peer tokens and are never opened: only names ending in exactly `.json` are read.
//! Files of dead pids linger, so [`alive`] checks the pid AND its creation time (`procStart`: a
//! Windows FILETIME, or on Linux `/proc/<pid>/stat` field 22, start time in clock ticks since boot)
//! against the live process table ([`ProcTable`], faked in tests).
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
    /// Process creation time: Windows FILETIME (100 ns since 1601); Linux `/proc/<pid>/stat` field 22
    /// (clock ticks since boot). A string in the file.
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
    /// Claude's message socket (`messagingSocketPath`, Linux: `/run/user/<uid>/cc-socks/<pid>.sock`).
    pub messaging_socket: Option<String>,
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
        messaging_socket: s(&v, "messagingSocketPath"),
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
    /// Executable file name, e.g. `claude.exe` (Linux: `comm`, at most 15 bytes, e.g. `claude`).
    pub name: String,
}

/// The live process table (real: Toolhelp snapshot + GetProcessTimes, or `/proc` on Linux; tests: a fake).
pub trait ProcTable {
    /// Every running process (pid, parent pid, exe name). Cheap: no handles opened.
    fn processes(&self) -> Vec<ProcInfo>;
    /// The process's creation time (FILETIME; Linux: stat field 22); None if gone, a zombie, or not queryable.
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

/// The real process table of this machine: Toolhelp on Windows, `/proc` on Linux, empty elsewhere.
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

/// The fields of one `/proc/<pid>/stat` line this module uses.
#[derive(Clone, Debug, PartialEq)]
pub struct Stat {
    pub pid: u32,
    /// `comm`: the text between the FIRST `(` and the LAST `)` (it may hold spaces and `)`).
    pub comm: String,
    /// Field 3, e.g. `R`, `S`, `Z`.
    pub state: char,
    /// Field 4.
    pub ppid: u32,
    /// Field 22: start time in clock ticks since boot (= Claude's `procStart` on Linux).
    pub start: u64,
}

/// Parse a `/proc/<pid>/stat` line. The fields after `comm` are counted from after the LAST `)`:
/// comm is free text (`tmux: server`, or even `a) b`), so splitting the whole line on spaces
/// misreads every field. None = not a stat line.
pub fn parse_stat(line: &str) -> Option<Stat> {
    let open = line.find('(')?;
    let close = line.rfind(')')?;
    if close < open {
        return None;
    }
    let pid = line[..open].trim().parse().ok()?;
    let comm = line[open + 1..close].to_string();
    let rest: Vec<&str> = line[close + 1..].split_ascii_whitespace().collect();
    // rest[0] = field 3 (state), rest[1] = field 4 (ppid), rest[19] = field 22 (starttime).
    let mut st = rest.first()?.chars();
    let state = st.next()?;
    if st.next().is_some() {
        return None;
    }
    Some(Stat { pid, comm, state, ppid: rest.get(1)?.parse().ok()?, start: rest.get(19)?.parse().ok()? })
}

#[cfg(target_os = "linux")]
mod linux {
    use super::{Stat, parse_stat};
    use std::path::Path;

    /// `<proc>/<pid>/stat`, parsed; None if gone, unreadable, malformed, for another pid, or a
    /// zombie / dead task (exited: not a live Claude, whatever its pid file says).
    pub fn stat(proc: &Path, pid: u32) -> Option<Stat> {
        let text = std::fs::read_to_string(proc.join(pid.to_string()).join("stat")).ok()?;
        let s = parse_stat(&text)?;
        (s.pid == pid && !matches!(s.state, 'Z' | 'X' | 'x')).then_some(s)
    }

    /// Every live process under `<proc>` (only the all-digit entries: processes, not threads).
    pub fn processes(proc: &Path) -> Vec<Stat> {
        let Ok(rd) = std::fs::read_dir(proc) else { return Vec::new() };
        let mut out: Vec<Stat> = rd
            .flatten()
            .filter_map(|e| e.file_name().to_str().filter(|n| n.bytes().all(|b| b.is_ascii_digit()))?.parse().ok())
            .filter(|pid| *pid != 0)
            .filter_map(|pid| stat(proc, pid))
            .collect();
        out.sort_by_key(|s| s.pid);
        out
    }
}

#[cfg(target_os = "linux")]
impl ProcTable for SystemProcs {
    fn processes(&self) -> Vec<ProcInfo> {
        linux::processes(Path::new("/proc")).into_iter().map(|s| ProcInfo { pid: s.pid, ppid: s.ppid, name: s.comm }).collect()
    }
    fn created(&self, pid: u32) -> Option<u64> {
        linux::stat(Path::new("/proc"), pid).map(|s| s.start)
    }
}

#[cfg(not(any(windows, target_os = "linux")))]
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

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn stat_fields_are_counted_after_the_last_paren() {
        // Measured on pc-arch: the tmux server's comm has a space.
        let tmux = "385380 (tmux: server) S 1 385380 385380 0 -1 4194624 1 2 3 4 5 6 7 8 20 0 1 0 1238519 9 10";
        let s = parse_stat(tmux).unwrap();
        assert_eq!((s.pid, s.comm.as_str(), s.state, s.ppid, s.start), (385380, "tmux: server", 'S', 1, 1238519));
        // A comm holding `) ` must not end comm early.
        let odd = "42 (a) b) R 7 42 42 0 -1 0 0 0 0 0 0 0 0 0 20 0 1 0 555 1 2";
        let s = parse_stat(odd).unwrap();
        assert_eq!((s.pid, s.comm.as_str(), s.state, s.ppid, s.start), (42, "a) b", 'R', 7, 555));
        // Truncated line: no field 22, so no start (never a guessed one).
        assert_eq!(parse_stat("42 (x) R 7 42"), None);
        assert_eq!(parse_stat("garbage"), None);
    }

    #[test]
    fn messaging_socket_is_read() {
        let e = parse(r#"{"pid":5,"procStart":"1413499","messagingSocketPath":"/run/user/1000/cc-socks/5.sock"}"#, Path::new("f"), Path::new("d")).unwrap();
        assert_eq!(e.messaging_socket.as_deref(), Some("/run/user/1000/cc-socks/5.sock"));
        assert_eq!(e.proc_start, Some(1413499));
    }

    /// A real child: `created()` is its stat field 22 (read independently, by plain field
    /// position, which is safe for comm `sleep`), and `alive()` is false once it has exited, as a
    /// zombie and after it is reaped, and for a pid file whose `procStart` is another start (a
    /// recycled pid). This keeps posts away from a pid that is no longer that Claude.
    #[cfg(target_os = "linux")]
    #[test]
    fn real_child_created_and_alive() {
        let mut child = std::process::Command::new("sleep").arg("30").spawn().unwrap();
        let pid = child.id();
        let raw = std::fs::read_to_string(format!("/proc/{pid}/stat")).unwrap();
        let field22: u64 = raw.split(' ').nth(21).unwrap().parse().unwrap();
        let procs = SystemProcs;
        assert_eq!(procs.created(pid), Some(field22));

        let table = procs.processes();
        let row = table.iter().find(|p| p.pid == pid).expect("child listed");
        assert_eq!((row.ppid, row.name.as_str()), (std::process::id(), "sleep"));
        let entry = PidEntry { pid: Some(pid), proc_start: Some(field22), ..Default::default() };
        assert!(alive(&entry, &by_pid(&table), &procs));
        let recycled = PidEntry { proc_start: Some(field22 + 1), ..entry.clone() };
        assert!(!alive(&recycled, &by_pid(&table), &procs));

        child.kill().unwrap();
        // Not reaped yet: wait for the zombie state, then it must not count as alive.
        let deadline = std::time::Instant::now() + std::time::Duration::from_secs(5);
        while std::fs::read_to_string(format!("/proc/{pid}/stat")).ok().and_then(|t| parse_stat(&t)).is_some_and(|s| s.state != 'Z') {
            assert!(std::time::Instant::now() < deadline, "child never became a zombie");
            std::thread::sleep(std::time::Duration::from_millis(10));
        }
        assert_eq!(procs.created(pid), None);
        assert!(!alive(&entry, &by_pid(&procs.processes()), &procs));
        child.wait().unwrap();
        assert_eq!(procs.created(pid), None);
        assert!(!alive(&entry, &by_pid(&procs.processes()), &procs));
    }
}
