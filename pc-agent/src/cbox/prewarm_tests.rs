// The warm spare Claude (prewarm.rs): a Default create adopts it at once, anything else cold-starts,
// one spare at most, never listed/published/counted, gone once the phone app is idle, off by switch.
// A child of `sessions::tests` (by `include!`): its fixtures and the fake claude.

use super::*;
use super::super::prewarm::ACTIVE_WINDOW;

fn warm_fixture() -> Fixture {
    fixture_tuned(fake_claude, |c| c.prewarm = true)
}

fn spare_id(f: &Fixture) -> Option<String> {
    f.manager.inner().warm.spare.as_ref().map(|s| s.id.clone())
}

/// Running `cb-*` processes.
fn cb_procs(f: &Fixture) -> Vec<String> {
    f.manager.host.sessions().into_iter().filter(|(n, i)| n.starts_with("cb-") && !i.pane_dead).map(|(n, _)| n).collect()
}

/// Ticks until a spare runs (its spawn has its own thread); its id.
fn spare_running(f: &Fixture) -> String {
    for _ in 0..400 {
        f.manager.tick();
        std::thread::sleep(Duration::from_millis(25));
        let running = f.manager.inner().warm.spare.as_ref().filter(|s| s.proc.is_some()).map(|s| s.id.clone());
        if let Some(id) = running {
            return id;
        }
    }
    panic!("no spare started");
}

/// Ticks until the spare is ready; writes its SessionStart hook row once (the fake has no hooks).
fn warm_up(f: &Fixture) -> String {
    let id = spare_running(f);
    let launch = f.manager.inner().warm.spare.as_ref().unwrap().launch.clone();
    hook::append(&f.root, &id, &json!({"event": "SessionStart", "session_id": id, "launch": launch})).unwrap();
    for _ in 0..400 {
        f.manager.tick();
        std::thread::sleep(Duration::from_millis(25));
        if f.manager.inner().warm.spare.as_ref().is_some_and(|s| s.ready_at > 0.0) {
            return id;
        }
    }
    panic!("the spare never got ready: {}", f.screen(&id));
}

fn gone(proc: &Arc<PtyProc>) -> bool {
    (0..200).any(|_| {
        std::thread::sleep(Duration::from_millis(25));
        proc.exit_code().is_some()
    })
}

#[test]
fn a_default_create_adopts_the_ready_spare_and_is_idle_on_the_next_tick() {
    let f = warm_fixture();
    let m = &f.manager;
    let home = f.home.to_string_lossy().into_owned();
    m.touch();
    let spare = warm_up(&f);
    let cursor = m.bus.cursor();
    let made = m.create(&json!({"cwd": home})).unwrap();
    let id = made["session"]["id"].as_str().unwrap().to_owned();
    assert_eq!(id, spare, "the spare became the session");
    assert_eq!(made["session"]["sid"], spare.as_str());
    assert!(made["session"]["transcript"].as_str().unwrap().ends_with(&format!("{spare}.jsonl")));
    assert!(spare_id(&f).is_none_or(|s| s != id), "out of the spare slot");
    // No new SessionStart, no clock step: its start phase already happened.
    m.tick();
    assert_eq!(f.state(&id), "idle");
    assert_eq!(m.sessions(false).unwrap().len(), 1);
    let events = m.bus.since(Some(&cursor)).0.unwrap();
    assert!(events.iter().any(|(_, kind, data)| kind == "session" && data.contains(&id)));
    // A new spare starts in the background, under a new id.
    let next = spare_running(&f);
    assert_ne!(next, id);
    assert_eq!(m.sessions(false).unwrap().len(), 1, "the new spare is not listed");
    m.host.kill_all();
}

