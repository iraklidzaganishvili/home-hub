//! The PC window for a Claude session: our own broker over a local named pipe, and a tab opened only
//! on request (`show`), running `pc-agent.exe view <session id> <ticket>`, which relays the console
//! to the pipe. The tab goes into the user's own, already running WezTerm: workspace [`WORKSPACE`] of their
//! mux (the `wezterm-mux-server` their GUI connects to), one tab per session. The hook never sets
//! a tab title (that froze their GUI in 1.8.0, see the hook's header); the tab shows its pane's title.
//! The request still carries the chat title. pc-agent asks for it through a small hook in their `.wezterm.lua` ([`HOOK`], kept by pc-agent at
//! `%LOCALAPPDATA%\home-hub\wezterm-hook.lua`): a request file in `wez-requests\`, an answer file back
//! ([`request_tab`]). The hook builds the command line itself; the request only names the session and
//! its ticket. No WezTerm server or window of our own, and nothing ever starts one: Show on PC needs
//! their WezTerm already open and attached to their mux (else the phone is told to open it first; their
//! launcher or a spawn into a detached domain would start their mux server). Running these tabs at their
//! mux's level is intended (guest, 2026-11-22).
//!
//! Pipe: `\\.\pipe\home-hub-cbox-view` (`-test` suffix for the test agent), first instance only,
//! remote clients rejected, DACL `D:P(A;;GA;;;SY)(A;;GA;;;OW)`. "Open on PC" is offered only while the
//! listener is healthy (`viewer_available`).
//!
//! Credentials: the hub bearer token never leaves the agent. `show` issues a ticket for one session:
//! a random id and a 256-bit secret, valid for [`TICKET_TTL`] and for one successful connection.
//! The window gets `<id>.<secret hex>` on its command line. The secret itself is never sent over the
//! pipe: both sides prove they know it (HMAC-SHA256 over both nonces), and the server proves it
//! first, so a process squatting on the pipe name learns nothing it could reuse.
//!
//! Handshake: client → `Hello {v: 2, session, ticket (id only), nonce, cols, rows}`; server → one
//! line `{"nonce": .., "proof": ..}\n`; client checks the proof, then → `Auth {proof}`; server checks
//! it, then (once the session's ConPTY is ready) commits the ticket and streams raw terminal output.
//!
//! Client → server frames: `[kind u8][len u16 BE][payload]`; kind 0 = hello JSON, 1 = input bytes,
//! 2 = resize (cols u16 BE, rows u16 BE), 3 = auth JSON. Server → client: the proof line, then raw
//! terminal output.
//!
//! Linux (pc-arch, [`unix`]): the same tickets, handshake and frames over a unix socket
//! (`$XDG_RUNTIME_DIR/home-hub/view.sock`, dir 0700, socket 0600, peer uid checked with `SO_PEERCRED`
//! on both sides), and the window is a new tab in the user's running kitty (`kitty @ launch --type=tab`),
//! never a new kitty, tmux server or tmux session. No kitty running: `show` answers 409.

use super::pty::PtyProc;
use crate::term::{INPUT_RATE, Logger, MAX_VIEWERS, TokenBucket, valid_session_id};
use hmac::{Hmac, Mac};
use serde_json::{Value, json};
use sha2::Sha256;
use std::collections::HashMap;
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};
use tokio::io::{AsyncRead, AsyncReadExt, AsyncWrite, AsyncWriteExt};
use tokio::sync::broadcast::error::RecvError;

pub const PIPE_NAME: &str = r"\\.\pipe\home-hub-cbox-view";
pub const PIPE_NAME_TEST: &str = r"\\.\pipe\home-hub-cbox-view-test";
pub const MAX_CONNECTIONS: usize = 8;
pub const HELLO_TIMEOUT: Duration = Duration::from_secs(5);
/// A stalled viewer that does not take output for this long is dropped (frees its slot).
pub const WRITE_DEADLINE: Duration = Duration::from_secs(5);
pub const TICKET_TTL: Duration = Duration::from_secs(120);
/// How long a new PC window waits for Claude's redraw at its size before the first paint.
const ATTACH_REDRAW: Duration = Duration::from_secs(1);
/// A PC window whose size changes this soon after it attached is its pane taking its real size
/// (the hello carried the size the pane was born at): Claude just went through two sizes in a
/// moment, so it is nudged to redraw ([`PtyProc::redraw_now`]) once the size holds still for
/// [`SIZE_QUIET`].
const EARLY_RESIZE: Duration = Duration::from_secs(10);
const SIZE_QUIET: Duration = Duration::from_millis(400);
const MAX_TICKETS: usize = 32;
const MAX_PAYLOAD: usize = 16 * 1024;
const MAX_PROOF_LINE: usize = 512;
const KIND_HELLO: u8 = 0;
const KIND_INPUT: u8 = 1;
const KIND_RESIZE: u8 = 2;
const KIND_AUTH: u8 = 3;
const SERVER_TAG: &[u8] = b"hub-cbox-view server\0";
const CLIENT_TAG: &[u8] = b"hub-cbox-view client\0";

/// Full session id → its live terminal, or None (Manager::term_target + PtyHost::get).
pub type Lookup = Arc<dyn Fn(&str) -> Option<Arc<PtyProc>> + Send + Sync>;

// ------------------------------------------------------------------ tickets

pub fn random_bytes<const N: usize>() -> [u8; N] {
    let mut out = [0u8; N];
    if getrandom::fill(&mut out).is_err() {
        // No OS randomness: refuse to produce a guessable secret.
        panic!("no OS random source");
    }
    out
}

fn hex(bytes: &[u8]) -> String {
    bytes.iter().map(|b| format!("{b:02x}")).collect()
}

fn unhex(text: &str) -> Option<Vec<u8>> {
    if text.len() % 2 != 0 || !text.bytes().all(|b| b.is_ascii_hexdigit()) {
        return None;
    }
    (0..text.len()).step_by(2).map(|i| u8::from_str_radix(&text[i..i + 2], 16).ok()).collect()
}

struct Ticket {
    session: String,
    secret: [u8; 32],
    expires: Instant,
}

/// Short-lived, single-use, per-session viewer credentials (issued by `show`), what became of them,
/// and which PC viewers (named-pipe connections, by ticket id) are attached right now. One lock: a
/// ticket is either revoked by `show` or committed to an attached viewer, never both.
pub struct Tickets {
    state: Mutex<TicketState>,
    ttl: Duration,
}

#[derive(Default)]
struct TicketState {
    live: HashMap<String, Ticket>,
    /// Used tickets: Ok once the viewer attached, Err(why) when the broker refused it.
    outcomes: HashMap<String, (Instant, Result<(), &'static str>)>,
    /// Ticket id -> session of each PC viewer attached now (Android's raw terminal is not here).
    attached: HashMap<String, String>,
}

/// An attached PC viewer; dropping it (the pipe connection ended) takes it off [`Tickets::attached`].
pub struct PcViewer {
    tickets: Arc<Tickets>,
    id: String,
}

impl Drop for PcViewer {
    fn drop(&mut self) {
        self.tickets.lock().attached.remove(&self.id);
    }
}

impl Tickets {
    pub fn new(ttl: Duration) -> Arc<Self> {
        Arc::new(Self { state: Mutex::new(TicketState::default()), ttl })
    }

    fn lock(&self) -> std::sync::MutexGuard<'_, TicketState> {
        self.state.lock().unwrap_or_else(|p| p.into_inner())
    }

    fn record(&self, state: &mut TicketState, id: &str, outcome: Result<(), &'static str>) {
        let now = Instant::now();
        state.outcomes.retain(|_, (at, _)| now.duration_since(*at) < self.ttl);
        while state.outcomes.len() >= MAX_TICKETS {
            let oldest = state.outcomes.iter().min_by_key(|(_, (at, _))| *at).map(|(k, _)| k.clone());
            match oldest {
                Some(k) => state.outcomes.remove(&k),
                None => break,
            };
        }
        state.outcomes.insert(id.to_owned(), (now, outcome));
    }

    /// The broker turns the viewer of ticket `id` away: the ticket is used up, `show` learns why.
    fn refuse(&self, id: &str, why: &'static str) {
        let mut state = self.lock();
        state.live.remove(id);
        self.record(&mut state, id, Err(why));
    }

    /// Attach the viewer of ticket `id` (for `session`): atomically uses the ticket up, records the
    /// success and lists the viewer as attached. None when the ticket is gone (revoked, used, expired).
    fn commit(self: &Arc<Self>, id: &str, session: &str) -> Option<PcViewer> {
        let mut state = self.lock();
        state.live.get(id).filter(|t| t.expires > Instant::now() && t.session == session)?;
        state.live.remove(id);
        self.record(&mut state, id, Ok(()));
        state.attached.insert(id.to_owned(), session.to_owned());
        Some(PcViewer { tickets: self.clone(), id: id.to_owned() })
    }

    /// An attached viewer's stream failed at once.
    fn settle(&self, id: &str, outcome: Result<(), &'static str>) {
        let mut state = self.lock();
        self.record(&mut state, id, outcome);
    }

    /// What became of `ticket` (`<id>.<secret>`): None while no viewer has used it.
    pub fn outcome(&self, ticket: &str) -> Option<Result<(), &'static str>> {
        let id = ticket.split_once('.')?.0;
        self.lock().outcomes.get(id).map(|(_, o)| *o)
    }

    /// `show` gave up on `ticket`: a viewer that has not attached yet is refused (its tab closes itself).
    pub fn revoke(&self, ticket: &str) {
        if let Some((id, _)) = ticket.split_once('.') {
            self.lock().live.remove(id);
        }
    }

    /// Ticket ids of the PC viewers attached to `session` now, sorted.
    pub fn attached(&self, session: &str) -> Vec<String> {
        let mut ids: Vec<String> = self.lock().attached.iter().filter(|(_, s)| *s == session).map(|(id, _)| id.clone()).collect();
        ids.sort();
        ids
    }

    /// A new ticket for `session`: `<16 hex id>.<64 hex secret>`.
    pub fn issue(&self, session: &str) -> String {
        let id = hex(&random_bytes::<8>());
        let secret = random_bytes::<32>();
        let mut state = self.lock();
        let inner = &mut state.live;
        let now = Instant::now();
        inner.retain(|_, t| t.expires > now);
        while inner.len() >= MAX_TICKETS {
            let oldest = inner.iter().min_by_key(|(_, t)| t.expires).map(|(k, _)| k.clone());
            match oldest {
                Some(k) => inner.remove(&k),
                None => break,
            };
        }
        inner.insert(id.clone(), Ticket { session: session.to_owned(), secret, expires: now + self.ttl });
        format!("{id}.{}", hex(&secret))
    }

    /// The secret of a live ticket issued for exactly `session`.
    fn secret(&self, id: &str, session: &str) -> Option<[u8; 32]> {
        let state = self.lock();
        state.live.get(id).filter(|t| t.expires > Instant::now() && t.session == session).map(|t| t.secret)
    }

    #[cfg(test)]
    pub fn len(&self) -> usize {
        self.lock().live.len()
    }
}

/// Split `<id>.<secret hex>`.
pub fn parse_ticket(ticket: &str) -> Option<(String, [u8; 32])> {
    let (id, secret) = ticket.split_once('.')?;
    if id.len() != 16 || unhex(id).is_none() {
        return None;
    }
    let secret: [u8; 32] = unhex(secret)?.try_into().ok()?;
    Some((id.to_owned(), secret))
}

fn proof(secret: &[u8; 32], tag: &[u8], session: &str, client_nonce: &[u8], server_nonce: &[u8]) -> Hmac<Sha256> {
    let mut mac = <Hmac<Sha256> as Mac>::new_from_slice(secret).expect("any key length");
    mac.update(tag);
    mac.update(session.as_bytes());
    mac.update(client_nonce);
    mac.update(server_nonce);
    mac
}

// ------------------------------------------------------------------ frames

#[derive(Debug, PartialEq)]
pub enum Frame {
    Hello(Value),
    Input(Vec<u8>),
    Resize(u16, u16),
    Auth(Value),
}

pub fn encode(frame: &Frame) -> Vec<u8> {
    let (kind, payload) = match frame {
        Frame::Hello(value) => (KIND_HELLO, value.to_string().into_bytes()),
        Frame::Input(data) => (KIND_INPUT, data.clone()),
        Frame::Resize(cols, rows) => (KIND_RESIZE, [cols.to_be_bytes(), rows.to_be_bytes()].concat()),
        Frame::Auth(value) => (KIND_AUTH, value.to_string().into_bytes()),
    };
    let mut out = Vec::with_capacity(payload.len() + 3);
    for chunk in payload.chunks(MAX_PAYLOAD).chain((payload.is_empty()).then_some(&[][..])) {
        out.push(kind);
        out.extend_from_slice(&(chunk.len() as u16).to_be_bytes());
        out.extend_from_slice(chunk);
    }
    out
}

/// Incremental frame parser; any malformed frame ends the connection.
#[derive(Default)]
pub struct Decoder {
    buf: Vec<u8>,
}

impl Decoder {
    pub fn feed(&mut self, data: &[u8]) -> Result<Vec<Frame>, &'static str> {
        self.buf.extend_from_slice(data);
        let mut frames = Vec::new();
        loop {
            if self.buf.len() < 3 {
                return Ok(frames);
            }
            let len = u16::from_be_bytes([self.buf[1], self.buf[2]]) as usize;
            if len > MAX_PAYLOAD {
                return Err("frame too large");
            }
            if self.buf.len() < 3 + len {
                return Ok(frames);
            }
            let payload: Vec<u8> = self.buf[3..3 + len].to_vec();
            let kind = self.buf[0];
            self.buf.drain(..3 + len);
            frames.push(match kind {
                KIND_HELLO => Frame::Hello(serde_json::from_slice(&payload).map_err(|_| "bad hello")?),
                KIND_INPUT => Frame::Input(payload),
                KIND_RESIZE if len == 4 => Frame::Resize(
                    u16::from_be_bytes([payload[0], payload[1]]),
                    u16::from_be_bytes([payload[2], payload[3]]),
                ),
                KIND_AUTH => Frame::Auth(serde_json::from_slice(&payload).map_err(|_| "bad auth")?),
                _ => return Err("bad frame"),
            });
        }
    }
}

/// The client's first frame: no secret in it, only the ticket id and a fresh nonce.
pub fn hello(session: &str, ticket_id: &str, nonce: &[u8], cols: u16, rows: u16) -> Frame {
    Frame::Hello(json!({"v": 2, "session": session, "ticket": ticket_id, "nonce": hex(nonce), "cols": cols, "rows": rows}))
}

fn size_of(hello: &Value) -> Option<(u16, u16)> {
    let get = |k: &str| hello[k].as_u64().filter(|v| (1..=1000).contains(v)).map(|v| v as u16);
    Some((get("cols")?, get("rows")?))
}

