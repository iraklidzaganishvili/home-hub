//! In-process pseudo terminals (ConPTY on Windows through our own `CreateProcessW`, a pty via
//! `portable-pty` elsewhere): the PC-side stand-in for the
//! the reference app's tmux server. Each `PtyProc` owns one child (on Windows inside its own kill-on-close Job
//! Object, so the whole tree dies with it), a `vt100` screen model (late attachers get a full
//! repaint), a broadcast of raw output for viewers, and answers the terminal's startup queries (DA1,
//! DSR) itself: claude.exe (and ConPTY with INHERIT_CURSOR) stall until they get answers.
//!
//! Threads per process: a reader that only ever drains output (it never waits on input, so ConPTY can
//! always flush and `ClosePseudoConsole` can finish), a writer that owns the input pipe and runs one
//! bounded queue of jobs in order (a paste and its Enter are one job, never split by other input),
//! and a waiter. The pseudo console is closed on its own thread, never under a shared lock.

use axum::body::Bytes;
#[cfg(unix)]
use portable_pty::{ChildKiller, CommandBuilder, MasterPty, PtySize, native_pty_system};
use std::collections::{HashMap, HashSet, VecDeque};
use std::io::{Read, Write};
use std::path::PathBuf;
use std::sync::atomic::{AtomicBool, AtomicU64, AtomicU8, AtomicUsize, Ordering};
use std::sync::mpsc::{self, Receiver, RecvTimeoutError, SyncSender, TrySendError};
use std::sync::{Arc, Mutex, MutexGuard, Weak};
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};
use tokio::sync::{broadcast, watch};

pub const DEFAULT_COLS: u16 = 120;
pub const DEFAULT_ROWS: u16 = 40;
pub const KILL_WAIT: Duration = Duration::from_secs(3);
/// How long a caller waits for its input job to be written before giving up on it.
pub const WRITE_TIMEOUT: Duration = Duration::from_secs(10);
/// Pending input jobs per terminal; a full queue refuses new input instead of blocking.
pub const INPUT_QUEUE: usize = 64;
/// A viewer's reply to a query the broker answered must arrive within this long to be dropped.
pub const EXPECT_TTL: Duration = Duration::from_secs(3);
/// After a resize, how long to wait for Claude's redraw before the screen counts as current
/// anyway (a resize to the size Claude already drew at produces no output).
pub const FRAME_WAIT: f64 = 3.0;
/// After a resize, output must arrive and this long pass (the redraw is several chunks).
pub const FRAME_SETTLE: f64 = 0.15;
/// At most one redraw nudge (see [`PtyProc::nudge_redraw`]) per terminal this often.
pub const NUDGE_EVERY: f64 = 10.0;
/// A redraw nudge waits this long at most for Claude's redraw at the wider size before going back.
const NUDGE_STEP: Duration = Duration::from_secs(1);

/// What [`PtyProc::redraw_now`] did.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Redraw {
    /// The nudge is out.
    Started,
    /// A resize or another nudge is running: try again once it is over.
    Busy,
    /// Never will (the program exited, the console is as wide as it gets, no thread).
    Skipped,
}

/// Clears the in-flight flag when the nudge thread ends, however it ends.
struct NudgeDone(Arc<AtomicBool>);

impl Drop for NudgeDone {
    fn drop(&mut self) {
        self.0.store(false, Ordering::SeqCst);
    }
}
const SCROLLBACK: usize = 0;
const CHANNEL: usize = 1024;
const READ_CHUNK: usize = 16 * 1024;

pub fn now() -> f64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_secs_f64())
        .unwrap_or_default()
}

fn lock<T>(mutex: &Mutex<T>) -> MutexGuard<'_, T> {
    mutex.lock().unwrap_or_else(|poison| poison.into_inner())
}

// ------------------------------------------------------------------ pure helpers

/// A terminal query seen in the child's output.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Query {
    Da1,
    Dsr,
}

/// Queries in the order they appeared, each with the byte offset just past it in the scanned chunk.
/// ConPTY asks DSR then DA1 at startup and the answers must come back in that order (K0's working
/// probe did; reversed answers left a stray key in claude), and a DSR is answered with the cursor as
/// it was at that byte, not after the rest of the chunk.
pub type Queries = Vec<(Query, usize)>;

/// Finds `ESC [ c` / `ESC [ 0 c` (DA1) and `ESC [ 6 n` (DSR) across chunk boundaries.
#[derive(Default)]
pub struct Responder {
    carry: Vec<u8>,
}

impl Responder {
    pub fn scan(&mut self, chunk: &[u8]) -> Queries {
        let carried = self.carry.len();
        let mut data = std::mem::take(&mut self.carry);
        data.extend_from_slice(chunk);
        let mut found = Queries::new();
        let mut i = 0;
        while i < data.len() {
            if data[i] != 0x1b {
                i += 1;
                continue;
            }
            let rest = &data[i..];
            if rest.len() < 4 && (b"\x1b[0c".starts_with(rest) || b"\x1b[6n".starts_with(rest)) {
                self.carry = rest.to_vec(); // maybe the start of a query: wait for more
                break;
            }
            let (query, len) = if rest.starts_with(b"\x1b[c") {
                (Some(Query::Da1), 3)
            } else if rest.starts_with(b"\x1b[0c") {
                (Some(Query::Da1), 4)
            } else if rest.starts_with(b"\x1b[6n") {
                (Some(Query::Dsr), 4)
            } else {
                (None, 1)
            };
            i += len;
            if let Some(query) = query {
                // A query always ends inside the new chunk (an incomplete prefix is all a carry holds).
                found.push((query, i.saturating_sub(carried).min(chunk.len())));
            }
        }
        found
    }
}

pub const DA1_REPLY: &[u8] = b"\x1b[?1;2c";

pub fn dsr_reply(row: u16, col: u16) -> Vec<u8> {
    format!("\x1b[{};{}R", row + 1, col + 1).into_bytes()
}

/// Per-viewer input filter: drops the viewer's own replies to the queries the broker already
/// answered (the program would otherwise get every answer twice), and nothing else. A CPR-shaped
/// sequence or a DA reply passes through unless a matching query was sent to this viewer in the
/// last [`EXPECT_TTL`]; replies to queries the broker never answers (kitty keyboard, XTVERSION, ...)
/// always pass. `ESC[1;nR` with n in 2..=16 is also a modified F3 key: it only consumes a DSR
/// expectation when it is byte for byte the reply the broker sent. While a reply is expected, a
/// frame ending in a bare ESC or a CSI parameter prefix is held for the next frame; the holder
/// flushes it after [`CARRY_FLUSH`] if no frame follows (a real Escape key press).
#[derive(Default)]
pub struct ReplyFilter {
    expect: VecDeque<(Query, Instant, Vec<u8>)>,
    carry: Vec<u8>,
    /// Bumped on every `filter` call: a flush timer only flushes the carry it was armed for.
    frame: u64,
}

/// How long a held trailing ESC / CSI prefix waits for the next input frame.
pub const CARRY_FLUSH: Duration = Duration::from_millis(50);

/// `ESC [ 1 ; n R` with n in 2..=16: what a modified F3 key sends.
fn f3_shaped(seq: &[u8]) -> bool {
    let Some(mods) = seq.strip_prefix(b"\x1b[1;").and_then(|s| s.strip_suffix(b"R")) else { return false };
    std::str::from_utf8(mods).ok().and_then(|m| m.parse::<u8>().ok()).is_some_and(|n| (2..=16).contains(&n))
}

impl ReplyFilter {
    /// The broker answered `query` with `reply` while this viewer was attached.
    pub fn expect(&mut self, query: Query, reply: Vec<u8>) {
        self.expect.push_back((query, Instant::now(), reply));
        while self.expect.len() > 64 {
            self.expect.pop_front();
        }
    }

    fn take(&mut self, query: Query, seq: &[u8]) -> bool {
        let exact = query == Query::Dsr && f3_shaped(seq);
        match self.expect.iter().position(|(q, _, r)| *q == query && (!exact || r.as_slice() == seq)) {
            Some(at) => {
                self.expect.remove(at);
                true
            }
            None => false,
        }
    }

    pub fn filter(&mut self, input: &[u8]) -> Vec<u8> {
        self.frame = self.frame.wrapping_add(1);
        self.expect.retain(|(_, at, _)| at.elapsed() < EXPECT_TTL);
        let mut data = std::mem::take(&mut self.carry);
        data.extend_from_slice(input);
        let mut out = Vec::with_capacity(data.len());
        let mut i = 0;
        while i < data.len() {
            if data[i] == 0x1b && i + 1 == data.len() && !self.expect.is_empty() {
                self.carry = vec![0x1b]; // maybe the start of a split reply: wait for the next frame
                break;
            }
            if data[i] == 0x1b && data.get(i + 1) == Some(&b'[') {
                let mut j = i + 2;
                let private = matches!(data.get(j), Some(b'?' | b'>'));
                let question = data.get(j) == Some(&b'?');
                if private {
                    j += 1;
                }
                let digits = j;
                while j < data.len() && (data[j].is_ascii_digit() || data[j] == b';') {
                    j += 1;
                }
                if j == data.len() {
                    if !self.expect.is_empty() {
                        self.carry = data[i..].to_vec(); // maybe a split reply: wait for the rest
                        break;
                    }
                } else {
                    let has_semicolon = data[digits..j].contains(&b';');
                    let seq = &data[i..=j];
                    let dropped = match data[j] {
                        b'R' if !private && has_semicolon => self.take(Query::Dsr, seq),
                        b'c' if question => self.take(Query::Da1, seq),
                        _ => false,
                    };
                    if dropped {
                        i = j + 1;
                        continue;
                    }
                }
            }
            out.push(data[i]);
            i += 1;
        }
        out
    }

    /// Bytes held back from the last frame (a trailing ESC or CSI prefix).
    pub fn pending(&self) -> bool {
        !self.carry.is_empty()
    }

    /// Release the held bytes as input (no next frame came).
    pub fn flush(&mut self) -> Vec<u8> {
        std::mem::take(&mut self.carry)
    }
}

/// tmux-style key names (the Claude box `/keys` allowlist) → bytes.
pub fn key_bytes(key: &str) -> Option<&'static [u8]> {
    Some(match key {
        "Enter" => b"\r",
        "Escape" => b"\x1b",
        "Tab" => b"\t",
        "BTab" => b"\x1b[Z",
        "Up" => b"\x1b[A",
        "Down" => b"\x1b[B",
        "Right" => b"\x1b[C",
        "Left" => b"\x1b[D",
        "C-c" => b"\x03",
        "y" => b"y",
        "n" => b"n",
        "1" => b"1",
        "2" => b"2",
        "3" => b"3",
        "4" => b"4",
        "5" => b"5",
        "6" => b"6",
        "7" => b"7",
        "8" => b"8",
        "9" => b"9",
        _ => return None,
    })
}

/// Bracketed paste of `text`; the paste end marker can't be smuggled inside. Newlines go in as LF
/// (Claude's Ctrl+J newline), never CR: under ConPTY a CR inside the paste markers still acts as
/// Enter, so "a\nb" became two submitted turns (F3, seen on pc with Claude Code 2.1.330; LF
/// stays one multi-line draft there, bracketed or not).
pub fn paste_bytes(text: &str) -> Vec<u8> {
    let clean = text
        .replace("\x1b[201~", "")
        .replace("\r\n", "\n")
        .replace('\r', "\n");
    let mut out = b"\x1b[200~".to_vec();
    out.extend_from_slice(clean.as_bytes());
    out.extend_from_slice(b"\x1b[201~");
    out
}

// ------------------------------------------------------------------ process trees

/// Windows: a Job Object with KILL_ON_JOB_CLOSE the child is assigned to while it is still
/// suspended, so everything it ever starts is inside, and so is the console host (conhost.exe)
/// that `CreatePseudoConsole` starts outside our `CreateProcessW` (see `win::adopt_hosts`). The
/// job handle lives only in pc-agent: when pc-agent dies (also a crash or `taskkill /F`) the job
/// closes and Windows kills the tree and its console host. Unix: the child is a
/// session/process-group leader (portable-pty calls setsid), so the group is the tree.
struct Tree {
    #[cfg(windows)]
    job: std::os::windows::io::OwnedHandle,
    #[cfg(unix)]
    pgid: Option<u32>,
    /// Mux backend: the pane (kill = kill-pane; empty = the Claude we launched is gone). Its job
    /// / group above stays empty: the process lives in the user's mux, under `run-claude`'s own Job.
    pane: Option<Arc<dyn PaneIo>>,
}

impl Tree {
    /// The tree of a mux pane.
    fn of_pane(pane: Arc<dyn PaneIo>) -> Result<Self, String> {
        #[cfg(windows)]
        {
            let mut t = Self::job()?;
            t.pane = Some(pane);
            Ok(t)
        }
        #[cfg(unix)]
        {
            Ok(Self { pgid: None, pane: Some(pane) })
        }
    }

    #[cfg(windows)]
    fn job() -> Result<Self, String> {
        use std::os::windows::io::{FromRawHandle, OwnedHandle};
        use windows::Win32::System::JobObjects::*;
        use windows::core::PCWSTR;
        let mut limits = JOBOBJECT_EXTENDED_LIMIT_INFORMATION::default();
        limits.BasicLimitInformation.LimitFlags = JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE;
        // SAFETY: plain Win32 calls on a handle we own.
        unsafe {
            let job = CreateJobObjectW(None, PCWSTR::null()).map_err(|e| format!("job: {e}"))?;
            let owned = OwnedHandle::from_raw_handle(job.0);
            SetInformationJobObject(
                job,
                JobObjectExtendedLimitInformation,
                (&raw const limits).cast(),
                std::mem::size_of_val(&limits) as u32,
            )
            .map_err(|e| format!("job limits: {e}"))?;
            Ok(Self { job: owned, pane: None })
        }
    }

    #[cfg(windows)]
    fn handle(&self) -> windows::Win32::Foundation::HANDLE {
        use std::os::windows::io::AsRawHandle;
        windows::Win32::Foundation::HANDLE(self.job.as_raw_handle())
    }

    /// Send the kill to every process in the tree (the root included).
    fn signal(&self) {
        if let Some(pane) = &self.pane {
            if pane.alive() {
                let _ = pane.kill();
            }
            return;
        }
        #[cfg(windows)]
        // SAFETY: plain Win32 call on a handle we own.
        unsafe {
            let _ = windows::Win32::System::JobObjects::TerminateJobObject(self.handle(), 1);
        }
        #[cfg(unix)]
        if let Some(pgid) = self.pgid.filter(|p| *p > 1) {
            // SAFETY: plain syscall; a negative pid addresses the process group led by the child.
            unsafe {
                libc::kill(-(pgid as i32), libc::SIGKILL);
            }
        }
    }

    /// True when no process of the tree is left. Fails closed: an error means "not confirmed".
    fn empty(&self) -> bool {
        if let Some(pane) = &self.pane {
            return !pane.alive();
        }
        #[cfg(windows)]
        {
            use windows::Win32::System::JobObjects::*;
            let mut info = JOBOBJECT_BASIC_ACCOUNTING_INFORMATION::default();
            // SAFETY: the buffer is the struct the info class names, sized accordingly.
            let ok = unsafe {
                QueryInformationJobObject(
                    self.handle(),
                    JobObjectBasicAccountingInformation,
                    (&raw mut info).cast(),
                    std::mem::size_of_val(&info) as u32,
                    None,
                )
            };
            ok.is_ok() && info.ActiveProcesses == 0
        }
        #[cfg(unix)]
        {
            let Some(pgid) = self.pgid.filter(|p| *p > 1) else { return true };
            // SAFETY: signal 0 only checks for existence.
            let r = unsafe { libc::kill(-(pgid as i32), 0) };
            r == -1 && std::io::Error::last_os_error().raw_os_error() == Some(libc::ESRCH)
        }
    }

    /// Kill the tree and wait up to `wait` until it is confirmed empty.
    fn kill(&self, wait: Duration) -> bool {
        let deadline = Instant::now() + wait;
        loop {
            self.signal();
            if self.empty() {
                return true;
            }
            if Instant::now() >= deadline {
                return false;
            }
            std::thread::sleep(Duration::from_millis(50));
        }
    }
}

// ------------------------------------------------------------------ platform launch

/// The pseudo console side we keep: resizing. Dropping it closes the console (which can block
/// until its output is drained, so it is only ever dropped on its own thread, see [`Closer`]).
trait Console: Send + Sync {
    fn resize(&self, cols: u16, rows: u16) -> Result<(), String>;
}

trait Killer: Send + Sync {
    fn kill(&self);
}

/// A started child and its pipes.
struct Launched {
    pid: Option<u32>,
    reader: Box<dyn Read + Send>,
    writer: Box<dyn Write + Send>,
    console: Box<dyn Console>,
    killer: Box<dyn Killer>,
    wait: Box<dyn FnOnce() -> Option<u32> + Send>,
    tree: Tree,
    /// Windows: the console host process(es) put in `tree` (normally exactly one).
    hosts: Vec<u32>,
}

/// Owns the console; its drop moves the close to a thread of its own, which sets `closed` once
/// the close has returned.
struct Closer(Option<Box<dyn Console>>, Arc<AtomicBool>);

impl Drop for Closer {
    fn drop(&mut self) {
        close_console(self.0.take(), Some(self.1.clone()));
    }
}

