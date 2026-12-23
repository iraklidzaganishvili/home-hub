use std::{
    fs::OpenOptions,
    io::Write,
    path::PathBuf,
    sync::{Arc, OnceLock},
    time::{Duration, SystemTime, UNIX_EPOCH},
};

use axum::{
    Json, Router,
    extract::{
        FromRef, Query, Request, State, WebSocketUpgrade,
        ws::{Message, WebSocket},
    },
    http::StatusCode,
    middleware::{self, Next},
    response::{IntoResponse, Response},
    routing::{get, post},
    serve::ListenerExt,
};
use futures_util::SinkExt;
use serde_json::{Value, json};
use tokio::{
    net::TcpListener,
    sync::{Semaphore, mpsc, watch},
    time::{Instant, sleep, sleep_until, timeout},
};

use crate::{
    browse,
    cbox::{self, pty::PtyHost, routes::CboxSettings, sessions::Manager},
    desktop::{self, InputSession},
    display, files, power, sysinfo as machine,
    protocol::{RemoteInput, StreamParams, authorized},
    term, video,
};

// Placeholder: this PC's Tailscale address. The agent never listens on 0.0.0.0.
const BIND: &str = "100.64.0.20:8791";
const TEST_BIND: &str = "100.64.0.20:8792";
static LOG: OnceLock<PathBuf> = OnceLock::new();

struct App {
    token: String,
    host: String,
    files: files::Root,
    browse: browse::Browser,
    stream_slot: Arc<Semaphore>,
    input_slot: Arc<Semaphore>,
    encoder: PathBuf,
    test_mode: bool,
    power_dry_run: bool,
    /// The Claude box PC-window pipe listener is up (live; reported by /api/health).
    viewer_available: Arc<std::sync::atomic::AtomicBool>,
    /// `/api/health` `features` (1.9.2, additive).
    features: Vec<&'static str>,
}

impl FromRef<Arc<App>> for browse::Browser {
    fn from_ref(app: &Arc<App>) -> Self {
        app.browse.clone()
    }
}

impl FromRef<Arc<App>> for files::Root {
    fn from_ref(app: &Arc<App>) -> Self {
        app.files.clone()
    }
}

pub fn log(message: &str) {
    if let Some(path) = LOG.get()
        && let Ok(mut file) = OpenOptions::new().create(true).append(true).open(path)
    {
        let timestamp = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .unwrap_or_default()
            .as_secs();
        let line = format!("[{timestamp}] {message}\n");
        let _ = file.write_all(line.as_bytes());
    }
}

pub fn run() {
    let Some(local) = std::env::var_os("LOCALAPPDATA") else {
        return;
    };
    let runtime = PathBuf::from(local).join("home-hub");
    let test_mode = std::env::args().any(|arg| arg == "--test");
    if test_mode {
        // The Claude box PC window (`pc-agent.exe view`) inherits this and dials the test pipe.
        // SAFETY: still single-threaded here; nothing has started a thread or read the environment concurrently.
        unsafe { std::env::set_var("HOME_HUB_VIEW_PIPE", cbox::viewer::PIPE_NAME_TEST) };
    }
    let power_dry_run = test_mode || std::env::args().any(|arg| arg == "--dry-run");
    if std::fs::create_dir_all(&runtime).is_err() {
        return;
    }
    let _ = LOG.set(runtime.join(if test_mode {
        "agent-test.log"
    } else {
        "agent.log"
    }));
    log("Starting pc-agent");
    desktop::init();
    let _display_notifications = display::Notifications::register();
    let result = tokio::runtime::Builder::new_multi_thread()
        .enable_all()
        .build()
        .map_err(Into::into)
        .and_then(|tokio| tokio.block_on(serve(runtime, test_mode, power_dry_run)));
    if let Err(err) = result {
        log(&format!("Agent stopped: {err}"));
        std::process::exit(1);
    }
}

