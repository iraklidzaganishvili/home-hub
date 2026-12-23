//! `/api/updates`: Arch updates seen and started from the phone (`--linux-pc`, and all there is with `--updates-only`).
//!
//! `~/.config/bin/arch-updates` knows and does everything. The agent runs it, passes its JSON on as it is and adds only
//! which Claude chats a restart would cut off.

use std::{
    path::{Path, PathBuf},
    process::Stdio,
    sync::Arc,
    time::Duration,
};

use axum::{
    Json, Router,
    extract::State,
    http::StatusCode,
    routing::{get, post},
};
use serde_json::{Map, Value, json};
use tokio::sync::{Mutex, OwnedMutexGuard};

use super::target;
use crate::{
    cbox::{computer::ComputerManager, sessions::Manager},
    files,
    laptop::{is_executable, log},
};

/// The program, from the home folder.
pub const CLI: &str = ".config/bin/arch-updates";
const STATUS_LIMIT: Duration = Duration::from_secs(5);
const START_LIMIT: Duration = Duration::from_secs(15);
const CHECK_LIMIT: Duration = Duration::from_secs(90);
/// Between "stop" and "kill" for a run over its limit: a killed check would leave pacman's lock file behind.
const STOP_GRACE: Duration = Duration::from_secs(2);
/// As long as the first list of PC chats waits for them to be found.
const FIND_CHATS: Duration = Duration::from_millis(1500);

/// The program was there when the agent started.
pub struct Updates {
    cli: PathBuf,
    /// A test run of the agent: an install is always a dry run.
    test: bool,
}

impl Updates {
    pub fn find(home: &Path, test: bool) -> Option<Self> {
        let cli = home.join(CLI);
        is_executable(&cli).then(|| Self { cli, test: test || target::test_session() })
    }
}

/// Where the working chats are read from, as for the app's list of chats.
pub struct Chats {
    pub manager: Arc<Manager>,
    pub computer: Arc<ComputerManager>,
}

struct App {
    updates: Updates,
    chats: Option<Chats>,
    checking: Arc<Mutex<()>>,
}

#[derive(serde::Deserialize)]
struct Install {
    restart: bool,
    #[serde(default)]
    dry_run: bool,
}

/// What the program printed. Runs to its end even if the phone hangs up: a dropped request must not kill a `start`.
/// `busy` is held until then.
async fn run(cli: &Path, args: &'static [&'static str], limit: Duration, busy: Option<OwnedMutexGuard<()>>) -> Result<Vec<u8>, files::Error> {
    let mut command = tokio::process::Command::new(cli);
    command.args(args).stdin(Stdio::null()).stdout(Stdio::piped()).stderr(Stdio::piped()).process_group(0);
    let done = tokio::spawn(async move {
        let _busy = busy;
        finish(command, limit).await
    });
    done.await.unwrap_or_else(|e| Err((StatusCode::INTERNAL_SERVER_ERROR, e.to_string()))).map_err(|(code, why)| {
        log(&format!("arch-updates {}: {why}", args.join(" ")));
        // The sentence is the last line; after a crash that line says the most too.
        files::error(code, why.lines().next_back().unwrap_or_default().trim())
    })
}

async fn finish(mut command: tokio::process::Command, limit: Duration) -> Result<Vec<u8>, (StatusCode, String)> {
    let cant_run = |e: std::io::Error| (StatusCode::INTERNAL_SERVER_ERROR, format!("arch-updates can't be run: {e}"));
    let child = command.spawn().map_err(cant_run)?;
    let group = child.id().map(|pid| -(pid as i32));
    let output = child.wait_with_output();
    tokio::pin!(output);
    let Ok(output) = tokio::time::timeout(limit, &mut output).await else {
        for signal in [libc::SIGTERM, libc::SIGKILL] {
            if let Some(group) = group {
                // SAFETY: plain syscall; a negative pid addresses the process group led by the child.
                unsafe { libc::kill(group, signal) };
            }
            if tokio::time::timeout(STOP_GRACE, &mut output).await.is_ok() {
                break;
            }
        }
        return Err((StatusCode::GATEWAY_TIMEOUT, format!("arch-updates took over {} seconds and was stopped", limit.as_secs())));
    };
    let output = output.map_err(cant_run)?;
    if output.status.success() {
        return Ok(output.stdout);
    }
    let said = String::from_utf8_lossy(&output.stderr).trim().to_owned();
    Err((StatusCode::CONFLICT, if said.is_empty() { format!("arch-updates failed ({})", output.status) } else { said }))
}