async fn write_deadline<W: AsyncWrite + Unpin>(writer: &mut W, data: &[u8]) -> Result<(), &'static str> {
    match tokio::time::timeout(WRITE_DEADLINE, writer.write_all(data)).await {
        Ok(Ok(())) => Ok(()),
        Ok(Err(_)) => Err("write failed"),
        Err(_) => Err("write stalled"),
    }
}

/// Client side of the handshake (the `view` window). Returns the reader/writer ready for the relay
/// and any output bytes that arrived right after the proof line. Sends nothing secret; aborts if the
/// server can't prove it holds the ticket.
pub async fn client_handshake<S>(
    stream: S,
    session: &str,
    ticket: &str,
    cols: u16,
    rows: u16,
) -> Result<(tokio::io::ReadHalf<S>, tokio::io::WriteHalf<S>, Vec<u8>), &'static str>
where
    S: AsyncRead + AsyncWrite,
{
    let (id, secret) = parse_ticket(ticket).ok_or("bad ticket")?;
    let (mut reader, mut writer) = tokio::io::split(stream);
    let client_nonce = random_bytes::<32>();
    write_deadline(&mut writer, &encode(&hello(session, &id, &client_nonce, cols, rows))).await?;
    let mut line = Vec::new();
    let mut buf = [0u8; 1024];
    let rest = tokio::time::timeout(HELLO_TIMEOUT * 2, async {
        loop {
            let n = reader.read(&mut buf).await.map_err(|_| "read failed")?;
            if n == 0 {
                return Err("closed during the handshake");
            }
            line.extend_from_slice(&buf[..n]);
            if let Some(end) = line.iter().position(|b| *b == b'\n') {
                return Ok(line.split_off(end + 1));
            }
            if line.len() > MAX_PROOF_LINE {
                return Err("bad server reply");
            }
        }
    })
    .await
    .map_err(|_| "the PC agent did not answer")??;
    let reply: Value = serde_json::from_slice(&line).map_err(|_| "bad server reply")?;
    let server_nonce = reply["nonce"].as_str().and_then(unhex).filter(|n| n.len() == 32).ok_or("bad server reply")?;
    let given = reply["proof"].as_str().and_then(unhex).ok_or("bad server reply")?;
    proof(&secret, SERVER_TAG, session, &client_nonce, &server_nonce)
        .verify_slice(&given)
        .map_err(|_| "the pipe server could not prove it is the PC agent")?;
    let mine = proof(&secret, CLIENT_TAG, session, &client_nonce, &server_nonce).finalize().into_bytes();
    write_deadline(&mut writer, &encode(&Frame::Auth(json!({"proof": hex(&mine)})))).await?;
    Ok((reader, writer, rest))
}

/// After the window's size reached the console: wait (at most [`ATTACH_REDRAW`]) until Claude has
/// redrawn at it, so the first paint is that frame, not the old one in a corner of the tab.
async fn settle_frame(proc: &Arc<PtyProc>) {
    let deadline = Instant::now() + ATTACH_REDRAW;
    while !proc.frame_current() && Instant::now() < deadline && proc.exit_code().is_none() {
        tokio::time::sleep(Duration::from_millis(25)).await;
    }
}

/// Serve one viewer connection: ticket handshake → exact session → repaint + live output; input
/// and resizes back.
pub async fn serve_conn<S>(stream: S, tickets: Arc<Tickets>, lookup: Lookup, log: Logger) -> Result<(), &'static str>
where
    S: AsyncRead + AsyncWrite + Unpin,
{
    let (mut reader, mut writer) = tokio::io::split(stream);
    let mut decoder = Decoder::default();
    let mut buf = vec![0u8; 8192];
    let mut queue: std::collections::VecDeque<Frame> = std::collections::VecDeque::new();
    async fn next_frame<R: AsyncRead + Unpin>(
        reader: &mut R,
        decoder: &mut Decoder,
        queue: &mut std::collections::VecDeque<Frame>,
        buf: &mut [u8],
    ) -> Result<Frame, &'static str> {
        tokio::time::timeout(HELLO_TIMEOUT, async {
            loop {
                if let Some(frame) = queue.pop_front() {
                    return Ok(frame);
                }
                let n = reader.read(buf).await.map_err(|_| "read failed")?;
                if n == 0 {
                    return Err("closed during the handshake");
                }
                queue.extend(decoder.feed(&buf[..n])?);
            }
        })
        .await
        .map_err(|_| "handshake timeout")?
    }
    let Frame::Hello(hello) = next_frame(&mut reader, &mut decoder, &mut queue, &mut buf).await? else {
        return Err("first frame is not a hello");
    };
    let session = hello["session"].as_str().filter(|s| valid_session_id(s)).ok_or("bad session")?.to_owned();
    let ticket_id = hello["ticket"].as_str().unwrap_or_default().to_owned();
    let client_nonce = hello["nonce"].as_str().and_then(unhex).filter(|n| n.len() == 32).ok_or("bad hello")?;
    let Some(secret) = tickets.secret(&ticket_id, &session) else {
        log("cbox viewer: unknown or expired ticket");
        return Err("bad ticket");
    };
    let server_nonce = random_bytes::<32>();
    let mine = proof(&secret, SERVER_TAG, &session, &client_nonce, &server_nonce).finalize().into_bytes();
    let line = format!("{}\n", json!({"nonce": hex(&server_nonce), "proof": hex(&mine)}));
    write_deadline(&mut writer, line.as_bytes()).await?;
    let Frame::Auth(auth) = next_frame(&mut reader, &mut decoder, &mut queue, &mut buf).await? else {
        return Err("no auth after the hello");
    };
    let given = auth["proof"].as_str().and_then(unhex).ok_or("bad auth")?;
    if proof(&secret, CLIENT_TAG, &session, &client_nonce, &server_nonce).verify_slice(&given).is_err() {
        log("cbox viewer: bad proof");
        return Err("bad proof");
    }
    let Some(proc) = lookup(&session) else {
        tickets.refuse(&ticket_id, "this Claude session is not running");
        let _ = write_deadline(&mut writer, b"\r\n[Home Hub: this Claude session is not running]\r\n").await;
        return Err("no such session");
    };
    if proc.viewers() >= MAX_VIEWERS {
        tickets.refuse(&ticket_id, "too many PC windows are open on this chat");
        let _ = write_deadline(&mut writer, b"\r\n[Home Hub: too many windows on this session]\r\n").await;
        return Err("too many viewers");
    }
    // This window's size wins while it is open (a phone tab never shrinks it; see `winsize`).
    let mut claim: Option<super::winsize::SizeClaim> = None;
    if let Some(size) = size_of(&hello) {
        let before = proc.size();
        let (desk, size) = proc.desk_claim(size);
        claim = Some(desk);
        if super::pty::resize_blocking(&proc, size.0, size.1).await && before != size {
            settle_frame(&proc).await;
        }
    }
    // The ticket stays revocable until here: `show` gave up meanwhile -> refused, the tab closes.
    let Some(_pc) = tickets.commit(&ticket_id, &session) else {
        let _ = write_deadline(&mut writer, b"\r\n[Home Hub: this window was cancelled]\r\n").await;
        return Err("ticket already used");
    };
    let (repaint, mut rx, guard) = proc.attach();
    if let Err(e) = write_deadline(&mut writer, &repaint).await {
        tickets.settle(&ticket_id, Err("the PC tab closed right away"));
        return Err(e);
    }
    log(&format!("cbox viewer: open {}", proc.name));
    let mut exit = proc.exit_watch();
    let mut bucket = TokenBucket::new(INPUT_RATE);
    let mut pending: Vec<Frame> = queue.drain(..).collect();
    let attached_at = Instant::now();
    // The early-resize redraw: when it is due (None: not armed), and whether it was done.
    let mut redraw_at: Option<tokio::time::Instant> = None;
    let mut redrawn = false;
    let result = 'relay: loop {
        for frame in pending.drain(..) {
            match frame {
                Frame::Input(data) => {
                    bucket.take(data.len()).await;
                    let input = guard.input();
                    let ok = tokio::task::spawn_blocking(move || input.write(&data).is_ok()).await;
                    if !matches!(ok, Ok(true)) {
                        break 'relay Err("input failed");
                    }
                }
                Frame::Resize(cols, rows) => {
                    let size = match &claim {
                        Some(desk) => desk.resize((cols, rows)),
                        None => {
                            let (desk, size) = proc.desk_claim((cols, rows));
                            claim = Some(desk);
                            Some(size)
                        }
                    };
                    if let Some((cols, rows)) = size
                        && super::pty::resize_blocking(&proc, cols, rows).await
                        && !redrawn
                        && attached_at.elapsed() < EARLY_RESIZE
                    {
                        redraw_at = Some(tokio::time::Instant::now() + SIZE_QUIET);
                    }
                }
                Frame::Hello(_) | Frame::Auth(_) => break 'relay Err("unexpected handshake frame"),
            }
        }
        tokio::select! {
            out = rx.recv() => match out {
                Ok(data) => if let Err(e) = write_deadline(&mut writer, &data).await { break Err(e) },
                Err(RecvError::Lagged(_)) => if let Err(e) = write_deadline(&mut writer, &proc.repaint()).await { break Err(e) },
                Err(RecvError::Closed) => break Ok(()),
            },
            _ = async { let _ = exit.wait_for(Option::is_some).await; } => {
                while let Ok(data) = rx.try_recv() {
                    if write_deadline(&mut writer, &data).await.is_err() {
                        break;
                    }
                }
                break Ok(());
            }
            _ = async { if let Some(at) = redraw_at { tokio::time::sleep_until(at).await } else { std::future::pending::<()>().await } } => {
                // Another resize still running (a phone tab, a nudge): try again once it is over.
                redraw_at = None;
                if proc.redraw_now() == super::pty::Redraw::Busy {
                    redraw_at = Some(tokio::time::Instant::now() + SIZE_QUIET);
                } else {
                    redrawn = true;
                }
            }
            read = reader.read(&mut buf) => match read {
                Ok(0) | Err(_) => break Ok(()),
                Ok(n) => match decoder.feed(&buf[..n]) {
                    Ok(frames) => pending = frames,
                    Err(e) => break Err(e),
                },
            },
        }
    };
    drop(guard);
    // The phone takes the size back (its latest, if a phone tab is open; see `winsize`).
    drop(claim);
    let _ = tokio::time::timeout(WRITE_DEADLINE, writer.flush()).await;
    let _ = tokio::time::timeout(WRITE_DEADLINE, writer.shutdown()).await;
    log(&format!("cbox viewer: close {}", proc.name));
    result
}

// ------------------------------------------------------------------ WezTerm: a tab per session in the user's own WezTerm

/// Workspace of the Claude Box tabs in the user's WezTerm (the hook's `WORKSPACE`; tests keep the two equal).
#[cfg_attr(not(test), allow(dead_code))]
pub const WORKSPACE: &str = "Claude Box";
/// The hook the user's `.wezterm.lua` loads (header of the file: the one line, what it accepts).
pub const HOOK: &str = include_str!("wezterm-hook.lua");
/// Where pc-agent keeps the hook, under its runtime dir (`%LOCALAPPDATA%\home-hub`).
pub const HOOK_NAME: &str = "wezterm-hook.lua";
/// `<runtime>\wez-requests`: `<id>.json` requests in, `<id>.result` answers out.
pub const REQUEST_DIR: &str = "wez-requests";
const MAX_TITLE_CHARS: usize = 40;
/// Polls ([`WezDesk::pause`] apart) for the hook's answer while the user's WezTerm runs (it polls every 0.5 s,
/// from 3 s after their GUI got its window).
const ANSWER_POLLS: u32 = 50;
/// The phone's message when their WezTerm is not open: Show on PC never starts it (feedback: never a new
/// WezTerm server; their launcher would start their mux server too when that is down).
pub const WEZTERM_NOT_OPEN: &str = "WezTerm is not open on the PC. Open it there first, then tap again.";
/// Request/answer files left behind (a timed-out request, an answer nobody read) go after this.
const STALE: Duration = Duration::from_secs(300);
const MAX_ANSWER: u64 = 4096;
/// Polls ([`WezDesk::pause`] apart) for the new tab's viewer to attach (cmd + pc-agent start, handshake).
const ATTACH_POLLS: u32 = 150;

/// Chat names by session, set by `Manager::show` right before it calls the window opener (the opener
/// only gets the session id and the ticket).
static TITLES: Mutex<std::collections::BTreeMap<String, String>> = Mutex::new(std::collections::BTreeMap::new());

pub fn remember_title(session: &str, name: &str) {
    TITLES.lock().unwrap_or_else(|e| e.into_inner()).insert(session.to_owned(), name.to_owned());
}

fn remembered_title(session: &str) -> String {
    TITLES.lock().unwrap_or_else(|e| e.into_inner()).get(session).cloned().unwrap_or_default()
}

/// The chat title sent with a request (the hook ignores it since 1.8.1): one line, no control or bidi/format characters (the user's tab-title format reads a
/// leading `\x1f` as a colour label), at most [`MAX_TITLE_CHARS`]; `Claude <short id>` when empty.
pub fn tab_title(name: &str, session: &str) -> String {
    let hidden = |c: char| {
        c.is_control() || matches!(c, '\u{200B}'..='\u{200F}' | '\u{202A}'..='\u{202E}' | '\u{2060}'..='\u{2069}' | '\u{FEFF}')
    };
    let clean: String = name.chars().map(|c| if hidden(c) { ' ' } else { c }).collect();
    let words = clean.split_whitespace().collect::<Vec<_>>().join(" ");
    if words.is_empty() {
        return format!("Claude {}", session.chars().take(8).collect::<String>());
    }
    if words.chars().count() <= MAX_TITLE_CHARS {
        return words;
    }
    let cut: String = words.chars().take(MAX_TITLE_CHARS - 1).collect();
    format!("{}…", cut.trim_end())
}

/// Keep `<runtime>\wezterm-hook.lua` equal to the embedded hook. True when it was (re)written.
pub fn install_hook(runtime: &std::path::Path) -> std::io::Result<bool> {
    super::guide::write_if_changed(&runtime.join(HOOK_NAME), HOOK.as_bytes())
}

/// A `show` request for the hook. It builds the command line itself and checks every field again.
/// `live`: ticket ids of the PC viewers attached to the session now, comma-separated (the hook
/// focuses the chat's existing tab only if the viewer it started there is one of them).
pub fn request_body(session: &str, ticket: &str, title: &str, live: &[String], test_pipe: bool) -> String {
    json!({"v": 1, "kind": "show", "session": session, "ticket": ticket, "title": title, "live": live.join(","), "test_pipe": test_pipe})
        .to_string()
}

