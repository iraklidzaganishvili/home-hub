//! Computer chats in tmux mode (pc-arch, design `the Linux design notes` §3.3, §5, §6): which chats
//! are listed, which tmux pane each one's keys are bound to, their prompt cards, and Show on PC.
//!
//! A chat is any live interactive CLI chat (any terminal). It is bound to a tmux pane only by its
//! process chain ([`tmuxpane::chain_bind`]), never by title or screen, and only when its live hook
//! record (if it has one with `TMUX_PANE`) names that same pane and server. Nothing here reads a
//! pane: cards come from the hook events alone (the live engine's wait), and no WezTerm call is made.

use std::collections::{HashMap, HashSet};
use std::path::{Path, PathBuf};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

use serde_json::{Value, json};

use super::super::discover::{self, Attach, ComputerSession};
use super::super::live::{Wait, WaitKind};
use super::super::pidfile;
use super::super::tabcolor::TabColors;
use super::super::tmuxpane::{self, PaneRow, Server, Shown, Tmux, TmuxBind, TmuxTransport};
use super::super::transcript::TranscriptReader;
use super::super::wezpane::{Key, TAB_CHANGED, Target, Transport, TxError, refusal, refusal_code};
use super::{
    ApiError, Bound, ComputerManager, Link, Out, PC_IDLE, PaneTx, PcTiming, PcTransport, READ_ONLY, api, is_command, lock, not_found,
    question_card, refused_api, state_of, unreachable_api, wall_now,
};

/// 409 (§4.2): a slash command or `!bash` from the phone; the inbox would deliver it as plain text.
pub const PC_COMMAND: &str = "pc_command";
/// 409 / failed (§4.2): after a phone Stop, Claude holds posts until something is typed on the PC.
pub const STOPPED_ON_PC: &str = "stopped_on_pc";
/// 409 / failed (§4.2): no live postable hook record, or the post was refused before any byte.
/// Nothing is ever typed instead in tmux mode.
pub const INBOX_UNAVAILABLE: &str = "inbox_unavailable";
/// 409 (§5): a key the phone can't press in a tmux pane (arrows, Enter, y/n, Tab).
pub const ANSWER_ON_PC: &str = "answer_on_pc";
/// How long End waits for Claude to be gone after its pane closed.
const END_WAIT: Duration = Duration::from_secs(8);
/// The key gate's refusal: the pid file read right before the key no longer allows it.
const STATE_MOVED: &str = "state_moved";

fn stale() -> ApiError {
    api(409, "stale_prompt", "The prompt changed; look again")
}

fn answer_on_pc() -> ApiError {
    api(409, ANSWER_ON_PC, "Answer this one on the PC")
}

fn not_idle() -> ApiError {
    api(409, PC_IDLE, "Claude isn't working or asking on the PC; nothing was pressed")
}

/// The chat's state from its pid file read now, strictly: `waiting` (waitingFor set), `working`
/// (status busy) or `idle`; None = the pid file no longer names this pid and session.
fn pid_state_now(home: &Path, pid: u32, sid: &str) -> Option<&'static str> {
    pid_entry_now(home, pid, sid).map(|e| state_of(e.status.as_deref(), e.waiting_for.as_deref(), false))
}

/// The chat's pid file read now; None = it no longer names this pid and session.
fn pid_entry_now(home: &Path, pid: u32, sid: &str) -> Option<pidfile::PidEntry> {
    pidfile::read_all(home).into_iter().find(|e| e.pid == Some(pid) && e.session_id.as_deref() == Some(sid))
}

/// What a card was built under: the pid file's `waitingFor` and `statusUpdatedAt` then. A key for
/// the card goes only while the pid file read right before it still says the same (§5): another
/// dialog (a plan opened after a question answered on the PC, its hook rows not landed yet) is not
/// the card's.
pub(super) type PidMark = (Option<String>, Option<u64>);

/// A key's write error: the gate's own refusal is `moved()`; nothing pressed either way unless
/// `Failed`.
fn key_err(e: TxError, moved: impl Fn() -> ApiError) -> ApiError {
    match e {
        TxError::Refused(e) if refusal_code(&e) == Some(STATE_MOVED) => moved(),
        TxError::Refused(e) => refused_api(&e),
        TxError::Failed(_) => unreachable_api(),
    }
}

/// One chat found by a tmux-mode pass: its pane binding (None = not in tmux, or any doubt) and
/// whether its live hook record can take inbox posts.
pub(super) struct Found {
    pub info: ComputerSession,
    pub bind: Option<TmuxBind>,
    pub postable: bool,
}

/// The `prompt` card of a waiting chat in tmux mode (§5), from the hook wait only. Returns (card,
/// identity); the identity carries the wait's tool call id, so a new question with the same text is
/// a new card (an answer meant for the old one is stale).
pub(super) fn card(wait: Option<&Wait>, waiting_for: &str) -> (Value, String) {
    let tuid = wait.and_then(|w| w.tuid.as_deref()).unwrap_or("");
    match wait.map(|w| w.kind) {
        Some(WaitKind::Question) => {
            if let Some((card, ident)) = wait.and_then(|w| w.q.as_ref()).and_then(question_card) {
                return (card, format!("{ident}\u{1e}{tuid}"));
            }
        }
        Some(WaitKind::Plan) => {
            return (json!({"kind": "plan", "title": "Claude's plan is ready", "lines": [], "options": []}), format!("plan\u{1e}{tuid}"));
        }
        _ => {}
    }
    let tool = wait.and_then(|w| w.tool.as_deref()).filter(|t| !t.is_empty());
    let title = match tool {
        Some(t) => format!("Claude asks to use {t}"),
        None if !waiting_for.is_empty() => waiting_for.to_owned(),
        None => "Claude is waiting on the PC".to_owned(),
    };
    let since = wait.map_or(String::new(), |w| format!("{}", w.since));
    (json!({"kind": "permission", "title": title, "lines": [], "options": []}), format!("permission\u{1e}{}\u{1e}{tuid}\u{1e}{since}", tool.unwrap_or(waiting_for)))
}

impl ComputerManager {
    /// tmux mode: Claude chats are bound to tmux panes, not WezTerm tabs. Set once, at startup
    /// (`--linux-pc`); later calls are ignored.
    pub fn set_tmux(&self, t: Arc<Tmux>) {
        let _ = self.tmux.set(t);
    }

    /// True once [`Self::set_tmux`] ran (`--linux-pc`): routes send Show on PC to [`Self::show_tmux`].
    pub fn tmux_mode(&self) -> bool {
        self.tmux.get().is_some()
    }

    /// The tmux server sockets to look at (tests name their own; else `/tmp/tmux-<uid>/*`).
    fn tmux_sockets(&self) -> Vec<PathBuf> {
        if let Some(s) = lock(&self.tmux_sockets).clone() {
            return s;
        }
        tmuxpane::socket_dir().map(|d| tmuxpane::sockets_in(&d)).unwrap_or_default()
    }

    #[cfg(test)]
    pub(super) fn set_tmux_sockets(&self, sockets: Vec<PathBuf>) {
        *lock(&self.tmux_sockets) = Some(sockets);
    }