#[test]
fn a_spare_used_on_the_pc_is_listed_by_itself_and_never_adopted_or_dropped() {
    let f = warm_fixture();
    let m = &f.manager;
    let home = f.home.to_string_lossy().into_owned();
    m.touch();
    let spare = warm_up(&f);
    let cursor = m.bus.cursor();
    // the user typed into its tab on the PC: Claude wrote the transcript.
    let transcript = m.conf.projects_dir().join(cwd_slug(&home)).join(format!("{spare}.jsonl"));
    std::fs::create_dir_all(transcript.parent().unwrap()).unwrap();
    std::fs::write(&transcript, "{\"type\":\"user\"}\n").unwrap();
    // A create in between takes no used spare.
    let other = m.create(&json!({"cwd": home, "model": "opus"})).unwrap()["session"]["id"].as_str().unwrap().to_owned();
    assert_ne!(other, spare);
    m.tick();
    let listed: Vec<String> = m.sessions(false).unwrap().iter().filter_map(|s| s["id"].as_str().map(str::to_owned)).collect();
    assert!(listed.contains(&spare), "the used spare is listed: {listed:?}");
    assert!(spare_id(&f).is_none_or(|s| s != spare), "out of the spare slot");
    let events = m.bus.since(Some(&cursor)).0.unwrap();
    assert!(events.iter().any(|(_, kind, data)| kind == "session" && data.contains(&spare)), "published");
    assert!(cb_procs(&f).contains(&pty_name(&spare)), "its Claude keeps running");
    m.host.kill_all();
}

#[test]
fn a_first_message_goes_into_the_adopted_spare_at_once() {
    let f = warm_fixture();
    let m = &f.manager;
    let home = f.home.to_string_lossy().into_owned();
    m.touch();
    let spare = warm_up(&f);
    let made = m.create(&json!({"cwd": home, "text": "hello warm", "client_id": "c-warm"})).unwrap();
    let id = made["session"]["id"].as_str().unwrap().to_owned();
    assert_eq!(id, spare);
    m.tick(); // no SessionStart written for the session, no clock step
    assert!(f.wait_screen(&id, "❯ hello warm"), "{}", f.screen(&id));
    m.host.kill_all();
}

#[test]
fn other_options_cold_start_and_leave_the_spare_alone() {
    let f = fixture_tuned(fake_claude, |c| {
        c.prewarm = true;
        c.max_live = 6;
    });
    let m = &f.manager;
    let home = f.home.to_string_lossy().into_owned();
    let other = f.home.join("proj");
    std::fs::create_dir_all(&other).unwrap();
    let mut old = new_session(&other.to_string_lossy(), None, None, 1.0, "aaaaaaaa-0000-0000-0000-000000000001");
    old["state"] = json!("stopped"); // an earlier chat there: the folder is a choice now
    m.inner().reg.put(old);
    m.touch();
    let spare = warm_up(&f);
    for body in [json!({"cwd": home, "model": "opus"}), json!({"cwd": home, "effort": "high"}),
                 json!({"cwd": other.to_string_lossy()})] {
        let id = m.create(&body).unwrap()["session"]["id"].as_str().unwrap().to_owned();
        assert_ne!(id, spare, "{body}: cold start");
        assert_eq!(spare_id(&f).as_deref(), Some(spare.as_str()), "{body}: the spare stays");
    }
    // The Default one still adopts it.
    assert_eq!(m.create(&json!({"cwd": home})).unwrap()["session"]["id"], spare.as_str());
    m.host.kill_all();
}

/// Ticks until a spare other than `old` runs; its id.
fn next_spare(f: &Fixture, old: &str) -> String {
    for _ in 0..400 {
        f.manager.tick();
        std::thread::sleep(Duration::from_millis(25));
        let running = f.manager.inner().warm.spare.as_ref().filter(|s| s.proc.is_some() && s.id != old).map(|s| s.id.clone());
        if let Some(id) = running {
            return id;
        }
    }
    panic!("no new spare started");
}

fn spare_opts(f: &Fixture) -> (String, Option<String>, Option<String>) {
    let inner = f.manager.inner();
    let s = inner.warm.spare.as_ref().unwrap();
    (s.cwd.clone(), s.model.clone(), s.effort.clone())
}

