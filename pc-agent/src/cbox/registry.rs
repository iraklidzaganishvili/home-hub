//! Hook records: where each running Claude session can be reached through its cross-session inbox.
//!
//! The SessionStart hook (`pc-agent.exe hook register` for the user's own chats, `hook SessionStart <chat>`
//! for phone chats) writes one file per session, `<dir>\<session_id>.json`, with the session's pipe,
//! its child messaging token (the one Claude exports to hooks; never held), the mux pane and the Claude
//! pid + creation time. A resume gets a new pipe and token and overwrites the file.
//!
//! Reads return a record only while its Claude process is alive: the pid's creation time must equal
//! the record's `proc_start`. A record without `proc_start` is never returned, so a post can never go
//! to a recycled pid. The dir is `<state_base>\home-hub\sessions` (or `$HOME_HUB_REGISTRY_DIR`), made
//! with a protected DACL (SYSTEM, Administrators, owner) on Windows, mode 0700 elsewhere: the files
//! hold tokens.

use super::pidfile::{ProcTable, valid_session_id};
use serde::{Deserialize, Serialize};
use std::path::{Path, PathBuf};

/// Absolute path that overrides the record dir (tests, dev runs).
pub const DIR_ENV: &str = "HOME_HUB_REGISTRY_DIR";
/// A record is ~1 KB; anything bigger is not one.
const MAX_RECORD: u64 = 64 * 1024;
/// `sweep` leaves files younger than this alone (a resume may be writing the new record right now).
const SWEEP_MIN_AGE: std::time::Duration = std::time::Duration::from_secs(60);

#[derive(Clone, Debug, Default, Serialize, Deserialize, PartialEq)]
pub struct HookRecord {
    pub session_id: String,
    /// The claude.exe process (the hook's first `claude*` ancestor).
    pub pid: u32,
    /// Its creation time (Windows FILETIME). Required for the record to count as live.
    #[serde(default)]
    pub proc_start: Option<u64>,
    /// `WEZTERM_PANE` (mux pane id) when the chat runs in WezTerm.
    #[serde(default)]
    pub pane: Option<u64>,
    /// `CLAUDE_CODE_MESSAGING_SOCKET`: `\\.\pipe\LOCAL\cc-msg-<32 hex>`.
    #[serde(default)]
    pub socket: Option<String>,
    /// `CLAUDE_CODE_MESSAGING_TOKEN` (the child token).
    #[serde(default)]
    pub token: Option<String>,
    #[serde(default)]
    pub cwd: String,
    #[serde(default)]
    pub transcript_path: Option<String>,
    #[serde(default)]
    pub config_dir: Option<String>,
    /// The phone chat id when the chat is one of ours (written by `hook SessionStart <chat>`).
    #[serde(default)]
    pub chat_id: Option<String>,
    /// `startup` | `resume` | …
    #[serde(default)]
    pub source: Option<String>,
    /// Unix seconds when the hook wrote it.
    #[serde(default)]
    pub at: f64,
    /// The WezTerm mux server run the chat's Claude runs under (its `wezterm-mux-server.exe`
    /// ancestor: pid + creation time); None = not in the mux.
    #[serde(default)]
    pub mux_pid: Option<u32>,
    #[serde(default)]
    pub mux_created: Option<u64>,
    /// `TMUX_PANE` (`%N` -> N) when the chat runs in tmux; None when unset or not `%` + digits.
    #[serde(default)]
    pub tmux_pane: Option<u64>,
    /// The tmux server pid: the pid field of `TMUX` (`<socket>,<pid>,<session>`); None when unset or malformed.
    #[serde(default)]
    pub tmux_server: Option<u32>,
}

impl HookRecord {
    /// Socket and token both present: the chat can be posted to.
    pub fn postable(&self) -> Option<(&str, &str)> {
        Some((self.socket.as_deref().filter(|s| !s.is_empty())?, self.token.as_deref().filter(|t| !t.is_empty())?))
    }

    /// The mux run the chat ran in, only when both its pid and creation time were recorded.
    pub fn mux_generation(&self) -> Option<super::wezpane::SockGen> {
        Some(super::wezpane::SockGen { pid: self.mux_pid?, created: Some(self.mux_created?) })
    }

    /// The process this record was written for is still the one running under its pid.
    pub fn alive(&self, procs: &dyn ProcTable) -> bool {
        match self.proc_start {
            Some(want) => self.pid != 0 && procs.created(self.pid) == Some(want),
            None => false,
        }
    }
}

pub struct HookRegistry {
    dir: PathBuf,
}

/// `$HOME_HUB_REGISTRY_DIR` when absolute, else `<state_base>\home-hub\sessions`.
pub fn dir_from(env_dir: Option<std::ffi::OsString>, local: Option<std::ffi::OsString>) -> Option<PathBuf> {
    env_dir
        .map(PathBuf::from)
        .filter(|p| p.is_absolute())
        .or_else(|| local.map(|l| PathBuf::from(l).join("home-hub").join("sessions")))
}

