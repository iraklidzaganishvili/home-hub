//! Which monitor of the live Hyprland session the phone sees and controls, and how the agent finds
//! that session. The agent is a systemd user unit that starts before login, so nothing here trusts
//! its own environment: the session is looked up at every call.
//!
//! `HOME_HUB_SESSION="XDG_RUNTIME_DIR=…,WAYLAND_DISPLAY=…,SWAYSOCK=…"` points everything at another
//! compositor (the headless sway of `scripts/arch-input-check.py`) and makes power actions dry runs.

use std::{
    io::{Read, Write},
    os::unix::net::UnixStream,
    path::{Path, PathBuf},
    sync::{Mutex, OnceLock},
    time::Duration,
};

use axum::{Json, Router, http::StatusCode, routing::get};
use serde_json::{Value, json};
use tokio::sync::watch as channel;

use crate::files;

/// One monitor of the running Hyprland session, in the compositor's logical layout.
#[derive(Clone, Debug, PartialEq, serde::Serialize)]
pub struct Target {
    pub name: String,
    pub x: i32,
    pub y: i32,
    pub width: u32,
    pub height: u32,
    pub scale: f64,
    pub refresh: f64,
    pub focused: bool,
}

/// What the input socket needs besides the shown monitor.
#[derive(Clone, Debug, PartialEq)]
pub struct View {
    pub target: Target,
    /// Bounding box of every monitor: absolute motion is sent relative to it.
    pub layout: Area,
    /// the user chose this monitor, so the phone's cursor stays on it.
    pub pinned: bool,
    /// Counts his choices: another monitor with the same count was not his doing.
    pub choice: u64,
}

#[derive(Clone, Copy, Debug, PartialEq)]
pub struct Area {
    pub x: i32,
    pub y: i32,
    pub width: u32,
    pub height: u32,
}

const SESSION_VAR: &str = "HOME_HUB_SESSION";
const IPC_TIMEOUT: Duration = Duration::from_secs(1);
const POLL: Duration = Duration::from_secs(1);

/// The chosen monitor (None = follow the default), and how many times one was chosen.
static CHOSEN: Mutex<(Option<String>, u64)> = Mutex::new((None, 0));

fn chosen() -> (Option<String>, u64) {
    CHOSEN.lock().unwrap_or_else(|e| e.into_inner()).clone()
}

// ------------------------------------------------------------------ session

/// The agent is pointed at a test compositor, not at the user's desktop.
pub fn test_session() -> bool {
    std::env::var_os(SESSION_VAR).is_some()
}

/// Env of the live graphical session (WAYLAND_DISPLAY, HYPRLAND_INSTANCE_SIGNATURE, XDG_RUNTIME_DIR), found at call time: the agent is a systemd user unit that starts at boot, before login, so its own env may lack them or be stale after a re-login.
pub fn session_env() -> Result<Vec<(String, String)>, String> {
    if let Ok(raw) = std::env::var(SESSION_VAR) {
        return Ok(raw.split(',').filter_map(|pair| pair.split_once('=')).map(|(k, v)| (k.trim().to_owned(), v.trim().to_owned())).collect());
    }
    let runtime = match std::env::var("XDG_RUNTIME_DIR") {
        Ok(dir) if !dir.is_empty() => dir,
        _ => format!("/run/user/{}", unsafe { libc::getuid() }),
    };
    // Every past Hyprland leaves its instance dir behind; hyprland.lock (pid, display) is the live one's.
    let live = std::fs::read_dir(Path::new(&runtime).join("hypr"))
        .into_iter()
        .flatten()
        .flatten()
        .filter_map(|entry| {
            let lock = entry.path().join("hyprland.lock");
            let text = std::fs::read_to_string(&lock).ok()?;
            let mut lines = text.lines().map(str::trim);
            let pid: u32 = lines.next()?.parse().ok()?;
            let display = lines.next().filter(|d| !d.is_empty())?.to_owned();
            let comm = std::fs::read_to_string(format!("/proc/{pid}/comm")).ok()?;
            let started = std::fs::metadata(&lock).ok()?.modified().ok()?;
            comm.trim().to_lowercase().starts_with("hyprland").then(|| (started, entry.file_name().to_string_lossy().into_owned(), display))
        })
        .max();
    let (_, signature, display) = live.ok_or("no Hyprland session is running")?;
    Ok(vec![
        ("XDG_RUNTIME_DIR".to_owned(), runtime),
        ("WAYLAND_DISPLAY".to_owned(), display),
        ("HYPRLAND_INSTANCE_SIGNATURE".to_owned(), signature),
    ])
}