/// s193 (pc, cb-55fdf4f2): the phone keeps Opus / High picked, so every create missed the
/// Default spare and cold-started (trust dialog and all). The spare now follows the options of
/// the last create: the Default spare is swapped for an Opus / High one, which the next such
/// create adopts; a Default create turns it back.
#[test]
fn the_spare_follows_the_last_create_options() {
    let f = fixture_tuned(fake_claude, |c| {
        c.prewarm = true;
        c.max_live = 6;
    });
    let m = &f.manager;
    let home = f.home.to_string_lossy().into_owned();
    m.touch();
    let first = warm_up(&f);
    let first_proc = m.inner().warm.spare.as_ref().unwrap().proc.clone().unwrap();
    assert_eq!(spare_opts(&f), (home.clone(), None, None), "no create yet: the Default spare");
    let guest = json!({"cwd": home, "model": "opus", "effort": "high"});
    let cold = m.create(&guest).unwrap()["session"]["id"].as_str().unwrap().to_owned();
    assert_ne!(cold, first, "other options: a cold start");
    // The cold chat gets past its start; the Default spare is swapped for an Opus / High one.
    f.advance(START_FAST_S as u64 + 1);
    let second = next_spare(&f, &first);
    assert!(gone(&first_proc), "the Default spare is killed");
    assert!(m.sessions(false).unwrap().iter().all(|s| s["id"] != first.as_str()), "never listed");
    assert_eq!(spare_opts(&f), (home.clone(), Some("opus".into()), Some("high".into())));
    assert_eq!(warm_up(&f), second);
    let made = m.create(&guest).unwrap();
    assert_eq!(made["session"]["id"], second.as_str(), "the same options again adopt the spare");
    assert_eq!((made["session"]["model"].as_str(), made["session"]["effort"].as_str()), (Some("opus"), Some("high")));
    m.tick();
    assert_eq!(f.state(&second), "idle");
    // The next spare keeps those options; a Default create (cold, the spare is Opus) turns it back.
    let third = next_spare(&f, &second);
    assert_eq!(spare_opts(&f).1.as_deref(), Some("opus"));
    let default = m.create(&json!({"cwd": home})).unwrap()["session"]["id"].as_str().unwrap().to_owned();
    assert_ne!(default, third);
    f.advance(START_FAST_S as u64 + 1);
    let fourth = next_spare(&f, &third);
    assert_eq!(spare_opts(&f), (home.clone(), None, None));
    assert_eq!(warm_up(&f), fourth);
    assert_eq!(m.create(&json!({"cwd": home})).unwrap()["session"]["id"], fourth.as_str());
    m.host.kill_all();
}

/// A learned folder that is gone again: the spare stays in (or goes back to) the default folder.
#[test]
fn a_learned_folder_that_is_gone_keeps_the_default_spare() {
    let f = fixture_tuned(fake_claude, |c| {
        c.prewarm = true;
        c.max_live = 6;
    });
    let m = &f.manager;
    let home = f.home.to_string_lossy().into_owned();
    let other = f.home.join("proj");
    std::fs::create_dir_all(&other).unwrap();
    let mut old = new_session(&other.to_string_lossy(), None, None, 1.0, "aaaaaaaa-0000-0000-0000-000000000001");
    old["state"] = json!("stopped");
    m.inner().reg.put(old);
    m.touch();
    let first = warm_up(&f);
    let cold = m.create(&json!({"cwd": other.to_string_lossy()})).unwrap()["session"]["id"].as_str().unwrap().to_owned();
    assert_ne!(cold, first);
    // The folder goes away again: the Default spare in the default folder is what is wanted,
    // so it is kept (not swapped for one that cannot start).
    std::fs::remove_dir_all(&other).unwrap();
    f.advance(START_FAST_S as u64 + 1);
    for _ in 0..20 {
        m.tick();
        std::thread::sleep(Duration::from_millis(25));
    }
    assert_eq!(spare_id(&f).as_deref(), Some(first.as_str()), "the default spare stays");
    assert_eq!(spare_opts(&f), (home.clone(), None, None));
    assert_eq!(m.create(&json!({"cwd": home})).unwrap()["session"]["id"], first.as_str());
    m.host.kill_all();
}

