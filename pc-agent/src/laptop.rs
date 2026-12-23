//! Laptop agent: pc-agent on Linux in cbox-only mode (Home Hub 1.9.2, "Run on: laptop").
//!
//! `pc-agent serve --cbox-only` serves only what a phone Claude box chat needs, with the same
//! routes and JSON as pc: `/api/cbox/*` (phone chats only, never computer sessions),
//! `/api/files` (the attachments folder the composer uploads to) and `/api/health` (plus the
//! additive `machine` / `features` fields). Screen, input, video, power, lock, desktop, browse,
//! consoles and the PC window do not exist here: their routes answer 404. Every route needs the
//! bearer token. It never binds an unspecified address (0.0.0.0 / ::).
//!
//! Claude runs as a normal session of the machine's own CLI and login: Claude's default config
//! dir (`~/.claude`, so `CLAUDE_CONFIG_DIR` is left unset), the same flags as pc's phone chats
//! (`--session-id`/`--resume`, `--settings` with our hooks only, model/effort, the tiny note).
//!
//! Layout (`--dir`, default `~/home-hub/laptop-agent`): `.token`, `cbox.json` (optional, the same
//! keys as pc's), `agent.log`, `cbox/` (registry + per-chat hooks), `PhoneDrop/` (attachments).
//! New chats start in `~/sessions` unless cbox.json `cwds` says otherwise.
//!
//! `pc-agent serve --linux-pc --bind <tailnet IP:PORT>` (pc-arch, the Linux design notes §2):
//! the same routes plus the user's own Claude chats in his terminal (a [`ComputerManager`] over the
//! Linux process table, tmux and Claude's message socket). `--bind` is required (no default),
//! `--dir` defaults to `~/home-hub/linux-agent`, the machine to `pc-arch`, health `features` to
//! [`FEATURES_PC`]. Phone chats are exactly as on the laptop (in-process PTYs, typed). The PC's files,
//! stats and consoles ([`PcParts`]) are the Windows agent's routes with Linux behind them, and so is remote
//! control of the desktop (`linux/`).
//!
//! `pc-agent serve --updates-only` (a laptop, host `arch`): only `/api/health` and `/api/updates`
//! (`linux/updates.rs`), behind the same token. No Claude, chats, hooks or PhoneDrop, and no `claude` needed.

use std::{
    fs::OpenOptions,
    io::Write,
    net::SocketAddr,
    os::fd::{AsRawFd, RawFd},
    path::{Path, PathBuf},
    sync::{Arc, OnceLock},
    time::{Duration, SystemTime, UNIX_EPOCH},
};

use axum::{
    Json, Router,
    extract::{ConnectInfo, FromRef, Request, State, connect_info::Connected},
    http::StatusCode,
    middleware::{self, Next},
    response::{IntoResponse, Response},
    routing::get,
    serve::IncomingStream,
};
use serde_json::{Value, json};

use crate::{
    cbox::{
        self,
        computer::{ComputerManager, OwnPids},
        pty::PtyHost,
        routes::CboxSettings,
        sessions::{CboxConf, Manager, WindowOpener},
    },
    files, linux,
    protocol::authorized,
    term::Logger,
};

// Placeholder: the laptop's Tailscale address (override with --bind).
pub const DEFAULT_BIND: &str = "100.64.0.10:8793";
pub const DEFAULT_MACHINE: &str = "laptop";
/// `/api/health` `features` of a laptop agent.
pub const FEATURES: [&str; 1] = ["cbox"];
/// `/api/health` `features` of `--updates-only` (a laptop).
pub const FEATURES_UPDATES: [&str; 1] = ["updates"];
/// `/api/health` `features` of `--linux-pc` (pc-arch).
// "to_windows" (the app's Switch to Windows) is left out until the switch is proven: hibernating powers the PC off, so it
// needs a hand on the power button, and on 2026-12-15 Arch did not resume. The route stays.
pub const FEATURES_PC: [&str; 10] = ["cbox", "computer", "browse", "sysinfo", "term", "screen", "input", "power", "monitors", "updates"];
pub const DEFAULT_MACHINE_PC: &str = "pc-arch";
pub const DEFAULT_BIND_UPDATES: &str = "100.64.0.40:8791";
pub const DEFAULT_MACHINE_UPDATES: &str = "arch";
const MODE_FLAG: &str = "--cbox-only";
const PC_FLAG: &str = "--linux-pc";
const UPDATES_FLAG: &str = "--updates-only";
/// Test runs next to the live agent (`--linux-pc --no-chats`): nothing that is shared with it is
/// touched. No PC window socket (it would take over the live agent's), no warm Claude, no session or
/// terminal-chat loops (they colour the user's kitty tabs), no hook logs, no message sockets.
const NO_CHATS_FLAG: &str = "--no-chats";

/// Which Linux agent this is.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Mode {
    /// `--cbox-only`: phone chats only (laptop).
    CboxOnly,
    /// `--linux-pc`: phone chats plus the user's own terminal chats (pc-arch).
    LinuxPc,
    /// `--updates-only`: Arch updates and nothing else (a laptop).
    UpdatesOnly,
}

static LOG: OnceLock<PathBuf> = OnceLock::new();

/// Agent log: `<dir>/agent.log` and stderr (the journal).
pub fn log(message: &str) {
    eprintln!("{message}");
    if let Some(path) = LOG.get()
        && let Ok(mut file) = OpenOptions::new().create(true).append(true).open(path)
    {
        let ts = SystemTime::now().duration_since(UNIX_EPOCH).unwrap_or_default().as_secs();
        let _ = file.write_all(format!("[{ts}] {message}\n").as_bytes());
    }
}

// ------------------------------------------------------------------ config

#[derive(Debug, Clone, PartialEq)]
pub struct LaptopConfig {
    /// State dir (`~/home-hub/laptop-agent`).
    pub dir: PathBuf,
    pub home: PathBuf,
    pub bind: SocketAddr,
    /// `/api/health` `host` and `machine`.
    pub machine: String,
    /// `HOME_HUB_CLAUDE_EXE` (cbox.json `claude_exe` wins over it).
    pub claude_exe: Option<PathBuf>,
    pub mode: Mode,
    /// False with `--no-chats` (test runs).
    pub chats: bool,
}

/// A listen address the agent may use: an explicit IP (never 0.0.0.0 / ::) and a real port.
pub fn check_bind(raw: &str) -> Result<SocketAddr, String> {
    let addr: SocketAddr = raw.trim().parse().map_err(|_| format!("bad bind address {raw:?} (want IP:port)"))?;
    // `to_canonical`: `[::ffff:0.0.0.0]` is 0.0.0.0 too (a dual-stack socket listens on every v4 address).
    if addr.ip().to_canonical().is_unspecified() {
        return Err(format!("refusing to bind {addr}: give the tailnet address"));
    }
    if addr.port() == 0 {
        return Err("refusing port 0".into());
    }
    Ok(addr)
}

