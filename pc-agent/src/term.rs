//! Console / terminal broker (`/api/term/*`): a WebSocket bridge to an in-process pseudo terminal
//! (port of the Python prototype's term.py, with the B5 security review fixes built in).
//!
//! Security model:
//! - Same tailnet listener (`100.64.0.20:8791`, never 0.0.0.0) and bearer middleware as every other
//!   pc-agent route. The WebSocket upgrade is a normal GET, so it needs the `Authorization` header too:
//!   `protocol::authorized` accepts `?token=` only on the Control paths, and `/ws` additionally refuses
//!   any query other than exactly one `console=` or `session=` pair.
//! - The client never chooses a command, cwd or env. Targets are a fixed allowlist (laptop, pi,
//!   pc); settings may only rename or disable them. Console ids are server-generated 8-hex.
//!   `?session=` takes a full Claude box session id, resolved through the session registry to the exact
//!   live terminal (whose owner must equal that id).
//! - A disabled target can't be attached to (its consoles can still be deleted).
//! - Create, delete and reap run under one lock; a failed kill stays tracked for retry; the console
//!   cap counts every live `ct-*` terminal. All viewer resources are RAII guards taken before the
//!   upgrade, so a cancelled request or dropped socket can't leak a slot.
//! - Limits: 8 consoles, 4 viewers per terminal, 16 sockets total, 64 KiB frames, 32 KiB/s input
//!   (binary *and* text frames, charged before parsing), 20 s heartbeat.
//! - The audit log gets one line per create/kill/open/close with target and id, never contents.

use crate::cbox::pty::{PtyHost, PtyProc, Spawn, ViewerGuard};
use axum::{
    Json, Router,
    extract::{
        Path as UrlPath, RawQuery, State,
        ws::{Message, WebSocket, WebSocketUpgrade},
    },
    http::StatusCode,
    response::{IntoResponse, Response},
    routing::{delete, get},
};
use serde::Deserialize;
use serde_json::{Value, json};
use std::collections::HashMap;
use std::future::Future;
use std::hash::{BuildHasher, Hasher};
use std::path::{Path, PathBuf};
use std::pin::Pin;
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{Arc, Mutex};
use std::time::Duration;
use tokio::sync::{Notify, OwnedSemaphorePermit, Semaphore, broadcast::error::RecvError, watch};

pub const TARGET_IDS: [&str; 3] = ["laptop", "pi", "pc"];
pub const MAX_CONSOLES: usize = 8;
pub const MAX_VIEWERS: usize = 4;
pub const MAX_SOCKETS: usize = 16;
pub const MAX_FRAME: usize = 64 * 1024;
pub const INPUT_RATE: f64 = 32.0 * 1024.0;
pub const HEARTBEAT: Duration = Duration::from_secs(20);
pub const IDLE_REAP: f64 = 12.0 * 3600.0;
pub const REAP_INTERVAL: Duration = Duration::from_secs(300);
// SSH console targets (placeholders: set your own user@host).
const LAPTOP_SSH: &str = "user@laptop";
const PI_SSH: &str = "pi@raspberrypi";

pub type Logger = Arc<dyn Fn(&str) + Send + Sync>;
/// Full Claude box session id → exact live terminal name (`cb-<id8>`), or None.
pub type Resolver = Arc<dyn Fn(&str) -> Option<String> + Send + Sync>;

pub fn api_error(status: StatusCode, code: &str, message: &str) -> Response {
    (status, Json(json!({"error": code, "message": message}))).into_response()
}

pub fn random_u64() -> u64 {
    static COUNTER: AtomicU64 = AtomicU64::new(0);
    let mut hasher = std::collections::hash_map::RandomState::new().build_hasher();
    hasher.write_u64(COUNTER.fetch_add(1, Ordering::Relaxed));
    hasher.write_u128(
        std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .map(|d| d.as_nanos())
            .unwrap_or_default(),
    );
    hasher.write_u32(std::process::id());
    hasher.finish()
}

pub fn valid_console_id(id: &str) -> bool {
    id.len() == 8 && id.bytes().all(|b| b.is_ascii_digit() || (b'a'..=b'f').contains(&b))
}

/// `^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$`
pub fn valid_session_id(id: &str) -> bool {
    let parts: Vec<&str> = id.split('-').collect();
    parts.len() == 5
        && parts.iter().zip([8, 4, 4, 4, 12]).all(|(part, len)| {
            part.len() == len && part.bytes().all(|b| b.is_ascii_digit() || (b'a'..=b'f').contains(&b))
        })
}

// ------------------------------------------------------------------ targets / settings

#[derive(Clone, Debug, PartialEq)]
pub struct Target {
    pub id: String,
    pub name: String,
    pub argv: Vec<String>,
    /// Non-interactive reachability check (ssh `BatchMode`, same pinning as `argv`); None = always ready.
    pub probe: Option<Vec<String>>,
}

#[derive(Clone, Debug, Default, Deserialize)]
pub struct TargetOverride {
    pub enabled: Option<bool>,
    pub name: Option<String>,
}

/// The `term` table of `%LOCALAPPDATA%\home-hub\cbox.json`. Only names and enabled flags.
#[derive(Clone, Debug, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct TermSettings {
    #[serde(default = "yes")]
    pub enabled: bool,
    #[serde(default)]
    pub targets: HashMap<String, TargetOverride>,
}

fn yes() -> bool {
    true
}

impl Default for TermSettings {
    fn default() -> Self {
        Self { enabled: true, targets: HashMap::new() }
    }
}

const SSH_PINNING: [&str; 10] = [
    "-F", "none",
    "-o", "ProxyCommand=none",
    "-o", "ProxyJump=none",
    "-o", "StrictHostKeyChecking=yes",
    "-o", "Port=22",
];

/// Fixed argv per target. ssh uses explicit user@IP: the Limited token can't read `~\.ssh\config`,
/// so aliases fail. Never guest-arch. `-F none` stops any user or system ssh_config from changing
/// the host, user, port or proxy; host keys must already be known (no trust on first use).
pub fn default_targets(system_root: &Path, pwsh: Option<PathBuf>) -> Vec<Target> {
    let ssh = system_root.join(r"System32\OpenSSH\ssh.exe").to_string_lossy().into_owned();
    let shell = pwsh
        .map(|p| p.to_string_lossy().into_owned())
        .unwrap_or_else(|| {
            system_root
                .join(r"System32\WindowsPowerShell\v1.0\powershell.exe")
                .to_string_lossy()
                .into_owned()
        });
    targets_with(ssh, vec![shell, "-NoLogo".into()])
}

/// The three targets, by this machine's ssh client and the command line of its own shell.
fn targets_with(ssh: String, pc: Vec<String>) -> Vec<Target> {
    let pinned = || -> Vec<String> {
        let mut argv = vec![ssh.clone()];
        argv.extend(SSH_PINNING.iter().map(|a| a.to_string()));
        argv
    };
    let ssh_argv = |dest: &str| -> Vec<String> {
        let mut argv = pinned();
        argv.extend(["-tt".to_string(), dest.to_string()]);
        argv
    };
    // Never prompts (no password, no host-key question); `exit` runs nothing on the far side.
    let ssh_probe = |dest: &str| -> Option<Vec<String>> {
        let mut argv = pinned();
        argv.extend(["-o", "BatchMode=yes", "-o", "ConnectTimeout=5", "-T", dest, "exit"].map(String::from));
        Some(argv)
    };
    vec![
        Target { id: "laptop".into(), name: "laptop".into(), argv: ssh_argv(LAPTOP_SSH), probe: ssh_probe(LAPTOP_SSH) },
        Target { id: "pi".into(), name: "pi".into(), argv: ssh_argv(PI_SSH), probe: ssh_probe(PI_SSH) },
        Target { id: "pc".into(), name: "pc".into(), argv: pc, probe: None },
    ]
}

pub fn apply_settings(targets: Vec<Target>, settings: &TermSettings) -> Result<Vec<Target>, String> {
    for key in settings.targets.keys() {
        if !TARGET_IDS.contains(&key.as_str()) {
            return Err(format!("term target {key:?} is not in the fixed allowlist"));
        }
    }
    let mut out = Vec::new();
    for mut target in targets {
        let over = settings.targets.get(&target.id).cloned().unwrap_or_default();
        if over.enabled == Some(false) {
            continue;
        }
        if let Some(name) = over.name {
            if name.trim().is_empty() || name.chars().count() > 40 {
                return Err("term target name must be 1..40 characters".into());
            }
            target.name = name;
        }
        out.push(target);
    }
    Ok(out)
}