/// Close a pseudo console on its own thread: `ClosePseudoConsole` can block until the output pipe is
/// drained (or, on Windows 10, until its console host exits), and nobody may wait on it while
/// holding a lock. The reader keeps draining until EOF meanwhile, which only comes after the
/// console host is gone, so the close can always finish; a host that still does not exit is
/// killed with the tree (it is in the session's Job Object), which ends the close too.
fn close_console(console: Option<Box<dyn Console>>, closed: Option<Arc<AtomicBool>>) {
    let Some(console) = console else { return };
    let slot = Arc::new(Mutex::new(Some(console)));
    let moved = slot.clone();
    let flag = closed.clone();
    let close = move || {
        drop(lock(&moved).take());
        if let Some(flag) = flag {
            flag.store(true, Ordering::SeqCst);
        }
    };
    if std::thread::Builder::new().name("pty-close".into()).spawn(close).is_err() {
        drop(lock(&slot).take());
        if let Some(flag) = closed {
            flag.store(true, Ordering::SeqCst);
        }
    }
}

/// Undo a launch that could not be completed, off the caller's thread: drain the output (so the
/// console can close), kill the tree and the root, reap it, close the console.
fn abandon(
    reader: Option<Box<dyn Read + Send>>,
    console: Box<dyn Console>,
    killer: Box<dyn Killer>,
    wait: Option<Box<dyn FnOnce() -> Option<u32> + Send>>,
    tree: Tree,
) {
    if let Some(mut reader) = reader {
        let _ = std::thread::Builder::new().name("pty-discard".into()).spawn(move || {
            let mut buf = vec![0u8; READ_CHUNK];
            while matches!(reader.read(&mut buf), Ok(n) if n > 0) {}
        });
    }
    let cleanup = move || {
        tree.signal();
        killer.kill();
        if let Some(wait) = wait {
            let _ = wait();
        }
        tree.kill(KILL_WAIT);
        close_console(Some(console), None);
    };
    let slot = Arc::new(Mutex::new(Some(cleanup)));
    let moved = slot.clone();
    let spawned = std::thread::Builder::new().name("pty-abandon".into()).spawn(move || {
        if let Some(f) = lock(&moved).take() {
            f();
        }
    });
    if spawned.is_err() {
        // No thread to spare: clean up here.
        if let Some(f) = lock(&slot).take() {
            f();
        }
    }
}

#[cfg(unix)]
struct UnixConsole(Mutex<Box<dyn MasterPty + Send>>);

#[cfg(unix)]
impl Console for UnixConsole {
    fn resize(&self, cols: u16, rows: u16) -> Result<(), String> {
        lock(&self.0).resize(PtySize { rows, cols, pixel_width: 0, pixel_height: 0 }).map_err(|e| format!("resize: {e}"))
    }
}

#[cfg(unix)]
struct UnixKiller(Mutex<Box<dyn ChildKiller + Send + Sync>>);

#[cfg(unix)]
impl Killer for UnixKiller {
    fn kill(&self) {
        let _ = lock(&self.0).kill();
    }
}

#[cfg(unix)]
fn launch(spec: &Spawn) -> Result<Launched, String> {
    let (program, args) = spec.argv.split_first().ok_or("empty argv")?;
    let size = PtySize { rows: spec.rows, cols: spec.cols, pixel_width: 0, pixel_height: 0 };
    let pair = native_pty_system().openpty(size).map_err(|e| format!("openpty: {e}"))?;
    let mut cmd = CommandBuilder::new(program);
    cmd.args(args);
    cmd.cwd(&spec.cwd);
    for key in &spec.env_remove {
        cmd.env_remove(key);
    }
    for (key, value) in &spec.env {
        cmd.env(key, value);
    }
    let mut child = pair.slave.spawn_command(cmd).map_err(|e| format!("spawn: {e}"))?;
    drop(pair.slave);
    let pid = child.process_id();
    let tree = Tree { pgid: pid, pane: None };
    let killer: Box<dyn Killer> = Box::new(UnixKiller(Mutex::new(child.clone_killer())));
    let reader = pair.master.try_clone_reader().map_err(|e| format!("reader: {e}"));
    let writer = pair.master.take_writer().map_err(|e| format!("writer: {e}"));
    let console: Box<dyn Console> = Box::new(UnixConsole(Mutex::new(pair.master)));
    let wait: Box<dyn FnOnce() -> Option<u32> + Send> = Box::new(move || child.wait().ok().map(|s| s.exit_code()));
    match (reader, writer) {
        (Ok(reader), Ok(writer)) => Ok(Launched { pid, reader, writer, console, killer, wait, tree, hosts: Vec::new() }),
        (reader, writer) => {
            let e = writer.err().or(reader.as_ref().err().cloned()).unwrap_or_default();
            abandon(reader.ok(), console, killer, Some(wait), tree);
            Err(e)
        }
    }
}

#[cfg(windows)]
use win::launch;

// ------------------------------------------------------------------ mux pane backend

/// One pane pc-agent launched in the user's WezTerm mux ([`super::mux::MuxPane`]; tests fake it). Every
/// call is bound to that pane of that mux run and refuses otherwise.
pub trait PaneIo: Send + Sync {
    /// The visible screen, `get-text --escapes` (lines with their SGR codes).
    fn read(&self) -> Result<String, String>;
    /// Raw bytes in (`send-text --no-paste`).
    fn send(&self, bytes: &[u8]) -> Result<(), String>;
    /// `kill-pane` (run-claude's Job takes Claude's tree down with it).
    fn kill(&self) -> Result<(), String>;
    /// The Claude we launched still runs (same pid, same start time).
    fn alive(&self) -> bool;
    /// The pane's size (cols, rows) as the mux lists it.
    fn size(&self) -> Option<(u16, u16)>;
    fn pane(&self) -> u64;
    /// Claude's pid.
    fn pid(&self) -> u32;
}

/// Screen polls while the screen changed in the last [`POLL_BUSY_FOR`]; otherwise [`POLL_IDLE`].
const POLL_BUSY: Duration = Duration::from_millis(200);
const POLL_IDLE: Duration = Duration::from_millis(700);
const POLL_BUSY_FOR: Duration = Duration::from_secs(5);

/// The reader of a mux pane: polls the screen and yields a full repaint whenever it changed.
struct PaneReader {
    io: Arc<dyn PaneIo>,
    exited: Arc<AtomicBool>,
    last: Option<String>,
    changed: Instant,
    out: Vec<u8>,
    at: usize,
    cols: u16,
    rows: u16,
}

impl Read for PaneReader {
    fn read(&mut self, buf: &mut [u8]) -> std::io::Result<usize> {
        while self.at >= self.out.len() {
            if self.exited.load(Ordering::SeqCst) {
                return Ok(0);
            }
            match self.io.read() {
                Ok(text) if self.last.as_deref() != Some(text.as_str()) => {
                    self.out = pane_frame(&text, self.cols, self.rows);
                    self.at = 0;
                    self.last = Some(text);
                    self.changed = Instant::now();
                }
                _ => std::thread::sleep(if self.changed.elapsed() < POLL_BUSY_FOR { POLL_BUSY } else { POLL_IDLE }),
            }
        }
        let n = buf.len().min(self.out.len() - self.at);
        buf[..n].copy_from_slice(&self.out[self.at..self.at + n]);
        self.at += n;
        Ok(n)
    }
}

/// A repaint of `text` (get-text lines) for a `cols` x `rows` model: every row placed by cursor
/// position and cut at the width (a wider pane never wraps or scrolls the model).
fn pane_frame(text: &str, cols: u16, rows: u16) -> Vec<u8> {
    let lines: Vec<&str> = text.split('\n').map(|l| l.trim_end_matches('\r')).collect();
    let skip = lines.len().saturating_sub(rows as usize);
    let mut out = b"\x1b[0m\x1b[H\x1b[2J".to_vec();
    for (i, line) in lines[skip..].iter().enumerate() {
        out.extend_from_slice(format!("\x1b[{};1H", i + 1).as_bytes());
        out.extend_from_slice(cut_to_width(line, cols as usize).as_bytes());
        out.extend_from_slice(b"\x1b[0m");
    }
    out
}

/// `line` with at most `cols` visible cells (escape sequences kept, wide chars count two).
fn cut_to_width(line: &str, cols: usize) -> String {
    let mut out = String::with_capacity(line.len());
    let mut width = 0;
    let mut it = line.chars().peekable();
    while let Some(c) = it.next() {
        if c == '\x1b' {
            out.push(c);
            match it.peek().copied() {
                Some('[') => {
                    out.push(it.next().unwrap_or('['));
                    while let Some(c) = it.next() {
                        out.push(c);
                        if ('\x40'..='\x7e').contains(&c) {
                            break;
                        }
                    }
                }
                Some(']') => {
                    while let Some(c) = it.next() {
                        out.push(c);
                        if c == '\x07' || (c == '\\' && out.ends_with("\x1b\\")) {
                            break;
                        }
                    }
                }
                Some(c) => {
                    out.push(c);
                    it.next();
                }
                None => {}
            }
            continue;
        }
        if c < ' ' {
            continue;
        }
        let w = if wide(c) { 2 } else { 1 };
        if width + w > cols {
            break;
        }
        width += w;
        out.push(c);
    }
    out
}

/// East Asian wide / emoji (rough: what Claude's UI and the user's chats show).
fn wide(c: char) -> bool {
    matches!(c as u32, 0x1100..=0x115F | 0x2E80..=0xA4CF | 0xAC00..=0xD7A3 | 0xF900..=0xFAFF | 0xFE30..=0xFE4F | 0xFF00..=0xFF60 | 0xFFE0..=0xFFE6 | 0x1F300..=0x1F64F | 0x1F900..=0x1F9FF | 0x20000..=0x3FFFD)
}

struct PaneWriter(Arc<dyn PaneIo>);

impl Write for PaneWriter {
    fn write(&mut self, buf: &[u8]) -> std::io::Result<usize> {
        self.0.send(buf).map_err(std::io::Error::other)?;
        Ok(buf.len())
    }
    fn flush(&mut self) -> std::io::Result<()> {
        Ok(())
    }
}

/// WezTerm owns a pane's size: resizes from the phone do nothing.
struct NoConsole;

impl Console for NoConsole {
    fn resize(&self, _cols: u16, _rows: u16) -> Result<(), String> {
        Ok(())
    }
}

struct PaneKiller(Arc<dyn PaneIo>);

impl Killer for PaneKiller {
    fn kill(&self) {
        if self.0.alive() {
            let _ = self.0.kill();
        }
    }
}

/// How often the waiter of a mux pane checks that Claude still runs.
const PANE_WAIT_POLL: Duration = Duration::from_millis(300);

fn launch_pane(io: Arc<dyn PaneIo>, cols: u16, rows: u16) -> Result<Launched, String> {
    let exited = Arc::new(AtomicBool::new(false));
    let reader = PaneReader { io: io.clone(), exited: exited.clone(), last: None, changed: Instant::now(), out: Vec::new(), at: 0, cols, rows };
    let waiting = io.clone();
    let wait: Box<dyn FnOnce() -> Option<u32> + Send> = Box::new(move || {
        while waiting.alive() {
            std::thread::sleep(PANE_WAIT_POLL);
        }
        exited.store(true, Ordering::SeqCst);
        None
    });
    Ok(Launched {
        pid: Some(io.pid()),
        reader: Box::new(reader),
        writer: Box::new(PaneWriter(io.clone())),
        console: Box::new(NoConsole),
        killer: Box::new(PaneKiller(io.clone())),
        wait,
        tree: Tree::of_pane(io)?,
        hosts: Vec::new(),
    })
}

/// ConPTY through our own `CreateProcessW`: the child starts suspended with the pseudo console
/// attribute, is put in its Job Object, and only then resumed, so it can't start anything outside
/// the job first. The console host `CreatePseudoConsole` starts (our child, not the program's) is
/// found right after and put in the same job.
#[cfg(windows)]
mod win {
    use super::{Console, Killer, Launched, Spawn, Tree, abandon, lock};
    use std::collections::{BTreeMap, HashSet};
    use std::ffi::{OsStr, OsString};
    use std::os::windows::ffi::OsStrExt;
    use std::os::windows::io::{AsRawHandle, FromRawHandle, OwnedHandle};
    use std::path::Path;
    use std::sync::{Arc, Mutex, OnceLock};
    use windows::Win32::Foundation::{BOOL, FILETIME, HANDLE, INVALID_HANDLE_VALUE};
    use windows::Win32::System::Console::{COORD, ClosePseudoConsole, CreatePseudoConsole, HPCON, ResizePseudoConsole};
    use windows::Win32::System::Diagnostics::ToolHelp::{
        CreateToolhelp32Snapshot, PROCESSENTRY32W, Process32FirstW, Process32NextW, TH32CS_SNAPPROCESS,
    };
    use windows::Win32::System::JobObjects::*;
    use windows::Win32::System::Pipes::CreatePipe;
    use windows::Win32::System::SystemInformation::GetSystemTimeAsFileTime;
    use windows::Win32::System::Threading::*;
    use windows::core::{PCWSTR, PWSTR};

    /// Pseudo consoles are created one at a time, so a console host that turns up as our child
    /// across one `CreatePseudoConsole` call is that console's.
    static CONPTY: Mutex<()> = Mutex::new(());
    /// The console host images ConPTY starts (inbox conhost; OpenConsole when redistributed).
    const HOSTS: [&str; 2] = ["conhost.exe", "openconsole.exe"];
    /// Process creation times are coarse (a clock tick): a host may read as started this much
    /// before we asked for it.
    const TICK_SLACK: u64 = 10_000_000; // 1 s in FILETIME units

    #[cfg(test)]
    pub(super) static NO_AGENT_JOB: std::sync::atomic::AtomicBool = std::sync::atomic::AtomicBool::new(false);

    /// Backstop for whatever `adopt_hosts` could not identify: pc-agent itself goes (once, nested in
    /// any job it already runs in, e.g. Task Scheduler's) into a kill-on-close job whose only
    /// handle is leaked on purpose, so it closes exactly when pc-agent ends, however it ends, and
    /// Windows then kills everything pc-agent started after this point that is still running.
    /// Breakaway stays allowed, so a program that asks to outlive us still can.
    pub(super) fn contain_agent() -> bool {
        static CONTAINED: OnceLock<bool> = OnceLock::new();
        *CONTAINED.get_or_init(|| {
            #[cfg(test)]
            if NO_AGENT_JOB.load(std::sync::atomic::Ordering::SeqCst) {
                return false;
            }
            let mut limits = JOBOBJECT_EXTENDED_LIMIT_INFORMATION::default();
            limits.BasicLimitInformation.LimitFlags = JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE | JOB_OBJECT_LIMIT_BREAKAWAY_OK;
            // SAFETY: plain Win32 calls; the job handle is ours and is deliberately never closed.
            unsafe {
                let Ok(job) = CreateJobObjectW(None, PCWSTR::null()) else { return false };
                let set = SetInformationJobObject(
                    job,
                    JobObjectExtendedLimitInformation,
                    (&raw const limits).cast(),
                    std::mem::size_of_val(&limits) as u32,
                );
                if set.is_err() || AssignProcessToJobObject(job, GetCurrentProcess()).is_err() {
                    let _ = windows::Win32::Foundation::CloseHandle(job);
                    return false;
                }
                true
            }
        })
    }

    fn filetime(ft: FILETIME) -> u64 {
        (u64::from(ft.dwHighDateTime) << 32) | u64::from(ft.dwLowDateTime)
    }

    /// PIDs of the console hosts that are our direct children right now.
    fn console_hosts() -> Result<HashSet<u32>, String> {
        // SAFETY: plain Win32 calls; the snapshot handle is owned right away, the entry is sized.
        unsafe {
            let me = GetCurrentProcessId();
            let snap = CreateToolhelp32Snapshot(TH32CS_SNAPPROCESS, 0).map_err(|e| format!("snapshot: {e}"))?;
            let snap = OwnedHandle::from_raw_handle(snap.0);
            let snap = HANDLE(snap.as_raw_handle());
            let mut entry = PROCESSENTRY32W { dwSize: std::mem::size_of::<PROCESSENTRY32W>() as u32, ..Default::default() };
            let mut found = HashSet::new();
            let mut more = Process32FirstW(snap, &mut entry).is_ok();
            while more {
                if entry.th32ParentProcessID == me {
                    let len = entry.szExeFile.iter().position(|c| *c == 0).unwrap_or(entry.szExeFile.len());
                    let name = String::from_utf16_lossy(&entry.szExeFile[..len]);
                    if HOSTS.iter().any(|h| name.eq_ignore_ascii_case(h)) {
                        found.insert(entry.th32ProcessID);
                    }
                }
                more = Process32NextW(snap, &mut entry).is_ok();
            }
            Ok(found)
        }
    }

    /// Put the console host(s) that became our children since `before` (and started no earlier
    /// than `since`, which also rules out a PID reused between the snapshot and the open) into
    /// `tree`. Returns their PIDs; empty if none could be found or assigned.
    fn adopt_hosts(tree: &Tree, before: &HashSet<u32>, since: u64) -> Vec<u32> {
        let Ok(after) = console_hosts() else { return Vec::new() };
        let mut adopted = Vec::new();
        for &pid in after.difference(before) {
            // SAFETY: plain Win32 calls; the process handle is owned right away.
            unsafe {
                let access = PROCESS_SET_QUOTA | PROCESS_TERMINATE | PROCESS_QUERY_LIMITED_INFORMATION;
                let Ok(h) = OpenProcess(access, BOOL(0), pid) else { continue };
                let h = OwnedHandle::from_raw_handle(h.0);
                let h = HANDLE(h.as_raw_handle());
                let (mut created, mut exited, mut kernel, mut user) = Default::default();
                if GetProcessTimes(h, &mut created, &mut exited, &mut kernel, &mut user).is_err()
                    || filetime(created) + TICK_SLACK < since
                {
                    continue;
                }
                if AssignProcessToJobObject(tree.handle(), h).is_ok() {
                    adopted.push(pid);
                }
            }
        }
        adopted
    }

