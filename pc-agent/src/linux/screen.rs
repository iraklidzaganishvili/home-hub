//! `GET /api/control/video` (H.264) and `/api/control/stream` (JPEG) on Arch: the wire format of the
//! Windows agent (video.rs, server.rs), so the app plays either side with the same code.
//!
//! One stream = the capture thread (`screen_capture`), an FFmpeg child (`screen_encoder`), the
//! cursor thread (`screen_cursor`, when the app draws the cursor itself) and the loop here, which
//! owns the socket. All of it ends with the socket; nothing runs while nobody watches.
//! Differences from Windows, all within the format: a still desktop sends one picture a second, a
//! `keyframe` request is answered with the next picture, and an app's own cursor shows as the arrow.

use std::{
    path::PathBuf,
    process::Stdio,
    sync::{Arc, LazyLock},
    time::Duration,
};

use axum::{
    Router,
    extract::{
        Query,
        ws::{Message, WebSocket, WebSocketUpgrade},
    },
    http::StatusCode,
    response::Response,
    routing::get,
};
use futures_util::SinkExt;
use serde_json::{Value, json};
use tokio::{
    io::AsyncReadExt,
    process::Command,
    sync::{OwnedSemaphorePermit, Semaphore, oneshot},
    time::{Instant, MissedTickBehavior, interval, sleep, sleep_until, timeout},
};

use super::{
    screen_capture::{Capture, End, Pace},
    screen_cursor::Watcher,
    screen_encoder::{self as encoder, Codec, Demuxer},
    target::{self, Target},
};
use crate::{
    files,
    laptop::log,
    protocol::StreamParams,
    video::{self, CursorSender, FRAME_SEND_TIMEOUT, FrameGate, Inbox, Sent, StreamStats, encoder_stuck, is_idr, send_watching},
};

const TEXT_TIMEOUT: Duration = Duration::from_millis(250);
/// Cursor messages: at most one per this, as on Windows.
const CURSOR_EVERY: Duration = Duration::from_millis(8);

/// The routes, for the authenticated part of the router. One viewer at a time, as on Windows.
pub fn routes<S: Clone + Send + Sync + 'static>() -> Router<S> {
    Router::new().route("/api/control/video", get(h264)).route("/api/control/stream", get(jpeg))
}

/// The one viewer's place.
static SLOT: LazyLock<Arc<Semaphore>> = LazyLock::new(|| Arc::new(Semaphore::new(1)));

/// A phone is watching (for `/api/sysinfo`).
pub fn viewing() -> bool {
    SLOT.available_permits() == 0
}

struct Request {
    codec: Codec,
    fps: u32,
    /// The phone's largest picture; None = the monitor's own size.
    fit: Fit,
    /// The app draws the cursor.
    cursor_overlay: bool,
}

enum Fit {
    Height(u32),
    Width(u32),
}

impl Fit {
    /// The size sent for a `w`x`h` monitor, even on both sides, never enlarged.
    fn size(&self, w: u32, h: u32) -> (u32, u32) {
        let (num, den) = match *self {
            Fit::Height(height) => (height.min(h), h),
            Fit::Width(width) => (width.min(w), w),
        };
        let side = |s: u32| ((u64::from(s) * u64::from(num) / u64::from(den)) as u32).max(2) & !1;
        (side(w), side(h))
    }
}

async fn h264(Query(params): Query<video::Params>, upgrade: WebSocketUpgrade) -> Result<Response, files::Error> {
    let settings = params.settings().ok_or_else(|| files::error(StatusCode::BAD_REQUEST, "invalid video parameters"))?;
    let request = Request {
        codec: Codec::H264 { mbps: settings.mbps },
        fps: settings.fps,
        fit: Fit::Height(settings.height),
        cursor_overlay: settings.cursor_overlay,
    };
    start(upgrade, request)
}