pub fn default_dir() -> Option<PathBuf> {
    dir_from(std::env::var_os(DIR_ENV), state_base())
}

/// The dir that holds `home-hub\{sessions,events,cbox}`: `%LOCALAPPDATA%` on Windows; elsewhere
/// `$XDG_STATE_HOME`, else `$HOME/.local/state`. The hooks run in the user's Claude and the agent's user unit
/// has the same `HOME`, so both sides find the same dirs.
pub fn state_base() -> Option<std::ffi::OsString> {
    #[cfg(windows)]
    return std::env::var_os("LOCALAPPDATA");
    #[cfg(not(windows))]
    return state_base_from(std::env::var_os("XDG_STATE_HOME"), std::env::var_os("HOME"));
}

/// Unix `state_base` from its env: only absolute paths count (the XDG spec says to ignore a relative
/// `XDG_STATE_HOME`; a relative one would land the token files under the hook's cwd).
#[cfg(not(windows))]
pub fn state_base_from(xdg: Option<std::ffi::OsString>, home: Option<std::ffi::OsString>) -> Option<std::ffi::OsString> {
    let abs = |v: Option<std::ffi::OsString>| v.map(PathBuf::from).filter(|p| p.is_absolute());
    abs(xdg).or_else(|| abs(home).map(|h| h.join(".local").join("state"))).map(PathBuf::into_os_string)
}

impl HookRegistry {
    pub fn new(dir: PathBuf) -> Self {
        Self { dir }
    }

    pub fn dir(&self) -> &Path {
        &self.dir
    }

    fn path(&self, sid: &str) -> Option<PathBuf> {
        valid_session_id(sid).then(|| self.dir.join(format!("{sid}.json")))
    }

    /// Atomic replace of `<sid>.json` (temp file in the same dir + rename).
    pub fn write(&self, r: &HookRecord) -> std::io::Result<()> {
        use std::io::Write;
        let path = self.path(&r.session_id).ok_or(std::io::ErrorKind::InvalidInput)?;
        create_private_dir(&self.dir)?;
        let mut tmp = tempfile::NamedTempFile::new_in(&self.dir)?;
        tmp.write_all(&serde_json::to_vec(r)?)?;
        tmp.as_file().sync_all()?;
        tmp.persist(&path).map_err(|e| e.error)?;
        Ok(())
    }

    fn read(path: &Path) -> Option<HookRecord> {
        if std::fs::metadata(path).ok()?.len() > MAX_RECORD {
            return None;
        }
        let r: HookRecord = serde_json::from_slice(&std::fs::read(path).ok()?).ok()?;
        // The file name must be the session it claims to be.
        let stem = path.file_stem()?.to_str()?;
        (stem == r.session_id && valid_session_id(stem)).then_some(r)
    }

    fn all(&self) -> Vec<(PathBuf, HookRecord)> {
        let Ok(rd) = std::fs::read_dir(&self.dir) else { return Vec::new() };
        rd.flatten()
            .map(|e| e.path())
            .filter(|p| p.extension().is_some_and(|x| x == "json"))
            .filter_map(|p| Self::read(&p).map(|r| (p, r)))
            .collect()
    }

    /// The live record of a session (pid alive with the recorded creation time), else None.
    pub fn by_session(&self, sid: &str, procs: &dyn ProcTable) -> Option<HookRecord> {
        Self::read(&self.path(sid)?).filter(|r| r.alive(procs))
    }

    /// A session's record as it is on disk, live or not (resume checks only; never post with it).
    pub fn record(&self, sid: &str) -> Option<HookRecord> {
        Self::read(&self.path(sid)?)
    }

    /// The newest live record for a mux pane.
    pub fn by_pane(&self, pane: u64, procs: &dyn ProcTable) -> Option<HookRecord> {
        self.live(procs)
            .into_iter()
            .filter(|r| r.pane == Some(pane))
            .max_by(|a, b| a.at.total_cmp(&b.at))
    }

    /// Every live record.
    pub fn live(&self, procs: &dyn ProcTable) -> Vec<HookRecord> {
        self.all().into_iter().map(|(_, r)| r).filter(|r| r.alive(procs)).collect()
    }

    /// Delete records of dead processes (older than a minute, so a resume racing us keeps its file).
    pub fn sweep(&self, procs: &dyn ProcTable) {
        self.sweep_older_than(procs, SWEEP_MIN_AGE);
    }

    fn sweep_older_than(&self, procs: &dyn ProcTable, min_age: std::time::Duration) {
        for (path, r) in self.all() {
            let old = std::fs::metadata(&path)
                .and_then(|m| m.modified())
                .ok()
                .and_then(|t| t.elapsed().ok())
                .is_some_and(|age| age >= min_age);
            if old && !r.alive(procs) {
                let _ = std::fs::remove_file(&path);
            }
        }
    }
}

