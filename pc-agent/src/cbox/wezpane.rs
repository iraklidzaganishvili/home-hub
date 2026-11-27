//! Read-only access to the user's running WezTerm through `wezterm cli --no-auto-start` (never starts
//! WezTerm or the mux). Every call goes through [`CliRunner`] so tests fake it.
//!
//! Socket: `WEZTERM_UNIX_SOCKET` = `%USERPROFILE%\.local\share\wezterm\gui-sock-<pid of the running
//! wezterm-gui.exe>`, else the mux's `sock`. The GUI pid changes on every GUI restart, so callers
//! build a fresh [`Wez`] (= re-resolve) for every batch of calls.
//!
//! Write side (1.9.0 wave 3): [`Wez::send_text`] (our own bracketed paste, LF newlines, terminal
//! controls refused: [`clean_text`]) and [`Wez::send_keys`] (key bytes from the key map only),
//! both `send-text --no-paste` with the bytes on stdin, never in argv. Every write is bound
//! ([`Binding`]) to the tab discovery matched by a unique title, the pane id and the WezTerm
//! process serving the socket; [`write_target`] checks all of it again right before a write and
//! refuses on any doubt. Writes prefer the mux `sock` (the 1.8.1 hang was GUI<->mux), else the
//! read socket; pane ids differ per socket (pc: mux pane 116 = GUI pane 1). Only the verbs in
//! [`ALLOWED_VERBS`] are ever run: the read/type verbs here, plus spawn, kill-pane,
//! move-pane-to-new-tab, activate-pane and list-clients for pc-agent's OWN mux panes
//! ([`super::mux`], the user 11-23). Every call ends by one deadline.
//!
//! [`submit`] types one message into Claude's input box through a [`Transport`] (at most once,
//! one Enter, only on an exact match); [`await_ack`] waits for the caller's ack and never presses
//! anything; [`deliver`] = both.
#![allow(dead_code)] // wired into sessions/routes in wave 2

use std::path::{Path, PathBuf};
use std::time::{Duration, Instant};

use serde::Deserialize;

use super::pidfile::ProcTable;

/// Every wezterm invocation starts with these: `cli` + never auto-start a mux/GUI.
pub const CLI_PREFIX: [&str; 2] = ["cli", "--no-auto-start"];
/// A wezterm cli call that takes longer than this is killed (a hung GUI must not hang the agent).
pub const CLI_TIMEOUT: Duration = Duration::from_secs(4);
/// The GUI process whose `gui-sock-<pid>` we use.
pub const GUI_EXE: &str = "wezterm-gui.exe";
/// The mux server process whose `sock` writes prefer.
pub const MUX_EXE: &str = "wezterm-mux-server.exe";
/// The only `wezterm cli` verbs ever run. the user 11-23 reversed the old read/type-only rule on
/// purpose: phone chats now run as panes in their mux ([`super::mux`]), so pc-agent spawns, kills,
/// moves and activates ITS OWN panes (and reads the GUI's clients for Show on PC). Never
/// set-tab-title, split-pane, zoom-pane, or `start`.
pub const ALLOWED_VERBS: [&str; 8] = ["list", "get-text", "send-text", "spawn", "activate-pane", "kill-pane", "move-pane-to-new-tab", "list-clients"];

/// Runs `wezterm <args>` with `WEZTERM_UNIX_SOCKET=<socket>`; Ok(stdout) on exit 0.
pub trait CliRunner {
    fn run(&self, socket: &Path, args: &[&str]) -> Result<String, String>;
    /// Like [`CliRunner::run`] with `input` on the child's stdin (send-text). Runners that cannot
    /// write refuse (nothing is sent).
    fn run_input(&self, _socket: &Path, _args: &[&str], _input: &[u8]) -> Result<String, String> {
        Err(format!("{REFUSED_PREFIX}this runner cannot write"))
    }
    /// [`CliRunner::run`] that must be over by `deadline` (a caller's budget for a whole pass).
    /// Runners with a real child honour it; a deadline already past is refused before spawning.
    fn run_by(&self, socket: &Path, args: &[&str], _deadline: Instant) -> Result<String, String> {
        self.run(socket, args)
    }
    /// [`CliRunner::run_input`] that must be over by `deadline`.
    fn run_input_by(&self, socket: &Path, args: &[&str], input: &[u8], _deadline: Instant) -> Result<String, String> {
        self.run_input(socket, args, input)
    }
}

/// Prefix of a runner error that guarantees nothing reached the pane (the call was refused before
/// any process ran). Any other write error may have reached it.
pub const REFUSED_PREFIX: &str = "refused: ";

/// The call never ran, so nothing was written.
pub fn surely_unsent(error: &str) -> bool {
    error.starts_with(REFUSED_PREFIX)
}

/// Check a cli argument list: `cli --no-auto-start <allowed verb> ...`.
pub fn check_args(args: &[&str]) -> Result<(), String> {
    if args.get(..2) != Some(&CLI_PREFIX[..]) {
        return Err(format!("{REFUSED_PREFIX}wezterm: a call without --no-auto-start"));
    }
    match args.get(2) {
        Some(verb) if ALLOWED_VERBS.contains(verb) => Ok(()),
        other => Err(format!("{REFUSED_PREFIX}wezterm: verb {other:?} is not allowed")),
    }
}

/// `%USERPROFILE%\.local\share\wezterm`.
pub fn wez_dir(home: &Path) -> PathBuf {
    home.join(".local").join("share").join("wezterm")
}

/// The socket to talk to: the `gui-sock-<pid>` of a running `wezterm-gui.exe` (the newest one if
/// several have a socket), else the mux `sock`. None = neither exists (WezTerm not running).
pub fn resolve_socket(home: &Path, procs: &dyn ProcTable) -> Option<PathBuf> {
    let dir = wez_dir(home);
    let mut best: Option<(u64, u32, PathBuf)> = None;
    for p in procs.processes() {
        if !p.name.eq_ignore_ascii_case(GUI_EXE) {
            continue;
        }
        let sock = dir.join(format!("gui-sock-{}", p.pid));
        if !sock.exists() {
            continue;
        }
        let key = (procs.created(p.pid).unwrap_or(0), p.pid);
        if best.as_ref().is_none_or(|b| key > (b.0, b.1)) {
            best = Some((key.0, key.1, sock));
        }
    }
    if let Some((_, _, sock)) = best {
        return Some(sock);
    }
    let mux = dir.join("sock");
    mux.exists().then_some(mux)
}

/// One pane from `wezterm cli list --format json` (unknown fields ignored, missing ones default).
#[derive(Clone, Debug, Default, Deserialize, PartialEq)]
#[serde(default)]
pub struct Pane {
    pub pane_id: u64,
    pub tab_id: u64,
    pub window_id: u64,
    pub workspace: String,
    pub title: String,
    pub tab_title: String,
    pub window_title: String,
    pub cwd: String,
    pub is_active: bool,
    pub size: PaneSize,
    /// The pane's tty (null on Windows).
    pub tty_name: Option<String>,
}