async fn serve(
    runtime: PathBuf,
    test_mode: bool,
    power_dry_run: bool,
) -> Result<(), Box<dyn std::error::Error>> {
    let token = tokio::fs::read_to_string(runtime.join(".token")).await?;
    let token = token.trim();
    if token.is_empty() {
        return Err("Token file is empty".into());
    }
    let home = PathBuf::from(std::env::var_os("USERPROFILE").ok_or("USERPROFILE is required")?);
    let files = home.join("PhoneDrop");
    if !test_mode {
        tokio::fs::create_dir_all(&files).await?;
    }
    let browse = browse::Browser::new(files.clone(), runtime.clone());
    let encoder = if test_mode {
        runtime.join("control-v2-test")
    } else {
        runtime.clone()
    }
    .join("ffmpeg.exe");
    // Claude box + consoles (their routes are merged below, behind the auth layer).
    let claude = Cbox::start(&runtime, &home, test_mode);
    let app = Arc::new(App {
        token: token.to_owned(),
        host: std::env::var("COMPUTERNAME").unwrap_or_else(|_| "pc".into()),
        browse,
        files: files::Root(Arc::new(files), None),
        stream_slot: Arc::new(Semaphore::new(1)),
        input_slot: Arc::new(Semaphore::new(1)),
        encoder,
        test_mode,
        power_dry_run,
        viewer_available: claude.manager.viewer_available.clone(),
        features: crate::agentinfo::comp_features(claude.enabled, claude.computer.is_some(), claude.term_enabled, test_mode),
    });
    let router = Router::new()
        .route("/api/health", get(health))
        .route("/api/sysinfo", get(sysinfo))
        .route("/api/control/stream", get(stream))
        .route("/api/control/video", get(h264))
        .route("/api/control/input", get(input))
        .route("/api/control/power", post(power_action))
        // Read-only browsing; safe in test mode too.
        .route("/api/browse/roots", get(browse::roots))
        .route("/api/browse/list", get(browse::list))
        .route("/api/browse/search", get(browse::search))
        .route("/api/browse/file", get(browse::download))
        .route("/api/browse/thumb", get(browse::thumbnail));
    let router = if test_mode {
        router
    } else {
        router
            .route("/api/files", get(files::list).post(files::upload))
            .route("/api/files/{name}", get(files::download))
    };
    // Claude box + consoles. Merged before the auth layer: every route needs the bearer token.
    let router = router
        .merge(term::router(claude.broker.clone(), claude.term_enabled))
        .merge(cbox::routes::router_with(claude.manager.clone(), claude.computer.clone(), claude.enabled));
    let router = router
        .layer(middleware::from_fn_with_state(app.clone(), auth))
        .with_state(app);

    // A test instance may move to another port on the same tailnet address.
    let test_bind = std::env::var("HOME_HUB_TEST_PORT")
        .ok()
        .and_then(|port| port.trim().parse::<u16>().ok())
        .filter(|port| *port > 1024)
        .map(|port| format!("{}:{port}", TEST_BIND.rsplit_once(':').map_or(TEST_BIND, |(ip, _)| ip)));
    let bind = match (&test_bind, test_mode) {
        (Some(bind), true) => bind.as_str(),
        (_, true) => TEST_BIND,
        _ => BIND,
    };
    let listener = match TcpListener::bind(bind).await {
        Ok(listener) => listener,
        Err(err) if err.kind() == std::io::ErrorKind::AddrNotAvailable => {
            log("Waiting for the Tailscale address");
            loop {
                sleep(Duration::from_secs(5)).await;
                match TcpListener::bind(bind).await {
                    Ok(listener) => break listener,
                    Err(err) if err.kind() == std::io::ErrorKind::AddrNotAvailable => (),
                    Err(err) => return Err(err.into()),
                }
            }
        }
        Err(err) => return Err(err.into()),
    };
    log(&format!("Listening on {bind}"));
    axum::serve(
        listener.tap_io(|socket| {
            if let Err(error) = socket.set_nodelay(true) {
                log(&format!("TCP_NODELAY: {error}"));
            }
        }),
        router,
    )
    .await?;
    Ok(())
}

/// The Claude box runtime: ConPTY host, console broker, session manager, PC-window pipe.
/// Dropping it (serve returned or failed) closes every Claude session and console.
struct Cbox {
    host: Arc<PtyHost>,
    broker: Arc<term::Broker>,
    manager: Arc<Manager>,
    /// Computer sessions: the user's own Claude chats in their WezTerm (read side; runs only while an app
    /// client is active). None while the box is off.
    computer: Option<Arc<cbox::computer::ComputerManager>>,
    enabled: bool,
    term_enabled: bool,
}