    /// Discovery in tmux mode: every live interactive CLI chat, each with the pane on its process
    /// chain. A chat whose live hook record names a pane disagreeing with the chain (another pane, or
    /// another server) gets no pane; two chats on one pane (impossible by the chain) get none either.
    pub(super) fn tmux_discover(&self, t: &Tmux, own: &HashSet<u32>) -> Vec<Found> {
        let chats = discover::candidates_in(&pidfile::read_all(&self.home), own, &*self.procs, None);
        let mut titles = lock(&self.titles);
        if chats.is_empty() {
            titles.retain(&HashSet::new());
            return Vec::new();
        }
        let paths: Vec<PathBuf> = chats.iter().map(|e| pidfile::transcript_path(&self.home, e).unwrap_or_default()).collect();
        titles.retain(&paths.iter().cloned().collect());
        let snap: Vec<_> = self
            .tmux_sockets()
            .iter()
            .filter_map(|s| t.server_at(s))
            .filter_map(|s| t.list_panes(&s.socket).ok().map(|p| (s, p)))
            .collect();
        let link = self.inbox.get();
        let mut found: Vec<Found> = chats
            .iter()
            .zip(paths)
            .map(|(e, path)| {
                let info = titles.get(&path);
                let pid = e.pid.unwrap_or(0);
                let sid = e.session_id.as_deref().unwrap_or("");
                let record = link.and_then(|l| self.record_of(l, sid, pid).map(|r| (l, r)));
                let bind = if snap.is_empty() { None } else { t.bind(pid, &snap) }
                    .filter(|b| record.as_ref().is_none_or(|(_, r)| tmuxpane::agrees_with_record(b, r.tmux_pane, r.tmux_server)));
                let postable = record.as_ref().is_some_and(|(l, r)| r.postable().is_some() && l.inbox.target_ok(r));
                Found { info: discover::session_of(e, &info, path, bind.as_ref().map(|b| b.pane)), bind, postable }
            })
            .collect();
        let mut on: HashMap<(PathBuf, u64), usize> = HashMap::new();
        for b in found.iter().filter_map(|f| f.bind.as_ref()) {
            *on.entry((b.socket.clone(), b.pane)).or_default() += 1;
        }
        for f in &mut found {
            if f.bind.as_ref().is_some_and(|b| on[&(b.socket.clone(), b.pane)] != 1) {
                f.bind = None;
                f.info.pane_id = None;
            }
            f.info.attach = if f.bind.is_some() || f.postable { Attach::Ok } else { Attach::ReadOnly };
        }
        self.color_tabs(t, &snap, &mut found);
        found
    }

    /// Where the PC's tab colours are read ([`TabColors`]). Set once, at startup; unset = no colours.
    pub fn set_tab_colors(&self, colors: TabColors) {
        let _ = self.tab_colors.set(colors);
    }

    /// Give each chat in tmux the colour of the kitty tab showing its session. tmux is asked for its
    /// clients only while some tab has a colour.
    fn color_tabs(&self, t: &Tmux, snap: &[(Server, Vec<PaneRow>)], found: &mut [Found]) {
        let Some(colors) = self.tab_colors.get() else { return };
        let by_window = colors.by_window();
        if by_window.is_empty() {
            return;
        }
        for (server, panes) in snap {
            let mut by_session: HashMap<String, &String> = HashMap::new();
            // Most recently active client first: with two terminals on one session, its tab wins.
            for c in t.attached_clients(&server.socket).unwrap_or_default() {
                if let Some(color) = colors.window_of(c.pid).and_then(|w| by_window.get(&w)) {
                    by_session.entry(c.session).or_insert(color);
                }
            }
            for f in found.iter_mut() {
                let Some(b) = f.bind.as_ref().filter(|b| b.socket == server.socket) else { continue };
                let session = panes.iter().find(|p| p.pane == b.pane).map(|p| &p.session);
                f.info.tab_color = session.and_then(|s| by_session.get(s)).map(|c| c.to_string());
            }
        }
    }

    /// The keys transport into a tmux-bound chat's pane, `target` as [`Tmux::check`] just gave it.
    /// Before every key it checks again that the pid file still names this chat's Claude (same pid
    /// and session id) and then the whole binding.
    pub(super) fn tmux_tx(&self, b: &Bound, bind: &TmuxBind, target: Target) -> Result<TmuxTransport, String> {
        let tmux = self.tmux.get().cloned().ok_or_else(|| refusal(TAB_CHANGED, "tmux is off"))?;
        let (home, procs, own, pid, sid) = (self.home.clone(), self.procs.clone(), self.own_pids.clone(), b.pid, b.sid.clone());
        let gate = move || {
            if super::pid_file_names(&home, &own(), &*procs, None, pid, &sid) {
                Ok(())
            } else {
                Err(refusal(TAB_CHANGED, "this chat's Claude no longer runs there"))
            }
        };
        Ok(TmuxTransport { tmux, bind: bind.clone(), target, gate: Some(Box::new(gate)) })
    }

    /// Show on PC for a chat in tmux (§6): after the full binding check, its window and pane are
    /// selected (and the most recent client switched to it when none shows its session). Nothing is
    /// typed. A chat with no pane: 409 `computer_read_only`.
    pub fn show_tmux(&self, id: &str) -> Result<Value, ApiError> {
        let not_tmux = || api(409, READ_ONLY, "This chat isn't in tmux");
        let (_, bound) = self.bound(id).map_err(|e| if e.code == READ_ONLY { not_tmux() } else { e })?;
        let Link::Tmux(bind) = &bound.link else { return Err(not_tmux()) };
        let tmux = self.tmux.get().ok_or_else(not_tmux)?;
        self.check_bound(&bound).map_err(|e| refused_api(&e))?;
        let shown = tmux.show_pane(bind).map_err(|e| refused_api(&e))?;
        let mut reply = self.reply_session(id)?;
        reply["shown"] = json!(match shown {
            Shown::InPlace => "in_place",
            Shown::Switched => "switched",
            Shown::NoTerminal => "no_terminal",
        });
        Ok(reply)
    }

    /// End chat for a chat in tmux: its pane is closed as Alt+Q does on the PC ([`Tmux::close_pane`],
    /// after the pid file and the whole identity are checked again), and the reply waits until its
    /// Claude is really gone. The reply's session is `stopped`; the transcript stays on the PC. A chat
    /// with no pane: 409 `computer_read_only`. Claude still running after [`END_WAIT`]: 500
    /// `close_failed`.
    pub fn end_tmux(&self, id: &str) -> Result<Value, ApiError> {
        let not_tmux = || api(409, READ_ONLY, "This chat isn't in tmux");
        let (mut session, bound) = self.bound(id).map_err(|e| if e.code == READ_ONLY { not_tmux() } else { e })?;
        let Link::Tmux(bind) = &bound.link else { return Err(not_tmux()) };
        let tmux = self.tmux.get().ok_or_else(not_tmux)?;
        if !super::pid_file_names(&self.home, &(self.own_pids)(), &*self.procs, None, bound.pid, &bound.sid) {
            return Err(refused_api(&refusal(TAB_CHANGED, "this chat's Claude no longer runs there")));
        }
        if let Err(e) = tmux.close_pane(bind) {
            self.log(&format!("pc {id}: End from the phone: {e}"));
            // An error after tmux ran may still have closed it: only a live Claude is a failure.
            if refusal_code(&e).is_some() || !tmux.claude_gone(bind) {
                return Err(refused_api(&e));
            }
        }
        let end = Instant::now() + END_WAIT;
        while !tmux.claude_gone(bind) {
            if Instant::now() >= end {
                self.log(&format!("pc {id}: End from the phone closed pane %{}, but Claude {} still runs", bind.pane, bind.claude.0));
                return Err(api(500, "close_failed", "The tab was closed, but Claude is still stopping on the PC"));
            }
            std::thread::sleep(Duration::from_millis(50));
        }
        self.log(&format!("pc {id}: ended from the phone (pane %{})", bind.pane));
        // Publishes the chat as stopped; skipped while another pass runs, and then the next one does.
        self.tick();
        session["state"] = json!("stopped");
        session["can_end"] = json!(false);
        for key in ["prompt", "activity", "live"] {
            session[key] = Value::Null;
        }
        session["epoch"] = json!(super::next_epoch(session["epoch"].as_u64().unwrap_or(0), wall_now()));
        Ok(json!({"epoch": session["epoch"], "session": session}))
    }

