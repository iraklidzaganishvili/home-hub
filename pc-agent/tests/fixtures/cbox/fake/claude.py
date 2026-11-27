"""A stand-in for the claude CLI in the pc-agent session tests (unix, under a pty).

As lossy as the real one where typing is concerned: it draws a transcript area and Claude's
input box (two full-width rules, the prompt between them, a status row below, the cursor in the
box). Typed text and bracketed pastes show in the box before their Enter; Enter moves the box's
text up into the transcript as `❯ text`. Commands (a line or the first line of a multi-line
paste): MENU1 / REDRAW / MENU3 / PICK draw a dialog from <dir>/p1|p1b|p3|p4.txt (a multi-line
paste whose first line is one opens it at the paste's end, leaving the paste in the box: a
dialog that opened during the pause before the Enter); CLEAR closes the dialog; BLANK draws a screen with neither (a partial redraw). While a dialog
is up, keys go to it (ignored) and the box keeps its text. A paste of five or more lines shows
collapsed. Backspace / Ctrl-U edit the box. A submitted message (not a command) fires Claude's
hooks like a quick turn does: UserPromptSubmit (with the prompt's digest, as pc-agent's hook
records it) then Stop, into <root>/<chat id>/hooks.jsonl ($CBOX_SETTINGS = the --settings path;
none with FAKE_NOHOOKS=1). Commands (dialogs, CLEAR, BLANK) fire no hook. Like the real one, a
slash command (`/x`) or a bash-mode line (a draft starting with `!`: the box's prompt character
turns `!` and the box shows the rest) fires no hook and leaves no `❯` line; `/compact` leaves
a spinner row above the box (Claude busy) until CLEAR. The first Enter on a draft holding STUCK
is lost (the draft stays in the box: an Enter that never reached Claude). Like the real box, an
Enter on a draft ending in a backslash turns it into a new line (nothing is submitted). With
FAKE_SUGGEST=1 it shows a prompt suggestion (grey text in the empty box, gone on the first key or
paste) after each submitted message, unless suggestions are off like the real one reads it:
$CLAUDE_CODE_ENABLE_PROMPT_SUGGESTION first, else "promptSuggestionEnabled" in the settings file.
With FAKE_ESC=1 a lone Escape closes an open dialog like the real one cancels it (the box comes back
with whatever text it held). With FAKE_ENTERED=<file>, every Enter on the box appends what it
submitted (as JSON) to that file.

argv: <cols> <dir> [dialog]   (dialog: something else drew the first screen; start in dialog mode)
"""
import hashlib
import json
import os
import sys
import time
import tty

COLS = int(sys.argv[1])
DIR = sys.argv[2]
RULE = "─" * COLS
FILES = {"MENU1": "p1.txt", "REDRAW": "p1b.txt", "MENU3": "p3.txt", "PICK": "p4.txt"}

hist = ["Claude ready"]
draft = ""
keys = ""
mode = "dialog" if len(sys.argv) > 3 else "input"
pasting = False
collapsed = False  # a long paste shows as "[Pasted text #1 +N lines]", like the real box
stuck = set()  # drafts whose first Enter was lost
suggest = ""  # the prompt suggestion shown in the empty box (FAKE_SUGGEST)


def suggestions_on():
    if not os.environ.get("FAKE_SUGGEST"):
        return False
    env = os.environ.get("CLAUDE_CODE_ENABLE_PROMPT_SUGGESTION")
    if env is not None:
        return env.strip().lower() not in ("false", "0", "no", "off")
    try:
        with open(os.environ.get("CBOX_SETTINGS", ""), encoding="utf-8") as f:
            return json.load(f).get("promptSuggestionEnabled") is not False
    except (OSError, ValueError):
        return True


def out(s):
    os.write(1, s.encode())


def draw():
    prompt = "❯"
    shown = draft
    if draft.startswith("!"):
        prompt, shown = "!", draft[1:]
    if collapsed:
        box = "[Pasted text #1 +%d lines]" % draft.count("\n")
    elif not draft and suggest:
        box = "\x1b[2m" + suggest + "\x1b[0m"  # grey: a screen capture loses that
    else:
        box = shown.replace("\n", "\r\n  ")
    out("\x1b[2J\x1b[H" + "\r\n".join(hist) + "\r\n" + RULE + "\r\n" + prompt + " " + box + "\x1b7\r\n" + RULE
        + "\r\n  ◐ medium · /effort\x1b8")


def command(text):
    for word, name in FILES.items():
        if word in text:
            return word, name
    if "CLEAR" in text:
        return "CLEAR", None
    if "BLANK" in text:
        return "BLANK", None
    return None