/// A pane's size as `cli list` gives it (0 = not given).
#[derive(Clone, Copy, Debug, Default, Deserialize, PartialEq, Eq)]
#[serde(default)]
pub struct PaneSize {
    pub rows: u64,
    pub cols: u64,
}

/// Parse `list --format json` output.
pub fn parse_list(json: &str) -> Result<Vec<Pane>, String> {
    serde_json::from_str(json).map_err(|e| format!("wezterm list: bad json: {e}"))
}

/// A pane title without Claude's leading status glyph: `✳ Foo` / `⠐ Foo` / `✻ Foo` → `Foo`.
/// Strips one leading non-alphanumeric, non-ASCII char followed by a space; other titles unchanged.
pub fn strip_glyph(title: &str) -> &str {
    let t = title.trim();
    let mut it = t.char_indices();
    if let Some((_, c)) = it.next()
        && !c.is_ascii()
        && !c.is_alphanumeric()
        && let Some((i, ' ')) = it.next()
    {
        return t[i + 1..].trim_start();
    }
    t
}

/// A connection for one batch of calls: the socket resolved now.
pub struct Wez<'a> {
    pub cli: &'a dyn CliRunner,
    pub socket: PathBuf,
}

impl<'a> Wez<'a> {
    /// Resolve the socket now. None = WezTerm is not running (nothing is started).
    pub fn connect(home: &Path, procs: &dyn ProcTable, cli: &'a dyn CliRunner) -> Option<Self> {
        resolve_socket(home, procs).map(|socket| Wez { cli, socket })
    }

    /// A connection to a known socket (a write target).
    pub fn at(cli: &'a dyn CliRunner, socket: PathBuf) -> Self {
        Wez { cli, socket }
    }

    fn call(&self, rest: &[&str]) -> Result<String, String> {
        let mut args: Vec<&str> = CLI_PREFIX.to_vec();
        args.extend_from_slice(rest);
        check_args(&args)?;
        self.cli.run(&self.socket, &args)
    }

    fn call_input(&self, rest: &[&str], input: &[u8]) -> Result<(), String> {
        let mut args: Vec<&str> = CLI_PREFIX.to_vec();
        args.extend_from_slice(rest);
        check_args(&args)?;
        self.cli.run_input(&self.socket, &args, input).map(|_| ())
    }

    /// Any allowed verb (`rest` = the args after `cli --no-auto-start`); the mux module's spawn,
    /// kill-pane, move-pane-to-new-tab, activate-pane and list-clients go through here.
    pub(crate) fn call_any(&self, rest: &[&str]) -> Result<String, String> {
        self.call(rest)
    }

    /// Raw bytes into a pane pc-agent launched itself (the mux backend's writer: the pty layer
    /// already built the paste brackets / key bytes). Never used on the user's own panes.
    pub(crate) fn send_raw(&self, pane: u64, bytes: &[u8]) -> Result<(), String> {
        if bytes.is_empty() {
            return Ok(());
        }
        let id = pane.to_string();
        self.call_input(&["send-text", "--pane-id", &id, "--no-paste"], bytes)
    }

    /// Every pane of the user's WezTerm.
    pub fn list(&self) -> Result<Vec<Pane>, String> {
        parse_list(&self.call(&["list", "--format", "json"])?)
    }

    /// The last `n_lines` lines of the pane's visible screen (trailing blank lines dropped,
    /// trailing spaces trimmed). Read only: get-text changes nothing on screen.
    pub fn get_text(&self, pane: u64, n_lines: usize) -> Result<Vec<String>, String> {
        let id = pane.to_string();
        let out = self.call(&["get-text", "--pane-id", &id])?;
        let mut lines: Vec<String> = out.lines().map(|l| l.trim_end().to_string()).collect();
        while lines.last().is_some_and(|l| l.is_empty()) {
            lines.pop();
        }
        let skip = lines.len().saturating_sub(n_lines);
        Ok(lines.split_off(skip))
    }

    /// Like [`Wez::get_text`] but with `--escapes`: every line keeps its escape codes (read the
    /// style with [`styled_cells`], the text with [`plain`]). Trailing lines that are blank once
    /// the escapes are stripped are dropped; the last `n_lines` are kept.
    pub fn get_text_styled(&self, pane: u64, n_lines: usize) -> Result<Vec<String>, String> {
        let id = pane.to_string();
        let out = self.call(&["get-text", "--pane-id", &id, "--escapes"])?;
        let mut lines: Vec<String> = out.lines().map(str::to_string).collect();
        while lines.last().is_some_and(|l| plain(l).trim().is_empty()) {
            lines.pop();
        }
        let skip = lines.len().saturating_sub(n_lines);
        Ok(lines.split_off(skip))
    }

    /// Paste `text` into the pane as OUR OWN bracketed paste, written raw:
    /// `wezterm cli --no-auto-start send-text --pane-id N --no-paste` with
    /// `ESC[200~` + text + `ESC[201~` on stdin. The text goes through [`clean_text`] first (LF
    /// newlines only: a CR inside a paste acts as Enter under ConPTY; no terminal controls);
    /// a refusal runs nothing. wezterm's own paste mode is not used: it only brackets when the
    /// app enabled bracketed paste and otherwise rewrites newlines (`canonicalize_pasted_newlines`).
    pub fn send_text(&self, pane: u64, text: &str) -> Result<(), String> {
        if text.is_empty() {
            return Err(format!("{REFUSED_PREFIX}empty text"));
        }
        let clean = clean_text(text).map_err(|e| format!("{REFUSED_PREFIX}{e}"))?;
        let mut bytes = PASTE_START.to_vec();
        bytes.extend_from_slice(clean.as_bytes());
        bytes.extend_from_slice(PASTE_END);
        let id = pane.to_string();
        self.call_input(&["send-text", "--pane-id", &id, "--no-paste"], &bytes)
    }

    /// Write raw key bytes into the pane (no paste brackets):
    /// `wezterm cli --no-auto-start send-text --pane-id N --no-paste` with the bytes on stdin.
    /// Only sequences of [`Key::bytes`] pass (see [`Wez::press`]); anything else is refused.
    pub fn send_keys(&self, pane: u64, keys: &str) -> Result<(), String> {
        if keys.is_empty() {
            return Err(format!("{REFUSED_PREFIX}no keys"));
        }
        if !key_bytes_only(keys.as_bytes()) {
            return Err(format!("{REFUSED_PREFIX}not a known key sequence"));
        }
        let id = pane.to_string();
        self.call_input(&["send-text", "--pane-id", &id, "--no-paste"], keys.as_bytes())
    }

    /// Press `keys` (the `/keys` byte map) in one [`Wez::send_keys`] call.
    pub fn press(&self, pane: u64, keys: &[Key]) -> Result<(), String> {
        let bytes: String = keys.iter().map(|k| std::str::from_utf8(k.bytes()).unwrap_or("")).collect();
        self.send_keys(pane, &bytes)
    }
}

// ------------------------------------------------------------------ keys

/// A key a write presses (the `/keys` allowlist minus `C-c`, which can quit the user's Claude).
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Key {
    Enter,
    Escape,
    Up,
    Down,
    Left,
    Right,
    Tab,
    BTab,
    Y,
    N,
    /// 1..=9.
    Digit(u8),
}

