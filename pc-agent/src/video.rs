use serde::Deserialize;
use serde_json::{Value, json};
use std::time::Duration;

#[derive(Deserialize)]
pub struct Params {
    pub fps: Option<u32>,
    pub br: Option<u32>,
    pub h: Option<u32>,
    /// `cur=1`: the client draws the cursor itself from `{"t":"cursor"}` text messages, so the
    /// frames leave it out. Without it (older apps) FFmpeg draws the cursor into the frames.
    pub cur: Option<u8>,
}

pub struct Settings {
    pub fps: u32,
    pub mbps: u32,
    pub height: u32,
    pub cursor_overlay: bool,
}

impl Params {
    pub fn settings(self) -> Option<Settings> {
        let settings = Settings {
            // Older apps send 60; newer ones pick 15..60. Out of range is clamped, not refused.
            fps: self.fps.unwrap_or(60).clamp(15, 60),
            mbps: self.br.unwrap_or(16),
            height: self.h.unwrap_or(1080),
            cursor_overlay: self.cur == Some(1),
        };
        ((4..=24).contains(&settings.mbps)
            && matches!(settings.height, 720 | 1080 | 1440)
            && matches!(self.cur, None | Some(0 | 1)))
        .then_some(settings)
    }
}

/// A video frame's send may take this long; a send that hits it does not end the stream, the
/// following P-frames are dropped until the next IDR instead (`FrameGate`).
pub const FRAME_SEND_TIMEOUT: Duration = Duration::from_millis(1000);
/// No frame got through to the phone for this long: the socket is dead, end the stream.
pub const DEAD_SOCKET: Duration = Duration::from_secs(3);
/// The encoder produced no frame (or no IDR when the phone asks for one) for longer than this:
/// it is stuck and gets restarted. Otherwise the phone just waits for the next IDR (≤ 1 s).
pub const ENCODER_STUCK: Duration = Duration::from_secs(3);
/// How often one stats line goes to the agent log while streaming.
pub const STATS_EVERY: Duration = Duration::from_secs(10);
/// FFmpeg's Job-object hard CPU cap, in hundredths of a percent of all cores (1000 = 10 %).
/// the user OK'd raising it from 450 "do not go crazy": never above the ceiling, never uncapped.
pub const ENCODER_CPU_RATE: u32 = 1000;
pub const ENCODER_CPU_RATE_CEILING: u32 = 1500;
const _: () = assert!(ENCODER_CPU_RATE > 0 && ENCODER_CPU_RATE <= ENCODER_CPU_RATE_CEILING);

/// FFmpeg's command line: hardware capture graph into low-latency NVENC H.264 on stdout. The GOP
/// is one second (an IDR every `fps` frames) and the VBV buffer holds one frame at the bitrate.
pub fn encoder_args(settings: &Settings, device: &str, graph: &str) -> Vec<String> {
    let bitrate = format!("{}M", settings.mbps);
    let fps = settings.fps.to_string();
    let vbv = (settings.mbps * 1_000_000 / settings.fps).to_string();
    [
        "-hide_banner", "-loglevel", "error", "-nostdin",
        "-init_hw_device", device,
        "-filter_hw_device", "desktop",
        "-filter_complex_threads", "1",
        "-filter_complex", graph,
        "-an", "-c:v", "h264_nvenc", "-threads", "1",
        "-preset", "p1", "-tune", "ull", "-profile:v", "high",
        "-zerolatency", "1", "-delay", "0", "-bf", "0",
        "-g", &fps,
        "-rc", "cbr", "-b:v", &bitrate, "-maxrate", &bitrate, "-bufsize", &vbv,
        "-aud", "1", "-fps_mode", "cfr", "-r", &fps,
        "-flush_packets", "1", "-f", "h264", "pipe:1",
    ]
    .into_iter()
    .map(String::from)
    .collect()
}

/// Whether an Annex B access unit holds an IDR slice (NAL type 5).
pub fn is_idr(unit: &[u8]) -> bool {
    unit.windows(4)
        .any(|bytes| bytes[..3] == [0, 0, 1] && bytes[3] & 0x1f == 5)
}

/// `since` = time since the encoder's last frame (or last IDR, for a keyframe request), counted
/// from its start at the latest.
pub fn encoder_stuck(since: Duration) -> bool {
    since > ENCODER_STUCK
}

/// Drops P-frames after a send timed out, until an IDR gets through: a P-frame after a gap can't
/// be decoded anyway, and the socket gets time to drain.
#[derive(Default)]
pub struct FrameGate {
    skipping: bool,
}

impl FrameGate {
    pub fn admit(&self, idr: bool) -> bool {
        idr || !self.skipping
    }

    pub fn sent(&mut self, idr: bool) {
        if idr {
            self.skipping = false;
        }
    }

    /// A send hit `FRAME_SEND_TIMEOUT`; `since_success` = time since the last frame got through.
    /// Returns whether the stream goes on.
    pub fn timed_out(&mut self, since_success: Duration) -> bool {
        self.skipping = true;
        since_success < DEAD_SOCKET
    }

    /// While P-frames are being skipped and nothing got through for `DEAD_SOCKET`, the client is
    /// stalled: end the stream even when no new send is attempted (the next IDR may be a second away).
    pub fn dead(&self, since_success: Duration) -> bool {
        self.skipping && since_success >= DEAD_SOCKET
    }
}

/// Messages from the phone seen while a send was in flight.
#[derive(Default, Debug, PartialEq)]
pub struct Inbox {
    pub pong: bool,
    pub keyframe: bool,
}

#[derive(Debug, PartialEq)]
pub enum Sent {
    Ok,
    /// Close frame, EOF or a socket error: the phone is gone, stop capturing now.
    Disconnected,
    /// The write did not finish within the limit (stalled client); the socket is still open.
    TimedOut,
}

/// Sends one message, bounded by `limit`, while still reading the socket: a Close frame or EOF
/// that arrives during a slow write ends the send at once instead of after the write gives up.
/// Pongs and keyframe requests read meanwhile are left in `inbox`.
pub async fn send_watching<S, E>(
    socket: &mut S,
    message: axum::extract::ws::Message,
    limit: Duration,
    inbox: &mut Inbox,
) -> Sent
where
    S: futures_util::Stream<Item = Result<axum::extract::ws::Message, E>>
        + futures_util::Sink<axum::extract::ws::Message>
        + Unpin,
{
    use axum::extract::ws::Message;
    use std::{pin::Pin, task::Poll};
    let mut message = Some(message);
    let work = std::future::poll_fn(|cx| {
        loop {
            match Pin::new(&mut *socket).poll_next(cx) {
                Poll::Ready(Some(Ok(Message::Pong(_)))) => inbox.pong = true,
                Poll::Ready(Some(Ok(Message::Text(text)))) if text == "keyframe" => {
                    inbox.keyframe = true
                }
                Poll::Ready(Some(Ok(Message::Close(_)))) | Poll::Ready(Some(Err(_))) | Poll::Ready(None) => {
                    return Poll::Ready(Sent::Disconnected);
                }
                Poll::Ready(Some(Ok(_))) => {}
                Poll::Pending => break,
            }
        }
        if message.is_some() {
            match Pin::new(&mut *socket).poll_ready(cx) {
                Poll::Ready(Ok(())) => {
                    let message = message.take().expect("checked above");
                    if Pin::new(&mut *socket).start_send(message).is_err() {
                        return Poll::Ready(Sent::Disconnected);
                    }
                }
                Poll::Ready(Err(_)) => return Poll::Ready(Sent::Disconnected),
                Poll::Pending => return Poll::Pending,
            }
        }
        match Pin::new(&mut *socket).poll_flush(cx) {
            Poll::Ready(Ok(())) => Poll::Ready(Sent::Ok),
            Poll::Ready(Err(_)) => Poll::Ready(Sent::Disconnected),
            Poll::Pending => Poll::Pending,
        }
    });
    tokio::time::timeout(limit, work).await.unwrap_or(Sent::TimedOut)
}