impl Cbox {
    fn start(runtime: &std::path::Path, home: &std::path::Path, test_mode: bool) -> Self {
        let logger: term::Logger = Arc::new(|line: &str| log(line));
        let settings = CboxSettings::load(&runtime.join("cbox.json")).unwrap_or_else(|err| {
            log(&format!("cbox.json is invalid, Claude box and consoles are off: {err}"));
            CboxSettings {
                enabled: Some(false),
                term: term::TermSettings { enabled: false, ..Default::default() },
                ..Default::default()
            }
        });
        let mut term_enabled = settings.term.enabled;
        let targets = term::comp_targets(&settings.term).unwrap_or_else(|err| {
            log(&format!("Consoles are off: {err}"));
            term_enabled = false;
            Vec::new()
        });
        let host = PtyHost::new();
        let broker = term::Broker::new(host.clone(), targets, home.to_path_buf(), logger.clone());
        let local = runtime.parent().unwrap_or(runtime);
        let exe = std::env::current_exe().unwrap_or_else(|_| runtime.join("pc-agent.exe"));
        for warning in settings.warnings() {
            log(&warning);
        }
        let mut conf = settings.conf(local, home, exe.clone());
        if test_mode {
            conf.root = runtime.join("cbox-test");
        }
        // Where chats run (WP-C): panes in the user's WezTerm mux (Windows default) or the in-process ConPTY.
        let hosting = settings.hosting();
        // Show on PC goes through the hook his .wezterm.lua loads (the live agent keeps it current; the
        // test agent leaves it alone): ConPTY hosting opens a viewer tab with it, mux hosting has it
        // switch his window to the chat's workspace.
        if cfg!(windows) && !test_mode {
            match cbox::viewer::install_hook(runtime) {
                Ok(true) => log("WezTerm hook written"),
                Ok(false) => {}
                Err(err) => log(&format!("WezTerm hook not written: {err}")),
            }
        }
        let requests = runtime.join(cbox::viewer::REQUEST_DIR);
        let gui_requests = requests.clone();
        // The opener waits for the broker (the manager's tickets: outcomes, attached PC viewers): set once the
        // manager exists.
        let shown: Arc<OnceLock<std::sync::Weak<Manager>>> = Arc::default();
        let shown_manager = shown.clone();
        let window: cbox::sessions::WindowOpener = Arc::new(move |id: &str, ticket: &str| {
            let manager = shown_manager.get().and_then(std::sync::Weak::upgrade).ok_or("pc-agent is stopping")?;
            let viewers = cbox::viewer::BrokerViewers { tickets: &manager.tickets, session: id, ticket };
            cbox::viewer::open_window(&requests, id, ticket, &viewers)
        });
        let manager = Manager::new(conf, host.clone(), window, logger.clone());
        let _ = shown.set(Arc::downgrade(&manager));
        let resolver = Arc::downgrade(&manager);
        broker.set_resolver(Arc::new(move |id: &str| resolver.upgrade()?.term_target(id)));
        let enabled = settings.enabled();
        // Mux hosting: the mux only ever reached with `--no-auto-start`, started only through its
        // scheduled task. Spec/report/record files live in the box root (test agent: cbox-test\mux, its
        // own workspace).
        let mux = (hosting == cbox::routes::Hosting::Mux).then(|| {
            let mut mux = cbox::mux::Mux::new(
                Arc::new(cbox::wezpane::RealCli::default()),
                home.to_path_buf(),
                Arc::new(cbox::pidfile::SystemProcs),
                Arc::new(cbox::mux::Schtasks),
                manager.conf.root.join("mux"),
                exe.clone(),
                logger.clone(),
            );
            if test_mode {
                if let Some(m) = Arc::get_mut(&mut mux) {
                    m.workspace = format!("{}-test", cbox::mux::WORKSPACE);
                }
            }
            // the user's own chats are resumed from their hook records after a mux restart (test agent: never).
            if !test_mode && let Some(dir) = cbox::registry::default_dir() {
                mux.set_records(Arc::new(cbox::registry::HookRegistry::new(dir)));
            }
            // Show on PC has the hook in the user's GUI switch his window to a chat's workspace.
            mux.set_gui_requests(gui_requests);
            manager.set_mux(mux.clone());
            log("Claude box chats run in the WezTerm mux");
            mux
        });
        if enabled {
            manager.start();
            if let Err(err) = manager.spawn_monitor() {
                log(&format!("Claude box monitor did not start: {err}"));
            }
        }
        if let (true, Some(mux)) = (enabled, mux.clone()) {
            // Show on PC is offered while a WezTerm window is attached to the mux.
            let weak = Arc::downgrade(&manager);
            let spawned = std::thread::Builder::new().name("cbox-mux-viewer".into()).spawn(move || {
                while let Some(manager) = weak.upgrade() {
                    manager.viewer_available.store(mux.viewer_available(), std::sync::atomic::Ordering::SeqCst);
                    drop(manager);
                    std::thread::sleep(std::time::Duration::from_secs(5));
                }
            });
            if let Err(err) = spawned {
                log(&format!("Claude box mux viewer check did not start: {err}"));
            }
        } else if enabled {
            let lookup_manager = Arc::downgrade(&manager);
            let lookup_host = host.clone();
            let lookup: cbox::viewer::Lookup = Arc::new(move |id: &str| {
                let name = lookup_manager.upgrade()?.term_target(id)?;
                lookup_host.get(&name)
            });
            let pipe = if test_mode { cbox::viewer::PIPE_NAME_TEST } else { cbox::viewer::PIPE_NAME };
            if let Err(err) = cbox::viewer::spawn_server(
                pipe,
                manager.tickets.clone(),
                lookup,
                logger.clone(),
                manager.viewer_available.clone(),
            ) {
                log(&format!("Claude box PC-window pipe did not start: {err}"));
            }
        }
        // Computer sessions (Windows: the real process table + `wezterm cli --no-auto-start`; off
        // Windows the process table is empty, so nothing is ever found or run).
        let computer = enabled.then(|| {
            let own_host = host.clone();
            let own_pids: cbox::computer::OwnPids = Arc::new(move || {
                own_host.sessions().keys().filter_map(|name| own_host.get(name)?.pid()).collect()
            });
            let computer = cbox::computer::ComputerManager::new(
                home.to_path_buf(),
                Arc::new(cbox::pidfile::SystemProcs),
                Arc::new(cbox::wezpane::RealCli::default()),
                own_pids,
                manager.bus.clone(),
            );
            // Ids of PC-chat messages that may have been typed survive a restart (a retry is refused).
            // Present but unreadable or malformed: PC sends are refused until it is fixed (loud).
            if let Err(warning) = computer.set_store(manager.conf.root.join("computer-sent.json")) {
                log(&format!("WARNING: {warning}"));
                eprintln!("WARNING: {warning}");
            }
            computer.set_logger(logger.clone());
            if let Err(err) = computer.spawn_loop() {
                log(&format!("Computer sessions loop did not start: {err}"));
            }
            computer
        });
        // Live state from Claude's hook event logs (cbox.json `live`, default on): read only; the
        // hooks (`install-hook`) write them. Off = the pid-file / screen derivation alone.
        if enabled && settings.live() {
            if let Some(dir) = cbox::live::events_dir() {
                manager.set_live(dir.clone());
                if let Some(computer) = &computer {
                    computer.set_live(dir.clone());
                }
                log(&format!("Claude box live state reads hook event logs in {}", dir.display()));
            }
        }
        // Delivery through Claude's inbox (cbox.json `delivery`, default inbox): phone and PC chats with
        // a live SessionStart hook record get messages posted, never typed; no record = typed as before.
        if enabled && settings.delivery() == cbox::routes::Delivery::Inbox {
            if let Some(dir) = cbox::registry::default_dir() {
                let link = cbox::inbox::InboxLink::system(Arc::new(cbox::registry::HookRegistry::new(dir)));
                manager.set_inbox(link.clone());
                if let Some(computer) = &computer {
                    computer.set_inbox(link);
                }
                log("Claude box messages go through Claude's inbox where a chat has a hook record");
            }
        }
        if term_enabled {
            broker.spawn_reaper();
        }
        Self { host, broker, manager, computer, enabled, term_enabled }
    }
}