/// Production targets on pc: pwsh 7 if installed, else Windows PowerShell.
pub fn comp_targets(settings: &TermSettings) -> Result<Vec<Target>, String> {
    let root = PathBuf::from(std::env::var_os("SystemRoot").unwrap_or_else(|| r"C:\Windows".into()));
    let pwsh = std::env::var_os("ProgramFiles")
        .map(|p| PathBuf::from(p).join(r"PowerShell\7\pwsh.exe"))
        .filter(|p| p.is_file());
    apply_settings(default_targets(&root, pwsh), settings)
}

/// pc's targets on Arch: the same ssh ones, and the user's login shell. The shell runs in a systemd
/// scope of its own, outside the agent's service: a tmux server first started from a phone console
/// is then not taken down when the agent restarts.
#[cfg(unix)]
pub fn linux_targets(settings: &TermSettings) -> Result<Vec<Target>, String> {
    // SAFETY: getuid has no failure mode and touches no memory.
    let uid = unsafe { libc::getuid() }.to_string();
    let users = std::fs::read_to_string("/etc/passwd").unwrap_or_default();
    let shell = users
        .lines()
        .map(|line| line.split(':').collect::<Vec<_>>())
        .find(|user| user.get(2) == Some(&uid.as_str()))
        .and_then(|user| user.get(6).filter(|shell| Path::new(shell).is_file()).map(|shell| shell.to_string()))
        .unwrap_or_else(|| "/bin/bash".into());
    const SCOPE: &str = "/usr/bin/systemd-run";
    let mut pc = Vec::new();
    if Path::new(SCOPE).is_file() && std::env::var_os("XDG_RUNTIME_DIR").is_some() {
        pc.extend([SCOPE, "--user", "--scope", "--quiet", "--collect", "--description=home hub console", "--"].map(String::from));
    }
    pc.extend([shell, "-l".into()]);
    apply_settings(targets_with("/usr/bin/ssh".into(), pc), settings)
}

/// Ends everything still in the console's terminal session. An interactive shell puts each job in
/// a process group of its own, so killing the shell's group would leave its background jobs. A tmux
/// server is a session of its own and is never in here: only the client in the console goes.
#[cfg(unix)]
fn end_session(leader: u32, exited: bool) {
    // The shell is gone and its number is in use again: nothing of the console is left.
    if leader <= 1 || (exited && Path::new(&format!("/proc/{leader}")).exists()) {
        return;
    }
    let members = || -> Vec<i32> {
        std::fs::read_dir("/proc")
            .into_iter()
            .flatten()
            .flatten()
            .filter_map(|item| item.file_name().to_str()?.parse::<i32>().ok())
            .filter(|pid| {
                // `pid (comm) state ppid pgrp session ...`
                let stat = std::fs::read_to_string(format!("/proc/{pid}/stat")).unwrap_or_default();
                let mut fields = stat.rsplit_once(')').map_or("", |(_, tail)| tail).split_whitespace();
                !matches!(fields.next(), None | Some("Z")) && fields.nth(2) == Some(leader.to_string().as_str())
            })
            .collect()
    };
    // Hang up first, as closing a terminal does (the shell saves its history), then no more asking.
    for (signal, waits) in [(libc::SIGHUP, 10), (libc::SIGKILL, 20)] {
        for pid in members() {
            // SAFETY: a plain syscall on a pid just read from /proc.
            unsafe { libc::kill(pid, signal) };
        }
        for _ in 0..waits {
            if members().is_empty() {
                return;
            }
            std::thread::sleep(Duration::from_millis(50));
        }
    }
}

// ------------------------------------------------------------------ target health

/// How long a probe result is trusted. Failures are re-checked sooner so a fixed host turns ready fast.
pub const HEALTH_OK_TTL: f64 = 60.0;
pub const HEALTH_BAD_TTL: f64 = 15.0;
/// A probe that hasn't finished by then counts as unreachable (ssh's own ConnectTimeout is 5 s).
pub const PROBE_TIMEOUT: Duration = Duration::from_secs(8);
/// The first `GET /targets` waits this long for the first probe round, so the phone rarely sees "checking".
pub const FIRST_PROBE_WAIT: Duration = Duration::from_secs(3);

/// Per-target readiness in `GET /api/term/targets`: `status` is one of `ok`, `checking`, `unreachable`,
/// `hostkey`, `auth`, `missing`, `error`; `message` is a short phone-readable reason (None when ok).
#[derive(Clone, Debug, PartialEq)]
pub struct Health {
    pub status: &'static str,
    pub message: Option<String>,
}

impl Health {
    pub fn ok() -> Self {
        Self { status: "ok", message: None }
    }
    fn checking() -> Self {
        Self { status: "checking", message: None }
    }
    fn bad(status: &'static str, message: String) -> Self {
        Self { status, message: Some(message) }
    }
}

/// Classify one finished probe. `rc` None = killed after [PROBE_TIMEOUT]. Pure, so it is unit-tested.
pub fn classify_probe(name: &str, rc: Option<i32>, stderr: &str) -> Health {
    if rc == Some(0) {
        return Health::ok();
    }
    let low = stderr.to_lowercase();
    let has = |needles: &[&str]| needles.iter().any(|n| low.contains(n));
    if has(&["remote host identification has changed"]) {
        return Health::bad("hostkey", format!("{name}'s host key changed. Check it, then update known_hosts on this PC."));
    }
    if has(&["host key verification failed", "host key is known", "no host key"]) {
        return Health::bad("hostkey", format!("{name}'s host key isn't in this PC's known_hosts yet."));
    }
    if has(&["permission denied", "too many authentication failures", "no supported authentication"]) {
        return Health::bad("auth", format!("{name} refused this PC's SSH key."));
    }
    if rc.is_none()
        || has(&[
            "timed out", "could not resolve", "connection refused", "no route to host", "network is unreachable",
            "connection reset", "connection closed", "unknown host", "name or service not known",
        ])
    {
        return Health::bad("unreachable", format!("Can't reach {name}: offline or not on the tailnet."));
    }
    let last = stderr.lines().map(str::trim).filter(|l| !l.is_empty()).last().unwrap_or("no output");
    let last: String = last.chars().take(120).collect();
    Health::bad("error", format!("SSH to {name} failed: {last}"))
}

/// Runs one target's probe. Injectable so tests never open real ssh connections.
pub type Prober = Arc<dyn Fn(Target) -> Pin<Box<dyn Future<Output = Health> + Send>> + Send + Sync>;

/// Production prober: runs `target.probe` hidden (no console window on the user's desktop), stdin closed.
pub fn system_prober() -> Prober {
    Arc::new(|target: Target| Box::pin(run_probe(target)))
}

async fn run_probe(target: Target) -> Health {
    let Some(argv) = target.probe.as_ref().filter(|a| !a.is_empty()) else {
        return Health::ok();
    };
    let mut cmd = tokio::process::Command::new(&argv[0]);
    cmd.args(&argv[1..])
        .stdin(std::process::Stdio::null())
        .stdout(std::process::Stdio::null())
        .stderr(std::process::Stdio::piped())
        .kill_on_drop(true);
    #[cfg(windows)]
    cmd.creation_flags(0x0800_0000); // CREATE_NO_WINDOW
    let child = match cmd.spawn() {
        Ok(child) => child,
        Err(e) if e.kind() == std::io::ErrorKind::NotFound => {
            return Health::bad("missing", "The OpenSSH client isn't installed on this PC.".into());
        }
        Err(e) => return Health::bad("error", format!("Can't start ssh for {}: {e}", target.name)),
    };
    match tokio::time::timeout(PROBE_TIMEOUT, child.wait_with_output()).await {
        Err(_) => classify_probe(&target.name, None, ""),
        Ok(Err(e)) => Health::bad("error", format!("ssh for {} failed: {e}", target.name)),
        Ok(Ok(out)) => classify_probe(&target.name, out.status.code(), &String::from_utf8_lossy(&out.stderr)),
    }
}

/// Exactly one `console=<8 hex>` or `session=<uuid>` pair, nothing else.
#[derive(Debug, PartialEq)]
pub enum Selector {
    Console(String),
    Session(String),
}

/// `session=pc-…` (a computer session id, see `cbox::computer`), the only pair in the query.
pub fn computer_selector(query: Option<&str>) -> bool {
    let pairs: Vec<(String, String)> = form_urlencoded::parse(query.unwrap_or_default().as_bytes())
        .map(|(k, v)| (k.into_owned(), v.into_owned()))
        .collect();
    matches!(pairs.as_slice(), [(key, value)] if key == "session" && value.starts_with("pc-"))
}

