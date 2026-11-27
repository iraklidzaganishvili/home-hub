#!/usr/bin/env python3
"""claude_v2.py: a fake `claude` CLI for the cbox session-engine tests (python3, stdlib only).

As lossy as the real one: the state it publishes (pid file, transcript, hooks) arrives late, torn
or not at all when asked, and the screen it draws is redrawn with garbage on every resize.

ARGV (like sessions.rs argv()): --session-id <sid> | --resume <sid>, --settings <root>/<id>/settings.json,
optional --model M, --effort E, --append-system-prompt T, --append-system-prompt-file F (all ignored
except sid and settings). No sid -> uuid4.

FILES
  config dir     = $CLAUDE_CONFIG_DIR, else ~/.claude
  transcript     = <config>/projects/<cwd_slug(os.getcwd())>/<sid>.jsonl   (slug: every non
                   [A-Za-z0-9] char -> '-', as sessions.rs cwd_slug)
                   rows: user {type:user, uuid, timestamp ISO, sessionId, cwd, message{role:user,content:text}};
                   turn end = assistant (stop_reason end_turn, text "ok") + system subtype turn_duration;
                   interrupt = user row with content [{type:text,text:"[Request interrupted by user]"}]
                   ("... for tool use]" when a permission dialog was rejected).
  pid file       = <config>/sessions/<pid>.json, atomic tmp+rename: pid, sessionId, cwd, startedAt,
                   version "2.9.9-fake", kind "interactive", entrypoint "cli", status, waitingFor (only
                   while waiting), updatedAt, statusUpdatedAt (unix ms). status: "idle" (ready),
                   "busy" (turn), "waiting" + waitingFor "permission" (permission dialog) or
                   "dialog open" (model picker). Removed on clean exit, left behind on CRASH.
  hooks          = <root>/<chat id>/hooks.jsonl, root = $HOME_HUB_CBOX_ROOT else the settings file's
                   grandparent dir, chat id = the settings file's parent dir name; settings path =
                   --settings, else $CBOX_SETTINGS. Every row: event, ts, launch ($HOME_HUB_CBOX_LAUNCH),
                   session_id, transcript_path. SessionStart at ready; UserPromptSubmit (+prompt_sha =
                   hook.rs prompt_digest: sha256 of whitespace-joined words, 16 hex); Stop at turn end
                   (not on interrupt/crash); Notification {notification_type:"permission_prompt",
                   message:"Claude needs your permission to use Bash"} when a permission dialog opens.

I/O MODES
  pty (default)  raw tty on stdin, ANSI frames on stdout. SIGWINCH = resize.
  pane           FAKE_PANE_DIR=<dir>: input = bytes appended to <dir>/input.bin (polled); screen =
                 plain text <dir>/screen.txt (exactly ROWS lines, no ANSI); size = <dir>/size
                 "COLSxROWS" (default 120x40; a change = resize). <dir>/quit existing = clean exit.
                 <dir>/pid gets this process's pid.

ENV KNOBS
  FAKE_START_MS=N          blank screen for N ms before the ready screen (default 0)
  FAKE_TURN_MS=N           a normal turn's length (default 300)
  FAKE_SLOW_MS=N           a SLOW turn's length (default 3000)
  FAKE_TRANSCRIPT_LAG_MS=N every transcript row is written N ms late (order kept; default 0)
  FAKE_RESIZE_GARBAGE_MS=N after a resize, a garbage frame (half rules, no box, no dialog) for N ms
                           before the proper redraw (default 200)
  FAKE_CHUNKED=1           pty: every frame written in two chunks ~20 ms apart
  FAKE_TORN=1              pane: screen.txt written in place in two chunks (a reader may see half)
  FAKE_NO_PIDFILE=1        no pid file at all
  FAKE_PID_STALE=1         pid file written once at ready, never updated
  FAKE_PID_LAG_MS=N        every pid file update lands N ms late
  FAKE_PID_TORN=1          the first update after the ready write is truncated mid-JSON; the next
                           update writes it whole again
  FAKE_NOHOOKS=1           no hook rows
  FAKE_HOOK_DUP=1          every UserPromptSubmit and Stop row written twice
  FAKE_PASTE_LAG_MS=N      a bracketed paste shows in the box only N ms later (it is in the draft
                           at once: Enter before then submits it)
  FAKE_DROP_FIRST_ENTER=1  the first Enter on each distinct draft is lost (draft stays)

TRIGGERS (substring of a submitted message; the message is a normal turn otherwise)
  PERM    ~100 ms into the turn a permission dialog opens (Notification hook, waiting/permission).
          1 / 2 / Enter = yes (dialog closes, the turn runs its remaining time and ends normally);
          3 / Esc = no (interrupt "for tool use" row, no Stop, idle).
  TALL    like PERM, but the dialog body is taller than the screen (its top is clipped off).
  CRASH   exit(1) right after the user transcript row lands (no Stop, pid file left = stale).
  SLOW    the turn lasts FAKE_SLOW_MS.
COMMANDS (no turn, no hook, no transcript row)
  /model      the model picker (scen/model_picker.txt shape); Esc closes; a digit picks + closes.
  /anything   other slash commands: nothing happens (box cleared).
  DIALOG_ON   opens a permission dialog outside a turn (Notification hook, waiting/permission).
  DIALOG_OFF  typed (or pasted) into an open dialog and Enter: closes it. Any answer key closes an
              out-of-turn dialog too. Status goes back to idle.
KEYS
  Esc during a turn (no dialog) = interrupt ("[Request interrupted by user]" row, no Stop, idle).
  Enter during a turn does nothing (the draft stays in the box). Backspace / Ctrl-U edit the box.
  Bracketed paste shows in the box; >= 5 lines show as "[Pasted text #1 +N lines]".
  Ctrl-C clears the draft; twice within 2 s = clean exit. EOF on stdin (pty) = clean exit.
"""
import datetime
import hashlib
import json
import os
import select
import signal
import sys
import time
import tty
import uuid