    // ---------------------------------------------------------- writes (S5b: §4.2, §4.3, §5)

    /// `send`'s gate in tmux mode: the chat is listed writable (a pane, or a postable record: a chat
    /// under plain kitty takes posts too) and the text is no command. Returns the session.
    pub(super) fn tmux_sendable(&self, id: &str, text: &str) -> Result<Value, ApiError> {
        let session = self.get(id)?;
        if self.attach(id).map(|a| a.0) != Some(Attach::Ok) {
            return Err(api(409, READ_ONLY, "Can't reach this chat on the PC"));
        }
        if is_command(text) {
            return Err(api(409, PC_COMMAND, "Slash commands from the phone need typing on the PC (off)"));
        }
        Ok(session)
    }

    /// `send` in tmux mode, after its `client_id` checks: a post can go now (a retry of a message
    /// already queued or delivered was answered before this).
    pub(super) fn tmux_post_ok(&self, id: &str) -> Result<(), ApiError> {
        if self.phone_stopped(id) {
            return Err(api(409, STOPPED_ON_PC, "Claude on the PC holds phone messages after a Stop until something is typed there"));
        }
        if self.post_target(id).is_none() {
            return Err(api(409, INBOX_UNAVAILABLE, "Not sent: this chat on the PC can't take phone messages (restart it in tmux after install-hook)"));
        }
        Ok(())
    }

    /// The send worker's step for one message in tmux mode: posted once to Claude's inbox (its id
    /// kept before the post; `Unknown` settled by the transcript alone), or failed with nothing
    /// typed. Never typed, never posted twice.
    pub(super) fn tmux_deliver(&self, id: &str, e: &Out, reader: &Arc<Mutex<TranscriptReader>>, timing: &PcTiming) {
        let cid = e.client_id.as_str();
        let error = if is_command(&e.text) {
            PC_COMMAND
        } else if self.phone_stopped(id) {
            STOPPED_ON_PC
        } else {
            match self.post_target(id) {
                Some((link, record)) if self.post(id, e, reader, timing, link, &record) => return,
                _ => INBOX_UNAVAILABLE,
            }
        };
        self.log(&format!("computer {id}: message {cid} not sent ({error}); nothing typed"));
        self.set_delivery(id, cid, "failed", Some(error));
    }

    /// A clean post's wait for its transcript record (tmux mode only): Claude still works or asks,
    /// by its pid file read now (not the last discovery pass, which stops when the phone goes
    /// quiet). Idle, or the pid file no longer names the chat's Claude: the wait ends.
    pub(super) fn busy_now(&self, id: &str) -> bool {
        let Some((pid, sid)) = lock(&self.inner).chats.get(id).map(|c| (c.info.pid, c.info.session_id.clone())) else { return false };
        self.tmux_mode() && matches!(pid_state_now(&self.home, pid, &sid), Some("working" | "waiting"))
    }

    /// stop-live in tmux mode (§4.2): a user record after the stop that is none of the phone's
    /// (the user typed on the PC) releases Claude's hold on posts.
    pub(super) fn tmux_release_stop(&self, id: &str, all: &[Value]) {
        let mut inner = lock(&self.inner);
        let ours: HashSet<String> = inner.outbox.get(id).map(|o| o.iter().filter_map(|e| e.matched.clone()).collect()).unwrap_or_default();
        let Some(chat) = inner.chats.get_mut(id).filter(|c| c.phone_stop) else { return };
        let typed = all.iter().skip(chat.stop_floor).any(|m| m["role"] == "user" && m["id"].as_str().is_some_and(|mid| !ours.contains(mid)));
        if typed {
            chat.phone_stop = false;
        }
    }

