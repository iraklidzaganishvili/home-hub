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
//! New chats start in `~/hub-sessions` unless cbox.json `cwds` says otherwise.

use std::{
    fs::OpenOptions,
    io::Write,
    net::SocketAddr,
    path::{Path, PathBuf},
    sync::{Arc, OnceLock},
    time::{Duration, SystemTime, UNIX_EPOCH},
};

use axum::{
    Json, Router,
    extract::{FromRef, Request, State},
    http::StatusCode,
    middleware::{self, Next},
    response::{IntoResponse, Response},
    routing::get,
};
use serde_json::{Value, json};

use crate::{
    cbox::{
        pty::PtyHost,
        routes::CboxSettings,
        sessions::{CboxConf, Manager, WindowOpener},
    },
    files,
    protocol::authorized,
    term::Logger,
};

// Placeholder: the laptop's Tailscale address (override with --bind).
pub const DEFAULT_BIND: &str = "100.64.0.10:8793";
pub const DEFAULT_MACHINE: &str = "laptop";
/// `/api/health` `features` of a laptop agent.
pub const FEATURES: [&str; 1] = ["cbox"];
const MODE_FLAG: &str = "--cbox-only";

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

/// `serve --cbox-only [--bind IP:PORT] [--dir DIR]`; env: `HOME` (required), `HOME_HUB_BIND`,
/// `HOME_HUB_LAPTOP_DIR`, `HOME_HUB_MACHINE`, `HOME_HUB_CLAUDE_EXE`. Flags win over env.
pub fn parse(args: &[String], env: &dyn Fn(&str) -> Option<String>) -> Result<LaptopConfig, String> {
    if !args.iter().any(|a| a == MODE_FLAG) {
        return Err(format!("off Windows pc-agent runs only as the laptop agent: pc-agent serve {MODE_FLAG}"));
    }
    let env = |key: &str| env(key).filter(|v| !v.trim().is_empty());
    let mut bind = env("HOME_HUB_BIND");
    let mut dir = env("HOME_HUB_LAPTOP_DIR").map(PathBuf::from);
    let mut it = args.iter();
    while let Some(arg) = it.next() {
        match arg.as_str() {
            "serve" | MODE_FLAG => {}
            "--bind" => bind = Some(it.next().ok_or("--bind needs IP:PORT")?.clone()),
            "--dir" => dir = Some(PathBuf::from(it.next().ok_or("--dir needs a folder")?)),
            other => return Err(format!("unknown argument {other:?}")),
        }
    }
    let home = PathBuf::from(env("HOME").ok_or("HOME is required")?);
    if !home.is_absolute() {
        return Err("HOME must be absolute".into());
    }
    let dir = dir.unwrap_or_else(|| home.join("home-hub").join("laptop-agent"));
    if !dir.is_absolute() {
        return Err("--dir must be absolute".into());
    }
    Ok(LaptopConfig {
        bind: check_bind(bind.as_deref().unwrap_or(DEFAULT_BIND))?,
        dir,
        home,
        machine: env("HOME_HUB_MACHINE").unwrap_or_else(|| DEFAULT_MACHINE.into()),
        claude_exe: env("HOME_HUB_CLAUDE_EXE").map(PathBuf::from),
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

fn is_executable(path: &Path) -> bool {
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
    // No computer sessions here: the list says so explicitly (the app reads absent as true).
    conf.computer_send = false;
    // A warm spare Claude like pc's: cbox.json `prewarm`, absent = on (guest, 1.9.2).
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
}

impl FromRef<Arc<Laptop>> for files::Root {
    fn from_ref(app: &Arc<Laptop>) -> Self {
        app.drop.clone()
    }
}

/// `/api/health` of a laptop agent: pc's shape minus the screen size, plus `machine`/`features`.
pub fn health_body(machine: &str) -> Value {
    json!({"ok": true, "host": machine, "machine": machine, "features": FEATURES, "viewer_available": false})
}

async fn health(State(app): State<Arc<Laptop>>) -> Json<Value> {
    Json(health_body(&app.machine))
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

/// Every laptop route, behind the bearer layer.
pub fn router(token: &str, machine: &str, drop: PathBuf, manager: Arc<Manager>) -> Router {
    let app = Arc::new(Laptop { token: token.to_owned(), machine: machine.to_owned(), drop: files::Root(Arc::new(drop), Some(PHONEDROP_TOTAL_MAX)) });
    Router::new()
        .route("/api/health", get(health))
        .route("/api/files", get(files::list).post(files::upload))
        .route("/api/files/{name}", get(files::download))
        .merge(crate::cbox::routes::router_with(manager, None, true))
        .layer(middleware::from_fn_with_state(app.clone(), auth))
        .with_state(app)
}

/// No PC window on this machine.
pub fn no_window() -> WindowOpener {
    Arc::new(|_: &str, _: &str| Err("There is no PC window on this machine".to_owned()))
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

/// `pc-agent serve --cbox-only`. Returns the process exit code.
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
    log(&format!("Starting laptop agent (cbox only) v{}", env!("CARGO_PKG_VERSION")));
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
    let settings = CboxSettings::load(&cfg.dir.join("cbox.json"))?;
    for warning in settings.warnings() {
        log(&warning);
    }
    let path = std::env::var("PATH").ok();
    let claude = cfg.claude_exe.clone().unwrap_or_else(|| find_claude(path.as_deref(), &cfg.home));
    let hook_exe = std::env::current_exe().map_err(|e| format!("own path: {e}"))?;
    let conf = conf(&settings, &cfg, claude, hook_exe)?;
    for dir in [conf.root.clone(), cfg.dir.join("PhoneDrop")] {
        std::fs::create_dir_all(&dir).map_err(|e| format!("{}: {e}", dir.display()))?;
    }
    // `[[send:]]` never hands out the token, config or logs in our own dir (PhoneDrop stays sendable).
    crate::cbox::transcript::block_agent_dir(&cfg.dir);
    if settings.cwds.as_ref().is_none_or(|c| c.is_empty()) {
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
    let manager = Manager::new(conf, host.clone(), no_window(), logger);
    manager.start();
    if let Err(e) = manager.spawn_monitor() {
        log(&format!("Claude box monitor did not start: {e}"));
    }
    let _running = Running { host, manager: manager.clone() };
    let app = router(&token, &cfg.machine, cfg.dir.join("PhoneDrop"), manager);
    let listener = loop {
        match tokio::net::TcpListener::bind(cfg.bind).await {
            Ok(listener) => break listener,
            // Tailscale not up yet: wait for its address.
            Err(e) if e.kind() == std::io::ErrorKind::AddrNotAvailable => {
                log("Waiting for the Tailscale address");
                tokio::time::sleep(Duration::from_secs(5)).await;
            }
            Err(e) => return Err(format!("bind {}: {e}", cfg.bind)),
        }
    };
    log(&format!("Listening on {}", cfg.bind));
    axum::serve(listener, app).await.map_err(|e| e.to_string())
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
        let app = router("tok", "laptop", c.dir.join("PhoneDrop"), manager);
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
}