/// Per-window counters for the stats log line.
#[derive(Default)]
pub struct StreamStats {
    frames: u64,
    bytes: u64,
    dropped: u64,
    restarts: u64,
    max_send: Duration,
}

impl StreamStats {
    pub fn sent(&mut self, bytes: usize, took: Duration) {
        self.frames += 1;
        self.bytes += bytes as u64;
        self.max_send = self.max_send.max(took);
    }

    pub fn dropped(&mut self) {
        self.dropped += 1;
    }

    pub fn restarted(&mut self) {
        self.restarts += 1;
    }

    /// The line for a window of `elapsed`, once it reached `STATS_EVERY` (or at the end of the
    /// stream with `last`, when anything happened); the counters then start over.
    pub fn line(&mut self, elapsed: Duration, last: bool) -> Option<String> {
        let idle = self.frames == 0 && self.dropped == 0 && self.restarts == 0;
        if elapsed < STATS_EVERY && !(last && !idle) {
            return None;
        }
        let seconds = elapsed.as_secs_f64().max(0.001);
        let line = format!(
            "Video: {:.1} fps sent, {} bytes ({} kbit/s), {} dropped, {} restarts, max send {} ms",
            self.frames as f64 / seconds,
            self.bytes,
            (self.bytes as f64 * 8.0 / 1000.0 / seconds).round() as u64,
            self.dropped,
            self.restarts,
            self.max_send.as_millis(),
        );
        *self = Self::default();
        Some(line)
    }
}

/// The Windows cursor shapes the app can draw. Anything else (an app's own cursor) is `Other`,
/// whose picture the app gets in the message (or draws as the arrow when it can't be read).
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Shape {
    Arrow,
    IBeam,
    Hand,
    Wait,
    Working,
    Cross,
    SizeWE,
    SizeNS,
    SizeNWSE,
    SizeNESW,
    SizeAll,
    No,
    Help,
    Other,
}

impl Shape {
    fn name(self) -> &'static str {
        match self {
            Shape::Arrow => "arrow",
            Shape::IBeam => "ibeam",
            Shape::Hand => "hand",
            Shape::Wait => "wait",
            Shape::Working => "working",
            Shape::Cross => "cross",
            Shape::SizeWE => "size_we",
            Shape::SizeNS => "size_ns",
            Shape::SizeNWSE => "size_nwse",
            Shape::SizeNESW => "size_nesw",
            Shape::SizeAll => "size_all",
            Shape::No => "no",
            Shape::Help => "help",
            Shape::Other => "other",
        }
    }
}

/// Windows' cursor at one poll: hotspot in virtual-desktop pixels, shape, its size in pixels (32 at
/// 100 % scaling; more with display scaling or a larger accessibility cursor) and its handle.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct Reading {
    pub x: i32,
    pub y: i32,
    pub shape: Shape,
    pub size: u32,
    pub handle: isize,
}

/// What the client should draw over the picture.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Cursor {
    Hidden,
    /// The hotspot, in pixels of the captured output (the primary monitor). `handle` tells an
    /// app's own cursors apart, so a new one sends its picture.
    At {
        x: i32,
        y: i32,
        shape: Shape,
        size: u32,
        handle: isize,
    },
}

/// The cursor size at 100 % scaling, the one the app's glyphs are drawn for.
pub const BASE_CURSOR_SIZE: u32 = 32;

/// `reading` is Windows' cursor, or None while it is hidden. The stream captures the primary
/// monitor, whose top-left is the virtual-desktop origin, so a cursor on another monitor is not on
/// the picture.
pub fn cursor_on_output(reading: Option<Reading>, width: u32, height: u32) -> Cursor {
    match reading {
        Some(r) if r.x >= 0 && r.y >= 0 && (r.x as u32) < width && (r.y as u32) < height => {
            Cursor::At {
                x: r.x,
                y: r.y,
                shape: r.shape,
                size: r.size,
                handle: r.handle,
            }
        }
        _ => Cursor::Hidden,
    }
}

/// An app's own cursor as a picture: straight-alpha RGBA rows, top-down, and its hotspot.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct CursorImage {
    pub width: u32,
    pub height: u32,
    pub hot_x: u32,
    pub hot_y: u32,
    pub rgba: Vec<u8>,
}

/// The largest app cursor sent as a picture (bigger ones draw as the arrow): 128² RGBA is 64 KiB.
pub const MAX_IMAGE_SIDE: u32 = 128;

/// `image` goes with the first message for a new app cursor (`s: "other"`, `k`: which one); the
/// app keeps the last picture for later messages with the same `k`.
pub fn cursor_message(cursor: Cursor, image: Option<&CursorImage>) -> Value {
    match cursor {
        Cursor::Hidden => json!({"t": "cursor", "v": false}),
        Cursor::At {
            x,
            y,
            shape,
            size,
            handle,
        } => {
            let mut message =
                json!({"t": "cursor", "v": true, "x": x, "y": y, "s": shape.name(), "z": size});
            if shape == Shape::Other {
                // Which app cursor: the app reuses a picture only for the same one.
                message["k"] = json!(handle as i64);
            }
            if let Some(image) = image {
                message["img"] = json!({
                    "w": image.width, "h": image.height, "hx": image.hot_x, "hy": image.hot_y,
                    "px": base64(&image.rgba),
                });
            }
            message
        }
    }
}

/// Decides which messages carry a picture: a new app cursor's first one, and the first after the
/// picture was reset (a new stream or a restart).
#[derive(Default)]
pub struct CursorSender {
    last: Option<Cursor>,
    image_handle: Option<isize>,
}

impl CursorSender {
    /// Forget what was sent, so the next poll sends the cursor (and its picture) again.
    pub fn reset(&mut self) {
        *self = Self::default();
    }

    /// The message for `cursor`, or None when the app already has it. `image` reads the picture of
    /// an app cursor (only called for a new one).
    pub fn message(
        &mut self,
        cursor: Cursor,
        image: impl FnOnce() -> Option<CursorImage>,
    ) -> Option<Value> {
        if self.last == Some(cursor) {
            return None;
        }
        self.last = Some(cursor);
        let picture = match cursor {
            Cursor::At {
                shape: Shape::Other,
                handle,
                ..
            } if self.image_handle != Some(handle) => {
                let picture = image();
                // Only remember a picture that went out: a failed read is retried on the next one.
                self.image_handle = picture.as_ref().map(|_| handle);
                picture
            }
            _ => None,
        };
        Some(cursor_message(cursor, picture.as_ref()))
    }
}

fn base64(data: &[u8]) -> String {
    const ALPHABET: &[u8; 64] =
        b"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
    let mut out = String::with_capacity(data.len().div_ceil(3) * 4);
    for chunk in data.chunks(3) {
        let n = chunk
            .iter()
            .enumerate()
            .fold(0u32, |n, (i, &b)| n | u32::from(b) << (16 - 8 * i));
        for i in 0..4 {
            if i <= chunk.len() {
                out.push(ALPHABET[(n >> (18 - 6 * i) & 63) as usize] as char);
            } else {
                out.push('=');
            }
        }
    }
    out
}

/// Straight-alpha RGBA from GDI's 32-bit top-down BGRA rows of a cursor. `color` is None for a
/// monochrome cursor, whose `mask` is twice as tall: the AND mask over the XOR mask. Pixels that
/// invert the screen draw black (what they show over a light background).
pub fn cursor_rgba(width: u32, height: u32, color: Option<&[u8]>, mask: &[u8]) -> Option<Vec<u8>> {
    let pixels = (width * height) as usize;
    let bit = |rows: &[u8], i: usize| rows[i * 4] != 0;
    if mask.len() < pixels * 4 {
        return None;
    }
    let mut rgba = vec![0u8; pixels * 4];
    match color {
        Some(color) if color.len() >= pixels * 4 => {
            let has_alpha = (0..pixels).any(|i| color[i * 4 + 3] != 0);
            for i in 0..pixels {
                let (b, g, r, a) = (color[i * 4], color[i * 4 + 1], color[i * 4 + 2], color[i * 4 + 3]);
                let alpha = if has_alpha {
                    a
                } else if !bit(mask, i) || (r, g, b) != (0, 0, 0) {
                    255
                } else {
                    0
                };
                rgba[i * 4..i * 4 + 4].copy_from_slice(&[r, g, b, alpha]);
            }
        }
        Some(_) => return None,
        None => {
            if mask.len() < pixels * 8 {
                return None;
            }
            for i in 0..pixels {
                let value = match (bit(mask, i), bit(mask, pixels + i)) {
                    (false, false) => [0, 0, 0, 255],
                    (false, true) => [255, 255, 255, 255],
                    (true, false) => [0, 0, 0, 0],
                    (true, true) => [0, 0, 0, 255],
                };
                rgba[i * 4..i * 4 + 4].copy_from_slice(&value);
            }
        }
    }
    Some(rgba)
}

