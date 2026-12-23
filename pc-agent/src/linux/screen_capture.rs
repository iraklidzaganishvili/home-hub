//! Pictures of one monitor through `ext-image-copy-capture-v1`, straight into the encoder's stdin.
//!
//! One thread per stream. The compositor copies a frame only when something on the monitor changed
//! (damage), so a still desktop costs nothing but the heartbeat. Frames are asked for at most `fps`
//! times a second, and never while the phone is behind (`Pace`): what it gets next is always the
//! newest picture, not a queue of old ones.

use std::{
    collections::VecDeque,
    fs::File,
    io::Write,
    os::{
        fd::{AsFd, AsRawFd, FromRawFd, OwnedFd},
        unix::net::UnixStream,
    },
    path::Path,
    sync::{
        Arc, Mutex,
        atomic::{AtomicBool, AtomicU64, AtomicUsize, Ordering},
    },
    time::{Duration, Instant},
};

use wayland_client::{
    Connection, Dispatch, EventQueue, Proxy, QueueHandle, WEnum, delegate_noop,
    globals::{GlobalList, GlobalListContents, registry_queue_init},
    protocol::{
        wl_buffer::WlBuffer,
        wl_output::{self, WlOutput},
        wl_registry::{self, WlRegistry},
        wl_shm::{self, WlShm},
        wl_shm_pool::WlShmPool,
    },
};
use wayland_protocols::ext::{
    image_capture_source::v1::client::{
        ext_image_capture_source_v1::ExtImageCaptureSourceV1,
        ext_output_image_capture_source_manager_v1::ExtOutputImageCaptureSourceManagerV1,
    },
    image_copy_capture::v1::client::{
        ext_image_copy_capture_frame_v1::{self, ExtImageCopyCaptureFrameV1, FailureReason},
        ext_image_copy_capture_manager_v1::{ExtImageCopyCaptureManagerV1, Options},
        ext_image_copy_capture_session_v1::{self, ExtImageCopyCaptureSessionV1},
    },
};

use super::screen_encoder::Muxer;

/// Pictures between the capture and the phone. More only adds delay when the network is slow.
const MAX_IN_FLIGHT: u64 = 3;
/// A still picture is sent again this often: the app gives up on a decoder silent for 6 s.
const HEARTBEAT: Duration = Duration::from_secs(1);
/// After a change the last picture is sent again until its access unit is this small: with one
/// frame of VBV a big change goes out coarse, and only later frames sharpen it.
const SETTLED_BYTES: usize = 6 * 1024;
const MAX_SETTLE: u32 = 20;
/// How long the compositor may take to describe a monitor.
const OPEN_TIMEOUT: Duration = Duration::from_secs(3);

/// An eventfd that wakes a thread sitting in `wait`.
pub struct Wake(OwnedFd);

impl Wake {
    pub fn new() -> std::io::Result<Self> {
        let fd = unsafe { libc::eventfd(0, libc::EFD_CLOEXEC | libc::EFD_NONBLOCK) };
        if fd < 0 {
            return Err(std::io::Error::last_os_error());
        }
        Ok(Self(unsafe { OwnedFd::from_raw_fd(fd) }))
    }

    pub fn wake(&self) {
        let one = 1u64;
        unsafe { libc::write(self.0.as_raw_fd(), (&raw const one).cast(), 8) };
    }

    fn clear(&self) {
        let mut count = 0u64;
        unsafe { libc::read(self.0.as_raw_fd(), (&raw mut count).cast(), 8) };
    }
}

/// What the capture thread and the socket loop tell each other.
pub struct Pace {
    /// Pictures given to the encoder.
    written: AtomicU64,
    /// Pictures that came out of it and were sent to the phone or dropped.
    done: AtomicU64,
    last_bytes: AtomicUsize,
    /// When the pictures in flight were on the screen (`Instant`s of their capture).
    times: Mutex<VecDeque<Instant>>,
    keyframe: AtomicBool,
    stop: AtomicBool,
    wake: Wake,
}