pub fn parse_selector(query: Option<&str>) -> Result<Selector, &'static str> {
    let pairs: Vec<(String, String)> = form_urlencoded::parse(query.unwrap_or_default().as_bytes())
        .map(|(k, v)| (k.into_owned(), v.into_owned()))
        .collect();
    let [(key, value)] = pairs.as_slice() else {
        return Err("Exactly one of console or session is required");
    };
    match key.as_str() {
        "console" if valid_console_id(value) => Ok(Selector::Console(value.clone())),
        "session" if valid_session_id(value) => Ok(Selector::Session(value.clone())),
        "console" => Err("A valid console ID is required"),
        "session" => Err("Only Claude box sessions can be attached"),
        _ => Err("Exactly one of console or session is required"),
    }
}

// ------------------------------------------------------------------ token bucket

pub struct TokenBucket {
    rate: f64,
    tokens: f64,
    stamp: tokio::time::Instant,
}

impl TokenBucket {
    pub fn new(rate: f64) -> Self {
        Self { rate, tokens: rate, stamp: tokio::time::Instant::now() }
    }

    fn refill(&mut self) {
        let now = tokio::time::Instant::now();
        self.tokens = (self.tokens + (now - self.stamp).as_secs_f64() * self.rate).min(self.rate);
        self.stamp = now;
    }

    pub async fn take(&mut self, n: usize) {
        let need = (n as f64).min(self.rate);
        self.refill();
        while self.tokens < need {
            tokio::time::sleep(Duration::from_secs_f64((need - self.tokens) / self.rate)).await;
            self.refill();
        }
        self.tokens -= n as f64;
    }
}

// ------------------------------------------------------------------ broker

struct Console {
    target: String,
    created: f64,
    last_client: f64,
    close: watch::Sender<bool>,
}

pub struct Broker {
    host: Arc<PtyHost>,
    targets: Vec<Target>,
    home: PathBuf,
    consoles: tokio::sync::Mutex<HashMap<String, Console>>,
    viewers: Mutex<HashMap<String, usize>>,
    sockets: Arc<Semaphore>,
    resolver: Mutex<Option<Resolver>>,
    log: Logger,
    idle_reap: f64,
    /// Target id → (last probe result, when). Missing = never probed.
    health: Mutex<HashMap<String, (Health, f64)>>,
    probing: Arc<AtomicBool>,
    probed: Arc<Notify>,
    prober: Mutex<Prober>,
}

/// One viewer slot on one terminal; released on drop (cancellation-safe).
pub struct Slot {
    broker: Arc<Broker>,
    name: String,
}

impl Drop for Slot {
    fn drop(&mut self) {
        let mut viewers = self.broker.viewers.lock().unwrap_or_else(|p| p.into_inner());
        if let Some(count) = viewers.get_mut(&self.name) {
            *count -= 1;
            if *count == 0 {
                viewers.remove(&self.name);
            }
        }
    }
}

pub struct Attach {
    pub proc: Arc<PtyProc>,
    pub kind: &'static str,
    pub label: String,
    pub ident: String,
    close: Option<watch::Receiver<bool>>,
    _slot: Slot,
    _permit: OwnedSemaphorePermit,
}

#[derive(Debug, PartialEq)]
pub struct Refusal(pub StatusCode, pub &'static str, pub &'static str);

impl IntoResponse for Refusal {
    fn into_response(self) -> Response {
        api_error(self.0, self.1, self.2)
    }
}

impl Broker {
    pub fn new(host: Arc<PtyHost>, targets: Vec<Target>, home: PathBuf, log: Logger) -> Arc<Self> {
        Arc::new(Self {
            host,
            targets,
            home,
            consoles: tokio::sync::Mutex::new(HashMap::new()),
            viewers: Mutex::new(HashMap::new()),
            sockets: Arc::new(Semaphore::new(MAX_SOCKETS)),
            resolver: Mutex::new(None),
            log,
            idle_reap: IDLE_REAP,
            health: Mutex::new(HashMap::new()),
            probing: Arc::new(AtomicBool::new(false)),
            probed: Arc::new(Notify::new()),
            prober: Mutex::new(system_prober()),
        })
    }

    pub fn set_prober(&self, prober: Prober) {
        *self.prober.lock().unwrap_or_else(|p| p.into_inner()) = prober;
    }

    fn health_of(&self, id: &str) -> Option<(Health, f64)> {
        self.health.lock().unwrap_or_else(|p| p.into_inner()).get(id).cloned()
    }

    /// True if target `id` was never probed or its result is past its TTL.
    fn is_stale(&self, id: &str, now: f64) -> bool {
        match self.health_of(id) {
            None => true,
            Some((h, at)) => now - at >= if h.status == "ok" { HEALTH_OK_TTL } else { HEALTH_BAD_TTL },
        }
    }

    /// True if some target was never probed or its result is past its TTL.
    fn health_stale(&self, now: f64) -> bool {
        self.targets.iter().any(|t| self.is_stale(&t.id, now))
    }

    /// Start one background probe round (the stale targets in parallel; a fresh result stays as it is,
    /// so one offline host doesn't make the others re-probe on its short TTL) unless one is running.
    /// Needs a runtime.
    pub fn refresh_health(self: &Arc<Self>) {
        if self.probing.swap(true, Ordering::SeqCst) {
            return;
        }
        let prober = self.prober.lock().unwrap_or_else(|p| p.into_inner()).clone();
        let now = crate::cbox::pty::now();
        let targets: Vec<Target> = self.targets.iter().filter(|t| self.is_stale(&t.id, now)).cloned().collect();
        let broker = Arc::downgrade(self);
        let probing = self.probing.clone();
        let probed = self.probed.clone();
        tokio::spawn(async move {
            let mut set = tokio::task::JoinSet::new();
            for target in targets {
                let run = prober(target.clone());
                set.spawn(async move { (target.id, run.await) });
            }
            while let Some(done) = set.join_next().await {
                let Ok((id, health)) = done else { continue };
                let Some(broker) = broker.upgrade() else { break };
                if health.status != "ok" {
                    broker.audit(format!("term.target_health target={id} status={}", health.status));
                }
                broker.health.lock().unwrap_or_else(|p| p.into_inner()).insert(id, (health, crate::cbox::pty::now()));
            }
            probing.store(false, Ordering::SeqCst);
            probed.notify_waiters();
        });
    }

    /// `GET /targets`: refresh stale health in the background; only the very first call waits (briefly) for it.
    pub async fn targets_checked(self: &Arc<Self>) -> Vec<Value> {
        let first = self.targets.iter().all(|t| self.health_of(&t.id).is_none());
        if self.health_stale(crate::cbox::pty::now()) {
            let notified = self.probed.notified();
            tokio::pin!(notified);
            notified.as_mut().enable();
            self.refresh_health();
            if first {
                let _ = tokio::time::timeout(FIRST_PROBE_WAIT, notified).await;
            }
        }
        self.targets()
    }

    pub fn set_resolver(&self, resolver: Resolver) {
        *self.resolver.lock().unwrap_or_else(|p| p.into_inner()) = Some(resolver);
    }

    fn audit(&self, line: String) {
        (self.log)(&line);
    }

    /// `{id, name, status, message}` per target; status `checking` until the first probe answers.
    pub fn targets(&self) -> Vec<Value> {
        self.targets
            .iter()
            .map(|t| {
                let h = self.health_of(&t.id).map(|(h, _)| h).unwrap_or_else(Health::checking);
                json!({"id": t.id, "name": t.name, "status": h.status, "message": h.message})
            })
            .collect()
    }

    pub async fn consoles(&self) -> Vec<Value> {
        let consoles = self.consoles.lock().await;
        let mut out: Vec<(f64, Value)> = consoles
            .iter()
            .filter(|(id, _)| self.host.get(&format!("ct-{id}")).is_some_and(|p| p.exit_code().is_none()))
            .map(|(id, c)| (c.created, json!({"id": id, "target": c.target, "created": c.created})))
            .collect();
        out.sort_by(|a, b| a.0.total_cmp(&b.0));
        out.into_iter().map(|(_, v)| v).collect()
    }