/// Drop `<id>.json` into `dir`: written as `<id>.json.tmp`, then renamed, so the hook (which reads only
/// `*.json`) never sees half a request. Returns the id.
pub fn write_request(dir: &std::path::Path, body: &str) -> std::io::Result<String> {
    std::fs::create_dir_all(dir)?;
    let id = hex(&random_bytes::<16>());
    let tmp = dir.join(format!("{id}.json.tmp"));
    std::fs::write(&tmp, body)?;
    if let Err(e) = std::fs::rename(&tmp, dir.join(format!("{id}.json"))) {
        let _ = std::fs::remove_file(&tmp);
        return Err(e);
    }
    Ok(id)
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum Opened {
    /// A new tab (pane id in the user's mux).
    Spawned(u64),
    /// The chat's tab was still open: focused. `viewer`: the ticket id of the viewer it runs.
    Reused { pane: u64, viewer: String },
}

/// The hook's `{"ok": true, "pane": N, "reused": false}`, `{"ok": true, "pane": N, "reused": true,
/// "viewer": "<ticket id>"}` or `{"ok": false, "error": ".."}`.
pub fn parse_answer(text: &str) -> Result<Opened, String> {
    let answer: Value = serde_json::from_str(text.trim()).map_err(|_| "WezTerm sent an unreadable answer".to_owned())?;
    if answer["ok"] == true {
        let pane = answer["pane"].as_u64().ok_or("WezTerm sent an unreadable answer")?;
        if answer["reused"] != true {
            return Ok(Opened::Spawned(pane));
        }
        let viewer = answer["viewer"].as_str().filter(|v| v.len() == 16 && v.bytes().all(|b| matches!(b, b'0'..=b'9' | b'a'..=b'f')));
        return viewer.map(|v| Opened::Reused { pane, viewer: v.to_owned() }).ok_or_else(|| "WezTerm sent an unreadable answer".to_owned());
    }
    let why: String = answer["error"].as_str().unwrap_or("failed").chars().filter(|c| !c.is_control()).take(80).collect();
    Err(format!("WezTerm: {why}"))
}

/// The answer to request `id`, if there is one (read once, then removed).
fn take_answer(dir: &std::path::Path, id: &str) -> Option<Result<Opened, String>> {
    use std::io::Read;
    let path = dir.join(format!("{id}.result"));
    let mut text = String::new();
    std::fs::File::open(&path).ok()?.take(MAX_ANSWER).read_to_string(&mut text).ok()?;
    let _ = std::fs::remove_file(&path);
    Some(parse_answer(&text))
}

/// Remove request/answer files older than [`STALE`].
fn prune(dir: &std::path::Path) {
    let Ok(entries) = std::fs::read_dir(dir) else { return };
    for entry in entries.flatten() {
        let name = entry.file_name();
        let name = name.to_string_lossy();
        let ours = [".json", ".result", ".tmp"].iter().any(|s| name.ends_with(s));
        let old = entry.metadata().and_then(|m| m.modified()).ok().and_then(|t| t.elapsed().ok()).is_some_and(|age| age > STALE);
        if ours && old {
            let _ = std::fs::remove_file(entry.path());
        }
    }
}

/// the user's WezTerm as pc-agent sees it; Windows runs the real thing, tests a fake.
pub trait WezDesk {
    /// Their WezTerm GUI (the process that runs the hook) is running.
    fn running(&self) -> bool;
    /// Wait between polls for the answer.
    fn pause(&self);
}

/// Ask the hook in the user's WezTerm for the session's tab (focus it, or a new tab in the Claude Box
/// workspace of their mux) and wait for its answer. WezTerm not running: [`WEZTERM_NOT_OPEN`], nothing
/// started and no request left for a WezTerm opened later. Err (shown on the phone) when nothing
/// answers; the request is withdrawn then.
pub fn request_tab(dir: &std::path::Path, desk: &dyn WezDesk, body: &str) -> Result<Opened, String> {
    prune(dir);
    if !desk.running() {
        return Err(WEZTERM_NOT_OPEN.into());
    }
    let id = write_request(dir, body).map_err(|e| format!("could not write the WezTerm request: {e}"))?;
    let request = dir.join(format!("{id}.json"));
    let mut polls = ANSWER_POLLS;
    let mut extended = false;
    loop {
        if let Some(answer) = take_answer(dir, &id) {
            return answer;
        }
        if polls == 0 {
            // Taken but not answered yet (a slow spawn): wait one more round.
            if !extended && !request.exists() {
                extended = true;
                polls = ANSWER_POLLS;
                continue;
            }
            break;
        }
        polls -= 1;
        desk.pause();
    }
    let _ = std::fs::remove_file(&request);
    Err("the user's WezTerm did not answer (is the Home Hub line in .wezterm.lua?)".into())
}

/// The broker's side of one `show`: which PC viewers are attached, what became of the ticket.
pub trait Viewers {
    /// Ticket ids of the PC viewers (named-pipe connections) attached to the session now.
    fn live(&self) -> Vec<String>;
    /// The ticket's viewer: None while unused, Ok once attached, Err(why) when refused.
    fn outcome(&self) -> Option<Result<(), &'static str>>;
    /// Give up on the ticket (a late viewer is refused).
    fn revoke(&self);
}

/// [`Viewers`] from the pipe server's own state.
pub struct BrokerViewers<'a> {
    pub tickets: &'a Tickets,
    pub session: &'a str,
    pub ticket: &'a str,
}

impl Viewers for BrokerViewers<'_> {
    fn live(&self) -> Vec<String> {
        self.tickets.attached(self.session)
    }
    fn outcome(&self) -> Option<Result<(), &'static str>> {
        self.tickets.outcome(self.ticket)
    }
    fn revoke(&self) {
        self.tickets.revoke(self.ticket);
    }
}

/// One `show` at a time: a second tap waits, then finds the first tap's tab live and focuses it.
static SHOWING: Mutex<()> = Mutex::new(());

/// `show`: the session's tab in the user's WezTerm (see [`request_tab`]). The tab runs
/// `pc-agent.exe view <id> <ticket>`, built by the hook; the request carries only the checked session
/// id, the ticket, the chat title, the attached PC viewers and whether this is the test agent's pipe.
/// Ok only once the broker confirms a viewer: the new tab's (its ticket attached) or, for a focused
/// tab, the one that tab runs; else Err with the reason (shown on the phone).
pub fn open_in_wezterm(dir: &std::path::Path, desk: &dyn WezDesk, session: &str, ticket: &str, viewers: &dyn Viewers) -> Result<Opened, String> {
    if !valid_session_id(session) || parse_ticket(ticket).is_none() {
        return Err("bad session id or ticket".into());
    }
    let _one = SHOWING.lock().unwrap_or_else(|p| p.into_inner());
    let title = tab_title(&remembered_title(session), session);
    let test_pipe = std::env::var("HOME_HUB_VIEW_PIPE").is_ok_and(|p| p == PIPE_NAME_TEST);
    let live = viewers.live();
    let opened = request_tab(dir, desk, &request_body(session, ticket, &title, &live, test_pipe));
    match opened {
        Ok(Opened::Reused { pane, viewer }) if live.contains(&viewer) && viewers.live().contains(&viewer) => {
            viewers.revoke();
            Ok(Opened::Reused { pane, viewer })
        }
        Ok(Opened::Reused { .. }) => {
            viewers.revoke();
            Err("the PC tab had closed; tap Show on PC again".into())
        }
        Ok(Opened::Spawned(pane)) => {
            for _ in 0..ATTACH_POLLS {
                match viewers.outcome() {
                    Some(Ok(())) => return Ok(Opened::Spawned(pane)),
                    Some(Err(why)) => return Err(why.into()),
                    None => desk.pause(),
                }
            }
            viewers.revoke();
            match viewers.outcome() {
                Some(Ok(())) => Ok(Opened::Spawned(pane)),
                Some(Err(why)) => Err(why.into()),
                None => Err("the PC tab opened but did not connect to the chat".into()),
            }
        }
        Err(e) => {
            viewers.revoke();
            Err(e)
        }
    }
}

// ------------------------------------------------------------------ Windows: pipe server, client, window

#[cfg(windows)]
mod win {
    use super::*;
    use std::path::Path;
    use std::sync::atomic::{AtomicBool, Ordering};
    use tokio::net::windows::named_pipe::{ClientOptions, NamedPipeServer, ServerOptions};
    use tokio::sync::Semaphore;
    use windows::Win32::Foundation::{BOOL, HANDLE, HLOCAL, LocalFree};
    use windows::Win32::Security::Authorization::{
        ConvertStringSecurityDescriptorToSecurityDescriptorW, SDDL_REVISION_1,
    };
    use windows::Win32::Security::{PSECURITY_DESCRIPTOR, SECURITY_ATTRIBUTES};
    use windows::Win32::System::Console::{
        ATTACH_PARENT_PROCESS, AttachConsole, CONSOLE_MODE, CONSOLE_SCREEN_BUFFER_INFO, DISABLE_NEWLINE_AUTO_RETURN,
        ENABLE_PROCESSED_OUTPUT, ENABLE_VIRTUAL_TERMINAL_INPUT, ENABLE_VIRTUAL_TERMINAL_PROCESSING,
        ENABLE_WINDOW_INPUT, GetConsoleScreenBufferInfo, SetConsoleCP, SetConsoleMode, SetConsoleOutputCP,
        SetConsoleTitleW,
    };
    use windows::core::{HSTRING, w};

    const SDDL: &str = "D:P(A;;GA;;;SY)(A;;GA;;;OW)";
    const ERROR_PIPE_BUSY: i32 = 231;

    /// SYSTEM + the owner only. The descriptor lives as long as the returned guard.
    struct Security(PSECURITY_DESCRIPTOR, SECURITY_ATTRIBUTES);

    impl Security {
        fn new() -> std::io::Result<Box<Self>> {
            let mut descriptor = PSECURITY_DESCRIPTOR::default();
            unsafe {
                ConvertStringSecurityDescriptorToSecurityDescriptorW(&HSTRING::from(SDDL), SDDL_REVISION_1, &mut descriptor, None)
            }
            .map_err(std::io::Error::other)?;
            let attrs = SECURITY_ATTRIBUTES {
                nLength: std::mem::size_of::<SECURITY_ATTRIBUTES>() as u32,
                lpSecurityDescriptor: descriptor.0,
                bInheritHandle: BOOL(0),
            };
            Ok(Box::new(Self(descriptor, attrs)))
        }
    }

    // SAFETY: the descriptor is an owned LocalAlloc block, read-only after creation, used by one task.
    unsafe impl Send for Security {}

    impl Drop for Security {
        fn drop(&mut self) {
            unsafe {
                let _ = LocalFree(HLOCAL(self.0.0));
            }
        }
    }

    fn instance(name: &str, security: &mut Security, first: bool) -> std::io::Result<NamedPipeServer> {
        let mut options = ServerOptions::new();
        // MAX_CONNECTIONS served + the one waiting instance that always holds the name.
        options.first_pipe_instance(first).reject_remote_clients(true).max_instances(MAX_CONNECTIONS + 1);
        unsafe { options.create_with_security_attributes_raw(name, (&mut security.1 as *mut SECURITY_ATTRIBUTES).cast()) }
    }

    /// Create the next waiting instance, retrying with backoff (never gives up; `available` is off
    /// while it can't).
    async fn next_instance(name: &str, security: &mut Security, available: &AtomicBool, log: &Logger) -> NamedPipeServer {
        let mut delay = Duration::from_millis(250);
        loop {
            match instance(name, security, false) {
                Ok(server) => {
                    if !available.swap(true, Ordering::SeqCst) {
                        log("cbox viewer pipe: listening again");
                    }
                    return server;
                }
                Err(e) => {
                    if available.swap(false, Ordering::SeqCst) {
                        log(&format!("cbox viewer pipe: cannot create an instance, retrying: {e}"));
                    }
                    tokio::time::sleep(delay).await;
                    delay = (delay * 2).min(Duration::from_secs(30));
                }
            }
        }
    }

    /// Bind the pipe now (fails if someone else holds the name) and serve it until the runtime
    /// stops. A connection is admitted (slot taken) before the waiting instance is connected, the
    /// next waiting instance is created before the connected one is handed off, and a failure to
    /// create one is retried rather than ending the listener.
    pub fn spawn_server(
        name: &str,
        tickets: Arc<Tickets>,
        lookup: Lookup,
        log: Logger,
        available: Arc<AtomicBool>,
    ) -> std::io::Result<tokio::task::JoinHandle<()>> {
        let mut security = Security::new()?;
        let first = instance(name, &mut security, true)?;
        available.store(true, Ordering::SeqCst);
        let name = name.to_owned();
        let slots = Arc::new(Semaphore::new(MAX_CONNECTIONS));
        Ok(tokio::spawn(async move {
            let mut waiting = first;
            loop {
                let Ok(permit) = slots.clone().acquire_owned().await else { return };
                if waiting.connect().await.is_err() {
                    // Broken instance: replace it first so the name is never released.
                    let next = next_instance(&name, &mut security, &available, &log).await;
                    drop(std::mem::replace(&mut waiting, next));
                    drop(permit);
                    continue;
                }
                let next = next_instance(&name, &mut security, &available, &log).await;
                let connected = std::mem::replace(&mut waiting, next);
                let (tickets, lookup, log) = (tickets.clone(), lookup.clone(), log.clone());
                tokio::spawn(async move {
                    if let Err(e) = serve_conn(connected, tickets, lookup, log.clone()).await {
                        log(&format!("cbox viewer: {e}"));
                    }
                    drop(permit);
                });
            }
        }))
    }

    /// The real [`WezDesk`]: the user's `wezterm-gui.exe`.
    struct Desk;

    impl WezDesk for Desk {
        fn running(&self) -> bool {
            use windows::Win32::System::Diagnostics::ToolHelp::{
                CreateToolhelp32Snapshot, PROCESSENTRY32W, Process32FirstW, Process32NextW, TH32CS_SNAPPROCESS,
            };
            // SAFETY: plain Win32 calls; the snapshot handle is closed below, the entry is sized.
            unsafe {
                let Ok(snap) = CreateToolhelp32Snapshot(TH32CS_SNAPPROCESS, 0) else { return true };
                let mut entry = PROCESSENTRY32W { dwSize: std::mem::size_of::<PROCESSENTRY32W>() as u32, ..Default::default() };
                let mut found = false;
                let mut more = Process32FirstW(snap, &mut entry).is_ok();
                while more && !found {
                    let len = entry.szExeFile.iter().position(|c| *c == 0).unwrap_or(entry.szExeFile.len());
                    found = String::from_utf16_lossy(&entry.szExeFile[..len]).eq_ignore_ascii_case("wezterm-gui.exe");
                    more = Process32NextW(snap, &mut entry).is_ok();
                }
                let _ = windows::Win32::Foundation::CloseHandle(snap);
                found
            }
        }

        fn pause(&self) {
            std::thread::sleep(Duration::from_millis(100));
        }
    }