async fn jpeg(Query(params): Query<StreamParams>, upgrade: WebSocketUpgrade) -> Result<Response, files::Error> {
    let (fps, quality, width) = (params.fps.unwrap_or(15), params.q.unwrap_or(65), params.w.unwrap_or(1280));
    if !(1..=30).contains(&fps) || !(10..=90).contains(&quality) || width == 0 {
        return Err(files::error(StatusCode::BAD_REQUEST, "invalid stream parameters"));
    }
    let codec = Codec::Jpeg { quality: u32::from(quality) };
    start(upgrade, Request { codec, fps: u32::from(fps), fit: Fit::Width(width), cursor_overlay: false })
}

fn start(upgrade: WebSocketUpgrade, request: Request) -> Result<Response, files::Error> {
    let ffmpeg = encoder::ffmpeg().ok_or_else(|| files::error(StatusCode::SERVICE_UNAVAILABLE, "FFmpeg is not installed"))?;
    let guard = SLOT.clone().try_acquire_owned().map_err(|_| files::error(StatusCode::CONFLICT, "a stream is already connected"))?;
    Ok(upgrade.max_message_size(128).max_frame_size(128).on_upgrade(move |socket| stream(socket, ffmpeg, request, guard)))
}

/// The socket plus what the phone was last told about a missing picture.
struct Phone {
    socket: WebSocket,
    told: Option<String>,
    next_ping: Instant,
    awaiting_pong: bool,
}

/// The phone is gone.
struct Gone;

impl Phone {
    async fn text(&mut self, data: Value) -> Result<(), Gone> {
        let mut inbox = Inbox::default();
        let sent = send_watching(&mut self.socket, Message::Text(data.to_string().into()), TEXT_TIMEOUT, &mut inbox).await;
        self.awaiting_pong &= !inbox.pong;
        if sent == Sent::Ok { Ok(()) } else { Err(Gone) }
    }

    /// Why there is no picture; `code` is one the app knows (`waking`, `retrying`).
    async fn tell(&mut self, code: &str, message: &str) -> Result<(), Gone> {
        if self.told.as_deref() == Some(message) {
            return Ok(());
        }
        self.told = Some(message.to_owned());
        log(&format!("Screen: {message}"));
        self.text(json!({"status": code, "message": message})).await
    }

    async fn keepalive(&mut self) -> Result<(), Gone> {
        if Instant::now() < self.next_ping {
            return Ok(());
        }
        if self.awaiting_pong {
            return Err(Gone);
        }
        self.awaiting_pong = true;
        self.next_ping = Instant::now() + Duration::from_secs(15);
        match timeout(TEXT_TIMEOUT, self.socket.send(Message::Ping(Default::default()))).await {
            Ok(Ok(())) => Ok(()),
            _ => Err(Gone),
        }
    }

    /// Runs `work` while the phone stays connected.
    async fn during<T>(&mut self, work: impl Future<Output = T>) -> Result<T, Gone> {
        tokio::pin!(work);
        let mut beat = interval(Duration::from_secs(1));
        loop {
            tokio::select! {
                out = &mut work => return Ok(out),
                _ = beat.tick() => self.keepalive().await?,
                incoming = self.socket.recv() => match incoming {
                    Some(Ok(Message::Pong(_))) => self.awaiting_pong = false,
                    Some(Ok(Message::Close(_))) | Some(Err(_)) | None => return Err(Gone),
                    _ => {}
                },
            }
        }
    }
}

async fn stream(socket: WebSocket, ffmpeg: PathBuf, request: Request, _guard: OwnedSemaphorePermit) {
    let mut phone = Phone { socket, told: None, next_ping: Instant::now() + Duration::from_secs(15), awaiting_pong: false };
    let _awake = stay_awake();
    let mut stats = Stats { counts: StreamStats::default(), since: Instant::now(), delays: Vec::new() };
    let _ = serve(&mut phone, &ffmpeg, &request, &mut stats).await;
    stats.report(true);
    // The flush answers the phone's own Close.
    let _ = timeout(TEXT_TIMEOUT, async { (phone.socket.send(Message::Close(None)).await, phone.socket.flush().await) }).await;
}