impl Drop for Cbox {
    fn drop(&mut self) {
        self.manager.shutdown();
        // Mux chats outlive pc-agent (the next start re-adopts them): only what dies with us anyway.
        if self.manager.mux().is_some() {
            self.host.kill_all_local();
        } else {
            self.host.kill_all();
        }
    }
}

async fn auth(State(app): State<Arc<App>>, request: Request, next: Next) -> Response {
    if authorized(request.headers(), request.uri(), &app.token) {
        next.run(request).await
    } else {
        files::error(StatusCode::UNAUTHORIZED, "unauthorized").into_response()
    }
}

async fn health(State(app): State<Arc<App>>) -> Json<Value> {
    let size = desktop::primary_size();
    let viewer_available = app.viewer_available.load(std::sync::atomic::Ordering::SeqCst);
    Json(json!({"ok": true, "host": app.host, "w": size.w, "h": size.h, "viewer_available": viewer_available,
                "machine": crate::agentinfo::PC, "features": app.features}))
}

/// Read-only machine stats for the app's Machines tab.
async fn sysinfo(State(app): State<Arc<App>>) -> Json<Value> {
    let services = machine::Services {
        agent_since: 0,
        viewing: app.stream_slot.available_permits() == 0,
        controlling: app.input_slot.available_permits() == 0,
    };
    let ip = BIND.rsplit_once(':').map_or(BIND, |(ip, _)| ip);
    Json(machine::collect(&app.host, services, ip).await)
}