def run(cmd):
    global mode, hist
    word, name = cmd
    if word == "CLEAR":
        mode = "input"
        hist = ["Claude ready"]
        draw()
        return
    mode = "dialog"
    if word == "BLANK":
        out("\x1b[2J\x1b[H\u25cf Thinking\u2026\r\n")  # neither the input box nor a dialog
        return
    try:
        with open(os.path.join(DIR, name), encoding="utf-8") as f:
            text = f.read()
    except OSError:
        text = "(no such dialog)\n"
    out("\x1b[2J\x1b[H" + text.replace("\r\n", "\n").replace("\n", "\r\n"))


def hooks(text):
    settings = os.environ.get("CBOX_SETTINGS", "")
    root = os.environ.get("HOME_HUB_CBOX_ROOT", "")
    if not settings or not root or os.environ.get("FAKE_NOHOOKS"):
        return
    chat = os.path.basename(os.path.dirname(settings))
    digest = hashlib.sha256(" ".join(text.split()).encode()).hexdigest()[:16]
    launch = os.environ.get("HOME_HUB_CBOX_LAUNCH", "")
    with open(os.path.join(root, chat, "hooks.jsonl"), "a", encoding="utf-8") as f:
        for row in ({"event": "UserPromptSubmit", "prompt_sha": digest}, {"event": "Stop"}):
            row.update({"ts": time.time(), "launch": launch})
            f.write(json.dumps(row) + "\n")


def enter():
    global draft, keys, collapsed, suggest
    collapsed = False
    if mode == "dialog":
        cmd = command(keys)
        keys = ""
        if cmd:
            run(cmd)
        return
    if "STUCK" in draft and draft not in stuck:
        stuck.add(draft)  # this Enter never reached Claude: the draft stays
        draw()
        return
    if draft.endswith("\\"):
        draft = draft[:-1] + "\n"  # backslash + Enter: a new line in the box, no submit
        draw()
        return
    text, draft = draft, ""
    if os.environ.get("FAKE_ENTERED"):
        with open(os.environ["FAKE_ENTERED"], "a", encoding="utf-8") as f:
            f.write(json.dumps(text) + "\n")
    cmd = command(text)
    if cmd:
        run(cmd)  # no hook: the dialog that opens is what pc-agent sees
        return
    if text.startswith("!") or text.startswith("/"):
        if text.strip() == "/compact":
            hist.append("✻ Compacting… (esc to interrupt)")
        elif text.startswith("!"):
            hist.append("! " + text[1:])
        draw()  # no hook, no transcript user message
        return
    hist.append("❯ " + text.replace("\n", "\n  "))
    hooks(text)
    suggest = "run the tests" if suggestions_on() else ""
    draw()


def escape():
    global mode, keys
    mode, keys = "input", ""
    draw()


def paste_end():
    global collapsed
    collapsed = draft.count("\n") >= 4
    first = draft.split("\n", 1)[0]
    cmd = command(first) if "\n" in draft else None
    if mode == "input" and cmd:
        run(cmd)
    elif mode == "input":
        draw()


def char(c):
    global draft, keys, suggest
    if c >= " " or c in "\x7f\b\x15":
        suggest = ""  # typing replaces the suggestion
    if pasting:
        draft += "\n" if c in "\r\n" else c
        return
    if c in "\r\n":
        enter()
    elif mode == "dialog":
        keys += c
    elif c in "\x7f\b" or c == "\x15":
        draft = "" if c == "\x15" else draft[:-1]
        draw()
    elif c >= " ":
        draft += c
        draw()


def main():
    global pasting, suggest
    tty.setraw(0)
    if mode == "input":
        draw()
    pending = ""
    while True:
        data = os.read(0, 4096)
        if not data:
            return
        pending += data.decode("utf-8", "replace")
        while pending:
            if pending[0] != "\x1b":
                char(pending[0])
                pending = pending[1:]
                continue
            if len(pending) == 1:
                pending = ""  # a lone Escape key
                if os.environ.get("FAKE_ESC") and mode == "dialog":
                    escape()
                continue
            if pending[1] != "[":
                pending = pending[2:]  # Alt-something: ignored
                continue
            end = next((i for i in range(2, len(pending)) if pending[i].isalpha() or pending[i] == "~"), None)
            if end is None:
                break  # the rest of the sequence comes with the next read
            seq, pending = pending[: end + 1], pending[end + 1 :]
            if seq == "\x1b[200~":
                pasting = True
                suggest = ""
            elif seq == "\x1b[201~":
                pasting = False
                paste_end()


main()