/// The handles of the standard system cursors, loaded once per stream. GetCursorInfo hands back
/// these shared handles while a standard cursor shows (also under a custom cursor scheme).
#[cfg(windows)]
struct SystemCursors {
    standard: Vec<(isize, Shape)>,
    /// The last handle's size, so a still cursor costs no GDI calls.
    last_size: Option<(isize, u32)>,
}

#[cfg(windows)]
impl SystemCursors {
    fn load() -> Self {
        use windows::Win32::{Foundation::HINSTANCE, UI::WindowsAndMessaging::*};
        let ids = [
            (IDC_ARROW, Shape::Arrow),
            (IDC_IBEAM, Shape::IBeam),
            (IDC_HAND, Shape::Hand),
            (IDC_WAIT, Shape::Wait),
            (IDC_APPSTARTING, Shape::Working),
            (IDC_CROSS, Shape::Cross),
            (IDC_SIZEWE, Shape::SizeWE),
            (IDC_SIZENS, Shape::SizeNS),
            (IDC_SIZENWSE, Shape::SizeNWSE),
            (IDC_SIZENESW, Shape::SizeNESW),
            (IDC_SIZEALL, Shape::SizeAll),
            (IDC_NO, Shape::No),
            (IDC_HELP, Shape::Help),
        ];
        Self {
            standard: ids
                .into_iter()
                .filter_map(|(id, shape)| {
                    let handle = unsafe { LoadCursorW(HINSTANCE::default(), id) }.ok()?;
                    Some((handle.0 as isize, shape))
                })
                .collect(),
            last_size: None,
        }
    }

    /// Windows' cursor now, or None while hidden (typing, games, touch input) or unreadable
    /// (secure desktop).
    fn read(&mut self) -> Option<Reading> {
        use windows::Win32::UI::WindowsAndMessaging::{CURSOR_SHOWING, CURSORINFO, GetCursorInfo};
        let mut info = CURSORINFO {
            cbSize: size_of::<CURSORINFO>() as u32,
            ..Default::default()
        };
        unsafe { GetCursorInfo(&mut info) }.ok()?;
        if info.flags.0 & CURSOR_SHOWING.0 == 0 {
            return None;
        }
        let handle = info.hCursor.0 as isize;
        let shape = self
            .standard
            .iter()
            .find(|(system, _)| *system == handle)
            .map_or(Shape::Other, |&(_, shape)| shape);
        let size = match self.last_size {
            Some((last, size)) if last == handle => size,
            _ => {
                let size = cursor_bitmaps(handle)
                    .map_or(BASE_CURSOR_SIZE, |bitmaps| bitmaps.width);
                self.last_size = Some((handle, size));
                size
            }
        };
        Some(Reading {
            x: info.ptScreenPos.x,
            y: info.ptScreenPos.y,
            shape,
            size,
            handle,
        })
    }
}

/// A cursor's bitmaps as GDI 32-bit top-down BGRA rows (see [`cursor_rgba`]).
#[cfg(windows)]
struct CursorBitmaps {
    width: u32,
    height: u32,
    hot_x: u32,
    hot_y: u32,
    color: Option<Vec<u8>>,
    mask: Vec<u8>,
}

/// Reads the cursor `handle`'s bitmaps (they are the size Windows draws it at: display scaling and
/// the accessibility cursor size included). The copies GetIconInfo makes are deleted here.
#[cfg(windows)]
fn cursor_bitmaps(handle: isize) -> Option<CursorBitmaps> {
    use windows::Win32::{
        Foundation::HWND,
        Graphics::Gdi::{
            BI_RGB, BITMAP, BITMAPINFO, BITMAPINFOHEADER, DIB_RGB_COLORS, DeleteObject, GetDC,
            GetDIBits, GetObjectW, HBITMAP, ReleaseDC,
        },
        UI::WindowsAndMessaging::{GetIconInfo, HCURSOR, ICONINFO},
    };
    fn rows(bitmap: HBITMAP) -> Option<(u32, u32, Vec<u8>)> {
        let mut bm = BITMAP::default();
        let got = unsafe {
            GetObjectW(
                bitmap,
                size_of::<BITMAP>() as i32,
                Some(&mut bm as *mut BITMAP as *mut core::ffi::c_void),
            )
        };
        let (w, h) = (bm.bmWidth, bm.bmHeight);
        if got == 0 || w <= 0 || h <= 0 || w > 512 || h > 1024 {
            return None;
        }
        let mut bmi = BITMAPINFO {
            bmiHeader: BITMAPINFOHEADER {
                biSize: size_of::<BITMAPINFOHEADER>() as u32,
                biWidth: w,
                biHeight: -h,
                biPlanes: 1,
                biBitCount: 32,
                biCompression: BI_RGB.0,
                ..Default::default()
            },
            ..Default::default()
        };
        let mut px = vec![0u8; w as usize * h as usize * 4];
        let dc = unsafe { GetDC(HWND::default()) };
        if dc.is_invalid() {
            return None;
        }
        let lines = unsafe {
            GetDIBits(
                dc,
                bitmap,
                0,
                h as u32,
                Some(px.as_mut_ptr().cast()),
                &mut bmi,
                DIB_RGB_COLORS,
            )
        };
        unsafe { ReleaseDC(HWND::default(), dc) };
        (lines == h).then_some((w as u32, h as u32, px))
    }
    let mut info = ICONINFO::default();
    unsafe { GetIconInfo(HCURSOR(handle as *mut core::ffi::c_void), &mut info) }.ok()?;
    let has_color = !info.hbmColor.is_invalid();
    let mask = rows(info.hbmMask);
    let color = has_color.then(|| rows(info.hbmColor));
    unsafe {
        let _ = DeleteObject(info.hbmMask);
        if has_color {
            let _ = DeleteObject(info.hbmColor);
        }
    }
    let (width, mask_height, mask) = mask?;
    let (height, color) = match color {
        Some(color) => {
            let (_, height, color) = color?;
            (height, Some(color))
        }
        None => (mask_height / 2, None),
    };
    Some(CursorBitmaps {
        width,
        height,
        hot_x: info.xHotspot,
        hot_y: info.yHotspot,
        color,
        mask,
    })
}

/// An app cursor's picture, or None when it can't be read or is too big to send.
#[cfg(windows)]
fn cursor_image(handle: isize) -> Option<CursorImage> {
    let b = cursor_bitmaps(handle)?;
    if b.width > MAX_IMAGE_SIDE || b.height > MAX_IMAGE_SIDE || b.height == 0 {
        return None;
    }
    let rgba = cursor_rgba(b.width, b.height, b.color.as_deref(), &b.mask)?;
    Some(CursorImage {
        width: b.width,
        height: b.height,
        hot_x: b.hot_x.min(b.width - 1),
        hot_y: b.hot_y.min(b.height - 1),
        rgba,
    })
}

// NVENC emits an access unit delimiter before each picture. Keeping all NALs for
// one picture together lets MediaCodec consume multi-slice frames and their SPS/PPS.
#[derive(Default)]
struct AnnexB {
    data: Vec<u8>,
    scanned: usize,
    started: bool,
}