/// `serve --cbox-only [--bind IP:PORT] [--dir DIR]`, `serve --linux-pc --bind IP:PORT [--dir DIR]` or
/// `serve --updates-only [--bind IP:PORT] [--dir DIR]`;
/// env: `HOME` (required), `HOME_HUB_BIND`, `HOME_HUB_LAPTOP_DIR` (`--cbox-only` only), `HOME_HUB_MACHINE`,
/// `HOME_HUB_CLAUDE_EXE`. Flags win over env. `--linux-pc` has no default address:
/// without `--bind` (or `HOME_HUB_BIND`) it refuses to start.
pub fn parse(args: &[String], env: &dyn Fn(&str) -> Option<String>) -> Result<LaptopConfig, String> {
    let given = |flag: &str| args.iter().any(|a| a == flag);
    let mode = match (given(MODE_FLAG), given(PC_FLAG), given(UPDATES_FLAG)) {
        (true, false, false) => Mode::CboxOnly,
        (false, true, false) => Mode::LinuxPc,
        (false, false, true) => Mode::UpdatesOnly,
        (false, false, false) => {
            return Err(format!(
                "off Windows pc-agent runs only as pc-agent serve {MODE_FLAG} (laptop), pc-agent serve {PC_FLAG} --bind IP:PORT (pc-arch) or pc-agent serve {UPDATES_FLAG} (Arch updates)"
            ));
        }
        _ => return Err(format!("give one mode: {MODE_FLAG}, {PC_FLAG} or {UPDATES_FLAG}")),
    };
    let env = |key: &str| env(key).filter(|v| !v.trim().is_empty());
    let mut bind = env("HOME_HUB_BIND");
    let mut dir = if mode == Mode::CboxOnly { env("HOME_HUB_LAPTOP_DIR").map(PathBuf::from) } else { None };
    let mut chats = true;
    let mut it = args.iter();
    while let Some(arg) = it.next() {
        match arg.as_str() {
            "serve" | MODE_FLAG | PC_FLAG | UPDATES_FLAG => {}
            NO_CHATS_FLAG if mode == Mode::LinuxPc => chats = false,
            "--bind" => bind = Some(it.next().ok_or("--bind needs IP:PORT")?.clone()),
            "--dir" => dir = Some(PathBuf::from(it.next().ok_or("--dir needs a folder")?)),
            other => return Err(format!("unknown argument {other:?}")),
        }
    }
    let home = PathBuf::from(env("HOME").ok_or("HOME is required")?);
    if !home.is_absolute() {
        return Err("HOME must be absolute".into());
    }
    let (default_dir, default_machine) = match mode {
        Mode::CboxOnly => ("laptop-agent", DEFAULT_MACHINE),
        Mode::LinuxPc => ("linux-agent", DEFAULT_MACHINE_PC),
        Mode::UpdatesOnly => ("updates-agent", DEFAULT_MACHINE_UPDATES),
    };
    let dir = dir.unwrap_or_else(|| home.join("home-hub").join(default_dir));
    if !dir.is_absolute() {
        return Err("--dir must be absolute".into());
    }
    let bind = match (mode, bind) {
        (_, Some(bind)) => bind,
        (Mode::CboxOnly, None) => DEFAULT_BIND.to_owned(),
        (Mode::UpdatesOnly, None) => DEFAULT_BIND_UPDATES.to_owned(),
        // The laptop's default address would be wrong here: no default at all.
        (Mode::LinuxPc, None) => return Err(format!("{PC_FLAG} needs --bind <tailnet IP:PORT> (or HOME_HUB_BIND)")),
    };
    Ok(LaptopConfig {
        bind: check_bind(&bind)?,
        dir,
        home,
        machine: env("HOME_HUB_MACHINE").unwrap_or_else(|| default_machine.into()),
        claude_exe: env("HOME_HUB_CLAUDE_EXE").map(PathBuf::from),
        mode,
        chats,
    })
}

/// The first executable `claude` on `path` (a `PATH` value), else `~/.local/bin/claude`.
pub fn find_claude(path: Option<&str>, home: &Path) -> PathBuf {
    path.unwrap_or_default()
        .split(':')
        .filter(|d| !d.is_empty() && Path::new(d).is_absolute())
        .map(|d| Path::new(d).join("claude"))
        .find(|p| is_executable(p))
        .unwrap_or_else(|| home.join(".local").join("bin").join("claude"))
}

pub fn is_executable(path: &Path) -> bool {
    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt;
        std::fs::metadata(path).is_ok_and(|m| m.is_file() && m.permissions().mode() & 0o111 != 0)
    }
    #[cfg(not(unix))]
    {
        path.is_file()
    }
}

/// The session manager config: pc's [`CboxSettings::conf`] with Linux defaults. `claude_exe` is
/// the resolved CLI (cbox.json `claude_exe` wins).
pub fn conf(settings: &CboxSettings, cfg: &LaptopConfig, claude_exe: PathBuf, hook_exe: PathBuf) -> Result<CboxConf, String> {
    let claude_exe = settings.claude_exe.clone().unwrap_or(claude_exe);
    let config = settings.claude_config_dir.clone().unwrap_or_else(|| cfg.home.join(".claude"));
    let mut conf = CboxConf::new(cfg.dir.join("cbox"), cfg.home.clone(), claude_exe, config, hook_exe);
    conf.cwds = match settings.cwds.as_ref().filter(|c| !c.is_empty()) {
        Some(cwds) => cwds.clone(),
        None => vec![default_cwd(&cfg.home).to_string_lossy().into_owned()],
    };
    if let Some(max) = settings.max_live {
        conf.max_live = max.clamp(1, 12);
    }
    conf.python = settings.python_exe.clone();
    conf.guide = settings.session_guide.unwrap_or(false);
    conf.note = settings.session_note.unwrap_or(true);
    conf.engine = crate::cbox::state::Engine::parse(settings.engine.as_deref()).unwrap_or_default();
    // The laptop has no computer sessions: the list says so explicitly (the app reads absent as
    // true). `--linux-pc` follows cbox.json `computer_send` like pc (absent = on, else off).
    conf.computer_send = cfg.mode == Mode::LinuxPc && settings.computer_send();
    // A warm spare Claude like pc's: cbox.json `prewarm`, absent = on (feedback, 1.9.2).
    conf.prewarm = settings.prewarm();
    conf.attach_dir = Some(cfg.dir.join("PhoneDrop"));
    Ok(conf)
}

pub fn default_cwd(home: &Path) -> PathBuf {
    home.join("hub-sessions")
}

// ------------------------------------------------------------------ routes