    pub async fn create(&self, target: Option<&str>) -> Result<Value, Refusal> {
        let target = target
            .and_then(|t| self.targets.iter().find(|x| x.id == t))
            .ok_or(Refusal(StatusCode::BAD_REQUEST, "unknown_target", "Unknown console target"))?;
        let mut consoles = self.consoles.lock().await;
        if self.host.count_prefix("ct-") >= MAX_CONSOLES {
            return Err(Refusal(StatusCode::CONFLICT, "too_many", "At most 8 consoles"));
        }
        let ident = loop {
            let id = format!("{:08x}", random_u64() as u32);
            if !consoles.contains_key(&id) && self.host.get(&format!("ct-{id}")).is_none() {
                break id;
            }
        };
        let spec = Spawn::new(target.argv.clone(), self.home.clone());
        if let Err(err) = self.host.spawn(&format!("ct-{ident}"), &ident, spec) {
            self.audit(format!("term.console_create ok=false target={} err={err}", target.id));
            return Err(Refusal(StatusCode::SERVICE_UNAVAILABLE, "unavailable", "The console could not be started"));
        }
        let created = crate::cbox::pty::now();
        let (close, _) = watch::channel(false);
        consoles.insert(ident.clone(), Console { target: target.id.clone(), created, last_client: created, close });
        drop(consoles);
        self.audit(format!("term.console_create ok=true target={} id={ident}", target.id));
        Ok(json!({"id": ident, "target": target.id, "created": created}))
    }

    /// `PtyHost::kill` waits for the exit, so it runs on a blocking thread.
    async fn kill_blocking(&self, name: String) -> Result<(), String> {
        let host = self.host.clone();
        tokio::task::spawn_blocking(move || {
            #[cfg(unix)]
            if let Some(proc) = host.get(&name)
                && let Some(pid) = proc.pid()
            {
                end_session(pid, proc.exit_code().is_some());
            }
            host.kill(&name)
        })
        .await.unwrap_or_else(|_| Err("kill task failed".into()))
    }

    /// Close viewers, then kill. A failed kill keeps the record (retried by the reaper).
    pub async fn delete(&self, ident: &str) -> Result<(), Refusal> {
        if !valid_console_id(ident) {
            return Err(Refusal(StatusCode::BAD_REQUEST, "bad_request", "A valid console ID is required"));
        }
        let mut consoles = self.consoles.lock().await;
        let Some(console) = consoles.get(ident) else {
            return Err(Refusal(StatusCode::NOT_FOUND, "not_found", "No such console"));
        };
        let _ = console.close.send(true);
        let target = console.target.clone();
        let result = self.kill_blocking(format!("ct-{ident}")).await;
        self.audit(format!("term.console_kill ok={} target={target} id={ident}", result.is_ok()));
        match result {
            Ok(()) => {
                consoles.remove(ident);
                Ok(())
            }
            Err(_) => Err(Refusal(StatusCode::SERVICE_UNAVAILABLE, "unavailable", "The console could not be stopped")),
        }
    }

    /// Kill dead, idle (> 12 h without a viewer) and orphan `ct-<8hex>` terminals; forget records whose
    /// terminal is gone. Same lock as create/delete.
    pub async fn reap_once(&self, now: f64) {
        let mut consoles = self.consoles.lock().await;
        for (name, info) in self.host.sessions() {
            let Some(ident) = name.strip_prefix("ct-").filter(|id| valid_console_id(id)) else { continue };
            if info.attached > 0 && !info.pane_dead {
                continue;
            }
            let reap = match consoles.get(ident) {
                None => true,
                Some(c) => info.pane_dead || now - c.last_client.max(info.client_activity) > self.idle_reap,
            };
            if reap {
                if let Some(c) = consoles.get(ident) {
                    let _ = c.close.send(true);
                }
                let ok = self.kill_blocking(name.clone()).await.is_ok();
                self.audit(format!("term.console_reap ok={ok} id={ident}"));
                if ok {
                    consoles.remove(ident);
                }
            }
        }
        consoles.retain(|id, _| self.host.get(&format!("ct-{id}")).is_some());
    }

    pub fn spawn_reaper(self: &Arc<Self>) -> tokio::task::JoinHandle<()> {
        // First health round at startup, so the phone's first `GET /targets` already has answers.
        self.refresh_health();
        let broker = Arc::downgrade(self);
        tokio::spawn(async move {
            let mut tick = tokio::time::interval(REAP_INTERVAL);
            tick.tick().await;
            loop {
                tick.tick().await;
                let Some(broker) = broker.upgrade() else { return };
                broker.reap_once(crate::cbox::pty::now()).await;
            }
        })
    }

    /// Everything a socket needs, checked and reserved before the upgrade.
    pub async fn admit(self: &Arc<Self>, query: Option<&str>) -> Result<Attach, Refusal> {
        // A chat running on the PC (`pc-…`) never gets the raw screen: 409 like its other refused
        // actions, before any terminal slot is taken.
        if computer_selector(query) {
            return Err(Refusal(StatusCode::CONFLICT, "computer_not_supported", "Not available for a chat running on the PC"));
        }
        let selector = parse_selector(query).map_err(|m| Refusal(StatusCode::BAD_REQUEST, "bad_request", m))?;
        let permit = self
            .sockets
            .clone()
            .try_acquire_owned()
            .map_err(|_| Refusal(StatusCode::TOO_MANY_REQUESTS, "too_busy", "Too many open terminals"))?;
        let not_running = Refusal(StatusCode::NOT_FOUND, "not_found", "The session is not running");
        let (name, kind, label, ident, close) = match selector {
            Selector::Console(id) => {
                let consoles = self.consoles.lock().await;
                let console = consoles
                    .get(&id)
                    .ok_or(Refusal(StatusCode::NOT_FOUND, "not_found", "No such console"))?;
                if !self.targets.iter().any(|t| t.id == console.target) {
                    return Err(Refusal(StatusCode::FORBIDDEN, "target_disabled", "That console target is disabled"));
                }
                if *console.close.borrow() {
                    return Err(not_running);
                }
                (format!("ct-{id}"), "console", console.target.clone(), id, Some(console.close.subscribe()))
            }
            Selector::Session(id) => {
                let resolver = self.resolver.lock().unwrap_or_else(|p| p.into_inner()).clone();
                let name = resolver.and_then(|r| r(&id)).ok_or(not_running)?;
                (name, "session", "cbox".to_owned(), id, None)
            }
        };
        let proc = self
            .host
            .get(&name)
            .filter(|p| p.exit_code().is_none() && p.owner == ident)
            .ok_or(Refusal(StatusCode::NOT_FOUND, "not_found", "The session is not running"))?;
        let slot = {
            let mut viewers = self.viewers.lock().unwrap_or_else(|p| p.into_inner());
            let count = viewers.entry(name.clone()).or_insert(0);
            if *count >= MAX_VIEWERS {
                return Err(Refusal(StatusCode::CONFLICT, "too_many", "At most 4 viewers per terminal"));
            }
            *count += 1;
            Slot { broker: self.clone(), name }
        };
        Ok(Attach { proc, kind, label, ident, close, _slot: slot, _permit: permit })
    }

    async fn touch(&self, ident: &str) {
        if let Some(c) = self.consoles.lock().await.get_mut(ident) {
            c.last_client = crate::cbox::pty::now();
        }
    }
}

async fn closed(rx: &mut Option<watch::Receiver<bool>>) {
    match rx {
        Some(rx) => {
            let _ = rx.wait_for(|closed| *closed).await;
        }
        None => std::future::pending().await,
    }
}

fn exit_frame(code: Option<u32>) -> Message {
    Message::Text(json!({"t": "exit", "code": code}).to_string().into())
}

fn error_frame(msg: &str) -> Message {
    Message::Text(json!({"t": "error", "msg": msg}).to_string().into())
}

#[derive(Deserialize)]
struct Control {
    t: String,
    cols: Option<i64>,
    rows: Option<i64>,
}

async fn write_input(viewer: &ViewerGuard, data: Vec<u8>) -> bool {
    let input = viewer.input();
    tokio::task::spawn_blocking(move || input.write(&data).is_ok())
        .await
        .unwrap_or(false)
}

/// A Claude box session a detaching phone tab had resized goes back to the default size (Claude's
/// dialogs are read from its screen: at phone width their footer wraps), unless another viewer is
/// still attached or someone resized it since. True if it was restored.
pub(crate) async fn restore_size(proc: &Arc<PtyProc>, sized: Option<(u16, u16)>) -> bool {
    use crate::cbox::pty::{DEFAULT_COLS, DEFAULT_ROWS};
    let Some(sized) = sized else { return false };
    if sized == (DEFAULT_COLS, DEFAULT_ROWS) || proc.viewers() > 0 || proc.size() != sized || proc.exit_code().is_some() {
        return false;
    }
    crate::cbox::pty::resize_blocking(proc, DEFAULT_COLS, DEFAULT_ROWS).await
}

