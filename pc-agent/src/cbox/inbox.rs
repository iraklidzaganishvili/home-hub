//! Claude Code's cross-session inbox client: post a message into a running session's named pipe.
//!
//! Wire format (spike/PROTOCOL.md §1): one connection, UTF-8 NDJSON, an auth line first, then one
//! `user` line. The server never answers, so a post that went out is confirmed only by the session's
//! transcript (a `queue-operation` enqueue record with the exact text). The bytes are built in
//! [`frame_auth`] / [`frame_user`] and nowhere else.
//!
//! Errors say whether the message can have arrived: [`PostError::Unsent`] = surely not (bad name,
//! connect refused, nothing of the message written), so typing it instead is safe;
//! [`PostError::Unknown`] = the message line may have gone out, so only the transcript may decide and
//! it must never be posted or typed again automatically.

use std::time::Duration;

#[derive(Clone, Debug, PartialEq)]
pub enum PostError {
    /// Surely not delivered: connect/auth/name refused before any message byte was written.
    Unsent(String),
    /// Bytes may have gone: let the transcript decide.
    Unknown(String),
}

impl std::fmt::Display for PostError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            PostError::Unsent(e) => write!(f, "unsent: {e}"),
            PostError::Unknown(e) => write!(f, "unknown: {e}"),
        }
    }
}

pub trait Inbox: Send + Sync {
    /// Post `text` to the session behind `socket`. `msg_id` = pc-agent's client id for the message.
    fn post(&self, socket: &str, token: &str, session_id: &str, text: &str, msg_id: &str) -> Result<(), PostError>;

    /// Client-specific checks that a live hook record may be posted to (the real unix client:
    /// [`unix_target_ok`]). Fakes accept every record.
    fn target_ok(&self, _record: &super::registry::HookRecord) -> bool {
        true
    }
}

/// No inbox: every post is `Unsent`, so the caller types as before.
pub struct NoInbox;

impl Inbox for NoInbox {
    fn post(&self, _: &str, _: &str, _: &str, _: &str, _: &str) -> Result<(), PostError> {
        Err(PostError::Unsent("inbox off".into()))
    }
}

/// What a chat manager needs to post: the client, the hook records and the process table that
/// proves a record's claude is still the same process. Absent = every message is typed (today).
#[derive(Clone)]
pub struct InboxLink {
    pub inbox: std::sync::Arc<dyn Inbox>,
    pub registry: std::sync::Arc<super::registry::HookRegistry>,
    pub procs: std::sync::Arc<dyn super::pidfile::ProcTable + Send + Sync>,
}

impl InboxLink {
    /// The real thing: the pipe client over `registry`, with this machine's process table.
    pub fn system(registry: std::sync::Arc<super::registry::HookRegistry>) -> Self {
        Self { inbox: std::sync::Arc::new(PipeInbox::default()), registry, procs: std::sync::Arc::new(super::pidfile::SystemProcs) }
    }

    /// The live, postable record of session `sid`. `chat`: the phone chat it must belong to when the
    /// record names one (a record of another phone chat is never used).
    pub fn target(&self, sid: &str, chat: Option<&str>) -> Option<super::registry::HookRecord> {
        let r = self.registry.by_session(sid, &*self.procs)?;
        r.postable()?;
        if !self.inbox.target_ok(&r) {
            return None;
        }
        match (chat, r.chat_id.as_deref()) {
            (Some(want), Some(have)) if want != have => None,
            _ => Some(r),
        }
    }

    pub fn post_to(&self, r: &super::registry::HookRecord, text: &str, msg_id: &str) -> Result<(), PostError> {
        let (socket, token) = r.postable().ok_or_else(|| PostError::Unsent("no socket".into()))?;
        self.inbox.post(socket, token, &r.session_id, text, msg_id)
    }
}