pub struct Laptop {
    token: String,
    machine: String,
    drop: files::Root,
    features: Vec<&'static str>,
    /// The manager's flag: only a PC-window listener sets it (none on the laptop, S7 on pc-arch).
    viewer_available: Arc<std::sync::atomic::AtomicBool>,
}

impl FromRef<Arc<Laptop>> for files::Root {
    fn from_ref(app: &Arc<Laptop>) -> Self {
        app.drop.clone()
    }
}

/// `/api/health` of a Linux agent: pc's shape minus the screen size, plus `machine`/`features`.
pub fn health_body(machine: &str, features: &[&str], viewer_available: bool) -> Value {
    json!({"ok": true, "host": machine, "machine": machine, "features": features, "viewer_available": viewer_available})
}

async fn health(State(app): State<Arc<Laptop>>) -> Json<Value> {
    Json(health_body(&app.machine, &app.features, app.viewer_available.load(std::sync::atomic::Ordering::SeqCst)))
}

async fn auth(State(app): State<Arc<Laptop>>, request: Request, next: Next) -> Response {
    if authorized(request.headers(), request.uri(), &app.token) {
        next.run(request).await
    } else {
        files::error(StatusCode::UNAUTHORIZED, "unauthorized").into_response()
    }
}

/// Most bytes all files in the laptop's PhoneDrop may hold together (phone uploads, `[[send:]]`
/// copies, uploads under way): past it an upload is refused (409, shown by the app) and nothing is
/// deleted. Each file is still capped at 2 GiB; sent copies keep their own 8 GiB cap.
pub const PHONEDROP_TOTAL_MAX: u64 = 10 * 1024 * 1024 * 1024;

/// What `--linux-pc` serves besides chats and PhoneDrop.
pub struct PcParts {
    pub browse: crate::browse::Browser,
    /// Shown as the PC's tailnet address.
    pub ip: std::net::IpAddr,
    pub broker: Arc<crate::term::Broker>,
    /// False when cbox.json switches consoles off (`term`): their routes answer 404 then.
    pub term: bool,
    /// None = no `~/.config/bin/arch-updates` when the agent started: its routes answer 404 then.
    pub updates: Option<linux::updates::Updates>,
}

fn pc_parts(cfg: &LaptopConfig, settings: &CboxSettings, manager: &Arc<Manager>, host: &Arc<PtyHost>, logger: &Logger) -> PcParts {
    let targets = crate::term::linux_targets(&settings.term);
    if let Err(e) = &targets {
        log(&format!("Consoles are off: {e}"));
    }
    let term = settings.term.enabled && targets.is_ok();
    let broker = crate::term::Broker::new(host.clone(), targets.unwrap_or_default(), cfg.home.clone(), logger.clone());
    let sessions = Arc::downgrade(manager);
    broker.set_resolver(Arc::new(move |id: &str| sessions.upgrade()?.term_target(id)));
    if term {
        broker.spawn_reaper();
    }
    let updates = linux::updates::Updates::find(&cfg.home, !cfg.chats);
    PcParts { browse: crate::browse::Browser::new(cfg.dir.join("PhoneDrop"), cfg.dir.clone()), ip: cfg.bind.ip(), broker, term, updates }
}

/// Every route of a Linux agent, behind the bearer layer. `computer`: the user's own chats
/// (`--linux-pc`); None = the laptop (phone chats only). `pc`: the user's files, the PC's stats, consoles and remote
/// control (`--linux-pc`); None = never mounted (404), as on the laptop.
pub fn router(
    token: &str,
    machine: &str,
    drop: PathBuf,
    manager: Arc<Manager>,
    computer: Option<Arc<ComputerManager>>,
    pc: Option<PcParts>,
) -> Router {
    let mut features = if pc.is_some() || computer.is_some() { FEATURES_PC.to_vec() } else { FEATURES.to_vec() };
    features.retain(|f| match *f {
        "computer" => computer.is_some(),
        "browse" | "sysinfo" | "screen" | "input" | "power" | "monitors" | "to_windows" => pc.is_some(),
        "term" => pc.as_ref().is_some_and(|pc| pc.term),
        "updates" => pc.as_ref().is_some_and(|pc| pc.updates.is_some()),
        _ => true,
    });
    let app = Arc::new(Laptop {
        token: token.to_owned(),
        machine: machine.to_owned(),
        drop: files::Root(Arc::new(drop), Some(PHONEDROP_TOTAL_MAX)),
        features,
        viewer_available: manager.viewer_available.clone(),
    });
    let chats = computer.clone().map(|computer| linux::updates::Chats { manager: manager.clone(), computer });
    let mut routes = Router::new()
        .route("/api/health", get(health))
        .route("/api/files", get(files::list).post(files::upload))
        .route("/api/files/{name}", get(files::download))
        .merge(crate::cbox::routes::router_with(manager, computer, true));
    if let Some(pc) = pc {
        routes = routes.merge(crate::browse::router(pc.browse));
        routes = routes.merge(crate::sysinfo::linux::router(machine, pc.ip));
        routes = routes.merge(crate::term::router(pc.broker, pc.term));
        routes = routes.merge(linux::target::routes()).merge(linux::power::routes());
        if let Some(updates) = pc.updates {
            routes = routes.merge(linux::updates::routes(updates, chats));
        }
        routes = routes.merge(linux::screen::routes().merge(linux::input::routes()).layer(middleware::from_fn(control_socket)));
    }
    routes
        .layer(middleware::from_fn_with_state(app.clone(), auth))
        .with_state(app)
}

/// Every route of `--updates-only`, behind the bearer layer.
fn updates_router(token: &str, machine: &str, updates: linux::updates::Updates) -> Router {
    let app = Arc::new(Laptop {
        token: token.to_owned(),
        machine: machine.to_owned(),
        drop: files::Root(Arc::default(), Some(0)), // /api/files is not mounted
        features: FEATURES_UPDATES.to_vec(),
        viewer_available: Arc::default(),
    });
    Router::new()
        .route("/api/health", get(health))
        .merge(linux::updates::routes(updates, None))
        .layer(middleware::from_fn_with_state(app.clone(), auth))
        .with_state(app)
}

/// No PC window on this machine.
pub fn no_window() -> WindowOpener {
    Arc::new(|_: &str, _: &str| Err("There is no PC window on this machine".to_owned()))
}

/// pc-arch's PC window: a tab in the user's kitty running `<exe> view <id> <ticket>` (viewer.rs `unix`).
/// The opener reads the broker's tickets through the manager, set once it exists.
fn kitty_window(shown: Arc<OnceLock<std::sync::Weak<Manager>>>, sock: PathBuf, exe: PathBuf) -> WindowOpener {
    let opener = cbox::viewer::unix::KittyOpener::new(Arc::new(cbox::viewer::unix::SystemKitty), sock, exe);
    Arc::new(move |id: &str, ticket: &str| {
        let manager = shown.get().and_then(std::sync::Weak::upgrade).ok_or("pc-agent is stopping")?;
        opener.open(id, ticket, &cbox::viewer::BrokerViewers { tickets: &manager.tickets, session: id, ticket })
    })
}