impl Pace {
    pub fn new() -> std::io::Result<Arc<Self>> {
        Ok(Arc::new(Self {
            written: AtomicU64::new(0),
            done: AtomicU64::new(0),
            last_bytes: AtomicUsize::new(usize::MAX),
            times: Mutex::default(),
            keyframe: AtomicBool::new(true),
            stop: AtomicBool::new(false),
            wake: Wake::new()?,
        }))
    }

    /// One picture left the agent; returns how old it is (since the screen showed it).
    pub fn done(&self, bytes: usize) -> Duration {
        self.last_bytes.store(bytes, Ordering::Relaxed);
        self.done.fetch_add(1, Ordering::Release);
        self.wake.wake();
        self.times.lock().unwrap().pop_front().map_or(Duration::ZERO, |at| at.elapsed())
    }

    /// The next picture is an IDR, and it goes out now even if nothing changed.
    pub fn keyframe(&self) {
        self.keyframe.store(true, Ordering::Release);
        self.wake.wake();
    }

    pub fn stop(&self) {
        self.stop.store(true, Ordering::Release);
        self.wake.wake();
    }

    /// The encoder owes a picture (or never got one): silence means something is stuck.
    pub fn waiting(&self) -> bool {
        let written = self.written.load(Ordering::Acquire);
        written == 0 || written > self.done.load(Ordering::Acquire)
    }

    fn in_flight(&self) -> u64 {
        self.written.load(Ordering::Acquire).saturating_sub(self.done.load(Ordering::Acquire))
    }
}

/// Why the capture ended.
#[derive(Debug, PartialEq)]
pub enum End {
    /// `Pace::stop`.
    Stopped,
    /// The monitor went away or changed its mode: open it again.
    Changed,
    /// The encoder closed its stdin.
    Encoder,
    Failed(String),
}

/// A shared-memory wl_buffer.
pub struct Shm {
    pub buffer: WlBuffer,
    map: *mut u8,
    len: usize,
}

// The mapping belongs to this value alone.
unsafe impl Send for Shm {}

impl Shm {
    pub fn new<S>(shm: &WlShm, qh: &QueueHandle<S>, width: u32, height: u32, format: wl_shm::Format) -> std::io::Result<Self>
    where
        S: Dispatch<WlShmPool, ()> + Dispatch<WlBuffer, ()> + 'static,
    {
        let error = std::io::Error::last_os_error;
        let len = width as usize * height as usize * 4;
        let fd = unsafe { libc::memfd_create(c"home-hub-screen".as_ptr(), libc::MFD_CLOEXEC) };
        if fd < 0 {
            return Err(error());
        }
        let fd = unsafe { OwnedFd::from_raw_fd(fd) };
        if unsafe { libc::ftruncate(fd.as_raw_fd(), len as i64) } < 0 {
            return Err(error());
        }
        let map = unsafe {
            libc::mmap(std::ptr::null_mut(), len, libc::PROT_READ, libc::MAP_SHARED | libc::MAP_POPULATE, fd.as_raw_fd(), 0)
        };
        if map == libc::MAP_FAILED {
            return Err(error());
        }
        let pool = shm.create_pool(fd.as_fd(), len as i32, qh, ());
        let buffer = pool.create_buffer(0, width as i32, height as i32, width as i32 * 4, format, qh, ());
        pool.destroy();
        Ok(Self { buffer, map: map.cast(), len })
    }

    pub fn bytes(&self) -> &[u8] {
        unsafe { std::slice::from_raw_parts(self.map, self.len) }
    }
}

impl Drop for Shm {
    fn drop(&mut self) {
        self.buffer.destroy();
        unsafe { libc::munmap(self.map.cast(), self.len) };
    }
}