/// Unix: the record's socket is named for the record's own claude pid, and that pid's pid file
/// (`<config dir>/sessions/<pid>.json`) names the same socket in `messagingSocketPath`.
#[cfg(target_os = "linux")]
fn unix_target_ok(r: &super::registry::HookRecord) -> bool {
    let Some(sock) = r.socket.as_deref() else { return false };
    if socket_name_pid(sock) != Some(r.pid) {
        return false;
    }
    let config_dir = match r.config_dir.as_deref().filter(|d| !d.is_empty()) {
        Some(d) => std::path::PathBuf::from(d),
        None => match std::env::var_os("HOME") {
            Some(h) => std::path::PathBuf::from(h).join(".claude"),
            None => return false,
        },
    };
    pidfile_socket(&config_dir, r.pid).as_deref() == Some(sock)
}

/// `messagingSocketPath` of `<config_dir>/sessions/<pid>.json`, only when that file's `pid` is `pid`.
#[cfg(target_os = "linux")]
fn pidfile_socket(config_dir: &std::path::Path, pid: u32) -> Option<String> {
    let f = config_dir.join("sessions").join(format!("{pid}.json"));
    if std::fs::metadata(&f).ok()?.len() > 64 * 1024 {
        return None;
    }
    let v: serde_json::Value = serde_json::from_str(&std::fs::read_to_string(&f).ok()?).ok()?;
    if v["pid"].as_u64() != Some(u64::from(pid)) {
        return None;
    }
    v["messagingSocketPath"].as_str().map(str::to_owned)
}

/// WP-B: Claude took the inbox message `text` (AMENDMENTS #4): its transcript has a
/// `queue-operation` "enqueue" record with exactly that content after byte `from`. Claude writes it
/// the moment the message arrives, idle or mid-turn (the user record, or mid-turn a `queued_command`
/// attachment, comes only when Claude takes it). The content is the text as posted: bare, or in
/// the `cross-session-message` wrapper [`frame_content`] builds (measured in 2.1.337 transcripts:
/// the enqueue `content` is the whole wrapper), so both count.
pub fn enqueue_recorded(path: &std::path::Path, from: u64, text: &str) -> bool {
    use std::io::{Read, Seek, SeekFrom};
    let Ok(mut f) = std::fs::File::open(path) else { return false };
    if f.seek(SeekFrom::Start(from)).is_err() {
        return false;
    }
    let mut buf = Vec::new();
    if f.take(8 << 20).read_to_end(&mut buf).is_err() {
        return false;
    }
    let forms = [text.to_owned()];
    String::from_utf8_lossy(&buf)
        .lines()
        .filter(|l| l.contains("\"queue-operation\""))
        .filter_map(|l| serde_json::from_str::<serde_json::Value>(l).ok())
        .any(|e| {
            e["type"] == "queue-operation"
                && e["operation"] == "enqueue"
                && e["content"].as_str().is_some_and(|c| forms.iter().any(|f| f == c))
        })
}

/// The sender name Claude shows as `origin.from`; the global SessionStart hook tells Claude that
/// messages from it are the user's own.
pub const FROM: &str = "pc-agent";

/// `\\.\pipe\LOCAL\cc-msg-<32 lowercase hex>` (Claude's own check is
/// `^\\\\.\\pipe\\LOCAL\\cc-msg-[0-9a-f]{32}$`).
pub fn valid_pipe_name(name: &str) -> bool {
    let Some(hex) = name.strip_prefix(r"\\.\pipe\LOCAL\cc-msg-") else { return false };
    hex.len() == 32 && hex.bytes().all(|b| matches!(b, b'0'..=b'9' | b'a'..=b'f'))
}

pub fn frame_auth(token: &str) -> Vec<u8> {
    let mut line = serde_json::to_vec(&serde_json::json!({"type": "auth", "token": token})).unwrap_or_default();
    line.push(b'\n');
    line
}

pub fn frame_user(text: &str, msg_id: &str) -> Vec<u8> {
    let mut line = serde_json::to_vec(&serde_json::json!({
        "type": "user",
        "message": {"role": "user", "content": text},
        "from": FROM,
        "msg_id": msg_id,
    }))
    .unwrap_or_default();
    line.push(b'\n');
    line
}