    /// The keys transport of a tmux-bound chat whose gate, run right before every key, also
    /// requires the pid file read then to say one of `states`.
    fn key_transport(&self, id: &str, states: &'static [&'static str]) -> Result<PcTransport<'_>, ApiError> {
        let (_, bound) = self.bound(id)?;
        let Link::Tmux(bind) = &bound.link else { return Err(api(409, READ_ONLY, "This chat isn't in tmux")) };
        let target = self.check_bound(&bound).map_err(|e| refused_api(&e))?;
        let cols = target.cols;
        let mut tx = self.tmux_tx(&bound, bind, target).map_err(|e| refused_api(&e))?;
        let chat_gate = tx.gate.take();
        let (home, pid, sid) = (self.home.clone(), bound.pid, bound.sid.clone());
        tx.gate = Some(Box::new(move || {
            if let Some(g) = &chat_gate {
                g()?;
            }
            match pid_state_now(&home, pid, &sid) {
                Some(s) if states.contains(&s) => Ok(()),
                _ => Err(refusal(STATE_MOVED, "Claude's state on the PC changed")),
            }
        }));
        Ok(PcTransport { mgr: self, bound, tx: PaneTx::Tmux(tx), cols })
    }

    /// The live, unanswered card of revision `rev`: (identity, card, chat info).
    fn live_card(&self, id: &str, rev: u64) -> Option<(String, Value, ComputerSession)> {
        let inner = lock(&self.inner);
        let c = inner.chats.get(id)?;
        (rev != 0 && c.prompt_rev == rev && c.claimed != rev && !c.prompt_fp.is_empty()).then(|| (c.prompt_fp.clone(), c.prompt.clone(), c.info.clone()))
    }

    /// §5 step 2, read now: the pid file says waiting and the hook wait gives the card `fp` (same
    /// tool call: a new question, even with the same text, is another card).
    /// The pid file must also still wait on the dialog the card was built under (same `waitingFor`
    /// and `statusUpdatedAt`, [`PidMark`]).
    fn card_still(&self, id: &str, fp: &str, info: &ComputerSession) -> bool {
        let Some(mark) = lock(&self.inner).chats.get(id).filter(|c| c.prompt_fp == fp).map(|c| c.prompt_pid.clone()) else { return false };
        let Some(now) = pid_entry_now(&self.home, info.pid, &info.session_id) else { return false };
        if state_of(now.status.as_deref(), now.waiting_for.as_deref(), false) != "waiting" || (now.waiting_for, now.status_updated_at) != mark {
            return false;
        }
        let view = self.live_view(info, None, None, wall_now());
        let wait = view.as_ref().and_then(|v| v.wait.as_ref());
        wait.is_some() && card(wait, info.waiting_for.as_deref().unwrap_or("").trim()).1 == fp
    }

    /// Stop / Esc in tmux mode (§4.2, §5 step 4): only while the pid file read now (and again right
    /// before the key) says Claude works or asks; with a card, only while it is the live one. No
    /// screen is read.
    pub(super) fn tmux_esc(&self, id: &str, card_rev: Option<u64>) -> Result<Value, ApiError> {
        let (pid, sid) = lock(&self.inner).chats.get(id).map(|c| (c.info.pid, c.info.session_id.clone())).ok_or_else(not_found)?;
        if !matches!(pid_state_now(&self.home, pid, &sid), Some("working" | "waiting")) {
            return Err(not_idle());
        }
        if let Some(rev) = card_rev {
            self.live_card(id, rev).ok_or_else(stale)?;
        }
        let _tab = self.tab(id)?;
        let t = self.key_transport(id, &["working", "waiting"])?;
        if let Some(rev) = card_rev {
            self.live_card(id, rev).ok_or_else(stale)?;
        }
        // The stop's floor: what the transcript holds before the key.
        let reader = lock(&self.inner).chats.get(id).map(|c| c.reader.clone());
        if let Some(reader) = reader {
            self.pull(id, &reader, false);
        }
        t.write_keys(&[Key::Escape]).map_err(|e| key_err(e, not_idle))?;
        self.set_phone_stop(id, true);
        self.reply_session(id)
    }

    /// One digit for question card `rev` (§5): the card is live and unclaimed, it has that option,
    /// the pid file says waiting and the hook wait is the same tool call, now and again right
    /// before the key; then the card is claimed and the digit sent after [`Tmux::check`].
    fn tmux_digit(&self, id: &str, rev: u64, d: u8) -> Result<Value, ApiError> {
        let (fp, prompt, info) = self.live_card(id, rev).ok_or_else(stale)?;
        let has = prompt["options"].as_array().is_some_and(|o| o.iter().any(|o| o["key"] == d.to_string()));
        if prompt["kind"] != "question" || !has {
            return Err(answer_on_pc());
        }
        if !self.card_still(id, &fp, &info) {
            return Err(stale());
        }
        let _tab = self.tab(id)?;
        let t = self.key_transport(id, &["waiting"])?;
        {
            let mut inner = lock(&self.inner);
            let chat = inner.chats.get_mut(id).ok_or_else(not_found)?;
            if chat.prompt_rev != rev || chat.claimed == rev || chat.prompt_fp != fp {
                return Err(stale());
            }
            chat.claimed = rev;
        }
        let unclaim = || {
            if let Some(c) = lock(&self.inner).chats.get_mut(id).filter(|c| c.claimed == rev) {
                c.claimed = 0;
            }
        };
        if !self.card_still(id, &fp, &info) {
            unclaim();
            return Err(stale());
        }
        match t.write_keys(&[Key::Digit(d)]) {
            Ok(()) => self.reply_session(id),
            Err(e) => {
                if matches!(e, TxError::Refused(_)) {
                    unclaim(); // nothing was pressed: the card may be answered again
                }
                Err(key_err(e, stale))
            }
        }
    }

    /// `keys` in tmux mode: one Esc (as Stop), or one digit from a question card; nothing else.
    pub(super) fn tmux_keys(&self, id: &str, keys: &[Key], card_rev: Option<u64>) -> Result<Value, ApiError> {
        match (keys, card_rev) {
            ([Key::Escape], rev) => self.tmux_esc(id, rev),
            ([Key::Digit(d)], Some(rev)) => self.tmux_digit(id, rev, *d),
            ([Key::Digit(_)], None) => Err(api(409, "stale_prompt", "That key goes only from Claude's card; look again")),
            _ => Err(answer_on_pc()),
        }
    }

    /// `choose` in tmux mode: a numbered option of a question card is its digit; any other answer
    /// is given on the PC.
    pub(super) fn tmux_choose(&self, id: &str, rev: u64, option_id: &str) -> Result<Value, ApiError> {
        let (_, prompt, _) = self.live_card(id, rev).ok_or_else(stale)?;
        let key = prompt["options"].as_array().and_then(|o| o.iter().find(|o| o["id"] == option_id)).map(|o| o["key"].as_str().unwrap_or("").to_owned());
        let key = key.ok_or_else(stale)?;
        match key.as_bytes() {
            [b @ b'1'..=b'9'] => self.tmux_digit(id, rev, b - b'0'),
            _ => Err(answer_on_pc()),
        }
    }
}

#[cfg(test)]
mod tests {
    use super::super::testkit::*;
    use super::*;
    use crate::cbox::inbox::{Inbox, InboxLink, PostError};
    use crate::cbox::registry::HookRegistry;
    use crate::cbox::sessions::EventBus;
    use std::path::Path;
    use std::sync::Mutex;

    const T: &str = "92fbf4a6-4538-45f2-8b0f-23d031b0ea06"; // in tmux pane %3
    const K: &str = "c0120708-77f6-4377-b7f0-2e6db999126f"; // straight under kitty

    /// tmux on one socket: server 100, panes %3 (pid 201) and %4 (pid 202). Records every call.
    struct FakeTmux {
        calls: Mutex<Vec<Vec<String>>>,
        /// What `kill-pane` empties; None = Claude survives it.
        kills: Mutex<Option<Arc<FakeProcs>>>,
    }
    impl tmuxpane::TmuxCli for FakeTmux {
        fn run(&self, socket: &Path, args: &[&str], _input: Option<&[u8]>, _deadline: Instant) -> Result<String, String> {
            let full = tmuxpane::argv(socket, args)?;
            lock(&self.calls).push(full);
            Ok(match args[0] {
                "display-message" => "100\n".into(),
                "list-clients" => "5\t900\t/dev/pts/1\tmain\n".into(),
                // The pane's processes go with it.
                "kill-pane" => {
                    if let Some(procs) = lock(&self.kills).as_ref() {
                        procs.remove(301);
                        procs.remove(201);
                    }
                    String::new()
                }
                "list-panes" => "%3\t201\t@1\t0\t0\t0\t0\t120\tmain\n%4\t202\t@1\t0\t0\t0\t0\t120\tmain\n".into(),
                _ => String::new(),
            })
        }
    }
    impl FakeTmux {
        fn verbs(&self) -> Vec<String> {
            lock(&self.calls).iter().map(|c| c[3].clone()).collect()
        }
        /// The key of every send-keys call, in order.
        fn keys(&self) -> Vec<String> {
            lock(&self.calls).iter().filter(|c| c[3] == "send-keys").filter_map(|c| c.last().cloned()).collect()
        }
    }

    struct NoPost;
    impl Inbox for NoPost {
        fn post(&self, _: &str, _: &str, _: &str, _: &str, _: &str) -> Result<(), PostError> {
            Err(PostError::Unsent("test".into()))
        }
    }

    struct Rig {
        home: tempfile::TempDir,
        procs: Arc<FakeProcs>,
        cli: Arc<FakeCli>,
        tmux: Arc<FakeTmux>,
        m: Arc<ComputerManager>,
    }