    /// PSEUDOCONSOLE_INHERIT_CURSOR | RESIZE_QUIRK | WIN32_INPUT_MODE, as portable-pty uses.
    const CONPTY_FLAGS: u32 = 0x1 | 0x2 | 0x4;

    struct Hpc(HPCON);
    // SAFETY: an HPCON is a kernel object handle, usable from any thread.
    unsafe impl Send for Hpc {}
    unsafe impl Sync for Hpc {}

    impl Console for Hpc {
        fn resize(&self, cols: u16, rows: u16) -> Result<(), String> {
            // SAFETY: the console is open until this value is dropped.
            unsafe { ResizePseudoConsole(self.0, COORD { X: cols as i16, Y: rows as i16 }) }.map_err(|e| format!("resize: {e}"))
        }
    }

    impl Drop for Hpc {
        fn drop(&mut self) {
            // SAFETY: closed exactly once, here.
            unsafe { ClosePseudoConsole(self.0) };
        }
    }

    struct ProcKiller(Arc<OwnedHandle>);

    impl Killer for ProcKiller {
        fn kill(&self) {
            // SAFETY: a process handle we own.
            unsafe {
                let _ = TerminateProcess(HANDLE(self.0.as_raw_handle()), 1);
            }
        }
    }

    struct AttrList(Vec<u64>);

    impl AttrList {
        fn ptr(&mut self) -> LPPROC_THREAD_ATTRIBUTE_LIST {
            LPPROC_THREAD_ATTRIBUTE_LIST(self.0.as_mut_ptr().cast())
        }
    }

    impl Drop for AttrList {
        fn drop(&mut self) {
            // SAFETY: initialized before this value is handed out (see `attr_list`).
            unsafe { DeleteProcThreadAttributeList(self.ptr()) };
        }
    }

    fn attr_list(hpc: &Hpc) -> Result<AttrList, String> {
        let mut size = 0usize;
        // SAFETY: the sizing call (null list) only writes `size`; it reports "insufficient buffer".
        let _ = unsafe { InitializeProcThreadAttributeList(LPPROC_THREAD_ATTRIBUTE_LIST(std::ptr::null_mut()), 1, 0, &mut size) };
        if size == 0 {
            return Err("attribute list size".into());
        }
        let mut buf = vec![0u64; size.div_ceil(8)];
        let list = LPPROC_THREAD_ATTRIBUTE_LIST(buf.as_mut_ptr().cast());
        // SAFETY: `buf` holds at least `size` bytes and outlives the list (owned by AttrList).
        unsafe { InitializeProcThreadAttributeList(list, 1, 0, &mut size) }.map_err(|e| format!("attribute list: {e}"))?;
        let mut attrs = AttrList(buf);
        // SAFETY: the pseudo console attribute takes the HPCON value itself (not a pointer to it).
        unsafe {
            UpdateProcThreadAttribute(
                attrs.ptr(),
                0,
                PROC_THREAD_ATTRIBUTE_PSEUDOCONSOLE as usize,
                Some(hpc.0.0 as *const core::ffi::c_void),
                std::mem::size_of::<HPCON>(),
                None,
                None,
            )
        }
        .map_err(|e| format!("pseudo console attribute: {e}"))?;
        Ok(attrs)
    }

    fn wide(s: &OsStr) -> Vec<u16> {
        s.encode_wide().chain(std::iter::once(0)).collect()
    }

    /// The environment the child gets: ours, minus `env_remove`, plus `env` (keys case-insensitive,
    /// block sorted as CreateProcessW requires).
    fn env_block(spec: &Spawn) -> Vec<u16> {
        let mut env: BTreeMap<String, (OsString, OsString)> = BTreeMap::new();
        for (k, v) in std::env::vars_os() {
            env.insert(k.to_string_lossy().to_uppercase(), (k, v));
        }
        for k in &spec.env_remove {
            env.remove(&k.to_uppercase());
        }
        for (k, v) in &spec.env {
            env.insert(k.to_uppercase(), (k.into(), v.into()));
        }
        let mut block = Vec::new();
        for (k, v) in env.values() {
            block.extend(k.encode_wide());
            block.push(b'=' as u16);
            block.extend(v.encode_wide());
            block.push(0);
        }
        if env.is_empty() {
            block.push(0);
        }
        block.push(0);
        block
    }

    fn env_get(spec: &Spawn, key: &str) -> Option<OsString> {
        if spec.env_remove.iter().any(|k| k.eq_ignore_ascii_case(key)) {
            return None;
        }
        match spec.env.iter().rev().find(|(k, _)| k.eq_ignore_ascii_case(key)) {
            Some((_, v)) => Some(v.into()),
            None => std::env::var_os(key),
        }
    }

    /// The program as given if it is a path, else the first PATH hit (trying PATHEXT), like
    /// portable-pty.
    fn search_path(spec: &Spawn, exe: &str) -> OsString {
        if Path::new(exe).components().count() > 1 || Path::new(exe).is_absolute() {
            return exe.into();
        }
        if let Some(path) = env_get(spec, "PATH") {
            let exts = env_get(spec, "PATHEXT").unwrap_or_else(|| ".EXE".into());
            for dir in std::env::split_paths(&path) {
                let candidate = dir.join(exe);
                if candidate.is_file() {
                    return candidate.into_os_string();
                }
                for ext in exts.to_string_lossy().split(';').filter(|e| e.len() > 1) {
                    let candidate = dir.join(format!("{exe}{ext}"));
                    if candidate.is_file() {
                        return candidate.into_os_string();
                    }
                }
            }
        }
        exe.into()
    }

    /// MSVCRT argv quoting (ArgvQuote).
    fn append_quoted(arg: &OsStr, out: &mut Vec<u16>) {
        let w: Vec<u16> = arg.encode_wide().collect();
        if !w.is_empty() && !w.iter().any(|c| [b' ', b'\t', b'\n', 0x0b, b'"'].iter().any(|b| *c == *b as u16)) {
            out.extend(w);
            return;
        }
        out.push(b'"' as u16);
        let mut i = 0;
        while i < w.len() {
            let mut slashes = 0;
            while i < w.len() && w[i] == b'\\' as u16 {
                i += 1;
                slashes += 1;
            }
            if i == w.len() {
                out.extend(std::iter::repeat_n(b'\\' as u16, slashes * 2));
                break;
            } else if w[i] == b'"' as u16 {
                out.extend(std::iter::repeat_n(b'\\' as u16, slashes * 2 + 1));
                out.push(w[i]);
            } else {
                out.extend(std::iter::repeat_n(b'\\' as u16, slashes));
                out.push(w[i]);
            }
            i += 1;
        }
        out.push(b'"' as u16);
    }

    fn pipe() -> Result<(OwnedHandle, OwnedHandle), String> {
        let (mut r, mut w) = (HANDLE::default(), HANDLE::default());
        // SAFETY: out-pointers to locals; the handles are owned right after.
        unsafe {
            CreatePipe(&mut r, &mut w, None, 0).map_err(|e| format!("pipe: {e}"))?;
            Ok((OwnedHandle::from_raw_handle(r.0), OwnedHandle::from_raw_handle(w.0)))
        }
    }

    pub(super) fn launch(spec: &Spawn) -> Result<Launched, String> {
        let (program, args) = spec.argv.split_first().ok_or("empty argv")?;
        if spec.argv.iter().any(|a| a.contains('\0')) {
            return Err("bad argv".into());
        }
        let exe = search_path(spec, program);
        let mut cmdline = Vec::new();
        append_quoted(&exe, &mut cmdline);
        for arg in args {
            cmdline.push(b' ' as u16);
            append_quoted(OsStr::new(arg), &mut cmdline);
        }
        cmdline.push(0);
        let exe_w = wide(&exe);
        let env = env_block(spec);
        let cwd = spec.cwd.is_dir().then(|| wide(spec.cwd.as_os_str()));

        let (in_read, in_write) = pipe()?;
        let (out_read, out_write) = pipe()?;
        contain_agent();
        // The job exists before the console, so the console host can go in right away.
        let tree = Tree::job()?;
        let (hpc, hosts) = {
            let _one_at_a_time = lock(&CONPTY);
            let before = console_hosts().unwrap_or_default();
            // SAFETY: plain Win32 call with no arguments.
            let since = filetime(unsafe { GetSystemTimeAsFileTime() });
            // SAFETY: valid pipe handles; the console duplicates what it needs.
            let hpc = unsafe {
                CreatePseudoConsole(
                    COORD { X: spec.cols as i16, Y: spec.rows as i16 },
                    HANDLE(in_read.as_raw_handle()),
                    HANDLE(out_write.as_raw_handle()),
                    CONPTY_FLAGS,
                )
            }
            .map_err(|e| format!("pseudo console: {e}"))?;
            let hpc = Hpc(hpc);
            (hpc, adopt_hosts(&tree, &before, since))
        };
        let fail = |hpc: Hpc, out_read: OwnedHandle, tree: Tree, e: String| -> String {
            // Nothing runs yet (or it is already terminated): drain, kill the tree (the console
            // host is in it) and close off this thread.
            struct NoKill;
            impl Killer for NoKill {
                fn kill(&self) {}
            }
            abandon(Some(Box::new(std::fs::File::from(out_read))), Box::new(hpc), Box::new(NoKill), None, tree);
            e
        };
        let mut attrs = match attr_list(&hpc) {
            Ok(a) => a,
            Err(e) => return Err(fail(hpc, out_read, tree, e)),
        };
        let mut si = STARTUPINFOEXW::default();
        si.StartupInfo.cb = std::mem::size_of::<STARTUPINFOEXW>() as u32;
        // Explicitly invalid std handles: the child must not inherit ours (portable-pty does the same).
        si.StartupInfo.dwFlags = STARTF_USESTDHANDLES;
        si.StartupInfo.hStdInput = INVALID_HANDLE_VALUE;
        si.StartupInfo.hStdOutput = INVALID_HANDLE_VALUE;
        si.StartupInfo.hStdError = INVALID_HANDLE_VALUE;
        si.lpAttributeList = attrs.ptr();
        let mut pi = PROCESS_INFORMATION::default();
        // SAFETY: every buffer is NUL-terminated and outlives the call; the attribute list is live.
        let created = unsafe {
            CreateProcessW(
                PCWSTR(exe_w.as_ptr()),
                PWSTR(cmdline.as_mut_ptr()),
                None,
                None,
                BOOL(0),
                EXTENDED_STARTUPINFO_PRESENT | CREATE_UNICODE_ENVIRONMENT | CREATE_SUSPENDED,
                Some(env.as_ptr().cast()),
                cwd.as_ref().map_or(PCWSTR::null(), |c| PCWSTR(c.as_ptr())),
                &si.StartupInfo,
                &mut pi,
            )
        };
        drop(attrs);
        if let Err(e) = created {
            return Err(fail(hpc, out_read, tree, format!("spawn {}: {e}", exe.to_string_lossy())));
        }
        // SAFETY: CreateProcessW succeeded, so both handles are ours to own.
        let (process, thread) = unsafe { (OwnedHandle::from_raw_handle(pi.hProcess.0), OwnedHandle::from_raw_handle(pi.hThread.0)) };
        let process = Arc::new(process);
        let killer = ProcKiller(process.clone());
        // SAFETY: plain Win32 calls on handles we own.
        let assigned = unsafe { AssignProcessToJobObject(tree.handle(), HANDLE(process.as_raw_handle())) };
        if let Err(e) = assigned {
            killer.kill();
            return Err(fail(hpc, out_read, tree, format!("job assign: {e}")));
        }
        // SAFETY: the main thread handle from CreateProcessW.
        if unsafe { ResumeThread(HANDLE(thread.as_raw_handle())) } == u32::MAX {
            tree.signal();
            killer.kill();
            return Err(fail(hpc, out_read, tree, "resume failed".into()));
        }
        drop(thread);
        // The console holds its own references; ours would keep the pipes open past its close.
        drop(in_read);
        drop(out_write);
        let waited = process.clone();
        let wait = Box::new(move || {
            let h = HANDLE(waited.as_raw_handle());
            let mut code = 0u32;
            // SAFETY: a process handle we own, kept alive by the Arc.
            unsafe {
                WaitForSingleObject(h, INFINITE);
                GetExitCodeProcess(h, &mut code).ok().map(|()| code)
            }
        });
        Ok(Launched {
            pid: Some(pi.dwProcessId),
            reader: Box::new(std::fs::File::from(out_read)),
            writer: Box::new(std::fs::File::from(in_write)),
            console: Box::new(hpc),
            killer: Box::new(killer),
            wait,
            tree,
            hosts,
        })
    }
}

// ------------------------------------------------------------------ processes

pub struct Spawn {
    pub argv: Vec<String>,
    pub cwd: PathBuf,
    pub env: Vec<(String, String)>,
    pub env_remove: Vec<String>,
    pub cols: u16,
    pub rows: u16,
}

impl Spawn {
    pub fn new(argv: Vec<String>, cwd: PathBuf) -> Self {
        Self { argv, cwd, env: Vec::new(), env_remove: Vec::new(), cols: DEFAULT_COLS, rows: DEFAULT_ROWS }
    }
}

#[derive(Clone, Debug, PartialEq)]
pub struct Info {
    pub pane_dead: bool,
    pub pid: Option<u32>,
    pub client_activity: f64,
    pub attached: usize,
    pub owner: String,
    pub created: f64,
}

/// Why an input job did not complete.
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum WriteError {
    /// Nothing of it was written: refused (closing, a dialog is open, queue full, exited) or
    /// cancelled before it started.
    Refused(String),
    /// It stopped part-way on purpose: the parts before the check that failed went in, the rest
    /// (e.g. the Enter after a paste) did not.
    Halted(String),
    /// It started, so some or all of its bytes may have reached the program.
    Failed(String),
}

impl WriteError {
    pub fn message(&self) -> &str {
        match self {
            WriteError::Refused(m) | WriteError::Halted(m) | WriteError::Failed(m) => m,
        }
    }
}

impl std::fmt::Display for WriteError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.write_str(self.message())
    }
}

impl From<WriteError> for String {
    fn from(e: WriteError) -> Self {
        e.message().to_owned()
    }
}

/// Checked on the writer thread right before each part of a job is written (`step` = index of
/// that part, after the previous part's pause): Err stops the job there. At step 0 nothing was
/// written ([`WriteError::Refused`]); later the earlier parts are in ([`WriteError::Halted`]).
pub type Guard = Box<dyn FnMut(usize) -> Result<(), String> + Send>;

/// Builds a job's parts on the writer thread right before its first byte (e.g. the keys for a
/// menu option from a screen captured then); Err refuses the job unwritten.
pub type Plan = Box<dyn FnOnce() -> Result<Vec<(Vec<u8>, Duration)>, String> + Send>;

/// A [`Guard`] that only checks before the first byte.
pub fn first_only(check: impl FnOnce() -> Result<(), String> + Send + 'static) -> Guard {
    let mut check = Some(check);
    Box::new(move |step| match (step, check.take()) {
        (0, Some(c)) => c(),
        _ => Ok(()),
    })
}

const QUEUED: u8 = 0;
const STARTED: u8 = 1;
const CANCELLED: u8 = 2;
/// Queue slots only broker replies and the close sequence may use.
const RESERVED: usize = 8;

/// One input job: parts written in order, each followed by its pause, never interleaved with
/// other input. Once started it is written whole.
struct Job {
    parts: Vec<(Vec<u8>, Duration)>,
    done: Option<SyncSender<Result<(), WriteError>>>,
    state: Arc<AtomicU8>,
    guard: Option<Guard>,
    plan: Option<Plan>,
    /// Passes the seal (broker replies, the close sequence) and uses the reserved slots.
    privileged: bool,
    /// Typed text: halted part-way it may sit on the program's input line (sets the residue).
    text: bool,
}

/// Shared by the writer thread and the senders.
#[derive(Default)]
struct Gate {
    sealed: AtomicBool,
    /// Unprivileged jobs in the queue.
    queued: AtomicUsize,
    /// A job halted part-way (a paste without its Enter): typed text may still sit on the
    /// program's input line. The close sequence then refuses to type `/exit` behind it.
    residue: AtomicBool,
}

/// A queued job's outcome.
struct Waiter {
    rx: Receiver<Result<(), WriteError>>,
    state: Arc<AtomicU8>,
}

impl Waiter {
    /// Wait for the outcome. With a timeout, a job that has not started by then is cancelled
    /// (Refused); one that started reports Failed (its bytes may still go in). Without one it
    /// waits for the writer's verdict, however long the program takes to read.
    fn wait(self, timeout: Option<Duration>) -> Result<(), WriteError> {
        let deadline = timeout.map(|t| Instant::now() + t);
        loop {
            match self.rx.recv_timeout(Duration::from_millis(250)) {
                Ok(result) => return result,
                Err(RecvTimeoutError::Disconnected) => {
                    return Err(if self.state.load(Ordering::SeqCst) == STARTED {
                        WriteError::Failed("the input stopped".into())
                    } else {
                        WriteError::Refused("the program has exited".into())
                    });
                }
                Err(RecvTimeoutError::Timeout) => {
                    if deadline.is_some_and(|d| Instant::now() >= d) {
                        let cancelled = self.state.compare_exchange(QUEUED, CANCELLED, Ordering::SeqCst, Ordering::SeqCst).is_ok();
                        let msg = "the program is not reading its input".to_string();
                        return Err(if cancelled { WriteError::Refused(msg) } else { WriteError::Failed(msg) });
                    }
                }
            }
        }
    }
}

/// Where the reader sends output: buffered until the PtyProc exists, then live.
enum Sink {
    Buffer(Vec<Vec<u8>>, usize),
    Live(Weak<PtyProc>),
    Discard,
}

struct Feed {
    sink: Sink,
    responder: Responder,
}

