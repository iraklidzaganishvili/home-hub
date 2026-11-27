//! One pre-warmed spare Claude (cbox.json `prewarm`, default on), so a new Default chat is ready at
//! once instead of after Claude's cold start + trust dialog (~6-8 s on the user's PC, 1.9.2 slow slice).
//!
//! The spare is a normal box launch (same argv, settings, hooks, env, `cb-<id>` process under the
//! pty host's kill-on-close job) of a pre-assigned id, that is not in the registry: never listed,
//! never published, never counted toward `max_live`, and the monitor's orphan killer leaves it
//! alone. Its folder, model and effort are those of the last create (s193: the phone keeps
//! Opus / High picked, so a Default-only spare was never taken); before any create, the default
//! folder (`cwds[0]`) with the Default model and effort. A learned folder that is gone again falls
//! back to the default one. The monitor answers its trust dialog and watches for Claude's empty
//! input box. A create with exactly the spare's options (folder, model, effort; a create never
//! resumes) adopts it: its id becomes the session's, and a spare that was ready starts its session
//! already past the start phase. Anything else cold-starts as before, and the spare is swapped on
//! a later tick for one with the new options (killed with its process tree, like any dropped
//! spare). A new spare starts on a later tick.
//!
//! A spare exists only while the phone app was used in the last [`ACTIVE_WINDOW`] (any
//! authenticated `/api/cbox` request, [`Manager::touch`]) and while one more session fits under
//! `max_live`; then it is killed with its process tree. Claude writes no transcript before the
//! first message (checked with Claude Code 2.1.330: idle 8 s with `--session-id`, no
//! `<sid>.jsonl`), so a spare leaves no empty chat anywhere; its own `cbox/<id>` dir is removed.
//! Mux hosting (WP-C): the spare is a pane in the mux's background workspace (`spawn_launch`), a
//! drop kills that pane (`kill_now` → kill-pane, run-claude's Job takes the tree), and its Claude
//! is a host process, so the server's own-pid list keeps it out of PC-chat discovery. A spare
//! re-adopted by a restarted agent is no spare any more: the orphan sweep kills it.
//! A child module of `sessions` (it uses the manager's private state).

use super::*;

/// The phone app counts as in use this long after its last cbox request (the user's PC is their working
/// machine: no extra Claude stays around once the app is put away).
pub(super) const ACTIVE_WINDOW: f64 = 15.0 * 60.0;
/// After a spare failed (spawn error, exit, logged out, not ready in time): none for this long,
/// doubled after each further failure in a row (2, 4, 8 ... min) up to [`RETRY_MAX`], so a logged-out
/// Claude is not spawned every 2 minutes while the app is open. A spare that gets ready or a
/// session that starts resets it.
pub(super) const RETRY_AFTER: f64 = 120.0;
pub(super) const RETRY_MAX: f64 = 30.0 * 60.0;
/// The ready-screen fallback (no SessionStart hook seen) holds only this long after the launch,
/// like the start phase.
const READY_FALLBACK: f64 = 2.0;

/// The spare slot (in `Inner`).
#[derive(Default)]
pub(super) struct Warm {
    pub spare: Option<Spare>,
    /// No spare starts before then (the last one failed).
    pub hold_until: f64,
    /// Spare failures in a row (the hold doubles with each).
    pub fails: u32,
    /// The options of the last create (None: none since the agent started): the next spare's.
    pub want: Option<SpareOpts>,
}

/// A spare's launch options: folder, model, effort (None = Default).
#[derive(Clone, Debug, PartialEq)]
pub(super) struct SpareOpts {
    pub cwd: String,
    pub model: Option<String>,
    pub effort: Option<String>,
}

impl SpareOpts {
    fn same(&self, cwd: &str, model: Option<&str>, effort: Option<&str>) -> bool {
        norm_path(&self.cwd) == norm_path(cwd) && self.model.as_deref() == model && self.effort.as_deref() == effort
    }
}

impl Warm {
    /// A spare failed at `now`: hold the next one off, longer each time in a row.
    pub(super) fn failed(&mut self, now: f64) {
        self.fails = self.fails.saturating_add(1);
        let hold = RETRY_AFTER * 2f64.powi(self.fails.min(16) as i32 - 1);
        self.hold_until = now + hold.min(RETRY_MAX);
    }

    /// Claude started fine (a spare got ready, a session started): failures are forgotten.
    pub(super) fn worked(&mut self) {
        self.fails = 0;
    }
}