fn var<'a>(env: &'a [(String, String)], name: &str) -> Option<&'a str> {
    env.iter().find(|(k, _)| k == name).map(|(_, v)| v.as_str())
}

/// The session's Wayland socket.
pub fn wayland_socket() -> Result<PathBuf, String> {
    let env = session_env()?;
    let display = var(&env, "WAYLAND_DISPLAY").ok_or("the session has no WAYLAND_DISPLAY")?;
    // `join` keeps an absolute WAYLAND_DISPLAY as it is.
    Ok(Path::new(var(&env, "XDG_RUNTIME_DIR").unwrap_or_default()).join(display))
}

fn connect(path: &Path) -> Result<UnixStream, String> {
    let io = |e: std::io::Error| format!("{}: {e}", path.display());
    let stream = UnixStream::connect(path).map_err(io)?;
    stream.set_read_timeout(Some(IPC_TIMEOUT)).map_err(io)?;
    stream.set_write_timeout(Some(IPC_TIMEOUT)).map_err(io)?;
    Ok(stream)
}

/// One Hyprland request (what `hyprctl` sends): `j/monitors`, `/dispatch …`. Blocking, about a millisecond.
fn hyprland(env: &[(String, String)], request: &str) -> Result<String, String> {
    let signature = var(env, "HYPRLAND_INSTANCE_SIGNATURE").ok_or("not a Hyprland session")?;
    let path = Path::new(var(env, "XDG_RUNTIME_DIR").unwrap_or_default()).join("hypr").join(signature).join(".socket.sock");
    let mut stream = connect(&path)?;
    let mut reply = String::new();
    stream.write_all(request.as_bytes()).and_then(|()| stream.read_to_string(&mut reply)).map_err(|e| format!("Hyprland: {e}"))?;
    Ok(reply)
}

/// Sway's `get_outputs`: only for the headless test session.
fn sway_outputs(socket: &str) -> Result<Value, String> {
    let io = |e: std::io::Error| format!("sway: {e}");
    let mut stream = connect(Path::new(socket))?;
    let mut request = b"i3-ipc".to_vec();
    request.extend(0u32.to_ne_bytes());
    request.extend(3u32.to_ne_bytes());
    stream.write_all(&request).map_err(io)?;
    let mut header = [0u8; 14];
    stream.read_exact(&mut header).map_err(io)?;
    let mut body = vec![0; u32::from_ne_bytes([header[6], header[7], header[8], header[9]]) as usize];
    stream.read_exact(&mut body).map_err(io)?;
    serde_json::from_slice(&body).map_err(|e| format!("sway: {e}"))
}

// ------------------------------------------------------------------ monitors

/// `hyprctl monitors -j`. Hyprland gives the mode in pixels; the layout uses it divided by the scale, turned for a rotated monitor.
fn from_hyprland(monitors: &Value) -> Vec<Target> {
    let mut out: Vec<Target> = monitors
        .as_array()
        .into_iter()
        .flatten()
        .filter(|m| m["disabled"] != true && m["mirrorOf"].as_str().is_none_or(|of| of == "none"))
        .filter_map(|m| {
            let scale = m["scale"].as_f64().filter(|s| *s > 0.0).unwrap_or(1.0);
            let (mut width, mut height) = (m["width"].as_f64()?, m["height"].as_f64()?);
            if m["transform"].as_i64().unwrap_or(0) % 2 == 1 {
                (width, height) = (height, width);
            }
            Some(Target {
                name: m["name"].as_str()?.to_owned(),
                x: m["x"].as_i64()? as i32,
                y: m["y"].as_i64()? as i32,
                width: (width / scale).round() as u32,
                height: (height / scale).round() as u32,
                scale,
                refresh: m["refreshRate"].as_f64().unwrap_or(0.0),
                focused: m["focused"] == true,
            })
        })
        .filter(|t| t.width > 0 && t.height > 0)
        .collect();
    out.sort_by_key(|t| (t.x, t.y));
    out
}