/// Output kept while a launch is being set up (the program is already running and talking).
const START_BUFFER: usize = 4 << 20;

pub struct PtyProc {
    pub name: String,
    /// Full id of whatever owns it (Claude box session id or console id): exact `?session=` matching.
    pub owner: String,
    pub created: f64,
    pid: Option<u32>,
    /// Mux backend: the mux pane id (None = our own ConPTY / pty).
    mux_pane: Option<u64>,
    input: Mutex<Option<SyncSender<Job>>>,
    gate: Arc<Gate>,
    console: Mutex<Option<Arc<Closer>>>,
    /// Set once the pseudo console's close has returned.
    closed: Arc<AtomicBool>,
    killer: Box<dyn Killer>,
    tree: Tree,
    /// Windows: the console host PIDs in `tree`.
    #[cfg_attr(not(test), allow(dead_code))]
    hosts: Vec<u32>,
    screen: Mutex<vt100::Parser>,
    /// Who sets the size: an open PC window wins over a phone tab (see [`super::winsize`]).
    pub(crate) owners: Mutex<super::winsize::Owners>,
    /// Held across a whole resize (model, then console) so two resizes never interleave and leave
    /// the model and the console at different sizes. Kill and close never take it.
    resizing: Mutex<()>,
    /// Resizes in progress or waiting: a prompt answer is refused (stale) meanwhile.
    resizes: AtomicUsize,
    /// Tests: a resize to this many columns pauses between the console and the model.
    #[cfg(test)]
    resize_pause: AtomicUsize,
    /// Tests: the console refuses resizes.
    #[cfg(test)]
    fail_resize: AtomicBool,
    /// Tests: this many next kills are refused (Err, nothing killed).
    #[cfg(test)]
    refused_kills: AtomicUsize,
    /// Tests: kill calls so far.
    #[cfg(test)]
    kill_calls: AtomicUsize,
    /// Output chunks processed into the model (counted under the screen lock).
    frames: AtomicU64,
    /// `frames` when the model last took a new size: a frame after it was drawn at that size.
    sized_at_frame: AtomicU64,
    /// When the model last took a new size.
    sized_at: Mutex<f64>,
    /// Last input from a viewer (the PC window or a console tab), not attach/detach.
    last_input: Mutex<f64>,
    /// When the last redraw nudge started (0 = never).
    nudged_at: Mutex<f64>,
    /// A redraw nudge is out (from its start until its thread ended, revert included): a second
    /// one meanwhile would read the nudge's wider size as the one to go back to.
    nudging: Arc<AtomicBool>,
    filters: Mutex<Vec<Weak<Mutex<ReplyFilter>>>>,
    tx: broadcast::Sender<Bytes>,
    exit: watch::Receiver<Option<Option<u32>>>,
    viewers: AtomicUsize,
    last_client: Mutex<f64>,
    last_output: Mutex<f64>,
}

/// Held by every attached viewer; counts viewers, owns the viewer's reply filter and stamps client
/// activity on drop.
pub struct ViewerGuard {
    handle: ViewerInput,
}

/// A viewer's input path (cheap to clone into a blocking task).
#[derive(Clone)]
pub struct ViewerInput {
    proc: Arc<PtyProc>,
    filter: Arc<Mutex<ReplyFilter>>,
}

impl ViewerInput {
    /// Input from the viewer: its replies to broker-answered queries are dropped, the rest is queued.
    /// The filter lock is held while queueing, so held-back bytes and later frames stay in order.
    pub fn write(&self, data: &[u8]) -> Result<(), String> {
        *lock(&self.proc.last_client) = now();
        *lock(&self.proc.last_input) = now();
        let waiter = {
            let mut filter = lock(&self.filter);
            let clean = filter.filter(data);
            if filter.pending() {
                self.flush_later(filter.frame);
            }
            if clean.is_empty() {
                return Ok(());
            }
            self.proc.enqueue(vec![(clean, Duration::ZERO)], None, false, true)?
        };
        match waiter {
            Some(w) => w.wait(Some(WRITE_TIMEOUT)).map_err(String::from),
            None => Ok(()),
        }
    }

    /// Release held-back bytes if no further frame arrives within [`CARRY_FLUSH`].
    fn flush_later(&self, frame: u64) {
        let me = self.clone();
        let _ = std::thread::Builder::new().name("pty-flush".into()).spawn(move || {
            std::thread::sleep(CARRY_FLUSH);
            let mut filter = lock(&me.filter);
            if filter.frame == frame && filter.pending() {
                let held = filter.flush();
                let _ = me.proc.enqueue(vec![(held, Duration::ZERO)], None, false, false);
            }
        });
    }
}

impl ViewerGuard {
    pub fn input(&self) -> ViewerInput {
        self.handle.clone()
    }

    #[cfg(all(test, unix))]
    pub fn write(&self, data: &[u8]) -> Result<(), String> {
        self.handle.write(data)
    }
}

impl Drop for ViewerGuard {
    fn drop(&mut self) {
        let proc = &self.handle.proc;
        proc.viewers.fetch_sub(1, Ordering::SeqCst);
        *lock(&proc.last_client) = now();
        lock(&proc.filters).retain(|f| f.strong_count() > 0 && !std::ptr::eq(f.as_ptr(), Arc::as_ptr(&self.handle.filter)));
    }
}

impl PtyProc {
    fn start(name: &str, owner: &str, spec: Spawn) -> Result<Arc<Self>, String> {
        Self::begin(name, owner, launch(&spec)?, spec.cols, spec.rows, None)
    }

    /// A pane in the user's WezTerm mux, as a terminal: screen polled, input sent, kill = kill-pane.
    fn start_pane(name: &str, owner: &str, io: Arc<dyn PaneIo>) -> Result<Arc<Self>, String> {
        let (cols, rows) = io.size().unwrap_or((DEFAULT_COLS, DEFAULT_ROWS));
        let pane = io.pane();
        Self::begin(name, owner, launch_pane(io, cols, rows)?, cols, rows, Some(pane))
    }

    fn begin(name: &str, owner: &str, launched: Launched, cols: u16, rows: u16, mux_pane: Option<u64>) -> Result<Arc<Self>, String> {
        let spec = Spawn { cols, rows, ..Spawn::new(Vec::new(), PathBuf::new()) };
        let Launched { pid, mut reader, writer, console, killer, wait, tree, hosts } = launched;
        // The reader starts first: from here on output is always drained (ConPTY must be able to
        // flush), buffered until the PtyProc exists, discarded if the launch fails.
        let feed = Arc::new(Mutex::new(Feed { sink: Sink::Buffer(Vec::new(), 0), responder: Responder::default() }));
        let fed = feed.clone();
        let spawned = std::thread::Builder::new().name(format!("pty-out-{name}")).spawn(move || {
            let mut buf = vec![0u8; READ_CHUNK];
            loop {
                let n = match reader.read(&mut buf) {
                    Ok(0) | Err(_) => break,
                    Ok(n) => n,
                };
                let mut guard = lock(&fed);
                let feed = &mut *guard;
                match &mut feed.sink {
                    Sink::Buffer(chunks, total) => {
                        if *total < START_BUFFER {
                            chunks.push(buf[..n].to_vec());
                            *total += n;
                        }
                    }
                    Sink::Live(proc) => {
                        if let Some(proc) = proc.upgrade() {
                            proc.output(&buf[..n], &mut feed.responder);
                        }
                    }
                    Sink::Discard => {}
                }
            }
        });
        if let Err(e) = spawned {
            abandon(None, console, killer, Some(wait), tree);
            return Err(format!("thread: {e}"));
        }
        let (tx, _) = broadcast::channel(CHANNEL);
        let (exit_tx, exit) = watch::channel(None);
        let (input_tx, input_rx) = mpsc::sync_channel::<Job>(INPUT_QUEUE);
        let created = now();
        let gate = Arc::new(Gate::default());
        let closed = Arc::new(AtomicBool::new(false));
        let proc = Arc::new(Self {
            name: name.to_owned(),
            owner: owner.to_owned(),
            created,
            pid,
            mux_pane,
            input: Mutex::new(Some(input_tx)),
            gate: gate.clone(),
            console: Mutex::new(Some(Arc::new(Closer(Some(console), closed.clone())))),
            closed,
            killer,
            tree,
            hosts,
            screen: Mutex::new(vt100::Parser::new(spec.rows, spec.cols, SCROLLBACK)),
            owners: Mutex::new(Default::default()),
            resizing: Mutex::new(()),
            resizes: AtomicUsize::new(0),
            #[cfg(test)]
            resize_pause: AtomicUsize::new(0),
            #[cfg(test)]
            fail_resize: AtomicBool::new(false),
            #[cfg(test)]
            refused_kills: AtomicUsize::new(0),
            #[cfg(test)]
            kill_calls: AtomicUsize::new(0),
            frames: AtomicU64::new(0),
            sized_at_frame: AtomicU64::new(0),
            sized_at: Mutex::new(0.0),
            last_input: Mutex::new(0.0),
            nudged_at: Mutex::new(0.0),
            nudging: Arc::new(AtomicBool::new(false)),
            filters: Mutex::new(Vec::new()),
            tx,
            exit,
            viewers: AtomicUsize::new(0),
            last_client: Mutex::new(created),
            last_output: Mutex::new(created),
        });
        // A failure from here on: kill and close in the background, the reader keeps draining.
        let fail = |proc: &Arc<Self>, feed: &Arc<Mutex<Feed>>, e: std::io::Error| {
            lock(feed).sink = Sink::Discard;
            proc.tree.signal();
            proc.killer.kill();
            lock(&proc.input).take();
            proc.close_console();
            format!("thread: {e}")
        };
        // Writer: the only thread that touches the input pipe.
        let exit_seen = proc.exit.clone();
        let spawned = std::thread::Builder::new().name(format!("pty-in-{name}")).spawn(move || {
            let mut writer = writer;
            let mut broken: Option<String> = None;
            loop {
                let mut job = match input_rx.recv_timeout(Duration::from_millis(250)) {
                    Ok(job) => job,
                    Err(RecvTimeoutError::Timeout) => {
                        if exit_seen.borrow().is_some() {
                            break;
                        }
                        continue;
                    }
                    Err(RecvTimeoutError::Disconnected) => break,
                };
                if !job.privileged {
                    gate.queued.fetch_sub(1, Ordering::SeqCst);
                }
                if job.state.compare_exchange(QUEUED, STARTED, Ordering::SeqCst, Ordering::SeqCst).is_err() {
                    continue; // its caller gave up on it before it started
                }
                let planned = match job.plan.take() {
                    _ if gate.sealed.load(Ordering::SeqCst) && !job.privileged => Err("the session is closing".to_string()),
                    _ if broken.is_some() => Err(broken.clone().unwrap_or_default()),
                    Some(plan) => plan(),
                    None => Ok(std::mem::take(&mut job.parts)),
                };
                let result = match planned {
                    Err(e) => Err(WriteError::Refused(e)),
                    Ok(parts) => {
                    let mut result = Ok(());
                    for (step, (data, pause)) in parts.iter().enumerate() {
                        // The seal and the guard are checked before every part, right before its
                        // bytes (after the previous part's pause): a paste whose Enter is refused
                        // here leaves the text unsubmitted.
                        let stop = if gate.sealed.load(Ordering::SeqCst) && !job.privileged {
                            Some("the session is closing".to_string())
                        } else {
                            job.guard.as_mut().and_then(|g| g(step).err())
                        };
                        if let Some(why) = stop {
                            if step == 0 {
                                result = Err(WriteError::Refused(why));
                            } else {
                                if job.text {
                                    gate.residue.store(true, Ordering::SeqCst);
                                }
                                result = Err(WriteError::Halted(why));
                            }
                            break;
                        }
                        if let Err(e) = writer.write_all(data).and_then(|()| writer.flush()) {
                            let e = format!("write: {e}");
                            broken = Some(e.clone());
                            result = Err(WriteError::Failed(e));
                            break;
                        }
                        if !pause.is_zero() {
                            std::thread::sleep(*pause);
                        }
                    }
                    result
                    }
                };
                if let Some(done) = job.done {
                    let _ = done.try_send(result);
                }
            }
            // Refuse whatever is still queued instead of leaving callers to wait.
            while let Ok(job) = input_rx.try_recv() {
                if let Some(done) = job.done {
                    let _ = done.try_send(Err(WriteError::Refused("the program has exited".into())));
                }
            }
            drop(writer);
        });
        if let Err(e) = spawned {
            return Err(fail(&proc, &feed, e));
        }
        // Waiter: publishes the exit, closes the pseudo console (its host flushes the last output
        // and exits, the reader reaches EOF), then kills the rest of the tree. The tree includes
        // the console host, so a close that does not finish in time is ended by that kill.
        let waiter = Arc::downgrade(&proc);
        let spawned = std::thread::Builder::new().name(format!("pty-wait-{name}")).spawn(move || {
            let code = wait();
            let _ = exit_tx.send(Some(code));
            std::thread::sleep(Duration::from_millis(200));
            let Some(proc) = waiter.upgrade() else { return };
            lock(&proc.input).take();
            proc.close_console();
            let closed = proc.closed.clone();
            drop(proc);
            let deadline = Instant::now() + KILL_WAIT;
            while !closed.load(Ordering::SeqCst) && Instant::now() < deadline {
                std::thread::sleep(Duration::from_millis(20));
            }
            if let Some(proc) = waiter.upgrade() {
                proc.tree.signal();
            }
        });
        if let Err(e) = spawned {
            return Err(fail(&proc, &feed, e));
        }
        // Go live: what the program printed meanwhile is processed (and its queries answered) first.
        {
            let mut guard = lock(&feed);
            let feed = &mut *guard;
            if let Sink::Buffer(chunks, _) = std::mem::replace(&mut feed.sink, Sink::Live(Arc::downgrade(&proc))) {
                for chunk in chunks {
                    proc.output(&chunk, &mut feed.responder);
                }
            }
        }
        Ok(proc)
    }

    fn close_console(&self) {
        // Dropping our Arc: the Closer closes on its own thread once the last user (a resize in
        // progress) lets go.
        drop(lock(&self.console).take());
    }

    fn output(&self, data: &[u8], responder: &mut Responder) {
        let queries = responder.scan(data);
        let mut screen = lock(&self.screen);
        let mut replies: Vec<(Query, Vec<u8>)> = Vec::new();
        let mut at = 0;
        for (query, end) in &queries {
            screen.process(&data[at..*end]);
            at = *end;
            let reply = match query {
                Query::Da1 => DA1_REPLY.to_vec(),
                Query::Dsr => {
                    let (row, col) = screen.screen().cursor_position();
                    dsr_reply(row, col)
                }
            };
            replies.push((*query, reply));
        }
        screen.process(&data[at..]);
        self.frames.fetch_add(1, Ordering::SeqCst);
        *lock(&self.last_output) = now();
        // All under the screen lock, reply first: the reply is queued (never blocking the reader;
        // a full queue drops it), viewers are told to expect their own copy only if ours went out,
        // and only then is the chunk broadcast, so no viewer can answer before its filter knows.
        // An attach (repaint + subscribe, also under the lock) sees each chunk exactly once.
        if !replies.is_empty() {
            let bytes: Vec<u8> = replies.iter().flat_map(|(_, r)| r.iter().copied()).collect();
            if self.enqueue(vec![(bytes, Duration::ZERO)], None, true, false).is_ok() {
                let filters: Vec<Arc<Mutex<ReplyFilter>>> = lock(&self.filters).iter().filter_map(Weak::upgrade).collect();
                for filter in filters {
                    let mut filter = lock(&filter);
                    for (query, reply) in &replies {
                        filter.expect(*query, reply.clone());
                    }
                }
            }
        }
        let _ = self.tx.send(Bytes::copy_from_slice(data));
        drop(screen);
    }

    /// Queue one input job (never blocks). `wait` = return a [`Waiter`] for its outcome.
    fn enqueue(
        &self,
        parts: Vec<(Vec<u8>, Duration)>,
        guard: Option<Guard>,
        privileged: bool,
        wait: bool,
    ) -> Result<Option<Waiter>, WriteError> {
        self.enqueue_with(parts, None, guard, privileged, wait, false)
    }

    fn enqueue_with(
        &self,
        parts: Vec<(Vec<u8>, Duration)>,
        plan: Option<Plan>,
        guard: Option<Guard>,
        privileged: bool,
        wait: bool,
        text: bool,
    ) -> Result<Option<Waiter>, WriteError> {
        let refused = |m: &str| Err(WriteError::Refused(m.into()));
        if self.exit_code().is_some() {
            return refused("the program has exited");
        }
        if !privileged && self.gate.sealed.load(Ordering::SeqCst) {
            return refused("the session is closing");
        }
        if !privileged && self.gate.queued.fetch_add(1, Ordering::SeqCst) >= INPUT_QUEUE - RESERVED {
            self.gate.queued.fetch_sub(1, Ordering::SeqCst);
            return refused("the input queue is full");
        }
        let undo = || {
            if !privileged {
                self.gate.queued.fetch_sub(1, Ordering::SeqCst);
            }
        };
        let state = Arc::new(AtomicU8::new(QUEUED));
        let (done_tx, done_rx) = mpsc::sync_channel(1);
        let job = Job { parts, done: wait.then_some(done_tx), state: state.clone(), guard, plan, privileged, text };
        let input = lock(&self.input);
        let Some(input) = input.as_ref() else {
            undo();
            return refused("the program has exited");
        };
        match input.try_send(job) {
            Ok(()) => Ok(wait.then_some(Waiter { rx: done_rx, state })),
            Err(TrySendError::Full(_)) => {
                undo();
                refused("the input queue is full")
            }
            Err(TrySendError::Disconnected(_)) => {
                undo();
                refused("the program has exited")
            }
        }
    }