/// The viewer broker on its unix socket; `viewer_available` (health, Show on PC) turns true once it
/// listens. A failure leaves Show on PC off and the agent running.
fn start_viewer(sock: &Path, manager: &Arc<Manager>, host: &Arc<PtyHost>, logger: &Logger) {
    let (lookup_manager, lookup_host) = (Arc::downgrade(manager), host.clone());
    let lookup: cbox::viewer::Lookup = Arc::new(move |id: &str| lookup_host.get(&lookup_manager.upgrade()?.term_target(id)?));
    match cbox::viewer::spawn_server(sock, manager.tickets.clone(), lookup, logger.clone(), manager.viewer_available.clone()) {
        Ok(_) => log(&format!("PC window socket at {}", sock.display())),
        Err(e) => log(&format!("PC window is off: {}: {e}", sock.display())),
    }
}

/// The ComputerManager's WezTerm CLI on Linux: there is no WezTerm here, every call is refused
/// (nothing is run). Panes are reached through tmux only.
struct NoWezterm;

impl cbox::wezpane::CliRunner for NoWezterm {
    fn run(&self, _socket: &Path, _args: &[&str]) -> Result<String, String> {
        Err(format!("{}no WezTerm on this machine", cbox::wezpane::REFUSED_PREFIX))
    }
}

/// the user's own Claude chats (`--linux-pc`), wired like pc's (server.rs `Cbox::start`): the real
/// process table, no WezTerm, tmux for panes, our own phone chats' Claudes left out, the sent
/// store, the hook event logs (cbox.json `live`) and Claude's message socket (cbox.json
/// `delivery`). Everything is set before the loop starts, so no pass runs half-wired.
fn start_computer(
    home: &Path,
    settings: &CboxSettings,
    manager: &Arc<Manager>,
    host: &Arc<PtyHost>,
    logger: &Logger,
    inbox: Option<cbox::inbox::InboxLink>,
) -> Arc<ComputerManager> {
    let procs = Arc::new(cbox::pidfile::SystemProcs);
    let own_host = host.clone();
    let own_pids: OwnPids = Arc::new(move || own_host.sessions().keys().filter_map(|name| own_host.get(name)?.pid()).collect());
    let computer = ComputerManager::new(home.to_path_buf(), procs.clone(), Arc::new(NoWezterm), own_pids, manager.bus.clone());
    // tmux mode (design §3): chats bind to panes by process chain; no WezTerm discovery.
    computer.set_tmux(Arc::new(cbox::tmuxpane::Tmux::system(procs.clone())));
    computer.set_tab_colors(cbox::tabcolor::TabColors::system());
    // Ids of PC-chat messages that may have been sent survive a restart (a retry is refused).
    if let Err(warning) = computer.set_store(manager.conf.root.join("computer-sent.json")) {
        log(&format!("WARNING: {warning}"));
    }
    computer.set_logger(logger.clone());
    if let Some(dir) = manager.conf.attach_dir.clone() {
        computer.set_attach_dir(dir);
    }
    if settings.live() {
        match cbox::live::events_dir() {
            Some(dir) => {
                log(&format!("PC chats' live state reads hook event logs in {}", dir.display()));
                computer.set_live(dir);
            }
            None => log("PC chats' live state is off: no state dir (XDG_STATE_HOME / HOME)"),
        }
    }
    // The phone chats' link (serve), shared as on Windows.
    if let Some(link) = inbox {
        computer.set_inbox(link);
        log("PC chats' messages go through Claude's message socket where a chat has a hook record");
    }
    if let Err(e) = computer.spawn_loop() {
        log(&format!("Computer sessions loop did not start: {e}"));
    }
    computer
}

// ------------------------------------------------------------------ run

/// Kills every Claude session when the agent stops (systemd also kills the unit's cgroup).
struct Running {
    host: Arc<PtyHost>,
    manager: Arc<Manager>,
}

impl Drop for Running {
    fn drop(&mut self) {
        self.manager.shutdown();
        self.host.kill_all();
    }
}

/// `pc-agent serve <mode>`. Returns the process exit code.
pub fn run(args: &[String]) -> i32 {
    let cfg = match parse(args, &|k| std::env::var(k).ok()) {
        Ok(cfg) => cfg,
        Err(e) => {
            eprintln!("pc-agent: {e}");
            return 2;
        }
    };
    if let Err(e) = std::fs::create_dir_all(&cfg.dir) {
        eprintln!("pc-agent: {}: {e}", cfg.dir.display());
        return 1;
    }
    let _ = LOG.set(cfg.dir.join("agent.log"));
    let what = match cfg.mode {
        Mode::CboxOnly => "laptop agent (cbox only)",
        Mode::LinuxPc => "Linux PC agent (cbox + computer)",
        Mode::UpdatesOnly => "updates agent (Arch updates only)",
    };
    log(&format!("Starting {what} v{}", env!("CARGO_PKG_VERSION")));
    let result = tokio::runtime::Builder::new_multi_thread()
        .enable_all()
        .build()
        .map_err(|e| e.to_string())
        .and_then(|rt| rt.block_on(serve(cfg)));
    match result {
        Ok(()) => 0,
        Err(e) => {
            log(&format!("Agent stopped: {e}"));
            1
        }
    }
}