/// A restart would cut this chat off: the same test as `scripts/deploy-linux.sh --check`.
fn at_work(session: &Value) -> bool {
    let running = |count: &Value| count.as_u64().unwrap_or(0) > 0;
    !matches!(session["state"].as_str(), Some("idle" | "stopped" | "archived"))
        || running(&session["agents_running"])
        || running(&session["live"]["agents_running"])
        || running(&session["live"]["tasks_running"])
}

/// The chat's name in the app's list (CBoxWire.kt `displayTitle`).
fn title(session: &Value) -> &str {
    let text = |key: &str| session[key].as_str().unwrap_or_default();
    let folder = text("cwd").trim_end_matches(['/', '\\']).rsplit(['/', '\\']).next().unwrap_or_default();
    [text("title"), folder].into_iter().find(|name| !name.trim().is_empty()).unwrap_or("Claude")
}

fn working(sessions: &[Value], place: &str) -> Vec<Value> {
    sessions.iter().filter(|s| at_work(s)).map(|s| json!({"title": title(s), "where": place})).collect()
}

impl Chats {
    /// What a restart now would cut off.
    pub async fn working(&self) -> Result<Vec<Value>, files::Error> {
        self.computer.touch();
        let computer = self.computer.clone();
        // The app's list gets what a late pass finds as events. Nothing follows this answer, so it waits every time.
        let _ = tokio::time::timeout(FIND_CHATS, tokio::task::spawn_blocking(move || computer.refresh_if_stale())).await;
        let (manager, computer) = (self.manager.clone(), self.computer.clone());
        tokio::task::spawn_blocking(move || {
            // An unreadable list is an error, never "nothing is working".
            let mut out = working(&manager.sessions(false)?, "phone");
            out.extend(working(&computer.sessions(), "pc"));
            Ok(out)
        })
        .await
        .map_err(|e| files::error(StatusCode::INTERNAL_SERVER_ERROR, &e.to_string()))?
        .map_err(|e: crate::cbox::sessions::ApiError| {
            files::error(StatusCode::from_u16(e.status).unwrap_or(StatusCode::INTERNAL_SERVER_ERROR), &e.message)
        })
    }
}

async fn status(State(app): State<Arc<App>>) -> Result<Json<Value>, files::Error> {
    let chats = async {
        match &app.chats {
            Some(chats) => chats.working().await,
            None => Ok(Vec::new()),
        }
    };
    let (printed, working) = tokio::join!(run(&app.updates.cli, &["status", "--json"], STATUS_LIMIT, None), chats);
    let mut status: Map<String, Value> = serde_json::from_slice(&printed?).map_err(|e| {
        log(&format!("arch-updates status --json: {e}"));
        files::error(StatusCode::BAD_GATEWAY, "arch-updates gave a status that can't be read")
    })?;
    status.insert("working".into(), working?.into());
    Ok(Json(status.into()))
}

async fn check(State(app): State<Arc<App>>) -> Result<Json<Value>, files::Error> {
    let Ok(busy) = app.checking.clone().try_lock_owned() else {
        return Err(files::error(StatusCode::CONFLICT, "Already looking for updates."));
    };
    run(&app.updates.cli, &["check"], CHECK_LIMIT, Some(busy)).await?;
    status(State(app)).await
}

async fn install(State(app): State<Arc<App>>, Json(asked): Json<Install>) -> Result<Json<Value>, files::Error> {
    let dry_run = asked.dry_run || app.updates.test;
    if !dry_run {
        log(&format!("Updates: install, restart: {}", asked.restart));
        let args: &[&str] = if asked.restart { &["start", "--restart"] } else { &["start"] };
        run(&app.updates.cli, args, START_LIMIT, None).await?;
    }
    Ok(Json(json!({"ok": true, "dry_run": dry_run})))
}

/// `chats`: None = this agent runs none (the laptop, a `--no-chats` test run).
pub fn routes<S: Clone + Send + Sync + 'static>(updates: Updates, chats: Option<Chats>) -> Router<S> {
    Router::new()
        .route("/api/updates", get(status))
        .route("/api/updates/check", post(check))
        .route("/api/updates/install", post(install))
        .with_state(Arc::new(App { updates, chats, checking: Arc::default() }))
}