impl AnnexB {
    fn next_unit(&mut self) -> Option<Vec<u8>> {
        while let Some(relative) = self.data[self.scanned..]
            .windows(4)
            .position(|bytes| bytes == [0, 0, 1, 9])
        {
            let marker = self.scanned + relative;
            let start = marker - usize::from(marker > 0 && self.data[marker - 1] == 0);
            self.scanned = marker + 4;
            if self.started {
                let tail = self.data.split_off(start);
                self.scanned -= start;
                return Some(std::mem::replace(&mut self.data, tail));
            }
            self.started = true;
        }
        self.scanned = self.scanned.max(self.data.len().saturating_sub(3));
        None
    }
}

#[cfg(windows)]
pub async fn stream(
    mut socket: axum::extract::ws::WebSocket,
    executable: std::path::PathBuf,
    settings: Settings,
) {
    use crate::{
        desktop, display,
        server::{STREAM_SEND_TIMEOUT, StreamStatus, log, stream_text},
    };
    use axum::extract::ws::Message;
    use serde_json::json;
    use std::{io, process::Stdio, time::Duration};
    use tokio::{
        io::AsyncReadExt,
        process::Command,
        time::{Instant, MissedTickBehavior, interval, timeout},
    };

    let mut status = StreamStatus::start();
    // The encoder's last output (sent or dropped): drives the "retrying" status and stuck checks.
    let mut last_picture = Instant::now();
    let mut stats = StreamStats::default();
    let mut stats_window = Instant::now();
    let mut metadata = None;
    let mut software_scale = false;
    let mut poll = interval(Duration::from_millis(250));
    poll.set_missed_tick_behavior(MissedTickBehavior::Skip);
    let mut wait_before_retry = false;
    // With the app drawing the cursor, FFmpeg leaves it out of the frames and the cursor travels
    // as small text messages instead: it then moves at the phone's frame rate with network latency
    // only, not capture + encode + decode latency, and is never in the picture twice.
    let mut cursors = settings.cursor_overlay.then(SystemCursors::load);
    let mut sender = CursorSender::default();
    let mut cursor_poll = interval(Duration::from_millis(8));
    cursor_poll.set_missed_tick_behavior(MissedTickBehavior::Skip);
    loop {
        if wait_before_retry {
            if !status.keepalive(&mut socket).await
                || !status.report(&mut socket, last_picture).await
                || !retry(&mut socket, &mut status).await
            {
                break;
            }
        }
        wait_before_retry = true;
        // Every (re)start sends the cursor again: the app may have hidden it while the agent waited,
        // and a cursor that did not move meanwhile would otherwise never be sent.
        sender.reset();
        let size = desktop::primary_size();
        if size.w == 0 || size.h == 0 || display::is_locked() {
            continue;
        }
        let Ok((adapter, output)) = desktop::primary_output_indices() else {
            continue;
        };
        let device = format!("d3d11va=desktop:{adapter}");
        let height = settings.height;
        let width = ((u64::from(size.w) * u64::from(height) / u64::from(size.h)) as u32)
            .clamp(2, 3840)
            & !1;
        let scale = height != size.h || width != size.w;
        if metadata != Some(size) {
            if !stream_text(
                &mut socket,
                json!({
                    "codec": "h264", "w": width, "h": height,
                    "source_w": size.w, "source_h": size.h, "fps": settings.fps
                }),
            )
            .await
            {
                break;
            }
            metadata = Some(size);
        }
        let capture = format!(
            "ddagrab=output_idx={output}:framerate={}:draw_mouse={}:dup_frames=1",
            settings.fps,
            u8::from(cursors.is_none()),
        );
        let graph = if !scale {
            capture
        } else if software_scale {
            format!(
                "{capture},hwdownload,format=bgra,scale={width}:{height}:flags=fast_bilinear,format=nv12"
            )
        } else {
            format!("{capture},scale_d3d11=width={width}:height={height}:format=nv12")
        };
        let mut command = Command::new(&executable);
        command
            .args(encoder_args(&settings, &device, &graph))
            .stdin(Stdio::null())
            .stdout(Stdio::piped())
            .stderr(Stdio::piped());
        let (mut child, _job) = match start_capped(&mut command, cap_encoder).await {
            Ok(started) => started,
            Err(StartError::Spawn(error)) => {
                log(&format!("Could not start FFmpeg: {error}"));
                break;
            }
            Err(StartError::Cap(error)) => {
                log(&format!("Could not start FFmpeg inside its CPU limit: {error}"));
                break;
            }
        };
        let mut stdout = child.stdout.take().expect("stdout is piped");
        let mut stderr = child.stderr.take().expect("stderr is piped");
        let errors = tokio::spawn(async move {
            let mut chunk = [0; 2048];
            let mut details = Vec::new();
            while let Ok(count @ 1..) = stderr.read(&mut chunk).await {
                let remaining = 8192_usize.saturating_sub(details.len());
                details.extend_from_slice(&chunk[..count.min(remaining)]);
            }
            details
        });
        let started = Instant::now();
        let mut sent = false;
        let mut last_idr = started;
        let mut last_success = Instant::now();
        let mut gate = FrameGate::default();
        let mut parser = AnnexB::default();
        let mut chunk = vec![0; 64 * 1024];
        let cause = 'units: loop {
            tokio::select! {
                incoming = socket.recv() => match incoming {
                    // The next IDR is at most a second away (`-g` = fps): only a stuck encoder
                    // is restarted for a keyframe request.
                    Some(Ok(Message::Text(text))) if text == "keyframe"
                        && encoder_stuck(last_idr.elapsed()) => break Restart::Keyframe,
                    Some(Ok(Message::Pong(_))) => status.pong(),
                    Some(Ok(Message::Close(_))) | Some(Err(_)) | None => break Restart::Disconnect,
                    _ => {}
                },
                _ = cursor_poll.tick(), if cursors.is_some() => {
                    let cursor = cursor_on_output(
                        cursors.as_mut().and_then(SystemCursors::read),
                        size.w,
                        size.h,
                    );
                    let image = || match cursor {
                        Cursor::At { handle, .. } => cursor_image(handle),
                        Cursor::Hidden => None,
                    };
                    if let Some(message) = sender.message(cursor, image) {
                        let mut inbox = Inbox::default();
                        let text = Message::Text(message.to_string().into());
                        let result = send_watching(&mut socket, text, STREAM_SEND_TIMEOUT, &mut inbox).await;
                        if inbox.pong {
                            status.pong();
                        }
                        if result != Sent::Ok {
                            break Restart::Disconnect;
                        }
                        if inbox.keyframe && encoder_stuck(last_idr.elapsed()) {
                            break Restart::Keyframe;
                        }
                    }
                }
                _ = poll.tick() => {
                    if !status.keepalive(&mut socket).await || !status.report(&mut socket, last_picture).await {
                        break Restart::Disconnect;
                    }
                    if gate.dead(last_success.elapsed()) {
                        log("Video socket took no frame for three seconds; ending the stream");
                        break Restart::Disconnect;
                    }
                    if encoder_stuck(last_picture.max(started).elapsed()) {
                        break Restart::Stalled;
                    }
                    if let Some(line) = stats.line(stats_window.elapsed(), false) {
                        log(&line);
                        stats_window = Instant::now();
                    }
                }
                result = stdout.read(&mut chunk) => {
                    let count = match result {
                        Ok(count @ 1..) => count,
                        Ok(0) => break Restart::EncoderExit,
                        Err(error) if error.kind() == io::ErrorKind::Interrupted => continue,
                        Err(error) => {
                            log(&format!("FFmpeg pipe: {error}"));
                            break Restart::EncoderExit;
                        }
                    };
                    parser.data.extend_from_slice(&chunk[..count]);
                    while let Some(unit) = parser.next_unit() {
                        let idr = is_idr(&unit);
                        last_picture = Instant::now();
                        if idr {
                            last_idr = last_picture;
                        }
                        status.frame();
                        if !gate.admit(idr) {
                            stats.dropped();
                            continue;
                        }
                        let bytes = unit.len();
                        let sending = Instant::now();
                        // Reads the socket during the write: a Close/EOF ends the stream (and
                        // kills FFmpeg) at once, not after the buffered units' sends time out.
                        let mut inbox = Inbox::default();
                        let result = send_watching(
                            &mut socket,
                            Message::Binary(unit.into()),
                            FRAME_SEND_TIMEOUT,
                            &mut inbox,
                        )
                        .await;
                        if inbox.pong {
                            status.pong();
                        }
                        match result {
                            Sent::Ok => {
                                stats.sent(bytes, sending.elapsed());
                                gate.sent(idr);
                                sent = true;
                                last_success = Instant::now();
                            }
                            Sent::Disconnected => break 'units Restart::Disconnect,
                            Sent::TimedOut => {
                                stats.dropped();
                                if !gate.timed_out(last_success.elapsed()) {
                                    log("Video socket took no frame for three seconds; ending the stream");
                                    break 'units Restart::Disconnect;
                                }
                            }
                        }
                        if inbox.keyframe && encoder_stuck(last_idr.elapsed()) {
                            break 'units Restart::Keyframe;
                        }
                    }
                    if parser.data.len() > 4 * 1024 * 1024 {
                        log("FFmpeg access unit exceeded 4 MiB");
                        break Restart::EncoderExit;
                    }
                }
            }
        };
        let _ = child.kill().await;
        let details = errors.await.unwrap_or_default();
        if !matches!(cause, Restart::Disconnect) {
            stats.restarted();
        }
        match cause {
            Restart::Disconnect => break,
            Restart::Keyframe => {
                log("FFmpeg produced no keyframe for three seconds; restarting the encoder");
                last_picture = Instant::now();
                wait_before_retry = false;
            }
            Restart::Stalled => {
                log("FFmpeg produced no desktop data for three seconds; restarting capture");
            }
            Restart::EncoderExit => {
                let details = String::from_utf8_lossy(&details);
                if sent {
                    log(&format!("FFmpeg: {}", details.trim()));
                }
                // ddagrab reports desktop switches and mode changes as fatal filter errors.
                // Rebuild the device, output selection, and encoder on the same socket.
                if sent
                    || display::is_off()
                    || display::is_locked()
                    || details.contains("Parsed_ddagrab")
                {
                    continue;
                }
                if scale && !software_scale {
                    // Some drivers cannot use duplication surfaces in the D3D11 video processor.
                    software_scale = true;
                    continue;
                }
                log(&format!("H.264 encoder unavailable: {}", details.trim()));
                break;
            }
        }
    }
    if let Some(line) = stats.line(stats_window.elapsed(), true) {
        log(&line);
    }
    let _ = timeout(STREAM_SEND_TIMEOUT, socket.send(Message::Close(None))).await;
}