    fn submit(&self, parts: Vec<(Vec<u8>, Duration)>, privileged: bool) -> Result<(), WriteError> {
        match self.enqueue(parts, None, privileged, true)? {
            Some(w) => w.wait(Some(WRITE_TIMEOUT)),
            None => Ok(()),
        }
    }

    /// Write input bytes in order with all other input (blocking; call from a blocking context).
    pub fn write(&self, data: &[u8]) -> Result<(), String> {
        self.submit(vec![(data.to_vec(), Duration::ZERO)], false).map_err(String::from)
    }

    /// Queue input without waiting for it to be written (never blocks; fails if the queue is full).
    pub fn write_nowait(&self, data: &[u8]) -> Result<(), String> {
        self.enqueue(vec![(data.to_vec(), Duration::ZERO)], None, false, false).map(|_| ()).map_err(String::from)
    }

    /// A bracketed paste of `text`, a pause, then Enter: one job, so nothing lands in between.
    /// Waits at most [`WRITE_TIMEOUT`].
    #[cfg(all(test, unix))]
    pub fn paste_submit(&self, text: &str, enter_delay: Duration) -> Result<(), WriteError> {
        let parts = vec![(paste_bytes(text), enter_delay), (b"\r".to_vec(), Duration::ZERO)];
        match self.enqueue_with(parts, None, None, false, true, true)? {
            Some(w) => w.wait(Some(WRITE_TIMEOUT)),
            None => Ok(()),
        }
    }

    /// [`paste_submit`](Self::paste_submit) checked by `guard` on the writer thread before the
    /// paste (step 0) and again right before the Enter (step 1, after the pause): a refusal at
    /// step 1 leaves the text typed but unsubmitted ([`WriteError::Halted`]). The seal is checked
    /// at both points too. Waits for the writer's verdict without a timeout: a job that started is
    /// never reported as not written. Call from a worker thread.
    pub fn paste_submit_guarded(&self, text: &str, enter_delay: Duration, guard: Guard) -> Result<(), WriteError> {
        let parts = vec![(paste_bytes(text), enter_delay), (b"\r".to_vec(), Duration::ZERO)];
        match self.enqueue_with(parts, None, Some(guard), false, true, true)? {
            Some(w) => w.wait(None),
            None => Ok(()),
        }
    }

    /// [`write_parts_guarded`](Self::write_parts_guarded) that waits for the writer's verdict
    /// without a timeout (a job that started is never reported as not written). Call from a
    /// worker thread.
    pub fn write_parts_guarded_wait(&self, parts: Vec<(Vec<u8>, Duration)>, guard: Guard) -> Result<(), WriteError> {
        match self.enqueue(parts, Some(guard), false, true)? {
            Some(w) => w.wait(None),
            None => Ok(()),
        }
    }

    /// Several byte runs with pauses between them, as one job (e.g. Esc, `/exit`, Enter).
    #[allow(dead_code)] // kept for callers without a guard; the session code always guards
    pub fn write_parts(&self, parts: Vec<(Vec<u8>, Duration)>) -> Result<(), String> {
        self.submit(parts, false).map_err(String::from)
    }

    /// [`write_parts`](Self::write_parts) checked by `guard` before every part. Waits at most
    /// [`WRITE_TIMEOUT`] (a job that started by then is reported `Failed`, never as not written).
    pub fn write_parts_guarded(&self, parts: Vec<(Vec<u8>, Duration)>, guard: Guard) -> Result<(), WriteError> {
        match self.enqueue(parts, Some(guard), false, true)? {
            Some(w) => w.wait(Some(WRITE_TIMEOUT)),
            None => Ok(()),
        }
    }

    /// A job whose parts `plan` builds on the writer thread right before the first byte (from what
    /// is on screen then), checked by `guard` before every part like
    /// [`write_parts_guarded`](Self::write_parts_guarded).
    pub fn write_planned(&self, plan: Plan, guard: Guard) -> Result<(), WriteError> {
        match self.enqueue_with(Vec::new(), Some(plan), Some(guard), false, true, false)? {
            Some(w) => w.wait(Some(WRITE_TIMEOUT)),
            None => Ok(()),
        }
    }

    /// A job halted part-way earlier (see [`WriteError::Halted`]): typed text may still be on the
    /// program's input line.
    pub fn residue(&self) -> bool {
        self.gate.residue.load(Ordering::SeqCst)
    }

    /// Typed text is known to sit on the program's input line (its Enter was lost): the close
    /// sequence then refuses to type `/exit` behind it.
    pub fn mark_residue(&self) {
        self.gate.residue.store(true, Ordering::SeqCst);
    }

    /// The leftover line was submitted or cleared (seen in the transcript, or re-submitted).
    pub fn clear_residue(&self) {
        self.gate.residue.store(false, Ordering::SeqCst);
    }

    /// Like [`write_parts`](Self::write_parts) but passes the seal: the close sequence.
    /// Refused (nothing typed) when a halted paste may have left text on the input line: `/exit`
    /// typed behind it would submit `<text>/exit` as a message (the caller kills instead).
    pub fn write_parts_sealed(&self, parts: Vec<(Vec<u8>, Duration)>) -> Result<(), String> {
        self.write_parts_sealed_guarded(parts, Box::new(|_| Ok(())))
    }

    /// [`write_parts_sealed`](Self::write_parts_sealed), with `guard` checked too before every
    /// part, right before its bytes (after the residue check before the first): a refusal stops
    /// the sequence there (Err; the caller kills instead).
    pub fn write_parts_sealed_guarded(&self, parts: Vec<(Vec<u8>, Duration)>, mut guard: Guard) -> Result<(), String> {
        let gate = self.gate.clone();
        let guard: Guard = Box::new(move |step| {
            if step == 0 && gate.residue.load(Ordering::SeqCst) {
                return Err("typed input may still be on the line".into());
            }
            guard(step)
        });
        match self.enqueue(parts, Some(guard), true, true).map_err(String::from)? {
            Some(w) => w.wait(Some(WRITE_TIMEOUT)).map_err(String::from),
            None => Ok(()),
        }
    }

    /// From now on only broker replies and [`write_parts_sealed`](Self::write_parts_sealed) input
    /// is written; jobs already queued are refused when their turn comes (a started one finishes).
    pub fn seal(&self) {
        self.gate.sealed.store(true, Ordering::SeqCst);
    }

    pub fn sealed(&self) -> bool {
        self.gate.sealed.load(Ordering::SeqCst)
    }

    /// Resize the pseudo console, then (once it took the size) the screen model: the model always
    /// follows the size Claude really has, and a failed resize leaves the model as it was. The
    /// console call runs on a reference taken out of the lock, so a slow resize never holds up a
    /// kill or close (call off async threads). Until Claude has drawn at the new size
    /// ([`frame_current`](Self::frame_current)) nothing should be typed from a screen read.
    pub fn resize(&self, cols: u16, rows: u16) -> Result<(), String> {
        self.resize_checked(None, cols, rows).map(|_| ())
    }

    /// [`resize`](Self::resize), but only if the model still has the size `expected` (cols, rows)
    /// once the resize lock is held: Ok(false) = someone else resized meanwhile, nothing done.
    /// For resizes nobody asked for (the redraw nudge), so they never undo a viewer's resize.
    pub fn resize_if(&self, expected: (u16, u16), cols: u16, rows: u16) -> Result<bool, String> {
        self.resize_checked(Some(expected), cols, rows)
    }

    fn resize_checked(&self, expected: Option<(u16, u16)>, cols: u16, rows: u16) -> Result<bool, String> {
        if !(1..=1000).contains(&cols) || !(1..=1000).contains(&rows) {
            return Err("bad size".into());
        }
        if self.mux_pane.is_some() {
            return Ok(false); // WezTerm owns a mux pane's size: the model keeps the pane's
        }
        self.resizes.fetch_add(1, Ordering::SeqCst);
        let result = 'locked: {
            let _one_at_a_time = lock(&self.resizing);
            #[cfg(test)]
            if self.resize_pause.load(Ordering::SeqCst) == cols as usize + 10_000 {
                std::thread::sleep(Duration::from_millis(300)); // before anything changed
            }
            if expected.is_some_and(|e| e != self.size()) {
                break 'locked Ok(false);
            }
            let console = lock(&self.console).clone();
            #[cfg(test)]
            let refused = self.fail_resize.load(Ordering::SeqCst);
            #[cfg(not(test))]
            let refused = false;
            let native = if refused {
                Err("resize: refused".to_string())
            } else {
                match console.as_ref().and_then(|c| c.0.as_ref()) {
                    Some(c) => c.resize(cols, rows),
                    None => Ok(()),
                }
            };
            #[cfg(test)]
            if self.resize_pause.load(Ordering::SeqCst) == cols as usize {
                std::thread::sleep(Duration::from_millis(300));
            }
            if native.is_ok() {
                let mut screen = lock(&self.screen);
                let (old_rows, old_cols) = screen.screen().size();
                if (old_rows, old_cols) != (rows, cols) {
                    screen.set_size(rows, cols);
                    self.sized_at_frame.store(self.frames.load(Ordering::SeqCst), Ordering::SeqCst);
                    *lock(&self.sized_at) = now();
                }
            }
            native.map(|_| true)
        };
        self.resizes.fetch_sub(1, Ordering::SeqCst);
        result
    }

    /// The screen model shows a frame Claude drew at the current size: no resize is running, and
    /// output arrived after the model took its size (and a moment passed for the redraw), or
    /// [`FRAME_WAIT`] passed without one.
    pub fn frame_current(&self) -> bool {
        if self.resizing() {
            return false;
        }
        let since = now() - *lock(&self.sized_at);
        since >= FRAME_WAIT || (self.frames.load(Ordering::SeqCst) > self.sized_at_frame.load(Ordering::SeqCst) && since >= FRAME_SETTLE)
    }

    /// Make the program redraw its whole screen without typing anything: one column wider, then
    /// (once it redrew there, or after [`NUDGE_STEP`]) back to the size it had, on a thread of its
    /// own. Claude redraws everything on a width change; on ConPTY the screen model can go stale
    /// after a resize (seen on the user's pc: only the next resize made Claude's input box readable
    /// again), and a stale model must never decide whether an Enter goes out. Both steps go
    /// through [`resize_if`](Self::resize_if): a resize someone made in between is never undone.
    /// False (nothing done) while a resize or another nudge runs, at most once per
    /// [`NUDGE_EVERY`], or once the program exited.
    pub fn nudge_redraw(self: &Arc<Self>) -> bool {
        self.nudge(true) == Redraw::Started
    }

    /// [`nudge_redraw`](Self::nudge_redraw) outside its [`NUDGE_EVERY`] budget (which it neither
    /// checks nor uses up): a PC window whose pane changed size right after it attached, so Claude
    /// went through two console sizes in a moment and may not have redrawn at the last one.
    /// [`Redraw::Busy`] while a resize or another nudge runs: the caller tries again after it.
    pub fn redraw_now(self: &Arc<Self>) -> Redraw {
        self.nudge(false)
    }

    /// A redraw nudge is out (widened, or about to, and not reverted and ended yet).
    pub fn nudging(&self) -> bool {
        self.nudging.load(Ordering::SeqCst)
    }

    fn nudge(self: &Arc<Self>, limited: bool) -> Redraw {
        if self.exit_code().is_some() || self.mux_pane.is_some() {
            return Redraw::Skipped;
        }
        if self.resizing() || self.nudging.compare_exchange(false, true, Ordering::SeqCst, Ordering::SeqCst).is_err() {
            return Redraw::Busy;
        }
        let done = NudgeDone(self.nudging.clone());
        // Read under the flag: no other nudge's wider size can be the one this one goes back to.
        let (cols, rows) = self.size();
        if cols >= 1000 {
            return Redraw::Skipped;
        }
        if limited {
            let mut at = lock(&self.nudged_at);
            let t = now();
            if *at > 0.0 && t - *at < NUDGE_EVERY {
                return Redraw::Skipped;
            }
            *at = t;
        }
        let proc = self.clone();
        // The thread owns the flag from here; if it never starts, the closure (and `done`) drops here.
        let spawned = std::thread::Builder::new().name(format!("pty-nudge-{}", self.name)).spawn(move || {
            let _done = done;
            if proc.resize_if((cols, rows), cols + 1, rows) != Ok(true) {
                return;
            }
            let deadline = Instant::now() + NUDGE_STEP;
            while Instant::now() < deadline && proc.frames.load(Ordering::SeqCst) <= proc.sized_at_frame.load(Ordering::SeqCst) {
                std::thread::sleep(Duration::from_millis(20));
            }
            std::thread::sleep(Duration::from_secs_f64(FRAME_SETTLE));
            if proc.exit_code().is_none() {
                let _ = proc.resize_if((cols + 1, rows), cols, rows);
            }
        });
        if spawned.is_ok() { Redraw::Started } else { Redraw::Skipped }
    }

    /// When a viewer (the PC window or a console tab) last typed into it.
    pub fn last_input(&self) -> f64 {
        *lock(&self.last_input)
    }

    /// Tests: pause the next resizes to `cols` columns before they change anything.
    #[cfg(test)]
    pub fn pause_resize(&self, cols: u16) {
        self.resize_pause.store(cols as usize + 10_000, Ordering::SeqCst);
    }

    /// Tests: refuse the next `n` kills.
    #[cfg(test)]
    pub fn refuse_kills(&self, n: usize) {
        self.refused_kills.store(n, Ordering::SeqCst);
    }

    /// Tests: how many times [`kill`](Self::kill) was called.
    #[cfg(test)]
    pub fn kill_calls(&self) -> usize {
        self.kill_calls.load(Ordering::SeqCst)
    }

    /// A resize is running or waiting: the screen model may not match what Claude draws yet.
    pub fn resizing(&self) -> bool {
        self.resizes.load(Ordering::SeqCst) > 0
    }

    /// Full repaint of the current screen + a receiver for everything after it.
    pub fn attach(self: &Arc<Self>) -> (Vec<u8>, broadcast::Receiver<Bytes>, ViewerGuard) {
        let filter = Arc::new(Mutex::new(ReplyFilter::default()));
        let screen = lock(&self.screen);
        let rx = self.tx.subscribe();
        lock(&self.filters).push(Arc::downgrade(&filter));
        let repaint = repaint(screen.screen());
        drop(screen);
        self.viewers.fetch_add(1, Ordering::SeqCst);
        *lock(&self.last_client) = now();
        (repaint, rx, ViewerGuard { handle: ViewerInput { proc: self.clone(), filter } })
    }

    pub fn repaint(&self) -> Vec<u8> {
        repaint(lock(&self.screen).screen())
    }

    /// Plain text of the last `lines` screen rows (ANSI stripped), like `tmux capture-pane`.
    pub fn capture(&self, lines: usize) -> String {
        let contents = lock(&self.screen).screen().contents();
        let rows: Vec<&str> = contents.split('\n').collect();
        rows[rows.len().saturating_sub(lines)..].join("\n")
    }

    pub fn exit_code(&self) -> Option<Option<u32>> {
        *self.exit.borrow()
    }

    pub fn exit_watch(&self) -> watch::Receiver<Option<Option<u32>>> {
        self.exit.clone()
    }

    pub fn pid(&self) -> Option<u32> {
        self.pid
    }

    /// Windows: the console host PIDs that are in this terminal's Job Object.
    #[cfg(test)]
    pub fn console_hosts(&self) -> &[u32] {
        &self.hosts
    }

    /// The size the screen model has now: (cols, rows).
    pub fn size(&self) -> (u16, u16) {
        let (rows, cols) = lock(&self.screen).screen().size();
        (cols, rows)
    }

    pub fn viewers(&self) -> usize {
        self.viewers.load(Ordering::SeqCst)
    }

    #[allow(dead_code)]
    pub fn last_output(&self) -> f64 {
        *lock(&self.last_output)
    }

    pub fn info(&self) -> Info {
        Info {
            pane_dead: self.exit_code().is_some(),
            pid: self.pid,
            client_activity: *lock(&self.last_client),
            attached: self.viewers(),
            owner: self.owner.clone(),
            created: self.created,
        }
    }

    /// Kill the whole process tree (Job Object / process group) and close the pseudo terminal off
    /// every lock. Blocks up to about 2 x `KILL_WAIT`. Ok means the root has exited and the tree
    /// is confirmed empty; otherwise Err (the caller keeps the entry and may retry).
    pub fn kill(&self) -> Result<(), String> {
        #[cfg(test)]
        {
            self.kill_calls.fetch_add(1, Ordering::SeqCst);
            if self.refused_kills.fetch_update(Ordering::SeqCst, Ordering::SeqCst, |n| n.checked_sub(1)).is_ok() {
                return Err("kill: refused (test)".into());
            }
        }
        self.seal();
        let mut empty = self.tree.kill(KILL_WAIT);
        if self.exit_code().is_none() {
            self.killer.kill();
            if !self.wait_exit(KILL_WAIT) {
                return Err("kill: the process is still running".into());
            }
        }
        if !empty {
            empty = self.tree.kill(Duration::from_millis(500));
        }
        if !empty {
            return Err("kill: processes it started are still running".into());
        }
        lock(&self.input).take();
        self.close_console();
        Ok(())
    }

    /// Wait (blocking) up to `timeout` for the child to exit.
    pub fn wait_exit(&self, timeout: Duration) -> bool {
        let deadline = Instant::now() + timeout;
        while self.exit_code().is_none() {
            if Instant::now() >= deadline {
                return false;
            }
            std::thread::sleep(Duration::from_millis(50));
        }
        true
    }
}

impl Drop for PtyProc {
    fn drop(&mut self) {
        // Never close the pseudo console on whichever thread dropped the last reference.
        self.close_console();
    }
}