/// Checks done before any connect.
#[cfg_attr(target_os = "linux", allow(dead_code))]
fn precheck(socket: &str, token: &str, text: &str) -> Result<(), PostError> {
    if !valid_pipe_name(socket) {
        return Err(PostError::Unsent("bad_pipe_name".into()));
    }
    precheck_msg(token, text)
}

fn precheck_msg(token: &str, text: &str) -> Result<(), PostError> {
    if token.is_empty() || token.chars().any(char::is_control) {
        return Err(PostError::Unsent("bad_token".into()));
    }
    if text.trim().is_empty() {
        return Err(PostError::Unsent("empty_text".into()));
    }
    Ok(())
}

/// The pid in a `<digits>.sock` file name (no leading zero); None for any other name.
#[cfg(unix)]
fn socket_name_pid(path: &str) -> Option<u32> {
    let digits = std::path::Path::new(path).file_name()?.to_str()?.strip_suffix(".sock")?;
    if digits.is_empty() || digits.starts_with('0') || !digits.bytes().all(|b| b.is_ascii_digit()) {
        return None;
    }
    digits.parse().ok()
}

/// Claude's message socket, checked before any connect: an absolute path with only plain
/// components, file `<pid>.sock` that is a socket owned by us, in a dir named `cc-socks` owned by
/// us with mode 0700 (neither followed through a symlink). Returns the pid in the name.
#[cfg(unix)]
pub fn valid_socket_path(path: &str) -> Option<u32> {
    use std::os::unix::fs::{FileTypeExt, MetadataExt};
    use std::path::Component;
    let p = std::path::Path::new(path);
    if !p.is_absolute() || !p.components().all(|c| matches!(c, Component::RootDir | Component::Normal(_))) {
        return None;
    }
    let pid = socket_name_pid(path)?;
    let dir = p.parent()?;
    if dir.file_name()? != "cc-socks" {
        return None;
    }
    // SAFETY: geteuid has no preconditions and cannot fail.
    let uid = unsafe { libc::geteuid() };
    let dm = std::fs::symlink_metadata(dir).ok()?;
    if !dm.is_dir() || dm.uid() != uid || dm.mode() & 0o7777 != 0o700 {
        return None;
    }
    let fm = std::fs::symlink_metadata(p).ok()?;
    if !fm.file_type().is_socket() || fm.uid() != uid {
        return None;
    }
    Some(pid)
}

/// The inbox client: Windows named pipe, Linux unix socket. `timeout` bounds connecting and each
/// write.
pub struct PipeInbox {
    pub timeout: Duration,
}

impl Default for PipeInbox {
    fn default() -> Self {
        Self { timeout: Duration::from_secs(3) }
    }
}

#[cfg(windows)]
impl Inbox for PipeInbox {
    fn post(&self, socket: &str, token: &str, _session_id: &str, text: &str, msg_id: &str) -> Result<(), PostError> {
        use std::io::Write;
        use std::sync::Arc;
        use std::sync::atomic::{AtomicBool, Ordering};
        use std::time::Instant;
        const ERROR_PIPE_BUSY: i32 = 231;
        precheck(socket, token, text)?;
        let deadline = Instant::now() + self.timeout;
        // SECURITY_IDENTIFICATION: whoever serves this pipe may learn who we are but can't act as us
        // (a fake pipe server must not get to impersonate the agent).
        use std::os::windows::fs::OpenOptionsExt;
        const SECURITY_IDENTIFICATION: u32 = 1 << 16;
        let mut pipe = loop {
            match std::fs::OpenOptions::new().write(true).security_qos_flags(SECURITY_IDENTIFICATION).open(socket) {
                Ok(f) => break f,
                Err(e) if e.raw_os_error() == Some(ERROR_PIPE_BUSY) && Instant::now() < deadline => {
                    std::thread::sleep(Duration::from_millis(25));
                }
                Err(e) => return Err(PostError::Unsent(format!("connect: {e}"))),
            }
        };
        // The writes run on a helper thread so a stuck pipe can't hang the caller. The message line
        // is written only if the auth line went out in time and nobody gave up on it.
        let auth = frame_auth(token);
        let user = frame_user(text, msg_id);
        let abandoned = Arc::new(AtomicBool::new(false));
        let (tx, rx) = std::sync::mpsc::channel::<Result<(), PostError>>();
        let gave_up = abandoned.clone();
        let auth_tx = tx.clone();
        std::thread::spawn(move || {
            if let Err(e) = pipe.write_all(&auth).and_then(|_| pipe.flush()) {
                let _ = auth_tx.send(Err(PostError::Unsent(format!("auth: {e}"))));
                return;
            }
            let _ = auth_tx.send(Ok(()));
            if gave_up.load(Ordering::SeqCst) {
                return;
            }
            let sent = pipe.write_all(&user).and_then(|_| pipe.flush());
            let _ = tx.send(sent.map_err(|e| PostError::Unknown(format!("write: {e}"))));
        });
        match rx.recv_timeout(self.timeout) {
            Ok(Ok(())) => {}
            Ok(Err(e)) => return Err(e),
            Err(_) => {
                abandoned.store(true, Ordering::SeqCst);
                return Err(PostError::Unsent("auth timeout".into()));
            }
        }
        match rx.recv_timeout(self.timeout) {
            Ok(r) => r,
            Err(_) => Err(PostError::Unknown("write timeout".into())),
        }
    }
}