/// What a capture session accepts and how its current frame is doing (shared with the cursor).
#[derive(Default)]
pub struct Session {
    pub size: (u32, u32),
    pub formats: Vec<wl_shm::Format>,
    /// `size` and `formats` are a complete set (the compositor sends a new one when they change).
    pub described: bool,
    pub stopped: bool,
    pub result: Option<Result<(), FailureReason>>,
    /// CLOCK_MONOTONIC of the frame's vblank, as the compositor tells it.
    presented: Option<Duration>,
}

impl Session {
    /// When the last frame was on the screen; now, if the compositor did not say.
    fn shown_at(&self) -> Instant {
        let mut now = libc::timespec { tv_sec: 0, tv_nsec: 0 };
        unsafe { libc::clock_gettime(libc::CLOCK_MONOTONIC, &mut now) };
        let clock = Duration::new(now.tv_sec as u64, now.tv_nsec as u32);
        let age = self.presented.and_then(|at| clock.checked_sub(at)).filter(|age| age.as_secs() < 1);
        Instant::now() - age.unwrap_or_default()
    }

    pub fn session_event(&mut self, event: ext_image_copy_capture_session_v1::Event) {
        use ext_image_copy_capture_session_v1::Event;
        if self.described && matches!(event, Event::BufferSize { .. } | Event::ShmFormat { .. }) {
            self.described = false;
            self.formats.clear();
        }
        match event {
            Event::BufferSize { width, height } => self.size = (width, height),
            Event::ShmFormat { format: WEnum::Value(format) } => self.formats.push(format),
            Event::Done => self.described = true,
            Event::Stopped => self.stopped = true,
            _ => {}
        }
    }

    pub fn frame_event(&mut self, event: ext_image_copy_capture_frame_v1::Event) {
        use ext_image_copy_capture_frame_v1::Event;
        match event {
            Event::PresentationTime { tv_sec_hi, tv_sec_lo, tv_nsec } => {
                self.presented = Some(Duration::new(u64::from(tv_sec_hi) << 32 | u64::from(tv_sec_lo), tv_nsec.min(999_999_999)));
            }
            Event::Ready => self.result = Some(Ok(())),
            Event::Failed { reason } => self.result = Some(Err(reason.into_result().unwrap_or(FailureReason::Unknown))),
            _ => {}
        }
    }
}

/// The compositor of the logged-in session.
pub fn connect(env: &[(String, String)]) -> Result<Connection, String> {
    let get = |key: &str| env.iter().find(|(k, _)| k == key).map(|(_, v)| v.as_str());
    let (Some(runtime), Some(display)) = (get("XDG_RUNTIME_DIR"), get("WAYLAND_DISPLAY")) else {
        return Err("No Wayland session".into());
    };
    let socket = UnixStream::connect(Path::new(runtime).join(display)).map_err(|e| format!("Wayland session: {e}"))?;
    Connection::from_socket(socket).map_err(|e| format!("Wayland session: {e}"))
}

/// Binds every output (their names arrive as events).
pub fn bind_outputs<S>(globals: &GlobalList, qh: &QueueHandle<S>) -> Vec<(u32, WlOutput)>
where
    S: Dispatch<WlOutput, u32> + 'static,
{
    let list = globals.contents().clone_list();
    let outputs = list.iter().filter(|g| g.interface == WlOutput::interface().name && g.version >= 4);
    outputs.map(|g| (g.name, globals.registry().bind(g.name, 4, qh, g.name))).collect()
}

