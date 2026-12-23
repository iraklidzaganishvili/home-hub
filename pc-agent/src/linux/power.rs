//! `POST /api/control/power` on Arch: the Windows agent's body and replies, plus `windows` (hibernate
//! Arch and boot Windows, `~/.config/hypr/to-windows.sh`).
//!
//! Going down is asked for in advance (logind says whether it would allow it), answered, and only
//! then done: the phone gets its reply before the network goes.

use std::{
    path::Path,
    process::Stdio,
    sync::Mutex,
    time::{Duration, Instant},
};

use axum::{Json, Router, http::StatusCode, routing::post};
use serde_json::{Value, json};

use super::target;
use crate::{files, laptop::log};

#[derive(Clone, Copy, Debug, PartialEq, serde::Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum Action {
    Shutdown,
    Restart,
    Sleep,
    Lock,
    ScreenOff,
    Windows,
}

#[derive(serde::Deserialize)]
pub struct Request {
    pub action: Action,
    #[serde(default)]
    pub dry_run: bool,
}

/// What an action runs. `allowed` = the logind question that must be answered "yes" first.
#[derive(Debug, PartialEq)]
struct Plan {
    allowed: Option<&'static str>,
    command: Vec<String>,
}

const LOCKER: &str = "hyprlock";
/// Time for the reply to reach the phone.
const REPLY_FIRST: Duration = Duration::from_millis(700);

fn words(command: &[&str]) -> Vec<String> {
    command.iter().map(|w| (*w).to_owned()).collect()
}

/// `command` as its own systemd unit: it outlives the agent, whose stop kills its whole cgroup.
fn detached(unit: &str, env: &[(String, String)], command: &[&str]) -> Vec<String> {
    let mut out = words(&["systemd-run", "--user", "--collect", "--quiet"]);
    out.push(format!("--unit={unit}"));
    out.extend(env.iter().map(|(k, v)| format!("--setenv={k}={v}")));
    out.push("--".into());
    out.extend(words(command));
    out
}

fn plan(action: Action, home: &Path, env: &[(String, String)]) -> Plan {
    let go = |allowed, verb| Plan { allowed: Some(allowed), command: words(&["systemctl", "--no-ask-password", verb]) };
    match action {
        Action::Shutdown => go("CanPowerOff", "poweroff"),
        Action::Restart => go("CanReboot", "reboot"),
        Action::Sleep => go("CanSuspend", "suspend"),
        // hypridle answers this with hyprlock, as for Super+Escape. `lock` adds the session.
        Action::Lock => Plan { allowed: None, command: words(&["loginctl", "lock-session"]) },
        Action::ScreenOff => Plan { allowed: None, command: words(&["hyprctl", "dispatch", "dpms", "off"]) },
        Action::Windows => Plan {
            allowed: Some("CanHibernate"),
            command: {
                let mut command = detached("home-hub-to-windows", env, &[&home.join(".config/hypr/to-windows.sh").to_string_lossy(), "--yes"]);
                // Report how the script ended, not only that it started. The unit still outlives the agent.
                command.insert(1, "--wait".into());
                command
            },
        },
    }
}

trait Runner: Send + Sync {
    fn run(&self, command: &[String]) -> Result<String, String>;
}

struct System;

impl Runner for System {
    fn run(&self, command: &[String]) -> Result<String, String> {
        let out = std::process::Command::new(&command[0])
            .args(&command[1..])
            .stdin(Stdio::null())
            .output()
            .map_err(|e| format!("{}: {e}", command[0]))?;
        if out.status.success() {
            Ok(String::from_utf8_lossy(&out.stdout).trim().to_owned())
        } else {
            Err(format!("{}: {} {}", command[0], out.status, String::from_utf8_lossy(&out.stderr).trim()))
        }
    }
}

/// Everything that can still say no, before the phone is told yes.
fn check(plan: &Plan, runner: &dyn Runner) -> Result<(), String> {
    if let Some(question) = plan.allowed {
        let ask = ["busctl", "call", "org.freedesktop.login1", "/org/freedesktop/login1", "org.freedesktop.login1.Manager", question];
        let answer = runner.run(&words(&ask))?;
        if answer != "s \"yes\"" {
            return Err(format!("logind answers {question} with {answer}"));
        }
    }
    Ok(())
}

/// One way down at a time. A second one (a double tap, or a request that waited in a socket while the
/// PC was frozen) would make the running switch to Windows fail, whose clean-up then boots Arch again.
///
/// Holds the moment until which another is refused. `Instant` stands still while the PC sleeps or is
/// hibernated, so a request from before the freeze still finds the guard when the PC is back.
struct Down(Mutex<Option<Instant>>);

static DOWN: Down = Down(Mutex::new(None));
const DOWN_AFTER_ACCEPTED: Duration = Duration::from_secs(60);
/// For a script that took long. Counted from the wake-up if the freeze came before the count, so it is short.
const DOWN_AFTER_DONE: Duration = Duration::from_secs(30);