#[cfg(not(any(windows, target_os = "linux")))]
impl Inbox for PipeInbox {
    fn post(&self, socket: &str, token: &str, _session_id: &str, text: &str, _msg_id: &str) -> Result<(), PostError> {
        precheck(socket, token, text)?;
        Err(PostError::Unsent("unsupported".into()))
    }
}

/// Linux: Claude's unix socket (`/run/user/<uid>/cc-socks/<claude pid>.sock`, listened on by
/// the claude process itself). The token is written only after `SO_PEERCRED` shows the listener is
/// the pid the socket is named for, running as us.
#[cfg(target_os = "linux")]
impl Inbox for PipeInbox {
    fn post(&self, socket: &str, token: &str, _session_id: &str, text: &str, msg_id: &str) -> Result<(), PostError> {
        let pid = valid_socket_path(socket).ok_or_else(|| PostError::Unsent("bad_socket_path".into()))?;
        precheck_msg(token, text)?;
        let auth = frame_auth(token);
        let user = frame_user(text, msg_id);
        unix_post(std::path::PathBuf::from(socket), pid, auth, user, self.timeout, Box::new(|| ()), Box::new(|| ()))
    }

    fn target_ok(&self, record: &super::registry::HookRecord) -> bool {
        unix_target_ok(record)
    }
}

/// (pid, uid) of the process that listens on `s`'s peer.
#[cfg(target_os = "linux")]
fn peer_cred(s: &std::os::unix::net::UnixStream) -> std::io::Result<(i32, u32)> {
    use std::os::fd::AsRawFd;
    let mut c = libc::ucred { pid: 0, uid: 0, gid: 0 };
    let mut len = std::mem::size_of::<libc::ucred>() as libc::socklen_t;
    // SAFETY: `c` and `len` are valid for writes of the sizes passed; the fd is open for the call.
    let rc = unsafe {
        libc::getsockopt(s.as_raw_fd(), libc::SOL_SOCKET, libc::SO_PEERCRED, (&raw mut c).cast(), &mut len)
    };
    if rc != 0 {
        return Err(std::io::Error::last_os_error());
    }
    if len as usize != std::mem::size_of::<libc::ucred>() {
        return Err(std::io::Error::other("short ucred"));
    }
    Ok((c.pid, c.uid))
}

type Hook = Box<dyn FnOnce() + Send>;