pub(super) struct Spare {
    pub(super) id: String,
    pub(super) cwd: String,
    pub(super) model: Option<String>,
    pub(super) effort: Option<String>,
    /// The launch id (`HOME_HUB_CBOX_LAUNCH`) of its hooks.
    pub(super) launch: String,
    pub(super) launched: f64,
    /// None while its spawn runs (on a thread of its own).
    pub(super) proc: Option<Arc<PtyProc>>,
    pub(super) trust_seen: f64,
    pub(super) last_trust: f64,
    pub(super) trust_key: Option<&'static [u8]>,
    pub(super) trust_tries: u8,
    /// SessionStart (or the ready screen) seen at (0 = not yet).
    pub(super) started_at: f64,
    /// Since when Claude's empty input box shows on a current frame (0 = not now).
    pub(super) composer_at: f64,
    /// Started and the empty box held `paste_delay` (0 = not ready).
    pub(super) ready_at: f64,
}

impl Manager {
    /// An authenticated `/api/cbox` request: the phone app is in use (routes call it on every one).
    pub fn touch(&self) {
        self.used.store(self.now().to_bits(), Ordering::SeqCst);
    }

    /// When the phone app last made a cbox request (0 = not since the agent started).
    pub fn used_at(&self) -> f64 {
        f64::from_bits(self.used.load(Ordering::SeqCst))
    }

    pub(super) fn is_spare(inner: &Inner, id: &str) -> bool {
        inner.warm.spare.as_ref().is_some_and(|s| s.id == id)
    }