fn from_sway(outputs: &Value) -> Vec<Target> {
    let mut out: Vec<Target> = outputs
        .as_array()
        .into_iter()
        .flatten()
        .filter(|o| o["active"] == true)
        .filter_map(|o| {
            let rect = &o["rect"];
            Some(Target {
                name: o["name"].as_str()?.to_owned(),
                x: rect["x"].as_i64()? as i32,
                y: rect["y"].as_i64()? as i32,
                width: rect["width"].as_u64()? as u32,
                height: rect["height"].as_u64()? as u32,
                scale: o["scale"].as_f64().unwrap_or(1.0),
                refresh: o["current_mode"]["refresh"].as_f64().unwrap_or(0.0) / 1000.0,
                focused: o["focused"] == true,
            })
        })
        .collect();
    out.sort_by_key(|t| (t.x, t.y));
    out
}

fn monitors_now() -> Result<Vec<Target>, String> {
    let env = session_env()?;
    let found = match var(&env, "SWAYSOCK") {
        Some(socket) => from_sway(&sway_outputs(socket)?),
        None => from_hyprland(&serde_json::from_str(&hyprland(&env, "j/monitors")?).map_err(|e| format!("Hyprland monitors: {e}"))?),
    };
    if found.is_empty() { Err("no monitor is connected".into()) } else { Ok(found) }
}

async fn blocking<T: Send + 'static>(work: impl FnOnce() -> Result<T, String> + Send + 'static) -> Result<T, String> {
    tokio::task::spawn_blocking(work).await.map_err(|e| e.to_string())?
}

/// Monitors now, left to right. Err = no graphical session (nobody logged in, or the compositor is down).
pub async fn monitors() -> Result<Vec<Target>, String> {
    blocking(monitors_now).await
}

fn pick(monitors: &[Target], chosen: Option<&str>) -> Option<Target> {
    monitors
        .iter()
        .find(|t| Some(t.name.as_str()) == chosen)
        .or_else(|| monitors.iter().find(|t| t.focused))
        .or(monitors.first())
        .cloned()
}

fn view_of(monitors: &[Target], (chosen, choice): (Option<&str>, u64)) -> Option<View> {
    let target = pick(monitors, chosen)?;
    let left = monitors.iter().map(|t| t.x).min()?;
    let top = monitors.iter().map(|t| t.y).min()?;
    let right = monitors.iter().map(|t| t.x + t.width as i32).max()?;
    let bottom = monitors.iter().map(|t| t.y + t.height as i32).max()?;
    Some(View {
        pinned: Some(target.name.as_str()) == chosen,
        choice,
        target,
        layout: Area { x: left, y: top, width: (right - left) as u32, height: (bottom - top) as u32 },
    })
}

/// The one the phone shows: the chosen one if it still exists, else the focused one, else the first.
pub async fn current() -> Result<Target, String> {
    let monitors = monitors().await?;
    pick(&monitors, chosen().0.as_deref()).ok_or_else(|| "no monitor is connected".into())
}

/// None = follow the default again. Unknown name = Err.
pub async fn choose(name: Option<&str>) -> Result<Target, String> {
    let monitors = monitors().await?;
    if let Some(name) = name
        && !monitors.iter().any(|t| t.name == name)
    {
        return Err(format!("no monitor named {name}"));
    }
    {
        let mut chosen = CHOSEN.lock().unwrap_or_else(|e| e.into_inner());
        *chosen = (name.map(str::to_owned), chosen.1 + 1);
    }
    publish(Some(&monitors));
    pick(&monitors, name).ok_or_else(|| "no monitor is connected".into())
}

// ------------------------------------------------------------------ changes

struct Feeds {
    shown: channel::Sender<Option<Target>>,
    view: channel::Sender<Option<View>>,
}

/// The feeds, and the task that keeps them current: a poll, once a second and only while someone listens.
fn feeds() -> &'static Feeds {
    static FEEDS: OnceLock<Feeds> = OnceLock::new();
    static POLLER: std::sync::Once = std::sync::Once::new();
    let feeds = FEEDS.get_or_init(|| Feeds { shown: channel::Sender::new(None), view: channel::Sender::new(None) });
    POLLER.call_once(|| {
        tokio::spawn(async move {
            loop {
                if feeds.shown.receiver_count() + feeds.view.receiver_count() > 0 {
                    publish(monitors().await.ok().as_deref());
                }
                tokio::time::sleep(POLL).await;
            }
        });
    });
    feeds
}