/// Connect, check the peer, write the auth line then the user line, on a helper thread so a stuck
/// socket can't hang the caller. Any doubt about the user line is `Unknown`: `Unsent` only when the
/// user line surely was not written (the connect, peer check or auth write failed, or the caller
/// gave up first, which a compare-and-swap settles against the writer so exactly one side wins).
/// `before_auth` / `after_auth` are no-ops outside tests.
#[cfg(target_os = "linux")]
fn unix_post(
    path: std::path::PathBuf,
    pid: u32,
    auth: Vec<u8>,
    user: Vec<u8>,
    timeout: Duration,
    before_auth: Hook,
    after_auth: Hook,
) -> Result<(), PostError> {
    use std::io::Write;
    use std::sync::Arc;
    use std::sync::atomic::{AtomicU8, Ordering};
    const PENDING: u8 = 0;
    const AUTHED: u8 = 1;
    const ABANDONED: u8 = 2;
    let state = Arc::new(AtomicU8::new(PENDING));
    let (auth_tx, auth_rx) = std::sync::mpsc::channel::<Result<(), PostError>>();
    let (done_tx, done_rx) = std::sync::mpsc::channel::<Result<(), PostError>>();
    let st = state.clone();
    std::thread::spawn(move || {
        let open = || -> Result<std::os::unix::net::UnixStream, PostError> {
            let s = std::os::unix::net::UnixStream::connect(&path).map_err(|e| PostError::Unsent(format!("connect: {e}")))?;
            let (peer, uid) = peer_cred(&s).map_err(|e| PostError::Unsent(format!("peer: {e}")))?;
            // SAFETY: geteuid has no preconditions and cannot fail.
            let me = unsafe { libc::geteuid() };
            if u32::try_from(peer).ok() != Some(pid) || uid != me {
                return Err(PostError::Unsent(format!("peer pid {peer} uid {uid}, want pid {pid} uid {me}")));
            }
            s.set_write_timeout(Some(timeout)).map_err(|e| PostError::Unsent(format!("timeout: {e}")))?;
            Ok(s)
        };
        let mut s = match open() {
            Ok(s) => s,
            Err(e) => return drop(auth_tx.send(Err(e))),
        };
        before_auth();
        if let Err(e) = s.write_all(&auth) {
            return drop(auth_tx.send(Err(PostError::Unsent(format!("auth: {e}")))));
        }
        if st.compare_exchange(PENDING, AUTHED, Ordering::SeqCst, Ordering::SeqCst).is_err() {
            return; // the caller already answered Unsent: the user line must not go out
        }
        let _ = auth_tx.send(Ok(()));
        after_auth();
        let sent = s.write_all(&user);
        let _ = done_tx.send(sent.map_err(|e| PostError::Unknown(format!("write: {e}"))));
    });
    match auth_rx.recv_timeout(timeout) {
        Ok(Ok(())) => {}
        Ok(Err(e)) => return Err(e),
        Err(_) => {
            if state.compare_exchange(PENDING, ABANDONED, Ordering::SeqCst, Ordering::SeqCst).is_ok() {
                return Err(PostError::Unsent("auth timeout".into()));
            }
            // The writer got past the auth line just now: the user line is on its way.
        }
    }
    match done_rx.recv_timeout(timeout) {
        Ok(r) => r,
        Err(_) => Err(PostError::Unknown("write timeout".into())),
    }
}

/// `pc-agent.exe inbox-post <session_id> <text>`: dev check of a live post through the session's
/// hook record. Exit 0 posted, 2 Unsent, 3 Unknown, 4 no live record, 64 usage.
pub fn post_main(args: &[String]) -> i32 {
    let [sid, text] = args else { return 64 };
    let Some(rec) = super::registry::default_dir()
        .map(super::registry::HookRegistry::new)
        .and_then(|r| r.by_session(sid, &super::pidfile::SystemProcs))
    else {
        return 4;
    };
    let Some((socket, token)) = rec.postable() else { return 4 };
    let ms = std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH).map(|d| d.as_millis()).unwrap_or(0);
    match PipeInbox::default().post(socket, token, sid, text, &format!("dbg-{ms}")) {
        Ok(()) => 0,
        Err(e) => {
            eprintln!("{e}");
            if matches!(e, PostError::Unsent(_)) { 2 } else { 3 }
        }
    }
}

#[cfg(all(test, windows))]
mod tests {
    use super::*;
    use tokio::io::AsyncReadExt;
    use tokio::net::windows::named_pipe::ServerOptions;