impl Key {
    /// The wire / pty.rs `key_bytes` name.
    pub fn name(self) -> &'static str {
        match self {
            Key::Enter => "Enter",
            Key::Escape => "Escape",
            Key::Up => "Up",
            Key::Down => "Down",
            Key::Left => "Left",
            Key::Right => "Right",
            Key::Tab => "Tab",
            Key::BTab => "BTab",
            Key::Y => "y",
            Key::N => "n",
            Key::Digit(d) => ["1", "2", "3", "4", "5", "6", "7", "8", "9"].get(d.wrapping_sub(1) as usize).copied().unwrap_or(""),
        }
    }

    /// From a wire name (`"Enter"`, `"Escape"`, `"1"` ...). None = not allowed (`C-c` included).
    pub fn from_name(name: &str) -> Option<Key> {
        Some(match name {
            "Enter" => Key::Enter,
            "Escape" => Key::Escape,
            "Up" => Key::Up,
            "Down" => Key::Down,
            "Left" => Key::Left,
            "Right" => Key::Right,
            "Tab" => Key::Tab,
            "BTab" => Key::BTab,
            "y" => Key::Y,
            "n" => Key::N,
            d if d.len() == 1 && (b'1'..=b'9').contains(&d.as_bytes()[0]) => Key::Digit(d.as_bytes()[0] - b'0'),
            _ => return None,
        })
    }

    /// The bytes the terminal gets (same map as pty.rs `key_bytes`).
    pub fn bytes(self) -> &'static [u8] {
        match self {
            Key::Enter => b"\r",
            Key::Escape => b"\x1b",
            Key::Up => b"\x1b[A",
            Key::Down => b"\x1b[B",
            Key::Right => b"\x1b[C",
            Key::Left => b"\x1b[D",
            Key::Tab => b"\t",
            Key::BTab => b"\x1b[Z",
            Key::Y => b"y",
            Key::N => b"n",
            Key::Digit(d) => match d {
                1 => b"1",
                2 => b"2",
                3 => b"3",
                4 => b"4",
                5 => b"5",
                6 => b"6",
                7 => b"7",
                8 => b"8",
                9 => b"9",
                _ => b"",
            },
        }
    }
}

// ------------------------------------------------------------------ write target

/// A pane on a socket (pane ids are per socket).
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct PaneRef {
    pub socket: PathBuf,
    pub pane: u64,
}

/// Where a write goes and the pane's width then (None = not known: no soft wrap can be proven,
/// fx-send2 F3).
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Target {
    pub at: PaneRef,
    pub cols: Option<usize>,
}

/// The width of a listed pane (None: not given, or the read and write panes disagree).
fn width(p: &Pane) -> Option<usize> {
    (p.size.cols > 0).then_some(p.size.cols as usize)
}

/// [`refusal`] code: the chat's tab is not the one it was matched to any more (WezTerm restarted,
/// another tab took the title, the title is no longer unique).
pub const TAB_CHANGED: &str = "tab_changed";
/// [`refusal`] code: the chat's tab is gone.
pub const TAB_GONE: &str = "pane_gone";

/// `refused: <code>: <why>` (nothing was written).
pub fn refusal(code: &str, why: &str) -> String {
    format!("{REFUSED_PREFIX}{code}: {why}")
}

/// The code of a [`refusal`] (None for any other error).
pub fn refusal_code(error: &str) -> Option<&str> {
    let (code, _) = error.strip_prefix(REFUSED_PREFIX)?.split_once(':')?;
    (!code.is_empty() && code.bytes().all(|b| b.is_ascii_lowercase() || b == b'_')).then_some(code)
}

/// Which server process answers on a WezTerm socket: `gui-sock-<pid>` = that GUI, `sock` = the one
/// running mux server. Another process (or start time) later = WezTerm restarted, and its pane ids
/// may name other panes.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct SockGen {
    pub pid: u32,
    pub created: Option<u64>,
}

/// The [`SockGen`] of `socket` now; None = no single live process owns it.
pub fn socket_generation(procs: &dyn ProcTable, socket: &Path) -> Option<SockGen> {
    let name = socket.file_name()?.to_str()?;
    let rows = procs.processes();
    let pid = if name == "sock" {
        let mut muxes = rows.iter().filter(|p| p.name.eq_ignore_ascii_case(MUX_EXE));
        let pid = muxes.next()?.pid;
        if muxes.next().is_some() {
            return None;
        }
        pid
    } else {
        let pid: u32 = name.strip_prefix("gui-sock-")?.parse().ok()?;
        rows.iter().any(|p| p.pid == pid && p.name.eq_ignore_ascii_case(GUI_EXE)).then_some(pid)?
    };
    Some(SockGen { pid, created: procs.created(pid) })
}

/// The mux socket, when its file exists and a mux server runs.
pub fn mux_socket(home: &Path, procs: &dyn ProcTable) -> Option<PathBuf> {
    let sock = wez_dir(home).join("sock");
    (sock.exists() && procs.processes().iter().any(|p| p.name.eq_ignore_ascii_case(MUX_EXE))).then_some(sock)
}

/// What `cli list` tells about a pane beyond its id and title, as it was when the pane was bound:
/// its folder (`cwd`) and its tty (null on Windows). Empty / None = not given then: not checked.
#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct PaneMark {
    pub cwd: String,
    pub tty: Option<String>,
}

impl PaneMark {
    pub fn of(p: &Pane) -> Self {
        PaneMark { cwd: p.cwd.clone(), tty: p.tty_name.clone() }
    }
    /// `p` still shows what was given when the mark was taken.
    pub fn holds(&self, p: &Pane) -> bool {
        (self.cwd.is_empty() || self.cwd == p.cwd) && (self.tty.is_none() || self.tty == p.tty_name)
    }
}

/// What a write into a chat's tab is bound to, as the discovery pass that matched the chat saw it:
/// the pane on the socket it listed, the chat's title (Claude sets its tab title to it), the
/// processes serving the read socket and the mux socket then, and (fx-send2 F4) the mux pane
/// written to: its id, bound once by that pass, and its mark.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Binding {
    pub read: PaneRef,
    pub title: String,
    pub read_gen: Option<SockGen>,
    pub mux_gen: Option<SockGen>,
    pub read_mark: PaneMark,
    /// The mux pane (id on the mux socket, mark) when a mux ran next to the read socket.
    pub mux: Option<(u64, PaneMark)>,
}

/// The panes the mux lists for a discovery pass: Ok(None) = no mux runs next to `read_socket`;
/// Err = one runs but did not list (no chat can be bound to a write then).
pub fn mux_panes(home: &Path, procs: &dyn ProcTable, cli: &dyn CliRunner, read_socket: &Path) -> Result<Option<Vec<Pane>>, String> {
    let Some(mux) = mux_socket(home, procs).filter(|m| m != read_socket) else { return Ok(None) };
    Wez::at(cli, mux).list().map(Some)
}