ENV = os.environ


def knob(name, default=0):
    try:
        return int(ENV.get(name, default))
    except ValueError:
        return default


def flag(name):
    return ENV.get(name, "") not in ("", "0")


START_MS = knob("FAKE_START_MS")
TURN_MS = knob("FAKE_TURN_MS", 300)
SLOW_MS = knob("FAKE_SLOW_MS", 3000)
TLAG_MS = knob("FAKE_TRANSCRIPT_LAG_MS")
GARBAGE_MS = knob("FAKE_RESIZE_GARBAGE_MS", 200)
PID_LAG_MS = knob("FAKE_PID_LAG_MS")
PASTE_LAG_MS = knob("FAKE_PASTE_LAG_MS")
PANE_DIR = ENV.get("FAKE_PANE_DIR", "")

# ------------------------------------------------------------------ argv / identity


def parse_argv(argv):
    opts = {}
    i = 0
    while i < len(argv):
        a = argv[i]
        if a in ("--session-id", "--resume", "--settings", "--model", "--effort",
                 "--append-system-prompt", "--append-system-prompt-file") and i + 1 < len(argv):
            opts[a] = argv[i + 1]
            i += 2
        else:
            i += 1
    return opts


OPTS = parse_argv(sys.argv[1:])
SID = OPTS.get("--session-id") or OPTS.get("--resume") or str(uuid.uuid4())
CONFIG = ENV.get("CLAUDE_CONFIG_DIR") or os.path.join(os.path.expanduser("~"), ".claude")
CWD = os.getcwd()
SLUG = "".join(c if (c.isascii() and c.isalnum()) else "-" for c in CWD)
TRANSCRIPT = os.path.join(CONFIG, "projects", SLUG, SID + ".jsonl")
PIDFILE = os.path.join(CONFIG, "sessions", "%d.json" % os.getpid())
SETTINGS = OPTS.get("--settings") or ENV.get("CBOX_SETTINGS", "")
STARTED = int(time.time() * 1000)


def now_ms():
    return int(time.time() * 1000)


def iso():
    return datetime.datetime.now(datetime.timezone.utc).strftime("%Y-%m-%dT%H:%M:%S.%f")[:-3] + "Z"


# ------------------------------------------------------------------ timers

timers = []  # (due, seq, fn)
_seq = [0]


def later(ms, fn):
    _seq[0] += 1
    timers.append((time.monotonic() + ms / 1000.0, _seq[0], fn))


def fire_due():
    while True:
        t = time.monotonic()
        due = [x for x in timers if x[0] <= t]
        if not due:
            return
        first = min(due)
        timers.remove(first)
        first[2]()


def next_timeout():
    if not timers:
        return None
    return max(0.0, min(timers)[0] - time.monotonic())


# ------------------------------------------------------------------ pid file

pid_writes = [0]
pid_state = {"status": "idle", "waiting": None, "status_at": STARTED}