    fn pipe_name() -> String {
        let mut b = [0u8; 16];
        getrandom::fill(&mut b).unwrap();
        let hex: String = b.iter().map(|x| format!("{x:02x}")).collect();
        format!(r"\\.\pipe\LOCAL\cc-msg-{hex}")
    }

    /// A one-connection fake inbox server: returns what the client sent, or None if nobody
    /// connected within `wait`.
    fn serve(name: &str, wait: Duration) -> std::sync::mpsc::Receiver<Option<Vec<u8>>> {
        let (tx, rx) = std::sync::mpsc::channel();
        let (ready_tx, ready) = std::sync::mpsc::channel();
        let name = name.to_owned();
        std::thread::spawn(move || {
            let rt = tokio::runtime::Builder::new_current_thread().enable_all().build().unwrap();
            rt.block_on(async move {
                let server = ServerOptions::new().first_pipe_instance(true).create(&name);
                ready_tx.send(()).unwrap();
                let Ok(mut server) = server else { return tx.send(None).unwrap() };
                if tokio::time::timeout(wait, server.connect()).await.is_err() {
                    return tx.send(None).unwrap();
                }
                let mut got = Vec::new();
                let _ = tokio::time::timeout(Duration::from_secs(5), server.read_to_end(&mut got)).await;
                tx.send(Some(got)).unwrap();
            })
        });
        ready.recv().unwrap();
        rx
    }

    // A name that is not Claude's inbox pipe is refused before any connect (a listening server at
    // that name sees no client), so a bad record can't make pc-agent write a token anywhere else.
    #[test]
    fn a_bad_pipe_name_is_refused_before_connect() {
        let inbox = PipeInbox::default();
        let good = pipe_name();
        let upper = format!("{}A", &good[..good.len() - 1]);
        let seen = serve(&upper, Duration::from_millis(400));
        for name in [upper.as_str(), r"\\.\pipe\home-hub-cbox-view", r"\\.\pipe\LOCAL\cc-msg-abc", "C:\\x.txt"] {
            assert_eq!(inbox.post(name, "t", "s", "hi", "m"), Err(PostError::Unsent("bad_pipe_name".into())), "{name}");
        }
        assert_eq!(seen.recv().unwrap(), None, "the server at the bad name saw no connection");
    }

    // The auth line goes first and the message line second (exact framing, from + msg_id); a pipe
    // nobody serves is `Unsent`, which is what lets the caller fall back to typing.
    #[test]
    fn post_writes_auth_before_content_and_connect_failure_is_unsent() {
        let inbox = PipeInbox::default();
        let name = pipe_name();
        let got = serve(&name, Duration::from_secs(5));
        inbox.post(&name, "tok-1", "sid", "hello ქართ\nline 2", "c-42").unwrap();
        let bytes = got.recv().unwrap().expect("connected");
        let text = String::from_utf8(bytes).unwrap();
        let lines: Vec<&str> = text.split_terminator('\n').collect();
        assert_eq!(lines.len(), 2, "{text}");
        let auth: serde_json::Value = serde_json::from_str(lines[0]).unwrap();
        let user: serde_json::Value = serde_json::from_str(lines[1]).unwrap();
        assert_eq!(auth, serde_json::json!({"type": "auth", "token": "tok-1"}));
        assert_eq!(user["type"], "user");
        assert_eq!(user["message"], serde_json::json!({"role": "user", "content": "hello ქართ\nline 2"}));
        assert_eq!(user["from"], "pc-agent");
        assert_eq!(user["msg_id"], "c-42");
        match inbox.post(&pipe_name(), "tok", "sid", "hi", "m") {
            Err(PostError::Unsent(_)) => {}
            other => panic!("no server must be Unsent, got {other:?}"),
        }
    }
}

#[cfg(all(test, target_os = "linux"))]
mod unix_tests {
    use super::*;
    use std::io::{BufRead, Read};
    use std::os::unix::fs::PermissionsExt;
    use std::os::unix::net::UnixListener;
    use std::path::{Path, PathBuf};
    use std::sync::mpsc;