impl Down {
    /// None = another way down was accepted a moment ago.
    fn claim(&self, now: Instant) -> Option<Instant> {
        let mut until = self.0.lock().unwrap_or_else(|e| e.into_inner());
        if until.is_some_and(|until| now < until) {
            return None;
        }
        *until = Some(now + DOWN_AFTER_ACCEPTED);
        *until
    }

    /// The claimed command is over. After a failure the phone may try again at once.
    fn finish(&self, claim: Instant, ok: bool, now: Instant) {
        let mut until = self.0.lock().unwrap_or_else(|e| e.into_inner());
        if ok {
            *until = (*until).max(Some(now + DOWN_AFTER_DONE));
        } else if *until == Some(claim) {
            *until = None;
        }
    }
}

/// Shut down, restart, sleep or switch, once the reply is out. false = one is already on its way.
fn go_down(action: Action, plan: Plan, runner: &'static dyn Runner, down: &'static Down, reply_first: Duration) -> Result<bool, String> {
    let Some(claim) = down.claim(Instant::now()) else { return Ok(false) };
    if let Err(e) = check(&plan, runner) {
        down.finish(claim, false, Instant::now());
        return Err(e);
    }
    std::thread::spawn(move || {
        std::thread::sleep(reply_first);
        let done = runner.run(&plan.command);
        down.finish(claim, done.is_ok(), Instant::now());
        if let Err(e) = done {
            log(&format!("Power: {action:?} failed: {e}"));
        }
    });
    Ok(true)
}

/// Lock now and say so only when the locker is up; without hypridle, start hyprlock ourselves.
fn lock(command: &[String], env: &[(String, String)], runner: &dyn Runner, pause: Duration) -> Result<(), String> {
    let locked = |tries: u32| {
        (0..tries).any(|_| {
            std::thread::sleep(pause);
            runner.run(&words(&["pidof", LOCKER])).is_ok()
        })
    };
    // The agent belongs to no login session, so name the user's (his own needs no password).
    let uid = unsafe { libc::getuid() }.to_string();
    let asked = runner.run(&words(&["loginctl", "show-user", &uid, "--property=Display", "--value"])).and_then(|session| {
        let mut command = command.to_vec();
        command.push(session);
        runner.run(&command)
    });
    if asked.is_ok() && locked(15) {
        return Ok(());
    }
    runner.run(&detached("home-hub-lock", env, &[LOCKER]))?;
    if locked(15) { Ok(()) } else { Err("hyprlock did not start".into()) }
}

async fn power(Json(request): Json<Request>) -> Result<Json<Value>, files::Error> {
    let action = request.action;
    let dry_run = request.dry_run || target::test_session();
    let refused = |e: String| {
        log(&format!("Power request rejected: {action:?}: {e}"));
        files::error(StatusCode::BAD_GATEWAY, "Arch rejected the power request")
    };
    let home = std::env::var("HOME").map_err(|_| refused("HOME is not set".into()))?;
    let env = target::session_env();
    let plan = plan(action, Path::new(&home), env.as_deref().unwrap_or_default());
    let operation = plan.command.clone();
    if !dry_run {
        log(&format!("Power: {action:?}"));
        let accepted = tokio::task::spawn_blocking(move || match action {
            Action::Lock => lock(&plan.command, &env?, &System, Duration::from_millis(200)).map(|()| true),
            Action::ScreenOff => target::screens_off().map(|()| true),
            Action::Shutdown | Action::Restart | Action::Sleep | Action::Windows => go_down(action, plan, &System, &DOWN, REPLY_FIRST),
        })
        .await
        .map_err(|e| refused(e.to_string()))?
        .map_err(refused)?;
        if !accepted {
            log(&format!("Power: {action:?} refused, another one was accepted a moment ago"));
            return Err(files::error(StatusCode::CONFLICT, "The PC is already shutting down, sleeping or switching. Try again in a minute."));
        }
    }
    Ok(Json(json!({"ok": true, "dry_run": dry_run, "operation": operation})))
}

pub fn routes<S: Clone + Send + Sync + 'static>() -> Router<S> {
    Router::new().route("/api/control/power", post(power))
}

#[cfg(test)]
mod tests {
    use super::*;

    /// Records every command; the first word (and the last) decide the answer. Runs nothing.
    struct Fake {
        ran: Mutex<Vec<String>>,
        hypridle: bool,
        logind: &'static str,
    }

    impl Runner for Fake {
        fn run(&self, command: &[String]) -> Result<String, String> {
            let mut ran = self.ran.lock().unwrap();
            ran.push(command.join(" "));
            match command[0].as_str() {
                "busctl" => Ok(self.logind.to_owned()),
                "loginctl" if command[1] == "show-user" => Ok("3".to_owned()),
                "pidof" if !self.hypridle && !ran.iter().any(|c| c.starts_with("systemd-run")) => Err("none".into()),
                _ => Ok(String::new()),
            }
        }
    }