#[cfg(test)]
pub mod tests {
    use super::*;
    use crate::term::testkit::{http, serve};

    /// A made-up HOME with the fake program (tests/fixtures/arch-updates). A link: a file written a moment ago may still be
    /// open in a child another test is starting, and then it can't be run.
    pub fn fake_home() -> tempfile::TempDir {
        let home = tempfile::tempdir().unwrap();
        let cli = home.path().join(CLI);
        std::fs::create_dir_all(cli.parent().unwrap()).unwrap();
        std::os::unix::fs::symlink(Path::new(env!("CARGO_MANIFEST_DIR")).join("tests/fixtures/arch-updates/arch-updates"), cli).unwrap();
        home
    }

    /// Every call the fake program got.
    fn asked(home: &Path) -> Vec<String> {
        std::fs::read_to_string(home.join(format!("{CLI}.log"))).unwrap_or_default().lines().map(str::to_owned).collect()
    }

    #[tokio::test]
    async fn install_passes_restart_on_as_asked_and_a_dry_or_test_run_starts_nothing() {
        let home = fake_home();
        let live = serve(routes(Updates::find(home.path(), false).unwrap(), None)).await;
        let test = serve(routes(Updates::find(home.path(), true).unwrap(), None)).await;
        let install = "/api/updates/install";
        for (agent, body) in [(live, r#"{"restart": true, "dry_run": true}"#), (test, r#"{"restart": true}"#), (test, r#"{"restart": false, "dry_run": false}"#)] {
            assert_eq!(http(agent, "POST", install, body).await, (200, r#"{"dry_run":true,"ok":true}"#.to_owned()));
        }
        assert_eq!(http(live, "POST", install, "{}").await.0, 422, "restart is never guessed");
        assert_eq!(asked(home.path()), Vec::<String>::new());
        for restart in [true, false] {
            assert_eq!(http(live, "POST", install, &json!({"restart": restart}).to_string()).await.0, 200);
        }
        assert_eq!(asked(home.path()), ["start --restart", "start"]);
    }

    #[tokio::test]
    async fn a_failure_is_a_409_with_its_sentence_and_the_status_passes_unknown_fields_on() {
        let home = fake_home();
        let agent = serve(routes(Updates::find(home.path(), false).unwrap(), None)).await;
        let (code, body) = http(agent, "POST", "/api/updates/check", "").await;
        let body: Value = serde_json::from_str(&body).unwrap();
        assert_eq!((code, &body["count"], &body["not_in_the_contract"], &body["working"]), (200, &json!(2), &json!({"kept": true}), &json!([])));
        assert_eq!(asked(home.path()), ["check", "status --json"]);
        std::fs::write(home.path().join(format!("{CLI}.fail")), "a warning\nAn update is running already.\n").unwrap();
        for (method, path, body) in [("POST", "/api/updates/install", r#"{"restart": true}"#), ("POST", "/api/updates/check", ""), ("GET", "/api/updates", "")] {
            assert_eq!(http(agent, method, path, body).await, (409, r#"{"error":"An update is running already."}"#.to_owned()), "{path}");
        }
    }

    #[test]
    fn working_is_what_a_restart_would_cut_off() {
        let sessions = [
            json!({"title": "Notes", "state": "working"}),
            json!({"title": "", "cwd": "/home/u/home-hub/", "state": "waiting"}),
            json!({"title": "Agents", "state": "idle", "live": {"agents_running": 2}}),
            json!({"title": "Tasks", "state": "idle", "agents_running": 0, "live": {"tasks_running": 1}}),
            json!({"title": "Quiet", "state": "idle", "agents_running": 0, "live": {"agents_running": 0, "tasks_running": 0}}),
            json!({"title": "Over", "state": "stopped", "live": null}),
        ];
        let titles: Vec<Value> = working(&sessions, "pc").into_iter().map(|w| w["title"].clone()).collect();
        assert_eq!(titles, ["Notes", "home-hub", "Agents", "Tasks"]);
        assert_eq!(working(&sessions[..1], "phone"), [json!({"title": "Notes", "where": "phone"})]);
    }
}
