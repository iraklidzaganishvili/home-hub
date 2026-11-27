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
fn precheck(socket: &str, token: &str, text: &str) -> Result<(), PostError> {
    if !valid_pipe_name(socket) {
        return Err(PostError::Unsent("bad_pipe_name".into()));
    }
    if token.is_empty() || token.chars().any(char::is_control) {
        return Err(PostError::Unsent("bad_token".into()));
    }
    if text.trim().is_empty() {
        return Err(PostError::Unsent("empty_text".into()));
    }
    Ok(())
}

/// The Windows named-pipe client. `timeout` bounds connecting and each write.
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
        let mut pipe = loop {
            match std::fs::OpenOptions::new().write(true).open(socket) {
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

#[cfg(not(windows))]
impl Inbox for PipeInbox {
    fn post(&self, socket: &str, token: &str, _session_id: &str, text: &str, _msg_id: &str) -> Result<(), PostError> {
        precheck(socket, token, text)?;
        Err(PostError::Unsent("unsupported".into()))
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