def pid_write_now(status, waiting, status_at):
    if flag("FAKE_NO_PIDFILE"):
        return
    if flag("FAKE_PID_STALE") and pid_writes[0] > 0:
        return
    row = {"pid": os.getpid(), "sessionId": SID, "cwd": CWD, "startedAt": STARTED,
           "version": "2.9.9-fake", "kind": "interactive", "entrypoint": "cli", "status": status}
    if waiting:
        row["waitingFor"] = waiting
    row["updatedAt"] = now_ms()
    row["statusUpdatedAt"] = status_at
    text = json.dumps(row)
    if flag("FAKE_PID_TORN") and pid_writes[0] == 1:
        text = text[: len(text) // 2]  # torn: half a JSON object
    pid_writes[0] += 1
    os.makedirs(os.path.dirname(PIDFILE), exist_ok=True)
    tmp = PIDFILE + ".tmp"
    with open(tmp, "w", encoding="utf-8") as f:
        f.write(text)
    os.replace(tmp, PIDFILE)


def set_status(status, waiting=None):
    if (status, waiting) != (pid_state["status"], pid_state["waiting"]):
        pid_state["status_at"] = now_ms()
    pid_state["status"], pid_state["waiting"] = status, waiting
    snap = (status, waiting, pid_state["status_at"])
    if PID_LAG_MS > 0:
        later(PID_LAG_MS, lambda: pid_write_now(*snap))
    else:
        pid_write_now(*snap)


# ------------------------------------------------------------------ transcript

t_last_due = [0.0]


def t_rows(rows, then=None):
    """Append rows to the transcript FAKE_TRANSCRIPT_LAG_MS late, in order; then() after."""
    def write():
        os.makedirs(os.path.dirname(TRANSCRIPT), exist_ok=True)
        with open(TRANSCRIPT, "a", encoding="utf-8") as f:
            f.write("".join(json.dumps(r) + "\n" for r in rows))
        if then:
            then()
    if TLAG_MS <= 0 and not timers_pending_transcript():
        write()
        return
    due = max(time.monotonic() + TLAG_MS / 1000.0, t_last_due[0])
    t_last_due[0] = due
    later(max(0.0, (due - time.monotonic()) * 1000.0), write)


def timers_pending_transcript():
    return t_last_due[0] > time.monotonic()


def user_row(text):
    return {"type": "user", "uuid": str(uuid.uuid4()), "timestamp": iso(), "sessionId": SID, "cwd": CWD,
            "message": {"role": "user", "content": text}}


def interrupt_row(tool):
    text = "[Request interrupted by user for tool use]" if tool else "[Request interrupted by user]"
    return {"type": "user", "uuid": str(uuid.uuid4()), "timestamp": iso(), "sessionId": SID, "cwd": CWD,
            "message": {"role": "user", "content": [{"type": "text", "text": text}]}}


def turn_end_rows():
    u = str(uuid.uuid4())
    ts = iso()
    a = {"type": "assistant", "uuid": u, "timestamp": ts, "sessionId": SID,
         "message": {"id": "m-" + u, "role": "assistant", "model": "claude-x",
                     "content": [{"type": "text", "text": "ok"}], "stop_reason": "end_turn"}}
    s = {"type": "system", "subtype": "turn_duration", "uuid": "sy-" + u, "timestamp": ts, "sessionId": SID}
    return [a, s]


# ------------------------------------------------------------------ hooks


def prompt_digest(text):
    return hashlib.sha256(" ".join(text.split()).encode()).hexdigest()[:16]


def hook(event, extra=None, dup=False):
    if flag("FAKE_NOHOOKS") or not SETTINGS:
        return
    sdir = os.path.dirname(SETTINGS)
    root = ENV.get("HOME_HUB_CBOX_ROOT") or os.path.dirname(sdir)
    chat = os.path.basename(sdir)
    if not root or not chat:
        return
    row = {"event": event, "ts": time.time(), "launch": ENV.get("HOME_HUB_CBOX_LAUNCH", ""),
           "session_id": SID, "transcript_path": TRANSCRIPT}
    row.update(extra or {})
    os.makedirs(os.path.join(root, chat), exist_ok=True)
    line = json.dumps(row) + "\n"
    with open(os.path.join(root, chat, "hooks.jsonl"), "a", encoding="utf-8") as f:
        f.write(line * (2 if dup and flag("FAKE_HOOK_DUP") else 1))


# ------------------------------------------------------------------ screen

size = [120, 40]  # cols, rows
hist = ["Claude ready"]
draft = ""
shown_draft = None  # FAKE_PASTE_LAG_MS: what the box shows while the paste is not drawn yet
collapsed = False
shown_collapsed = False
pasting = False
dialog = None  # None | "perm" | "tall" | "picker"
dialog_keys = ""
turn = None  # dict while a turn runs
phase = "start"  # start | ready
garbage_gen = [0]
in_garbage = [False]
dropped = set()
ctrl_c_at = [0.0]
footer_note = [""]

PERM_BODY = ["Bash command", "Tip: auto mode handles these prompts for you — choose \"switch to auto mode\" below",
             "Create empty file made.txt"]
PICKER = [
    "  Select model",
    "  Your pick is the default for new sessions. For other models, use --model.",
    "",
    "    1.  Default (recommended)  Opus 5.5 · Best for everyday, complex tasks",
    "    2.  Opus 5.5               For complex work and everyday tasks",
    "    3.  Fable 5.2              For your toughest challenges",
    "    4.  Sonnet 5.5             Most efficient for simpler tasks",
    "  > 5.  Haiku 5.5 √            Fastest for quick answers",
    "    ▸   More models",
    "",
    "  ◐ Medium effort (default) ←/→ to adjust",
    "",
    "  s to use this session only · Enter to save · Esc to cancel",
]


def header():
    return [" ▐▛███▛█   Claude Code v2.9.9-fake", "▝▜██████▀  Haiku 5.5 · Claude Max", " ▝▝   ▝▝   " + CWD, "", ""]


def perm_lines(cols, tall):
    rule = "─" * cols
    dash = "╌" * cols
    cmd = ["touch made.txt"]
    if tall:
        cmd = ["echo line %d of a very tall command" % i for i in range(size[1] * 2)]
    return ([rule] + [" " + l for l in PERM_BODY] + [dash] + [" " + l for l in cmd] + [dash]
            + [" Do you want to proceed?", " ❯ 1. Yes",
               "   2. Yes, and don't ask again for touch commands", "   3. No", "",
               " Esc to cancel · Tab to amend", rule])


def frame_lines():
    cols, rows = size
    rule = "─" * cols
    lines = header() + list(hist)
    if dialog in ("perm", "tall"):
        lines += perm_lines(cols, dialog == "tall")
    elif dialog == "picker":
        lines += [rule] + PICKER
    else:
        if turn is not None:
            lines += ["", "✻ Working… (esc to interrupt)", ""]
        d = draft if shown_draft is None else shown_draft
        c = collapsed if shown_draft is None else shown_collapsed
        if c:
            box = ["❯ [Pasted text #1 +%d lines]" % d.count("\n")]
        else:
            parts = d.split("\n")
            box = ["❯ " + parts[0]] + ["  " + p for p in parts[1:]]
        lines += [rule] + box + [rule, footer_note[0] or "  ◐ medium · /effort"]
    return wrap(lines, cols)[-rows:]


def wrap(lines, cols):
    outl = []
    for l in lines:
        for part in l.split("\n"):
            while len(part) > cols:
                outl.append(part[:cols])
                part = part[cols:]
            outl.append(part)
    return outl


def garbage_lines():
    cols = size[0]
    half = "─" * max(1, cols // 2)
    return ["", "  ·", half, "", half, "", " ✻", half[: cols // 3]]


def emit(lines, cursor_box=False):
    if PANE_DIR:
        rows = size[1]
        body = (lines + [""] * rows)[:rows]
        text = "\n".join(body) + "\n"
        path = os.path.join(PANE_DIR, "screen.txt")
        if flag("FAKE_TORN"):
            half = len(text) // 2
            with open(path, "w", encoding="utf-8") as f:
                f.write(text[:half])
                f.flush()
                time.sleep(0.015)
                f.write(text[half:])
        else:
            tmp = path + ".tmp"
            with open(tmp, "w", encoding="utf-8") as f:
                f.write(text)
            os.replace(tmp, path)
        return
    data = ("\x1b[2J\x1b[H" + "\r\n".join(lines)).encode()
    if flag("FAKE_CHUNKED"):
        half = len(data) // 2
        os.write(1, data[:half])
        time.sleep(0.02)
        os.write(1, data[half:])
    else:
        os.write(1, data)


def draw():
    if phase != "ready" or in_garbage[0]:
        return
    emit(frame_lines())


def resized(cols, rows):
    size[0], size[1] = cols, rows
    if phase != "ready":
        return
    in_garbage[0] = True
    garbage_gen[0] += 1
    gen = garbage_gen[0]
    emit(garbage_lines())

    def done():
        if garbage_gen[0] == gen:
            in_garbage[0] = False
            draw()
    later(GARBAGE_MS, done)


# ------------------------------------------------------------------ turns


def start_turn(text):
    global turn
    hist.append("❯ " + text.replace("\n", "\n  "))
    hook("UserPromptSubmit", {"prompt_sha": prompt_digest(text)}, dup=True)
    length = SLOW_MS if "SLOW" in text else TURN_MS
    turn = {"gen": 0, "left": length, "started": time.monotonic()}
    set_status("busy")
    crash = "CRASH" in text
    t_rows([user_row(text)], then=(lambda: os._exit(1)) if crash else None)
    schedule_end()
    if "PERM" in text or "TALL" in text:
        kind = "tall" if "TALL" in text else "perm"
        g = turn["gen"]
        later(min(100, max(1, length // 2)), lambda: open_turn_dialog(g, kind))
    draw()


def schedule_end():
    turn["gen"] += 1
    g = turn["gen"]
    turn["started"] = time.monotonic()
    later(turn["left"], lambda: end_turn(g))


def open_turn_dialog(g, kind):
    global dialog
    if turn is None or turn["gen"] != g or dialog:
        return
    turn["left"] = max(0, turn["left"] - int((time.monotonic() - turn["started"]) * 1000))
    turn["gen"] += 1  # pauses the end timer
    dialog = kind
    turn["dialog"] = True
    hook("Notification", {"notification_type": "permission_prompt",
                          "message": "Claude needs your permission to use Bash"})
    set_status("waiting", "permission")
    draw()


def end_turn(g):
    global turn
    if turn is None or turn["gen"] != g:
        return
    turn = None
    t_rows(turn_end_rows())
    hook("Stop", dup=True)
    hist.append("● ok")
    set_status("idle")
    draw()


def interrupt(tool):
    global turn, dialog
    turn = None
    dialog = None
    t_rows([interrupt_row(tool)])
    hist.append("  ⎿  Interrupted · What should Claude do instead?")
    set_status("idle")
    draw()


def open_free_dialog():
    global dialog
    dialog = "perm"
    hook("Notification", {"notification_type": "permission_prompt",
                          "message": "Claude needs your permission to use Bash"})
    set_status("waiting", "permission")
    draw()


def close_dialog(answer_yes):
    """Close the open dialog. answer_yes: True yes, False no/Esc."""
    global dialog
    kind = dialog
    dialog = None
    if kind == "picker":
        set_status("busy" if turn else "idle")
        draw()
        return
    if turn is not None and turn.get("dialog"):
        turn["dialog"] = False
        if answer_yes:
            set_status("busy")
            schedule_end()
            draw()
        else:
            interrupt(True)
        return
    set_status("busy" if turn else "idle")
    draw()


def dialog_key(c):
    global dialog_keys
    if dialog == "picker":
        if c.isdigit():
            hist.append("  ⎿  Set model to option " + c)
            close_dialog(True)
        elif c in "\r\n":
            close_dialog(True)
        return
    if c in "\r\n":
        keys, dialog_keys = dialog_keys, ""
        close_dialog("DIALOG_OFF" not in keys)
    elif c in "12":
        dialog_keys = ""
        close_dialog(True)
    elif c == "3":
        dialog_keys = ""
        close_dialog(False)
    elif c >= " ":
        dialog_keys += c


def esc():
    if dialog == "picker":
        close_dialog(True)
    elif dialog:
        close_dialog(False)
    elif turn is not None:
        interrupt(False)


def enter():
    global draft, collapsed, shown_draft
    if turn is not None:
        return  # nothing is queued: the draft stays in the box
    if not draft.strip():
        return
    if flag("FAKE_DROP_FIRST_ENTER") and draft not in dropped:
        dropped.add(draft)
        return
    text, draft, collapsed, shown_draft = draft, "", False, None
    if text.strip() == "DIALOG_ON":
        open_free_dialog()
        return
    if text.strip() == "DIALOG_OFF":
        draw()
        return
    if text.startswith("/"):
        if text.strip() == "/model":
            global dialog
            dialog = "picker"
            set_status("waiting", "dialog open")
        draw()
        return
    start_turn(text)


def ctrl_c():
    global draft, collapsed
    t = time.monotonic()
    if t - ctrl_c_at[0] < 2.0:
        clean_exit()
    ctrl_c_at[0] = t
    draft, collapsed = "", False
    footer_note[0] = "  Press Ctrl-C again to exit"

    def clear():
        footer_note[0] = ""
        draw()
    later(2000, clear)
    draw()


def char(c):
    global draft, dialog_keys
    if pasting:
        if dialog:
            dialog_keys += c
        else:
            draft += "\n" if c in "\r\n" else c
        return
    if c == "\x03":
        ctrl_c()
        return
    if phase != "ready":
        return
    if dialog:
        dialog_key(c)
        return
    if c in "\r\n":
        enter()
    elif c == "\x15":
        draft = ""
        draw()
    elif c in "\x7f\b":
        draft = draft[:-1]
        draw()
    elif c >= " ":
        draft += c
        draw()


paste_before = [""]


def paste_start():
    paste_before[0] = draft


def paste_end():
    global collapsed, shown_draft, shown_collapsed
    if dialog:
        return
    collapsed = draft.count("\n") >= 4
    if PASTE_LAG_MS > 0:
        if shown_draft is None:
            shown_draft, shown_collapsed = paste_before[0], False

        def show():
            global shown_draft
            shown_draft = None
            draw()
        later(PASTE_LAG_MS, show)
        return
    draw()


# ------------------------------------------------------------------ input


pending = [""]


def feed(data):
    global pasting
    pending[0] += data.decode("utf-8", "replace") if isinstance(data, bytes) else data
    p = pending[0]
    while p:
        if p[0] != "\x1b":
            char(p[0])
            p = p[1:]
            continue
        if len(p) == 1:
            p = ""
            if not pasting:
                esc()
            continue
        if p[1] != "[":
            if p[1] == "\x1b":  # Esc Esc
                p = p[1:]
                if not pasting:
                    esc()
                continue
            p = p[2:]  # Alt-something
            continue
        end = next((i for i in range(2, len(p)) if p[i].isalpha() or p[i] == "~"), None)
        if end is None:
            break
        seq, p = p[: end + 1], p[end + 1:]
        if seq == "\x1b[200~":
            pasting = True
            paste_start()
        elif seq == "\x1b[201~":
            pasting = False
            paste_end()
    pending[0] = p


def clean_exit():
    try:
        os.unlink(PIDFILE)
    except OSError:
        pass
    os._exit(0)


def ready():
    global phase
    phase = "ready"
    pid_write_now("idle", None, pid_state["status_at"])
    hook("SessionStart")
    draw()


def read_size_file():
    try:
        with open(os.path.join(PANE_DIR, "size"), encoding="utf-8") as f:
            c, r = f.read().strip().lower().split("x")
            return int(c), int(r)
    except (OSError, ValueError):
        return 120, 40


def main_pane():
    os.makedirs(PANE_DIR, exist_ok=True)
    with open(os.path.join(PANE_DIR, "pid"), "w") as f:
        f.write(str(os.getpid()))
    size[0], size[1] = read_size_file()
    inp = os.path.join(PANE_DIR, "input.bin")
    offset = os.path.getsize(inp) if os.path.exists(inp) else 0
    emit([])
    later(START_MS, ready)
    while True:
        fire_due()
        if os.path.exists(os.path.join(PANE_DIR, "quit")):
            clean_exit()
        s = read_size_file()
        if s != tuple(size):
            resized(*s)
        try:
            with open(inp, "rb") as f:
                f.seek(offset)
                data = f.read()
        except OSError:
            data = b""
        if data:
            offset += len(data)
            feed(data)
            continue
        t = next_timeout()
        time.sleep(0.01 if t is None else min(0.01, t))


def term_size():
    try:
        s = os.get_terminal_size(1)
        return s.columns, s.lines
    except OSError:
        return 120, 40


def main_pty():
    rfd, wfd = os.pipe()
    os.set_blocking(wfd, False)
    signal.signal(signal.SIGWINCH, lambda *_: os.write(wfd, b"w"))
    try:
        tty.setraw(0)
    except Exception:
        pass
    size[0], size[1] = term_size()
    emit([])
    later(START_MS, ready)
    while True:
        fire_due()
        try:
            r, _, _ = select.select([0, rfd], [], [], next_timeout())
        except InterruptedError:
            continue
        if rfd in r:
            os.read(rfd, 64)
            resized(*term_size())
        if 0 in r:
            data = os.read(0, 4096)
            if not data:
                clean_exit()
            feed(data)


if __name__ == "__main__":
    if PANE_DIR:
        main_pane()
    else:
        main_pty()