fn repaint(screen: &vt100::Screen) -> Vec<u8> {
    let mut out = Vec::new();
    out.extend_from_slice(if screen.alternate_screen() { b"\x1b[?1049h" } else { b"\x1b[?1049l" });
    out.extend_from_slice(b"\x1b[H\x1b[2J");
    out.extend_from_slice(&screen.state_formatted());
    out
}

#[derive(Default)]
struct HostState {
    procs: HashMap<String, Arc<PtyProc>>,
    /// Names whose launch is in progress (started outside the lock).
    starting: HashSet<String>,
}

/// Registry of live pseudo terminals by name (`cb-<id8>`, `ct-<id8>`).
#[derive(Default)]
pub struct PtyHost {
    state: Mutex<HostState>,
}

impl PtyHost {
    pub fn new() -> Arc<Self> {
        Arc::new(Self::default())
    }

    /// Start `spec` under `name`; refuses a name that is taken (dead, alive or starting). The
    /// launch itself runs outside the registry lock.
    pub fn spawn(&self, name: &str, owner: &str, spec: Spawn) -> Result<Arc<PtyProc>, String> {
        if !valid_name(name) {
            return Err("bad name".into());
        }
        {
            let mut state = lock(&self.state);
            if state.procs.contains_key(name) || !state.starting.insert(name.to_owned()) {
                return Err("name in use".into());
            }
        }
        let started = PtyProc::start(name, owner, spec);
        let mut state = lock(&self.state);
        state.starting.remove(name);
        let proc = started?;
        state.procs.insert(name.to_owned(), proc.clone());
        Ok(proc)
    }

    /// Launch `spec` as a pane in the user's WezTerm mux (`launch` = the launch id, for its record) and
    /// host it under `name`, like [`PtyHost::spawn`]. `spare`: the warm spare's pane, out of sight
    /// ([`super::mux::Mux::launch_spare`]).
    pub fn spawn_mux(&self, name: &str, owner: &str, launch: &str, spec: Spawn, mux: &Arc<super::mux::Mux>, spare: bool)
        -> Result<Arc<PtyProc>, String> {
        self.with_name(name, || {
            let record = if spare {
                mux.launch_spare(name, owner, launch, &spec.argv, &spec.cwd, &spec.env, &spec.env_remove)?
            } else {
                mux.launch(name, owner, launch, &spec.argv, &spec.cwd, &spec.env, &spec.env_remove)?
            };
            let io = mux.pane_io(&record);
            PtyProc::start_pane(name, owner, io.clone()).inspect_err(|_| {
                let _ = super::pty::PaneIo::kill(&*io);
                mux.forget(name);
            })
        })
    }

    /// Host a pane that already runs (a restarted pc-agent re-adopting its chat; `io` is bound
    /// to that pane of that mux run and the Claude pid launched in it).
    pub fn adopt_pane(&self, name: &str, owner: &str, io: Arc<dyn PaneIo>) -> Result<Arc<PtyProc>, String> {
        self.with_name(name, || PtyProc::start_pane(name, owner, io))
    }

    fn with_name(&self, name: &str, start: impl FnOnce() -> Result<Arc<PtyProc>, String>) -> Result<Arc<PtyProc>, String> {
        if !valid_name(name) {
            return Err("bad name".into());
        }
        {
            let mut state = lock(&self.state);
            if state.procs.contains_key(name) || !state.starting.insert(name.to_owned()) {
                return Err("name in use".into());
            }
        }
        let started = start();
        let mut state = lock(&self.state);
        state.starting.remove(name);
        let proc = started?;
        state.procs.insert(name.to_owned(), proc.clone());
        Ok(proc)
    }

    /// The mux pane `name` runs in (None: not a mux pane, or no such terminal).
    pub fn pane_of(&self, name: &str) -> Option<u64> {
        self.get(name)?.mux_pane
    }

    /// pc-agent stops: kill what dies with it anyway (our ConPTYs); mux panes outlive it and are
    /// re-adopted by the next start.
    pub fn kill_all_local(&self) {
        let names: Vec<String> = lock(&self.state).procs.iter().filter(|(_, p)| p.mux_pane.is_none()).map(|(n, _)| n.clone()).collect();
        for name in names {
            let _ = self.kill(&name);
        }
    }

    pub fn get(&self, name: &str) -> Option<Arc<PtyProc>> {
        lock(&self.state).procs.get(name).cloned()
    }

    pub fn sessions(&self) -> HashMap<String, Info> {
        let procs: Vec<(String, Arc<PtyProc>)> = lock(&self.state).procs.iter().map(|(n, p)| (n.clone(), p.clone())).collect();
        procs.into_iter().map(|(name, proc)| (name, proc.info())).collect()
    }

    pub fn count_prefix(&self, prefix: &str) -> usize {
        let state = lock(&self.state);
        state.procs.keys().chain(state.starting.iter()).filter(|n| n.starts_with(prefix)).count()
    }

    /// Kill and forget. A failed kill keeps the entry so a later call can retry.
    pub fn kill(&self, name: &str) -> Result<(), String> {
        let Some(proc) = self.get(name) else { return Ok(()) };
        self.kill_exact(&proc)
    }

    /// Kill exactly `proc` (not a newer process that took its name) and forget it.
    pub fn kill_exact(&self, proc: &Arc<PtyProc>) -> Result<(), String> {
        proc.kill()?;
        let mut state = lock(&self.state);
        if state.procs.get(&proc.name).is_some_and(|p| Arc::ptr_eq(p, proc)) {
            state.procs.remove(&proc.name);
        }
        Ok(())
    }

    pub fn kill_all(&self) {
        let names: Vec<String> = lock(&self.state).procs.keys().cloned().collect();
        for name in names {
            let _ = self.kill(&name);
        }
    }
}

/// Server-generated names only: `[a-z0-9-]{1,64}`.
/// [`PtyProc::resize`] off the async runtime (the pseudo console call may block).
pub async fn resize_blocking(proc: &Arc<PtyProc>, cols: u16, rows: u16) -> bool {
    let proc = proc.clone();
    matches!(tokio::task::spawn_blocking(move || proc.resize(cols, rows).is_ok()).await, Ok(true))
}

pub fn valid_name(name: &str) -> bool {
    (1..=64).contains(&name.len())
        && name.bytes().all(|b| b.is_ascii_lowercase() || b.is_ascii_digit() || b == b'-')
}

#[cfg(test)]
mod tests {
    use super::*;

    fn kinds(q: &Queries) -> Vec<Query> {
        q.iter().map(|(k, _)| *k).collect()
    }

    #[test]
    fn responder_finds_queries_across_chunks_with_byte_offsets() {
        let mut r = Responder::default();
        use Query::{Da1, Dsr};
        assert_eq!(r.scan(b"hello\x1b[6nworld\x1b[c"), [(Dsr, 9), (Da1, 17)], "answered in order, at their bytes");
        assert_eq!(kinds(&r.scan(b"\x1b[c\x1b[6n")), [Da1, Dsr]);
        assert!(r.scan(b"abc\x1b[").is_empty());
        assert_eq!(r.scan(b"6n"), [(Dsr, 2)], "split query ends inside the new chunk");
        assert!(r.scan(b"\x1b").is_empty());
        assert_eq!(kinds(&r.scan(b"[0c\x1b[?25l\x1b[>0q")), [Da1]);
        assert!(r.scan(b"\x1b[60n\x1b[6").is_empty());
        assert!(r.scan(b"x").is_empty());
        assert_eq!(dsr_reply(0, 4), b"\x1b[1;5R");
    }

    #[test]
    fn reply_filter_drops_only_expected_replies() {
        let mut f = ReplyFilter::default();
        // Nothing asked: a CPR-shaped sequence is a real key (Ctrl+F3 = ESC[1;5R) and passes, as do
        // DA replies and replies to queries the broker never answers.
        let keys = b"\x1b[1;5R\x1b[?1;2c\x1b[?0u\x1bP>|WezTerm 1\x1b\\\x1b[A\x1b[15~\x1b[200~x\x1b[201~\x1bR\x1b";
        assert_eq!(f.filter(keys), keys.to_vec());
        // A DSR and a DA1 were sent to this viewer: exactly one CPR and one DA reply are dropped.
        f.expect(Query::Dsr, b"\x1b[12;40R".to_vec());
        f.expect(Query::Da1, DA1_REPLY.to_vec());
        assert_eq!(f.filter(b"a\x1b[12;40Rb\x1b[?1;2cc\x1b[3;3Rd"), b"abc\x1b[3;3Rd");
        // Split reply across frames is held and dropped as a whole.
        f.expect(Query::Dsr, b"\x1b[12;40R".to_vec());
        assert_eq!(f.filter(b"x\x1b[12;"), b"x");
        assert_eq!(f.filter(b"40Ry"), b"y");
        // Not expected: a split sequence is not held back.
        assert_eq!(f.filter(b"z\x1b[1;"), b"z\x1b[1;");
    }

    #[test]
    fn reply_filter_carries_a_trailing_bare_esc_while_a_reply_is_expected() {
        let mut f = ReplyFilter::default();
        f.expect(Query::Dsr, b"\x1b[12;40R".to_vec());
        // The reply's ESC ends one frame, the rest comes in the next: still dropped whole.
        assert_eq!(f.filter(b"a\x1b"), b"a");
        assert!(f.pending());
        assert_eq!(f.filter(b"[12;40Rb"), b"b");
        // A real Escape key press while a reply is expected: held, then released by flush().
        f.expect(Query::Dsr, b"\x1b[12;40R".to_vec());
        assert_eq!(f.filter(b"\x1b"), b"");
        assert_eq!(f.flush(), b"\x1b");
        assert!(!f.pending());
        // Or released by the next frame when that frame is not a reply.
        assert_eq!(f.filter(b"\x1b"), b"");
        assert_eq!(f.filter(b"x"), b"\x1bx");
    }

    #[test]
    fn a_real_modified_f3_does_not_consume_a_dsr_expectation() {
        let mut f = ReplyFilter::default();
        f.expect(Query::Dsr, b"\x1b[1;1R".to_vec());
        // Ctrl+F3 (ESC[1;5R) is not the broker's reply: it passes and the expectation stays.
        assert_eq!(f.filter(b"\x1b[1;5R"), b"\x1b[1;5R");
        assert_eq!(f.filter(b"\x1b[1;1R"), b"", "the actual reply is still dropped");
        // F3-shaped and byte-equal to the broker's reply: it is the reply.
        f.expect(Query::Dsr, b"\x1b[1;5R".to_vec());
        assert_eq!(f.filter(b"\x1b[1;5R"), b"");
    }

    #[test]
    fn reply_filter_expectations_expire() {
        let mut f = ReplyFilter::default();
        f.expect.push_back((Query::Dsr, Instant::now() - EXPECT_TTL - Duration::from_millis(1), b"\x1b[1;5R".to_vec()));
        assert_eq!(f.filter(b"\x1b[1;5R"), b"\x1b[1;5R", "a stale expectation never eats a key");
        f.expect.push_back((Query::Dsr, Instant::now() - EXPECT_TTL - Duration::from_millis(1), b"\x1b[3;3R".to_vec()));
        assert_eq!(f.filter(b"\x1b"), b"\x1b", "nor holds an ESC back");
    }

    /// A pane in a fake mux: its screen, what was sent, kills.
    struct FakePane {
        screen: Mutex<String>,
        sent: Mutex<Vec<u8>>,
        kills: AtomicUsize,
        alive: AtomicBool,
    }
    impl PaneIo for FakePane {
        fn read(&self) -> Result<String, String> {
            Ok(lock(&self.screen).clone())
        }
        fn send(&self, bytes: &[u8]) -> Result<(), String> {
            lock(&self.sent).extend_from_slice(bytes);
            Ok(())
        }
        fn kill(&self) -> Result<(), String> {
            self.kills.fetch_add(1, Ordering::SeqCst);
            self.alive.store(false, Ordering::SeqCst);
            Ok(())
        }
        fn alive(&self) -> bool {
            self.alive.load(Ordering::SeqCst)
        }
        fn size(&self) -> Option<(u16, u16)> {
            Some((40, 6))
        }
        fn pane(&self) -> u64 {
            501
        }
        fn pid(&self) -> u32 {
            4242
        }
    }

    #[test]
    fn a_mux_pane_reads_writes_ignores_resizes_and_dies_by_kill_pane() {
        let io = Arc::new(FakePane { screen: Mutex::new("one\n\x1b[2mtwo is a long line that is cut at forty columns!!\x1b[0m".into()), sent: Mutex::default(), kills: AtomicUsize::new(0), alive: AtomicBool::new(true) });
        let host = PtyHost::new();
        let proc = host.adopt_pane("cb-mux1", "owner", io.clone()).unwrap();
        assert_eq!((host.pane_of("cb-mux1"), proc.pid(), proc.size()), (Some(501), Some(4242), (40, 6)));
        assert!(wait_for(&proc, "two is a long line"));
        assert!(!proc.capture(6).contains("columns!!"), "cut at the pane width: {}", proc.capture(6));
        *lock(&io.screen) = "changed".into();
        assert!(wait_for(&proc, "changed"));
        proc.write(b"\x1b[200~hi\x1b[201~").unwrap();
        assert_eq!(&*lock(&io.sent), b"\x1b[200~hi\x1b[201~");
        proc.resize(100, 50).unwrap();
        assert_eq!(proc.size(), (40, 6), "WezTerm owns the size");
        assert!(!proc.nudge_redraw());
        // pc-agent stopping leaves it running (re-adopted next start).
        host.kill_all_local();
        assert_eq!((io.kills.load(Ordering::SeqCst), proc.exit_code()), (0, None));
        host.kill("cb-mux1").unwrap();
        assert_eq!(io.kills.load(Ordering::SeqCst), 1);
        assert!(proc.exit_code().is_some() && host.get("cb-mux1").is_none());
    }

    #[test]
    fn keys_and_paste() {
        assert_eq!(key_bytes("Enter"), Some(&b"\r"[..]));
        assert_eq!(key_bytes("BTab"), Some(&b"\x1b[Z"[..]));
        assert_eq!(key_bytes("9"), Some(&b"9"[..]));
        assert_eq!(key_bytes("0"), None);
        assert_eq!(key_bytes("C-d"), None);
        assert_eq!(paste_bytes("a\nb\x1b[201~c"), b"\x1b[200~a\nbc\x1b[201~");
        assert_eq!(paste_bytes("a\r\nb\rc"), b"\x1b[200~a\nb\nc\x1b[201~", "never a CR (Enter under ConPTY)");
    }

    #[test]
    fn names() {
        assert!(valid_name("cb-0a1b2c3d"));
        assert!(!valid_name("CB-1"));
        assert!(!valid_name("a b"));
        assert!(!valid_name(""));
    }

    #[cfg(unix)]
    fn sh(script: &str) -> Spawn {
        Spawn::new(vec!["sh".into(), "-c".into(), script.into()], std::env::temp_dir())
    }
    #[cfg(windows)]
    fn sh(script: &str) -> Spawn {
        Spawn::new(vec!["cmd.exe".into(), "/d".into(), "/c".into(), script.into()], std::env::temp_dir())
    }

    fn wait_for(proc: &PtyProc, needle: &str) -> bool {
        for _ in 0..200 {
            if proc.capture(100).contains(needle) {
                return true;
            }
            std::thread::sleep(Duration::from_millis(25));
        }
        false
    }

    #[test]
    fn echo_exits_and_screen_shows_output() {
        let host = PtyHost::new();
        let proc = host.spawn("ct-echo", "owner-1", sh("echo pty-hello")).unwrap();
        assert!(proc.wait_exit(Duration::from_secs(10)), "child did not exit");
        assert!(wait_for(&proc, "pty-hello"), "screen: {:?}", proc.capture(10));
        assert_eq!(proc.exit_code(), Some(Some(0)));
        let info = &host.sessions()["ct-echo"];
        assert!(info.pane_dead);
        assert_eq!(info.owner, "owner-1");
        assert!(host.spawn("ct-echo", "x", sh("echo")).is_err(), "name reuse");
        host.kill("ct-echo").unwrap();
        assert!(host.get("ct-echo").is_none());
    }

    #[test]
    fn failed_spawn_leaves_nothing_behind() {
        let host = PtyHost::new();
        let spec = Spawn::new(vec!["/definitely/not/a/program".into()], std::env::temp_dir());
        // portable-pty may report a missing program at spawn or as an immediate exit.
        if host.spawn("ct-none", "o", spec).is_err() {
            assert!(host.get("ct-none").is_none());
        }
        host.kill_all();
    }

    #[cfg(unix)]
    #[test]
    fn interactive_round_trip_attach_resize_kill() {
        let host = PtyHost::new();
        // Asks DA1 like claude does, then echoes lines back.
        let proc = host
            .spawn("ct-cat", "o", sh("stty raw -echo; printf 'ready\\033[c'; head -c 3 >/dev/null; echo got-da; exec cat"))
            .unwrap();
        assert!(wait_for(&proc, "got-da"), "DA1 not answered: {:?}", proc.capture(5));
        let (repaint, mut rx, guard) = proc.attach();
        assert!(String::from_utf8_lossy(&repaint).contains("got-da"));
        assert_eq!(proc.viewers(), 1);
        // No query was sent to this viewer since it attached: its CPR-shaped bytes are input.
        guard.write(b"\x1b[3;3Rping\r").unwrap();
        let mut seen = Vec::new();
        let deadline = Instant::now() + Duration::from_secs(5);
        while !String::from_utf8_lossy(&seen).contains("ping") && Instant::now() < deadline {
            if let Ok(chunk) = rx.try_recv() {
                seen.extend_from_slice(&chunk);
            } else {
                std::thread::sleep(Duration::from_millis(20));
            }
        }
        assert!(String::from_utf8_lossy(&seen).contains("3;3Rping"), "{:?}", String::from_utf8_lossy(&seen));
        proc.resize(90, 30).unwrap();
        assert!(proc.resize(0, 30).is_err());
        drop(guard);
        assert_eq!(proc.viewers(), 0);
        host.kill("ct-cat").unwrap();
        assert!(proc.wait_exit(Duration::from_secs(5)));
        assert!(proc.write(b"x").is_err());
        assert_eq!(host.count_prefix("ct-"), 0);
    }