#[test]
fn one_spare_at_most_never_listed_published_or_counted() {
    let f = warm_fixture(); // max_live 2
    let m = &f.manager;
    let home = f.home.to_string_lossy().into_owned();
    let cursor = m.bus.cursor();
    m.touch();
    let spare = warm_up(&f);
    // Many ticks, the orphan check included: still that one spare.
    for _ in 0..3 {
        f.advance(3);
        for _ in 0..5 {
            m.tick();
            std::thread::sleep(Duration::from_millis(20));
        }
    }
    assert_eq!(spare_id(&f).as_deref(), Some(spare.as_str()));
    assert_eq!(cb_procs(&f), vec![pty_name(&spare)], "one process, not killed as an orphan");
    assert!(m.sessions(false).unwrap().is_empty() && m.sessions(true).unwrap().is_empty());
    assert!(m.get(&spare).is_err(), "not a session");
    assert_eq!(m.active_count(&m.inner()), 0);
    let events = m.bus.since(Some(&cursor)).0.unwrap();
    assert!(!events.iter().any(|(_, _, data)| data.contains(&spare)), "nothing published about it");
    // It never takes a slot: max_live sessions still fit next to it.
    let a = m.create(&json!({"cwd": home, "model": "opus"})).unwrap()["session"]["id"].as_str().unwrap().to_owned();
    let b = m.create(&json!({"cwd": home, "model": "opus"})).unwrap()["session"]["id"].as_str().unwrap().to_owned();
    assert!(a != spare && b != spare);
    // At the cap it can't be used: it goes (no extra Claude for nothing).
    let proc = m.host.get(&pty_name(&spare)).unwrap();
    m.tick();
    assert!(spare_id(&f).is_none());
    assert!(gone(&proc));
    m.tick();
    assert!(spare_id(&f).is_none(), "none while the cap is reached");
    m.host.kill_all();
}

#[test]
fn the_spare_dies_with_its_files_once_the_app_is_idle_and_returns_on_use() {
    let f = warm_fixture();
    let m = &f.manager;
    m.touch();
    let spare = warm_up(&f);
    let proc = m.host.get(&pty_name(&spare)).unwrap();
    assert!(f.root.join(&spare).join("settings.json").exists());
    f.advance(ACTIVE_WINDOW as u64 - 10);
    m.tick();
    assert_eq!(spare_id(&f).as_deref(), Some(spare.as_str()), "still in the window");
    f.advance(11);
    m.tick();
    assert!(spare_id(&f).is_none());
    assert!(gone(&proc), "killed");
    assert!(m.host.get(&pty_name(&spare)).is_none());
    assert!(!f.root.join(&spare).exists(), "its settings/hooks dir is removed");
    for _ in 0..5 {
        m.tick();
    }
    assert!(spare_id(&f).is_none() && cb_procs(&f).is_empty(), "none while idle");
    m.touch();
    let again = spare_running(&f);
    assert_ne!(again, spare);
    m.host.kill_all();
}

#[test]
fn no_spare_when_switched_off_or_never_used() {
    let off = fixture(); // CboxConf default: prewarm off
    off.manager.touch();
    let idle = warm_fixture(); // on, but the app never asked anything
    for _ in 0..10 {
        off.manager.tick();
        idle.manager.tick();
        std::thread::sleep(Duration::from_millis(20));
    }
    assert!(spare_id(&off).is_none() && cb_procs(&off).is_empty());
    assert!(spare_id(&idle).is_none() && cb_procs(&idle).is_empty());
    // A create cold-starts as before.
    let home = off.home.to_string_lossy().into_owned();
    let id = off.manager.create(&json!({"cwd": home})).unwrap()["session"]["id"].as_str().unwrap().to_owned();
    assert_eq!(cb_procs(&off), vec![pty_name(&id)]);
    off.manager.host.kill_all();
}

#[test]
fn shutdown_kills_the_spare() {
    let f = warm_fixture();
    f.manager.touch();
    let spare = spare_running(&f);
    let proc = f.manager.host.get(&pty_name(&spare)).unwrap();
    f.manager.shutdown();
    assert!(spare_id(&f).is_none());
    assert!(gone(&proc));
}