async fn power_action(
    State(app): State<Arc<App>>,
    Json(request): Json<power::Request>,
) -> Result<Json<Value>, files::Error> {
    let dry_run = app.power_dry_run || request.dry_run;
    let result =
        tokio::task::spawn_blocking(move || power::dispatch(request, dry_run, power::execute))
            .await
            .map_err(|_| {
                files::error(
                    StatusCode::INTERNAL_SERVER_ERROR,
                    "power request interrupted",
                )
            })?
            .map_err(|error| {
                log(&format!("Power request rejected: {error}"));
                files::error(
                    StatusCode::BAD_GATEWAY,
                    "Windows rejected the power request",
                )
            })?;
    Ok(Json(
        json!({"ok": true, "dry_run": dry_run, "operation": result}),
    ))
}

async fn h264(
    State(app): State<Arc<App>>,
    Query(params): Query<video::Params>,
    upgrade: WebSocketUpgrade,
) -> Result<Response, files::Error> {
    let settings = params
        .settings()
        .ok_or_else(|| files::error(StatusCode::BAD_REQUEST, "invalid video parameters"))?;
    if !app.encoder.is_file() {
        return Err(files::error(
            StatusCode::SERVICE_UNAVAILABLE,
            "H.264 encoder unavailable",
        ));
    }
    let guard = app
        .stream_slot
        .clone()
        .try_acquire_owned()
        .map_err(|_| files::error(StatusCode::CONFLICT, "a stream is already connected"))?;
    let encoder = app.encoder.clone();
    Ok(upgrade
        .max_message_size(128)
        .max_frame_size(128)
        .on_upgrade(move |socket| async move {
            let _guard = guard;
            video::stream(socket, encoder, settings).await;
        }))
}

async fn stream(
    State(app): State<Arc<App>>,
    Query(params): Query<StreamParams>,
    upgrade: WebSocketUpgrade,
) -> Result<Response, files::Error> {
    let (fps, quality, width) = (
        params.fps.unwrap_or(15),
        params.q.unwrap_or(65),
        params.w.unwrap_or(1280),
    );
    if !(1..=30).contains(&fps) || !(10..=90).contains(&quality) || width == 0 {
        return Err(files::error(
            StatusCode::BAD_REQUEST,
            "invalid stream parameters",
        ));
    }
    let guard = app
        .stream_slot
        .clone()
        .try_acquire_owned()
        .map_err(|_| files::error(StatusCode::CONFLICT, "a stream is already connected"))?;
    Ok(upgrade.max_message_size(4096).max_frame_size(4096).on_upgrade(move |mut socket| async move {
        let mut status = StreamStatus::start();
        let mut size = None;
        let initial = desktop::primary_size();
        if initial.w > 0 && initial.h > 0 {
            if !stream_text(&mut socket, json!(initial)).await {
                return;
            }
            size = Some(initial);
        }
        let (frames, mut pending) = mpsc::channel(1);
        let (outage, capture_outage) = watch::channel(None);
        let worker = tokio::task::spawn_blocking(move || desktop::capture_frames(width, fps, quality, frames, outage));
        let frame_interval = Duration::from_secs_f64(1.0 / f64::from(fps));
        let started = Instant::now();
        let mut send_after = started;
        let mut last_frame = None;
        let mut poll = tokio::time::interval(Duration::from_millis(250));
        poll.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Skip);
        loop {
            tokio::select! {
                incoming = socket.recv() => match incoming {
                    Some(Ok(Message::Pong(_))) => status.pong(),
                    Some(Ok(Message::Close(_))) => {
                        let _ = timeout(Duration::from_secs(1), socket.flush()).await;
                        break;
                    }
                    Some(Err(_)) | None => break,
                    _ => {}
                },
                frame = async {
                    sleep_until(send_after).await;
                    pending.recv().await
                } => {
                    let Some((source, frame)) = frame else { break };
                    if size != Some(source) {
                        if !stream_text(&mut socket, json!(source)).await {
                            break;
                        }
                        size = Some(source);
                    }
                    if !matches!(
                        timeout(Duration::from_secs(3), socket.send(Message::Binary(frame))).await,
                        Ok(Ok(())),
                    ) {
                        break;
                    }
                    let now = Instant::now();
                    send_after = now + frame_interval;
                    last_frame = Some(now);
                    status.frame();
                }
                _ = poll.tick() => {
                    if !status.keepalive(&mut socket).await {
                        break;
                    }
                    let outage = *capture_outage.borrow();
                    let since = if let Some(since) = outage {
                        Some(last_frame.map_or(started, |_| Instant::from_std(since)))
                    } else if last_frame.is_none() {
                        Some(started)
                    } else {
                        None // An idle, unchanged desktop need not send another JPEG.
                    };
                    if let Some(since) = since
                        && !status.report(&mut socket, since).await
                    {
                        break;
                    }
                }
            }
        }
        drop(status);
        drop(pending);
        let _ = worker.await;
        drop(guard);
    }))
}