    /// A viewer attached when the program asks DSR gets its reply dropped (the broker answered).
    #[cfg(unix)]
    #[test]
    fn viewer_reply_to_a_broker_answered_query_is_dropped() {
        let host = PtyHost::new();
        let proc = host.spawn("ct-dsr", "o", sh("stty raw -echo; read -r go; printf 'q\\033[6n'; exec cat")).unwrap();
        let (_, mut rx, guard) = proc.attach();
        proc.write(b"go\n").unwrap();
        let mut seen = Vec::new();
        let deadline = Instant::now() + Duration::from_secs(5);
        while !seen.windows(4).any(|w| w == b"\x1b[6n") && Instant::now() < deadline {
            match rx.try_recv() {
                Ok(chunk) => seen.extend_from_slice(&chunk),
                Err(_) => std::thread::sleep(Duration::from_millis(10)),
            }
        }
        assert!(seen.windows(4).any(|w| w == b"\x1b[6n"), "no query seen");
        // The broker's own reply comes back through cat; the viewer's copy must not.
        guard.write(b"\x1b[9;9Rmark\r").unwrap();
        assert!(wait_for(&proc, "mark"));
        let screen = proc.capture(10);
        assert!(!screen.contains("9;9R"), "{screen}");
        host.kill_all();
    }

    /// A DSR is answered with the cursor where the query was, not after the rest of the chunk.
    #[test]
    fn dsr_is_answered_at_its_byte_position() {
        let mut parser = vt100::Parser::new(10, 40, 0);
        let mut r = Responder::default();
        let chunk = b"ab\x1b[6n\r\n\r\nlater";
        let queries = r.scan(chunk);
        let (_, end) = queries[0];
        parser.process(&chunk[..end]);
        assert_eq!(parser.screen().cursor_position(), (0, 2));
    }

    /// One paste job: its Enter can't be separated from it by other input queued meanwhile.
    #[cfg(unix)]
    #[test]
    fn paste_and_enter_are_one_job() {
        let host = PtyHost::new();
        let proc = host.spawn("ct-paste", "o", sh("stty raw -echo; exec cat")).unwrap();
        std::thread::sleep(Duration::from_millis(100));
        let (_, mut rx, _guard) = proc.attach();
        let p = proc.clone();
        let paster = std::thread::spawn(move || p.paste_submit("hello", Duration::from_millis(300)).unwrap());
        std::thread::sleep(Duration::from_millis(100));
        proc.write(b"X").unwrap(); // queued behind the paste job, so after its Enter
        paster.join().unwrap();
        let mut seen = Vec::new();
        let deadline = Instant::now() + Duration::from_secs(5);
        while !seen.contains(&b'X') && Instant::now() < deadline {
            match rx.try_recv() {
                Ok(chunk) => seen.extend_from_slice(&chunk),
                Err(_) => std::thread::sleep(Duration::from_millis(10)),
            }
        }
        let text = String::from_utf8_lossy(&seen).into_owned();
        let enter = text.find("\x1b[201~\r").expect(&text);
        assert!(text.find('X').unwrap() > enter, "{text:?}");
        host.kill_all();
    }

    #[cfg(unix)]
    fn seen_until(rx: &mut broadcast::Receiver<Bytes>, needle: &str, wait: Duration) -> String {
        let mut seen = Vec::new();
        let deadline = Instant::now() + wait;
        while !String::from_utf8_lossy(&seen).contains(needle) && Instant::now() < deadline {
            match rx.try_recv() {
                Ok(chunk) => seen.extend_from_slice(&chunk),
                Err(_) => std::thread::sleep(Duration::from_millis(10)),
            }
        }
        String::from_utf8_lossy(&seen).into_owned()
    }

    /// The writer's admit check refuses a paste unwritten; a seal refuses queued and new input but
    /// lets the close sequence through.
    #[cfg(unix)]
    #[test]
    fn admit_and_seal_refuse_input_unwritten_but_the_close_sequence_passes() {
        let host = PtyHost::new();
        let proc = host.spawn("ct-seal", "o", sh("stty raw -echo; exec cat")).unwrap();
        std::thread::sleep(Duration::from_millis(100));
        let (_, mut rx, _guard) = proc.attach();
        let refused = proc.paste_submit_guarded("nope", Duration::ZERO, first_only(|| Err("a dialog is open".into())));
        assert_eq!(refused, Err(WriteError::Refused("a dialog is open".into())));
        proc.paste_submit_guarded("first", Duration::ZERO, first_only(|| Ok(()))).unwrap();
        // A long job is being written; a second one waits behind it; then the session is sealed.
        let p = proc.clone();
        let long = std::thread::spawn(move || p.paste_submit("long", Duration::from_millis(600)));
        std::thread::sleep(Duration::from_millis(150));
        let p = proc.clone();
        let queued = std::thread::spawn(move || p.paste_submit("queued", Duration::ZERO));
        std::thread::sleep(Duration::from_millis(100));
        proc.seal();
        // The seal is checked again right before the Enter: the paste went in, the Enter did not.
        assert!(matches!(long.join().unwrap(), Err(WriteError::Halted(_))), "sealed during the pause: no Enter");
        assert!(proc.residue(), "the halted paste may still be on the input line");
        assert!(matches!(queued.join().unwrap(), Err(WriteError::Refused(_))), "a queued job never crosses the seal");
        assert!(proc.write(b"late").is_err());
        assert!(proc.write_nowait(b"late").is_err());
        assert!(proc.write_parts_sealed(vec![(b"/exit-early".to_vec(), Duration::ZERO)]).is_err(),
                "no /exit typed behind leftover text");
        proc.clear_residue();
        proc.write_parts_sealed(vec![(b"/exit-marker".to_vec(), Duration::ZERO)]).unwrap();
        let text = seen_until(&mut rx, "/exit-marker", Duration::from_secs(5));
        assert!(text.contains("first") && text.contains("long") && text.contains("/exit-marker"), "{text:?}");
        assert!(!text.contains("/exit-early"), "{text:?}");
        let after_long = &text[text.find("long").unwrap()..text.find("/exit-marker").unwrap()];
        assert!(!after_long.contains('\r'), "no Enter after the halted paste: {after_long:?}");
        assert!(!text.contains("nope") && !text.contains("queued") && !text.contains("late"), "{text:?}");
        host.kill_all();
    }

    /// The guard runs again right before the Enter (after the pause): a dialog that appeared during
    /// the pause stops the job there (Halted, residue set), nothing more is typed. A plan builds
    /// the parts from what the writer sees at that moment.
    #[cfg(unix)]
    #[test]
    fn the_guard_rechecks_right_before_enter_and_a_plan_builds_parts_on_the_writer() {
        let host = PtyHost::new();
        let proc = host.spawn("ct-recheck", "o", sh("stty raw -echo; exec cat")).unwrap();
        std::thread::sleep(Duration::from_millis(100));
        let (_, mut rx, _guard) = proc.attach();
        let dialog = Arc::new(AtomicBool::new(false));
        let (d, steps) = (dialog.clone(), Arc::new(Mutex::new(Vec::new())));
        let seen_steps = steps.clone();
        let guard: Guard = Box::new(move |step| {
            seen_steps.lock().unwrap().push(step);
            if d.load(Ordering::SeqCst) { Err("a dialog is open".into()) } else { Ok(()) }
        });
        let p = proc.clone();
        let job = std::thread::spawn(move || p.paste_submit_guarded("typed", Duration::from_millis(300), guard));
        std::thread::sleep(Duration::from_millis(120));
        dialog.store(true, Ordering::SeqCst); // the dialog opens during the pause
        assert_eq!(job.join().unwrap(), Err(WriteError::Halted("a dialog is open".into())));
        assert_eq!(*steps.lock().unwrap(), vec![0, 1], "checked before the paste and before the Enter");
        assert!(proc.residue());
        let planned = proc.write_planned(Box::new(|| Ok(vec![(b"PLANNED".to_vec(), Duration::ZERO)])), first_only(|| Ok(())));
        assert_eq!(planned, Ok(()));
        let refused = proc.write_planned(Box::new(|| Err("stale".into())), first_only(|| Ok(())));
        assert_eq!(refused, Err(WriteError::Refused("stale".into())));
        let text = seen_until(&mut rx, "PLANNED", Duration::from_secs(5));
        assert!(text.contains("typed") && !text.contains('\r'), "{text:?}");
        host.kill_all();
    }

    /// Unprivileged input can fill the queue only up to the reserve: broker replies still fit.
    #[cfg(unix)]
    #[test]
    fn a_full_input_queue_keeps_room_for_broker_replies() {
        let host = PtyHost::new();
        let proc = host.spawn("ct-full", "o", sh("stty raw -echo; sleep 30")).unwrap();
        let big = vec![b'a'; 1 << 20];
        let p = proc.clone();
        let stuck = std::thread::spawn(move || p.write(&big));
        std::thread::sleep(Duration::from_millis(300));
        let mut accepted = 0;
        while proc.write_nowait(b"k").is_ok() {
            accepted += 1;
            assert!(accepted <= INPUT_QUEUE, "never refused");
        }
        assert_eq!(accepted, INPUT_QUEUE - RESERVED);
        assert!(proc.enqueue(vec![(DA1_REPLY.to_vec(), Duration::ZERO)], None, true, false).is_ok(), "a reply still fits");
        host.kill_all();
        let _ = stuck.join();
    }

    #[test]
    fn a_timed_out_job_is_refused_only_if_it_never_started() {
        let (_tx, rx) = mpsc::sync_channel(1);
        let state = Arc::new(AtomicU8::new(QUEUED));
        let w = Waiter { rx, state: state.clone() };
        assert!(matches!(w.wait(Some(Duration::ZERO)), Err(WriteError::Refused(_))));
        assert_eq!(state.load(Ordering::SeqCst), CANCELLED, "the writer will skip it");
        let (_tx, rx) = mpsc::sync_channel(1);
        let w = Waiter { rx, state: Arc::new(AtomicU8::new(STARTED)) };
        assert!(matches!(w.wait(Some(Duration::ZERO)), Err(WriteError::Failed(_))), "its bytes may still go in");
        // The writer dropped a started job without a verdict: not "never written".
        let (tx, rx) = mpsc::sync_channel::<Result<(), WriteError>>(1);
        drop(tx);
        let w = Waiter { rx, state: Arc::new(AtomicU8::new(STARTED)) };
        assert!(matches!(w.wait(None), Err(WriteError::Failed(_))));
    }

    /// Resizing never holds a lock a kill needs: the console is used outside the registry lock.
    #[cfg(unix)]
    #[test]
    fn resize_during_kill_and_after_close_is_harmless() {
        let host = PtyHost::new();
        let proc = host.spawn("ct-rs", "o", sh("exec cat")).unwrap();
        let p = proc.clone();
        let resizer = std::thread::spawn(move || {
            for i in 0..200u16 {
                let _ = p.resize(40 + i % 50, 20);
            }
        });
        host.kill("ct-rs").unwrap();
        resizer.join().unwrap();
        assert_eq!(proc.resize(80, 24), Ok(()), "a closed console resizes the model only");
    }

    /// the user 2026-11-22: a redraw nudge makes the child see a width change (SIGWINCH here; Claude
    /// redraws on it) and leaves console and model at the size they had; at most one per
    /// NUDGE_EVERY; it never undoes a resize someone made meanwhile.
    #[cfg(unix)]
    #[test]
    fn a_redraw_nudge_goes_one_column_wider_and_back() {
        let host = PtyHost::new();
        let proc = host.spawn("ct-nudge", "o", sh("trap 'stty size' WINCH; while :; do sleep 0.05; done")).unwrap();
        proc.resize(90, 30).unwrap();
        std::thread::sleep(Duration::from_millis(100));
        assert!(proc.nudge_redraw());
        assert!(!proc.nudge_redraw(), "one per NUDGE_EVERY");
        let back = (0..150).any(|_| {
            std::thread::sleep(Duration::from_millis(20));
            proc.capture(30).contains("30 91") && proc.capture(30).trim_end().ends_with("30 90") && !proc.resizing() && !proc.nudging()
        });
        assert!(back, "the child saw 91 columns, then 90 again: {}", proc.capture(30));
        assert_eq!(proc.size(), (90, 30));
        // Someone resizes while a nudge waits for the wider redraw: it stays at their size.
        *lock(&proc.nudged_at) = 0.0;
        assert!(proc.nudge_redraw());
        std::thread::sleep(Duration::from_millis(30));
        proc.resize(70, 25).unwrap();
        std::thread::sleep(NUDGE_STEP + Duration::from_millis(400));
        assert_eq!(proc.size(), (70, 25), "a resize made meanwhile is kept");
        host.kill("ct-nudge").unwrap();
    }

    /// A PC window resized right after it attached: its redraw goes out even when a nudge just used
    /// the NUDGE_EVERY budget, and leaves that budget alone.
    #[cfg(unix)]
    #[test]
    fn redraw_now_ignores_the_nudge_budget() {
        let host = PtyHost::new();
        let proc = host.spawn("ct-redraw-now", "o", sh("trap 'stty size' WINCH; while :; do sleep 0.05; done")).unwrap();
        proc.resize(90, 30).unwrap();
        std::thread::sleep(Duration::from_millis(100));
        assert!(proc.nudge_redraw());
        // The nudge's own thread ended (revert done) and the child answered both of its steps: not
        // just any line "30 90" (the resize above can write one too).
        assert!((0..150).any(|_| {
            std::thread::sleep(Duration::from_millis(20));
            !proc.nudging() && !proc.resizing() && proc.capture(30).trim_end().ends_with("30 91\n30 90")
        }), "{}", proc.capture(30));
        let budget = *lock(&proc.nudged_at);
        assert!(!proc.nudge_redraw(), "budget used");
        assert_eq!(proc.redraw_now(), Redraw::Started, "the early-resize redraw still goes out");
        let back = (0..150).any(|_| {
            std::thread::sleep(Duration::from_millis(20));
            let shown = proc.capture(30);
            !proc.nudging() && !proc.resizing() && shown.matches("30 91").count() >= 2 && shown.trim_end().ends_with("30 91\n30 90")
        });
        assert!(back, "the child saw 91 columns again, then 90: {}", proc.capture(30));
        assert_eq!(*lock(&proc.nudged_at), budget, "redraw_now does not use up the budget");
        host.kill("ct-redraw-now").unwrap();
    }

    /// Review K P2: an early-resize redraw that comes while a nudge is still out (between its widen
    /// and its revert) waits for it: it never reads the nudge's wider size as the size to go back
    /// to, which left the console a column wider than the PC window.
    #[cfg(unix)]
    #[test]
    fn a_redraw_never_overlaps_a_nudge_in_flight() {
        let host = PtyHost::new();
        let proc = host.spawn("ct-nudge-overlap", "o", sh("exec cat")).unwrap();
        proc.resize(90, 30).unwrap();
        assert!(proc.nudge_redraw());
        assert!((0..200).any(|_| {
            std::thread::sleep(Duration::from_millis(10));
            proc.size() == (91, 30) && !proc.resizing()
        }), "the nudge widened: {:?}", proc.size());
        assert_eq!(proc.redraw_now(), Redraw::Busy, "the redraw waits for the nudge out");
        assert!(proc.nudging());
        std::thread::sleep(NUDGE_STEP * 2 + Duration::from_millis(800));
        assert!(!proc.resizing() && !proc.nudging());
        assert_eq!(proc.size(), (90, 30), "back at the PC window's size");
        // Once the nudge ended, the redraw goes out, and it too comes back to the PC window's size.
        assert_eq!(proc.redraw_now(), Redraw::Started);
        assert!((0..300).any(|_| {
            std::thread::sleep(Duration::from_millis(10));
            !proc.nudging()
        }));
        assert_eq!(proc.size(), (90, 30));
        host.kill("ct-nudge-overlap").unwrap();
    }

    /// Review J P2: a viewer resize that lands between the nudge reading the size and widening,
    /// or between its check and the revert, is kept (the nudge's resizes apply only if the model
    /// still has the size they expect, checked under the resize lock).
    #[cfg(unix)]
    #[test]
    fn a_redraw_nudge_never_overwrites_a_resize_in_its_gaps() {
        let host = PtyHost::new();
        let proc = host.spawn("ct-nudge-gap", "o", sh("exec cat")).unwrap();
        proc.resize(90, 30).unwrap();
        // Widen gap: the nudge thread waits for the resize lock while a resize finishes.
        {
            let _held = lock(&proc.resizing);
            assert!(proc.nudge_redraw());
            std::thread::sleep(Duration::from_millis(80));
            lock(&proc.screen).set_size(25, 70);
        }
        std::thread::sleep(NUDGE_STEP + Duration::from_millis(500));
        assert_eq!(proc.size(), (70, 25), "the widen did not overwrite the viewer's size");
        // Revert gap: the revert is held up before it changes anything while a resize finishes.
        *lock(&proc.nudged_at) = 0.0;
        proc.pause_resize(70);
        assert!(proc.nudge_redraw());
        assert!((0..200).any(|_| {
            std::thread::sleep(Duration::from_millis(10));
            proc.size() == (71, 25) && !proc.resizing()
        }), "the nudge widened: {:?}", proc.size());
        assert!((0..400).any(|_| {
            std::thread::sleep(Duration::from_millis(5));
            proc.resizing()
        }), "the revert started");
        lock(&proc.screen).set_size(20, 60);
        assert!((0..200).any(|_| {
            std::thread::sleep(Duration::from_millis(10));
            !proc.resizing()
        }));
        assert_eq!(proc.size(), (60, 20), "the revert did not overwrite the viewer's size");
        host.kill("ct-nudge-gap").unwrap();
    }