/// Sleeps until the compositor or `wake` has something, or `until`; then dispatches.
pub fn wait<S: 'static>(queue: &mut EventQueue<S>, state: &mut S, wake: &Wake, until: Option<Instant>) -> Result<(), String> {
    let text = |e: &dyn std::fmt::Display| format!("Wayland: {e}");
    if queue.dispatch_pending(state).map_err(|e| text(&e))? > 0 {
        return Ok(());
    }
    queue.flush().map_err(|e| text(&e))?;
    let Some(guard) = queue.prepare_read() else { return Ok(()) };
    let timeout = until.map_or(-1, |at| {
        // Rounded up: waking a hair early would spin until the deadline.
        at.saturating_duration_since(Instant::now()).as_micros().div_ceil(1000).min(60_000) as i32
    });
    let mut fds = [guard.connection_fd().as_raw_fd(), wake.0.as_raw_fd()]
        .map(|fd| libc::pollfd { fd, events: libc::POLLIN, revents: 0 });
    let ready = unsafe { libc::poll(fds.as_mut_ptr(), 2, timeout) };
    if ready > 0 && fds[1].revents != 0 {
        wake.clear();
    }
    if ready > 0 && fds[0].revents != 0 {
        match guard.read() {
            Ok(_) => {}
            Err(wayland_client::backend::WaylandError::Io(e)) if e.kind() == std::io::ErrorKind::WouldBlock => {}
            Err(e) => return Err(text(&e)),
        }
    } else {
        drop(guard);
    }
    queue.dispatch_pending(state).map_err(|e| text(&e))?;
    Ok(())
}

/// Matroska's FourCC for the bytes of a shared-memory picture. The app has no use for alpha.
fn fourcc(format: wl_shm::Format) -> Option<&'static [u8; 4]> {
    match format {
        wl_shm::Format::Xrgb8888 | wl_shm::Format::Argb8888 => Some(b"BGRA"),
        wl_shm::Format::Xbgr8888 | wl_shm::Format::Abgr8888 => Some(b"RGBA"),
        _ => None,
    }
}

struct State {
    outputs: Vec<(u32, String)>,
    /// The registry name of the captured output.
    ours: Option<u32>,
    gone: bool,
    session: Session,
}

/// A monitor ready to be captured.
pub struct Capture {
    queue: EventQueue<State>,
    state: State,
    session: ExtImageCopyCaptureSessionV1,
    /// Three: one being written, one being captured into, and the one before, whose last bytes the
    /// encoder may still be reading from the pipe.
    buffers: [Shm; 3],
    pub width: u32,
    pub height: u32,
    format: wl_shm::Format,
    fourcc: &'static [u8; 4],
    _connection: Connection,
}

impl Capture {
    /// Blocks for up to `OPEN_TIMEOUT`. `cursor`: the compositor paints the cursor into the picture.
    pub fn open(env: &[(String, String)], output: &str, cursor: bool) -> Result<Self, String> {
        let connection = connect(env)?;
        let (globals, mut queue) = registry_queue_init::<State>(&connection).map_err(|e| format!("Wayland: {e}"))?;
        let qh = queue.handle();
        let missing = |what: &str| format!("Hyprland offers no {what}");
        let shm: WlShm = globals.bind(&qh, 1..=1, ()).map_err(|_| missing("shared memory"))?;
        let sources: ExtOutputImageCaptureSourceManagerV1 =
            globals.bind(&qh, 1..=1, ()).map_err(|_| missing("screen capture (image-capture-source)"))?;
        let manager: ExtImageCopyCaptureManagerV1 =
            globals.bind(&qh, 1..=1, ()).map_err(|_| missing("screen capture (image-copy-capture)"))?;
        let outputs = bind_outputs(&globals, &qh);
        let mut state = State { outputs: Vec::new(), ours: None, gone: false, session: Session::default() };
        queue.roundtrip(&mut state).map_err(|e| format!("Wayland: {e}"))?;
        let ours = state.outputs.iter().find(|(_, name)| name == output).map(|(id, _)| *id);
        let ours = ours.ok_or_else(|| format!("Monitor {output} is not connected"))?;
        state.ours = Some(ours);
        let output = &outputs.iter().find(|(id, _)| *id == ours).expect("bound above").1;
        let source = sources.create_source(output, &qh, ());
        let options = if cursor { Options::PaintCursors } else { Options::empty() };
        let session = manager.create_session(&source, options, &qh, ());
        source.destroy();
        let wake = Wake::new().map_err(|e| e.to_string())?;
        let deadline = Instant::now() + OPEN_TIMEOUT;
        while !state.session.described && !state.session.stopped {
            if Instant::now() >= deadline {
                return Err("Hyprland did not describe the monitor".into());
            }
            wait(&mut queue, &mut state, &wake, Some(deadline))?;
        }
        let (width, height) = state.session.size;
        if state.session.stopped || width == 0 || height == 0 {
            return Err("Hyprland refused to capture the monitor".into());
        }
        let format = state.session.formats.iter().find_map(|f| Some((*f, fourcc(*f)?)));
        let (format, fourcc) = format.ok_or_else(|| format!("Unknown screen formats {:?}", state.session.formats))?;
        let buffer = || Shm::new(&shm, &qh, width, height, format).map_err(|e| format!("Shared memory: {e}"));
        Ok(Self { buffers: [buffer()?, buffer()?, buffer()?], queue, state, session, width, height, format, fourcc, _connection: connection })
    }