    fn fake(hypridle: bool, logind: &'static str) -> Fake {
        Fake { ran: Mutex::default(), hypridle, logind }
    }

    #[test]
    fn commands_per_action() {
        let env = [("WAYLAND_DISPLAY".to_owned(), "wayland-1".to_owned())];
        let command = |action| plan(action, Path::new("/home/u"), &env).command.join(" ");
        assert_eq!(command(Action::Shutdown), "systemctl --no-ask-password poweroff");
        assert_eq!(command(Action::Restart), "systemctl --no-ask-password reboot");
        assert_eq!(command(Action::Sleep), "systemctl --no-ask-password suspend");
        assert_eq!(
            command(Action::Windows),
            "systemd-run --wait --user --collect --quiet --unit=home-hub-to-windows --setenv=WAYLAND_DISPLAY=wayland-1 -- /home/u/.config/hypr/to-windows.sh --yes"
        );
        let down = plan(Action::Shutdown, Path::new("/home/u"), &env);
        assert!(check(&down, &fake(true, "s \"yes\"")).is_ok());
        assert!(check(&down, &fake(true, "s \"challenge\"")).is_err(), "a password prompt nobody sees is a no");
    }

    #[test]
    fn a_second_way_down_waits_until_the_first_is_over() {
        let (down, at) = (Down(Mutex::new(None)), Instant::now());
        let after = |seconds| at + Duration::from_secs(seconds);
        let first = down.claim(at).unwrap();
        assert_eq!(down.claim(after(1)), None, "a double tap");
        // Slept 3 s after the tap: the clock stood still, so this is right after the wake-up, then a minute later.
        down.finish(first, true, after(3));
        assert_eq!(down.claim(after(3)), None, "a request from before the freeze");
        let second = down.claim(after(3 + 60)).expect("a minute after the wake-up the PC can sleep again");
        // The script took over a minute: what came meanwhile is still refused when it is done.
        down.finish(second, true, after(63 + 70));
        assert_eq!(down.claim(after(63 + 71)), None);
        // A failure frees it, but only its own claim.
        let third = down.claim(after(200)).unwrap();
        down.finish(first, false, after(201));
        assert_eq!(down.claim(after(201)), None);
        down.finish(third, false, after(202));
        assert!(down.claim(after(202)).is_some());
    }

    /// Says yes for logind and counts the commands that would take the PC down; `fails` = they fail.
    struct Counted {
        ran: std::sync::atomic::AtomicU32,
        logind: &'static str,
        fails: bool,
    }

    impl Runner for Counted {
        fn run(&self, command: &[String]) -> Result<String, String> {
            if command[0] == "busctl" {
                return Ok(self.logind.to_owned());
            }
            self.ran.fetch_add(1, std::sync::atomic::Ordering::SeqCst);
            if self.fails { Err("no".into()) } else { Ok(String::new()) }
        }
    }

    #[test]
    fn two_taps_run_one_command_and_a_failure_can_be_tried_again() {
        let go = |logind, fails| {
            let runner: &'static Counted = Box::leak(Box::new(Counted { ran: Default::default(), logind, fails }));
            let down: &'static Down = Box::leak(Box::new(Down(Mutex::new(None))));
            let tap = move |action| go_down(action, plan(action, Path::new("/h"), &[]), runner, down, Duration::from_millis(50));
            (runner, tap)
        };
        let ran = |runner: &Counted| runner.ran.load(std::sync::atomic::Ordering::SeqCst);
        let (runner, tap) = go("s \"yes\"", false);
        assert_eq!(tap(Action::Windows), Ok(true));
        assert_eq!(tap(Action::Windows), Ok(false));
        std::thread::sleep(Duration::from_millis(300));
        assert_eq!((tap(Action::Sleep), ran(runner)), (Ok(false), 1));
        let (runner, tap) = go("s \"yes\"", true);
        assert_eq!((tap(Action::Windows), tap(Action::Windows)), (Ok(true), Ok(false)));
        std::thread::sleep(Duration::from_millis(300));
        assert_eq!((ran(runner), tap(Action::Windows)), (1, Ok(true)));
        let (runner, tap) = go("s \"no\"", false);
        assert!(tap(Action::Sleep).is_err() && tap(Action::Sleep).is_err(), "logind's no holds nothing up");
        assert_eq!(ran(runner), 0);
    }

    #[test]
    fn lock_is_reported_only_when_the_locker_runs() {
        let command = plan(Action::Lock, Path::new("/home/u"), &[]).command;
        let with = fake(true, "");
        lock(&command, &[], &with, Duration::ZERO).unwrap();
        assert_eq!(with.ran.lock().unwrap()[1..], ["loginctl lock-session 3", "pidof hyprlock"]);
        let without = fake(false, "");
        lock(&command, &[], &without, Duration::ZERO).unwrap();
        let ran = without.ran.lock().unwrap();
        assert!(ran.iter().any(|c| c.starts_with("systemd-run") && c.ends_with("-- hyprlock")), "{ran:?}");
    }
}