    /// `<tempdir>/<name>` with `mode` (a stand-in for `/run/user/<uid>/cc-socks`).
    fn sock_dir(tmp: &tempfile::TempDir, name: &str, mode: u32) -> PathBuf {
        let d = tmp.path().join(name);
        std::fs::create_dir(&d).unwrap();
        std::fs::set_permissions(&d, std::fs::Permissions::from_mode(mode)).unwrap();
        d
    }

    fn own_pid() -> u32 {
        std::process::id()
    }

    /// A one-connection listener: sends what the client wrote (None = nobody connected in 2 s).
    fn serve(path: &Path) -> mpsc::Receiver<Option<Vec<u8>>> {
        let l = UnixListener::bind(path).unwrap();
        l.set_nonblocking(true).unwrap();
        let (tx, rx) = mpsc::channel();
        std::thread::spawn(move || {
            let deadline = std::time::Instant::now() + Duration::from_secs(2);
            let mut c = loop {
                match l.accept() {
                    Ok((c, _)) => break c,
                    Err(_) if std::time::Instant::now() < deadline => std::thread::sleep(Duration::from_millis(10)),
                    Err(_) => return drop(tx.send(None)),
                }
            };
            c.set_nonblocking(false).unwrap();
            c.set_read_timeout(Some(Duration::from_secs(5))).unwrap();
            let mut got = Vec::new();
            let _ = c.read_to_end(&mut got);
            let _ = tx.send(Some(got));
        });
        rx
    }

    // The auth line goes first and the user line second, exact JSON.
    #[test]
    fn auth_line_then_user_line_exact_json() {
        let tmp = tempfile::tempdir().unwrap();
        let path = sock_dir(&tmp, "cc-socks", 0o700).join(format!("{}.sock", own_pid()));
        let p = path.to_str().unwrap();
        {
            let got = serve(&path);
            PipeInbox::default().post(p, "tok-1", "sid", "hello ქართ\nline 2", "c-42").unwrap();
            let text = String::from_utf8(got.recv().unwrap().expect("connected")).unwrap();
            assert!(text.ends_with('\n'), "{text}");
            let lines: Vec<&str> = text.split_terminator('\n').collect();
            assert_eq!(lines.len(), 2, "{text}");
            let auth: serde_json::Value = serde_json::from_str(lines[0]).unwrap();
            let user: serde_json::Value = serde_json::from_str(lines[1]).unwrap();
            assert_eq!(auth, serde_json::json!({"type": "auth", "token": "tok-1"}));
            assert_eq!(
                user,
                serde_json::json!({
                    "type": "user",
                    "message": {"role": "user", "content": "hello ქართ\nline 2"},
                    "from": "pc-agent",
                    "msg_id": "c-42",
                })
            );
            std::fs::remove_file(&path).unwrap();
        }
    }

    // A listener on a socket named for another pid (here: us, under someone else's pid) gets
    // nothing: the post is Unsent and the listener reads zero bytes (the token never goes out).
    #[test]
    fn a_socket_named_for_another_pid_is_unsent_and_reads_zero_bytes() {
        let tmp = tempfile::tempdir().unwrap();
        let path = sock_dir(&tmp, "cc-socks", 0o700).join(format!("{}.sock", own_pid() + 1));
        let got = serve(&path);
        match PipeInbox::default().post(path.to_str().unwrap(), "tok", "sid", "hi", "m") {
            Err(PostError::Unsent(e)) => assert!(e.starts_with("peer pid"), "{e}"),
            other => panic!("expected Unsent, got {other:?}"),
        }
        assert_eq!(got.recv().unwrap(), Some(Vec::new()), "connected, but read zero bytes");
    }