    /// Feeds `encoder` until something ends it. `refresh` = the monitor's, in Hz. `live` = H.264:
    /// repeat a still picture (settle, heartbeat); a JPEG needs neither.
    pub fn run(mut self, encoder: File, pace: &Pace, fps: u32, refresh: f64, live: bool) -> End {
        let qh = self.queue.handle();
        let interval = Duration::from_secs_f64(1.0 / f64::from(fps));
        // A frame is ready right after a refresh. Asking half a refresh early makes it the refresh
        // that keeps the rate; asking exactly on time would often miss it by a hair.
        let ahead = Duration::from_secs_f64(0.5 / refresh.clamp(24.0, 500.0)).min(interval / 2);
        let mut muxer = Muxer::new(encoder, self.width, self.height, self.fourcc, fps);
        let mut asked: Option<(ExtImageCopyCaptureFrameV1, usize)> = None;
        let mut shown: Option<usize> = None;
        let mut next = 0;
        let mut due = Instant::now();
        let mut last_write = Instant::now();
        let mut repeats = 0;
        let mut failures = 0;
        loop {
            if pace.stop.load(Ordering::Acquire) {
                return End::Stopped;
            }
            let session = &self.state.session;
            let same = session.size == (self.width, self.height) && session.formats.contains(&self.format);
            if self.state.gone || session.stopped || session.described && !same {
                return End::Changed;
            }
            let mut write = None;
            match self.state.session.result.take() {
                Some(Ok(())) => {
                    let (frame, index) = asked.take().expect("a result needs a request");
                    frame.destroy();
                    due = Instant::now() + interval - ahead;
                    (shown, next, repeats, failures) = (Some(index), (index + 1) % self.buffers.len(), 0, 0);
                    write = Some(index);
                }
                Some(Err(reason)) => {
                    if let Some((frame, _)) = asked.take() {
                        frame.destroy();
                    }
                    failures += 1;
                    if reason != FailureReason::Unknown {
                        return End::Changed;
                    }
                    if failures > 10 {
                        return End::Failed("Hyprland keeps failing to copy the screen".into());
                    }
                    due = Instant::now() + Duration::from_millis(50);
                }
                None => {}
            }
            let now = Instant::now();
            let room = pace.in_flight() < MAX_IN_FLIGHT;
            // Ask for the next picture before writing this one: the two overlap.
            if asked.is_none() && room && now >= due {
                let frame = self.session.create_frame(&qh, ());
                frame.attach_buffer(&self.buffers[next].buffer);
                frame.damage_buffer(0, 0, self.width as i32, self.height as i32);
                frame.capture();
                if let Err(e) = self.queue.flush() {
                    return End::Failed(format!("Wayland: {e}"));
                }
                asked = Some((frame, next));
            }
            let mut until = (asked.is_none() && room).then_some(due);
            if write.is_none() && room && let Some(index) = shown {
                let coarse = live && repeats < MAX_SETTLE && pace.last_bytes.load(Ordering::Relaxed) > SETTLED_BYTES;
                // Later than a new picture would come, so a moving screen gets no repeats.
                let again = last_write + if coarse { interval * 3 / 2 } else { HEARTBEAT };
                if pace.keyframe.load(Ordering::Acquire) || (live && now >= again) {
                    repeats += 1;
                    write = Some(index);
                } else if live {
                    until = Some(until.map_or(again, |at| at.min(again)));
                }
            }
            if let Some(index) = write {
                last_write = Instant::now();
                pace.times.lock().unwrap().push_back(if repeats == 0 { self.state.session.shown_at() } else { last_write });
                pace.written.fetch_add(1, Ordering::AcqRel);
                if muxer.write(self.buffers[index].bytes(), pace.keyframe.swap(false, Ordering::AcqRel)).is_err() {
                    return End::Encoder;
                }
                continue;
            }
            if let Err(e) = wait(&mut self.queue, &mut self.state, &pace.wake, until) {
                return End::Failed(e);
            }
        }
    }
}