/// Bind the chat titled `title` (glyph stripped) to read pane `pane` of `read` (what the read socket
/// listed) and, when a mux runs, to the one mux pane with that title (`mux`: what it listed). None
/// = not writable: the title not on exactly that one read pane, not on exactly one mux pane, a
/// socket whose server is not known.
pub fn bind(read_socket: &Path, read: &[Pane], mux: Option<&[Pane]>, pane: u64, title: &str, read_gen: Option<SockGen>, mux_gen: Option<SockGen>) -> Option<Binding> {
    let titled = |panes: &[Pane]| panes.iter().filter(|p| strip_glyph(&p.title) == title).cloned().collect::<Vec<_>>();
    let [rp] = &titled(read)[..] else { return None };
    if title.is_empty() || rp.pane_id != pane || read_gen.is_none() {
        return None;
    }
    let mux = match mux {
        None => None,
        Some(panes) => match &titled(panes)[..] {
            [mp] if mux_gen.is_some() => Some((mp.pane_id, PaneMark::of(mp))),
            _ => return None,
        },
    };
    Some(Binding { read: PaneRef { socket: read_socket.to_path_buf(), pane }, title: title.to_owned(), read_gen, mux_gen, read_mark: PaneMark::of(rp), mux })
}

/// Where to write for a chat bound as `b`, checked now; every Err is a [`refusal`] (nothing is
/// written). The read socket must be served by the same process as when the tab was matched, still
/// list the bound pane with the same mark ([`PaneMark`]), and list exactly one pane titled
/// `b.title` (glyph stripped): the bound one. With a mux running next to the GUI (fx-send2 F4):
/// it ran when the tab was matched, is served by the same process, lists the bound mux pane id with
/// the title on it alone and the same mark; that id is the target. Never another pane found by its
/// title: a bound pane gone = [`TAB_GONE`], changed = [`TAB_CHANGED`], the mux not listing =
/// [`NOT_UNREACHABLE`] (no fallback to the read pane).
///
/// A pane title is the only link WezTerm offers between a pane and the Claude in it (`cli list`
/// has no pids), so the caller first checks that the title belongs to exactly one live chat: the
/// one whose pid and session id are being written to. No screen-similarity guess is ever used.
pub fn write_target(home: &Path, procs: &dyn ProcTable, cli: &dyn CliRunner, b: &Binding) -> Result<Target, String> {
    let title = b.title.trim();
    if title.is_empty() {
        return Err(refusal(TAB_CHANGED, "the chat has no title to find its tab by"));
    }
    if b.read_gen.is_none() || socket_generation(procs, &b.read.socket) != b.read_gen {
        return Err(refusal(TAB_CHANGED, "WezTerm restarted since the tab was matched"));
    }
    let panes = Wez::at(cli, b.read.socket.clone()).list().map_err(|e| refusal(NOT_UNREACHABLE, &e))?;
    let Some(rp) = panes.iter().find(|p| p.pane_id == b.read.pane) else {
        return Err(refusal(TAB_GONE, "the PC tab is gone"));
    };
    let titled: Vec<u64> = panes.iter().filter(|p| strip_glyph(&p.title) == title).map(|p| p.pane_id).collect();
    if titled != [b.read.pane] {
        return Err(refusal(TAB_CHANGED, "the PC tab no longer shows only this chat"));
    }
    if !b.read_mark.holds(rp) {
        return Err(refusal(TAB_CHANGED, "the PC tab's folder or terminal changed"));
    }
    let read_cols = width(rp);
    let mux_now = mux_socket(home, procs).filter(|m| *m != b.read.socket);
    let (mux, (mux_pane, mark)) = match (mux_now, &b.mux) {
        (None, None) => return Ok(Target { at: b.read.clone(), cols: read_cols }),
        (Some(_), None) => return Err(refusal(TAB_CHANGED, "a WezTerm mux started since the tab was matched")),
        (None, Some(_)) => return Err(refusal(TAB_CHANGED, "the WezTerm mux stopped since the tab was matched")),
        (Some(mux), Some(bound)) => (mux, bound),
    };
    if b.mux_gen.is_none() || socket_generation(procs, &mux) != b.mux_gen {
        return Err(refusal(TAB_CHANGED, "the WezTerm mux restarted since the tab was matched"));
    }
    let mux_panes = Wez::at(cli, mux.clone()).list().map_err(|e| refusal(NOT_UNREACHABLE, &e))?;
    let Some(mp) = mux_panes.iter().find(|p| p.pane_id == *mux_pane) else {
        return Err(refusal(TAB_GONE, "the chat's mux pane is gone"));
    };
    let on_mux = mux_panes.iter().filter(|p| strip_glyph(&p.title) == title).count();
    if strip_glyph(&mp.title) != title || on_mux != 1 {
        return Err(refusal(TAB_CHANGED, "the chat's mux pane no longer shows only this chat"));
    }
    if !mark.holds(mp) {
        return Err(refusal(TAB_CHANGED, "the chat's mux pane's folder or terminal changed"));
    }
    let cols = width(mp).filter(|c| Some(*c) == read_cols);
    Ok(Target { at: PaneRef { socket: mux, pane: *mux_pane }, cols })
}

// ------------------------------------------------------------------ transport

/// Why a write did not (fully) happen (same shape as engine `deliver.rs`).
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum TxError {
    /// Nothing was written.
    Refused(String),
    /// Some or all of it may have reached the program.
    Failed(String),
}

/// Where the bytes go (the CONTRACT `Transport` shape, as in engine `deliver.rs`).
pub trait Transport: Send + Sync {
    fn write_paste(&self, text: &str) -> Result<(), TxError>;
    fn write_keys(&self, keys: &[Key]) -> Result<(), TxError>;
    /// The last `n` screen lines (plain text); empty = could not read.
    fn screen(&self, n: usize) -> Vec<String>;
    /// The last `n` screen lines with their SGR escapes (dim, inverse, colours) where the transport
    /// has them; box checks read this one. Default: [`Transport::screen`].
    fn screen_styled(&self, n: usize) -> Vec<String> {
        self.screen(n)
    }
    /// Right before every look that leads to a write: the target is still the chat's tab. Err = a
    /// [`refusal`]: nothing may be written.
    fn verify(&self) -> Result<(), String> {
        Ok(())
    }
}

/// A WezTerm pane through `wezterm cli` (on the socket [`write_target`] chose).
pub struct WezPaneTransport {
    pub cli: std::sync::Arc<dyn CliRunner + Send + Sync>,
    pub target: PaneRef,
}

fn tx_error(e: String) -> TxError {
    if surely_unsent(&e) { TxError::Refused(e) } else { TxError::Failed(e) }
}

impl Transport for WezPaneTransport {
    fn write_paste(&self, text: &str) -> Result<(), TxError> {
        Wez::at(&*self.cli, self.target.socket.clone()).send_text(self.target.pane, text).map_err(tx_error)
    }
    fn write_keys(&self, keys: &[Key]) -> Result<(), TxError> {
        Wez::at(&*self.cli, self.target.socket.clone()).press(self.target.pane, keys).map_err(tx_error)
    }
    fn screen(&self, n: usize) -> Vec<String> {
        Wez::at(&*self.cli, self.target.socket.clone()).get_text(self.target.pane, n).unwrap_or_default()
    }
    fn screen_styled(&self, n: usize) -> Vec<String> {
        Wez::at(&*self.cli, self.target.socket.clone()).get_text_styled(self.target.pane, n).unwrap_or_default()
    }
}