    // Bad paths and non-socket files are refused before any connect: listeners at those paths see
    // no connection.
    #[test]
    fn a_bad_path_or_non_socket_is_refused_before_connect() {
        let tmp = tempfile::tempdir().unwrap();
        let me = own_pid();
        let good = sock_dir(&tmp, "cc-socks", 0o700);
        let open = sock_dir(&tmp, "open", 0o700).join("cc-socks");
        std::fs::create_dir(&open).unwrap();
        std::fs::set_permissions(&open, std::fs::Permissions::from_mode(0o755)).unwrap();
        let other_name = sock_dir(&tmp, "socks", 0o700);
        let mut seen = Vec::new();
        let mut bad = Vec::new();
        for dir in [&open, &other_name] {
            let p = dir.join(format!("{me}.sock"));
            seen.push(serve(&p));
            bad.push(p.to_str().unwrap().to_owned());
        }
        // A regular file with a socket's name, a symlink to a real socket, odd names.
        let file = good.join(format!("{me}.sock"));
        std::fs::write(&file, b"").unwrap();
        bad.push(file.to_str().unwrap().to_owned());
        let real = good.join("1.sock");
        seen.push(serve(&real));
        let link = good.join(format!("{}.sock", me + 2));
        std::os::unix::fs::symlink(&real, &link).unwrap();
        bad.push(link.to_str().unwrap().to_owned());
        let real_s = real.to_str().unwrap();
        bad.push(format!("{}/../cc-socks/1.sock", good.to_str().unwrap()));
        bad.push(real_s.replace("1.sock", "01.sock"));
        bad.push(real_s.replace("1.sock", "a1.sock"));
        bad.push(real_s.replace("1.sock", ".sock"));
        bad.push(format!("cc-socks/{me}.sock"));
        for p in &bad {
            assert_eq!(
                PipeInbox::default().post(p, "tok", "sid", "hi", "m"),
                Err(PostError::Unsent("bad_socket_path".into())),
                "{p}"
            );
        }
        for rx in seen {
            assert_eq!(rx.recv().unwrap(), None, "a listener at a refused path saw a connection");
        }
    }

    // A listener that accepts and closes: auth write failed = Unsent; auth written, then closed
    // before the user line = Unknown. Never Ok.
    #[test]
    fn a_listener_that_closes_after_accepting_is_unsent_or_unknown() {
        let tmp = tempfile::tempdir().unwrap();
        let path = sock_dir(&tmp, "cc-socks", 0o700).join(format!("{}.sock", own_pid()));
        for read_auth in [false, true] {
            let l = UnixListener::bind(&path).unwrap();
            let (closed_tx, closed_rx) = mpsc::channel::<()>();
            std::thread::spawn(move || {
                let (c, _) = l.accept().unwrap();
                if read_auth {
                    let mut line = String::new();
                    std::io::BufReader::new(&c).read_line(&mut line).unwrap();
                    assert!(line.contains("\"auth\""), "{line}");
                }
                drop(c);
                drop(l);
                closed_tx.send(()).unwrap();
            });
            let wait: Hook = Box::new(move || closed_rx.recv().unwrap());
            let (before, after): (Hook, Hook) = if read_auth { (Box::new(|| ()), wait) } else { (wait, Box::new(|| ())) };
            let auth = frame_auth("tok");
            let user = frame_user("hi", "m");
            let r = unix_post(path.clone(), own_pid(), auth, user, Duration::from_secs(3), before, after);
            match (read_auth, r) {
                (false, Err(PostError::Unsent(e))) => assert!(e.starts_with("auth:"), "{e}"),
                (true, Err(PostError::Unknown(_))) => {}
                (_, other) => panic!("read_auth={read_auth}: got {other:?}"),
            }
            std::fs::remove_file(&path).unwrap();
        }
    }

    // A post is confirmed by its enqueue record, so it never ends `unconfirmed` and gets retried.
    #[test]
    fn the_enqueue_record_of_a_post_confirms_it() {
        let tmp = tempfile::tempdir().unwrap();
        let t = tmp.path().join("t.jsonl");
        let rec = serde_json::json!({"type": "queue-operation", "operation": "enqueue",
            "content": "hi there"});
        std::fs::write(&t, format!("{rec}\n")).unwrap();
        assert!(enqueue_recorded(&t, 0, "hi there"));
        assert!(!enqueue_recorded(&t, 0, "hi"));
    }
}