#[test]
fn the_spare_answers_the_trust_dialog_itself() {
    let f = fixture_tuned(
        |dir| {
            let path = dir.join("fake-claude");
            let trust = "printf '\\033[2J\\033[H Do you trust the files in this folder?\\r\\n > No, exit\\r\\n   Yes, I trust this folder\\r\\n'\n\
                         stty raw -echo\ndd bs=1 count=3 >/dev/null 2>&1\nsleep 0.3\n\
                         printf '\\033[2J\\033[H Do you trust the files in this folder?\\r\\n   No, exit\\r\\n > Yes, I trust this folder\\r\\n'\n\
                         dd bs=1 count=1 >/dev/null 2>&1";
            std::fs::write(&path, claude_script(dir, trust)).unwrap();
            use std::os::unix::fs::PermissionsExt;
            std::fs::set_permissions(&path, std::fs::Permissions::from_mode(0o755)).unwrap();
            path
        },
        |c| c.prewarm = true,
    );
    let m = &f.manager;
    let home = f.home.to_string_lossy().into_owned();
    m.touch();
    let spare = spare_running(&f);
    assert!(f.wait_screen(&spare, "Yes, I trust"));
    // Down, then Enter: Claude's own screen comes up with no session around. The fake takes
    // 0.3 s (real) to redraw after the Down, like a loaded PC: the test clock only moves on once
    // the screen took the last key (it jumps 1 s a tick, past TRUST_RETRY, so it must not outrun
    // the fake's real time; this flaked as 3 tries under load).
    let tries = || m.inner().warm.spare.as_ref().map_or(0, |s| s.trust_tries);
    let past = (0..200).any(|_| {
        f.advance(1);
        let (sent, before) = (tries(), f.screen(&spare));
        m.tick();
        if tries() > sent {
            let _ = (0..200).any(|_| {
                std::thread::sleep(Duration::from_millis(25));
                f.screen(&spare) != before
            });
        }
        std::thread::sleep(Duration::from_millis(30));
        f.screen(&spare).contains("Claude ready")
    });
    assert!(past, "{}", f.screen(&spare));
    assert_eq!(m.inner().warm.spare.as_ref().unwrap().trust_tries, 2);
    assert_eq!(warm_up(&f), spare);
    let id = m.create(&json!({"cwd": home})).unwrap()["session"]["id"].as_str().unwrap().to_owned();
    assert_eq!(id, spare);
    m.tick();
    assert_eq!(f.state(&id), "idle");
    m.host.kill_all();
}

#[test]
fn a_ready_spare_skips_the_start_waits_with_the_real_paste_delay() {
    // Real paste_delay (1.5 s): a cold start waits it after SessionStart; the adopted ready spare
    // already held its empty input box that long, so its session is idle on the very next tick.
    let f = fixture_tuned(fake_claude, |c| {
        c.prewarm = true;
        c.paste_delay = 1.5;
    });
    let m = &f.manager;
    let home = f.home.to_string_lossy().into_owned();
    m.touch();
    let spare = spare_running(&f);
    let launch = m.inner().warm.spare.as_ref().unwrap().launch.clone();
    hook::append(&f.root, &spare, &json!({"event": "SessionStart", "session_id": spare, "launch": launch})).unwrap();
    let ready = (0..200).any(|_| {
        m.tick();
        f.advance(1);
        std::thread::sleep(Duration::from_millis(25));
        m.inner().warm.spare.as_ref().is_some_and(|s| s.ready_at > 0.0)
    });
    assert!(ready, "{}", f.screen(&spare));
    f.advance(30); // a spare that waited a while
    m.tick();
    let id = m.create(&json!({"cwd": home})).unwrap()["session"]["id"].as_str().unwrap().to_owned();
    assert_eq!(id, spare);
    assert_eq!(m.pace(), FAST_POLL, "the monitor's next tick comes fast");
    m.tick(); // same clock second
    assert_eq!(f.state(&id), "idle");
    // A cold start at the same settings is still starting after its SessionStart on that tick.
    let cold = m.create(&json!({"cwd": home, "model": "opus"})).unwrap()["session"]["id"].as_str().unwrap().to_owned();
    f.hook(&cold, json!({"event": "SessionStart", "session_id": cold}));
    m.tick();
    assert_eq!(f.state(&cold), "starting");
    m.host.kill_all();
}

/// Review P3: a started spare whose box briefly stops looking empty is waited for again, never
/// dropped as "not ready in time" (with a hold and a fresh spawn) long after its launch.
#[test]
fn a_started_spare_is_never_dropped_as_not_ready_in_time() {
    let f = warm_fixture();
    let m = &f.manager;
    m.touch();
    let spare = warm_up(&f);
    {
        // Its box blinked out of the empty state on the last tick (a redraw, a tip line).
        let mut inner = m.inner();
        let s = inner.warm.spare.as_mut().unwrap();
        s.composer_at = 0.0;
        s.ready_at = 0.0;
    }
    f.advance(m.conf.start_timeout as u64 + 5);
    m.touch();
    m.tick();
    assert_eq!(spare_id(&f).as_deref(), Some(spare.as_str()), "a started spare stays");
    assert_eq!(m.inner().warm.fails, 0, "no failure counted");
    // It gets ready again (paste_delay 0 here).
    let ready = (0..100).any(|_| {
        m.tick();
        std::thread::sleep(Duration::from_millis(20));
        m.inner().warm.spare.as_ref().is_some_and(|s| s.ready_at > 0.0)
    });
    assert!(ready, "{}", f.screen(&spare));
    m.host.kill_all();
}