struct Stats {
    counts: StreamStats,
    since: Instant,
    /// From the screen to the socket, per picture.
    delays: Vec<Duration>,
}

impl Stats {
    fn report(&mut self, last: bool) {
        if let Some(line) = self.counts.line(self.since.elapsed(), last) {
            self.delays.sort();
            let at = |part: usize| self.delays.get(self.delays.len() * part / 100).map_or(0, |d| d.as_millis());
            log(&format!("{line}, screen to socket {} ms (95 %: {} ms)", at(50), at(95)));
            self.since = Instant::now();
            self.delays.clear();
        }
    }
}

/// Holds the idle timer off (hypridle honours logind's inhibitors) until dropped: watching sends no
/// input, so the screens would go dark after 6 minutes. `cat` ends when its stdin closes.
fn stay_awake() -> Option<tokio::process::Child> {
    let mut command = Command::new("systemd-inhibit");
    command.args(["--what=idle", "--who=home hub", "--why=The phone is watching the screen", "cat"]);
    command.stdin(Stdio::piped()).stdout(Stdio::null()).stderr(Stdio::null());
    command.spawn().map_err(|e| log(&format!("Could not hold off the idle timer: {e}"))).ok()
}

/// The monitor to show, its screens awake, and the session it is in.
async fn find_target() -> Result<(Vec<(String, String)>, Target), (&'static str, String)> {
    let env = target::session_env().map_err(|e| ("retrying", e))?;
    // An error here is `current`'s to tell.
    if let Ok(Ok(true)) = tokio::task::spawn_blocking(target::wake).await {
        return Err(("waking", "PC display is asleep — waking…".into()));
    }
    let target = target::current().await.map_err(|e| ("retrying", e))?;
    Ok((env, target))
}

async fn serve(phone: &mut Phone, ffmpeg: &std::path::Path, request: &Request, stats: &mut Stats) -> Result<(), Gone> {
    let live = matches!(request.codec, Codec::H264 { .. });
    let mut changes = target::watch();
    let mut metadata = None;
    let mut wait = Duration::ZERO;
    const RETRY: Duration = Duration::from_millis(350);
    // Encoders in a row that never gave a picture.
    let mut barren = 0;
    loop {
        phone.during(sleep(wait)).await?;
        wait = RETRY;
        changes.borrow_and_update();
        let (env, target) = match phone.during(find_target()).await? {
            Ok(found) => found,
            Err((code, message)) => {
                phone.tell(code, &message).await?;
                wait = Duration::from_secs(1);
                continue;
            }
        };
        let (name, overlay) = (target.name.clone(), request.cursor_overlay);
        let opened = env.clone();
        let open = tokio::task::spawn_blocking(move || Capture::open(&opened, &name, !overlay));
        let capture = match phone.during(open).await? {
            Ok(Ok(capture)) => capture,
            failed => {
                let why = failed.map_or_else(|e| e.to_string(), |r| r.err().unwrap_or_default());
                phone.tell("retrying", &format!("PC screen unavailable — retrying… ({why})")).await?;
                wait = Duration::from_secs(1);
                continue;
            }
        };
        let source = (capture.width, capture.height);
        let size = request.fit.size(source.0, source.1);
        if metadata != Some(source) {
            phone.text(if live {
                json!({"codec": "h264", "w": size.0, "h": size.1, "source_w": source.0, "source_h": source.1, "fps": request.fps})
            } else {
                json!({"w": source.0, "h": source.1})
            }).await?;
            metadata = Some(source);
        }
        let run = Run { capture, source, size, target, env };
        let outcome = run.play(phone, ffmpeg, request, stats, &mut changes).await?;
        stats.counts.restarted();
        match outcome {
            Outcome::Restart => wait = Duration::ZERO,
            Outcome::Again => {}
            Outcome::Retry { pictures, why } => {
                log(&format!("Screen: {why}"));
                barren = if pictures { 0 } else { barren + 1 };
                if barren >= 3 {
                    // The app then tries JPEG, or shows its own error.
                    log("Screen: the encoder never gave a picture; ending the stream");
                    return Ok(());
                }
            }
        }
    }
}