#[cfg(windows)]
enum Restart {
    Disconnect,
    Keyframe,
    Stalled,
    EncoderExit,
}

#[cfg(windows)]
async fn retry(
    socket: &mut axum::extract::ws::WebSocket,
    status: &mut crate::server::StreamStatus,
) -> bool {
    use axum::extract::ws::Message;
    use std::time::Duration;
    let pause = tokio::time::sleep(Duration::from_millis(350));
    tokio::pin!(pause);
    loop {
        tokio::select! {
            _ = &mut pause => return true,
            incoming = socket.recv() => match incoming {
                Some(Ok(Message::Pong(_))) => status.pong(),
                Some(Ok(Message::Close(_))) | Some(Err(_)) | None => return false,
                _ => {}
            }
        }
    }
}

/// CREATE_NO_WINDOW | BELOW_NORMAL_PRIORITY_CLASS | CREATE_SUSPENDED.
pub const ENCODER_CREATION_FLAGS: u32 = 0x0800_0000 | 0x0000_4000 | 0x0000_0004;

#[cfg(windows)]
#[derive(Debug)]
enum StartError {
    Spawn(std::io::Error),
    /// The Job object or the resume failed; the still-suspended child was killed.
    Cap(std::io::Error),
}

/// Starts `command` suspended, puts it in the Job object `cap` returns, then resumes it. FFmpeg
/// never runs a single instruction outside its CPU cap: on any failure the suspended child is
/// killed. `cap` is `cap_encoder` in production; tests inject a failing one.
#[cfg(windows)]
async fn start_capped(
    command: &mut tokio::process::Command,
    cap: impl FnOnce(&tokio::process::Child) -> std::io::Result<std::os::windows::io::OwnedHandle>,
) -> Result<(tokio::process::Child, std::os::windows::io::OwnedHandle), StartError> {
    let mut child = command
        .creation_flags(ENCODER_CREATION_FLAGS)
        .kill_on_drop(true)
        .spawn()
        .map_err(StartError::Spawn)?;
    match cap(&child).and_then(|job| resume_encoder(&child).map(|()| job)) {
        Ok(job) => Ok((child, job)),
        Err(error) => {
            let _ = child.kill().await;
            Err(StartError::Cap(error))
        }
    }
}

/// Resumes the encoder started with CREATE_SUSPENDED after it joined its Job object. A suspended
/// new process has only its main thread; every thread of the process is resumed.
#[cfg(windows)]
fn resume_encoder(child: &tokio::process::Child) -> std::io::Result<()> {
    use std::io;
    use windows::Win32::{
        Foundation::CloseHandle,
        System::{
            Diagnostics::ToolHelp::{
                CreateToolhelp32Snapshot, TH32CS_SNAPTHREAD, THREADENTRY32, Thread32First,
                Thread32Next,
            },
            Threading::{OpenThread, ResumeThread, THREAD_SUSPEND_RESUME},
        },
    };
    let pid = child
        .id()
        .ok_or_else(|| io::Error::other("encoder exited before it was resumed"))?;
    let mut resumed = 0;
    let mut failure = None;
    // SAFETY: every handle opened here is closed before returning; the entry is sized via dwSize.
    unsafe {
        let snapshot = CreateToolhelp32Snapshot(TH32CS_SNAPTHREAD, 0)?;
        let mut entry = THREADENTRY32 {
            dwSize: std::mem::size_of::<THREADENTRY32>() as u32,
            ..Default::default()
        };
        let mut more = Thread32First(snapshot, &mut entry).is_ok();
        while more {
            if entry.th32OwnerProcessID == pid {
                match OpenThread(THREAD_SUSPEND_RESUME, false, entry.th32ThreadID) {
                    Ok(thread) => {
                        if ResumeThread(thread) == u32::MAX {
                            failure = Some(io::Error::last_os_error());
                        } else {
                            resumed += 1;
                        }
                        let _ = CloseHandle(thread);
                    }
                    Err(error) => failure = Some(error.into()),
                }
            }
            more = Thread32Next(snapshot, &mut entry).is_ok();
        }
        let _ = CloseHandle(snapshot);
    }
    match (resumed, failure) {
        (_, Some(error)) => Err(error),
        (0, None) => Err(io::Error::other("encoder main thread not found")),
        _ => Ok(()),
    }
}