/// The bridge between one socket and one terminal. Closing the socket only detaches.
pub async fn bridge(mut socket: WebSocket, mut attach: Attach, broker: Option<Arc<Broker>>) {
    let proc = attach.proc.clone();
    let started = std::time::Instant::now();
    let (repaint, mut output, viewer): (Vec<u8>, _, ViewerGuard) = proc.attach();
    let mut exit = proc.exit_watch();
    let mut bucket = TokenBucket::new(INPUT_RATE);
    let mut heartbeat = tokio::time::interval(HEARTBEAT);
    heartbeat.tick().await;
    let mut missed = 0u8;
    let mut code = None;
    // The size this socket last gave the terminal (a phone tab sizes it to the phone's width).
    let mut sized: Option<(u16, u16)> = None;
    // A Claude box session: an open PC window's size wins over this tab's (see `cbox::winsize`).
    let claim = (attach.kind == "session").then(|| proc.phone_claim());
    if socket.send(Message::Binary(repaint.into())).await.is_ok() {
        loop {
            tokio::select! {
                chunk = output.recv() => {
                    let sent = match chunk {
                        Ok(bytes) => socket.send(Message::Binary(bytes)).await,
                        Err(RecvError::Lagged(_)) => socket.send(Message::Binary(proc.repaint().into())).await,
                        Err(RecvError::Closed) => break,
                    };
                    if sent.is_err() { break; }
                }
                _ = async { let _ = exit.wait_for(Option::is_some).await; } => {
                    tokio::time::sleep(Duration::from_millis(300)).await;
                    while let Ok(bytes) = output.try_recv() {
                        if socket.send(Message::Binary(bytes)).await.is_err() { break; }
                    }
                    code = proc.exit_code().flatten();
                    let _ = socket.send(exit_frame(code)).await;
                    break;
                }
                _ = closed(&mut attach.close) => break,
                _ = heartbeat.tick() => {
                    if missed >= 2 || socket.send(Message::Ping(Vec::new().into())).await.is_err() { break; }
                    missed += 1;
                }
                message = socket.recv() => {
                    let Some(Ok(message)) = message else { break };
                    match message {
                        Message::Binary(data) => {
                            bucket.take(data.len()).await;
                            if !write_input(&viewer, data.to_vec()).await { break; }
                        }
                        Message::Text(text) => {
                            bucket.take(text.len()).await;
                            let ok = match serde_json::from_str::<Control>(text.as_str()) {
                                Ok(Control { t, cols: Some(cols), rows: Some(rows) }) if t == "resize"
                                    && (1..=1000).contains(&cols) && (1..=1000).contains(&rows) => {
                                    let asked = (cols as u16, rows as u16);
                                    match claim.as_ref().map_or(Some(asked), |c| c.resize(asked)) {
                                        Some((cols, rows)) => {
                                            let ok = crate::cbox::pty::resize_blocking(&proc, cols, rows).await;
                                            if ok {
                                                sized = Some((cols, rows));
                                            }
                                            ok
                                        }
                                        // A PC window is open: kept for when it closes (and then
                                        // restored like a size this tab gave), not an error.
                                        None => {
                                            sized = Some(asked);
                                            true
                                        }
                                    }
                                }
                                _ => false,
                            };
                            if !ok && socket.send(error_frame("bad control frame")).await.is_err() { break; }
                        }
                        Message::Pong(_) => missed = 0,
                        Message::Ping(_) => {}
                        Message::Close(_) => break,
                    }
                }
            }
        }
    }
    let _ = socket.send(Message::Close(None)).await;
    drop(viewer);
    drop(claim);
    if attach.kind == "session" {
        restore_size(&proc, sized).await;
    }
    if let Some(broker) = broker {
        if attach.kind == "console" {
            broker.touch(&attach.ident).await;
        }
        broker.audit(format!(
            "term.close kind={} target={} id={} rc={code:?} duration_s={:.1}",
            attach.kind,
            attach.label,
            attach.ident,
            started.elapsed().as_secs_f64()
        ));
    }
}

// ------------------------------------------------------------------ routes

#[derive(Deserialize)]
struct CreateBody {
    target: Option<String>,
}

async fn targets(State(broker): State<Arc<Broker>>) -> Response {
    Json(json!({"targets": broker.targets_checked().await})).into_response()
}

async fn list_consoles(State(broker): State<Arc<Broker>>) -> Response {
    Json(json!({"consoles": broker.consoles().await})).into_response()
}

async fn create_console(State(broker): State<Arc<Broker>>, body: axum::body::Bytes) -> Response {
    let Ok(body) = serde_json::from_slice::<CreateBody>(&body) else {
        return api_error(StatusCode::BAD_REQUEST, "bad_request", "A JSON object is required");
    };
    match broker.create(body.target.as_deref()).await {
        Ok(console) => (StatusCode::CREATED, Json(json!({"console": console}))).into_response(),
        Err(refusal) => refusal.into_response(),
    }
}

async fn delete_console(State(broker): State<Arc<Broker>>, UrlPath(id): UrlPath<String>) -> Response {
    match broker.delete(&id).await {
        Ok(()) => Json(json!({"ok": true})).into_response(),
        Err(refusal) => refusal.into_response(),
    }
}

async fn websocket(State(broker): State<Arc<Broker>>, RawQuery(query): RawQuery, upgrade: WebSocketUpgrade) -> Response {
    let attach = match broker.admit(query.as_deref()).await {
        Ok(attach) => attach,
        Err(refusal) => return refusal.into_response(),
    };
    broker.audit(format!("term.open kind={} target={} id={}", attach.kind, attach.label, attach.ident));
    let owner = broker.clone();
    upgrade
        .max_message_size(MAX_FRAME)
        .max_frame_size(MAX_FRAME)
        .on_upgrade(move |socket| bridge(socket, attach, Some(owner)))
}

/// `/api/term/*` routes. `enabled = false` → no routes at all (404). Mount inside the bearer layer.
pub fn router<S: Clone + Send + Sync + 'static>(broker: Arc<Broker>, enabled: bool) -> Router<S> {
    if !enabled {
        return Router::new();
    }
    Router::new()
        .route("/api/term/targets", get(targets))
        .route("/api/term/consoles", get(list_consoles).post(create_console))
        .route("/api/term/consoles/{id}", delete(delete_console))
        .route("/api/term/ws", get(websocket))
        .with_state(broker)
}

#[cfg(test)]
mod tests {
    use super::*;
    use axum::http::header;

    fn quiet() -> Logger {
        Arc::new(|_| {})
    }

    #[cfg(unix)]
    fn test_targets() -> Vec<Target> {
        let t = |id: &str| Target { id: id.into(), name: id.into(), argv: vec!["cat".into()], probe: None };
        vec![t("laptop"), t("pi"), t("pc")]
    }
    #[cfg(windows)]
    fn test_targets() -> Vec<Target> {
        let t = |id: &str| Target { id: id.into(), name: id.into(), argv: vec!["cmd.exe".into(), "/q".into()], probe: None };
        vec![t("laptop"), t("pi"), t("pc")]
    }

    fn broker(targets: Vec<Target>) -> Arc<Broker> {
        Broker::new(PtyHost::new(), targets, std::env::temp_dir(), quiet())
    }

    #[test]
    fn ids_and_selectors() {
        assert!(valid_console_id("0a1b2c3d"));
        assert!(!valid_console_id("0A1B2C3D"));
        assert!(valid_session_id("0b1c2d3e-aaaa-4bbb-8ccc-0123456789ab"));
        assert!(!valid_session_id("0b1c2d3e"));
        assert!(!valid_session_id("0b1c2d3e-aaaa-4bbb-8ccc-0123456789aX"));
        assert_eq!(parse_selector(Some("console=0a1b2c3d")), Ok(Selector::Console("0a1b2c3d".into())));
        let sid = "0b1c2d3e-aaaa-4bbb-8ccc-0123456789ab";
        assert_eq!(parse_selector(Some(&format!("session={sid}"))), Ok(Selector::Session(sid.into())));
        for bad in [
            None,
            Some(""),
            Some("console=0a1b2c3d&console=0a1b2c3d"),
            Some("console=0a1b2c3d&token=x"),
            Some("session=0b1c2d3e"),
            Some("session=cb-0b1c2d3e"),
            Some("token=abc"),
            Some(&format!("session={sid}&console=0a1b2c3d")),
        ] {
            assert!(parse_selector(bad).is_err(), "{bad:?}");
        }
    }