// ------------------------------------------------------------------ delivery

/// What Claude's input box shows (the caller's screen reader decides; this module does not parse
/// Claude's UI).
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum BoxView {
    /// The input box, provably empty (nothing in it, or only Claude's grey placeholder told apart
    /// from typed text by its style).
    Empty,
    /// The input box shows exactly the text being delivered (or Claude's collapsed paste marker
    /// with its line count).
    Shows,
    /// The input box holds something else (a draft typed on the PC).
    Draft,
    /// The input box holds text that may be Claude's placeholder or a draft: can't tell, so
    /// nothing is typed into it.
    Unverified,
    /// A known dialog instead of the input box.
    Dialog,
    /// Neither (redraw, resize, unknown UI), or the screen could not be read.
    Unclear,
}

/// Reads the box from a screen (SGR escapes kept where the transport has them): `(screen text,
/// text being delivered if typed)`.
pub type BoxReader = dyn Fn(&str, Option<&str>) -> BoxView + Send + Sync;

/// Waits of one delivery.
#[derive(Clone, Debug)]
pub struct SendTiming {
    /// Screen poll period.
    pub poll: Duration,
    /// Before the paste: how long an unclear screen is waited out.
    pub unclear_wait: Duration,
    /// After the paste: how long the text may take to show in the box.
    pub show_wait: Duration,
    /// After Enter: how long Claude may take to record the message.
    pub ack_wait: Duration,
}

impl Default for SendTiming {
    fn default() -> Self {
        SendTiming {
            poll: Duration::from_millis(120),
            unclear_wait: Duration::from_millis(1500),
            show_wait: Duration::from_secs(3),
            ack_wait: Duration::from_secs(15),
        }
    }
}

/// Lines read for a box check.
pub const BOX_LINES: usize = 200;

/// Not typed (nothing reached the pane): why.
pub const NOT_DRAFT: &str = "pc_draft";
pub const NOT_DIALOG: &str = "prompt_open";
pub const NOT_UNCLEAR: &str = "screen_unclear";
pub const NOT_UNREACHABLE: &str = "pc_unreachable";
pub const NOT_UNVERIFIED: &str = "box_unclear";
/// The caller's `before` hook said no (its record could not be kept).
pub const NOT_RECORDED: &str = "not_recorded";

/// Failed after the paste (the text may be on the PC): what the phone shows.
pub const FAIL_UNCONFIRMED: &str = "unconfirmed";
pub const FAIL_NOT_SEEN: &str = "Maybe not sent: the text did not show in Claude's box on the PC; check the PC before retrying";
pub const FAIL_MIXED: &str = "Not sent: Claude's box on the PC does not show exactly this message (someone typed there, or it arrived changed); Enter was not pressed";
pub const FAIL_NO_ENTER: &str = "Not sent: the text is in Claude's box on the PC but Enter was not pressed";

/// How one delivery ended.
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum Delivered {
    /// Claude recorded it (the ack).
    Yes,
    /// Nothing was typed; the reason code (`NOT_*` or a refusal).
    NotTyped(String),
    /// Typed (or maybe typed) and not confirmed: never typed again by itself. The phone's error.
    Failed(String),
}

/// How [`submit`] ended.
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum Submitted {
    /// Typed, shown exactly in the box, Enter pressed once.
    Entered,
    /// Typed, then the box was provably empty again before Enter: only the ack can tell.
    Vanished,
    /// Done: nothing more happens for this message.
    Stopped(Delivered),
}

fn view(t: &dyn Transport, reader: &BoxReader, text: Option<&str>) -> BoxView {
    let lines = t.screen_styled(BOX_LINES);
    if lines.is_empty() {
        return BoxView::Unclear;
    }
    reader(&lines.join("\n"), text)
}

/// Type `text` into Claude's input box once and press Enter once. The caller holds the pane's
/// write lock (writes to one pane never interleave).
///
/// 1. `before()` (the caller records that the text may be typed from now on; false = stop,
///    nothing typed).
/// 2. The tab is verified ([`Transport::verify`]) and the box must be provably empty: a draft =
///    [`NOT_DRAFT`], a box that may hold a draft = [`NOT_UNVERIFIED`], a dialog = [`NOT_DIALOG`],
///    an unclear screen after `unclear_wait` = [`NOT_UNCLEAR`], an unreadable pane =
///    [`NOT_UNREACHABLE`]. This look is the last thing before the paste.
/// 3. One paste; `typed()` right after it.
/// 4. The box must show exactly the text (the reader's exact match) within `show_wait`.
/// 5. The tab is verified again, one more look must still show exactly the text, then Enter once.
///    Anything else: no Enter ([`FAIL_MIXED`] / [`FAIL_NO_ENTER`]); the text stays in the box.
///
/// Residual race: `wezterm cli` has no atomic look-and-write. Keys the user types on the PC between the
/// last look and the paste (or Enter), a window of one cli call (~0.1 s), still land: a draft begun
/// before the paste gets the text pasted into it (never submitted: the exact look before Enter
/// fails); a key typed between the last look and Enter is submitted with the message.
pub fn submit(
    t: &dyn Transport,
    reader: &BoxReader,
    text: &str,
    timing: &SendTiming,
    before: &mut dyn FnMut() -> bool,
    typed: &mut dyn FnMut(),
) -> Submitted {
    use Delivered::{Failed, NotTyped};
    use Submitted::Stopped;
    if !before() {
        return Stopped(NotTyped(NOT_RECORDED.into()));
    }
    // The tab, then its box, looked at last right before the paste.
    let start = Instant::now();
    loop {
        if let Err(why) = t.verify() {
            return Stopped(NotTyped(why));
        }
        let lines = t.screen_styled(BOX_LINES);
        if lines.is_empty() {
            return Stopped(NotTyped(NOT_UNREACHABLE.into()));
        }
        match reader(&lines.join("\n"), None) {
            BoxView::Empty => break,
            BoxView::Draft | BoxView::Shows => return Stopped(NotTyped(NOT_DRAFT.into())),
            BoxView::Unverified => return Stopped(NotTyped(NOT_UNVERIFIED.into())),
            BoxView::Dialog => return Stopped(NotTyped(NOT_DIALOG.into())),
            BoxView::Unclear if start.elapsed() >= timing.unclear_wait => return Stopped(NotTyped(NOT_UNCLEAR.into())),
            BoxView::Unclear => std::thread::sleep(timing.poll),
        }
    }
    // The paste, once.
    match t.write_paste(text) {
        Ok(()) => typed(),
        Err(TxError::Refused(why)) => return Stopped(NotTyped(why)),
        Err(TxError::Failed(_)) => {
            typed();
            return Stopped(Failed(FAIL_UNCONFIRMED.into()));
        }
    }
    // The box shows exactly it.
    let shown_by = Instant::now() + timing.show_wait;
    let last = loop {
        let v = view(t, reader, Some(text));
        if v == BoxView::Shows || Instant::now() >= shown_by {
            break v;
        }
        std::thread::sleep(timing.poll);
    };
    let stop = |v: BoxView| match v {
        BoxView::Empty => Submitted::Vanished,
        BoxView::Draft | BoxView::Unverified => Stopped(Failed(FAIL_MIXED.into())),
        _ => Stopped(Failed(FAIL_NO_ENTER.into())),
    };
    if last != BoxView::Shows {
        return stop(last);
    }
    // Enter, once, right after checking the tab and one more look (the user may have typed meanwhile).
    if t.verify().is_err() {
        return Stopped(Failed(FAIL_NO_ENTER.into()));
    }
    let now = view(t, reader, Some(text));
    if now != BoxView::Shows {
        return stop(now);
    }
    match t.write_keys(&[Key::Enter]) {
        Ok(()) => Submitted::Entered,
        Err(TxError::Refused(_)) => Stopped(Failed(FAIL_NO_ENTER.into())),
        Err(TxError::Failed(_)) => Stopped(Failed(FAIL_UNCONFIRMED.into())),
    }
}