    /// Why no spare should run now (None = one should).
    fn spare_unwanted(&self, inner: &Inner, now: f64) -> Option<&'static str> {
        let used = self.used_at();
        if !self.conf.prewarm {
            Some("prewarm is off")
        } else if inner.blocked {
            Some("registry unreadable")
        } else if used <= 0.0 || now - used > ACTIVE_WINDOW {
            Some("phone app idle")
        } else if self.active_count(inner) >= self.conf.max_live {
            Some("no free session slot")
        } else if self.conf.cwds.first().is_none_or(String::is_empty) {
            Some("no default folder")
        } else {
            None
        }
    }

    /// The learned folder and whether it exists, checked WITHOUT the manager lock (feedback P2: a slow
    /// or offline drive must not stall every request behind `inner`). Take it before locking.
    fn learned_dir(&self) -> Option<(String, bool)> {
        let cwd = self.inner().warm.want.as_ref()?.cwd.clone();
        let exists = Path::new(&cwd).is_dir();
        Some((cwd, exists))
    }

    /// The options the spare should have now: the last create's, or the default folder with the
    /// Default model and effort (before any create, or once the learned folder is gone). `learned`
    /// = [`Manager::learned_dir`]; a folder learned since then counts as there (its create checked it).
    fn spare_wanted(&self, inner: &Inner, learned: &Option<(String, bool)>) -> SpareOpts {
        let default = SpareOpts { cwd: self.conf.cwds.first().cloned().unwrap_or_default(), model: None, effort: None };
        match &inner.warm.want {
            Some(want) if learned.as_ref().is_none_or(|(cwd, exists)| *exists || norm_path(cwd) != norm_path(&want.cwd)) => want.clone(),
            Some(want) => SpareOpts { cwd: default.cwd, ..want.clone() },
            None => default,
        }
    }

    /// A chat started in the last [`START_FAST_S`] is still starting: a new spare waits (its
    /// Claude start, seconds of CPU on pc, would compete with that chat taking its first message).
    fn chat_starting(inner: &Inner, now: f64) -> bool {
        inner.rt.iter().any(|(id, rt)| {
            now - rt.launched < START_FAST_S && inner.reg.sessions.get(id).is_some_and(|s| state_of(s) == "starting")
        })
    }

    /// Monitor tick: start, drive or drop the spare.
    pub(super) fn warm_tick(&self) {
        let now = self.now();
        let learned = self.learned_dir();
        let mut inner = self.inner();
        let unwanted = self.spare_unwanted(&inner, now);
        let Some(spare) = inner.warm.spare.as_mut() else {
            // Only a new spare waits for a starting chat (a running one is kept).
            if unwanted.is_none() && now >= inner.warm.hold_until && !Self::chat_starting(&inner, now) {
                drop(inner);
                self.warm_start();
            }
            return;
        };
        let Some(proc) = spare.proc.clone() else { return }; // its spawn is still running
        if let Some(why) = unwanted {
            self.warm_drop(inner, why, false);
            return;
        }
        // A create with other options came: this spare would never be taken. A new one with
        // those options starts on a later tick (after the chat that just started, see
        // `chat_starting`).
        let wanted = self.spare_wanted(&inner, &learned);
        let spare = inner.warm.spare.as_mut().expect("the spare");
        if !wanted.same(&spare.cwd, spare.model.as_deref(), spare.effort.as_deref()) {
            self.warm_drop(inner, "other options asked for", false);
            return;
        }
        if proc.exit_code().is_some() {
            self.warm_drop(inner, "exited", true);
            return;
        }
        let screen = proc.capture(60);
        if logged_out(&screen) {
            self.warm_drop(inner, "logged out", true);
            return;
        }
        // Only until it started: a started spare whose box briefly stops looking empty (a redraw,
        // a tip line) waits for it again, never "not ready in time" long after its launch.
        if spare.started_at == 0.0 && now - spare.launched > self.conf.start_timeout {
            self.warm_drop(inner, "not ready in time", true);
            return;
        }
        if let Some(keys) = trust_keys(&screen) {
            if spare.trust_seen == 0.0 {
                spare.trust_seen = now;
            }
            if trust_due(keys, spare.trust_key, spare.trust_seen, spare.last_trust, spare.trust_tries, now) {
                spare.trust_tries += 1;
                spare.last_trust = now;
                spare.trust_key = Some(keys);
                let _ = proc.write_nowait(keys);
            }
            spare.composer_at = 0.0;
            spare.ready_at = 0.0;
            return;
        }
        if spare.started_at == 0.0
            && ((ready_screen(&screen) && now - spare.launched >= READY_FALLBACK) || self.spare_hooked(spare))
        {
            spare.started_at = now;
        }
        if spare.started_at == 0.0 {
            return;
        }
        let empty = proc.frame_current() && matches!(classify(&proc.capture(SCREEN), None), Screen::Input(t) if input_empty(&t));
        if !empty {
            spare.composer_at = 0.0;
            spare.ready_at = 0.0;
            return;
        }
        if spare.composer_at == 0.0 {
            spare.composer_at = now;
        }
        if spare.ready_at == 0.0 && now - spare.composer_at >= self.conf.paste_delay {
            spare.ready_at = now;
            inner.warm.worked();
            let spare = inner.warm.spare.as_ref().expect("the spare");
            (self.log)(&format!("cbox {}: warm spare ready ({:.1}s after launch)", pty_name(&spare.id), now - spare.launched));
        }
    }

    /// The spare's SessionStart hook row came (read without consuming: the session that adopts
    /// it reads the same rows).
    fn spare_hooked(&self, spare: &Spare) -> bool {
        let Some(text) = hook::hooks_path(&self.conf.root, &spare.id).and_then(|p| std::fs::read_to_string(p).ok()) else {
            return false;
        };
        text.lines().filter_map(|l| serde_json::from_str::<Value>(l).ok())
            .any(|r| r["event"] == "SessionStart" && r["launch"].as_str() == Some(spare.launch.as_str()))
    }

    /// Reserve and spawn a new spare (the spawn runs on its own thread, like a create's without
    /// the lock).
    fn warm_start(&self) {
        let Some(me) = self.me.upgrade() else { return };
        let learned = self.learned_dir();
        let wanted = self.spare_wanted(&self.inner(), &learned);
        let SpareOpts { cwd, model, effort } = wanted;
        if !Path::new(&cwd).is_dir() {
            return; // checked without the lock (as check_cwd does)
        }
        let now = self.now();
        let mut inner = self.inner();
        if inner.warm.spare.is_some() || self.spare_unwanted(&inner, now).is_some() || now < inner.warm.hold_until {
            return;
        }
        if !self.spare_wanted(&inner, &learned).same(&cwd, model.as_deref(), effort.as_deref()) {
            return; // a create came in between: the next tick starts the right one
        }
        let id = self.fresh_id(&inner);
        let session = self.fresh_session(&id, &cwd, model.as_deref(), effort.as_deref());
        let plan = match self.reserve_launch(&mut inner, &session, false) {
            Ok(plan) => plan,
            Err(_) => {
                inner.rt.remove(&id);
                return;
            }
        };
        inner.warm.spare = Some(Spare {
            id: id.clone(),
            cwd,
            model,
            effort,
            launch: plan.launch.clone(),
            launched: now,
            proc: None,
            trust_seen: 0.0,
            last_trust: 0.0,
            trust_key: None,
            trust_tries: 0,
            started_at: 0.0,
            composer_at: 0.0,
            ready_at: 0.0,
        });
        drop(inner);
        let runner = me.clone();
        if std::thread::Builder::new().name("cbox-prewarm".into()).spawn(move || runner.warm_spawned(plan)).is_err() {
            // No thread: give the slot back (nothing was spawned).
            let mut inner = me.inner();
            Self::end_launch(&mut inner, &id);
            inner.rt.remove(&id);
            inner.warm.spare = None;
            inner.warm.failed(now);
        }
    }

    fn warm_spawned(&self, plan: LaunchPlan) {
        let id = plan.id.clone();
        let spawned = self.spawn_launch(plan);
        let now = self.now();
        let mut inner = self.inner();
        Self::end_launch(&mut inner, &id);
        let mine = Self::is_spare(&inner, &id);
        match spawned {
            Ok((proc, _)) if mine => {
                if let Some(spare) = inner.warm.spare.as_mut() {
                    spare.proc = Some(proc);
                    spare.launched = now;
                }
            }
            Ok((proc, _)) => {
                // Dropped while it spawned (the app went idle, the agent is stopping).
                inner.rt.remove(&id);
                drop(inner);
                self.kill_now(proc);
                let _ = std::fs::remove_dir_all(self.conf.root.join(&id));
            }
            Err(_) => {
                inner.rt.remove(&id);
                if mine {
                    inner.warm.spare = None;
                    inner.warm.failed(now);
                }
                drop(inner);
                let _ = std::fs::remove_dir_all(self.conf.root.join(&id));
            }
        }
    }

    /// Kill the spare with its process tree and remove its files. `hold`: it failed, none for a
    /// while ([`Warm::failed`]).
    fn warm_drop(&self, mut inner: MutexGuard<'_, Inner>, why: &str, hold: bool) {
        let Some(spare) = inner.warm.spare.take() else { return };
        if hold {
            let now = self.now();
            inner.warm.failed(now);
        }
        inner.rt.remove(&spare.id);
        drop(inner);
        (self.log)(&format!("cbox {}: warm spare dropped ({why})", pty_name(&spare.id)));
        if let Some(proc) = spare.proc {
            self.kill_now(proc); // a failed kill: the orphan killer gets it (no longer the spare)
            let _ = std::fs::remove_dir_all(self.conf.root.join(&spare.id));
        } // still spawning: its thread finds the slot empty and cleans up
    }

    /// The agent stops: no spare outlives it.
    pub(super) fn warm_off(&self) {
        self.warm_drop(self.inner(), "agent stopping", false);
    }

    /// The spare, if a create of `cwd`/`model`/`effort` may take it (its exact options, its Claude
    /// running). Taken out of the slot: the caller makes it a session. Either way these options
    /// are the next spare's (the phone keeps its picks, so the next create likely asks the same).
    pub(super) fn take_spare(&self, inner: &mut Inner, cwd: &str, model: Option<&str>, effort: Option<&str>)
        -> Option<(Spare, Arc<PtyProc>)> {
        inner.warm.want = Some(SpareOpts { cwd: cwd.to_owned(), model: model.map(str::to_owned), effort: effort.map(str::to_owned) });
        let spare = inner.warm.spare.as_ref()?;
        let proc = spare.proc.clone().filter(|p| p.exit_code().is_none())?;
        if !(SpareOpts { cwd: spare.cwd.clone(), model: spare.model.clone(), effort: spare.effort.clone() }).same(cwd, model, effort) {
            return None;
        }
        let spare = inner.warm.spare.take()?;
        Some((spare, proc))
    }

    /// After `commit_launch` of an adopted spare: what the spare's start already did carries over
    /// (its trust-dialog keys, its start, the input box it saw empty), so the start phase goes on
    /// from there (a ready spare: idle on the next tick, a first message typed at once).
    pub(super) fn warm_adopted(&self, inner: &mut Inner, id: &str, spare: &Spare) {
        let now = self.now();
        let rt = self.runtime(inner, id);
        // A started spare keeps `launched` = now (commit_launch): the monitor ticks fast for the
        // start window, so the next tick (idle, or the first message typed) comes within 100 ms.
        // One still starting keeps its real launch for the start deadline and ready fallback.
        if spare.started_at == 0.0 {
            rt.launched = spare.launched;
        }
        rt.trust_seen = spare.trust_seen;
        rt.last_trust = spare.last_trust;
        rt.trust_key = spare.trust_key;
        rt.trust_tries = spare.trust_tries;
        if spare.started_at > 0.0 {
            rt.started = true;
            rt.started_at = spare.started_at;
            rt.composer_at = spare.composer_at;
        }
        let how = if spare.ready_at > 0.0 { "ready" } else { "still starting" };
        (self.log)(&format!("cbox {}: adopted the warm spare ({how}, {:.1}s after its launch)", pty_name(id), now - spare.launched));
    }
}