    /// `show` on pc: the session's tab in the user's own, already open WezTerm ([`open_in_wezterm`]);
    /// `requests` is `<runtime>\wez-requests`.
    pub fn open_window(requests: &Path, session: &str, ticket: &str, viewers: &dyn Viewers) -> Result<(), String> {
        open_in_wezterm(requests, &Desk, session, ticket, viewers).map(drop)
    }

    fn handle(file: &std::fs::File) -> HANDLE {
        use std::os::windows::io::AsRawHandle;
        HANDLE(file.as_raw_handle())
    }

    fn console_size(out: &std::fs::File) -> Option<(u16, u16)> {
        let mut info = CONSOLE_SCREEN_BUFFER_INFO::default();
        unsafe { GetConsoleScreenBufferInfo(handle(out), &mut info) }.ok()?;
        let cols = (info.srWindow.Right - info.srWindow.Left + 1).max(1) as u16;
        let rows = (info.srWindow.Bottom - info.srWindow.Top + 1).max(1) as u16;
        Some((cols, rows))
    }

    enum Up {
        Input(Vec<u8>),
        Resize(u16, u16),
    }

    /// Dial the pipe, waiting while every instance is busy (bounded).
    pub async fn dial(pipe: &str) -> Result<tokio::net::windows::named_pipe::NamedPipeClient, &'static str> {
        let deadline = Instant::now() + Duration::from_secs(10);
        loop {
            match ClientOptions::new().open(pipe) {
                Ok(client) => return Ok(client),
                Err(e) if e.raw_os_error() == Some(ERROR_PIPE_BUSY) && Instant::now() < deadline => {
                    tokio::time::sleep(Duration::from_millis(100)).await
                }
                Err(e) if e.raw_os_error() == Some(ERROR_PIPE_BUSY) => return Err("[Home Hub: too many PC windows are open]"),
                Err(_) => return Err("[Home Hub: pc-agent is not running]"),
            }
        }
    }

    /// `pc-agent.exe view <session id> <ticket>` (GUI-subsystem binary: borrow the parent cmd.exe
    /// console). Never reads the hub token. Always exits 0: the WezTerm tab running it then closes
    /// whatever their `exit_behavior` (`CloseOnCleanExit` would keep a failed viewer's tab open); a
    /// failure is shown in the tab for 3 s and `show` tells the phone why.
    pub fn view_main(args: &[String]) -> i32 {
        let _code = view(args);
        0
    }

    fn view(args: &[String]) -> i32 {
        let [session, ticket] = args else { return 2 };
        if !valid_session_id(session) || parse_ticket(ticket).is_none() {
            return 2;
        }
        if unsafe { AttachConsole(ATTACH_PARENT_PROCESS) }.is_err() {
            return 3;
        }
        let open = |name: &str| std::fs::OpenOptions::new().read(true).write(true).open(name);
        let (Ok(conin), Ok(mut conout)) = (open("CONIN$"), open("CONOUT$")) else { return 3 };
        unsafe {
            let _ = SetConsoleCP(65001);
            let _ = SetConsoleOutputCP(65001);
            let _ = SetConsoleTitleW(w!("Home Hub Claude"));
            let _ = SetConsoleMode(handle(&conin), ENABLE_VIRTUAL_TERMINAL_INPUT | ENABLE_WINDOW_INPUT);
            let _ = SetConsoleMode(
                handle(&conout),
                CONSOLE_MODE(ENABLE_PROCESSED_OUTPUT.0 | ENABLE_VIRTUAL_TERMINAL_PROCESSING.0 | DISABLE_NEWLINE_AUTO_RETURN.0),
            );
        }
        let say = |out: &mut std::fs::File, text: &str| {
            let _ = std::io::Write::write_all(out, text.as_bytes());
        };
        let Ok(runtime) = tokio::runtime::Builder::new_current_thread().enable_all().build() else { return 5 };
        let pipe = std::env::var("HOME_HUB_VIEW_PIPE").ok().filter(|p| p == PIPE_NAME_TEST).unwrap_or_else(|| PIPE_NAME.to_owned());
        let (session, ticket) = (session.clone(), ticket.clone());
        runtime.block_on(async move {
            let client = match dial(&pipe).await {
                Ok(client) => client,
                Err(message) => {
                    say(&mut conout, &format!("{message}\r\n"));
                    tokio::time::sleep(Duration::from_secs(3)).await;
                    return 6;
                }
            };
            let (cols, rows) = console_size(&conout).unwrap_or((120, 40));
            let (mut reader, mut writer, early) = match client_handshake(client, &session, &ticket, cols, rows).await {
                Ok(parts) => parts,
                Err(message) => {
                    say(&mut conout, &format!("[Home Hub: {message}]\r\n"));
                    tokio::time::sleep(Duration::from_secs(3)).await;
                    return 7;
                }
            };
            if std::io::Write::write_all(&mut conout, &early).is_err() {
                return 8;
            }
            let (tx, mut up) = tokio::sync::mpsc::channel::<Up>(64);
            let input_tx = tx.clone();
            std::thread::spawn(move || {
                let mut conin = conin;
                let mut buf = [0u8; 4096];
                while let Ok(n) = std::io::Read::read(&mut conin, &mut buf) {
                    if n == 0 || input_tx.blocking_send(Up::Input(buf[..n].to_vec())).is_err() {
                        break;
                    }
                }
            });
            let size_out = conout.try_clone();
            std::thread::spawn(move || {
                let Ok(out) = size_out else { return };
                let mut last = (cols, rows);
                loop {
                    std::thread::sleep(Duration::from_millis(250));
                    if let Some(size) = console_size(&out).filter(|s| *s != last) {
                        last = size;
                        if tx.blocking_send(Up::Resize(size.0, size.1)).is_err() {
                            break;
                        }
                    }
                }
            });
            let mut buf = vec![0u8; 16384];
            loop {
                tokio::select! {
                    read = reader.read(&mut buf) => match read {
                        Ok(0) | Err(_) => return 0,
                        Ok(n) => {
                            if std::io::Write::write_all(&mut conout, &buf[..n]).is_err() {
                                return 8;
                            }
                        }
                    },
                    Some(item) = up.recv() => {
                        let frame = match item {
                            Up::Input(data) => Frame::Input(data),
                            Up::Resize(c, r) => Frame::Resize(c, r),
                        };
                        if writer.write_all(&encode(&frame)).await.is_err() {
                            return 0;
                        }
                    }
                }
            }
        })
    }

    #[cfg(test)]
    mod tests {
        use super::*;
        use crate::cbox::pty::{PtyHost, Spawn};

        /// Real named pipe + real ConPTY, no window: ticket handshake, repaint, typed input echoed;
        /// a bad ticket gets nothing; a squatting server can't pass the client's check.
        #[tokio::test(flavor = "multi_thread", worker_threads = 2)]
        async fn pipe_round_trip_without_a_window() {
            let name = format!(r"\\.\pipe\home-hub-cbox-view-fixtest-{}", std::process::id());
            let host = PtyHost::new();
            let id = "0a1b2c3d-0000-4000-8000-000000000001";
            let proc = host
                .spawn("cb-0a1b2c3d", id, Spawn::new(vec!["cmd.exe".into(), "/d".into(), "/q".into(), "/k".into()], std::env::temp_dir()))
                .unwrap();
            let p = proc.clone();
            let lookup: Lookup = Arc::new(move |sid| (sid == id).then(|| p.clone()));
            let tickets = Tickets::new(TICKET_TTL);
            let available = Arc::new(AtomicBool::new(false));
            let _server = spawn_server(&name, tickets.clone(), lookup, Arc::new(|_| {}), available.clone()).unwrap();
            assert!(available.load(Ordering::SeqCst));
            let other = Arc::new(AtomicBool::new(false));
            assert!(spawn_server(&name, Tickets::new(TICKET_TTL), Arc::new(|_| None), Arc::new(|_| {}), other.clone()).is_err(), "first instance only");
            assert!(!other.load(Ordering::SeqCst), "a listener that did not bind is not available");
            // A made-up ticket: the server closes without sending anything.
            let fake = format!("{}.{}", "0".repeat(16), "1".repeat(64));
            let bad = dial(&name).await.unwrap();
            assert!(client_handshake(bad, id, &fake, 80, 24).await.is_err());
            // A real ticket: repaint + echo of typed input.
            let ticket = tickets.issue(id);
            let good = dial(&name).await.unwrap();
            let (mut reader, mut writer, mut seen) = client_handshake(good, id, &ticket, 100, 30).await.unwrap();
            writer.write_all(&encode(&Frame::Input(b"echo k2pipe\r".to_vec()))).await.unwrap();
            let mut buf = [0u8; 4096];
            let found = tokio::time::timeout(Duration::from_secs(15), async {
                loop {
                    let n = reader.read(&mut buf).await.unwrap();
                    assert!(n > 0, "closed early");
                    seen.extend_from_slice(&buf[..n]);
                    if String::from_utf8_lossy(&seen).matches("k2pipe").count() >= 2 {
                        return;
                    }
                }
            })
            .await;
            assert!(found.is_ok(), "{}", String::from_utf8_lossy(&seen));
            assert_eq!(proc.viewers(), 1);
            // Single use.
            let again = dial(&name).await.unwrap();
            assert!(client_handshake(again, id, &ticket, 80, 24).await.is_err());
            drop(reader);
            drop(writer);
            host.kill_all();
        }

        /// 1.9.1: a PC window whose pane takes its real size right after the hello makes the program
        /// redraw there once more (one column wider, then back to the window's size).
        #[tokio::test(flavor = "multi_thread", worker_threads = 2)]
        async fn an_early_resize_is_followed_by_one_redraw() {
            let name = format!(r"\\.\pipe\home-hub-cbox-view-fixearly-{}", std::process::id());
            let host = PtyHost::new();
            let id = "0a1b2c3d-0000-4000-8000-000000000002";
            let proc = host
                .spawn("cb-0a1b2c3d-early", id, Spawn::new(vec!["cmd.exe".into(), "/d".into(), "/q".into(), "/k".into()], std::env::temp_dir()))
                .unwrap();
            let p = proc.clone();
            let lookup: Lookup = Arc::new(move |sid| (sid == id).then(|| p.clone()));
            let tickets = Tickets::new(TICKET_TTL);
            let _server = spawn_server(&name, tickets.clone(), lookup, Arc::new(|_| {}), Arc::new(AtomicBool::new(false))).unwrap();
            let ticket = tickets.issue(id);
            let client = dial(&name).await.unwrap();
            // Born 80x24 (the hello), then the pane's real size.
            let (mut reader, mut writer, _) = client_handshake(client, id, &ticket, 80, 24).await.unwrap();
            let drain = tokio::spawn(async move {
                let mut buf = [0u8; 4096];
                while matches!(reader.read(&mut buf).await, Ok(n) if n > 0) {}
            });
            writer.write_all(&encode(&Frame::Resize(130, 40))).await.unwrap();
            let mut seen = vec![proc.size()];
            let deadline = Instant::now() + Duration::from_secs(8);
            while Instant::now() < deadline {
                let now = proc.size();
                if seen.last() != Some(&now) {
                    seen.push(now);
                }
                if seen.contains(&(131, 40)) && now == (130, 40) && !proc.resizing() {
                    break;
                }
                tokio::time::sleep(Duration::from_millis(5)).await;
            }
            assert!(seen.contains(&(131, 40)), "no redraw nudge after the early resize: {seen:?}");
            assert_eq!(proc.size(), (130, 40), "back at the window's size: {seen:?}");
            drop(writer);
            drain.abort();
            host.kill_all();
        }

        /// More clients than slots: the listener keeps running and serves again once slots free.
        #[tokio::test(flavor = "multi_thread", worker_threads = 2)]
        async fn listener_survives_more_clients_than_slots() {
            let name = format!(r"\\.\pipe\home-hub-cbox-view-fixcap-{}", std::process::id());
            let tickets = Tickets::new(TICKET_TTL);
            let available = Arc::new(AtomicBool::new(false));
            let _server = spawn_server(&name, tickets.clone(), Arc::new(|_| None), Arc::new(|_| {}), available.clone()).unwrap();
            let mut held = Vec::new();
            for _ in 0..MAX_CONNECTIONS + 3 {
                match ClientOptions::new().open(&name) {
                    Ok(c) => held.push(c),
                    Err(e) => assert_eq!(e.raw_os_error(), Some(ERROR_PIPE_BUSY), "{e}"),
                }
                tokio::time::sleep(Duration::from_millis(30)).await;
            }
            assert!(held.len() >= MAX_CONNECTIONS, "{}", held.len());
            tokio::time::sleep(Duration::from_millis(200)).await;
            assert!(available.load(Ordering::SeqCst), "listener still up");
            drop(held);
            // Idle clients hit the handshake timeout; afterwards a fresh client is served.
            tokio::time::sleep(HELLO_TIMEOUT + Duration::from_secs(1)).await;
            let id = "0a1b2c3d-0000-4000-8000-000000000009";
            let ticket = tickets.issue(id);
            let client = dial(&name).await.unwrap();
            // No such session after a good handshake: the server says so, proving it was served.
            let (mut reader, _writer, mut seen) = client_handshake(client, id, &ticket, 80, 24).await.unwrap();
            let _ = tokio::time::timeout(Duration::from_secs(5), reader.read_to_end(&mut seen)).await;
            assert!(String::from_utf8_lossy(&seen).contains("not running"), "{}", String::from_utf8_lossy(&seen));
        }
    }
}

#[cfg(windows)]
pub use win::{open_window, spawn_server, view_main};

// ------------------------------------------------------------------ Linux (pc-arch): unix socket, client, kitty tab

/// The phone's message when no kitty runs on the PC: Show on PC never starts a terminal.
#[cfg_attr(not(unix), allow(dead_code))]
pub const PC_TERMINAL_NOT_OPEN: &str = "Open a terminal on the PC first, then tap again.";

/// pc-arch (the Linux design notes §6): the same broker over a unix socket, and the viewer opened
/// as a new tab in the user's running kitty (`kitty @ launch --type=tab`), never a new kitty, tmux server or
/// tmux session. Why a kitty tab and not `tmux new-window` in the session the user looks at: his tmux has
/// the status bar off and no keys but Alt+Q (= `kill-session`), so a new window would cover his pane
/// with no way back, and Alt+Q there would kill his own shell or Claude with it. A kitty tab sits
/// beside his tabs; closing it (Alt+Q outside tmux-pane is kitty's `close_window`) ends only the viewer.
#[cfg(unix)]
pub mod unix {
    use super::*;
    use std::os::unix::fs::{DirBuilderExt, FileTypeExt, MetadataExt, PermissionsExt};
    use std::path::{Path, PathBuf};
    use std::sync::atomic::{AtomicBool, Ordering};
    use tokio::net::{UnixListener, UnixStream};
    use tokio::sync::Semaphore;