    #[test]
    fn targets_are_fixed_and_settings_only_rename_or_disable() {
        let base = default_targets(Path::new(r"C:\Windows"), None);
        for (target, dest) in [(&base[0], "user@laptop"), (&base[1], "pi@raspberrypi")] {
            let argv = &target.argv;
            assert!(argv[0].ends_with(r"OpenSSH\ssh.exe"));
            assert_eq!(&argv[1..3], ["-F", "none"], "no ssh_config can redirect it");
            for pin in ["ProxyCommand=none", "ProxyJump=none", "StrictHostKeyChecking=yes", "Port=22"] {
                let at = argv.iter().position(|a| a == pin).unwrap_or_else(|| panic!("{pin}"));
                assert_eq!(argv[at - 1], "-o");
            }
            assert_eq!(argv[argv.len() - 2..], ["-tt", dest], "destination is last, user@IP");
        }
        assert!(base[2].argv[0].ends_with("powershell.exe"));
        assert!(base.iter().all(|t| !t.argv.join(" ").contains("guest-arch")));
        let s: TermSettings = serde_json::from_value(json!({"targets": {"pi": {"enabled": false}, "pc": {"name": "PC"}}})).unwrap();
        let out = apply_settings(base.clone(), &s).unwrap();
        assert_eq!(out.iter().map(|t| t.id.as_str()).collect::<Vec<_>>(), ["laptop", "pc"]);
        assert_eq!(out[1].name, "PC");
        let s: TermSettings = serde_json::from_value(json!({"targets": {"guest-arch": {}}})).unwrap();
        assert!(apply_settings(base.clone(), &s).is_err());
        assert!(serde_json::from_value::<TermSettings>(json!({"targets": {"pc": {"argv": ["cmd"]}}})).is_ok_and(|s| apply_settings(base.clone(), &s).is_ok()));
        assert!(serde_json::from_value::<TermSettings>(json!({"argv": 1})).is_err());
        assert!(TermSettings::default().enabled);
    }

    #[test]
    fn ssh_targets_carry_a_batch_mode_probe_with_the_same_pinning() {
        let base = default_targets(Path::new(r"C:\Windows"), None);
        for (target, dest) in [(&base[0], "user@laptop"), (&base[1], "pi@raspberrypi")] {
            let probe = target.probe.as_ref().expect("ssh targets are probed");
            assert_eq!(probe[0], target.argv[0]);
            assert_eq!(&probe[1..1 + SSH_PINNING.len()], SSH_PINNING.map(String::from));
            assert!(probe.windows(2).any(|w| w == ["-o", "BatchMode=yes"]), "never prompts");
            assert!(!probe.contains(&"-tt".to_string()));
            assert_eq!(probe[probe.len() - 2..], [dest, "exit"]);
        }
        assert_eq!(base[2].probe, None, "pc's own shell needs no network");
    }

    #[test]
    fn probe_results_become_short_per_target_reasons() {
        assert_eq!(classify_probe("pi", Some(0), "warning: whatever"), Health::ok());
        let unknown = "No ED25519 host key is known for raspberrypi and you have requested strict checking.\r\nHost key verification failed.\r\n";
        assert_eq!(classify_probe("pi", Some(255), unknown).status, "hostkey");
        let changed = "@@@ WARNING: REMOTE HOST IDENTIFICATION HAS CHANGED! @@@\nHost key verification failed.";
        let h = classify_probe("pi", Some(255), changed);
        assert_eq!(h.status, "hostkey");
        assert!(h.message.unwrap().contains("changed"));
        let denied = classify_probe("laptop", Some(255), "user@laptop: Permission denied (publickey,password).");
        assert_eq!(denied, Health::bad("auth", "laptop refused this PC's SSH key.".into()));
        for err in ["ssh: connect to host raspberrypi port 22: Connection timed out", "ssh: connect to host x port 22: Connection refused"] {
            assert_eq!(classify_probe("pi", Some(255), err).status, "unreachable", "{err}");
        }
        assert_eq!(classify_probe("pi", None, "").status, "unreachable", "killed after the timeout");
        let other = classify_probe("pi", Some(1), "line one\n  kex_exchange_identification: read: odd  \n\n");
        assert_eq!(other.status, "error");
        assert_eq!(other.message.as_deref(), Some("SSH to pi failed: kex_exchange_identification: read: odd"));
    }

    #[tokio::test]
    async fn missing_probe_binary_reports_missing() {
        let mut t = test_targets().remove(0);
        t.probe = Some(vec!["/nonexistent/ssh-for-home-hub-test".into(), "x".into()]);
        assert_eq!(run_probe(t).await.status, "missing");
        assert_eq!(run_probe(test_targets().remove(0)).await, Health::ok(), "no probe = ready");
    }

    #[tokio::test]
    async fn targets_report_health_and_cache_it() {
        let b = broker(test_targets());
        let calls = Arc::new(AtomicU64::new(0));
        let counter = calls.clone();
        b.set_prober(Arc::new(move |t: Target| {
            counter.fetch_add(1, Ordering::SeqCst);
            Box::pin(async move {
                match t.id.as_str() {
                    "laptop" => classify_probe(&t.name, Some(255), "Permission denied (publickey)."),
                    "pi" => {
                        tokio::time::sleep(Duration::from_millis(50)).await;
                        classify_probe(&t.name, None, "")
                    }
                    _ => Health::ok(),
                }
            })
        }));
        // Before any probe: listed, status checking.
        assert!(b.targets().iter().all(|t| t["status"] == "checking" && t["message"].is_null()));
        let addr = testkit::serve(router(b.clone(), true)).await;
        let (status, body) = testkit::http(addr, "GET", "/api/term/targets", "").await;
        assert_eq!(status, 200, "{body}");
        let v: Value = serde_json::from_str(&body).unwrap();
        let by = |id: &str| v["targets"].as_array().unwrap().iter().find(|t| t["id"] == id).unwrap().clone();
        assert_eq!(by("laptop")["status"], "auth");
        assert_eq!(by("laptop")["message"], "laptop refused this PC's SSH key.");
        assert_eq!(by("pi")["status"], "unreachable");
        assert_eq!(by("pc")["status"], "ok");
        assert!(by("pc")["message"].is_null());
        assert_eq!(calls.load(Ordering::SeqCst), 3);
        // Fresh results are reused, not re-probed on every poll.
        testkit::http(addr, "GET", "/api/term/targets", "").await;
        tokio::time::sleep(Duration::from_millis(100)).await;
        assert_eq!(calls.load(Ordering::SeqCst), 3);
        // Past the failure TTL: the next poll answers at once from cache and re-probes in the background,
        // only the two failed targets: pc's ok result is still inside its own (longer) TTL.
        for (_, at) in b.health.lock().unwrap().values_mut() {
            *at -= HEALTH_BAD_TTL;
        }
        let comp_at = b.health_of("pc").unwrap().1;
        let (status, body) = testkit::http(addr, "GET", "/api/term/targets", "").await;
        assert_eq!(status, 200);
        assert!(body.contains("\"auth\""), "{body}");
        tokio::time::sleep(Duration::from_millis(200)).await;
        assert_eq!(calls.load(Ordering::SeqCst), 5);
        assert_eq!(b.health_of("pc").unwrap().1, comp_at, "a fresh target is not re-probed");
        // An offline pi alone keeps failing: each round re-probes only pi (laptop's is fresh again).
        b.health.lock().unwrap().get_mut("pi").unwrap().1 -= HEALTH_BAD_TTL;
        testkit::http(addr, "GET", "/api/term/targets", "").await;
        tokio::time::sleep(Duration::from_millis(200)).await;
        assert_eq!(calls.load(Ordering::SeqCst), 6);
    }

    #[tokio::test]
    async fn token_bucket_limits_rate() {
        let mut bucket = TokenBucket::new(10_000.0);
        let start = tokio::time::Instant::now();
        bucket.take(10_000).await;
        assert!(start.elapsed() < Duration::from_millis(50));
        bucket.take(3_000).await;
        assert!(start.elapsed() >= Duration::from_millis(280));
    }

    #[tokio::test]
    async fn create_list_cap_delete_and_reap() {
        let b = broker(test_targets());
        assert_eq!(b.create(Some("guest-arch")).await.unwrap_err().1, "unknown_target");
        assert_eq!(b.create(None).await.unwrap_err().1, "unknown_target");
        let mut ids = Vec::new();
        for _ in 0..MAX_CONSOLES {
            ids.push(b.create(Some("pc")).await.unwrap()["id"].as_str().unwrap().to_owned());
        }
        assert_eq!(b.create(Some("pc")).await.unwrap_err().1, "too_many");
        assert_eq!(b.consoles().await.len(), MAX_CONSOLES);
        b.delete(&ids[0]).await.unwrap();
        assert_eq!(b.delete(&ids[0]).await.unwrap_err().1, "not_found");
        assert_eq!(b.delete("../x").await.unwrap_err().1, "bad_request");
        // An orphan ct-* (no record) counts toward the cap and gets reaped.
        b.host.spawn("ct-0000beef", "0000beef", Spawn::new(test_targets()[0].argv.clone(), std::env::temp_dir())).unwrap();
        assert_eq!(b.create(Some("pc")).await.unwrap_err().1, "too_many");
        b.reap_once(crate::cbox::pty::now()).await;
        assert!(b.host.get("ct-0000beef").is_none());
        assert_eq!(b.consoles().await.len(), MAX_CONSOLES - 1);
        // Idle > 12 h without a viewer: reaped.
        b.reap_once(crate::cbox::pty::now() + IDLE_REAP + 60.0).await;
        assert!(b.consoles().await.is_empty());
        assert_eq!(b.host.count_prefix("ct-"), 0);
    }