    /// tmux server 100 -> shell 201 (pane %3) -> claude 301 (chat T, waiting); kitty 50 -> claude
    /// 303 (chat K). Only the WezTerm fake is the manager's `cli`: any call on it is a failure.
    fn rig() -> Rig {
        let home = home();
        let procs = Arc::new(FakeProcs::default());
        for (pid, ppid, name, start) in [(1, 0, "systemd", 1), (100, 1, "tmux: server", 10), (201, 100, "zsh", 20), (301, 201, "claude", 30), (202, 100, "zsh", 21), (50, 1, "kitty", 5), (303, 50, "claude", 32)] {
            procs.add(pid, ppid, name, start);
        }
        pidfile(home.path(), 301, T, 30, json!({"status": "busy", "waitingFor": "approve plan"}));
        pidfile(home.path(), 303, K, 32, json!({}));
        append(home.path(), T, &[user(T, "hello tmux", "2026-12-07T03:00:00.000Z"), title(T, "Tmux chat")]);
        append(home.path(), K, &[user(K, "hello kitty", "2026-12-07T03:00:00.000Z")]);
        let cli = Arc::new(FakeCli::default());
        let m = manager(home.path(), procs.clone(), cli.clone(), HashSet::new(), EventBus::new(100));
        let tmux = Arc::new(FakeTmux { calls: Mutex::new(Vec::new()), kills: Mutex::new(Some(procs.clone())) });
        m.set_tmux(Arc::new(Tmux::new(tmux.clone(), procs.clone())));
        m.set_tmux_sockets(vec![home.path().join("tmux-1000").join("default")]);
        Rig { home, procs, cli, tmux, m }
    }

    // §9 S5a: the tmux chat is writable on its own pane, the kitty chat is listed read-only, and a
    // pass reads no screen (no capture-pane, no get-text: no WezTerm call at all) and types nothing.
    #[test]
    fn a_tmux_chat_binds_by_its_chain_a_kitty_chat_is_listed_and_no_screen_is_read() {
        let r = rig();
        r.m.tick();
        r.m.tick();
        let (t, k) = (format!("pc-{T}"), format!("pc-{K}"));
        assert_eq!(r.m.attach(&t), Some((Attach::Ok, Some(3))));
        assert_eq!(r.m.attach(&k), Some((Attach::ReadOnly, None)));
        let s = r.m.get(&t).unwrap();
        assert_eq!((s["state"].as_str(), s["prompt"]["kind"].as_str()), (Some("waiting"), Some("permission")), "{s}");
        assert!(lock(&r.cli.calls).is_empty(), "a WezTerm call in tmux mode: {:?}", lock(&r.cli.calls));
        assert!(r.tmux.verbs().iter().all(|v| v == "display-message" || v == "list-panes"), "{:?}", r.tmux.verbs());

        // Show on PC selects the bound pane and types nothing; a chat with no pane is refused.
        r.m.show_tmux(&t).unwrap();
        let shown: Vec<Vec<String>> = lock(&r.tmux.calls).iter().filter(|c| c[3].starts_with("select-")).map(|c| c[3..].to_vec()).collect();
        assert_eq!(shown, [["select-window", "-t", "%3"], ["select-pane", "-t", "%3"]].map(|v| v.map(String::from).to_vec()));
        assert_eq!(r.m.show_tmux(&k).unwrap_err().code, READ_ONLY);

        // Writes never go the WezTerm way; on this waiting chat only Esc may be pressed (S5b's gates).
        let _ = r.m.interrupt(&t);
        let _ = r.m.keys(&t, &json!(["Escape"]));
        let _ = r.m.choose(&t, &json!({"revision": 1, "option_id": "1"}));
        assert!(lock(&r.cli.calls).is_empty(), "a WezTerm call in tmux mode: {:?}", lock(&r.cli.calls));
        assert!(r.tmux.keys().iter().all(|k| k == "Escape"), "{:?}", r.tmux.keys());
    }

    // End chat from the phone: exactly the chat's own pane is killed, the chat is gone from the list and
    // the reply says stopped. A chat with no pane is refused and nothing is killed.
    #[test]
    fn end_closes_only_the_chats_own_pane() {
        let r = rig();
        r.m.tick();
        let (t, k) = (format!("pc-{T}"), format!("pc-{K}"));
        assert_eq!((r.m.get(&t).unwrap()["can_end"].as_bool(), r.m.get(&k).unwrap()["can_end"].as_bool()), (Some(true), Some(false)));
        assert_eq!(r.m.end_tmux(&k).unwrap_err().code, READ_ONLY);
        assert!(!r.tmux.verbs().contains(&"kill-pane".to_string()));

        let before = r.m.get(&t).unwrap()["epoch"].as_u64().unwrap();
        let reply = r.m.end_tmux(&t).unwrap();
        let s = &reply["session"];
        assert_eq!((s["state"].as_str(), s["can_end"].as_bool(), s["prompt"].is_null()), (Some("stopped"), Some(false), true), "{s}");
        assert!(s["epoch"].as_u64().unwrap() > before, "{s}");
        let kills: Vec<Vec<String>> = lock(&r.tmux.calls).iter().filter(|c| c[3] == "kill-pane").map(|c| c[3..].to_vec()).collect();
        assert_eq!(kills, [["kill-pane", "-t", "%3"].map(String::from).to_vec()]);
        assert_eq!(r.m.get(&t).unwrap_err().status, 404, "gone from the list");
        assert!(r.m.get(&k).is_ok(), "the other chat stays");
        assert_eq!(r.m.end_tmux(&t).unwrap_err().status, 404, "a second End finds nothing");
        assert!(r.tmux.keys().is_empty(), "nothing typed");
    }

    // The chat moved on since the last pass (its Claude restarted under another pid or session):
    // refused, nothing killed.
    #[test]
    fn end_of_a_chat_that_changed_kills_nothing() {
        type Change = fn(&Rig);
        let cases: [(&str, Change); 3] = [
            ("pid reused", |r| {
                r.procs.remove(301);
                r.procs.add(301, 201, "claude", 35);
            }),
            ("pane process replaced", |r| {
                r.procs.remove(201);
                r.procs.add(201, 100, "zsh", 25);
            }),
            ("another session in the pid file", |r| pidfile(r.home.path(), 301, "00000000-0000-4000-8000-000000000000", 30, json!({}))),
        ];
        for (what, change) in cases {
            let r = rig();
            r.m.tick();
            change(&r);
            let Err(e) = r.m.end_tmux(&format!("pc-{T}")) else { panic!("{what}: ended") };
            assert_eq!((e.status, e.code), (409, TAB_CHANGED), "{what}");
            assert!(!r.tmux.verbs().contains(&"kill-pane".to_string()), "{what}");
        }
    }