/// Enter, once, for a retry whose earlier copy may already be in the box: nothing is pasted. The
/// tab is verified, the box must show exactly `text` (the reader's exact match), the tab is
/// verified again and one more look must still show exactly it, then Enter once. false = nothing
/// was pressed; true = Enter went (or may have gone) in: only the ack can tell.
pub fn enter_only(t: &dyn Transport, reader: &BoxReader, text: &str) -> bool {
    if t.verify().is_err() || view(t, reader, Some(text)) != BoxView::Shows {
        return false;
    }
    if t.verify().is_err() || view(t, reader, Some(text)) != BoxView::Shows {
        return false;
    }
    match t.write_keys(&[Key::Enter]) {
        Ok(()) | Err(TxError::Failed(_)) => true,
        Err(TxError::Refused(_)) => false,
    }
}

/// Polls between two looks at the box while [`await_ack`] waits on a command.
const ACK_LOOK_EVERY: u32 = 4;

/// After [`submit`] pressed Enter: wait up to `ack_wait` for `acked()` (Claude's transcript). Nothing
/// is ever pressed or typed again (no second Enter: a slow Enter is not a lost one). `left_box`: the
/// box no longer showing the text (provably empty, or a dialog the command opened) also counts
/// (slash and bash commands leave no user record). Not confirmed = [`FAIL_UNCONFIRMED`] (maybe sent).
pub fn await_ack(t: &dyn Transport, reader: &BoxReader, text: &str, timing: &SendTiming, acked: &mut dyn FnMut() -> bool, left_box: bool) -> Delivered {
    let entered = Instant::now();
    let mut polls = 0u32;
    loop {
        if acked() {
            return Delivered::Yes;
        }
        if left_box && polls % ACK_LOOK_EVERY == 0 && matches!(view(t, reader, Some(text)), BoxView::Empty | BoxView::Dialog) {
            return Delivered::Yes;
        }
        if entered.elapsed() >= timing.ack_wait {
            return Delivered::Failed(FAIL_UNCONFIRMED.into());
        }
        polls += 1;
        std::thread::sleep(timing.poll);
    }
}

/// [`submit`] then [`await_ack`] (no record hook; the ack is the transcript only).
pub fn deliver(t: &dyn Transport, reader: &BoxReader, text: &str, timing: &SendTiming, acked: &mut dyn FnMut() -> bool, typed: &mut dyn FnMut()) -> Delivered {
    match submit(t, reader, text, timing, &mut || true, typed) {
        Submitted::Stopped(d) => d,
        Submitted::Entered => await_ack(t, reader, text, timing, acked, false),
        Submitted::Vanished if acked() => Delivered::Yes,
        Submitted::Vanished => Delivered::Failed(FAIL_NOT_SEEN.into()),
    }
}

/// The real runner: `%ProgramFiles%\WezTerm\wezterm.exe` (else `wezterm` on PATH), no console
/// window, killed after [`CLI_TIMEOUT`].
pub struct RealCli {
    pub exe: PathBuf,
    pub timeout: Duration,
}

impl Default for RealCli {
    fn default() -> Self {
        let installed = std::env::var_os("ProgramFiles").map(|p| PathBuf::from(p).join("WezTerm").join("wezterm.exe"));
        let exe = installed.filter(|p| p.is_file()).unwrap_or_else(|| PathBuf::from("wezterm"));
        RealCli { exe, timeout: CLI_TIMEOUT }
    }
}

impl CliRunner for RealCli {
    fn run(&self, socket: &Path, args: &[&str]) -> Result<String, String> {
        self.exec(socket, args, None, None)
    }
    fn run_input(&self, socket: &Path, args: &[&str], input: &[u8]) -> Result<String, String> {
        self.exec(socket, args, Some(input), None)
    }
    fn run_by(&self, socket: &Path, args: &[&str], deadline: Instant) -> Result<String, String> {
        self.exec(socket, args, None, Some(deadline))
    }
    fn run_input_by(&self, socket: &Path, args: &[&str], input: &[u8], deadline: Instant) -> Result<String, String> {
        self.exec(socket, args, Some(input), Some(deadline))
    }
}