/// A "claude" that is logged out: every spare fails at once.
fn logged_out_claude(dir: &Path) -> PathBuf {
    let path = dir.join("fake-claude");
    std::fs::write(&path, "#!/bin/sh\nprintf 'Not logged in. Please run /login\\r\\n'\nexec sleep 60\n").unwrap();
    use std::os::unix::fs::PermissionsExt;
    std::fs::set_permissions(&path, std::fs::Permissions::from_mode(0o755)).unwrap();
    path
}

/// The hold after a spare failure (seconds from now); fails until a spare failed.
fn failed_spare_hold(f: &Fixture) -> f64 {
    let m = &f.manager;
    let before = m.inner().warm.fails;
    for _ in 0..400 {
        m.touch();
        m.tick();
        std::thread::sleep(Duration::from_millis(20));
        let inner = m.inner();
        if inner.warm.fails > before && inner.warm.spare.is_none() {
            return inner.warm.hold_until - m.now();
        }
    }
    panic!("the spare never failed");
}

/// Review P3: Claude logged out on the PC: spares back off 2, 4, 8 ... min (30 at most), not one
/// every 2 minutes while the app is open.
#[test]
fn failed_spares_back_off_exponentially_up_to_30_minutes() {
    let f = fixture_tuned(logged_out_claude, |c| c.prewarm = true);
    let m = &f.manager;
    let mut holds = Vec::new();
    for _ in 0..6 {
        let hold = failed_spare_hold(&f);
        holds.push(hold);
        // Nothing during the hold.
        f.advance(hold as u64 - 1);
        m.touch();
        m.tick();
        assert!(spare_id(&f).is_none(), "held off after {holds:?}");
        f.advance(1);
    }
    assert_eq!(holds, vec![120.0, 240.0, 480.0, 960.0, 1800.0, 1800.0]);
    m.host.kill_all();
}

/// The backoff ends once Claude started fine: a spare got ready, or a session started.
#[test]
fn the_backoff_resets_on_a_ready_spare_or_a_started_session() {
    let f = warm_fixture();
    let m = &f.manager;
    m.inner().warm.fails = 4;
    m.touch();
    let spare = warm_up(&f);
    assert_eq!(m.inner().warm.fails, 0, "a ready spare resets it");
    // A session that starts (not the spare: other options) resets it too.
    m.inner().warm.fails = 4;
    let home = f.home.to_string_lossy().into_owned();
    let id = m.create(&json!({"cwd": home, "model": "opus"})).unwrap()["session"]["id"].as_str().unwrap().to_owned();
    assert_ne!(id, spare);
    assert_eq!(m.inner().warm.fails, 4, "not before it started");
    f.hook(&id, json!({"event": "SessionStart", "session_id": id}));
    let reset = (0..100).any(|_| {
        m.tick();
        std::thread::sleep(Duration::from_millis(20));
        m.inner().warm.fails == 0
    });
    assert!(reset, "a started session resets it: {}", f.state(&id));
    m.host.kill_all();
}

/// Review P3: a create whose Claude spawned but the registry turned unreadable meanwhile (503)
/// leaves no `cbox/<id>` dir behind.
#[test]
fn a_create_refused_after_its_spawn_leaves_no_session_dir() {
    let f = fixture();
    let m = &f.manager;
    let home = f.home.to_string_lossy().into_owned();
    let dirs = || -> Vec<String> {
        std::fs::read_dir(&f.root).map(|d| d.filter_map(|e| e.ok()).filter(|e| e.path().is_dir())
            .map(|e| e.file_name().to_string_lossy().into_owned()).collect()).unwrap_or_default()
    };
    let before = dirs();
    m.block_on_spawn.store(true, Ordering::SeqCst);
    let e = m.create(&json!({"cwd": home})).unwrap_err();
    m.block_on_spawn.store(false, Ordering::SeqCst);
    assert_eq!(e.status, 503, "{}", e.message);
    assert_eq!(dirs(), before, "no session dir left");
    assert!((0..200).any(|_| {
        std::thread::sleep(Duration::from_millis(25));
        cb_procs(&f).is_empty()
    }), "its Claude is killed");
    m.host.kill_all();
}