    #[tokio::test]
    async fn admit_checks_selector_target_owner_and_slots() {
        let b = broker(test_targets());
        let id = b.create(Some("pi")).await.unwrap()["id"].as_str().unwrap().to_owned();
        let q = format!("console={id}");
        let mut held = Vec::new();
        for _ in 0..MAX_VIEWERS {
            held.push(b.admit(Some(&q)).await.unwrap());
        }
        assert_eq!(b.admit(Some(&q)).await.err().unwrap().1, "too_many");
        held.pop();
        let again = b.admit(Some(&q)).await.unwrap();
        assert_eq!(again.kind, "console");
        drop(again);
        drop(held);
        assert!(b.viewers.lock().unwrap().is_empty());
        assert_eq!(b.admit(Some("console=ffffffff")).await.err().unwrap().1, "not_found");
        assert_eq!(b.admit(Some(&format!("{q}&token=t"))).await.err().unwrap().1, "bad_request");
        // A PC chat: 409 computer_not_supported (not 400), and no terminal slot taken.
        let pc = b.admit(Some("session=pc-92fbf4a6-4538-45f2-8b0f-23d031b0ea06")).await.err().unwrap();
        assert_eq!((pc.0, pc.1), (StatusCode::CONFLICT, "computer_not_supported"));
        assert_eq!(b.sockets.available_permits(), MAX_SOCKETS, "no slot reserved");
        // Disabled target: no attach, delete still works.
        let mut disabled = broker(test_targets().into_iter().filter(|t| t.id != "pi").collect());
        Arc::get_mut(&mut disabled).unwrap().host = b.host.clone();
        {
            let src = b.consoles.lock().await;
            let c = &src[&id];
            let (close, _) = watch::channel(false);
            disabled.consoles.lock().await.insert(id.clone(), Console { target: c.target.clone(), created: c.created, last_client: c.created, close });
        }
        assert_eq!(disabled.admit(Some(&q)).await.err().unwrap().1, "target_disabled");
        disabled.delete(&id).await.unwrap();
        // Sessions resolve only through the registry resolver, and the owner must match exactly.
        let sid = "0b1c2d3e-aaaa-4bbb-8ccc-0123456789ab";
        let other = "0b1c2d3e-ffff-4bbb-8ccc-0123456789ab";
        let sq = |s: &str| format!("session={s}");
        assert_eq!(b.admit(Some(&sq(sid))).await.err().unwrap().1, "not_found");
        b.host.spawn("cb-0b1c2d3e", sid, Spawn::new(test_targets()[0].argv.clone(), std::env::temp_dir())).unwrap();
        b.set_resolver(Arc::new(|s: &str| Some(format!("cb-{}", &s[..8]))));
        assert_eq!(b.admit(Some(&sq(sid))).await.unwrap().kind, "session");
        assert_eq!(b.admit(Some(&sq(other))).await.err().unwrap().1, "not_found");
        b.host.kill_all();
    }

    /// FIX6 P2-D: a phone tab that sized a Claude box session to its width gives the default
    /// size back when it detaches (Claude's dialogs are read off the screen), unless another
    /// viewer is still on it or someone resized it since.
    #[cfg(unix)]
    #[tokio::test]
    async fn a_detaching_phone_tab_restores_the_default_size() {
        use crate::cbox::pty::{DEFAULT_COLS, DEFAULT_ROWS};
        let host = PtyHost::new();
        let proc = host.spawn("cb-0b1c2d3e", "0b1c2d3e-aaaa-4bbb-8ccc-0123456789ab",
            Spawn::new(test_targets()[0].argv.clone(), std::env::temp_dir())).unwrap();
        assert!(crate::cbox::pty::resize_blocking(&proc, 40, 20).await);
        assert!(!restore_size(&proc, None).await, "this tab never resized it");
        let (_repaint, _rx, viewer) = proc.attach();
        assert!(!restore_size(&proc, Some((40, 20))).await, "another viewer is still on it");
        drop(viewer);
        assert!(!restore_size(&proc, Some((50, 20))).await, "resized by someone else since");
        assert_eq!(proc.size(), (40, 20));
        assert!(restore_size(&proc, Some((40, 20))).await);
        assert_eq!(proc.size(), (DEFAULT_COLS, DEFAULT_ROWS));
        host.kill_all();
    }

    #[tokio::test]
    async fn bearer_is_required_on_every_term_path_including_the_upgrade() {
        // The production middleware: query tokens are accepted only on the Control paths.
        let ws = |uri: &str| {
            let mut headers = axum::http::HeaderMap::new();
            headers.insert(header::UPGRADE, "websocket".parse().unwrap());
            crate::protocol::authorized(&headers, &uri.parse().unwrap(), "secret")
        };
        assert!(!ws("/api/term/ws?token=secret"));
        assert!(!ws("/api/term/ws?console=0a1b2c3d&token=secret"));
        assert!(ws("/api/control/input?token=secret"));
        // Disabled → every path 404.
        let addr = testkit::serve(router(broker(test_targets()), false)).await;
        assert_eq!(testkit::http(addr, "GET", "/api/term/targets", "").await.0, 404);
        let addr = testkit::serve(router(broker(test_targets()), true)).await;
        let (status, body) = testkit::http(addr, "GET", "/api/term/targets", "").await;
        assert_eq!(status, 200, "{body}");
        assert!(body.contains("\"laptop\""));
        assert_eq!(testkit::http(addr, "POST", "/api/term/consoles", "{\"target\":\"guest-arch\"}").await.0, 400);
        assert_eq!(testkit::http(addr, "GET", "/api/term/ws?console=0a1b2c3d&token=x", "").await.0, 400);
    }