async fn serve(cfg: LaptopConfig) -> Result<(), String> {
    let token = std::fs::read_to_string(cfg.dir.join(".token")).map_err(|e| format!(".token: {e}"))?;
    let token = token.trim().to_owned();
    if token.is_empty() {
        return Err("Token file is empty".into());
    }
    if cfg.mode == Mode::UpdatesOnly {
        let updates = linux::updates::Updates::find(&cfg.home, false)
            .ok_or_else(|| format!("{}: not there, or not executable", cfg.home.join(linux::updates::CLI).display()))?;
        return listen(cfg.bind, updates_router(&token, &cfg.machine, updates)).await;
    }
    let settings = CboxSettings::load(&cfg.dir.join("cbox.json"))?;
    for warning in settings.warnings() {
        log(&warning);
    }
    let path = std::env::var("PATH").ok();
    let claude = cfg.claude_exe.clone().unwrap_or_else(|| find_claude(path.as_deref(), &cfg.home));
    let hook_exe = std::env::current_exe().map_err(|e| format!("own path: {e}"))?;
    let conf = conf(&settings, &cfg, claude, hook_exe.clone())?;
    for dir in [conf.root.clone(), cfg.dir.join("PhoneDrop")] {
        std::fs::create_dir_all(&dir).map_err(|e| format!("{}: {e}", dir.display()))?;
    }
    // `[[send:]]` never hands out the token, config or logs in our own dir (PhoneDrop stays sendable).
    crate::cbox::transcript::block_agent_dir(&cfg.dir);
    if cfg.chats && settings.cwds.as_ref().is_none_or(|c| c.is_empty()) {
        let _ = std::fs::create_dir_all(default_cwd(&cfg.home));
    }
    log(&format!(
        "claude {} (exists: {}), config {}, cwds {:?}",
        conf.claude_exe.display(),
        conf.claude_exe.is_file(),
        conf.claude_config_dir.display(),
        conf.cwds
    ));
    let logger: Logger = Arc::new(|line: &str| log(line));
    let host = PtyHost::new();
    // `--linux-pc`: Show on PC opens a phone chat as a tab in the user's kitty, served over a unix socket.
    let view_sock = (cfg.mode == Mode::LinuxPc && cfg.chats).then(cbox::viewer::unix::socket_path).flatten();
    let shown: Arc<OnceLock<std::sync::Weak<Manager>>> = Arc::default();
    let window = match &view_sock {
        Some(sock) => kitty_window(shown.clone(), sock.clone(), hook_exe),
        None => no_window(),
    };
    let manager = Manager::new(conf, host.clone(), window, logger.clone());
    let _ = shown.set(Arc::downgrade(&manager));
    if let Some(sock) = &view_sock {
        start_viewer(sock, &manager, &host, &logger);
    }
    if cfg.chats {
        manager.start();
    }
    if cfg.chats && let Err(e) = manager.spawn_monitor() {
        log(&format!("Claude box monitor did not start: {e}"));
    }
    // Phone chats in both modes, as on Windows (server.rs): live state (agents and tasks running,
    // context, tool rows) from the hook event logs, and messages posted through Claude's message
    // socket (a mid-turn message goes in at Claude's next step instead of waiting for idle). Both
    // need the global hooks (`pc-agent install-hook`); a chat without a log or a hook record keeps
    // the screen/pid-file signals and is typed, as before.
    if cfg.chats && settings.live() {
        match cbox::live::events_dir() {
            Some(dir) => {
                log(&format!("Phone chats' live state reads hook event logs in {}", dir.display()));
                manager.set_live(dir);
            }
            None => log("Phone chats' live state is off: no state dir (XDG_STATE_HOME / HOME)"),
        }
    }
    let inbox = (cfg.chats && settings.delivery() == cbox::routes::Delivery::Inbox)
        .then(cbox::registry::default_dir)
        .flatten()
        .map(|dir| cbox::inbox::InboxLink::system(Arc::new(cbox::registry::HookRegistry::new(dir))));
    match &inbox {
        Some(link) => {
            manager.set_inbox(link.clone());
            log("Phone chats' messages go through Claude's message socket where a chat has a hook record");
        }
        None => log("Phone chats are typed only (cbox.json delivery, or no state dir)"),
    }
    let computer = (cfg.mode == Mode::LinuxPc && cfg.chats).then(|| start_computer(&cfg.home, &settings, &manager, &host, &logger, inbox.clone()));
    let _running = Running { host: host.clone(), manager: manager.clone() };
    let pc = (cfg.mode == Mode::LinuxPc).then(|| pc_parts(&cfg, &settings, &manager, &host, &logger));
    let app = router(&token, &cfg.machine, cfg.dir.join("PhoneDrop"), manager, computer, pc);
    listen(cfg.bind, app).await
}

async fn listen(bind: SocketAddr, app: Router) -> Result<(), String> {
    let listener = loop {
        match tokio::net::TcpListener::bind(bind).await {
            Ok(listener) => break listener,
            // Tailscale not up yet: wait for its address.
            Err(e) if e.kind() == std::io::ErrorKind::AddrNotAvailable => {
                log("Waiting for the Tailscale address");
                tokio::time::sleep(Duration::from_secs(5)).await;
            }
            Err(e) => return Err(format!("bind {bind}: {e}")),
        }
    };
    log(&format!("Listening on {bind}"));
    axum::serve(listener, app.into_make_service_with_connect_info::<Socket>()).await.map_err(|e| e.to_string())
}

/// A connection's socket, for its options. Valid while a request on that connection is being answered.
#[derive(Clone, Copy)]
struct Socket(RawFd);

impl Connected<IncomingStream<'_, tokio::net::TcpListener>> for Socket {
    fn connect_info(stream: IncomingStream<'_, tokio::net::TcpListener>) -> Self {
        Self(stream.io().as_raw_fd())
    }
}

/// Unsent bytes the kernel holds for a control socket. Little: on a slow link they are delay between
/// the screen and the phone.
const UNSENT_BYTES: libc::c_int = 128 * 1024;