    // The tab's colour on the PC rides on the session, and a change is published once.
    #[test]
    fn a_chat_carries_its_kitty_tabs_color() {
        let r = rig();
        let (state, tabs) = (r.home.path().join("ags-state.json"), r.home.path().join("kitty-tabs.json"));
        std::fs::write(&tabs, r#"[{"id": 35, "windowId": 37}]"#).unwrap();
        let paint = |c: &str| std::fs::write(&state, format!(r#"{{"kitty": {{"k35": {{"color": {c}}}}}}}"#)).unwrap();
        paint("null");
        r.m.set_tab_colors(TabColors::new(state.clone(), tabs, Box::new(|pid| (pid == 900).then_some(37))));
        let color = |id: &str| r.m.get(&format!("pc-{id}")).unwrap()["tab_color"].clone();
        r.m.tick();
        assert_eq!(color(T), Value::Null);
        assert!(!r.tmux.verbs().contains(&"list-clients".to_string()), "no colours: clients not asked for");
        paint("\"#eb6f92\"");
        r.m.tick();
        assert_eq!((color(T), color(K)), (json!("#eb6f92"), Value::Null));
        paint("null");
        r.m.tick();
        assert_eq!(color(T), Value::Null);
    }

    // A live hook record whose TMUX_PANE / TMUX server disagree with the chain: no pane (never the
    // record's guess, never the chain's).
    #[test]
    fn a_hook_record_naming_another_pane_or_server_unbinds_the_chat() {
        for (pane, server, bound) in [(Some(3), Some(100), true), (Some(4), Some(100), false), (Some(3), Some(999), false), (None, None, true)] {
            let r = rig();
            let registry = Arc::new(HookRegistry::new(r.home.path().join("records")));
            let mut rec = crate::cbox::registry::tests::rec(T, 301, Some(30), None);
            rec.tmux_pane = pane;
            rec.tmux_server = server;
            registry.write(&rec).unwrap();
            r.m.set_inbox(InboxLink { inbox: Arc::new(NoPost), registry, procs: r.procs.clone() });
            r.m.tick();
            let want = if bound { Some(3) } else { None };
            assert_eq!(r.m.attach(&format!("pc-{T}")).and_then(|a| a.1), want, "record {pane:?}/{server:?}");
            if !bound {
                assert!(r.m.show_tmux(&format!("pc-{T}")).is_err());
                assert!(!r.tmux.verbs().iter().any(|v| v.starts_with("select-")));
            }
        }
    }

    // A new question with the same text is a new card: an answer to the old one can't land on it.
    #[test]
    fn a_question_cards_identity_carries_its_tool_call() {
        let q = json!([{"question": "Which?", "options": ["a", "b"]}]);
        let wait = |tuid: &str| Wait { kind: WaitKind::Question, since: 1.0, tuid: Some(tuid.into()), tool: None, q: Some(q.clone()) };
        let (c1, i1) = card(Some(&wait("toolu_1")), "");
        let (c2, i2) = card(Some(&wait("toolu_2")), "");
        assert_eq!(c1, c2);
        assert_ne!(i1, i2);
        assert_eq!(c1["options"].as_array().map(Vec::len), Some(2));
    }

    // ------------------------------------------------------------------ S5b: writes

    /// Claude's inbox as measured live (12-07, 2.1.337): on Ok an enqueue record with no content,
    /// then the peer user record with the bare text in `origin.body` and the wrapper in its content.
    struct LiveInbox {
        posts: Mutex<Vec<(String, String)>>,
        reply: Option<PostError>,
        home: PathBuf,
    }
    impl Inbox for LiveInbox {
        fn post(&self, _socket: &str, token: &str, sid: &str, text: &str, msg_id: &str) -> Result<(), PostError> {
            assert_eq!(token, "tok");
            lock(&self.posts).push((text.to_owned(), msg_id.to_owned()));
            if let Some(e) = &self.reply {
                return Err(e.clone());
            }
            let content = format!("Another Claude session sent a message:\n<cross-session-message from=\"pc-agent\">\n{text}\n</cross-session-message>\n\nThis came from another Claude session — not typed by your user.");
            append(&self.home, sid, &[
                json!({"type": "queue-operation", "operation": "enqueue", "timestamp": "2026-12-07T21:10:25.715Z", "sessionId": sid}),
                json!({"type": "queue-operation", "operation": "dequeue", "timestamp": "2026-12-07T21:10:25.722Z", "sessionId": sid}),
                json!({"type": "user", "uuid": format!("p-{msg_id}"), "timestamp": "2026-12-07T21:10:26.000Z", "sessionId": sid, "isMeta": true,
                       "origin": {"kind": "peer", "from": "pc-agent", "verifiedPeerPid": 301, "body": text},
                       "message": {"role": "user", "content": content}}),
            ]);
            Ok(())
        }
    }

    fn fast() -> crate::cbox::computer::PcTiming {
        crate::cbox::computer::PcTiming {
            send: crate::cbox::wezpane::SendTiming {
                poll: std::time::Duration::from_millis(10),
                unclear_wait: std::time::Duration::from_millis(100),
                show_wait: std::time::Duration::from_millis(300),
                ack_wait: std::time::Duration::from_millis(500),
            },
            idle_poll: std::time::Duration::from_millis(20),
            settle: std::time::Duration::from_millis(20),
            retry_pause: std::time::Duration::from_millis(20),
            max_tries: 3,
        }
    }

    /// The tmux rig with live postable hook records for both chats (T in pane %3, K under kitty)
    /// and Claude's inbox faked.
    fn post_rig(reply: Option<PostError>) -> (Rig, Arc<LiveInbox>) {
        let r = rig();
        let registry = Arc::new(HookRegistry::new(r.home.path().join("records")));
        registry.write(&crate::cbox::registry::tests::rec(T, 301, Some(30), None)).unwrap();
        registry.write(&crate::cbox::registry::tests::rec(K, 303, Some(32), None)).unwrap();
        let inbox = Arc::new(LiveInbox { posts: Mutex::new(Vec::new()), reply, home: r.home.path().to_path_buf() });
        r.m.set_inbox(InboxLink { inbox: inbox.clone(), registry, procs: r.procs.clone() });
        r.m.set_timing(fast());
        (r, inbox)
    }

    fn settled(r: &Rig, id: &str, cid: &str) -> (String, Option<String>) {
        let end = Instant::now() + std::time::Duration::from_secs(5);
        while r.m.sending(id) {
            assert!(Instant::now() < end, "the send worker never finished");
            std::thread::sleep(std::time::Duration::from_millis(10));
        }
        let m = r.m.messages(id).unwrap().into_iter().find(|m| m["client_id"] == cid).unwrap_or_default();
        (m["delivery"].as_str().unwrap_or("").to_owned(), m["error"].as_str().map(str::to_owned))
    }

    // §9 S5b: a send while Claude is busy is posted once, at once, and delivered by its transcript
    // record (the live 2.1.337 shape: an enqueue record with no content, the text in
    // `origin.body`); the phone shows it once, as the bare text. The same client_id again is the
    // same message and posts nothing. Nothing is pressed.
    #[test]
    fn a_busy_send_posts_once_and_shows_once_as_the_bare_text() {
        let (r, inbox) = post_rig(None);
        pidfile(r.home.path(), 301, T, 30, json!({"status": "busy"}));
        r.m.tick();
        let t = format!("pc-{T}");
        r.m.send(&t, &json!({"text": "run the tests", "client_id": "s1"})).unwrap();
        assert_eq!(settled(&r, &t, "s1"), ("delivered".into(), None));
        r.m.tick();
        let users: Vec<Value> = r.m.messages(&t).unwrap().into_iter().filter(|m| m["role"] == "user").collect();
        let texts: Vec<&str> = users.iter().filter_map(|m| m["text"].as_str()).collect();
        assert_eq!(texts, ["hello tmux", "run the tests"], "one bubble, bare text: {users:?}");
        assert_eq!(users[1]["client_id"], "s1");
        r.m.send(&t, &json!({"text": "run the tests", "client_id": "s1"})).unwrap();
        std::thread::sleep(std::time::Duration::from_millis(100));
        assert_eq!(*lock(&inbox.posts), [("run the tests".to_owned(), "s1".to_owned())]);
        assert!(r.tmux.keys().is_empty(), "{:?}", r.tmux.keys());
    }

    // Files from the phone reach a chat on the PC as in phone chats: one `[attached: <path>]` line
    // each after the text, or alone. Only real files of PhoneDrop; a refused one posts nothing.
    #[test]
    fn files_go_to_a_pc_chat_as_attached_lines() {
        let (r, inbox) = post_rig(None);
        pidfile(r.home.path(), 301, T, 30, json!({"status": "busy"}));
        r.m.tick();
        let t = format!("pc-{T}");
        let drop = r.home.path().join("PhoneDrop");
        std::fs::create_dir(&drop).unwrap();
        for name in ["shot 1.png", "ფაილი.tar.gz", "Makefile"] {
            std::fs::write(drop.join(name), b"x").unwrap();
        }
        std::os::unix::fs::symlink(drop.join("Makefile"), drop.join("link.txt")).unwrap();
        // Before a folder is set (the Windows agent) files are refused as they always were.
        let e = r.m.send(&t, &json!({"text": "x", "attachment_ids": ["Makefile"]})).unwrap_err();
        assert_eq!((e.status, e.code), (409, crate::cbox::computer::NOT_SUPPORTED));
        r.m.set_attach_dir(drop.clone());
        for id in [json!("nope.png"), json!("../secret"), json!("link.txt"), json!(".hidden"), json!(7)] {
            assert_eq!(r.m.send(&t, &json!({"text": "x", "attachment_ids": ["Makefile", id]})).unwrap_err().code, "bad_attachment", "{id}");
        }
        assert_eq!(r.m.send(&t, &json!({"text": " ", "attachment_ids": []})).unwrap_err().code, "bad_request");
        assert_eq!(r.m.send(&t, &json!({"text": "/compact", "attachment_ids": ["Makefile"]})).unwrap_err().code, PC_COMMAND);
        assert!(lock(&inbox.posts).is_empty());
        let at = |name: &str| format!("[attached: {}]", drop.join(name).display());
        r.m.send(&t, &json!({"text": "look at these \n", "client_id": "f1", "attachment_ids": ["shot 1.png", "ფაილი.tar.gz"]})).unwrap();
        assert_eq!(settled(&r, &t, "f1"), ("delivered".into(), None));
        r.m.send(&t, &json!({"text": "", "client_id": "f2", "attachment_ids": ["Makefile"]})).unwrap();
        assert_eq!(settled(&r, &t, "f2"), ("delivered".into(), None));
        // The same message again (a lost reply) posts nothing more.
        r.m.send(&t, &json!({"text": "", "client_id": "f2", "attachment_ids": ["Makefile"]})).unwrap();
        std::thread::sleep(std::time::Duration::from_millis(100));
        let first = format!("look at these\n{}\n{}", at("shot 1.png"), at("ფაილი.tar.gz"));
        assert_eq!(*lock(&inbox.posts), [(first, "f1".to_owned()), (at("Makefile"), "f2".to_owned())]);
        assert!(r.tmux.keys().is_empty());
    }

    // A chat under plain kitty (no pane) with a postable record is `attach: ok` and takes posts;
    // keys still need a tmux pane.
    #[test]
    fn a_kitty_chat_with_a_postable_record_takes_posts_but_no_keys() {
        let (r, inbox) = post_rig(None);
        pidfile(r.home.path(), 303, K, 32, json!({"status": "busy"}));
        r.m.tick();
        let k = format!("pc-{K}");
        assert_eq!(r.m.attach(&k), Some((Attach::Ok, None)));
        r.m.send(&k, &json!({"text": "from the phone", "client_id": "k1"})).unwrap();
        assert_eq!(settled(&r, &k, "k1"), ("delivered".into(), None));
        assert_eq!(lock(&inbox.posts).len(), 1);
        assert_eq!(r.m.interrupt(&k).unwrap_err().code, READ_ONLY);
        assert_eq!(r.m.keys(&k, &json!(["Escape"])).unwrap_err().code, READ_ONLY);
        assert!(r.tmux.keys().is_empty());
    }

    // §9 S5b: `Unknown` is never posted again and never typed (its retry only rechecks).
    #[test]
    fn an_unknown_post_is_never_reposted_or_typed() {
        let (r, inbox) = post_rig(Some(PostError::Unknown("write timed out".into())));
        r.m.tick();
        let t = format!("pc-{T}");
        r.m.send(&t, &json!({"text": "maybe there", "client_id": "u1"})).unwrap();
        assert_eq!(settled(&r, &t, "u1").1.as_deref(), Some(crate::cbox::wezpane::FAIL_UNCONFIRMED));
        let _ = r.m.send(&t, &json!({"text": "maybe there", "client_id": "u1"}));
        assert_eq!(settled(&r, &t, "u1").0, "failed");
        assert_eq!(lock(&inbox.posts).len(), 1, "posted once");
        assert!(r.tmux.keys().is_empty() && !r.tmux.verbs().iter().any(|v| v == "send-keys" || v == "paste-buffer"));
    }

    // §9 S5b: `Unsent` ends `inbox_unavailable` with zero send-keys (never typed instead).
    #[test]
    fn an_unsent_post_fails_inbox_unavailable_and_types_nothing() {
        let (r, inbox) = post_rig(Some(PostError::Unsent("connect: refused".into())));
        r.m.tick();
        let t = format!("pc-{T}");
        r.m.send(&t, &json!({"text": "not this way", "client_id": "n1"})).unwrap();
        assert_eq!(settled(&r, &t, "n1"), ("failed".into(), Some(INBOX_UNAVAILABLE.into())));
        assert_eq!(lock(&inbox.posts).len(), 1);
        assert!(!r.tmux.verbs().iter().any(|v| v == "send-keys"), "{:?}", r.tmux.verbs());
    }

    // §9 S5b: Stop when the pid file says idle presses nothing; while it says busy, one Esc.
    #[test]
    fn stop_when_the_pid_file_says_idle_presses_nothing() {
        let (r, _) = post_rig(None);
        pidfile(r.home.path(), 301, T, 30, json!({"status": "busy"}));
        r.m.tick();
        let t = format!("pc-{T}");
        pidfile(r.home.path(), 301, T, 30, json!({"status": "idle"})); // finished since the pass
        assert_eq!(r.m.interrupt(&t).unwrap_err().code, PC_IDLE);
        assert_eq!(r.m.keys(&t, &json!(["Escape"])).unwrap_err().code, PC_IDLE);
        assert!(r.tmux.keys().is_empty());
        pidfile(r.home.path(), 301, T, 30, json!({"status": "busy"}));
        r.m.interrupt(&t).unwrap();
        assert_eq!(r.tmux.keys(), ["Escape"]);
        assert_eq!(r.m.keys(&t, &json!(["Enter"])).unwrap_err().code, ANSWER_ON_PC);
        assert_eq!(r.m.keys(&t, &json!(["Escape", "Escape"])).unwrap_err().code, ANSWER_ON_PC);
        assert_eq!(r.tmux.keys(), ["Escape"]);
    }

    // §9 S5b: a digit for a card whose tool call changed (a new question, same text) presses
    // nothing; on the live card it presses that digit once, and a second answer is stale.
    #[test]
    fn a_digit_for_a_card_whose_tuid_changed_presses_nothing() {
        let (r, _) = post_rig(None);
        let events = r.home.path().join("events");
        std::fs::create_dir_all(&events).unwrap();
        r.m.set_live(events.clone());
        let q = json!([{"question": "Which?", "options": ["A", "B"]}]);
        let ask = |ts: f64, tuid: &str| {
            use std::io::Write;
            let mut f = std::fs::OpenOptions::new().create(true).append(true).open(events.join(format!("{T}.jsonl"))).unwrap();
            for row in [json!({"v": 1, "ts": ts, "e": "UserPromptSubmit", "sid": T}),
                        json!({"v": 1, "ts": ts + 0.5, "e": "PreToolUse", "sid": T, "tool": "AskUserQuestion", "tuid": tuid, "q": q})] {
                writeln!(f, "{row}").unwrap();
            }
        };
        let now = crate::cbox::computer::wall_now();
        ask(now - 10.0, "toolu_1");
        r.m.tick();
        let t = format!("pc-{T}");
        let s = r.m.get(&t).unwrap();
        assert_eq!((s["state"].as_str(), s["prompt"]["kind"].as_str()), (Some("waiting"), Some("question")), "{s}");
        let rev = s["prompt"]["revision"].as_u64().unwrap();
        ask(now - 5.0, "toolu_2"); // a new question with the same text, not seen by a pass yet
        assert_eq!(r.m.choose(&t, &json!({"revision": rev, "option_id": "1"})).unwrap_err().code, "stale_prompt");
        assert_eq!(r.m.keys_for(&t, &json!(["1"]), Some(rev)).unwrap_err().code, "stale_prompt");
        assert!(r.tmux.keys().is_empty(), "{:?}", r.tmux.keys());
        r.m.tick();
        let rev2 = r.m.get(&t).unwrap()["prompt"]["revision"].as_u64().unwrap();
        assert_ne!(rev, rev2);
        r.m.choose(&t, &json!({"revision": rev2, "option_id": "2"})).unwrap();
        assert_eq!(r.tmux.keys(), ["2"]);
        assert_eq!(r.m.choose(&t, &json!({"revision": rev2, "option_id": "1"})).unwrap_err().code, "stale_prompt");
        assert_eq!(r.tmux.keys(), ["2"]);
    }

    // Review fix: Q1 answered on the PC, Claude opens another dialog (the pid file waits at once), Q1's
    // hook rows not landed yet: the hook wait still gives Q1's card, but the pid file no longer waits
    // on what the card was built under. A digit for it presses nothing, even after a pass under the
    // new dialog; under the card's own dialog it presses once.
    #[test]
    fn a_digit_for_a_card_whose_pid_file_dialog_changed_presses_nothing() {
        let (r, _) = post_rig(None);
        let events = r.home.path().join("events");
        std::fs::create_dir_all(&events).unwrap();
        r.m.set_live(events.clone());
        let q = json!([{"question": "Which?", "options": ["A", "B"]}]);
        let now = crate::cbox::computer::wall_now();
        {
            use std::io::Write;
            let mut f = std::fs::OpenOptions::new().create(true).append(true).open(events.join(format!("{T}.jsonl"))).unwrap();
            for row in [json!({"v": 1, "ts": now - 10.0, "e": "UserPromptSubmit", "sid": T}),
                        json!({"v": 1, "ts": now - 9.5, "e": "PreToolUse", "sid": T, "tool": "AskUserQuestion", "tuid": "toolu_q1", "q": q})] {
                writeln!(f, "{row}").unwrap();
            }
        }
        let at = |waiting: &str, ms: u64| pidfile(r.home.path(), 301, T, 30, json!({"status": "busy", "waitingFor": waiting, "statusUpdatedAt": ms}));
        at("answer question", 1795229477000);
        r.m.tick();
        let t = format!("pc-{T}");
        let s = r.m.get(&t).unwrap();
        assert_eq!(s["prompt"]["kind"].as_str(), Some("question"), "{s}");
        let rev = s["prompt"]["revision"].as_u64().unwrap();
        for (waiting, ms) in [("approve plan", 1795229477000), ("answer question", 1795229478000)] {
            at(waiting, ms);
            assert_eq!(r.m.keys_for(&t, &json!(["1"]), Some(rev)).unwrap_err().code, "stale_prompt", "{waiting} {ms}");
            assert_eq!(r.m.choose(&t, &json!({"revision": rev, "option_id": "1"})).unwrap_err().code, "stale_prompt");
            r.m.tick(); // a pass under the other dialog: same hook wait, same card, the mark kept
            assert_eq!(r.m.get(&t).unwrap()["prompt"]["revision"].as_u64(), Some(rev));
            assert_eq!(r.m.keys_for(&t, &json!(["1"]), Some(rev)).unwrap_err().code, "stale_prompt");
        }
        assert!(r.tmux.keys().is_empty(), "{:?}", r.tmux.keys());
        assert!(!r.tmux.verbs().iter().any(|v| v == "send-keys"), "{:?}", r.tmux.verbs());
        at("answer question", 1795229477000);
        r.m.keys_for(&t, &json!(["1"]), Some(rev)).unwrap();
        assert_eq!(r.tmux.keys(), ["1"]);
    }

    // §9 S5b: `/compact` and the send after a phone Stop are refused with nothing posted or typed;
    // once the user types on the PC (a user record that is not the phone's), posts go again.
    #[test]
    fn a_command_and_the_send_after_a_stop_are_refused() {
        let (r, inbox) = post_rig(None);
        pidfile(r.home.path(), 301, T, 30, json!({"status": "busy"}));
        r.m.tick();
        let t = format!("pc-{T}");
        assert_eq!(r.m.send(&t, &json!({"text": "/compact", "client_id": "c1"})).unwrap_err().code, PC_COMMAND);
        assert_eq!(r.m.send(&t, &json!({"text": "!ls", "client_id": "c2"})).unwrap_err().code, PC_COMMAND);
        r.m.interrupt(&t).unwrap();
        pidfile(r.home.path(), 301, T, 30, json!({"status": "idle"}));
        r.m.tick();
        assert_eq!(r.m.send(&t, &json!({"text": "after the stop", "client_id": "c3"})).unwrap_err().code, STOPPED_ON_PC);
        assert!(lock(&inbox.posts).is_empty());
        assert_eq!(r.tmux.keys(), ["Escape"]);
        append(r.home.path(), T, &[user(T, "typed on the pc", "2026-12-07T03:01:00.000Z")]);
        r.m.tick();
        r.m.send(&t, &json!({"text": "posted again", "client_id": "c4"})).unwrap();
        assert_eq!(settled(&r, &t, "c4"), ("delivered".into(), None));
        assert_eq!(*lock(&inbox.posts), [("posted again".to_owned(), "c4".to_owned())]);
    }
}