    /// 1.8.2 (feedback: "a small window on the top left and there's still prompt on the bottom"): while
    /// a PC window is open on a Claude box session, the phone's raw screen never resizes it; its
    /// size comes back once the PC window closes, and the default once the phone tab leaves too.
    #[cfg(unix)]
    #[tokio::test(flavor = "multi_thread", worker_threads = 2)]
    async fn a_phone_tab_never_shrinks_an_open_pc_window() {
        use crate::cbox::pty::{DEFAULT_COLS, DEFAULT_ROWS, Spawn};
        let b = broker(test_targets());
        let sid = "0b1c2d3e-aaaa-4bbb-8ccc-0123456789ab";
        let proc = b.host.spawn("cb-0b1c2d3e", sid, Spawn::new(vec!["sh".into(), "-c".into(), "stty -echo; exec cat".into()], std::env::temp_dir())).unwrap();
        b.set_resolver(Arc::new(|id: &str| (id == "0b1c2d3e-aaaa-4bbb-8ccc-0123456789ab").then(|| "cb-0b1c2d3e".to_owned())));
        let addr = testkit::serve(router(b.clone(), true)).await;
        let mut ws = testkit::Ws::connect(addr, &format!("/api/term/ws?session={sid}")).await.unwrap();
        assert_eq!(ws.recv().await.expect("repaint").0, 2);
        let size_is = |want: (u16, u16)| {
            let proc = proc.clone();
            async move {
                for _ in 0..150 {
                    if proc.size() == want { return true; }
                    tokio::time::sleep(Duration::from_millis(20)).await;
                }
                false
            }
        };
        ws.send(1, br#"{"t":"resize","cols":50,"rows":30}"#).await;
        assert!(size_is((50, 30)).await, "no PC window: the phone sizes it: {:?}", proc.size());
        // The PC window opens at its pane's size (what serve_conn does on its hello).
        let (desk, (cols, rows)) = proc.desk_claim((211, 49));
        assert!(crate::cbox::pty::resize_blocking(&proc, cols, rows).await);
        let (_, _, pc_viewer) = proc.attach();
        // The phone's raw screen (re)attaches or turns: no resize, no error frame.
        ws.send(1, br#"{"t":"resize","cols":48,"rows":28}"#).await;
        ws.send(2, b"k2size\n").await;
        let mut seen = String::new();
        while !seen.contains("k2size") {
            let (op, data) = tokio::time::timeout(Duration::from_secs(5), ws.recv()).await.expect("echo").expect("open");
            assert!(!(op == 1 && String::from_utf8_lossy(&data).contains("bad control frame")), "the phone was told off");
            seen.push_str(&String::from_utf8_lossy(&data));
        }
        assert_eq!(proc.size(), (211, 49), "the PC window keeps its size");
        // The PC window closes: the phone's latest size comes back.
        drop(pc_viewer);
        drop(desk);
        assert!(size_is((48, 28)).await, "the phone takes it back: {:?}", proc.size());
        // The phone leaves too: the default size, as before.
        drop(ws);
        assert!(size_is((DEFAULT_COLS, DEFAULT_ROWS)).await, "default once nobody views it: {:?}", proc.size());
        b.host.kill_all();
    }

    #[tokio::test(flavor = "multi_thread", worker_threads = 2)]
    async fn websocket_round_trip_resize_errors_and_delete_closes() {
        let b = broker(test_targets());
        let addr = testkit::serve(router(b.clone(), true)).await;
        let (status, body) = testkit::http(addr, "POST", "/api/term/consoles", "{\"target\":\"pc\"}").await;
        assert_eq!(status, 201, "{body}");
        let id = serde_json::from_str::<Value>(&body).unwrap()["console"]["id"].as_str().unwrap().to_owned();
        let (status, body) = testkit::http(addr, "GET", "/api/term/consoles", "").await;
        assert_eq!(status, 200);
        assert!(body.contains(&id));
        let mut ws = testkit::Ws::connect(addr, &format!("/api/term/ws?console={id}")).await.unwrap();
        let (op, _) = ws.recv().await.expect("repaint");
        assert_eq!(op, 2);
        ws.send(1, br#"{"t":"resize","cols":100,"rows":30}"#).await;
        ws.send(1, br#"{"t":"nope"}"#).await;
        ws.send(2, b"echo k2ws\r").await;
        let mut text = String::new();
        let mut saw_error = false;
        while !(saw_error && text.contains("k2ws")) {
            let Some((op, data)) = ws.recv().await else { break };
            if op == 1 && String::from_utf8_lossy(&data).contains("bad control frame") {
                saw_error = true;
            }
            if op == 2 {
                text.push_str(&String::from_utf8_lossy(&data));
            }
        }
        assert!(saw_error, "no error frame");
        assert!(text.contains("k2ws"), "no echo: {text:?}");
        assert_eq!(b.viewers.lock().unwrap().values().sum::<usize>(), 1);
        // Delete closes the socket and frees the slot.
        assert_eq!(testkit::http(addr, "DELETE", &format!("/api/term/consoles/{id}"), "").await.0, 200);
        let mut closed = false;
        for _ in 0..50 {
            match ws.recv().await {
                None => { closed = true; break; }
                Some((8, _)) => { closed = true; break; }
                Some(_) => {}
            }
        }
        assert!(closed);
        for _ in 0..100 {
            if b.viewers.lock().unwrap().is_empty() { break; }
            tokio::time::sleep(Duration::from_millis(20)).await;
        }
        assert!(b.viewers.lock().unwrap().is_empty(), "slot leaked");
        let refused = testkit::Ws::connect(addr, &format!("/api/term/ws?console={id}")).await.err().unwrap();
        assert!(refused.starts_with("HTTP/1.1 404"), "{refused}");
    }
}

/// Minimal HTTP/WebSocket client for route tests (no extra crates).
#[cfg(test)]
pub mod testkit {
    use axum::Router;
    use std::net::SocketAddr;
    use std::time::Duration;
    use tokio::io::{AsyncReadExt, AsyncWriteExt};
    use tokio::net::{TcpListener, TcpStream};

    pub async fn serve(app: Router) -> SocketAddr {
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap();
        tokio::spawn(async move { axum::serve(listener, app).await.unwrap() });
        addr
    }

    pub async fn http(addr: SocketAddr, method: &str, path: &str, body: &str) -> (u16, String) {
        let mut stream = TcpStream::connect(addr).await.unwrap();
        let req = format!(
            "{method} {path} HTTP/1.1\r\nHost: x\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{body}",
            body.len()
        );
        stream.write_all(req.as_bytes()).await.unwrap();
        let mut raw = Vec::new();
        let _ = tokio::time::timeout(Duration::from_secs(10), stream.read_to_end(&mut raw)).await;
        let text = String::from_utf8_lossy(&raw).into_owned();
        let status = text.split(' ').nth(1).and_then(|s| s.parse().ok()).unwrap_or(0);
        let body = text.split_once("\r\n\r\n").map(|(_, b)| b.to_owned()).unwrap_or_default();
        (status, body)
    }

    /// Read the head of a streaming response, then up to `wait` of its body.
    pub async fn stream(addr: SocketAddr, path: &str, wait: Duration) -> (u16, String) {
        let mut stream = TcpStream::connect(addr).await.unwrap();
        let req = format!("GET {path} HTTP/1.1\r\nHost: x\r\n\r\n");
        stream.write_all(req.as_bytes()).await.unwrap();
        let mut raw = Vec::new();
        let deadline = tokio::time::Instant::now() + wait;
        let mut buf = [0u8; 4096];
        while let Ok(Ok(n)) = tokio::time::timeout_at(deadline, stream.read(&mut buf)).await {
            if n == 0 { break; }
            raw.extend_from_slice(&buf[..n]);
        }
        let text = String::from_utf8_lossy(&raw).into_owned();
        let status = text.split(' ').nth(1).and_then(|s| s.parse().ok()).unwrap_or(0);
        (status, text)
    }

    pub struct Ws {
        stream: TcpStream,
        buf: Vec<u8>,
    }

    impl Ws {
        pub async fn connect(addr: SocketAddr, path: &str) -> Result<Ws, String> {
            let mut stream = TcpStream::connect(addr).await.unwrap();
            let req = format!(
                "GET {path} HTTP/1.1\r\nHost: x\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Version: 13\r\nSec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\n\r\n"
            );
            stream.write_all(req.as_bytes()).await.unwrap();
            let mut buf = Vec::new();
            let mut chunk = [0u8; 4096];
            loop {
                let n = tokio::time::timeout(Duration::from_secs(10), stream.read(&mut chunk))
                    .await
                    .map_err(|_| "timeout".to_owned())?
                    .map_err(|e| e.to_string())?;
                if n == 0 { return Err(String::from_utf8_lossy(&buf).into_owned()); }
                buf.extend_from_slice(&chunk[..n]);
                if let Some(end) = buf.windows(4).position(|w| w == b"\r\n\r\n") {
                    let head = String::from_utf8_lossy(&buf[..end]).into_owned();
                    if !head.starts_with("HTTP/1.1 101") { return Err(head); }
                    let rest = buf[end + 4..].to_vec();
                    return Ok(Ws { stream, buf: rest });
                }
            }
        }

        pub async fn send(&mut self, opcode: u8, data: &[u8]) {
            let mut frame = vec![0x80 | opcode];
            let mask = [1u8, 2, 3, 4];
            match data.len() {
                n if n < 126 => frame.push(0x80 | n as u8),
                n if n < 65536 => { frame.push(0x80 | 126); frame.extend_from_slice(&(n as u16).to_be_bytes()); }
                n => { frame.push(0x80 | 127); frame.extend_from_slice(&(n as u64).to_be_bytes()); }
            }
            frame.extend_from_slice(&mask);
            frame.extend(data.iter().enumerate().map(|(i, b)| b ^ mask[i % 4]));
            let _ = self.stream.write_all(&frame).await;
        }

        /// Next data/close frame (pings answered); None on EOF or 5 s of silence.
        pub async fn recv(&mut self) -> Option<(u8, Vec<u8>)> {
            loop {
                if let Some((op, payload, used)) = parse(&self.buf) {
                    self.buf.drain(..used);
                    if op == 9 { self.send(10, &payload).await; continue; }
                    return Some((op, payload));
                }
                let mut chunk = [0u8; 8192];
                let n = tokio::time::timeout(Duration::from_secs(5), self.stream.read(&mut chunk)).await.ok()?.ok()?;
                if n == 0 { return None; }
                self.buf.extend_from_slice(&chunk[..n]);
            }
        }
    }

    fn parse(buf: &[u8]) -> Option<(u8, Vec<u8>, usize)> {
        if buf.len() < 2 { return None; }
        let op = buf[0] & 0x0f;
        let (len, mut at) = match buf[1] & 0x7f {
            126 => (u16::from_be_bytes([*buf.get(2)?, *buf.get(3)?]) as usize, 4),
            127 => (u64::from_be_bytes(buf.get(2..10)?.try_into().ok()?) as usize, 10),
            n => (n as usize, 2),
        };
        if buf[1] & 0x80 != 0 { at += 4; }
        let payload = buf.get(at..at + len)?.to_vec();
        Some((op, payload, at + len))
    }
}