pub const STREAM_SEND_TIMEOUT: Duration = Duration::from_millis(250);

pub async fn stream_text(socket: &mut WebSocket, data: Value) -> bool {
    matches!(
        timeout(
            STREAM_SEND_TIMEOUT,
            socket.send(Message::Text(data.to_string().into()))
        )
        .await,
        Ok(Ok(()))
    )
}

pub struct StreamStatus {
    wake: display::Wake,
    last: Option<&'static str>,
    nudged: bool,
    next_ping: Instant,
    awaiting_pong: bool,
}

impl StreamStatus {
    pub fn start() -> Self {
        Self {
            wake: display::Wake::start(),
            last: None,
            nudged: false,
            next_ping: Instant::now() + Duration::from_secs(15),
            awaiting_pong: false,
        }
    }

    pub fn frame(&mut self) {
        self.last = None;
        self.nudged = false;
    }

    pub fn pong(&mut self) {
        self.awaiting_pong = false;
    }

    pub async fn keepalive(&mut self, socket: &mut WebSocket) -> bool {
        if Instant::now() < self.next_ping {
            return true;
        }
        if self.awaiting_pong {
            return false;
        }
        self.awaiting_pong = true;
        self.next_ping = Instant::now() + Duration::from_secs(15);
        matches!(
            timeout(
                STREAM_SEND_TIMEOUT,
                socket.send(Message::Ping(Default::default()))
            )
            .await,
            Ok(Ok(()))
        )
    }

    pub async fn report(&mut self, socket: &mut WebSocket, since: Instant) -> bool {
        if since.elapsed() < Duration::from_millis(1500) {
            return true;
        }
        let (state, message) = if display::is_locked() {
            self.nudged = false;
            ("locked", "PC is locked")
        } else if display::is_off() {
            ("waking", "PC display is asleep — waking…")
        } else {
            ("retrying", "PC screen unavailable — retrying…")
        };
        if state != "locked" && !self.nudged {
            self.wake.nudge();
            self.nudged = true;
        }
        if self.last == Some(state) {
            return true;
        }
        self.last = Some(state);
        stream_text(socket, json!({"status": state, "message": message})).await
    }
}

async fn input(
    State(app): State<Arc<App>>,
    upgrade: WebSocketUpgrade,
) -> Result<Response, files::Error> {
    let guard = app
        .input_slot
        .clone()
        .try_acquire_owned()
        .map_err(|_| files::error(StatusCode::CONFLICT, "input is already connected"))?;
    Ok(upgrade
        .max_message_size(8192)
        .max_frame_size(8192)
        .on_upgrade(move |mut socket: WebSocket| async move {
            let _guard = guard;
            let mut session = InputSession::default();
            while let Some(Ok(message)) = socket.recv().await {
                match message {
                    Message::Text(text) => match serde_json::from_str::<RemoteInput>(&text) {
                        Ok(RemoteInput::Ping { id }) => {
                            if !matches!(
                                timeout(
                                    Duration::from_millis(250),
                                    socket.send(Message::Text(
                                        json!({"t": "pong", "id": id}).to_string().into()
                                    ))
                                )
                                .await,
                                Ok(Ok(()))
                            ) {
                                break;
                            }
                        }
                        Ok(input) if !app.test_mode => {
                            if let Err(error) = session.apply(input) {
                                log(&format!("Input rejected: {error}"));
                            }
                        }
                        _ => {}
                    },
                    Message::Close(_) => {
                        let _ = timeout(Duration::from_secs(1), socket.flush()).await;
                        break;
                    }
                    _ => (),
                }
            }
        }))
}