impl RealCli {
    /// One wezterm call under ONE hard deadline (entry + timeout, or the caller's earlier one)
    /// across the gate wait, spawn, wait and pipe collection. Never blocks past it (plus a short
    /// kill grace): the child is polled, killed at the deadline and polled again (no blocking
    /// wait); stdout/stderr come from reader threads through channels (a grandchild that kept
    /// the pipe open cannot hold us; such calls count as stuck in [`cli_gate_stuck`]).
    ///
    /// Errors starting with [`REFUSED_PREFIX`]: nothing ran. A read verb whose stdout was not
    /// collected in time fails; send-text that exited 0 is Ok without waiting for its pipes;
    /// send-text killed or timed out fails without the prefix (it may have reached the pane).
    fn exec(&self, socket: &Path, args: &[&str], input: Option<&[u8]>, by: Option<Instant>) -> Result<String, String> {
        use std::io::Write;
        use std::process::{Command, Stdio};
        use std::sync::mpsc;
        check_args(args)?;
        let entry = Instant::now();
        let own = entry.checked_add(self.timeout).unwrap_or(entry + CLI_TIMEOUT);
        let deadline = by.map_or(own, |d| d.min(own));
        if entry >= deadline {
            return Err(format!("{REFUSED_PREFIX}wezterm: deadline already passed"));
        }
        let mut permit = GATE.enter(gate_key(socket, args), deadline)?;
        let mut cmd = Command::new(&self.exe);
        cmd.args(args)
            .env("WEZTERM_UNIX_SOCKET", socket)
            .env_remove("WEZTERM_PANE")
            .stdin(if input.is_some() { Stdio::piped() } else { Stdio::null() })
            .stdout(Stdio::piped())
            .stderr(Stdio::piped());
        #[cfg(windows)]
        {
            use std::os::windows::process::CommandExt;
            cmd.creation_flags(0x0800_0000); // CREATE_NO_WINDOW
        }
        // Not started = nothing written.
        let mut child = cmd.spawn().map_err(|e| format!("{REFUSED_PREFIX}wezterm: {e}"))?;
        let helpers = Helpers::new();
        if let Some(input) = input {
            match child.stdin.take() {
                Some(mut stdin) => {
                    let data = input.to_vec();
                    // A writer thread: a child that never reads must not block us.
                    helpers.spawn(move || {
                        let _ = stdin.write_all(&data);
                    });
                }
                None => {
                    let _ = child.kill();
                    return Err("wezterm: no stdin".into());
                }
            }
        }
        let (out_tx, out_rx) = mpsc::channel::<Vec<u8>>();
        let (err_tx, err_rx) = mpsc::channel::<Vec<u8>>();
        if let Some(so) = child.stdout.take() {
            helpers.spawn(move || {
                let _ = out_tx.send(read_capped(so, usize::MAX));
            });
        }
        if let Some(se) = child.stderr.take() {
            helpers.spawn(move || {
                let _ = err_tx.send(read_capped(se, 8192));
            });
        }
        let status = loop {
            match child.try_wait() {
                Ok(Some(st)) => break Some(st),
                Ok(None) if Instant::now() >= deadline => break None,
                Ok(None) => std::thread::sleep(Duration::from_millis(10)),
                Err(_) => break None,
            }
        };
        let Some(status) = status else {
            // Kill, then poll for a short bounded grace; a child that still has not exited is
            // reaped by a background thread that keeps its gate slot until then.
            let _ = child.kill();
            let grace = Instant::now() + KILL_GRACE;
            let reaped = loop {
                match child.try_wait() {
                    Ok(Some(_)) => break true,
                    Ok(None) if Instant::now() < grace => std::thread::sleep(Duration::from_millis(10)),
                    _ => break false,
                }
            };
            if !reaped {
                let slot = permit.take_slot();
                std::thread::spawn(move || {
                    let _ = child.wait();
                    drop(slot);
                });
            }
            helpers.abandon();
            return Err("wezterm: timed out".to_string());
        };
        drop(permit.take_slot()); // reaped: the running slot is free again
        let left = |d: Instant| d.saturating_duration_since(Instant::now());
        let result = if status.success() {
            if args.get(2) == Some(&"send-text") {
                Ok(String::new())
            } else {
                match out_rx.recv_timeout(left(deadline)) {
                    Ok(out) => Ok(String::from_utf8_lossy(&out).into_owned()),
                    Err(_) => Err("wezterm: output not collected before the deadline".to_string()),
                }
            }
        } else {
            let err = err_rx.recv_timeout(left(deadline)).unwrap_or_default();
            let msg = String::from_utf8_lossy(&err);
            Err(format!("wezterm: exit {:?}: {}", status.code(), msg.trim().chars().take(200).collect::<String>()))
        };
        helpers.abandon();
        result
    }
}

// ------------------------------------------------------------------ process gate, text hygiene, styles

/// At most this many wezterm children run at once (process-wide).
pub const CLI_MAX_RUNNING: usize = 4;
/// No new wezterm call starts while this many earlier calls still have helper threads stuck on
/// a pipe past their deadline (a grandchild kept it open).
pub const CLI_MAX_STUCK: usize = 4;
/// After a kill at the deadline, how long the child is polled for its exit.
const KILL_GRACE: Duration = Duration::from_millis(300);
/// How long a finished call waits for its helper threads before counting them as stuck.
const SETTLE: Duration = Duration::from_millis(50);

/// The bracketed-paste markers [`Wez::send_text`] wraps the text in.
pub const PASTE_START: &[u8] = b"\x1b[200~";
pub const PASTE_END: &[u8] = b"\x1b[201~";

struct GateState {
    /// socket + verb + pane id of every call in flight (single-flight per key).
    keys: Vec<String>,
    running: usize,
    stuck: usize,
}

/// Process-wide (RealCli has no room for state): calls in flight per key, running children,
/// stuck calls.
struct Gate {
    state: std::sync::Mutex<GateState>,
    cv: std::sync::Condvar,
}

static GATE: Gate = Gate { state: std::sync::Mutex::new(GateState { keys: Vec::new(), running: 0, stuck: 0 }), cv: std::sync::Condvar::new() };

impl Gate {
    fn lock(&self) -> std::sync::MutexGuard<'_, GateState> {
        self.state.lock().unwrap_or_else(|e| e.into_inner())
    }

    /// Wait (until `deadline`) for: no call with the same key in flight, a free running slot, and
    /// fewer than [`CLI_MAX_STUCK`] stuck calls. Not through by the deadline = refused (nothing ran).
    fn enter(&'static self, key: String, deadline: Instant) -> Result<Permit, String> {
        let mut st = self.lock();
        loop {
            let why = if st.keys.contains(&key) {
                "the same call is still running"
            } else if st.stuck >= CLI_MAX_STUCK {
                "too many stuck wezterm calls"
            } else if st.running >= CLI_MAX_RUNNING {
                "too many wezterm calls running"
            } else {
                st.keys.push(key.clone());
                st.running += 1;
                return Ok(Permit { key, slot: Some(Slot) });
            };
            let now = Instant::now();
            if now >= deadline {
                return Err(format!("{REFUSED_PREFIX}wezterm: {why}"));
            }
            st = match self.cv.wait_timeout(st, deadline - now) {
                Ok((g, _)) => g,
                Err(e) => e.into_inner().0,
            };
        }
    }
}

/// A running-child slot; freed on drop (once the child is reaped).
struct Slot;

impl Drop for Slot {
    fn drop(&mut self) {
        let mut st = GATE.lock();
        st.running = st.running.saturating_sub(1);
        GATE.cv.notify_all();
    }
}

/// A call through the gate: its key is released on drop, its slot when dropped or handed on.
struct Permit {
    key: String,
    slot: Option<Slot>,
}

impl Permit {
    fn take_slot(&mut self) -> Option<Slot> {
        self.slot.take()
    }
}

impl Drop for Permit {
    fn drop(&mut self) {
        let mut st = GATE.lock();
        if let Some(i) = st.keys.iter().position(|k| *k == self.key) {
            st.keys.swap_remove(i);
        }
        GATE.cv.notify_all();
    }
}

/// (running children, stuck calls) right now, process-wide.
pub fn cli_gate_load() -> (usize, usize) {
    let st = GATE.lock();
    (st.running, st.stuck)
}

/// The single-flight key of a call: socket + verb + pane id.
fn gate_key(socket: &Path, args: &[&str]) -> String {
    let verb = args.get(2).copied().unwrap_or("");
    let pane = args.iter().position(|a| *a == "--pane-id").and_then(|i| args.get(i + 1)).copied().unwrap_or("");
    format!("{}\u{0}{verb}\u{0}{pane}", socket.display())
}

struct HelperState {
    left: usize,
    stuck: bool,
}

/// The stdin writer and pipe readers of one call. A call that returns while any is still
/// running counts as stuck until the last one ends.
struct Helpers(std::sync::Arc<(std::sync::Mutex<HelperState>, std::sync::Condvar)>);