/// Create `dir` (and its parents) if missing; the leaf gets a protected DACL on Windows. An existing
/// dir is left as it is.
#[cfg(windows)]
pub(crate) fn create_private_dir(dir: &Path) -> std::io::Result<()> {
    use windows::Win32::Foundation::{BOOL, HLOCAL, LocalFree};
    use windows::Win32::Security::Authorization::{
        ConvertStringSecurityDescriptorToSecurityDescriptorW, SDDL_REVISION_1,
    };
    use windows::Win32::Security::{PSECURITY_DESCRIPTOR, SECURITY_ATTRIBUTES};
    use windows::Win32::Storage::FileSystem::CreateDirectoryW;
    use windows::core::HSTRING;
    // SYSTEM, Administrators (an elevated hook's files are owned by them) and the owner; inherited.
    const SDDL: &str = "D:P(A;OICI;FA;;;SY)(A;OICI;FA;;;BA)(A;OICI;FA;;;OW)";
    const ERROR_ALREADY_EXISTS: i32 = 183;
    if dir.is_dir() {
        return Ok(());
    }
    if let Some(parent) = dir.parent() {
        std::fs::create_dir_all(parent)?;
    }
    let mut descriptor = PSECURITY_DESCRIPTOR::default();
    // SAFETY: the descriptor is a LocalAlloc block freed below; the attrs live on this frame.
    unsafe {
        ConvertStringSecurityDescriptorToSecurityDescriptorW(&HSTRING::from(SDDL), SDDL_REVISION_1, &mut descriptor, None)
            .map_err(std::io::Error::other)?;
        let attrs = SECURITY_ATTRIBUTES {
            nLength: std::mem::size_of::<SECURITY_ATTRIBUTES>() as u32,
            lpSecurityDescriptor: descriptor.0,
            bInheritHandle: BOOL(0),
        };
        let made = CreateDirectoryW(&HSTRING::from(dir.as_os_str()), Some(&attrs));
        let _ = LocalFree(HLOCAL(descriptor.0));
        match made {
            Ok(()) => Ok(()),
            Err(e) if e.code() == windows::core::HRESULT::from_win32(ERROR_ALREADY_EXISTS as u32) => Ok(()),
            Err(e) => Err(std::io::Error::other(e)),
        }
    }
}

#[cfg(not(windows))]
pub(crate) fn create_private_dir(dir: &Path) -> std::io::Result<()> {
    use std::os::unix::fs::DirBuilderExt;
    if dir.is_dir() {
        return Ok(());
    }
    std::fs::DirBuilder::new().recursive(true).mode(0o700).create(dir)
}

#[cfg(test)]
pub(crate) mod tests {
    use super::*;
    use crate::cbox::pidfile::ProcInfo;
    use std::collections::HashMap;

    /// pid → creation time.
    pub(crate) struct Procs(pub HashMap<u32, u64>);
    impl ProcTable for Procs {
        fn processes(&self) -> Vec<ProcInfo> {
            self.0.keys().map(|&pid| ProcInfo { pid, ppid: 0, name: "claude.exe".into() }).collect()
        }
        fn created(&self, pid: u32) -> Option<u64> {
            self.0.get(&pid).copied()
        }
    }

    pub(crate) fn rec(sid: &str, pid: u32, start: Option<u64>, pane: Option<u64>) -> HookRecord {
        HookRecord {
            session_id: sid.into(),
            pid,
            proc_start: start,
            pane,
            socket: Some(format!(r"\\.\pipe\LOCAL\cc-msg-{}", "a".repeat(32))),
            token: Some("tok".into()),
            cwd: "C:\\w".into(),
            at: 1.0,
            ..Default::default()
        }
    }

    // A post must never go to a recycled pid: a record whose pid is gone, runs a different process
    // (other creation time) or carries no creation time is never returned by any read.
    #[test]
    fn a_dead_or_recycled_pid_record_is_never_returned() {
        let dir = tempfile::tempdir().unwrap();
        let reg = HookRegistry::new(dir.path().join("sessions"));
        reg.write(&rec("live-1", 10, Some(100), Some(7))).unwrap();
        reg.write(&rec("recycled-1", 11, Some(200), Some(8))).unwrap();
        reg.write(&rec("gone-1", 12, Some(300), Some(9))).unwrap();
        reg.write(&rec("nostart-1", 13, None, Some(10))).unwrap();
        let procs = Procs(HashMap::from([(10, 100), (11, 201), (13, 5)]));
        assert_eq!(reg.by_session("live-1", &procs).map(|r| r.pid), Some(10));
        for sid in ["recycled-1", "gone-1", "nostart-1"] {
            assert!(reg.by_session(sid, &procs).is_none(), "{sid}");
        }
        for pane in [8, 9, 10] {
            assert!(reg.by_pane(pane, &procs).is_none(), "pane {pane}");
        }
        assert_eq!(reg.by_pane(7, &procs).map(|r| r.session_id), Some("live-1".into()));
        assert_eq!(reg.live(&procs).len(), 1);
        reg.sweep_older_than(&procs, std::time::Duration::ZERO);
        assert_eq!(std::fs::read_dir(reg.dir()).unwrap().count(), 1, "only the live record is kept");
    }
}