fn publish(monitors: Option<&[Target]>) {
    let feeds = feeds();
    let (name, choice) = chosen();
    let view = monitors.and_then(|m| view_of(m, (name.as_deref(), choice)));
    // Focus moving between monitors is not a change of a chosen monitor.
    let plain = |t: &Target| Target { focused: false, ..t.clone() };
    let shown = view.as_ref().map(|v| v.target.clone());
    feeds.shown.send_if_modified(|old| {
        let changed = old.as_ref().map(plain) != shown.as_ref().map(plain);
        *old = shown;
        changed
    });
    feeds.view.send_if_modified(|old| {
        let same = |v: &View| View { target: plain(&v.target), ..v.clone() };
        let changed = old.as_ref().map(same) != view.as_ref().map(same);
        *old = view;
        changed
    });
}

/// Changes when the shown monitor changes (choice, unplug, mode change); the video loop restarts on it.
pub fn watch() -> channel::Receiver<Option<Target>> {
    feeds().shown.subscribe()
}

/// The input socket's feed: like [`watch`], and also when another monitor changes the layout.
/// Refreshed now, so the first value is the session as it is.
pub async fn views() -> Result<channel::Receiver<Option<View>>, String> {
    let receiver = feeds().view.subscribe();
    publish(Some(&monitors().await?));
    Ok(receiver)
}

// ------------------------------------------------------------------ cursor and screens

/// The cursor in layout coordinates; None where the compositor can't say (the test session).
pub fn cursor() -> Option<(f64, f64)> {
    let at: Value = serde_json::from_str(&hyprland(&session_env().ok()?, "j/cursorpos").ok()?).ok()?;
    Some((at["x"].as_f64()?, at["y"].as_f64()?))
}

/// Every screen on or off. Hyprland with a Lua config takes only the Lua form, older ones only the plain one.
fn screens(env: &[(String, String)], on: bool) -> Result<(), String> {
    let state = if on { "on" } else { "off" };
    let reply = hyprland(env, &format!("/dispatch hl.dsp.dpms({{ action = \"{state}\" }})"))?;
    if reply.trim() == "ok" {
        return Ok(());
    }
    let reply = hyprland(env, &format!("/dispatch dpms {state}"))?;
    if reply.trim() == "ok" { Ok(()) } else { Err(format!("Hyprland: {}", reply.trim())) }
}

pub fn screens_off() -> Result<(), String> {
    screens(&session_env()?, false)
}

/// Turn the screens on if any is off, for a phone that watches or sends input (hypridle does it only
/// for its own timeout). true = one was off and was told to wake.
pub fn wake() -> Result<bool, String> {
    let env = session_env()?;
    if var(&env, "HYPRLAND_INSTANCE_SIGNATURE").is_none() {
        return Ok(false);
    }
    wake_in(&env)
}

fn wake_in(env: &[(String, String)]) -> Result<bool, String> {
    let monitors: Value = serde_json::from_str(&hyprland(env, "j/monitors")?).map_err(|e| e.to_string())?;
    let off = asleep(&monitors);
    if off {
        screens(env, true)?;
    }
    Ok(off)
}

/// A monitor that drops off the bus with its power leaves none, or Hyprland's stand-in.
fn asleep(monitors: &Value) -> bool {
    let Some(all) = monitors.as_array() else { return false };
    let mut real = all.iter().filter(|m| m["disabled"] != true).peekable();
    if real.peek().is_none() {
        return true;
    }
    real.clone().all(|m| m["name"] == "FALLBACK") || real.any(|m| m["dpmsStatus"] == false)
}

// ------------------------------------------------------------------ routes

#[derive(serde::Deserialize)]
struct Choice {
    name: Option<String>,
}

fn body(monitors: &[Target]) -> Json<Value> {
    let current = pick(monitors, chosen().0.as_deref()).map(|t| t.name);
    Json(json!({"monitors": monitors, "current": current}))
}

async fn list() -> Result<Json<Value>, files::Error> {
    let monitors = monitors().await.map_err(|e| files::error(StatusCode::SERVICE_UNAVAILABLE, &e))?;
    Ok(body(&monitors))
}

async fn pick_one(Json(choice): Json<Choice>) -> Result<Json<Value>, files::Error> {
    let monitors = monitors().await.map_err(|e| files::error(StatusCode::SERVICE_UNAVAILABLE, &e))?;
    choose(choice.name.as_deref()).await.map_err(|e| files::error(StatusCode::NOT_FOUND, &e))?;
    Ok(body(&monitors))
}

pub fn routes<S: Clone + Send + Sync + 'static>() -> Router<S> {
    Router::new().route("/api/control/monitors", get(list).post(pick_one))
}

#[cfg(test)]
mod tests {
    use super::*;