    /// Env the opener sets in the tab (`--env`): the broker's socket path.
    pub const SOCK_ENV: &str = "HOME_HUB_VIEW_SOCK";
    /// the user's kitty.conf `listen_on unix:/tmp/kitty-main-{kitty_pid}`.
    pub const KITTY_SOCKET_PREFIX: &str = "kitty-main-";
    const KITTY_TIMEOUT: Duration = Duration::from_secs(5);

    fn my_uid() -> u32 {
        // SAFETY: geteuid has no preconditions and cannot fail.
        unsafe { libc::geteuid() }
    }

    /// `$XDG_RUNTIME_DIR/home-hub/view.sock`, else `<state base>/home-hub/view/view.sock` (only absolute
    /// bases count).
    pub fn socket_path() -> Option<PathBuf> {
        if let Some(run) = std::env::var_os("XDG_RUNTIME_DIR").map(PathBuf::from).filter(|p| p.is_absolute()) {
            return Some(run.join("home-hub").join("view.sock"));
        }
        let base = PathBuf::from(super::super::registry::state_base()?);
        Some(base.join("home-hub").join("view").join("view.sock"))
    }

    /// The socket's dir is a real dir (no symlink) owned by us with no group/other bits.
    fn private_dir(dir: &Path) -> Result<(), String> {
        let meta = std::fs::symlink_metadata(dir).map_err(|e| format!("{}: {e}", dir.display()))?;
        if !meta.is_dir() || meta.uid() != my_uid() || meta.mode() & 0o077 != 0 {
            return Err(format!("{} is not a private dir of ours", dir.display()));
        }
        Ok(())
    }

    /// A unix socket file owned by us (not a symlink).
    fn our_socket(path: &Path) -> bool {
        std::fs::symlink_metadata(path).is_ok_and(|m| m.file_type().is_socket() && m.uid() == my_uid())
    }

    /// Create the 0700 dir (tightening one of ours), remove a stale socket only if nothing answers on
    /// it, bind, chmod 0600.
    fn bind(path: &Path) -> std::io::Result<UnixListener> {
        let dir = path.parent().filter(|d| path.is_absolute() && !d.as_os_str().is_empty()).ok_or_else(|| std::io::Error::other("socket path must be absolute"))?;
        std::fs::DirBuilder::new().recursive(true).mode(0o700).create(dir)?;
        if let Ok(meta) = std::fs::symlink_metadata(dir)
            && meta.is_dir()
            && meta.uid() == my_uid()
            && meta.mode() & 0o077 != 0
        {
            std::fs::set_permissions(dir, std::fs::Permissions::from_mode(0o700))?;
        }
        private_dir(dir).map_err(std::io::Error::other)?;
        if std::fs::symlink_metadata(path).is_ok() {
            if !our_socket(path) {
                return Err(std::io::Error::other(format!("{} exists and is not our socket", path.display())));
            }
            if std::os::unix::net::UnixStream::connect(path).is_ok() {
                return Err(std::io::Error::new(std::io::ErrorKind::AddrInUse, "another agent serves the PC window"));
            }
            std::fs::remove_file(path)?;
        }
        let listener = UnixListener::bind(path)?;
        std::fs::set_permissions(path, std::fs::Permissions::from_mode(0o600))?;
        Ok(listener)
    }

    /// Bind `path` now (fails if another agent answers there) and serve it until the runtime stops:
    /// at most [`MAX_CONNECTIONS`] at once, a peer whose uid (`SO_PEERCRED`) is not ours is dropped
    /// before a byte is read, every other connection goes to [`serve_conn`].
    pub fn spawn_server(
        path: &Path,
        tickets: Arc<Tickets>,
        lookup: Lookup,
        log: Logger,
        available: Arc<AtomicBool>,
    ) -> std::io::Result<tokio::task::JoinHandle<()>> {
        let listener = bind(path)?;
        available.store(true, Ordering::SeqCst);
        let slots = Arc::new(Semaphore::new(MAX_CONNECTIONS));
        Ok(tokio::spawn(async move {
            let mut delay = Duration::from_millis(250);
            loop {
                let Ok(permit) = slots.clone().acquire_owned().await else { return };
                let stream = match listener.accept().await {
                    Ok((stream, _)) => {
                        if !available.swap(true, Ordering::SeqCst) {
                            log("cbox viewer socket: listening again");
                        }
                        delay = Duration::from_millis(250);
                        stream
                    }
                    Err(e) => {
                        if available.swap(false, Ordering::SeqCst) {
                            log(&format!("cbox viewer socket: accept failed, retrying: {e}"));
                        }
                        drop(permit);
                        tokio::time::sleep(delay).await;
                        delay = (delay * 2).min(Duration::from_secs(30));
                        continue;
                    }
                };
                if stream.peer_cred().map(|c| c.uid()).ok() != Some(my_uid()) {
                    log("cbox viewer socket: refused a peer of another user");
                    continue;
                }
                let (tickets, lookup, log) = (tickets.clone(), lookup.clone(), log.clone());
                tokio::spawn(async move {
                    if let Err(e) = serve_conn(stream, tickets, lookup, log.clone()).await {
                        log(&format!("cbox viewer: {e}"));
                    }
                    drop(permit);
                });
            }
        }))
    }