impl Dispatch<WlRegistry, GlobalListContents> for State {
    fn event(state: &mut Self, _: &WlRegistry, event: wl_registry::Event, _: &GlobalListContents, _: &Connection, _: &QueueHandle<Self>) {
        if let wl_registry::Event::GlobalRemove { name } = event {
            state.gone |= state.ours == Some(name);
        }
    }
}

impl Dispatch<WlOutput, u32> for State {
    fn event(state: &mut Self, _: &WlOutput, event: wl_output::Event, id: &u32, _: &Connection, _: &QueueHandle<Self>) {
        if let wl_output::Event::Name { name } = event {
            state.outputs.push((*id, name));
        }
    }
}

impl Dispatch<ExtImageCopyCaptureSessionV1, ()> for State {
    fn event(state: &mut Self, _: &ExtImageCopyCaptureSessionV1, event: ext_image_copy_capture_session_v1::Event, _: &(), _: &Connection, _: &QueueHandle<Self>) {
        state.session.session_event(event);
    }
}

impl Dispatch<ExtImageCopyCaptureFrameV1, ()> for State {
    fn event(state: &mut Self, _: &ExtImageCopyCaptureFrameV1, event: ext_image_copy_capture_frame_v1::Event, _: &(), _: &Connection, _: &QueueHandle<Self>) {
        state.session.frame_event(event);
    }
}

delegate_noop!(State: ignore WlShm);
delegate_noop!(State: ignore WlBuffer);
delegate_noop!(State: WlShmPool);
delegate_noop!(State: ExtImageCaptureSourceV1);
delegate_noop!(State: ExtOutputImageCaptureSourceManagerV1);
delegate_noop!(State: ExtImageCopyCaptureManagerV1);

/// `head` is copied into the pipe; the pages of `pixels` go in by reference (500 MB/s at 60 fps).
/// An error = the encoder's end of the pipe is gone.
pub fn send_picture(pipe: &mut File, head: &[u8], mut pixels: &[u8]) -> std::io::Result<()> {
    pipe.write_all(head)?;
    while !pixels.is_empty() {
        let part = libc::iovec { iov_base: pixels.as_ptr().cast_mut().cast(), iov_len: pixels.len() };
        let sent = unsafe { libc::vmsplice(pipe.as_raw_fd(), &part, 1, 0) };
        if sent < 0 {
            let error = std::io::Error::last_os_error();
            if error.kind() == std::io::ErrorKind::Interrupted {
                continue;
            }
            return Err(error);
        }
        pixels = &pixels[sent as usize..];
    }
    Ok(())
}