    /// Asks a stand-in Hyprland to wake: what `wake_in` returned, and the dispatches it was sent.
    fn wake_with(monitors: Value, takes_lua: bool) -> (Result<bool, String>, Vec<String>) {
        let dir = tempfile::tempdir().unwrap();
        let at = dir.path().join("hypr/sig");
        std::fs::create_dir_all(&at).unwrap();
        let listener = std::os::unix::net::UnixListener::bind(at.join(".socket.sock")).unwrap();
        let env = [("XDG_RUNTIME_DIR", dir.path().to_str().unwrap()), ("HYPRLAND_INSTANCE_SIGNATURE", "sig")].map(|(k, v)| (k.to_owned(), v.to_owned()));
        let woke = std::thread::spawn(move || wake_in(&env));
        let mut dispatches = Vec::new();
        while !woke.is_finished() {
            listener.set_nonblocking(true).unwrap();
            let Ok((mut stream, _)) = listener.accept() else {
                std::thread::sleep(Duration::from_millis(1));
                continue;
            };
            stream.set_nonblocking(false).unwrap();
            let mut request = [0; 256];
            let count = stream.read(&mut request).unwrap();
            let request = String::from_utf8_lossy(&request[..count]).into_owned();
            let reply = match request.as_str() {
                "j/monitors" => monitors.to_string(),
                lua if lua.contains("hl.") && !takes_lua => "Invalid dispatcher".into(),
                _ => "ok".into(),
            };
            stream.write_all(reply.as_bytes()).unwrap();
            dispatches.extend((request != "j/monitors").then_some(request));
        }
        (woke.join().unwrap(), dispatches)
    }

    #[test]
    fn sleeping_screens_are_woken_and_awake_ones_left_alone() {
        const LUA: &str = r#"/dispatch hl.dsp.dpms({ action = "on" })"#;
        let monitor = |name: &str, on: bool| json!({"name": name, "dpmsStatus": on, "disabled": false});
        assert_eq!(wake_with(json!([monitor("DP-3", true), monitor("HDMI-A-1", true)]), true), (Ok(false), vec![]));
        assert_eq!(wake_with(json!([monitor("DP-3", true), monitor("HDMI-A-1", false)]), true), (Ok(true), vec![LUA.into()]));
        assert_eq!(wake_with(json!([monitor("DP-3", false)]), false), (Ok(true), vec![LUA.into(), "/dispatch dpms on".into()]));
        // The monitors left the bus with their power.
        assert_eq!(wake_with(json!([monitor("FALLBACK", true)]), true), (Ok(true), vec![LUA.into()]));
        assert_eq!(wake_with(json!([]), true), (Ok(true), vec![LUA.into()]));
    }

    #[test]
    fn hyprland_monitors_become_the_logical_layout() {
        let raw = json!([
            {"name": "HDMI-A-1", "x": 1920, "y": 0, "width": 1920, "height": 1080, "scale": 1, "transform": 0, "refreshRate": 60.0, "focused": false, "disabled": false, "mirrorOf": "none"},
            {"name": "DP-3", "x": 0, "y": 0, "width": 3840, "height": 2160, "scale": 2, "transform": 0, "refreshRate": 180.0, "focused": false, "disabled": false, "mirrorOf": "none"},
            {"name": "DP-1", "x": 3840, "y": -200, "width": 1920, "height": 1080, "scale": 1.5, "transform": 1, "refreshRate": 60.0, "focused": true, "disabled": false, "mirrorOf": "none"},
            {"name": "DP-9", "x": 0, "y": 0, "width": 1920, "height": 1080, "scale": 1, "disabled": true},
        ]);
        let monitors = from_hyprland(&raw);
        let sizes: Vec<_> = monitors.iter().map(|t| (t.name.as_str(), t.width, t.height)).collect();
        assert_eq!(sizes, [("DP-3", 1920, 1080), ("HDMI-A-1", 1920, 1080), ("DP-1", 720, 1280)]);
        let view = view_of(&monitors, (Some("HDMI-A-1"), 1)).unwrap();
        assert_eq!((view.target.name.as_str(), view.pinned), ("HDMI-A-1", true));
        assert_eq!(view.layout, Area { x: 0, y: -200, width: 4560, height: 1280 });
        // An unplugged choice falls back to the focused monitor and no longer holds the cursor.
        let view = view_of(&monitors, (Some("DP-7"), 1)).unwrap();
        assert_eq!((view.target.name.as_str(), view.pinned), ("DP-1", false));
    }
}