/// The screen and input sockets send every message at once and queue little. Only they: chats and
/// file downloads keep the kernel's defaults.
async fn control_socket(request: Request, next: Next) -> Response {
    if let Some(ConnectInfo(Socket(fd))) = request.extensions().get::<ConnectInfo<Socket>>() {
        let set = |option: libc::c_int, value: libc::c_int| unsafe {
            libc::setsockopt(*fd, libc::IPPROTO_TCP, option, (&raw const value).cast(), size_of::<libc::c_int>() as libc::socklen_t)
        };
        set(libc::TCP_NODELAY, 1);
        set(libc::TCP_NOTSENT_LOWAT, UNSENT_BYTES);
    }
    next.run(request).await
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::collections::HashMap;
    use tokio::io::{AsyncReadExt, AsyncWriteExt};

    fn args(list: &[&str]) -> Vec<String> {
        list.iter().map(|s| s.to_string()).collect()
    }

    fn env_of(pairs: &[(&str, &str)]) -> impl Fn(&str) -> Option<String> {
        let map: HashMap<String, String> = pairs.iter().map(|(k, v)| (k.to_string(), v.to_string())).collect();
        move |k| map.get(k).cloned()
    }

    fn cfg(home: &Path) -> LaptopConfig {
        let home = home.to_string_lossy().into_owned();
        parse(&args(&["serve", "--cbox-only"]), &env_of(&[("HOME", &home)])).unwrap()
    }

    #[test]
    fn parse_needs_the_mode_flag_and_defaults_to_the_tailnet_address() {
        let env = env_of(&[("HOME", "/home/u")]);
        assert!(parse(&args(&["serve"]), &env).unwrap_err().contains("--cbox-only"));
        assert!(parse(&[], &env).is_err(), "no args = refuse, never a Windows-style server");
        let c = parse(&args(&["serve", "--cbox-only"]), &env).unwrap();
        assert_eq!(c.bind, "100.64.0.10:8793".parse().unwrap());
        assert_eq!(c.dir, Path::new("/home/u/home-hub/laptop-agent"));
        assert_eq!(c.machine, "laptop");
        assert_eq!(c.claude_exe, None);
        assert!(parse(&args(&["serve", "--cbox-only"]), &env_of(&[])).is_err(), "HOME required");
        assert!(parse(&args(&["--cbox-only", "--bogus"]), &env).is_err());
    }

    #[test]
    fn parse_flags_win_over_env() {
        let env = env_of(&[("HOME", "/h"), ("HOME_HUB_BIND", "127.0.0.1:9000"), ("HOME_HUB_LAPTOP_DIR", "/d"), ("HOME_HUB_MACHINE", "box"), ("HOME_HUB_CLAUDE_EXE", "/x/claude")]);
        let c = parse(&args(&["--cbox-only"]), &env).unwrap();
        assert_eq!((c.bind.port(), c.dir.as_path(), c.machine.as_str()), (9000, Path::new("/d"), "box"));
        assert_eq!(c.claude_exe.as_deref(), Some(Path::new("/x/claude")));
        let c = parse(&args(&["serve", "--cbox-only", "--bind", "127.0.0.1:9100", "--dir", "/e"]), &env).unwrap();
        assert_eq!((c.bind.port(), c.dir.as_path()), (9100, Path::new("/e")));
        assert!(parse(&args(&["--cbox-only", "--dir", "rel"]), &env).is_err(), "relative dir refused");
    }

    #[test]
    fn never_binds_an_unspecified_address() {
        for bad in ["0.0.0.0:8793", "[::]:8793", "[::ffff:0.0.0.0]:8793", "100.64.0.10:0", "8793", "localhost:8793", ""] {
            assert!(check_bind(bad).is_err(), "{bad} must be refused");
        }
        let env = env_of(&[("HOME", "/h"), ("HOME_HUB_BIND", "0.0.0.0:8793")]);
        assert!(parse(&args(&["--cbox-only"]), &env).is_err());
        assert!(check_bind("100.64.0.10:8793").is_ok());
    }

    #[test]
    fn find_claude_takes_the_first_executable_on_path() {
        use std::os::unix::fs::PermissionsExt;
        let dir = tempfile::tempdir().unwrap();
        let (a, b) = (dir.path().join("a"), dir.path().join("b"));
        std::fs::create_dir_all(&a).unwrap();
        std::fs::create_dir_all(&b).unwrap();
        std::fs::write(a.join("claude"), "not executable").unwrap();
        std::fs::write(b.join("claude"), "#!/bin/sh\n").unwrap();
        std::fs::set_permissions(b.join("claude"), std::fs::Permissions::from_mode(0o755)).unwrap();
        let path = format!("relative:{}:{}", a.display(), b.display());
        assert_eq!(find_claude(Some(&path), Path::new("/h")), b.join("claude"));
        assert_eq!(find_claude(None, Path::new("/h")), Path::new("/h/.local/bin/claude"));
    }

    #[test]
    fn conf_is_a_normal_session_in_the_default_config_dir() {
        let home = tempfile::tempdir().unwrap();
        let c = cfg(home.path());
        let conf = conf(&CboxSettings::default(), &c, PathBuf::from("/bin/claude"), PathBuf::from("/x/pc-agent")).unwrap();
        assert_eq!(conf.claude_exe, Path::new("/bin/claude"));
        assert_eq!(conf.claude_config_dir, home.path().join(".claude"));
        // Claude's own default dir: the session runs with CLAUDE_CONFIG_DIR unset (sessions.rs).
        assert_eq!(conf.claude_config_dir, conf.native_dir());
        assert_eq!(conf.cwds, vec![home.path().join("hub-sessions").to_string_lossy().into_owned()]);
        assert_eq!(conf.root, c.dir.join("cbox"));
        assert_eq!(conf.data_dir, c.dir);
        assert_eq!(conf.attach_dir.as_deref(), Some(c.dir.join("PhoneDrop").as_path()));
        assert!(!conf.computer_send, "no computer sessions on the laptop");
        assert!(!conf.guide && conf.note, "same defaults as pc's phone chats");
    }

    #[test]
    fn conf_settings_override() {
        let home = tempfile::tempdir().unwrap();
        let c = cfg(home.path());
        let s: CboxSettings = serde_json::from_str(r#"{"claude_exe":"/opt/claude","cwds":["/srv/a"],"max_live":40,"computer_send":true}"#).unwrap();
        let conf = conf(&s, &c, PathBuf::from("/bin/claude"), PathBuf::from("/x")).unwrap();
        assert_eq!((conf.claude_exe.as_path(), conf.cwds.clone(), conf.max_live), (Path::new("/opt/claude"), vec!["/srv/a".to_owned()], 12));
        assert!(!conf.computer_send, "computer_send stays off whatever cbox.json says");
    }

    #[test]
    fn conf_prewarm_follows_cbox_json_like_pc() {
        let home = tempfile::tempdir().unwrap();
        let c = cfg(home.path());
        std::fs::create_dir_all(&c.dir).unwrap();
        let path = c.dir.join("cbox.json");
        let warm = |path: &Path| conf(&CboxSettings::load(path).unwrap(), &c, PathBuf::from("/bin/claude"), PathBuf::from("/x")).unwrap().prewarm;
        assert!(warm(&path), "no cbox.json = prewarm on");
        std::fs::write(&path, r#"{"max_live": 3}"#).unwrap();
        assert!(warm(&path), "no prewarm key = on (pc's default)");
        std::fs::write(&path, r#"{"prewarm": false}"#).unwrap();
        assert!(!warm(&path), "prewarm false = off");
        std::fs::write(&path, r#"{"prewarm": true}"#).unwrap();
        assert!(warm(&path));
        std::fs::write(&path, r#"{"prewarm": "yes"}"#).unwrap();
        assert!(!warm(&path), "a non-bool fails safe (off), like pc");
    }

    #[test]
    fn hook_settings_never_change_the_permission_mode() {
        let s = crate::cbox::hook::hook_settings(Path::new("/home/u/home-hub/laptop-agent/pc-agent"), "abc-1").unwrap();
        let text = s.to_string();
        for bad in ["permissions", "defaultMode", "bypass", "dangerously"] {
            assert!(!text.contains(bad), "--settings must not touch {bad}: {text}");
        }
        assert!(text.contains("/home/u/home-hub/laptop-agent/pc-agent hook Stop abc-1"), "{text}");
    }

    #[test]
    fn note_uses_a_unix_path() {
        assert!(crate::cbox::guide::NOTE.contains("[[send:/absolute/path]]"));
        assert!(!crate::cbox::guide::NOTE.contains("C:\\"));
    }

    async fn request(addr: SocketAddr, method: &str, path: &str, token: Option<&str>) -> (u16, Value) {
        let mut stream = tokio::net::TcpStream::connect(addr).await.unwrap();
        let auth = token.map(|t| format!("Authorization: Bearer {t}\r\n")).unwrap_or_default();
        let req = format!("{method} {path} HTTP/1.1\r\nHost: x\r\n{auth}Content-Length: 0\r\nConnection: close\r\n\r\n");
        stream.write_all(req.as_bytes()).await.unwrap();
        let mut raw = Vec::new();
        let _ = tokio::time::timeout(Duration::from_secs(10), stream.read_to_end(&mut raw)).await;
        let text = String::from_utf8_lossy(&raw).into_owned();
        let status = text.split(' ').nth(1).and_then(|s| s.parse().ok()).unwrap_or(0);
        let body = text.split_once("\r\n\r\n").map(|(_, b)| b.to_owned()).unwrap_or_default();
        (status, serde_json::from_str(&body).unwrap_or(Value::Null))
    }

    #[tokio::test]
    async fn routes_are_cbox_only_behind_the_token() {
        let home = tempfile::tempdir().unwrap();
        let c = cfg(home.path());
        let conf = conf(&CboxSettings::default(), &c, PathBuf::from("/nonexistent/claude"), PathBuf::from("/x")).unwrap();
        std::fs::create_dir_all(&conf.root).unwrap();
        std::fs::create_dir_all(c.dir.join("PhoneDrop")).unwrap();
        std::fs::create_dir_all(default_cwd(&c.home)).unwrap();
        let manager = Manager::new(conf, PtyHost::new(), no_window(), Arc::new(|_: &str| {}));
        manager.start();
        let app = router("tok", "laptop", c.dir.join("PhoneDrop"), manager, None, None);
        let addr = crate::term::testkit::serve(app).await;

        let (status, body) = request(addr, "GET", "/api/health", Some("tok")).await;
        assert_eq!(status, 200);
        assert_eq!(body, json!({"ok": true, "host": "laptop", "machine": "laptop", "features": ["cbox"], "viewer_available": false}));
        for path in ["/api/health", "/api/cbox/sessions", "/api/files"] {
            assert_eq!(request(addr, "GET", path, None).await.0, 401, "{path} without token");
            assert_eq!(request(addr, "GET", path, Some("wrong")).await.0, 401, "{path} with a wrong token");
        }
        let (status, body) = request(addr, "GET", "/api/cbox/sessions?computer=1", Some("tok")).await;
        assert_eq!(status, 200, "{body}");
        assert_eq!(body["computer_send"], false, "{body}");
        assert_eq!(body["sessions"], json!([]));
        assert_eq!(body["cwds"], json!([default_cwd(&c.home).to_string_lossy()]));
        assert_eq!(request(addr, "GET", "/api/files", Some("tok")).await.0, 200);
        for (method, path) in [("GET", "/api/sysinfo"), ("GET", "/api/control/stream"), ("GET", "/api/control/video"), ("GET", "/api/control/input"),
                               ("POST", "/api/control/power"), ("GET", "/api/browse/roots"), ("GET", "/api/term/sessions")] {
            assert_eq!(request(addr, method, path, Some("tok")).await.0, 404, "{method} {path} is off on the laptop");
        }
    }

    /// `--linux-pc` listens only where it is told: no default address, never 0.0.0.0 / ::.
    #[test]
    fn linux_pc_needs_an_explicit_tailnet_bind() {
        let env = env_of(&[("HOME", "/home/u"), ("HOME_HUB_LAPTOP_DIR", "/laptop")]);
        assert!(parse(&args(&["serve", "--linux-pc"]), &env).unwrap_err().contains("--bind"), "no default address");
        for bad in ["0.0.0.0:8791", "[::]:8791", "[::ffff:0.0.0.0]:8791"] {
            assert!(parse(&args(&["serve", "--linux-pc", "--bind", bad]), &env).is_err(), "{bad} must be refused");
            assert!(parse(&args(&["serve", "--linux-pc"]), &env_of(&[("HOME", "/h"), ("HOME_HUB_BIND", bad)])).is_err(), "env {bad}");
        }
        assert!(parse(&args(&["serve", "--cbox-only", "--linux-pc", "--bind", "100.64.0.21:8791"]), &env).is_err(), "one mode only");
        let c = parse(&args(&["serve", "--linux-pc", "--bind", "100.64.0.21:8791"]), &env).unwrap();
        assert_eq!(c.mode, Mode::LinuxPc);
        assert_eq!(c.bind, "100.64.0.21:8791".parse().unwrap());
        assert_eq!(c.dir, Path::new("/home/u/home-hub/linux-agent"), "the laptop's dir env is not ours");
        assert_eq!(c.machine, "pc-arch");
        // The kill switch for writes to the user's own chats follows cbox.json (absent = on).
        let set = |raw: &str| conf(&serde_json::from_str(raw).unwrap(), &c, PathBuf::from("/c"), PathBuf::from("/x")).unwrap().computer_send;
        assert!(set("{}"));
        assert!(!set(r#"{"computer_send": false}"#));
        assert!(!set(r#"{"computer_send": "yes"}"#), "a non-bool fails safe (off)");
    }

    /// `--linux-pc`: health lists its features, the user's own chats are listed to an app that asks,
    /// and what only pc's Windows agent has does not exist.
    #[tokio::test(flavor = "multi_thread", worker_threads = 2)]
    async fn linux_pc_lists_computer_chats_and_its_features() {
        use crate::cbox::computer::testkit as ck;
        const SID: &str = "92fbf4a6-4538-45f2-8b0f-23d031b0ea06";
        let home = tempfile::tempdir().unwrap();
        let h = home.path().to_string_lossy().into_owned();
        let c = parse(&args(&["serve", "--linux-pc", "--bind", "100.64.0.21:8791"]), &env_of(&[("HOME", &h)])).unwrap();
        let conf = conf(&CboxSettings::default(), &c, PathBuf::from("/nonexistent/claude"), PathBuf::from("/x")).unwrap();
        std::fs::create_dir_all(&conf.root).unwrap();
        std::fs::create_dir_all(c.dir.join("PhoneDrop")).unwrap();
        std::fs::create_dir_all(default_cwd(&c.home)).unwrap();
        let manager = Manager::new(conf, PtyHost::new(), no_window(), Arc::new(|_: &str| {}));
        manager.start();
        // A faked PC chat (the fakes' discovery: S5a's tmux discovery is tested in computer.rs).
        let pc_home = ck::home();
        let procs = ck::FakeProcs::wezterm();
        procs.chat(30852, 5000);
        ck::pidfile(pc_home.path(), 30852, SID, 5000, json!({"status": "busy"}));
        ck::append(pc_home.path(), SID, &[ck::user(SID, "hello pc", "2026-11-23T03:00:00.000Z"), ck::title(SID, "Home Hub fixes")]);
        let cli = Arc::new(ck::FakeCli::default());
        cli.panes(&[(1, "✳ Home Hub fixes")]);
        let pc = ck::manager(pc_home.path(), procs, cli, std::collections::HashSet::new(), manager.bus.clone());
        pc.tick();
        let chats = linux::updates::Chats { manager: manager.clone(), computer: pc.clone() };
        assert_eq!(chats.working().await.unwrap(), [json!({"title": "Home Hub fixes", "where": "pc"})], "an update that restarts would cut it off");
        let addr = crate::term::testkit::serve(router("tok", "pc-arch", c.dir.join("PhoneDrop"), manager, Some(pc), None)).await;

        let (status, body) = request(addr, "GET", "/api/health", Some("tok")).await;
        assert_eq!(status, 200);
        assert_eq!(body, json!({"ok": true, "host": "pc-arch", "machine": "pc-arch", "features": ["cbox", "computer"], "viewer_available": false}), "no PcParts here: only the chats");
        let (status, body) = request(addr, "GET", "/api/cbox/sessions?computer=1", Some("tok")).await;
        assert_eq!(status, 200, "{body}");
        assert_eq!(body["computer_send"], true, "{body}");
        let ids: Vec<&str> = body["sessions"].as_array().unwrap().iter().filter_map(|s| s["id"].as_str()).collect();
        assert!(ids.contains(&format!("pc-{SID}").as_str()), "{body}");
        assert_eq!(request(addr, "GET", "/api/cbox/sessions?computer=1", None).await.0, 401);
        for (method, path) in [("GET", "/api/sysinfo"), ("GET", "/api/control/video"), ("GET", "/api/control/input"), ("POST", "/api/control/lock"), ("GET", "/api/browse/roots"), ("GET", "/api/term/sessions")] {
            assert_eq!(request(addr, method, path, Some("tok")).await.0, 404, "{method} {path} must not exist on pc-arch");
        }
    }

    /// the user's files, screen, mouse, keyboard, consoles and power button are behind the token too.
    #[tokio::test]
    async fn the_pcs_own_routes_need_the_token() {
        let home = linux::updates::tests::fake_home();
        let h = home.path().to_string_lossy().into_owned();
        let c = parse(&args(&["serve", "--linux-pc", "--bind", "100.64.0.21:8791"]), &env_of(&[("HOME", &h)])).unwrap();
        let settings = CboxSettings::default();
        let conf = conf(&settings, &c, PathBuf::from("/nonexistent/claude"), PathBuf::from("/x")).unwrap();
        std::fs::create_dir_all(&conf.root).unwrap();
        std::fs::create_dir_all(c.dir.join("PhoneDrop")).unwrap();
        let (host, logger): (_, Logger) = (PtyHost::new(), Arc::new(|_: &str| {}));
        let manager = Manager::new(conf, host.clone(), no_window(), logger.clone());
        let parts = pc_parts(&c, &settings, &manager, &host, &logger);
        assert!(parts.term, "consoles are on by default, so their routes are tested here");
        let addr = crate::term::testkit::serve(router("tok", "pc-arch", c.dir.join("PhoneDrop"), manager, None, Some(parts))).await;
        for (method, path) in [
            ("GET", "/api/browse/roots"), ("GET", "/api/browse/list?path=/"), ("GET", "/api/browse/search?path=/&q=x"),
            ("GET", "/api/browse/file?path=/etc/hostname"), ("GET", "/api/browse/thumb?path=/x.png"), ("GET", "/api/sysinfo"),
            ("GET", "/api/term/targets"), ("GET", "/api/term/consoles"), ("POST", "/api/term/consoles"),
            ("DELETE", "/api/term/consoles/0a1b2c3d"), ("GET", "/api/term/ws?console=0a1b2c3d"), ("GET", "/api/control/video"),
            ("GET", "/api/control/stream"), ("GET", "/api/control/input"), ("POST", "/api/control/power"),
            ("GET", "/api/control/monitors"), ("POST", "/api/control/monitors"),
            ("GET", "/api/updates"), ("POST", "/api/updates/check"), ("POST", "/api/updates/install"),
        ] {
            for token in [None, Some("wrong")] {
                assert_eq!(request(addr, method, path, token).await.0, 401, "{method} {path} with {token:?}");
            }
        }
        // They exist: with the token these answer (nothing here touches the desktop or asks for power).
        assert_eq!(request(addr, "GET", "/api/browse/roots", Some("tok")).await.0, 200);
        assert_eq!(request(addr, "GET", "/api/term/consoles", Some("tok")).await.0, 200);
        assert_eq!(request(addr, "GET", "/api/updates", Some("tok")).await.0, 200);
    }

    /// `--updates-only`: the updates behind the token, and none of the other modes' routes.
    #[tokio::test]
    async fn updates_only_serves_the_updates_and_nothing_else() {
        let home = linux::updates::tests::fake_home();
        let h = home.path().to_string_lossy().into_owned();
        let vars = [("HOME", h.as_str()), ("HOME_HUB_LAPTOP_DIR", "/laptop")];
        let env = env_of(&vars);
        let c = parse(&args(&["serve", "--updates-only"]), &env).unwrap();
        assert_eq!((c.bind, c.machine.as_str()), ("100.64.0.40:8791".parse().unwrap(), "arch"));
        assert_eq!(c.dir, home.path().join("home-hub/updates-agent"));
        assert!(parse(&args(&["serve", "--updates-only", "--bind", "0.0.0.0:8791"]), &env).is_err());
        assert!(parse(&args(&["serve", "--updates-only", "--linux-pc", "--bind", "100.64.0.21:8791"]), &env).is_err(), "one mode only");

        let updates = linux::updates::Updates::find(&c.home, false).unwrap();
        let addr = crate::term::testkit::serve(updates_router("tok", &c.machine, updates)).await;
        for (method, path) in [("GET", "/api/health"), ("GET", "/api/updates"), ("POST", "/api/updates/check"), ("POST", "/api/updates/install")] {
            for token in [None, Some("wrong")] {
                assert_eq!(request(addr, method, path, token).await.0, 401, "{method} {path} with {token:?}");
            }
        }
        let health = json!({"ok": true, "host": "arch", "machine": "arch", "features": ["updates"], "viewer_available": false});
        assert_eq!(request(addr, "GET", "/api/health", Some("tok")).await, (200, health));
        assert_eq!(request(addr, "GET", "/api/updates", Some("tok")).await.0, 200);
        for path in ["/api/cbox/sessions", "/api/files", "/api/sysinfo", "/api/control/power", "/api/term/consoles", "/api/browse/roots"] {
            assert_eq!(request(addr, "GET", path, Some("tok")).await.0, 404, "{path}");
        }
    }
}