enum Outcome {
    /// Another monitor or mode: start over at once.
    Restart,
    /// The same after a moment: Hyprland ended the capture before the first picture, and may do so again.
    Again,
    Retry { pictures: bool, why: String },
}

struct Run {
    capture: Capture,
    source: (u32, u32),
    size: (u32, u32),
    target: Target,
    env: Vec<(String, String)>,
}

/// Ends the capture thread and FFmpeg whichever way `play` is left.
struct Stop(Arc<Pace>);

impl Drop for Stop {
    fn drop(&mut self) {
        self.0.stop();
    }
}

impl Run {
    async fn play(self, phone: &mut Phone, ffmpeg: &std::path::Path, request: &Request, stats: &mut Stats, changes: &mut tokio::sync::watch::Receiver<Option<Target>>) -> Result<Outcome, Gone> {
        let failed = |why: String| Ok(Outcome::Retry { pictures: false, why });
        let live = matches!(request.codec, Codec::H264 { .. });
        let scaled = (self.size != self.source).then_some(self.size);
        let pace = match Pace::new() {
            Ok(pace) => pace,
            Err(e) => return failed(format!("eventfd: {e}")),
        };
        let mut child = match encoder::spawn(ffmpeg, &encoder::args(request.codec, request.fps, scaled)) {
            Ok(child) => child,
            Err(e) => return failed(format!("could not start FFmpeg: {e}")),
        };
        let mut stdout = child.stdout.take().expect("stdout is piped");
        let mut stderr = child.stderr.take().expect("stderr is piped");
        let stdin = match encoder::stdin_file(child.stdin.take().expect("stdin is piped")) {
            Ok(stdin) => stdin,
            Err(e) => return failed(format!("FFmpeg's stdin: {e}")),
        };
        let errors = tokio::spawn(async move {
            let mut text = Vec::new();
            let mut chunk = [0; 2048];
            while let Ok(count @ 1..) = stderr.read(&mut chunk).await {
                let room = 4096_usize.saturating_sub(text.len());
                text.extend_from_slice(&chunk[..count.min(room)]);
            }
            String::from_utf8_lossy(&text).trim().replace('\n', "; ")
        });
        let watcher = request.cursor_overlay.then(|| Watcher::start(self.env.clone(), self.target.name.clone()).ok()).flatten();
        let mut cursor = watcher.as_ref().map(|w| w.cursor.clone());
        let (ended, mut end) = oneshot::channel();
        let (theirs, fps, refresh, capture) = (pace.clone(), request.fps, self.target.refresh, self.capture);
        let _stop = Stop(pace.clone());
        std::thread::Builder::new()
            .name("screen-capture".into())
            .spawn(move || drop(ended.send(capture.run(stdin, &theirs, fps, refresh, live))))
            .map_err(|_| Gone)?;

        let mut sender = CursorSender::default();
        let mut cursor_after = Instant::now();
        let mut parser = Demuxer::new(request.codec);
        let mut chunk = vec![0; 256 * 1024];
        let mut gate = FrameGate::default();
        let started = Instant::now();
        let (mut last_picture, mut last_success, mut last_key) = (started, started, None::<Instant>);
        let mut pictures = false;
        let mut poll = interval(Duration::from_millis(250));
        poll.set_missed_tick_behavior(MissedTickBehavior::Skip);
        // A phone that lost its place gets an IDR with the next picture, at most twice a second.
        let mut keyframe = move |pace: &Pace| {
            if last_key.is_none_or(|at| at.elapsed() > Duration::from_millis(500)) {
                last_key = Some(Instant::now());
                pace.keyframe();
            }
        };
        let why = 'run: loop {
            tokio::select! {
                incoming = phone.socket.recv() => match incoming {
                    Some(Ok(Message::Text(text))) if text == "keyframe" => keyframe(&pace),
                    Some(Ok(Message::Pong(_))) => phone.awaiting_pong = false,
                    Some(Ok(Message::Close(_))) | Some(Err(_)) | None => return Err(Gone),
                    _ => {}
                },
                changed = async {
                    let view = cursor.as_mut().expect("guarded");
                    let changed = view.changed().await;
                    sleep_until(cursor_after).await;
                    changed
                }, if cursor.is_some() => {
                    if changed.is_err() {
                        cursor = None;
                        continue;
                    }
                    cursor_after = Instant::now() + CURSOR_EVERY;
                    let now = *cursor.as_mut().expect("guarded").borrow_and_update();
                    if let Some(message) = sender.message(now, || None) {
                        phone.text(message).await?;
                    }
                }
                changed = changes.changed() => {
                    let mut shown = changes.borrow_and_update().clone();
                    // Focus moving to the other monitor is no reason to restart the video.
                    if let Some(shown) = &mut shown {
                        shown.focused = self.target.focused;
                    }
                    // None = "follow the default", which may be another monitor too.
                    if changed.is_ok() && shown.as_ref() != Some(&self.target) {
                        return Ok(Outcome::Restart);
                    }
                    if changed.is_err() {
                        *changes = target::watch();
                    }
                }
                ended = &mut end => match ended {
                    Ok(End::Changed) => return Ok(if pictures { Outcome::Restart } else { Outcome::Again }),
                    Ok(End::Failed(why)) => break why,
                    // FFmpeg's own words say more.
                    _ => {
                        let _ = child.kill().await;
                        break format!("FFmpeg stopped: {}", errors.await.unwrap_or_default());
                    }
                },
                _ = poll.tick() => {
                    phone.keepalive().await?;
                    if gate.dead(last_success.elapsed()) {
                        log("Screen: the phone took no picture for three seconds; ending the stream");
                        return Err(Gone);
                    }
                    if pace.waiting() && encoder_stuck(last_picture.elapsed()) {
                        break "no picture for three seconds".into();
                    }
                    if pace.waiting() && last_picture.elapsed() > Duration::from_millis(1500) {
                        phone.tell("retrying", "PC screen unavailable — retrying…").await?;
                    }
                    stats.report(false);
                }
                read = stdout.read(&mut chunk) => {
                    let count = match read {
                        Ok(count @ 1..) => count,
                        _ => break format!("FFmpeg stopped: {}", errors.await.unwrap_or_default()),
                    };
                    parser.data.extend_from_slice(&chunk[..count]);
                    loop {
                        let unit = match parser.next_unit() {
                            Ok(Some(unit)) => unit,
                            Ok(None) => break,
                            Err(e) => break 'run format!("FFmpeg's output: {e}"),
                        };
                        last_picture = Instant::now();
                        (pictures, phone.told) = (true, None);
                        let idr = !live || is_idr(&unit);
                        let bytes = unit.len();
                        if !gate.admit(idr) {
                            stats.counts.dropped();
                            keyframe(&pace);
                            pace.done(bytes);
                            continue;
                        }
                        let mut inbox = Inbox::default();
                        let sent = send_watching(&mut phone.socket, Message::Binary(unit.into()), FRAME_SEND_TIMEOUT, &mut inbox).await;
                        phone.awaiting_pong &= !inbox.pong;
                        match sent {
                            Sent::Ok => {
                                stats.counts.sent(bytes, last_picture.elapsed());
                                gate.sent(idr);
                                last_success = Instant::now();
                            }
                            Sent::Disconnected => return Err(Gone),
                            Sent::TimedOut => {
                                stats.counts.dropped();
                                if !gate.timed_out(last_success.elapsed()) {
                                    log("Screen: the phone took no picture for three seconds; ending the stream");
                                    return Err(Gone);
                                }
                            }
                        }
                        if inbox.keyframe {
                            keyframe(&pace);
                        }
                        stats.delays.push(pace.done(bytes));
                    }
                }
            }
        };
        Ok(Outcome::Retry { pictures, why })
    }
}