#[cfg(windows)]
fn cap_encoder(
    child: &tokio::process::Child,
) -> std::io::Result<std::os::windows::io::OwnedHandle> {
    use std::{
        io,
        mem::size_of_val,
        os::windows::io::{FromRawHandle, OwnedHandle},
    };
    use windows::{
        Win32::{Foundation::HANDLE, System::JobObjects::*},
        core::PCWSTR,
    };
    let child = child
        .raw_handle()
        .ok_or_else(|| io::Error::other("encoder has no process handle"))?;
    // Windows expresses the CPU limit in hundredths of a percentage point.
    let cpu = JOBOBJECT_CPU_RATE_CONTROL_INFORMATION {
        ControlFlags: JOB_OBJECT_CPU_RATE_CONTROL_ENABLE | JOB_OBJECT_CPU_RATE_CONTROL_HARD_CAP,
        Anonymous: JOBOBJECT_CPU_RATE_CONTROL_INFORMATION_0 { CpuRate: ENCODER_CPU_RATE },
    };
    let mut limits = JOBOBJECT_EXTENDED_LIMIT_INFORMATION::default();
    limits.BasicLimitInformation.LimitFlags = JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE;
    unsafe {
        let job = CreateJobObjectW(None, PCWSTR::null())?;
        let owner = OwnedHandle::from_raw_handle(job.0);
        SetInformationJobObject(
            job,
            JobObjectCpuRateControlInformation,
            (&raw const cpu).cast(),
            size_of_val(&cpu) as u32,
        )?;
        SetInformationJobObject(
            job,
            JobObjectExtendedLimitInformation,
            (&raw const limits).cast(),
            size_of_val(&limits) as u32,
        )?;
        AssignProcessToJobObject(job, HANDLE(child))?;
        Ok(owner)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn params(cur: Option<u8>) -> Params {
        Params {
            fps: None,
            br: None,
            h: None,
            cur,
        }
    }

    #[test]
    fn cursor_overlay_is_opt_in_and_validated() {
        // Older apps send no `cur`: FFmpeg keeps drawing the cursor into the frames.
        assert!(!params(None).settings().unwrap().cursor_overlay);
        assert!(!params(Some(0)).settings().unwrap().cursor_overlay);
        assert!(params(Some(1)).settings().unwrap().cursor_overlay);
        assert!(params(Some(2)).settings().is_none());
    }

    fn reading(x: i32, y: i32) -> Option<Reading> {
        Some(Reading {
            x,
            y,
            shape: Shape::Arrow,
            size: 48,
            handle: 7,
        })
    }

    fn at(x: i32, y: i32, shape: Shape, handle: isize) -> Cursor {
        Cursor::At {
            x,
            y,
            shape,
            size: 48,
            handle,
        }
    }

    #[test]
    fn only_a_shown_cursor_on_the_primary_monitor_is_drawn() {
        assert_eq!(
            cursor_on_output(reading(0, 0), 1920, 1080),
            at(0, 0, Shape::Arrow, 7)
        );
        assert_eq!(
            cursor_on_output(reading(1919, 1079), 1920, 1080),
            at(1919, 1079, Shape::Arrow, 7)
        );
        // On the monitor to the right or left of the primary one, or hidden: nothing to draw.
        for (x, y) in [(1920, 500), (500, 1080), (-1, 500), (500, -3)] {
            assert_eq!(cursor_on_output(reading(x, y), 1920, 1080), Cursor::Hidden);
        }
        assert_eq!(cursor_on_output(None, 1920, 1080), Cursor::Hidden);
        assert_eq!(cursor_on_output(reading(0, 0), 0, 0), Cursor::Hidden);
    }

    #[test]
    fn cursor_messages_match_the_app_protocol() {
        // `z` is the cursor's size in PC pixels (32 at 100 %), so the app scales its glyph to it.
        assert_eq!(
            cursor_message(at(12, 34, Shape::IBeam, 3), None),
            json!({"t": "cursor", "v": true, "x": 12, "y": 34, "s": "ibeam", "z": 48})
        );
        assert_eq!(
            cursor_message(Cursor::Hidden, None),
            json!({"t": "cursor", "v": false})
        );
        let image = CursorImage {
            width: 1,
            height: 2,
            hot_x: 0,
            hot_y: 1,
            rgba: vec![1, 2, 3, 4, 5, 6, 7, 8],
        };
        assert_eq!(
            cursor_message(at(1, 2, Shape::Other, 9), Some(&image)),
            json!({"t": "cursor", "v": true, "x": 1, "y": 2, "s": "other", "z": 48, "k": 9,
                   "img": {"w": 1, "h": 2, "hx": 0, "hy": 1, "px": "AQIDBAUGBwg="}})
        );
        let names = [
            Shape::Arrow,
            Shape::IBeam,
            Shape::Hand,
            Shape::Wait,
            Shape::Working,
            Shape::Cross,
            Shape::SizeWE,
            Shape::SizeNS,
            Shape::SizeNWSE,
            Shape::SizeNESW,
            Shape::SizeAll,
            Shape::No,
            Shape::Help,
            Shape::Other,
        ]
        .map(Shape::name);
        // The Android side (RemoteCursor.kt) parses exactly these names.
        assert_eq!(
            names.join(","),
            "arrow,ibeam,hand,wait,working,cross,size_we,size_ns,size_nwse,size_nesw,size_all,no,help,other"
        );
    }

    #[test]
    fn an_app_cursor_sends_its_picture_once_per_cursor_and_again_after_a_reset() {
        let picture = || {
            Some(CursorImage {
                width: 1,
                height: 1,
                hot_x: 0,
                hot_y: 0,
                rgba: vec![0, 0, 0, 255],
            })
        };
        let has_image = |m: Option<Value>| m.expect("a message").get("img").is_some();
        let mut sender = CursorSender::default();
        assert!(has_image(sender.message(at(1, 1, Shape::Other, 5), picture)));
        // Still: nothing new to send.
        assert!(sender.message(at(1, 1, Shape::Other, 5), || panic!("not read")).is_none());
        // Moving the same app cursor: position only, the app keeps the picture.
        assert!(!has_image(sender.message(at(2, 1, Shape::Other, 5), || panic!("not read"))));
        // A standard shape never carries a picture; back to the same app cursor needs none either.
        assert!(!has_image(sender.message(at(2, 1, Shape::Arrow, 1), || panic!("not read"))));
        assert!(!has_image(sender.message(at(2, 1, Shape::Other, 5), || panic!("not read"))));
        // Another app cursor sends its own picture.
        assert!(has_image(sender.message(at(2, 1, Shape::Other, 6), picture)));
        // A picture that could not be read is tried again with the next message.
        assert!(!has_image(sender.message(at(3, 1, Shape::Other, 8), || None)));
        assert!(has_image(sender.message(at(4, 1, Shape::Other, 8), picture)));
        // After a restart the same, still cursor goes out again, picture included (the app may
        // have dropped it with the old socket).
        sender.reset();
        assert!(has_image(sender.message(at(4, 1, Shape::Other, 8), picture)));
        sender.reset();
        assert!(sender.message(Cursor::Hidden, || None).is_some());
    }

    #[test]
    fn base64_matches_the_standard_alphabet_with_padding() {
        assert_eq!(base64(b""), "");
        assert_eq!(base64(b"f"), "Zg==");
        assert_eq!(base64(b"fo"), "Zm8=");
        assert_eq!(base64(b"foo"), "Zm9v");
        assert_eq!(base64(b"foobar"), "Zm9vYmFy");
        assert_eq!(base64(&[255, 254, 253]), "//79");
    }

    #[test]
    fn cursor_pictures_become_straight_alpha_rgba() {
        // GDI rows are BGRA; a mask pixel is black (0) or white (non-zero).
        const SET: [u8; 4] = [255, 255, 255, 0];
        const CLEAR: [u8; 4] = [0, 0, 0, 0];
        // Colour cursor with its own alpha: kept, channels reordered.
        let color = [10, 20, 30, 128, 0, 0, 0, 0];
        let mask = [CLEAR, SET].concat();
        assert_eq!(
            cursor_rgba(2, 1, Some(&color), &mask).unwrap(),
            vec![30, 20, 10, 128, 0, 0, 0, 0]
        );
        // Colour cursor without alpha: the AND mask decides (clear = opaque).
        let color = [10, 20, 30, 0, 0, 0, 0, 0];
        assert_eq!(
            cursor_rgba(2, 1, Some(&color), &mask).unwrap(),
            vec![30, 20, 10, 255, 0, 0, 0, 0]
        );
        // Monochrome: AND rows over XOR rows. 0/0 black, 0/1 white, 1/0 transparent, 1/1 inverts.
        let mono = [CLEAR, CLEAR, SET, SET, CLEAR, SET, CLEAR, SET].concat();
        assert_eq!(
            cursor_rgba(4, 1, None, &mono).unwrap(),
            vec![0, 0, 0, 255, 255, 255, 255, 255, 0, 0, 0, 0, 0, 0, 0, 255]
        );
        // Short buffers are refused, not read out of bounds.
        assert!(cursor_rgba(4, 1, None, &mono[..16]).is_none());
        assert!(cursor_rgba(2, 1, Some(&color[..4]), &mask).is_none());
    }

    fn fps(value: Option<u32>) -> u32 {
        Params { fps: value, br: None, h: None, cur: None }.settings().unwrap().fps
    }

    #[test]
    fn frame_rate_is_clamped_to_15_through_60_and_defaults_to_60() {
        assert_eq!(fps(None), 60);
        assert_eq!(fps(Some(15)), 15);
        assert_eq!(fps(Some(24)), 24);
        assert_eq!(fps(Some(30)), 30);
        assert_eq!(fps(Some(60)), 60);
        assert_eq!(fps(Some(0)), 15);
        assert_eq!(fps(Some(10)), 15);
        assert_eq!(fps(Some(120)), 60);
    }

    fn arg_after<'a>(args: &'a [String], flag: &str) -> &'a str {
        let at = args.iter().position(|arg| arg == flag).unwrap();
        &args[at + 1]
    }

    #[test]
    fn encoder_gop_rate_and_vbv_follow_the_frame_rate() {
        for (rate, mbps) in [(15, 4), (24, 16), (30, 16), (60, 16), (60, 24)] {
            let settings = Params { fps: Some(rate), br: Some(mbps), h: None, cur: None }
                .settings()
                .unwrap();
            let args = encoder_args(&settings, "d3d11va=desktop:0", "ddagrab");
            // An IDR every second: a phone that dropped frames waits at most that long.
            assert_eq!(arg_after(&args, "-g"), rate.to_string());
            assert_eq!(arg_after(&args, "-r"), rate.to_string());
            assert_eq!(arg_after(&args, "-bufsize"), (mbps * 1_000_000 / rate).to_string());
            assert_eq!(arg_after(&args, "-b:v"), format!("{mbps}M"));
            assert_eq!(arg_after(&args, "-maxrate"), format!("{mbps}M"));
            assert_eq!(arg_after(&args, "-filter_complex"), "ddagrab");
            assert_eq!(arg_after(&args, "-init_hw_device"), "d3d11va=desktop:0");
            assert_eq!(args.last().unwrap(), "pipe:1");
        }
    }

    #[test]
    fn encoder_cpu_cap_is_raised_but_bounded() {
        assert_eq!(ENCODER_CPU_RATE, 1000);
        assert!(ENCODER_CPU_RATE > 0);
        assert!(ENCODER_CPU_RATE <= ENCODER_CPU_RATE_CEILING);
        assert_eq!(ENCODER_CPU_RATE_CEILING, 1500);
    }

    #[test]
    fn finds_idr_pictures_in_access_units() {
        let idr = [0, 0, 0, 1, 9, 0xf0, 0, 0, 1, 0x67, 1, 0, 0, 1, 0x68, 2, 0, 0, 1, 0x65, 3];
        let p = [0, 0, 1, 9, 0xf0, 0, 0, 1, 0x41, 4];
        assert!(is_idr(&idr));
        assert!(!is_idr(&p));
        assert!(!is_idr(&[]));
        assert!(!is_idr(&[0, 0, 1]));
    }

    #[test]
    fn keyframe_requests_restart_only_a_stuck_encoder() {
        assert!(!encoder_stuck(Duration::ZERO));
        assert!(!encoder_stuck(Duration::from_millis(900)));
        assert!(!encoder_stuck(Duration::from_secs(3)));
        assert!(encoder_stuck(Duration::from_millis(3001)));
    }

    #[test]
    fn a_slow_socket_skips_p_frames_until_the_next_idr() {
        let mut gate = FrameGate::default();
        assert!(gate.admit(false) && gate.admit(true));
        // A send that hit the timeout: the stream goes on, later P-frames are dropped.
        assert!(gate.timed_out(FRAME_SEND_TIMEOUT));
        assert!(!gate.admit(false));
        assert!(gate.admit(true));
        // The IDR got through: P-frames flow again.
        gate.sent(true);
        assert!(gate.admit(false));
        // A P-frame that got through while skipping does not end skipping (it can't be decoded).
        assert!(gate.timed_out(FRAME_SEND_TIMEOUT));
        gate.sent(false);
        assert!(!gate.admit(false));
    }

    #[test]
    fn a_socket_with_no_successful_send_for_three_seconds_is_dead() {
        let mut gate = FrameGate::default();
        assert!(gate.timed_out(Duration::from_secs(1)));
        assert!(gate.timed_out(Duration::from_millis(2999)));
        assert!(!gate.timed_out(Duration::from_secs(3)));
    }

    #[test]
    fn a_skipping_gate_with_no_send_for_three_seconds_is_dead_without_a_new_send() {
        let mut gate = FrameGate::default();
        // Not skipping: an idle encoder (locked PC) is not a dead client.
        assert!(!gate.dead(Duration::from_secs(60)));
        assert!(gate.timed_out(FRAME_SEND_TIMEOUT));
        assert!(!gate.dead(Duration::from_millis(2999)));
        assert!(gate.dead(DEAD_SOCKET));
        gate.sent(true);
        assert!(!gate.dead(Duration::from_secs(60)));
    }

    #[test]
    fn the_encoder_starts_suspended_hidden_and_below_normal() {
        assert_eq!(ENCODER_CREATION_FLAGS & 0x4, 0x4, "CREATE_SUSPENDED");
        assert_eq!(ENCODER_CREATION_FLAGS & 0x0800_0000, 0x0800_0000, "CREATE_NO_WINDOW");
        assert_eq!(ENCODER_CREATION_FLAGS & 0x4000, 0x4000, "BELOW_NORMAL_PRIORITY_CLASS");
    }

    /// A WebSocket as the stream loop sees it: reads come from the phone; a stalled client
    /// (full TCP window) never lets a write finish and never wakes the writer, but reads still work.
    struct FakeSocket {
        incoming: tokio::sync::mpsc::UnboundedReceiver<Result<Message, std::io::Error>>,
        stalled: bool,
        sent: Vec<Message>,
    }

    use axum::extract::ws::Message;
    use std::{pin::Pin, task::{Context, Poll}};

    impl futures_util::Stream for FakeSocket {
        type Item = Result<Message, std::io::Error>;
        fn poll_next(mut self: Pin<&mut Self>, cx: &mut Context<'_>) -> Poll<Option<Self::Item>> {
            self.incoming.poll_recv(cx)
        }
    }

    impl futures_util::Sink<Message> for FakeSocket {
        type Error = std::io::Error;
        fn poll_ready(self: Pin<&mut Self>, _: &mut Context<'_>) -> Poll<Result<(), Self::Error>> {
            if self.stalled { Poll::Pending } else { Poll::Ready(Ok(())) }
        }
        fn start_send(mut self: Pin<&mut Self>, item: Message) -> Result<(), Self::Error> {
            self.sent.push(item);
            Ok(())
        }
        fn poll_flush(self: Pin<&mut Self>, _: &mut Context<'_>) -> Poll<Result<(), Self::Error>> {
            if self.stalled { Poll::Pending } else { Poll::Ready(Ok(())) }
        }
        fn poll_close(self: Pin<&mut Self>, _: &mut Context<'_>) -> Poll<Result<(), Self::Error>> {
            Poll::Ready(Ok(()))
        }
    }

    fn fake(stalled: bool) -> (FakeSocket, tokio::sync::mpsc::UnboundedSender<Result<Message, std::io::Error>>) {
        let (tx, incoming) = tokio::sync::mpsc::unbounded_channel();
        (FakeSocket { incoming, stalled, sent: Vec::new() }, tx)
    }

    fn unit() -> Message {
        Message::Binary(vec![0, 0, 0, 1, 9, 0x10].into())
    }

    /// `cmd /c` that writes `marker`, stays alive ~1 s, then exits 7. No capture involved.
    #[cfg(windows)]
    fn harmless_child(marker: &std::path::Path) -> tokio::process::Command {
        let mut command = tokio::process::Command::new("cmd.exe");
        command
            .arg("/c")
            .raw_arg(format!(
                "echo ran> \"{}\" & ping -n 2 127.0.0.1 >nul & exit 7",
                marker.display()
            ))
            .stdin(std::process::Stdio::null())
            .stdout(std::process::Stdio::null())
            .stderr(std::process::Stdio::null());
        command
    }

    #[cfg(windows)]
    #[tokio::test]
    async fn the_encoder_start_runs_the_child_only_inside_the_capped_job() {
        use std::os::windows::io::AsRawHandle;
        use windows::Win32::{
            Foundation::{BOOL, HANDLE},
            System::JobObjects::{
                IsProcessInJob, JOBOBJECT_CPU_RATE_CONTROL_INFORMATION,
                JobObjectCpuRateControlInformation, QueryInformationJobObject,
            },
        };
        let dir = tempfile::tempdir().unwrap();
        let marker = dir.path().join("ran.txt");
        let mut command = harmless_child(&marker);
        let probe = marker.clone();
        let (mut child, job) = start_capped(&mut command, |child| {
            // Suspended: the child has had time to run, but has not written its marker.
            std::thread::sleep(Duration::from_millis(400));
            assert!(!probe.exists(), "the child ran before it joined the Job object");
            cap_encoder(child)
        })
        .await
        .expect("start inside the cap");
        let process = HANDLE(child.raw_handle().expect("running"));
        let job_handle = HANDLE(job.as_raw_handle());
        let mut inside = BOOL(0);
        let mut cpu = JOBOBJECT_CPU_RATE_CONTROL_INFORMATION::default();
        unsafe {
            IsProcessInJob(process, job_handle, &mut inside).unwrap();
            QueryInformationJobObject(
                job_handle,
                JobObjectCpuRateControlInformation,
                (&raw mut cpu).cast(),
                std::mem::size_of_val(&cpu) as u32,
                None,
            )
            .unwrap();
        }
        assert!(inside.as_bool(), "child is not in the capped Job object");
        assert_eq!(unsafe { cpu.Anonymous.CpuRate }, ENCODER_CPU_RATE);
        let status = tokio::time::timeout(Duration::from_secs(20), child.wait())
            .await
            .expect("child exits")
            .unwrap();
        assert_eq!(status.code(), Some(7));
        assert!(marker.exists(), "the resumed child really ran");
    }

    #[cfg(windows)]
    #[tokio::test]
    async fn a_failed_job_assignment_kills_the_suspended_child_before_it_runs() {
        use windows::Win32::{
            Foundation::{CloseHandle, STILL_ACTIVE},
            System::Threading::{GetExitCodeProcess, OpenProcess, PROCESS_QUERY_LIMITED_INFORMATION},
        };
        let dir = tempfile::tempdir().unwrap();
        let marker = dir.path().join("ran.txt");
        let mut command = harmless_child(&marker);
        let mut pid = 0;
        let result = start_capped(&mut command, |child| {
            pid = child.id().unwrap();
            Err(std::io::Error::other("injected assign failure"))
        })
        .await;
        assert!(matches!(result, Err(StartError::Cap(_))), "{result:?}");
        assert_ne!(pid, 0);
        std::thread::sleep(Duration::from_millis(1500));
        assert!(!marker.exists(), "the child ran uncapped");
        unsafe {
            // Gone entirely, or exited: never still running.
            if let Ok(process) = OpenProcess(PROCESS_QUERY_LIMITED_INFORMATION, false, pid) {
                let mut code = 0;
                GetExitCodeProcess(process, &mut code).unwrap();
                let _ = CloseHandle(process);
                assert_ne!(code, STILL_ACTIVE.0 as u32, "suspended child left alive");
            }
        }
    }

    #[tokio::test]
    async fn a_close_during_a_stalled_write_ends_the_send_at_once() {
        let (mut socket, phone) = fake(true);
        tokio::spawn(async move {
            tokio::time::sleep(Duration::from_millis(50)).await;
            let _ = phone.send(Ok(Message::Close(None)));
            // Keep the channel open: only the Close frame may end the send.
            tokio::time::sleep(Duration::from_secs(10)).await;
        });
        let started = std::time::Instant::now();
        let mut inbox = Inbox::default();
        let result = send_watching(&mut socket, unit(), Duration::from_secs(5), &mut inbox).await;
        assert_eq!(result, Sent::Disconnected);
        assert!(started.elapsed() < Duration::from_secs(1), "took {:?}", started.elapsed());
    }

    #[tokio::test]
    async fn eof_or_a_read_error_during_a_stalled_write_ends_the_send() {
        let (mut socket, phone) = fake(true);
        drop(phone);
        let mut inbox = Inbox::default();
        assert_eq!(
            send_watching(&mut socket, unit(), Duration::from_secs(5), &mut inbox).await,
            Sent::Disconnected
        );
        let (mut socket, phone) = fake(true);
        phone.send(Err(std::io::Error::other("reset"))).unwrap();
        assert_eq!(
            send_watching(&mut socket, unit(), Duration::from_secs(5), &mut inbox).await,
            Sent::Disconnected
        );
    }

    #[tokio::test]
    async fn a_stalled_client_that_stays_connected_times_out_at_the_limit() {
        let (mut socket, _phone) = fake(true);
        let started = std::time::Instant::now();
        let mut inbox = Inbox::default();
        let result = send_watching(&mut socket, unit(), Duration::from_millis(100), &mut inbox).await;
        assert_eq!(result, Sent::TimedOut);
        assert!(started.elapsed() >= Duration::from_millis(100));
        assert!(started.elapsed() < Duration::from_secs(1));
    }

    #[tokio::test]
    async fn pongs_and_keyframe_requests_read_during_a_send_are_kept() {
        let (mut socket, phone) = fake(false);
        phone.send(Ok(Message::Pong(Default::default()))).unwrap();
        phone.send(Ok(Message::Text("keyframe".into()))).unwrap();
        phone.send(Ok(Message::Text("other".into()))).unwrap();
        let mut inbox = Inbox::default();
        let result = send_watching(&mut socket, unit(), FRAME_SEND_TIMEOUT, &mut inbox).await;
        assert_eq!(result, Sent::Ok);
        assert_eq!(inbox, Inbox { pong: true, keyframe: true });
        assert_eq!(socket.sent, vec![unit()]);
    }

    #[test]
    fn stats_line_every_ten_seconds() {
        let mut stats = StreamStats::default();
        for _ in 0..300 {
            stats.sent(10_000, Duration::from_millis(4));
        }
        stats.sent(10_000, Duration::from_millis(612));
        stats.dropped();
        stats.dropped();
        stats.restarted();
        assert_eq!(stats.line(Duration::from_secs(9), false), None);
        assert_eq!(
            stats.line(Duration::from_secs(10), false).unwrap(),
            "Video: 30.1 fps sent, 3010000 bytes (2408 kbit/s), 2 dropped, 1 restarts, max send 612 ms"
        );
        // The window starts over.
        assert_eq!(stats.line(Duration::from_secs(10), false).unwrap(),
            "Video: 0.0 fps sent, 0 bytes (0 kbit/s), 0 dropped, 0 restarts, max send 0 ms");
        // A final short window is logged only when something happened.
        assert_eq!(stats.line(Duration::from_secs(2), true), None);
        stats.dropped();
        assert_eq!(stats.line(Duration::from_secs(2), true).unwrap(),
            "Video: 0.0 fps sent, 0 bytes (0 kbit/s), 1 dropped, 0 restarts, max send 0 ms");
    }

    #[test]
    fn reads_fragmented_annex_b_and_preserves_picture_headers() {
        let first = [
            0, 0, 0, 1, 9, 0xf0, 0, 0, 1, 0x67, 1, 0, 0, 1, 0x68, 2, 0, 0, 1, 0x65, 3,
        ];
        let second = [0, 0, 1, 9, 0xf0, 0, 0, 1, 0x41, 4];
        let third = [0, 0, 0, 1, 9, 0xf0];
        let mut parser = AnnexB::default();
        let units: Vec<_> = first
            .iter()
            .chain(&second)
            .chain(&third)
            .filter_map(|byte| {
                parser.data.push(*byte);
                parser.next_unit()
            })
            .collect();
        assert_eq!(units, vec![first.to_vec(), second.to_vec()]);
    }
}