    /// Round-3 P2: concurrent resizes are serialized, so the model ends at the size the console
    /// (and so the child) last got. The child reports its size with `stty size`.
    #[cfg(unix)]
    #[test]
    fn concurrent_resizes_leave_model_and_console_at_one_size() {
        let host = PtyHost::new();
        let proc = host.spawn("ct-rsz", "o", sh("while read l; do stty size; done")).unwrap();
        // A slow console call for the first resize; a second resize arrives meanwhile.
        proc.resize_pause.store(111, Ordering::SeqCst);
        let p = proc.clone();
        let slow = std::thread::spawn(move || p.resize(111, 33));
        std::thread::sleep(Duration::from_millis(80));
        assert!(proc.resizing(), "a prompt answer sees the resize in progress");
        proc.resize(77, 22).unwrap();
        slow.join().unwrap().unwrap();
        let (rows, cols) = lock(&proc.screen).screen().size();
        assert_eq!((rows, cols), (22, 77), "the later resize wins in the model");
        proc.write_parts(vec![(b"go\r".to_vec(), Duration::ZERO)]).unwrap();
        assert!(wait_for(&proc, "22 77"), "the console agrees: {:?}", proc.capture(5));
        assert!(!proc.resizing());
        host.kill("ct-rsz").unwrap();
    }

    /// Round 4: the model follows the size the console took. A refused resize leaves the model
    /// (and so the parser) as it was; after a resize the screen is not current until Claude has
    /// drawn at the new size.
    #[cfg(unix)]
    #[test]
    fn a_failed_resize_leaves_the_model_and_frames_gate_typing() {
        let host = PtyHost::new();
        let proc = host.spawn("ct-rsf", "o", sh("while read l; do stty size; done")).unwrap();
        let before = lock(&proc.screen).screen().size();
        proc.fail_resize.store(true, Ordering::SeqCst);
        assert!(proc.resize(91, 31).is_err());
        assert_eq!(lock(&proc.screen).screen().size(), before, "the model kept the size the console has");
        assert!(proc.frame_current(), "nothing changed, the frame is still current");
        proc.fail_resize.store(false, Ordering::SeqCst);
        proc.resize(92, 32).unwrap();
        assert_eq!(lock(&proc.screen).screen().size(), (32, 92));
        assert!(!proc.frame_current(), "no frame drawn at the new size yet");
        proc.write_parts(vec![(b"go\r".to_vec(), Duration::ZERO)]).unwrap();
        assert!(wait_for(&proc, "32 92"));
        std::thread::sleep(Duration::from_millis(200));
        assert!(proc.frame_current(), "a frame at the new size arrived");
        host.kill("ct-rsf").unwrap();
    }

    /// Round 4: only typed text sets the residue when halted; a halted key plan does not.
    #[cfg(unix)]
    #[test]
    fn a_halted_key_plan_leaves_no_residue() {
        let host = PtyHost::new();
        let proc = host.spawn("ct-kres", "o", sh("exec cat")).unwrap();
        let guard: Guard = Box::new(|step| if step == 0 { Ok(()) } else { Err("moved".into()) });
        let r = proc.write_parts_guarded_wait(vec![(b"\x1b[B".to_vec(), Duration::ZERO), (b"\r".to_vec(), Duration::ZERO)], guard);
        assert!(matches!(r, Err(WriteError::Halted(_))), "{r:?}");
        assert!(!proc.residue(), "keys are not a draft on the input line");
        host.kill("ct-kres").unwrap();
    }

    /// The reader keeps draining while input is stuck: a child that never reads stdin and floods
    /// output still exits and is killed promptly, and a stuck write times out instead of hanging.
    #[cfg(unix)]
    #[test]
    fn stuck_input_never_blocks_output_or_kill() {
        let host = PtyHost::new();
        let proc = host.spawn("ct-stuck", "o", sh("stty raw -echo; while :; do printf 'xxxxxxxxxxxxxxxx\\033[6n'; done")).unwrap();
        let big = vec![b'a'; 1 << 20];
        let p = proc.clone();
        let writer = std::thread::spawn(move || p.write(&big));
        std::thread::sleep(Duration::from_millis(300));
        let started = Instant::now();
        host.kill("ct-stuck").unwrap();
        assert!(started.elapsed() < KILL_WAIT, "kill took {:?}", started.elapsed());
        assert!(writer.join().unwrap().is_err() || proc.exit_code().is_some());
    }

    /// Closing kills the whole tree: a grandchild started in the background dies too.
    #[cfg(unix)]
    #[test]
    fn kill_takes_the_whole_process_tree() {
        let dir = tempfile::tempdir().unwrap();
        let pidfile = dir.path().join("child.pid");
        let host = PtyHost::new();
        let script = format!("sleep 300 & echo $! > {}; exec cat", pidfile.display());
        let proc = host.spawn("ct-tree", "o", sh(&script)).unwrap();
        let mut pid = None;
        for _ in 0..200 {
            if let Some(p) = std::fs::read_to_string(&pidfile).ok().and_then(|s| s.trim().parse::<i32>().ok()) {
                pid = Some(p);
                break;
            }
            std::thread::sleep(Duration::from_millis(20));
        }
        let pid = pid.expect("grandchild pid");
        host.kill("ct-tree").unwrap();
        assert!(proc.exit_code().is_some());
        let gone = (0..100).any(|_| {
            std::thread::sleep(Duration::from_millis(20));
            // SAFETY: signal 0 only checks existence; a zombie counts as gone below.
            let alive = unsafe { libc::kill(pid, 0) } == 0;
            let zombie = std::fs::read_to_string(format!("/proc/{pid}/stat")).map(|s| s.contains(") Z ")).unwrap_or(true);
            !alive || zombie
        });
        assert!(gone, "grandchild {pid} survived the kill");
    }

    /// Windows: the job takes the tree down — a grandchild started by cmd dies with it.
    #[cfg(windows)]
    #[test]
    fn kill_takes_the_whole_process_tree() {
        use windows::Win32::System::Diagnostics::ToolHelp::{
            CreateToolhelp32Snapshot, PROCESSENTRY32W, Process32FirstW, Process32NextW, TH32CS_SNAPPROCESS,
        };
        fn children(parent: u32) -> Vec<u32> {
            let mut out = Vec::new();
            unsafe {
                let Ok(snap) = CreateToolhelp32Snapshot(TH32CS_SNAPPROCESS, 0) else { return out };
                let mut entry = PROCESSENTRY32W { dwSize: std::mem::size_of::<PROCESSENTRY32W>() as u32, ..Default::default() };
                if Process32FirstW(snap, &mut entry).is_ok() {
                    loop {
                        if entry.th32ParentProcessID == parent {
                            out.push(entry.th32ProcessID);
                        }
                        if Process32NextW(snap, &mut entry).is_err() {
                            break;
                        }
                    }
                }
                let _ = windows::Win32::Foundation::CloseHandle(snap);
            }
            out
        }
        let host = PtyHost::new();
        let proc = host
            .spawn("ct-tree", "o", Spawn::new(vec!["cmd.exe".into(), "/d".into(), "/q".into(), "/k".into(), "start /b ping -n 300 127.0.0.1 >nul".into()], std::env::temp_dir()))
            .unwrap();
        let root = proc.pid().unwrap();
        let mut kids = Vec::new();
        for _ in 0..100 {
            kids = children(root);
            if !kids.is_empty() {
                break;
            }
            std::thread::sleep(Duration::from_millis(50));
        }
        assert!(!kids.is_empty(), "no grandchild seen");
        host.kill("ct-tree").unwrap();
        std::thread::sleep(Duration::from_millis(500));
        let still: Vec<u32> = kids.iter().copied().filter(|k| {
            use windows::Win32::System::Threading::{OpenProcess, PROCESS_QUERY_LIMITED_INFORMATION, GetExitCodeProcess};
            unsafe {
                match OpenProcess(PROCESS_QUERY_LIMITED_INFORMATION, false, *k) {
                    Ok(h) => {
                        let mut code = 0u32;
                        let running = GetExitCodeProcess(h, &mut code).is_ok() && code == 259;
                        let _ = windows::Win32::Foundation::CloseHandle(h);
                        running
                    }
                    Err(_) => false,
                }
            }
        }).collect();
        assert!(still.is_empty(), "grandchildren survived: {still:?}");
    }

    // ---- Windows: the ConPTY console host lives and dies with the session (F6)

    #[cfg(windows)]
    fn open_waitable(pid: u32) -> std::os::windows::io::OwnedHandle {
        use std::os::windows::io::FromRawHandle;
        use windows::Win32::Foundation::BOOL;
        use windows::Win32::System::Threading::*;
        // SAFETY: plain Win32 call; the handle is owned right away.
        unsafe {
            let h = OpenProcess(PROCESS_SYNCHRONIZE | PROCESS_QUERY_LIMITED_INFORMATION, BOOL(0), pid)
                .unwrap_or_else(|e| panic!("open {pid}: {e}"));
            std::os::windows::io::OwnedHandle::from_raw_handle(h.0)
        }
    }

    #[cfg(windows)]
    fn exits_within(h: &std::os::windows::io::OwnedHandle, wait: Duration) -> bool {
        use std::os::windows::io::AsRawHandle;
        use windows::Win32::Foundation::{HANDLE, WAIT_OBJECT_0};
        // SAFETY: a process handle we own.
        unsafe { windows::Win32::System::Threading::WaitForSingleObject(HANDLE(h.as_raw_handle()), wait.as_millis() as u32) == WAIT_OBJECT_0 }
    }

    #[cfg(windows)]
    fn terminate(pid: u32) {
        use std::os::windows::io::{AsRawHandle, FromRawHandle, OwnedHandle};
        use windows::Win32::Foundation::{BOOL, HANDLE};
        use windows::Win32::System::Threading::*;
        // SAFETY: plain Win32 calls; the handle is owned right away.
        unsafe {
            if let Ok(h) = OpenProcess(PROCESS_TERMINATE, BOOL(0), pid) {
                let h = OwnedHandle::from_raw_handle(h.0);
                let _ = TerminateProcess(HANDLE(h.as_raw_handle()), 1);
            }
        }
    }

    /// Freeze every thread of `pid`: a console host that can no longer notice its pipes closing,
    /// the way the F6 orphan outlived pc-agent. Only a kill ends it.
    #[cfg(windows)]
    fn freeze(pid: u32) {
        use std::os::windows::io::{AsRawHandle, FromRawHandle, OwnedHandle};
        use windows::Win32::Foundation::{BOOL, HANDLE};
        use windows::Win32::System::Diagnostics::ToolHelp::*;
        use windows::Win32::System::Threading::*;
        // SAFETY: plain Win32 calls; every handle is owned right away, the entry is sized.
        unsafe {
            let snap = OwnedHandle::from_raw_handle(CreateToolhelp32Snapshot(TH32CS_SNAPTHREAD, 0).unwrap().0);
            let snap = HANDLE(snap.as_raw_handle());
            let mut entry = THREADENTRY32 { dwSize: std::mem::size_of::<THREADENTRY32>() as u32, ..Default::default() };
            let mut frozen = 0;
            let mut more = Thread32First(snap, &mut entry).is_ok();
            while more {
                if entry.th32OwnerProcessID == pid {
                    if let Ok(t) = OpenThread(THREAD_SUSPEND_RESUME, BOOL(0), entry.th32ThreadID) {
                        let t = OwnedHandle::from_raw_handle(t.0);
                        if SuspendThread(HANDLE(t.as_raw_handle())) != u32::MAX {
                            frozen += 1;
                        }
                    }
                }
                more = Thread32Next(snap, &mut entry).is_ok();
            }
            assert!(frozen > 0, "could not freeze {pid}");
        }
    }

    #[cfg(windows)]
    #[test]
    fn the_console_host_is_in_the_session_job_and_dies_with_a_kill() {
        use std::os::windows::io::AsRawHandle;
        use windows::Win32::Foundation::{BOOL, HANDLE};
        let host = PtyHost::new();
        let proc = host.spawn("ct-host", "o", sh("ping -n 60 127.0.0.1 > nul")).unwrap();
        assert_eq!(proc.console_hosts().len(), 1, "console hosts: {:?}", proc.console_hosts());
        let conhost = open_waitable(proc.console_hosts()[0]);
        let child = open_waitable(proc.pid().unwrap());
        let mut inside = BOOL(0);
        // SAFETY: handles we own.
        unsafe {
            windows::Win32::System::JobObjects::IsProcessInJob(HANDLE(conhost.as_raw_handle()), proc.tree.handle(), &mut inside)
        }
        .unwrap();
        assert!(inside.as_bool(), "the console host is not in the session job");
        host.kill("ct-host").unwrap();
        assert!(exits_within(&child, Duration::from_secs(5)), "child survived the kill");
        assert!(exits_within(&conhost, Duration::from_secs(5)), "console host survived the kill");
    }

    #[cfg(windows)]
    #[test]
    fn a_natural_exit_closes_the_console_host_and_keeps_the_last_output() {
        let host = PtyHost::new();
        let proc = host.spawn("ct-bye", "o", sh("echo last-words")).unwrap();
        let conhost = open_waitable(proc.console_hosts()[0]);
        assert!(proc.wait_exit(Duration::from_secs(10)));
        assert!(exits_within(&conhost, Duration::from_secs(5)), "console host outlived its program");
        assert!(wait_for(&proc, "last-words"), "screen: {:?}", proc.capture(10));
        host.kill("ct-bye").unwrap();
    }

    /// Run by `a_killed_agent_takes_every_console_host_and_tree_with_it` in a child process that
    /// stands in for pc-agent: starts two terminals, then a plain child the way pc-agent starts its
    /// viewer window (std `Command`, handles inherited), prints the PIDs and waits to be killed.
    #[cfg(windows)]
    #[test]
    #[ignore = "helper: run by a_killed_agent_takes_every_console_host_and_tree_with_it"]
    fn crash_helper() {
        let Ok(mode) = std::env::var("PTY_CRASH_HELPER") else { return };
        if mode == "session-job-only" {
            super::win::NO_AGENT_JOB.store(true, Ordering::SeqCst);
        }
        let host = PtyHost::new();
        let mut pids = Vec::new();
        for name in ["ct-crash-a", "ct-crash-b"] {
            let proc = host.spawn(name, "o", sh("ping -n 120 127.0.0.1 > nul")).unwrap();
            assert_eq!(proc.console_hosts().len(), 1);
            pids.push(proc.console_hosts()[0]);
            pids.push(proc.pid().unwrap());
        }
        if mode == "both" {
            assert!(super::win::contain_agent(), "agent job");
        }
        let plain = std::process::Command::new("ping").args(["-n", "120", "127.0.0.1"]).stdout(std::process::Stdio::null()).spawn().unwrap();
        let line: Vec<String> = pids.iter().map(u32::to_string).collect();
        println!("PIDS {} PLAIN {}", line.join(" "), plain.id());
        std::thread::sleep(Duration::from_secs(120));
    }

    #[cfg(windows)]
    #[test]
    fn a_killed_agent_takes_every_console_host_and_tree_with_it() {
        use std::io::BufRead;
        for mode in ["session-job-only", "both"] {
            for round in 0..3 {
                let mut helper = std::process::Command::new(std::env::current_exe().unwrap())
                    .args(["--exact", "cbox::pty::tests::crash_helper", "--ignored", "--nocapture", "--test-threads=1"])
                    .env("PTY_CRASH_HELPER", mode)
                    .stdout(std::process::Stdio::piped())
                    .stderr(std::process::Stdio::null())
                    .spawn()
                    .unwrap();
                let mut lines = std::io::BufReader::new(helper.stdout.take().unwrap()).lines();
                let (pids, plain): (Vec<u32>, u32) = loop {
                    let Some(Ok(line)) = lines.next() else {
                        let _ = helper.kill();
                        panic!("{mode} #{round}: the helper ended without PIDs");
                    };
                    // With one test thread the harness prints "test name ... " on the same line.
                    if let Some((_, rest)) = line.split_once("PIDS ") {
                        let (pids, plain) = rest.split_once(" PLAIN ").unwrap();
                        break (pids.split(' ').map(|p| p.parse().unwrap()).collect(), plain.trim().parse().unwrap());
                    }
                };
                assert_eq!(pids.len(), 4, "{mode}: {pids:?}");
                let handles: Vec<_> = pids.iter().map(|p| (*p, open_waitable(*p))).collect();
                let plain_handle = open_waitable(plain);
                // pids = [host a, child a, host b, child b]; host b stays able to exit on its own.
                freeze(pids[0]);
                helper.kill().unwrap(); // TerminateProcess: a crash, nothing of ours runs
                let _ = helper.wait();
                let left: Vec<u32> =
                    handles.iter().filter(|(_, h)| !exits_within(h, Duration::from_secs(10))).map(|(p, _)| *p).collect();
                // Only the agent job contains the plain child; without it, it outlives the helper
                // (holding whatever it inherited) and is cleaned up here.
                let plain_left = !exits_within(&plain_handle, Duration::from_secs(if mode == "both" { 10 } else { 0 }));
                for pid in left.iter().copied().chain(plain_left.then_some(plain)) {
                    terminate(pid);
                }
                assert!(left.is_empty(), "{mode} #{round}: survived the agent: {left:?} of {pids:?}");
                assert!(!(mode == "both" && plain_left), "{mode} #{round}: the plain child survived the agent");
            }
        }
    }
}