impl Helpers {
    fn new() -> Self {
        Helpers(std::sync::Arc::new((std::sync::Mutex::new(HelperState { left: 0, stuck: false }), std::sync::Condvar::new())))
    }

    fn lock(&self) -> std::sync::MutexGuard<'_, HelperState> {
        self.0.0.lock().unwrap_or_else(|e| e.into_inner())
    }

    fn spawn(&self, f: impl FnOnce() + Send + 'static) {
        self.lock().left += 1;
        let h = std::sync::Arc::clone(&self.0);
        std::thread::spawn(move || {
            f();
            let mut s = h.0.lock().unwrap_or_else(|e| e.into_inner());
            s.left -= 1;
            if s.left == 0 && s.stuck {
                s.stuck = false;
                let mut g = GATE.lock();
                g.stuck = g.stuck.saturating_sub(1);
                GATE.cv.notify_all();
            }
            h.1.notify_all();
        });
    }

    /// The call is over: wait at most [`SETTLE`] for the helpers, then count the rest as stuck.
    fn abandon(&self) {
        let until = Instant::now() + SETTLE;
        let mut s = self.lock();
        while s.left > 0 {
            let now = Instant::now();
            if now >= until {
                break;
            }
            s = match self.0.1.wait_timeout(s, until - now) {
                Ok((g, _)) => g,
                Err(e) => e.into_inner().0,
            };
        }
        if s.left > 0 && !s.stuck {
            s.stuck = true;
            GATE.lock().stuck += 1;
        }
    }
}

/// Read `r` to EOF, keeping the first `cap` bytes (the rest is drained so the child never blocks).
fn read_capped(mut r: impl std::io::Read, cap: usize) -> Vec<u8> {
    let mut out = Vec::new();
    let mut buf = [0u8; 8192];
    loop {
        match r.read(&mut buf) {
            Ok(0) | Err(_) => return out,
            Ok(n) => {
                let room = cap.saturating_sub(out.len()).min(n);
                out.extend_from_slice(&buf[..room]);
            }
        }
    }
}

/// True when `b` is nothing but a sequence of [`Key::bytes`].
fn key_bytes_only(mut b: &[u8]) -> bool {
    let mut keys = vec![Key::Enter, Key::Escape, Key::Up, Key::Down, Key::Left, Key::Right, Key::Tab, Key::BTab, Key::Y, Key::N];
    keys.extend((1..=9).map(Key::Digit));
    while !b.is_empty() {
        let Some(k) = keys.iter().map(|k| k.bytes()).filter(|s| !s.is_empty() && b.starts_with(s)).max_by_key(|s| s.len()) else {
            return false;
        };
        b = &b[k.len()..];
    }
    true
}

/// Phone text made safe to paste: CRLF and lone CR become LF; then any ESC, other C0 control
/// (except LF and tab), DEL or C1 control is refused (Err = a short reason).
pub fn clean_text(text: &str) -> Result<String, String> {
    let t = text.replace("\r\n", "\n").replace('\r', "\n");
    for c in t.chars() {
        match c {
            '\n' | '\t' => {}
            '\x1b' => return Err("text contains ESC".into()),
            c if (c as u32) < 0x20 => return Err(format!("text contains control U+{:04X}", c as u32)),
            '\x7f' => return Err("text contains DEL".into()),
            '\u{80}'..='\u{9f}' => return Err(format!("text contains C1 control U+{:04X}", c as u32)),
            _ => {}
        }
    }
    Ok(t)
}

enum Tok<'a> {
    Char(char),
    /// CSI: parameter + intermediate bytes, final byte ('\0' = unterminated).
    Csi(&'a str, char),
    /// OSC / DCS / SOS / PM / APC string or another ESC sequence.
    Other,
}

fn tokens(line: &str) -> Vec<Tok<'_>> {
    let mut out = Vec::new();
    let mut it = line.char_indices().peekable();
    while let Some((i, c)) = it.next() {
        if c != '\x1b' {
            out.push(Tok::Char(c));
            continue;
        }
        match it.peek().map(|&(_, c)| c) {
            Some('[') => {
                it.next();
                let start = i + 2;
                let mut end = start;
                let mut fin = '\0';
                while let Some(&(j, c)) = it.peek() {
                    if ('\x20'..='\x3f').contains(&c) {
                        it.next();
                        end = j + 1;
                    } else {
                        if ('\x40'..='\x7e').contains(&c) {
                            it.next();
                            fin = c;
                        }
                        break;
                    }
                }
                out.push(Tok::Csi(&line[start..end], fin));
            }
            Some(']' | 'P' | 'X' | '^' | '_') => {
                it.next();
                while let Some((_, c)) = it.next() {
                    if c == '\x07' {
                        break;
                    }
                    if c == '\x1b' {
                        if it.peek().is_some_and(|p| p.1 == '\\') {
                            it.next();
                        }
                        break;
                    }
                }
                out.push(Tok::Other);
            }
            Some(_) => {
                // ESC, intermediates (0x20..=0x2F), one final byte.
                while let Some((_, c)) = it.next() {
                    if !('\x20'..='\x2f').contains(&c) {
                        break;
                    }
                }
                out.push(Tok::Other);
            }
            None => out.push(Tok::Other),
        }
    }
    out
}

/// A line from `get-text --escapes` without its escape sequences (CSI with ':'/';' params, OSC to
/// BEL or ST, other ESC sequences).
pub fn plain(line: &str) -> String {
    tokens(line)
        .into_iter()
        .filter_map(|t| match t {
            Tok::Char(c) => Some(c),
            _ => None,
        })
        .collect()
}

/// One visible character and the style it was drawn with.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct Cell {
    pub ch: char,
    pub dim: bool,
    pub inverse: bool,
}

/// The visible characters of a `get-text --escapes` line with their dim / inverse state (SGR:
/// "" or 0 reset, 1 bold = dim off, 2 dim, 22 dim off, 7 inverse, 27 inverse off; 38/48/58 skip
/// their `;5;N` / `;2;r;g;b` args; colon forms are one token; every other sequence is ignored).
pub fn styled_cells(line: &str) -> Vec<Cell> {
    let (mut dim, mut inverse) = (false, false);
    let mut out = Vec::new();
    for t in tokens(line) {
        match t {
            Tok::Char(ch) => out.push(Cell { ch, dim, inverse }),
            Tok::Csi(params, 'm') if !params.starts_with(['<', '=', '>', '?']) => {
                let toks: Vec<&str> = params.split(';').collect();
                let mut i = 0;
                while i < toks.len() {
                    let t = toks[i];
                    if !t.contains(':') {
                        match if t.is_empty() { Some(0) } else { t.parse::<u32>().ok() } {
                            Some(0) => (dim, inverse) = (false, false),
                            Some(1 | 22) => dim = false,
                            Some(2) => dim = true,
                            Some(7) => inverse = true,
                            Some(27) => inverse = false,
                            Some(38 | 48 | 58) => match toks.get(i + 1).copied() {
                                Some("5") => i += 2,
                                Some("2") => i += 4,
                                _ => {}
                            },
                            _ => {}
                        }
                    }
                    i += 1;
                }
            }
            _ => {}
        }
    }
    out
}