    /// Connect to the broker: the dir must be ours and private, the file our socket, and the listener
    /// (`SO_PEERCRED`) of our uid before any byte is sent. The handshake then makes the server prove
    /// the ticket first.
    pub async fn dial(path: &Path) -> Result<UnixStream, &'static str> {
        let dir = path.parent().filter(|_| path.is_absolute()).ok_or("[home hub: bad socket path]")?;
        if private_dir(dir).is_err() || !our_socket(path) {
            return Err("[home hub: pc-agent is not running]");
        }
        let stream = UnixStream::connect(path).await.map_err(|_| "[home hub: pc-agent is not running]")?;
        if stream.peer_cred().map(|c| c.uid()).ok() != Some(my_uid()) {
            return Err("[home hub: the PC window socket is not pc-agent's]");
        }
        Ok(stream)
    }

    /// The tty in raw mode while it lives; restored on drop (every return path of [`view`]).
    struct RawTty {
        fd: i32,
        saved: libc::termios,
    }

    impl RawTty {
        fn enter(fd: i32) -> Option<Self> {
            // SAFETY: termios is plain data; tcgetattr fills it or fails (then it is not used).
            let mut saved: libc::termios = unsafe { std::mem::zeroed() };
            if unsafe { libc::tcgetattr(fd, &mut saved) } != 0 {
                return None;
            }
            let mut raw = saved;
            // SAFETY: cfmakeraw/tcsetattr on a termios read from this fd.
            unsafe { libc::cfmakeraw(&mut raw) };
            (unsafe { libc::tcsetattr(fd, libc::TCSANOW, &raw) } == 0).then_some(Self { fd, saved })
        }
    }

    impl Drop for RawTty {
        fn drop(&mut self) {
            // SAFETY: restores the attributes read in `enter` on the same fd.
            unsafe { libc::tcsetattr(self.fd, libc::TCSANOW, &self.saved) };
        }
    }

    fn tty_size(fd: i32) -> Option<(u16, u16)> {
        // SAFETY: TIOCGWINSZ fills a winsize or fails.
        let mut ws: libc::winsize = unsafe { std::mem::zeroed() };
        (unsafe { libc::ioctl(fd, libc::TIOCGWINSZ, &mut ws) } == 0 && ws.ws_col > 0 && ws.ws_row > 0).then_some((ws.ws_col, ws.ws_row))
    }

    fn out(data: &[u8]) -> bool {
        use std::io::Write;
        let mut stdout = std::io::stdout().lock();
        stdout.write_all(data).and_then(|_| stdout.flush()).is_ok()
    }

    enum Up {
        Input(Vec<u8>),
        Resize(u16, u16),
    }

    /// `pc-agent view <session id> <ticket>` in the kitty tab. Never reads the hub token. Always exits
    /// 0 (a failure is shown in the tab for 3 s; `show` tells the phone why), so the tab closes.
    pub fn view_main(args: &[String]) -> i32 {
        let _code = view(args);
        0
    }

    fn view(args: &[String]) -> i32 {
        let [session, ticket] = args else { return 2 };
        if !valid_session_id(session) || parse_ticket(ticket).is_none() {
            return 2;
        }
        let Some(path) = std::env::var_os(SOCK_ENV).map(PathBuf::from).or_else(socket_path) else { return 3 };
        let Ok(runtime) = tokio::runtime::Builder::new_current_thread().enable_all().build() else { return 5 };
        let (session, ticket) = (session.clone(), ticket.clone());
        let _raw = RawTty::enter(0);
        out(b"\x1b]2;home hub Claude\x07");
        runtime.block_on(async move {
            let fail = |message: String| async move {
                out(format!("{message}\r\n").as_bytes());
                tokio::time::sleep(Duration::from_secs(3)).await;
            };
            let stream = match dial(&path).await {
                Ok(stream) => stream,
                Err(message) => {
                    fail(message.to_owned()).await;
                    return 6;
                }
            };
            let (cols, rows) = tty_size(1).unwrap_or((120, 40));
            let (mut reader, mut writer, early) = match client_handshake(stream, &session, &ticket, cols, rows).await {
                Ok(parts) => parts,
                Err(message) => {
                    fail(format!("[home hub: {message}]")).await;
                    return 7;
                }
            };
            if !out(&early) {
                return 8;
            }
            let (tx, mut up) = tokio::sync::mpsc::channel::<Up>(64);
            let input_tx = tx.clone();
            std::thread::spawn(move || {
                let mut buf = [0u8; 4096];
                while let Ok(n) = std::io::Read::read(&mut std::io::stdin().lock(), &mut buf) {
                    if n == 0 || input_tx.blocking_send(Up::Input(buf[..n].to_vec())).is_err() {
                        break;
                    }
                }
            });
            // A size poll instead of SIGWINCH (no tokio `signal` feature needed).
            std::thread::spawn(move || {
                let mut last = (cols, rows);
                loop {
                    std::thread::sleep(Duration::from_millis(250));
                    if let Some(size) = tty_size(1).filter(|s| *s != last) {
                        last = size;
                        if tx.blocking_send(Up::Resize(size.0, size.1)).is_err() {
                            break;
                        }
                    }
                }
            });
            let mut buf = vec![0u8; 16384];
            loop {
                tokio::select! {
                    read = reader.read(&mut buf) => match read {
                        Ok(0) | Err(_) => return 0,
                        Ok(n) => if !out(&buf[..n]) { return 8 },
                    },
                    Some(item) = up.recv() => {
                        let frame = match item {
                            Up::Input(data) => Frame::Input(data),
                            Up::Resize(c, r) => Frame::Resize(c, r),
                        };
                        if writer.write_all(&encode(&frame)).await.is_err() {
                            return 0;
                        }
                    }
                }
            }
        })
    }

    // -------------------------------------------------------------- opener: a tab in the user's kitty

    /// the user's running kitty as the opener sees it; Linux runs the real one, tests a fake.
    pub trait KittyDesk: Send + Sync {
        /// The remote-control socket of the user's kitty, None when no kitty of his runs.
        fn socket(&self) -> Option<PathBuf>;
        /// `kitty @ --to unix:<socket> <args>`: stdout, or Err with why.
        fn run(&self, socket: &Path, args: &[&str]) -> Result<String, String>;
        /// Wait between polls for the new tab's viewer.
        fn pause(&self);
    }

    /// The real kitty: `/tmp/kitty-main-<pid>` sockets that are ours and whose pid is a live kitty
    /// process of ours; the newest when there are several.
    pub struct SystemKitty;

    impl KittyDesk for SystemKitty {
        fn socket(&self) -> Option<PathBuf> {
            let mut found: Vec<(std::time::SystemTime, PathBuf)> = Vec::new();
            for entry in std::fs::read_dir("/tmp").ok()?.flatten() {
                let name = entry.file_name();
                let Some(pid) = name.to_str().and_then(|n| n.strip_prefix(KITTY_SOCKET_PREFIX)) else { continue };
                if pid.is_empty() || !pid.bytes().all(|b| b.is_ascii_digit()) {
                    continue;
                }
                let path = entry.path();
                let proc_dir = PathBuf::from(format!("/proc/{pid}"));
                let kitty = std::fs::read_to_string(proc_dir.join("comm")).is_ok_and(|c| c.trim_end() == "kitty")
                    && std::fs::metadata(&proc_dir).is_ok_and(|m| m.uid() == my_uid());
                if kitty && our_socket(&path) {
                    let when = std::fs::symlink_metadata(&path).and_then(|m| m.modified()).unwrap_or(std::time::UNIX_EPOCH);
                    found.push((when, path));
                }
            }
            found.into_iter().max().map(|(_, path)| path)
        }

        fn run(&self, socket: &Path, args: &[&str]) -> Result<String, String> {
            let exe = ["/usr/bin/kitty", "/usr/local/bin/kitty"].into_iter().find(|p| Path::new(p).is_file()).unwrap_or("kitty");
            let mut child = std::process::Command::new(exe)
                .arg("@")
                .arg("--to")
                .arg(format!("unix:{}", socket.display()))
                .args(args)
                .env_remove("KITTY_LISTEN_ON")
                .stdin(std::process::Stdio::null())
                .stdout(std::process::Stdio::piped())
                .stderr(std::process::Stdio::piped())
                .spawn()
                .map_err(|e| format!("kitty: {e}"))?;
            let deadline = Instant::now() + KITTY_TIMEOUT;
            loop {
                match child.try_wait() {
                    Ok(Some(_)) => break,
                    Ok(None) if Instant::now() < deadline => std::thread::sleep(Duration::from_millis(20)),
                    _ => {
                        let _ = child.kill();
                        let _ = child.wait();
                        return Err("kitty did not answer".into());
                    }
                }
            }
            let output = child.wait_with_output().map_err(|e| format!("kitty: {e}"))?;
            if output.status.success() {
                Ok(String::from_utf8_lossy(&output.stdout).into_owned())
            } else {
                let why: String = String::from_utf8_lossy(&output.stderr).chars().filter(|c| !c.is_control()).take(120).collect();
                Err(format!("kitty: {}", why.trim()))
            }
        }

        fn pause(&self) {
            std::thread::sleep(Duration::from_millis(100));
        }
    }

    /// Our own binary for the tab to run: `current_exe()` on Linux reads `<path> (deleted)` once a
    /// deploy swapped the file in place; the new binary at `<path>` is the one to run then (Show on
    /// PC keeps working without a restart). Any other path is used as given.
    fn live_exe(exe: &Path) -> PathBuf {
        match exe.to_str().and_then(|s| s.strip_suffix(" (deleted)")).map(PathBuf::from) {
            Some(p) if p.is_file() => p,
            _ => exe.to_path_buf(),
        }
    }

    struct Tab {
        socket: PathBuf,
        window: u64,
        /// Ticket id of the viewer the tab runs.
        viewer: String,
    }

    /// `show` for a phone chat on pc-arch: focus the chat's tab while its viewer is attached, else a
    /// new tab in the user's kitty running `<exe> view <id> <ticket>` with [`SOCK_ENV`] set.
    pub struct KittyOpener {
        desk: Arc<dyn KittyDesk>,
        view_sock: PathBuf,
        exe: PathBuf,
        tabs: Mutex<HashMap<String, Tab>>,
    }

    impl KittyOpener {
        pub fn new(desk: Arc<dyn KittyDesk>, view_sock: PathBuf, exe: PathBuf) -> Self {
            Self { desk, view_sock, exe, tabs: Mutex::default() }
        }

        fn tabs(&self) -> std::sync::MutexGuard<'_, HashMap<String, Tab>> {
            self.tabs.lock().unwrap_or_else(|e| e.into_inner())
        }

        /// Ok only once the broker confirms a viewer (the new tab's, or the focused tab's); else Err with
        /// the reason, [`PC_TERMINAL_NOT_OPEN`] when no kitty runs (nothing is run then).
        pub fn open(&self, session: &str, ticket: &str, viewers: &dyn Viewers) -> Result<(), String> {
            if !valid_session_id(session) || parse_ticket(ticket).is_none() {
                return Err("bad session id or ticket".into());
            }
            let _one = SHOWING.lock().unwrap_or_else(|p| p.into_inner());
            let Some(socket) = self.desk.socket() else {
                viewers.revoke();
                return Err(PC_TERMINAL_NOT_OPEN.into());
            };
            let known = self.tabs().get(session).filter(|t| t.socket == socket).map(|t| (t.window, t.viewer.clone()));
            if let Some((window, viewer)) = known
                && viewers.live().contains(&viewer)
            {
                let target = format!("id:{window}");
                if self.desk.run(&socket, &["focus-window", "--match", &target]).is_ok() && viewers.live().contains(&viewer) {
                    viewers.revoke();
                    return Ok(());
                }
            }
            self.tabs().remove(session);
            let title = tab_title(&remembered_title(session), session);
            let exe_path = live_exe(&self.exe);
            let (tab_title, env, exe) = (format!("--tab-title={title}"), format!("--env={SOCK_ENV}={}", self.view_sock.display()), exe_path.to_string_lossy());
            let args = ["launch", "--type=tab", &tab_title, &env, &exe, "view", session, ticket];
            // No control characters anywhere, and nothing ending in `;` (tmux would read it as a command
            // separator, should this argv ever go through tmux).
            if !exe_path.is_absolute() || args.iter().any(|a| a.ends_with(';') || a.chars().any(char::is_control)) {
                viewers.revoke();
                return Err("refused an unsafe PC tab command".into());
            }
            let window = match self.desk.run(&socket, &args).map(|out| out.trim().parse::<u64>()) {
                Ok(Ok(window)) => window,
                Ok(Err(_)) => {
                    viewers.revoke();
                    return Err("kitty sent an unreadable answer".into());
                }
                Err(e) => {
                    viewers.revoke();
                    return Err(e);
                }
            };
            let mut outcome = None;
            for _ in 0..ATTACH_POLLS {
                outcome = viewers.outcome();
                if outcome.is_some() {
                    break;
                }
                self.desk.pause();
            }
            if outcome.is_none() {
                viewers.revoke();
                outcome = viewers.outcome();
            }
            match outcome {
                Some(Ok(())) => {
                    let viewer = parse_ticket(ticket).map(|(id, _)| id).unwrap_or_default();
                    self.tabs().insert(session.to_owned(), Tab { socket, window, viewer });
                    Ok(())
                }
                Some(Err(why)) => Err(why.into()),
                None => Err("the PC tab opened but did not connect to the chat".into()),
            }
        }
    }

    #[cfg(test)]
    mod tests {
        use super::*;
        use crate::cbox::pty::{PtyHost, Spawn};

        const ID: &str = "0a1b2c3d-0000-4000-8000-0000000000a7";

        fn cat_host() -> (Arc<PtyHost>, Lookup) {
            let host = PtyHost::new();
            let proc = host
                .spawn("cb-0a1b2c3d-s7", ID, Spawn::new(vec!["sh".into(), "-c".into(), "echo SCREEN-S7; stty -echo; exec cat".into()], std::env::temp_dir()))
                .unwrap();
            let lookup: Lookup = Arc::new(move |sid| (sid == ID).then(|| proc.clone()));
            (host, lookup)
        }

        /// Real unix socket + real PTY `cat`: a valid ticket attaches and relays; the same ticket a second
        /// time is refused; a second listener on the same path is refused; the files are private.
        #[tokio::test(flavor = "multi_thread", worker_threads = 2)]
        async fn unix_round_trip_and_single_use_ticket() {
            let dir = tempfile::tempdir().unwrap();
            let path = dir.path().join("run").join("view.sock");
            let (host, lookup) = cat_host();
            let tickets = Tickets::new(TICKET_TTL);
            let available = Arc::new(AtomicBool::new(false));
            let _server = spawn_server(&path, tickets.clone(), lookup, Arc::new(|_| {}), available.clone()).unwrap();
            assert!(available.load(Ordering::SeqCst));
            assert_eq!(std::fs::metadata(&path).unwrap().mode() & 0o777, 0o600);
            assert_eq!(std::fs::metadata(path.parent().unwrap()).unwrap().mode() & 0o777, 0o700);
            let other = Arc::new(AtomicBool::new(false));
            assert!(spawn_server(&path, Tickets::new(TICKET_TTL), Arc::new(|_| None), Arc::new(|_| {}), other.clone()).is_err(), "a live listener is never replaced");
            assert!(!other.load(Ordering::SeqCst));

            let ticket = tickets.issue(ID);
            let (mut reader, mut writer, mut seen) = client_handshake(dial(&path).await.unwrap(), ID, &ticket, 100, 30).await.unwrap();
            writer.write_all(&encode(&Frame::Input(b"k2unix\n".to_vec()))).await.unwrap();
            let mut buf = [0u8; 4096];
            let found = tokio::time::timeout(Duration::from_secs(15), async {
                while !String::from_utf8_lossy(&seen).contains("k2unix") {
                    let n = reader.read(&mut buf).await.unwrap();
                    assert!(n > 0, "closed early");
                    seen.extend_from_slice(&buf[..n]);
                }
            })
            .await;
            assert!(found.is_ok(), "{}", String::from_utf8_lossy(&seen));
            assert_eq!(tickets.outcome(&ticket), Some(Ok(())));
            assert!(client_handshake(dial(&path).await.unwrap(), ID, &ticket, 80, 24).await.is_err(), "one use only");
            drop((reader, writer));
            host.kill_all();
        }

        /// A client with the right ticket id but a wrong proof gets the server's proof line and then
        /// nothing: no terminal byte, the ticket is not spent as attached.
        #[tokio::test(flavor = "multi_thread", worker_threads = 2)]
        async fn a_wrong_proof_gets_no_terminal_byte() {
            let dir = tempfile::tempdir().unwrap();
            let path = dir.path().join("view.sock");
            let (host, lookup) = cat_host();
            let tickets = Tickets::new(TICKET_TTL);
            let _server = spawn_server(&path, tickets.clone(), lookup, Arc::new(|_| {}), Arc::new(AtomicBool::new(false))).unwrap();
            let ticket = tickets.issue(ID);
            let (id_part, _) = parse_ticket(&ticket).unwrap();
            let mut client = dial(&path).await.unwrap();
            client.write_all(&encode(&hello(ID, &id_part, &[3u8; 32], 80, 24))).await.unwrap();
            let mut line = Vec::new();
            let mut buf = [0u8; 512];
            while !line.contains(&b'\n') {
                let n = client.read(&mut buf).await.unwrap();
                assert!(n > 0);
                line.extend_from_slice(&buf[..n]);
            }
            assert!(line.ends_with(b"\n"), "only the proof line before the auth");
            client.write_all(&encode(&Frame::Auth(json!({"proof": hex(&[0u8; 32])})))).await.unwrap();
            let mut rest = Vec::new();
            let _ = tokio::time::timeout(Duration::from_secs(5), client.read_to_end(&mut rest)).await;
            assert!(rest.is_empty(), "terminal bytes after a wrong proof: {}", String::from_utf8_lossy(&rest));
            assert_ne!(tickets.outcome(&ticket), Some(Ok(())));
            host.kill_all();
        }

        #[derive(Default)]
        struct FakeKitty {
            socket: Option<PathBuf>,
            runs: Mutex<Vec<Vec<String>>>,
        }

        impl KittyDesk for FakeKitty {
            fn socket(&self) -> Option<PathBuf> {
                self.socket.clone()
            }
            fn run(&self, _socket: &Path, args: &[&str]) -> Result<String, String> {
                self.runs.lock().unwrap().push(args.iter().map(|a| a.to_string()).collect());
                Ok(if args[0] == "launch" { "7\n".into() } else { String::new() })
            }
            fn pause(&self) {}
        }

        struct FakeViewers<'a> {
            tickets: &'a Arc<Tickets>,
            session: &'a str,
            ticket: &'a str,
            attach: bool,
        }

        impl Viewers for FakeViewers<'_> {
            fn live(&self) -> Vec<String> {
                self.tickets.attached(self.session)
            }
            fn outcome(&self) -> Option<Result<(), &'static str>> {
                if self.attach {
                    // The new tab's viewer: attach it through the broker's own commit.
                    let id = parse_ticket(self.ticket).unwrap().0;
                    std::mem::forget(self.tickets.commit(&id, self.session));
                }
                self.tickets.outcome(self.ticket)
            }
            fn revoke(&self) {
                self.tickets.revoke(self.ticket);
            }
        }

        fn opener(kitty: &Arc<FakeKitty>) -> KittyOpener {
            KittyOpener::new(kitty.clone(), PathBuf::from("/run/user/1000/home-hub/view.sock"), PathBuf::from("/opt/pc-agent"))
        }

        #[test]
        fn no_kitty_is_the_409_message_and_nothing_runs() {
            let kitty = Arc::new(FakeKitty::default());
            let tickets = Tickets::new(TICKET_TTL);
            let ticket = tickets.issue(ID);
            let viewers = FakeViewers { tickets: &tickets, session: ID, ticket: &ticket, attach: true };
            assert_eq!(opener(&kitty).open(ID, &ticket, &viewers), Err(PC_TERMINAL_NOT_OPEN.to_owned()));
            assert!(kitty.runs.lock().unwrap().is_empty(), "no launch without a kitty");
            assert!(tickets.commit(&parse_ticket(&ticket).unwrap().0, ID).is_none(), "the ticket is revoked");
        }

        #[test]
        fn a_second_show_focuses_the_attached_tab_and_launches_nothing() {
            let kitty = Arc::new(FakeKitty { socket: Some(PathBuf::from("/tmp/kitty-main-1")), ..Default::default() });
            let tickets = Tickets::new(TICKET_TTL);
            let opener = opener(&kitty);
            let first = tickets.issue(ID);
            opener.open(ID, &first, &FakeViewers { tickets: &tickets, session: ID, ticket: &first, attach: true }).unwrap();
            {
                let runs = kitty.runs.lock().unwrap();
                assert_eq!(runs.len(), 1);
                assert_eq!(runs[0][..2], ["launch", "--type=tab"]);
                assert_eq!(runs[0][3], "--env=HOME_HUB_VIEW_SOCK=/run/user/1000/home-hub/view.sock");
                assert_eq!(runs[0][4..], ["/opt/pc-agent", "view", ID, first.as_str()]);
            }
            let second = tickets.issue(ID);
            opener.open(ID, &second, &FakeViewers { tickets: &tickets, session: ID, ticket: &second, attach: false }).unwrap();
            let runs = kitty.runs.lock().unwrap();
            assert_eq!(runs.len(), 2, "{runs:?}");
            assert_eq!(runs[1], ["focus-window", "--match", "id:7"]);
            assert!(tickets.commit(&parse_ticket(&second).unwrap().0, ID).is_none(), "the unused ticket is revoked");
        }
    }
}

#[cfg(unix)]
pub use unix::{spawn_server, view_main};