/// 1.9.2 live (pc, laptop): a create waited for the monitor's next tick (up to `conf.poll`,
/// 0.25-0.5 s measured on the reference app with a real Claude) before the adopted spare's first message
/// went in. A create wakes the monitor: typed at once, whatever the monitor's pace.
#[test]
fn a_create_wakes_the_monitor_so_the_first_message_goes_in_at_once() {
    let f = fixture_tuned(fake_claude, |c| {
        c.prewarm = true;
        c.poll = Duration::from_secs(3);
    });
    let m = &f.manager;
    let home = f.home.to_string_lossy().into_owned();
    m.touch();
    let spare = warm_up(&f);
    let _monitor = m.spawn_monitor().unwrap();
    std::thread::sleep(Duration::from_millis(300)); // it ticked and sleeps its 3 s now
    let t0 = std::time::Instant::now();
    let id = m.create(&json!({"cwd": home, "text": "hello there"})).unwrap()["session"]["id"].as_str().unwrap().to_owned();
    assert_eq!(id, spare);
    let typed = (0..60).any(|_| {
        std::thread::sleep(Duration::from_millis(25));
        f.screen(&id).contains("hello there")
    });
    assert!(typed, "not typed {:.2}s after the create: {}", t0.elapsed().as_secs_f64(), f.screen(&id));
    m.host.kill_all();
}

/// 1.9.2 live: Stop was read up to `conf.poll` after Claude wrote it (0.4 s measured), so a
/// short reply went idle late. A turn a phone message started keeps the monitor fast a while.
#[test]
fn a_turn_a_phone_message_just_started_keeps_the_monitor_fast() {
    let f = fixture();
    let m = &f.manager;
    let home = f.home.to_string_lossy().into_owned();
    let id = m.create(&json!({"cwd": home})).unwrap()["session"]["id"].as_str().unwrap().to_owned();
    f.hook(&id, json!({"event": "SessionStart", "session_id": id}));
    assert!(f.tick_until(&id, "idle"));
    f.advance(START_FAST_S as u64 + 1);
    m.send(&id, &json!({"text": "zqping", "client_id": "c1"})).unwrap();
    assert!((0..200).any(|_| {
        m.tick();
        std::thread::sleep(Duration::from_millis(25));
        f.screen(&id).contains("zqping")
    }));
    f.hook(&id, json!({"event": "UserPromptSubmit", "session_id": id, "prompt": "zqping"}));
    assert!(f.tick_until(&id, "working"));
    assert!(f.ticks_until(|| f.delivery(&id, "c1") == "delivered"), "{}", f.delivery(&id, "c1"));
    assert_eq!(m.pace(), FAST_POLL, "the turn's Stop is read within a fast tick");
    f.advance(FAST_CAP_S as u64 + 1);
    assert_eq!(m.pace(), m.conf.poll, "a long turn goes back to the usual pace");
    m.host.kill_all();
}

/// The replacement spare waits while a chat is starting: its Claude start (seconds of CPU on
/// pc) never competes with the adopted Claude taking its first message.
#[test]
fn no_new_spare_starts_while_a_chat_is_starting() {
    let f = fixture_tuned(fake_claude, |c| {
        c.prewarm = true;
        c.max_live = 3;
    });
    let m = &f.manager;
    let home = f.home.to_string_lossy().into_owned();
    m.touch();
    // A cold start (not Default options) is starting: no spare meanwhile.
    let cold = m.create(&json!({"cwd": home, "model": "opus"})).unwrap()["session"]["id"].as_str().unwrap().to_owned();
    for _ in 0..20 {
        m.tick();
        std::thread::sleep(Duration::from_millis(25));
    }
    assert_eq!(f.state(&cold), "starting");
    assert_eq!(spare_id(&f), None, "no spare while a chat starts");
    f.hook(&cold, json!({"event": "SessionStart", "session_id": cold}));
    assert!(f.tick_until(&cold, "idle"));
    let spare = spare_running(&f);
    assert_ne!(spare, cold);
    m.host.kill_all();
}
