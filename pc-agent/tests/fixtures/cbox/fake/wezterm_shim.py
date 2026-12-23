#!/usr/bin/env python3
"""wezterm_shim.py: a fake `wezterm` executable for the cbox engine tests (python3, stdlib only).

State dir: $SHIM_DIR.
  <SHIM_DIR>/panes.json        what `list --format json` prints (missing -> "[]")
  <SHIM_DIR>/pane-N/screen.txt what `get-text --pane-id N` prints (claude_v2.py pane mode writes it)
  <SHIM_DIR>/pane-N/input.bin  where `send-text --pane-id N` appends (claude_v2.py pane mode reads it)
  <SHIM_DIR>/calls.jsonl       one JSON line per call: {argv, ts, no_auto_start, socket, stdin?}
  <SHIM_DIR>/count             call counter for SHIM_FAIL_EVERY

argv: [cli] [--no-auto-start] <subcommand> ...
  A call without --no-auto-start exits 3 ("would auto-start" on stderr): real code must never
  auto-start WezTerm.
  list --format json
  get-text --pane-id N [--start-line K] [--end-line K] [--escapes]   (negative K = from the end)
  send-text --pane-id N [--no-paste] [TEXT]   (TEXT, else stdin; wrapped in ESC[200~ … ESC[201~
                                               unless --no-paste)
  activate-pane --pane-id N                    no-op
Missing pane dir -> exit 1 "pane not found". SHIM_FAIL_EVERY=N: every Nth call exits 1.
"""
import fcntl
import json
import os
import sys
import time

DIR = os.environ.get("SHIM_DIR", "")


def die(code, msg):
    sys.stderr.write(msg + "\n")
    sys.exit(code)


def opt(args, name):
    if name in args:
        i = args.index(name)
        if i + 1 < len(args):
            return args[i + 1]
    return None


def bump():
    """The call's number (1-based), counted under a lock (calls may race)."""
    path = os.path.join(DIR, "count")
    with open(path, "a+", encoding="utf-8") as f:
        fcntl.flock(f, fcntl.LOCK_EX)
        f.seek(0)
        try:
            n = int(f.read().strip() or "0") + 1
        except ValueError:
            n = 1
        f.seek(0)
        f.truncate()
        f.write(str(n))
        return n


def main():
    if not DIR:
        die(2, "SHIM_DIR not set")
    os.makedirs(DIR, exist_ok=True)
    argv = sys.argv[1:]
    args = list(argv)
    if args[:1] == ["cli"]:
        args = args[1:]
    no_auto = False
    if args[:1] == ["--no-auto-start"]:
        no_auto = True
        args = args[1:]
    sub = args[0] if args else ""
    stdin = None
    if sub == "send-text":
        rest = [a for a in args[1:] if a != "--no-paste"]
        pid_i = rest.index("--pane-id") if "--pane-id" in rest else -1
        if pid_i >= 0:
            del rest[pid_i:pid_i + 2]
        if not rest:
            stdin = sys.stdin.buffer.read().decode("utf-8", "replace")
    call = {"argv": argv, "ts": time.time(), "no_auto_start": no_auto,
            "socket": os.environ.get("WEZTERM_UNIX_SOCKET")}
    if stdin is not None:
        call["stdin"] = stdin
    with open(os.path.join(DIR, "calls.jsonl"), "a", encoding="utf-8") as f:
        fcntl.flock(f, fcntl.LOCK_EX)
        f.write(json.dumps(call) + "\n")
    n = bump()
    if not no_auto:
        die(3, "would auto-start")
    every = int(os.environ.get("SHIM_FAIL_EVERY", "0") or 0)
    if every > 0 and n % every == 0:
        die(1, "shim: injected failure (call %d)" % n)

    if sub == "list":
        try:
            with open(os.path.join(DIR, "panes.json"), encoding="utf-8") as f:
                sys.stdout.write(f.read())
        except OSError:
            sys.stdout.write("[]\n")
        return
    if sub not in ("get-text", "send-text", "activate-pane"):
        die(2, "shim: unknown subcommand %r" % sub)
    pane = opt(args, "--pane-id")
    pdir = os.path.join(DIR, "pane-%s" % pane)
    if pane is None or not os.path.isdir(pdir):
        die(1, "pane not found")
    if sub == "activate-pane":
        return
    if sub == "get-text":
        try:
            with open(os.path.join(pdir, "screen.txt"), encoding="utf-8", errors="replace") as f:
                lines = f.read().split("\n")
        except OSError:
            lines = []
        if lines and lines[-1] == "":
            lines.pop()
        start, end = opt(args, "--start-line"), opt(args, "--end-line")
        n_lines = len(lines)

        def index(k):
            k = int(k)
            return n_lines + k if k < 0 else k
        lo = max(0, index(start)) if start is not None else 0
        hi = min(n_lines, index(end) + 1) if end is not None else n_lines
        sys.stdout.write("".join(l + "\n" for l in lines[lo:hi]))
        return
    # send-text
    rest = [a for a in args[1:] if a != "--no-paste"]
    i = rest.index("--pane-id")
    del rest[i:i + 2]
    text = rest[0] if rest else (stdin or "")
    if "--no-paste" not in args:
        text = "\x1b[200~" + text + "\x1b[201~"
    with open(os.path.join(pdir, "input.bin"), "ab") as f:
        f.write(text.encode("utf-8"))


if __name__ == "__main__":
    main()