#[cfg(not(windows))]
pub fn open_window(
    _requests: &std::path::Path,
    _session: &str,
    _ticket: &str,
    _viewers: &dyn Viewers,
) -> Result<(), String> {
    Err("windows only".into())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn frames_round_trip_and_reject_garbage() {
        let frames = [
            hello("s", "t", &[1, 2], 80, 24),
            Frame::Input(b"abc".to_vec()),
            Frame::Resize(120, 40),
            Frame::Input(vec![]),
            Frame::Auth(json!({"proof": "ab"})),
        ];
        let wire: Vec<u8> = frames.iter().flat_map(encode).collect();
        let mut d = Decoder::default();
        let mut got = Vec::new();
        for byte in &wire {
            got.extend(d.feed(std::slice::from_ref(byte)).unwrap());
        }
        assert_eq!(got, frames);
        let big = encode(&Frame::Input(vec![b'x'; MAX_PAYLOAD * 2 + 5]));
        let parts = Decoder::default().feed(&big).unwrap();
        assert_eq!(parts.len(), 3);
        assert!(Decoder::default().feed(&[9, 0, 0]).is_err());
        assert!(Decoder::default().feed(&[KIND_RESIZE, 0, 1, 5]).is_err());
        assert!(Decoder::default().feed(&[KIND_INPUT, 0xff, 0xff]).is_err());
        assert!(Decoder::default().feed(&[KIND_HELLO, 0, 1, b'{']).is_err());
        assert_eq!(size_of(&json!({"cols": 0, "rows": 5})), None);
        assert_eq!(size_of(&json!({"cols": 80, "rows": 24})), Some((80, 24)));
    }

    #[test]
    fn tickets_are_scoped_short_lived_and_single_use() {
        let tickets = Tickets::new(Duration::from_secs(60));
        let a = "0a1b2c3d-0000-4000-8000-000000000001";
        let b = "0a1b2c3d-0000-4000-8000-000000000002";
        let ticket = tickets.issue(a);
        let (id, secret) = parse_ticket(&ticket).unwrap();
        assert_eq!(tickets.secret(&id, a), Some(secret));
        assert_eq!(tickets.secret(&id, b), None, "scoped to one session");
        assert!(tickets.commit(&id, b).is_none(), "committed only for its own session");
        let pc = tickets.commit(&id, a).expect("first use");
        assert!(tickets.commit(&id, a).is_none(), "single use");
        assert_eq!(tickets.secret(&id, a), None);
        assert_eq!(tickets.attached(a), vec![id.clone()]);
        assert!(tickets.attached(b).is_empty());
        drop(pc);
        assert!(tickets.attached(a).is_empty(), "the connection ended: no longer attached");
        let short = Tickets::new(Duration::ZERO);
        let (id, _) = parse_ticket(&short.issue(a)).unwrap();
        assert_eq!(short.secret(&id, a), None, "expired");
        assert!(parse_ticket("nope").is_none());
        assert!(parse_ticket(&format!("{}.{}", "z".repeat(16), "1".repeat(64))).is_none());
        for _ in 0..MAX_TICKETS + 5 {
            tickets.issue(a);
        }
        assert!(tickets.len() <= MAX_TICKETS);
    }

    /// A viewer for a session that is not running: refused, and `show` learns why.
    #[tokio::test]
    async fn a_refused_viewer_settles_its_ticket_with_the_reason() {
        let tickets = Tickets::new(TICKET_TTL);
        let session = "0a1b2c3d-0000-4000-8000-000000000001";
        let ticket = tickets.issue(session);
        let lookup: Lookup = Arc::new(|_| None);
        let (client, server) = tokio::io::duplex(4096);
        let task = tokio::spawn(serve_conn(server, tickets.clone(), lookup, Arc::new(|_| {})));
        let _ = client_handshake(client, session, &ticket, 80, 24).await;
        assert_eq!(task.await.unwrap(), Err("no such session"));
        assert_eq!(tickets.outcome(&ticket), Some(Err("this Claude session is not running")));
    }

    /// The client never sends the secret, and stops at once when the server can't prove it.
    #[tokio::test]
    async fn a_squatting_server_learns_nothing() {
        let tickets = Tickets::new(TICKET_TTL);
        let session = "0a1b2c3d-0000-4000-8000-000000000001";
        let ticket = tickets.issue(session);
        let (_, secret) = parse_ticket(&ticket).unwrap();
        let (client, mut squatter) = tokio::io::duplex(1 << 16);
        let handshake = tokio::spawn(async move { client_handshake(client, session, &ticket, 80, 24).await.map(|_| ()) });
        let mut got = vec![0u8; 4096];
        let n = squatter.read(&mut got).await.unwrap();
        got.truncate(n);
        let secret_hex = hex(&secret);
        assert!(!String::from_utf8_lossy(&got).contains(&secret_hex), "secret on the wire");
        let token_file_never_read = !String::from_utf8_lossy(&got).contains("token");
        assert!(token_file_never_read);
        // A guessed proof is refused and nothing else is sent.
        squatter.write_all(format!("{}\n", json!({"nonce": hex(&[7u8; 32]), "proof": hex(&[0u8; 32])})).as_bytes()).await.unwrap();
        assert!(handshake.await.unwrap().is_err());
        let mut rest = Vec::new();
        let _ = tokio::time::timeout(Duration::from_millis(300), squatter.read_to_end(&mut rest)).await;
        assert!(rest.is_empty(), "client sent more after a failed server proof");
    }

    #[cfg(unix)]
    #[tokio::test(flavor = "multi_thread", worker_threads = 2)]
    async fn relay_needs_a_ticket_and_exact_session_then_echoes_and_resizes() {
        use crate::cbox::pty::{PtyHost, Spawn};
        let host = PtyHost::new();
        let id = "0a1b2c3d-0000-4000-8000-000000000001";
        let proc = host
            .spawn("cb-0a1b2c3d", id, Spawn::new(vec!["sh".into(), "-c".into(), "stty -echo; exec cat".into()], std::env::temp_dir()))
            .unwrap();
        let p = proc.clone();
        let lookup: Lookup = Arc::new(move |sid| (sid == id).then(|| p.clone()));
        let tickets = Tickets::new(TICKET_TTL);
        let log: Logger = Arc::new(|_| {});
        let serve = |tickets: &Arc<Tickets>| {
            let (client, server) = tokio::io::duplex(1 << 16);
            (client, tokio::spawn(serve_conn(server, tickets.clone(), lookup.clone(), log.clone())))
        };
        // A ticket for another session, a made-up ticket, a non-hello first frame: refused.
        let other = tickets.issue("0a1b2c3d-0000-4000-8000-000000000002");
        let (client, task) = serve(&tickets);
        assert!(client_handshake(client, id, &other, 80, 24).await.is_err());
        assert_eq!(task.await.unwrap(), Err("bad ticket"));
        let (mut client, task) = serve(&tickets);
        client.write_all(&encode(&Frame::Input(b"x".to_vec()))).await.unwrap();
        assert_eq!(task.await.unwrap(), Err("first frame is not a hello"));
        // A client that skips the proof gets no output and is refused.
        let ticket = tickets.issue(id);
        let (id_part, _) = parse_ticket(&ticket).unwrap();
        let (mut client, task) = serve(&tickets);
        client.write_all(&encode(&hello(id, &id_part, &[3u8; 32], 80, 24))).await.unwrap();
        let mut line = vec![0u8; 512];
        let n = client.read(&mut line).await.unwrap();
        assert!(line[..n].ends_with(b"\n"));
        client.write_all(&encode(&Frame::Auth(json!({"proof": hex(&[0u8; 32])})))).await.unwrap();
        assert_eq!(task.await.unwrap(), Err("bad proof"));
        // Good: resize from the hello, input right after the auth, echo back, resize frame.
        let (client, task) = serve(&tickets);
        let (mut reader, mut writer, mut seen) = client_handshake(client, id, &ticket, 90, 30).await.unwrap();
        writer.write_all(&encode(&Frame::Input(b"k2view\n".to_vec()))).await.unwrap();
        let mut buf = [0u8; 4096];
        tokio::time::timeout(Duration::from_secs(10), async {
            while !String::from_utf8_lossy(&seen).contains("k2view") {
                let n = reader.read(&mut buf).await.unwrap();
                assert!(n > 0);
                seen.extend_from_slice(&buf[..n]);
            }
        })
        .await
        .expect("echo");
        assert_eq!(proc.viewers(), 1);
        assert_eq!(proc.info().attached, 1);
        assert_eq!(proc.size(), (90, 30), "the PC window's size from its hello");
        // A phone tab can't shrink it while the window is open (1.8.2, see `winsize`).
        let phone = proc.phone_claim();
        assert_eq!(phone.resize((40, 20)), None);
        drop(phone);
        assert_eq!(tickets.outcome(&ticket), Some(Ok(())), "show learns the viewer attached");
        assert_eq!(tickets.outcome(&other), None, "a refused handshake settles nothing");
        assert_eq!(tickets.attached(id), vec![id_part.clone()], "listed as an attached PC viewer");
        // show gives up while the viewer is between auth and attach (e.g. a slow resize): refused.
        let late = tickets.issue(id);
        let (late_tickets, late_ticket, p) = (tickets.clone(), late.clone(), proc.clone());
        let revoking: Lookup = Arc::new(move |_| {
            late_tickets.revoke(&late_ticket);
            Some(p.clone())
        });
        let (client2, server2) = tokio::io::duplex(65536);
        let task2 = tokio::spawn(serve_conn(server2, tickets.clone(), revoking, Arc::new(|_| {})));
        let _ = client_handshake(client2, id, &late, 80, 24).await;
        assert_eq!(task2.await.unwrap(), Err("ticket already used"));
        assert_eq!(tickets.outcome(&late), None);
        assert_eq!(proc.viewers(), 1, "never attached");
        writer.write_all(&encode(&Frame::Resize(70, 20))).await.unwrap();
        for _ in 0..250 {
            if proc.size() == (70, 20) { break; }
            tokio::time::sleep(Duration::from_millis(20)).await;
        }
        assert_eq!(proc.size(), (70, 20), "the PC window follows its pane");
        // The child exiting ends the relay.
        proc.kill().unwrap();
        assert!(tokio::time::timeout(Duration::from_secs(10), task).await.expect("relay ended").unwrap().is_ok());
        assert_eq!(proc.viewers(), 0);
        assert!(tickets.attached(id).is_empty(), "the connection ended");
        host.kill_all();
    }

    /// A viewer that stops reading is dropped after the write deadline instead of holding its slot.
    #[cfg(unix)]
    #[tokio::test(flavor = "multi_thread", worker_threads = 2)]
    async fn stalled_viewer_is_dropped() {
        use crate::cbox::pty::{PtyHost, Spawn};
        let host = PtyHost::new();
        let id = "0a1b2c3d-0000-4000-8000-000000000003";
        let proc = host
            .spawn("cb-0a1b2c3d", id, Spawn::new(vec!["sh".into(), "-c".into(), "stty -echo; while :; do echo flood-flood-flood-flood; done".into()], std::env::temp_dir()))
            .unwrap();
        let p = proc.clone();
        let lookup: Lookup = Arc::new(move |sid| (sid == id).then(|| p.clone()));
        let tickets = Tickets::new(TICKET_TTL);
        let ticket = tickets.issue(id);
        let (client, server) = tokio::io::duplex(4096);
        let task = tokio::spawn(serve_conn(server, tickets.clone(), lookup, Arc::new(|_| {})));
        let (_reader, _writer, _) = client_handshake(client, id, &ticket, 80, 24).await.unwrap();
        // Never read again: the relay must give up on its own.
        let ended = tokio::time::timeout(WRITE_DEADLINE * 3, task).await;
        assert!(ended.is_ok(), "stalled viewer kept its slot");
        assert_eq!(ended.unwrap().unwrap(), Err("write stalled"));
        host.kill_all();
    }

    // ---------------------------------------------------------------- WezTerm tabs

    const SID: &str = "bddccb48-7d52-49e4-a068-0a1dfb2e439a";

    #[test]
    fn titles_are_one_clean_line() {
        assert_eq!(tab_title("  my   chat \n name ", SID), "my chat name");
        assert_eq!(tab_title("\x1fRed\x1fsneaky", SID), "Red sneaky", "no colour-label prefix");
        assert_eq!(tab_title("a\x1b]0;evil\x07b", SID), "a ]0;evil b");
        assert_eq!(tab_title("abc\u{202E}def\u{200B}", SID), "abc def");
        assert_eq!(tab_title(" \t\r\n", SID), "Claude bddccb48");
        assert_eq!(tab_title("", SID), "Claude bddccb48");
        let long = tab_title(&"word ".repeat(30), SID);
        assert!(long.chars().count() <= MAX_TITLE_CHARS, "{long}");
        assert!(long.ends_with('…') && !long.contains(" …"), "{long}");
        assert_eq!(tab_title("ქართული ჩატი", SID), "ქართული ჩატი");
        assert_eq!(tab_title(&"ჩ".repeat(MAX_TITLE_CHARS), SID).chars().count(), MAX_TITLE_CHARS);
    }

    #[test]
    fn show_passes_the_chat_name() {
        // TITLES is process-wide and tests run in parallel: a session id no other test uses.
        let sid = "5e55a0e1-0000-4000-8000-000000000001";
        remember_title(sid, "  from   show ");
        assert_eq!(tab_title(&remembered_title(sid), sid), "from show");
        assert_eq!(remembered_title("ffffffff-0000-4000-8000-000000000000"), "");
    }

    fn names(dir: &std::path::Path) -> Vec<String> {
        let mut names: Vec<String> = std::fs::read_dir(dir).map_or_else(|_| Vec::new(), |rd| {
            rd.flatten().map(|e| e.file_name().to_string_lossy().into_owned()).collect()
        });
        names.sort();
        names
    }

    /// The hook as a fake: acts only while the GUI "runs", answers on its `delay`-th pause, reads each
    /// `*.json` once and deletes it (like the real one), answers with `reply(body)` (None: takes the
    /// request but never answers).
    struct FakeDesk {
        dir: std::path::PathBuf,
        running: std::cell::Cell<bool>,
        pauses: std::cell::Cell<u32>,
        delay: u32,
        reply: fn(&Value) -> Option<String>,
        seen: std::cell::RefCell<Vec<Value>>,
    }

    impl FakeDesk {
        fn new(dir: &std::path::Path, running: bool, reply: fn(&Value) -> Option<String>) -> Self {
            Self { dir: dir.to_owned(), running: running.into(), pauses: 0.into(), delay: 3, reply, seen: Default::default() }
        }
    }

    impl WezDesk for FakeDesk {
        fn running(&self) -> bool {
            self.running.get()
        }
        fn pause(&self) {
            self.pauses.set(self.pauses.get() + 1);
            if !self.running.get() || self.pauses.get() < self.delay {
                return;
            }
            for name in names(&self.dir).into_iter().filter(|n| n.ends_with(".json")) {
                let path = self.dir.join(&name);
                let body: Value = serde_json::from_str(&std::fs::read_to_string(&path).unwrap()).unwrap();
                std::fs::remove_file(&path).unwrap();
                if let Some(answer) = (self.reply)(&body) {
                    std::fs::write(self.dir.join(name.replace(".json", ".result")), answer).unwrap();
                }
                self.seen.borrow_mut().push(body);
            }
        }
    }

    fn ticket() -> String {
        format!("{}.{}", "ab".repeat(8), "cd".repeat(32))
    }

    #[test]
    fn a_request_is_written_whole_and_carries_only_checked_fields() {
        let dir = tempfile::tempdir().unwrap();
        let reqs = dir.path().join(REQUEST_DIR);
        let id = write_request(&reqs, &request_body(SID, &ticket(), "my chat", &["ab".repeat(8), "cd".repeat(8)], false)).unwrap();
        assert_eq!(id.len(), 32);
        assert!(id.chars().all(|c| c.is_ascii_hexdigit()), "the hook accepts only [%w-] names");
        assert_eq!(names(&reqs), vec![format!("{id}.json")], "no temp file left behind");
        let body: Value = serde_json::from_str(&std::fs::read_to_string(reqs.join(format!("{id}.json"))).unwrap()).unwrap();
        assert_eq!(body, json!({"v": 1, "kind": "show", "session": SID, "ticket": ticket(), "title": "my chat", "live": format!("{},{}", "ab".repeat(8), "cd".repeat(8)), "test_pipe": false}));
        assert!(body.get("exe").is_none() && body.get("args").is_none(), "the hook builds the command, never the request");
    }

    #[test]
    fn answers_parse_strictly() {
        assert_eq!(parse_answer(r#"{"ok":true,"pane":7,"reused":false}"#), Ok(Opened::Spawned(7)));
        assert_eq!(
            parse_answer(r#"{"ok":true,"pane":7,"reused":true,"viewer":"0123456789abcdef"}"#),
            Ok(Opened::Reused { pane: 7, viewer: "0123456789abcdef".into() })
        );
        assert!(parse_answer(r#"{"ok":true,"pane":7,"reused":true}"#).is_err(), "a focused tab names its viewer");
        assert!(parse_answer(r#"{"ok":true,"pane":7,"reused":true,"viewer":"0123456789ABCDEF"}"#).is_err());
        assert_eq!(parse_answer(r#"{"ok":false,"error":"bad request"}"#), Err("WezTerm: bad request".into()));
        assert_eq!(parse_answer("{\"ok\":false,\"error\":\"a\\nb\"}"), Err("WezTerm: ab".into()), "no control characters to the phone");
        assert!(parse_answer(r#"{"ok":true}"#).is_err(), "no pane id");
        assert!(parse_answer("garbage").is_err());
        assert!(parse_answer(r#"{"ok":"true","pane":1}"#).is_err(), "ok must be the boolean");
    }

    fn spawned(_: &Value) -> Option<String> {
        Some(r#"{"ok":true,"pane":12,"reused":false}"#.into())
    }

    #[test]
    fn running_wezterm_opens_the_tab_through_the_hook() {
        let dir = tempfile::tempdir().unwrap();
        let desk = FakeDesk::new(dir.path(), true, spawned);
        let body = request_body(SID, &ticket(), "t", &[], false);
        assert_eq!(request_tab(dir.path(), &desk, &body), Ok(Opened::Spawned(12)));
        assert_eq!(desk.seen.borrow().len(), 1);
        assert_eq!(desk.seen.borrow()[0]["session"], SID);
        assert!(names(dir.path()).is_empty(), "request and answer both gone: {:?}", names(dir.path()));
    }

    /// feedback: never a new WezTerm server. Starting their WezTerm (their launcher) would start their mux server
    /// when it is down, so Show on PC only tells the phone to open it; WezDesk cannot start anything.
    #[test]
    fn wezterm_not_open_is_a_clear_error_and_nothing_is_started_or_left_behind() {
        let dir = tempfile::tempdir().unwrap();
        let desk = FakeDesk::new(dir.path(), false, spawned);
        let err = request_tab(dir.path(), &desk, &request_body(SID, &ticket(), "t", &[], false)).unwrap_err();
        assert_eq!(err, WEZTERM_NOT_OPEN);
        assert!(err.contains("Open it there first"), "{err}");
        assert_eq!(desk.pauses.get(), 0, "no waiting");
        assert!(names(dir.path()).is_empty(), "no request for a WezTerm opened later: {:?}", names(dir.path()));
        desk.running.set(true); // the user opened it: the next tap works
        assert_eq!(request_tab(dir.path(), &desk, &request_body(SID, &ticket(), "t", &[], false)), Ok(Opened::Spawned(12)));
    }

    #[test]
    fn show_on_pc_has_no_way_to_start_wezterm() {
        let source = include_str!("viewer.rs").replace("\r\n", "\n"); // an autocrlf checkout embeds CRLF
        let code = source.split("\n#[cfg(test)]\nmod tests").next().unwrap();
        assert!(code.contains("fn request_tab(") && code.contains("struct Desk;"), "the code part");
        for banned in ["wscript", "gui.vbs", "wezterm-launch", "fn start(", "Command::new(\"wezterm", "WEZTERM_UNIX_SOCKET"] {
            assert!(!code.contains(banned), "viewer.rs can start WezTerm: {banned}");
        }
    }

    #[test]
    fn no_hook_is_a_clear_error_and_the_request_is_withdrawn() {
        let dir = tempfile::tempdir().unwrap();
        let mut desk = FakeDesk::new(dir.path(), true, spawned);
        desk.delay = u32::MAX; // a WezTerm without the hook line
        let err = request_tab(dir.path(), &desk, &request_body(SID, &ticket(), "t", &[], false)).unwrap_err();
        assert!(err.contains(".wezterm.lua"), "{err}");
        assert_eq!(desk.pauses.get(), ANSWER_POLLS);
        assert!(names(dir.path()).is_empty(), "a late WezTerm must not open an expired ticket: {:?}", names(dir.path()));
    }

    #[test]
    fn a_taken_request_gets_one_more_round_and_hook_errors_reach_the_phone() {
        let dir = tempfile::tempdir().unwrap();
        let desk = FakeDesk::new(dir.path(), true, |_| None);
        let err = request_tab(dir.path(), &desk, &request_body(SID, &ticket(), "t", &[], false)).unwrap_err();
        assert_eq!(desk.pauses.get(), 2 * ANSWER_POLLS, "taken (file gone) but unanswered: waited once more");
        assert!(err.contains("did not answer"), "{err}");
        let failing = FakeDesk::new(dir.path(), true, |_| Some(r#"{"ok":false,"error":"WezTerm could not open the tab"}"#.into()));
        let err = request_tab(dir.path(), &failing, &request_body(SID, &ticket(), "t", &[], false)).unwrap_err();
        assert_eq!(err, "WezTerm: WezTerm could not open the tab");
    }

    #[test]
    fn stale_leftovers_are_pruned_fresh_ones_kept() {
        let dir = tempfile::tempdir().unwrap();
        let old = std::time::SystemTime::now() - STALE - Duration::from_secs(5);
        for name in ["a.json", "b.result", "c.json.tmp", "keep.txt"] {
            let f = std::fs::File::create(dir.path().join(name)).unwrap();
            f.set_modified(old).unwrap();
        }
        std::fs::write(dir.path().join("fresh.result"), "{}").unwrap();
        prune(dir.path());
        assert_eq!(names(dir.path()), vec!["fresh.result".to_owned(), "keep.txt".to_owned()]);
    }

    /// The broker as `show` sees it: `outcome` turns up after `after` polls (None: never).
    struct FakeViewers {
        live: std::cell::RefCell<Vec<String>>,
        outcome: Option<Result<(), &'static str>>,
        after: u32,
        asked: std::cell::Cell<u32>,
        revoked: std::cell::Cell<bool>,
    }

    impl FakeViewers {
        fn new(live: &[&str], outcome: Option<Result<(), &'static str>>, after: u32) -> Self {
            let live = live.iter().map(|s| s.to_string()).collect::<Vec<_>>();
            Self { live: live.into(), outcome, after, asked: 0.into(), revoked: false.into() }
        }
    }

    impl Viewers for FakeViewers {
        fn live(&self) -> Vec<String> {
            self.live.borrow().clone()
        }
        fn outcome(&self) -> Option<Result<(), &'static str>> {
            self.asked.set(self.asked.get() + 1);
            if self.revoked.get() || self.asked.get() <= self.after { None } else { self.outcome }
        }
        fn revoke(&self) {
            self.revoked.set(true);
        }
    }

    const PC: &str = "00112233445566ff";

    fn reused(_: &Value) -> Option<String> {
        Some(r#"{"ok":true,"pane":12,"reused":true,"viewer":"00112233445566ff"}"#.into())
    }

    #[test]
    fn bad_ids_or_tickets_never_reach_the_request_dir() {
        let dir = tempfile::tempdir().unwrap();
        let desk = FakeDesk::new(dir.path(), true, spawned);
        let attached = FakeViewers::new(&[], Some(Ok(())), 0);
        assert!(open_in_wezterm(dir.path(), &desk, "../x", &ticket(), &attached).is_err());
        assert!(open_in_wezterm(dir.path(), &desk, SID, "abc.def", &attached).is_err());
        assert!(open_in_wezterm(dir.path(), &desk, SID, &format!("{}.{}", "AB".repeat(8), "zz".repeat(32)), &attached).is_err());
        assert!(names(dir.path()).is_empty());
        remember_title(SID, "the chat");
        assert_eq!(open_in_wezterm(dir.path(), &desk, SID, &ticket(), &attached), Ok(Opened::Spawned(12)));
        assert_eq!(desk.seen.borrow()[0]["title"], "the chat");
    }

    #[test]
    fn a_new_tab_is_ok_only_once_the_broker_attached_its_viewer() {
        let dir = tempfile::tempdir().unwrap();
        // Attaches a few polls after the hook answered.
        let desk = FakeDesk::new(dir.path(), true, spawned);
        let slow = FakeViewers::new(&[], Some(Ok(())), 5);
        assert_eq!(open_in_wezterm(dir.path(), &desk, SID, &ticket(), &slow), Ok(Opened::Spawned(12)));
        assert_eq!(desk.seen.borrow()[0]["live"], "", "no PC viewer: the hook must not reuse a tab");
        assert!(!slow.revoked.get());
        // Refused by the broker: the phone gets the reason.
        let desk = FakeDesk::new(dir.path(), true, spawned);
        let refused = FakeViewers::new(&[], Some(Err("this Claude session is not running")), 2);
        assert_eq!(open_in_wezterm(dir.path(), &desk, SID, &ticket(), &refused), Err("this Claude session is not running".into()));
        // Never connects: waited ATTACH_POLLS, ticket revoked so a late viewer cannot open the chat.
        let desk = FakeDesk::new(dir.path(), true, spawned);
        let never = FakeViewers::new(&[], None, 0);
        let err = open_in_wezterm(dir.path(), &desk, SID, &ticket(), &never).unwrap_err();
        assert!(err.contains("did not connect"), "{err}");
        assert!(never.revoked.get());
        assert!(desk.pauses.get() >= ATTACH_POLLS);
        // The hook failed: ticket revoked too.
        let desk = FakeDesk::new(dir.path(), true, |_| Some(r#"{"ok":false,"error":"bad request"}"#.into()));
        let failed = FakeViewers::new(&[], Some(Ok(())), 0);
        assert!(open_in_wezterm(dir.path(), &desk, SID, &ticket(), &failed).is_err());
        assert!(failed.revoked.get());
    }

    #[test]
    fn a_tab_is_focused_only_while_its_viewer_is_live() {
        let dir = tempfile::tempdir().unwrap();
        let desk = FakeDesk::new(dir.path(), true, reused);
        let live = FakeViewers::new(&["0000000000000001", PC], None, 0);
        assert_eq!(open_in_wezterm(dir.path(), &desk, SID, &ticket(), &live), Ok(Opened::Reused { pane: 12, viewer: PC.into() }));
        assert_eq!(desk.seen.borrow()[0]["live"], format!("0000000000000001,{PC}"));
        assert!(live.revoked.get(), "the unused new ticket is cancelled");
        // Another PC viewer is live (or only Android's terminal, which is never listed), not the
        // tab's own: not reported as open.
        let desk = FakeDesk::new(dir.path(), true, reused);
        let other = FakeViewers::new(&["0000000000000001"], None, 0);
        assert!(open_in_wezterm(dir.path(), &desk, SID, &ticket(), &other).is_err());
        let desk = FakeDesk::new(dir.path(), true, reused);
        let dead = FakeViewers::new(&[], None, 0);
        let err = open_in_wezterm(dir.path(), &desk, SID, &ticket(), &dead).unwrap_err();
        assert!(err.contains("again"), "{err}");
        assert!(dead.revoked.get());
    }

    #[test]
    fn the_broker_records_what_became_of_a_ticket() {
        let tickets = Tickets::new(Duration::from_secs(60));
        let t = tickets.issue(SID);
        assert_eq!(tickets.outcome(&t), None);
        let id = t.split_once('.').unwrap().0;
        let _pc = tickets.commit(id, SID).unwrap();
        assert_eq!(tickets.outcome(&t), Some(Ok(())));
        tickets.revoke(&t);
        assert_eq!(tickets.outcome(&t), Some(Ok(())), "attached first: a late revoke changes nothing");
        // Revoked first (show timed out): the viewer can no longer attach.
        let u = tickets.issue(SID);
        tickets.revoke(&u);
        assert_eq!(tickets.len(), 0, "revoked: gone");
        assert!(tickets.commit(u.split_once('.').unwrap().0, SID).is_none(), "cancel wins over a late viewer");
        assert_eq!(tickets.outcome(&u), None);
        for _ in 0..MAX_TICKETS + 5 {
            tickets.settle(&hex(&random_bytes::<8>()), Err("x"));
        }
        assert!(tickets.lock().outcomes.len() <= MAX_TICKETS, "bounded");
    }

    #[test]
    fn the_hook_is_installed_once_and_guards_itself() {
        let dir = tempfile::tempdir().unwrap();
        assert!(install_hook(dir.path()).unwrap());
        assert!(!install_hook(dir.path()).unwrap(), "unchanged: not rewritten");
        assert_eq!(std::fs::read_to_string(dir.path().join(HOOK_NAME)).unwrap(), HOOK);
        // GUI only, fixed command, same names as this side.
        assert!(HOOK.contains("if not wezterm.gui then return end"));
        assert!(HOOK.contains(&format!("local WORKSPACE = '{WORKSPACE}'")));
        assert!(HOOK.contains(&format!("'\\\\home-hub\\\\{REQUEST_DIR}'")));
        assert!(HOOK.contains("local EXE = base .. '\\\\home-hub\\\\pc-agent.exe'"));
        assert!(HOOK.contains("local TEST_PIPE = '\\\\\\\\.\\\\pipe\\\\home-hub-cbox-view-test'"), "same as PIPE_NAME_TEST: {PIPE_NAME_TEST}");
    }

    /// The hook's code without its `--` comments (no string in it holds `--`).
    fn hook_code() -> String {
        HOOK.lines().map(|l| l.split_once("--").map_or(l, |(code, _)| code)).collect::<Vec<_>>().join("\n")
    }

    /// 1.8.0 froze the user's WezTerm GUI on Show on PC (tests/wezterm_hook.rs has the behaviour): the hook
    /// runs on their GUI's main thread and must only do what their own keys do.
    #[test]
    fn the_hook_never_sets_titles_focuses_or_switches_workspace_unguarded() {
        let code = hook_code();
        assert!(code.contains("local function show(tab, pane)") && code.contains("local function loop()"), "the code survives comment stripping");
        for banned in ["set_title", "get_title", ":focus(", "set_active_workspace", "MAX_TITLE"] {
            assert!(!code.contains(banned), "hook code uses {banned}");
        }
        assert!(code.contains("perform_action(wezterm.action.SwitchToWorkspace { name = WORKSPACE }, pane)"));
        assert!(code.contains("local SETTLE = 3"));
        assert!(code.contains("if settled() then scan() end"));
        assert!(HOOK.contains("never:\n--   * set a tab title"), "the reason stays next to the code");
    }

    /// Codex review of 1.8.1: the hook must never start a WezTerm server (a spawn into a detached or
    /// missing `unix` domain attaches it or falls back to the default domain) and must not register a
    /// callback per poll (each call_after stays in WezTerm's Lua registry).
    #[test]
    fn the_hook_spawns_only_into_the_attached_unix_domain_and_registers_one_timer() {
        let code = hook_code();
        assert!(code.contains("domain = { DomainName = DOMAIN }"), "every spawn names the unix domain");
        assert!(code.contains("state ~= 'Attached'"), "and needs it attached");
        assert!(code.contains("local domain, why = attached_domain()\n  if not domain then return { ok = false, error = why } end"));
        assert_eq!(code.matches("call_after(").count(), 1, "one timer per load");
        assert!(code.contains("wezterm.time.call_after(POLL, loop)") && code.contains("wezterm.sleep_ms(POLL_MS)"));
        assert!(code.contains("while G.home_hub_loop == me do"), "an older generation's loop ends");
        assert!(code.contains("if not claude_box_window() then return end"), "never SwitchToWorkspace into an empty workspace");
    }
}
