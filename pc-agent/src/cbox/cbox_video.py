#!/usr/bin/env python3
"""cbox_video: let a Claude session "watch" a video and seek in it.

Single file, stdlib only, Python >= 3.11, Linux and Windows. The same file runs on
the reference app (web-app backend) and on the user's Windows PC (pc-agent vendors a copy).

    cbox_video.py fetch <url|/abs/local/file> [--lang xx]   -> JSON + <cache>/<id>/index.md
    cbox_video.py frame <id> <t>                            -> one JPG path
    cbox_video.py span <id> <t1> <t2> [--fps N]             -> contact sheet, then <=12 frame paths
    cbox_video.py transcript <id> [<t1> <t2>]               -> "[mm:ss] text" lines
    cbox_video.py list | gc

t is seconds (754, 754.5), mm:ss or hh:mm:ss. Errors are one stderr line
"error: <code>: <message>". Exit codes: 0 ok, 1 other, 2 usage, 3 blocked by the
site (never bypassed), 4 missing tool, 5 over a cap.

HARD RULE: this helper never beats bot detection. It builds every yt-dlp argv itself,
takes no passthrough arguments, ignores yt-dlp config files (which could carry cookies)
and refuses to run an argv that holds a cookie/proxy/geo/impersonation/login flag.
yt-dlp also impersonates a browser ON ITS OWN whenever curl_cffi is importable (YouTube
subtitles, Vimeo, TikTok, ...), so yt-dlp only ever runs as a Python module through a
shim that blocks curl_cffi; the standalone yt-dlp binary (which bundles it) is never used.
"""
from __future__ import annotations

import argparse
import hashlib
import html
import json
import os
import re
import shutil
import subprocess
import sys
import threading
import time
from datetime import datetime, timezone
from pathlib import Path
from urllib.parse import urlparse

EXIT_OK, EXIT_OTHER, EXIT_USAGE, EXIT_BLOCKED, EXIT_TOOL, EXIT_CAP = 0, 1, 2, 3, 4, 5
ID_RE = re.compile(r"^[A-Za-z0-9_-]{1,64}$")
LANG_RE = re.compile(r"^[A-Za-z]{2,3}(-[A-Za-z0-9]{1,8})*$")
MAX_SPAN_FRAMES = 12
IS_WINDOWS = os.name == "nt"


class CboxError(Exception):
    def __init__(self, code: str, message: str, exit_code: int = EXIT_OTHER):
        super().__init__(message)
        self.code, self.message, self.exit_code = code, message, exit_code


def blocked(reason: str) -> CboxError:
    return CboxError("blocked", f"{reason}. Not bypassing it.", EXIT_BLOCKED)


# ---------------------------------------------------------------- settings / caps

def _env_num(name: str, default: float) -> float:
    try:
        value = float(os.environ.get(name, ""))
        return value if value >= 0 else default
    except ValueError:
        return default


def caps() -> dict:
    """All limits, read from the environment on every call (tests override them)."""
    return {
        "max_duration": _env_num("CBOX_VIDEO_MAX_HOURS", 4) * 3600,
        "max_file": int(_env_num("CBOX_VIDEO_MAX_FILE_GB", 1.5) * 1024**3),
        "cache": int(_env_num("CBOX_VIDEO_CACHE_GB", 6) * 1024**3),
        "expire": _env_num("CBOX_VIDEO_EXPIRE_DAYS", 7) * 86400,
        "whisper_max": _env_num("CBOX_VIDEO_WHISPER_MAX_MIN", 90) * 60,
        "span_max": _env_num("CBOX_VIDEO_SPAN_MAX", 120),
        "clip_max": int(_env_num("CBOX_VIDEO_CLIP_MAX_MB", 300) * 1024**2),
        "keyframes": max(1, int(_env_num("CBOX_VIDEO_KEYFRAMES", 120))),
        "dl_timeout": _env_num("CBOX_VIDEO_DL_TIMEOUT", 1800),
        "lock_wait": _env_num("CBOX_VIDEO_LOCK_WAIT", 900),
        "lock_stale": _env_num("CBOX_VIDEO_LOCK_STALE", 120),
        "lock_beat": _env_num("CBOX_VIDEO_LOCK_BEAT", 20),
    }


def cache_dir() -> Path:
    env = os.environ.get("CBOX_VIDEO_DIR")
    if env:
        base = Path(env).expanduser()
    elif IS_WINDOWS:
        local = os.environ.get("LOCALAPPDATA") or str(Path.home() / "AppData" / "Local")
        base = Path(local) / "cbox-video"  # not under home-hub: pc-agent refuses [[send:]] there
    else:
        base = Path.home() / ".cache" / "cbox-video"
    base.mkdir(parents=True, exist_ok=True)
    return base.resolve()


# ---------------------------------------------------------------- tools

TOOL_ENV = {"yt-dlp": "CBOX_YTDLP_PYTHON", "ffmpeg": "CBOX_FFMPEG", "ffprobe": "CBOX_FFPROBE",
            "whisper-cli": "CBOX_WHISPER"}
TOOL_NAMES = {"ffmpeg": ("ffmpeg",), "ffprobe": ("ffprobe",),
              "whisper-cli": ("whisper-cli", "whisper-cpp")}

# yt-dlp runs only as `<python> -c YTDLP_SHIM <args>`. Blocking curl_cffi turns off every
# impersonation target (yt-dlp then lists them all as "unavailable"); dropping "" from
# sys.path keeps a module planted in the working directory from loading.
YTDLP_SHIM = ("import sys; sys.path[:] = [p for p in sys.path if p]; sys.modules['curl_cffi'] = None; "
              "sys.argv[0] = 'yt-dlp'; from yt_dlp import main; main()")
YTDLP_PROBE = ("import sys; sys.path[:] = [p for p in sys.path if p]; sys.modules['curl_cffi'] = None\n"
               "import yt_dlp\n"
               "try:\n"
               "    from yt_dlp.options import create_parser\n"
               "    plug = create_parser().has_option('--no-plugin-dirs')\n"
               "except Exception:\n"
               "    plug = False\n"
               "print('cbox-ytdlp-ok', int(bool(plug)))\n")
YTDLP_MISSING = ("missing: yt-dlp Python package (pip install yt-dlp); the standalone yt-dlp binary "
                 "impersonates browsers, which is not allowed")
PY_NAME = re.compile(r"python[0-9.]*(\.exe)?", re.I)
PIP_SH_EXEC = re.compile("'{3}exec' \"([^\"]+)\" ")  # pip's sh launcher, 2nd line
_YTDLP_CACHE: dict = {}


def probe_ytdlp_python(py: str) -> bool | None:
    """None if `py` can't import yt_dlp (curl_cffi blocked, as in the shim); otherwise
    whether that yt-dlp knows --no-plugin-dirs."""
    try:
        rc, out, _err = run([py, "-c", YTDLP_PROBE], 30, "yt-dlp probe")
    except CboxError:
        return None
    m = re.search(r"cbox-ytdlp-ok ([01])", out)
    return None if rc != 0 or not m else m.group(1) == "1"


def script_python(script: str) -> str | None:
    """Interpreter behind a pip/distro `yt-dlp` launcher: a #!...python script, pip's
    /bin/sh launcher for paths with spaces, or on Windows the python.exe next to a
    Scripts\\yt-dlp.exe. A frozen standalone binary gives None."""
    path = Path(script)
    try:
        with open(path, "rb") as fh:
            head = fh.read(512)
    except OSError:
        return None
    if head.startswith(b"#!"):
        lines = head[2:].decode("utf-8", "replace").splitlines() or [""]
        parts = lines[0].split()
        if parts and Path(parts[0]).name == "env":
            parts = [a for a in parts[1:] if not a.startswith("-") and "=" not in a]
        if parts and PY_NAME.fullmatch(Path(parts[0]).name):
            return parts[0] if os.path.isabs(parts[0]) else shutil.which(parts[0])
        if parts and Path(parts[0]).name == "sh" and len(lines) > 1:
            m = PIP_SH_EXEC.match(lines[1] + " ")
            if m and PY_NAME.fullmatch(Path(m.group(1)).name):
                return m.group(1)
        return None
    if IS_WINDOWS and path.parent.name.lower() == "scripts":
        for cand in (path.parent / "python.exe", path.parent.parent / "python.exe"):
            if cand.is_file():
                return str(cand)
    return None


def ytdlp_pythons():
    """Interpreters to try for yt-dlp, in order; only CBOX_YTDLP_PYTHON if it is set."""
    env = os.environ.get("CBOX_YTDLP_PYTHON")
    if env:
        path = Path(env).expanduser()
        yield str(path) if path.is_file() else shutil.which(env)
        return
    yield sys.executable
    script = shutil.which("yt-dlp")
    if script:
        yield script_python(script)
    for name in ("python3", "python"):
        yield shutil.which(name)


def find_ytdlp() -> list[str] | None:
    """argv prefix that runs yt-dlp through the shim, or None. Never a standalone binary."""
    key = (os.environ.get("CBOX_YTDLP_PYTHON", ""), os.environ.get("PATH", ""), sys.executable)
    if key not in _YTDLP_CACHE:
        found = None
        for py in dict.fromkeys(p for p in ytdlp_pythons() if p):
            plug = probe_ytdlp_python(py)
            if plug is not None:
                found = [py, "-c", YTDLP_SHIM] + (["--no-plugin-dirs"] if plug else [])
                break
        _YTDLP_CACHE[key] = found
    return _YTDLP_CACHE[key]


def find_tool(name: str) -> list[str] | None:
    """argv prefix for a tool: env override, then PATH, then fallbacks; None if absent.
    An env override that points nowhere counts as missing (no silent fallback)."""
    if name == "yt-dlp":
        return find_ytdlp()
    env = os.environ.get(TOOL_ENV[name])
    if env:
        path = Path(env).expanduser()
        if path.is_file():
            return [sys.executable, str(path)] if path.suffix == ".py" else [str(path)]
        found = shutil.which(env)
        return [found] if found else None
    for exe in TOOL_NAMES[name]:
        found = shutil.which(exe)
        if found:
            return [found]
    if IS_WINDOWS:
        local = os.environ.get("LOCALAPPDATA") or str(Path.home() / "AppData" / "Local")
        for exe in TOOL_NAMES[name]:
            cand = Path(local) / "home-hub" / "tools" / f"{exe}.exe"
            if cand.is_file():
                return [str(cand)]
    return None


def need_tool(name: str) -> list[str]:
    tool = find_tool(name)
    if not tool and name == "yt-dlp":
        raise CboxError("missing-tool", YTDLP_MISSING, EXIT_TOOL)
    if not tool:
        raise CboxError("missing-tool", f"{name} is not installed (put it on PATH or set "
                        f"{TOOL_ENV[name]})", EXIT_TOOL)
    return tool


def child_env() -> dict:
    """os.environ without any *_proxy variable (any case): no tool run here goes through a proxy."""
    env = {k: v for k, v in os.environ.items() if not k.lower().endswith("_proxy")}
    env.update(PYTHONUTF8="1", PYTHONIOENCODING="utf-8")
    return env


def _kill_tree(proc: subprocess.Popen) -> None:
    """yt-dlp's ffmpeg is a grandchild that keeps writing if only yt-dlp dies."""
    try:
        if IS_WINDOWS:
            subprocess.run(["taskkill", "/T", "/F", "/PID", str(proc.pid)], stdin=subprocess.DEVNULL,
                           capture_output=True, timeout=30,
                           creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0))
        else:
            os.killpg(proc.pid, 9)
    except (OSError, subprocess.SubprocessError):
        pass
    proc.kill()


def _run_watched(argv, timeout, what, watch, env, kwargs):
    """Popen that is killed (whole tree) once `folder` grew by more than `max_new` bytes."""
    folder, max_new = watch
    base = dir_size(folder)
    proc = subprocess.Popen(argv, stdin=subprocess.DEVNULL, stdout=subprocess.PIPE,
                            stderr=subprocess.PIPE, env=env, **kwargs)
    deadline = time.monotonic() + timeout
    while True:
        try:
            out, err = proc.communicate(timeout=0.5)
            return proc.returncode, out, err
        except subprocess.TimeoutExpired:
            pass
        over = dir_size(folder) - base > max_new
        if over or time.monotonic() > deadline:
            _kill_tree(proc)
            proc.communicate()
            if over:
                raise CboxError("cap", f"{what} wrote more than {max_new / 1024**2:.0f} MB: stopped",
                                EXIT_CAP)
            raise subprocess.TimeoutExpired(argv, timeout)


def run(argv: list[str], timeout: float, what: str,
        watch: tuple[Path, int] | None = None) -> tuple[int, str, str]:
    """Run argv (never through a shell) and return (rc, stdout, stderr) as text. With
    watch=(folder, max_new), the run is stopped once folder grew by more than max_new bytes."""
    kwargs: dict = {}
    if IS_WINDOWS:
        kwargs["creationflags"] = getattr(subprocess, "CREATE_NO_WINDOW", 0)
    elif watch:
        kwargs["start_new_session"] = True
    env = child_env()
    argv = [str(a) for a in argv]
    try:
        if watch:
            rc, out, err = _run_watched(argv, timeout, what, watch, env, kwargs)
        else:
            proc = subprocess.run(argv, stdin=subprocess.DEVNULL,
                                  capture_output=True, timeout=timeout, env=env, **kwargs)
            rc, out, err = proc.returncode, proc.stdout, proc.stderr
    except subprocess.TimeoutExpired:
        raise CboxError("timeout", f"{what} took longer than {int(timeout)} s") from None
    except FileNotFoundError:
        raise CboxError("missing-tool", f"{what}: {argv[0]} not found", EXIT_TOOL) from None
    except OSError as exc:
        raise CboxError("failed", f"{what}: {exc}") from None
    return rc, out.decode("utf-8", "replace"), err.decode("utf-8", "replace")


def last_line(text: str) -> str:
    lines = [ln.strip() for ln in text.splitlines() if ln.strip()]
    errors = [ln for ln in lines if ln.startswith("ERROR")]
    return ((errors or lines or ["no output"])[-1])[:300]


# ---------------------------------------------------------------- yt-dlp argv (no bypass)

FORBIDDEN_FLAGS = (
    "--cookies", "--cookies-from-browser", "--proxy", "--geo-verification-proxy",
    "--geo-bypass", "--impersonate", "--username", "--password", "--twofactor",
    "--netrc", "--extractor-args", "--xff", "--add-header", "--add-headers", "--user-agent",
    "--referer", "--ap-mso", "--ap-username", "--ap-password", "--video-password",
    "--client-certificate", "--load-info-json", "--source-address", "--exec", "--config-location",
)
FORBIDDEN_SHORT = ("-u", "-p", "-n", "-2")
ALLOWED_NEGATIVE = ("--no-cookies", "--no-cookies-from-browser", "--proxy=")
# Every yt-dlp run: no proxy at all ("--proxy=" is an empty proxy: direct, not the OS/env one)
# and no geo bypass (no faked X-Forwarded-For).
NO_BYPASS = ("--proxy=", "--no-geo-bypass")
VIDEO_FORMAT = "bv[height<=720]/bv*[height<=720]/b[height<=720]/wv*/w"
VIDEO_SORT = "res:720,vcodec:h264"


def forbidden_flag(arg: str) -> str | None:
    if arg in ALLOWED_NEGATIVE:
        return None
    for flag in FORBIDDEN_FLAGS:  # prefix match also catches --geo-bypass-country, --netrc-cmd
        if arg == flag or arg.startswith(flag + "=") or arg.startswith(flag + "-"):
            return flag
    if arg in FORBIDDEN_SHORT or (len(arg) > 2 and arg[:2] in FORBIDDEN_SHORT and arg[2] != "-"):
        return arg[:2]
    return None


def guard_argv(argv: list[str]) -> list[str]:
    missing = [flag for flag in NO_BYPASS if flag not in argv]
    if missing:
        raise CboxError("forbidden", f"refusing to run yt-dlp without {' '.join(missing)}")
    for arg in argv:
        bad = forbidden_flag(str(arg))
        if bad:
            raise CboxError("forbidden", f"refusing to run yt-dlp with {bad}")
    return argv


def ytdlp_base() -> list[str]:
    base = ["--ignore-config", "--no-cookies", "--no-cookies-from-browser", *NO_BYPASS,
            "--no-playlist", "--no-progress"]
    ff = os.environ.get("CBOX_FFMPEG")
    if ff and Path(ff).is_file():
        base += ["--ffmpeg-location", str(Path(ff).parent)]
    return base


def ytdlp_meta_args(url: str) -> list[str]:
    return guard_argv(ytdlp_base() + ["-J", "--skip-download", "--", url])


def ytdlp_subs_args(url: str, key: str, auto: bool, out_tmpl: str) -> list[str]:
    return guard_argv(ytdlp_base() + [
        "--skip-download", "--write-auto-subs" if auto else "--write-subs",
        "--sub-langs", re.escape(key), "--sub-format", "vtt/srt/best", "-o", out_tmpl, "--", url])


def ytdlp_video_args(url: str, out_tmpl: str, max_bytes: int) -> list[str]:
    return guard_argv(ytdlp_base() + ["-f", VIDEO_FORMAT, "-S", VIDEO_SORT, "--max-filesize",
                                      str(max_bytes), "-o", out_tmpl, "--", url])


def ytdlp_audio_args(url: str, out_tmpl: str, max_bytes: int) -> list[str]:
    return guard_argv(ytdlp_base() + ["-f", "ba/b[height<=480]/b", "--max-filesize",
                                      str(max_bytes), "-o", out_tmpl, "--", url])


def ytdlp_section_args(url: str, start: float, end: float, out_tmpl: str) -> list[str]:
    return guard_argv(ytdlp_base() + ["-f", VIDEO_FORMAT, "-S", VIDEO_SORT, "--download-sections",
                                      f"*{start:.3f}-{end:.3f}", "--force-keyframes-at-cuts",
                                      "-o", out_tmpl, "--", url])


# Real yt-dlp error texts -> reason. Order matters (the bot message also says "Sign in").
BLOCK_PATTERNS = [
    (r"confirm you.re not a bot|not a robot|captcha", "the site wants a bot check (sign in to confirm you're not a bot)"),
    (r"confirm your age|age.restricted|inappropriate for some users", "the video is age-restricted (sign-in required)"),
    (r"members.only|join this channel|available to this channel's members", "the video is members-only"),
    (r"private video|video is private|this video has been made private", "the video is private"),
    (r"password.protected|protected by a password|video-password", "the video is password-protected"),
    (r"not available in your country|not made this video available in your country"
     r"|geo.?restrict|not available from your location|in your region", "the video is not available in this region"),
    (r"\bDRM\b|drm.protected", "the video is DRM-protected"),
    (r"requires? payment|purchase this video|rental", "the video needs a purchase"),
    (r"HTTP Error 429|Too Many Requests|rate.limit", "the site is rate-limiting us (HTTP 429)"),
    (r"sign in|log ?in required|login required|requires authentication|account cookies"
     r"|use --cookies|--cookies-from-browser", "the site wants a sign-in"),
]


def block_reason(stderr: str) -> str | None:
    for pattern, reason in BLOCK_PATTERNS:
        if re.search(pattern, stderr, re.IGNORECASE):
            return reason
    return None


def run_ytdlp(args: list[str], timeout: float, what: str, raise_blocked: bool = True,
              watch: tuple[Path, int] | None = None):
    rc, out, err = run(need_tool("yt-dlp") + guard_argv(args), timeout, f"yt-dlp {what}", watch)
    if rc != 0 and raise_blocked:
        reason = block_reason(err)
        if reason:
            raise blocked(reason)
    return rc, out, err


# ---------------------------------------------------------------- time helpers

def parse_time(text: str) -> float:
    s = str(text).strip().lower().removesuffix("s")
    m = re.fullmatch(r"(?:(\d+):)?(\d+):(\d{1,2}(?:\.\d+)?)", s)
    if m:
        hours, minutes, secs = int(m.group(1) or 0), int(m.group(2)), float(m.group(3))
        if secs >= 60 or (m.group(1) and minutes >= 60):
            raise CboxError("usage", f"bad time {text!r}", EXIT_USAGE)
        return hours * 3600 + minutes * 60 + secs
    if re.fullmatch(r"\d+(\.\d+)?", s):
        return float(s)
    raise CboxError("usage", f"bad time {text!r} (use seconds, mm:ss or hh:mm:ss)", EXIT_USAGE)


def fmt_ts(t: float) -> str:
    t = int(max(0.0, t))
    h, rest = divmod(t, 3600)
    m, s = divmod(rest, 60)
    return f"{h}:{m:02d}:{s:02d}" if h else f"{m:02d}:{s:02d}"


def label_ts(t: float) -> str:
    t = int(max(0.0, t))
    h, rest = divmod(t, 3600)
    m, s = divmod(rest, 60)
    return f"{h}:{m:02d}:{s:02d}" if h else f"{m}:{s:02d}"


# ---------------------------------------------------------------- subtitles / transcript

CUE_TIME = re.compile(r"(?:(\d+):)?(\d{1,2}):(\d{2})[.,](\d{1,3})")


def _cue_seconds(m: re.Match) -> float:
    return round(int(m.group(1) or 0) * 3600 + int(m.group(2)) * 60 + int(m.group(3))
                 + int(m.group(4).ljust(3, "0")) / 1000, 3)


def _clean_line(ln: str) -> str:
    ln = html.unescape(re.sub(r"<[^>]*>", "", ln))
    ln = re.sub(r"\{\\[^}]*\}", "", ln)  # ASS override tags in converted subs
    return re.sub(r"\s+", " ", ln).strip()


def parse_subs(text: str) -> list[tuple[float, float, list[str]]]:
    """VTT or SRT -> cues (start, end, clean lines). Line based: YouTube auto-subs put
    whitespace-only lines inside cues, so only a truly empty line ends a cue. Inline
    tags, entities, positioning, headers, NOTE/STYLE blocks and cue ids are dropped."""
    cues: list[tuple[float, float, list[str]]] = []
    cur: tuple[float, float, list[str]] | None = None

    def close(before_timing: bool = False):
        if before_timing and cur and cur[2] and re.fullmatch(r"\d+", cur[2][-1].strip()):
            cur[2].pop()  # SRT index of the next cue after a whitespace-only separator
        body = [c for c in (_clean_line(ln) for ln in (cur[2] if cur else [])) if c]
        if body:
            cues.append((cur[0], cur[1], body))

    for ln in text.lstrip("\ufeff").replace("\r\n", "\n").replace("\r", "\n").split("\n"):
        found = list(CUE_TIME.finditer(ln)) if "-->" in ln else []
        if len(found) >= 2:
            close(before_timing=True)
            cur = (_cue_seconds(found[0]), _cue_seconds(found[1]), [])
        elif cur is not None:
            if ln == "":
                close()
                cur = None
            else:
                cur[2].append(ln)
    close()
    return cues


def dedupe_cues(cues, window: float = 15.0) -> list[tuple[float, str]]:
    """YouTube auto-captions roll: every cue repeats the previous line, plus 10 ms
    filler cues. Keep each line once, at the time it first appeared."""
    out: list[list] = []
    recent: list[tuple[float, str]] = []
    for start, _end, lines in cues:
        for line in lines:
            if any(text == line and start - t <= window for t, text in recent[-4:]):
                continue
            if out and recent and line.startswith(recent[-1][1]) and start - recent[-1][0] <= window:
                out[-1][1] = line  # same line, grown word by word
                recent[-1] = (recent[-1][0], line)
                continue
            out.append([start, line])
            recent.append((start, line))
    return [(t, s) for t, s in out]


def chunk_segments(segs, min_len: float = 10, max_len: float = 30) -> list[tuple[float, str]]:
    chunks, buf, cur = [], [], 0.0
    for t, text in segs:
        if buf and (t - cur >= max_len or (t - cur >= min_len and re.search(r"[.!?…][\"')\]]*$", buf[-1]))):
            chunks.append((cur, " ".join(buf)))
            buf = []
        if not buf:
            cur = t
        buf.append(text)
    if buf:
        chunks.append((cur, " ".join(buf)))
    return chunks


def match_lang(pool: dict, want: str) -> str | None:
    if want in pool:
        return want
    if f"{want}-orig" in pool:
        return f"{want}-orig"
    for key in sorted(pool):
        if key.split("-")[0].lower() == want.lower():
            return key
    return None


def pick_subs(info: dict, lang: str) -> tuple[str, bool] | None:
    """Manual subtitles first, then auto captions; <lang> first, then en."""
    manual = {k: v for k, v in (info.get("subtitles") or {}).items() if v and k != "live_chat"}
    auto = {k: v for k, v in (info.get("automatic_captions") or {}).items() if v}
    for pool, is_auto in ((manual, False), (auto, True)):
        for want in dict.fromkeys([lang, "en"]):
            key = match_lang(pool, want)
            if key:
                return key, is_auto
    return None


# ---------------------------------------------------------------- files, lock, cache

def write_atomic(path: Path, data: str | bytes) -> None:
    tmp = path.with_name(f".{path.name}.{os.getpid()}.tmp")
    if isinstance(data, str):
        tmp.write_text(data, encoding="utf-8")
    else:
        tmp.write_bytes(data)
    os.replace(tmp, path)


def _pid_alive(pid: int) -> bool:
    if IS_WINDOWS:  # os.kill would terminate it; ask the kernel instead (pid reuse -> "alive")
        try:
            import ctypes
            k32 = ctypes.WinDLL("kernel32", use_last_error=True)
            k32.OpenProcess.restype = ctypes.c_void_p
            handle = k32.OpenProcess(0x1000, False, pid)  # PROCESS_QUERY_LIMITED_INFORMATION
            if not handle:
                return ctypes.get_last_error() != 87  # ERROR_INVALID_PARAMETER: no such pid
            try:
                code = ctypes.c_ulong()
                ok = k32.GetExitCodeProcess(ctypes.c_void_p(handle), ctypes.byref(code))
                return not ok or code.value == 259  # STILL_ACTIVE
            finally:
                k32.CloseHandle(ctypes.c_void_p(handle))
        except Exception:
            return True  # unknown: the heartbeat age still frees it within lock_stale
    try:
        os.kill(pid, 0)
    except ProcessLookupError:
        return False
    except OSError:
        return True
    return True


class Lock:
    """O_CREAT|O_EXCL lockfile "<pid> <time> <token>", the same on Windows and Linux.
    The holder refreshes its mtime every lock_beat seconds from a daemon thread, so a lock
    whose mtime is older than lock_stale (or whose POSIX/Windows owner is gone) belongs to
    a killed fetch. Takeover is serialized (see _take_over), so only one session wins it."""

    def __init__(self, path: Path, what: str):
        self.path, self.what = path, what
        self.token = f"{os.getpid()}-{time.time_ns()}-{id(self):x}"
        self.content = ""
        self._stop = threading.Event()
        self._beat: threading.Thread | None = None

    def _read(self, path: Path | None = None) -> str | None:
        try:
            return (path or self.path).read_text(encoding="utf-8")
        except OSError:
            return None

    def _stale(self) -> str | None:
        """The lock file's content if it is stale, else None."""
        try:
            age = time.time() - self.path.stat().st_mtime
        except OSError:
            return None
        text = self._read()
        if text is None:
            return None
        try:
            pid = int((text.split() or ["0"])[0])
        except ValueError:
            pid = 0
        if age > caps()["lock_stale"] or (pid > 0 and not _pid_alive(pid)):
            return text
        return None

    def _take_over(self, snapshot: str) -> None:
        """Delete the stale lock. A '.takeover' file made with O_EXCL serializes takers, and
        the lock is re-checked under it, so two sessions that both saw it stale can't both
        win: the second finds the first one's fresh lock and keeps waiting."""
        guard = self.path.with_name(self.path.name + ".takeover")
        try:
            os.close(os.open(guard, os.O_CREAT | os.O_EXCL | os.O_WRONLY))
        except OSError:
            try:
                if time.time() - guard.stat().st_mtime > 10:  # a taker died mid-takeover
                    guard.unlink(missing_ok=True)
            except OSError:
                pass
            time.sleep(0.05)
            return
        try:
            if self._stale() == snapshot:  # still that same stale file
                self.path.unlink(missing_ok=True)
        except OSError:
            pass  # Windows: open elsewhere right now; the loop retries
        finally:
            guard.unlink(missing_ok=True)

    def _heartbeat(self) -> None:
        beat = max(0.05, caps()["lock_beat"])
        while not self._stop.wait(beat):
            if self._read() != self.content:
                return  # not ours any more
            try:
                os.utime(self.path)
            except OSError:
                pass

    def __enter__(self):
        self.path.parent.mkdir(parents=True, exist_ok=True)
        deadline = time.time() + caps()["lock_wait"]
        self.content = f"{os.getpid()} {time.time():.0f} {self.token}\n"
        while True:
            try:
                fd = os.open(self.path, os.O_CREAT | os.O_EXCL | os.O_WRONLY)
            except FileExistsError:
                snapshot = self._stale()
                if snapshot is not None:
                    self._take_over(snapshot)
                    continue
                if time.time() > deadline:
                    raise CboxError("busy", f"another session is still fetching {self.what}; "
                                    "try again in a few minutes") from None
                time.sleep(0.5)
                continue
            try:
                os.write(fd, self.content.encode())
            finally:
                os.close(fd)
            self._beat = threading.Thread(target=self._heartbeat, name="cbox-lock", daemon=True)
            self._beat.start()
            return self

    def __exit__(self, *exc):
        self._stop.set()
        if self._beat:
            self._beat.join(timeout=5)
        for _ in range(20):  # Windows can't delete a file another process has open
            if self._read() != self.content:  # never delete a lock someone else took over
                return
            try:
                self.path.unlink(missing_ok=True)
                return
            except OSError:
                time.sleep(0.1)


def lock_path(cache: Path, vid: str) -> Path:
    return cache / ".locks" / f"{vid}.lock"


def is_locked(cache: Path, vid: str) -> bool:
    path = lock_path(cache, vid)
    return path.exists() and Lock(path, vid)._stale() is None


def busy(cache: Path, vid: str) -> bool:
    """The entry is being fetched, or a clip is being downloaded into it."""
    clip_locks = (p.name[:-5] for p in (cache / ".locks").glob(f"{vid}.clip_*.lock"))
    return is_locked(cache, vid) or any(is_locked(cache, name) for name in clip_locks)


def prune_clips(clips: Path, keep_stem: str, budget: int) -> None:
    """Delete the oldest finished clips until the folder is under budget (one in use on Windows
    can't be deleted and stays; partials belong to running downloads and are left alone)."""
    done = [p for p in clips.glob("clip_*") if p.is_file() and not p.name.startswith(keep_stem + ".")
            and not re.search(r"\.(part|ytdl|tmp|temp)$|\.part-Frag", p.name)]
    total = dir_size(clips)
    for p in sorted(done, key=lambda p: p.stat().st_mtime):
        if total <= budget:
            break
        try:
            size = p.stat().st_size
            p.unlink()
            total -= size
        except OSError:
            pass


def touch(entry: Path) -> None:
    (entry / ".atime").touch()


def last_access(entry: Path) -> float:
    for name in (".atime", "meta.json"):
        try:
            return (entry / name).stat().st_mtime
        except OSError:
            pass
    try:
        return entry.stat().st_mtime
    except OSError:
        return 0.0


def dir_size(path: Path) -> int:
    total = 0
    for root, _dirs, files in os.walk(path):
        for name in files:
            try:
                total += os.path.getsize(os.path.join(root, name))
            except OSError:
                pass
    return total


def gc(cache: Path, keep: tuple[str, ...] = ()) -> dict:
    """Drop entries unused for expire days, then least-recently-used ones until the
    cache is under its cap. Entries being fetched (locked) are never touched."""
    lim, now = caps(), time.time()
    removed, alive, total = [], [], 0
    for entry in sorted(p for p in cache.iterdir() if p.is_dir() and not p.name.startswith(".")):
        size = dir_size(entry)
        if entry.name in keep or busy(cache, entry.name):
            total += size
            continue
        age = now - last_access(entry)
        broken = not (entry / "meta.json").exists() and age > 86400
        if age > lim["expire"] or broken:
            shutil.rmtree(entry, ignore_errors=True)
            removed.append(entry.name)
        else:
            alive.append((last_access(entry), entry, size))
            total += size
    alive.sort(key=lambda item: item[0])
    while total > lim["cache"] and alive:
        _t, entry, size = alive.pop(0)
        shutil.rmtree(entry, ignore_errors=True)
        removed.append(entry.name)
        total -= size
    return {"removed": removed, "total_mb": round(total / 1024**2, 1),
            "cap_mb": round(lim["cache"] / 1024**2, 1)}


def load_entry(vid: str) -> tuple[Path, dict]:
    if not ID_RE.fullmatch(vid or ""):
        raise CboxError("usage", f"bad id {vid!r}", EXIT_USAGE)
    entry = cache_dir() / vid
    try:
        meta = json.loads((entry / "meta.json").read_text(encoding="utf-8"))
    except (OSError, ValueError):
        raise CboxError("not-found", f"no cached video {vid}; run fetch again "
                        "(entries expire after 7 days unused)") from None
    touch(entry)
    return entry, meta


# ---------------------------------------------------------------- ids and links

def make_id(site: str, vid: str) -> str:
    site = re.sub(r"[^a-z0-9]", "", site.lower())[:16] or "web"
    clean = re.sub(r"[^A-Za-z0-9_-]", "_", str(vid)).strip("_")
    cand = f"{site}-{clean}"
    if not clean or len(cand) > 64:
        cand = f"{site}-{hashlib.sha1(str(vid).encode()).hexdigest()[:12]}"
    return cand


def site_of(extractor_key: str) -> str:
    key = (extractor_key or "").lower()
    for prefix, site in (("youtube", "yt"), ("vimeo", "vimeo"), ("twitch", "twitch"),
                         ("tiktok", "tiktok"), ("generic", "web")):
        if key.startswith(prefix):
            return site
    return key or "web"


def link_template(site: str, vid: str, webpage_url: str) -> str:
    if site == "yt" and re.fullmatch(r"[A-Za-z0-9_-]{6,20}", vid or ""):
        return f"https://www.youtube.com/watch?v={vid}&t={{t}}s"
    if site == "vimeo" and str(vid).isdigit():
        return f"https://vimeo.com/{vid}#t={{t}}s"
    return webpage_url.split("#")[0] + "#t={t}"


# ---------------------------------------------------------------- ffmpeg / ffprobe

def probe(path: Path) -> dict:
    rc, out, err = run(need_tool("ffprobe") + ["-v", "error", "-print_format", "json",
                                               "-show_format", "-show_streams", str(path)],
                       120, "ffprobe")
    if rc != 0:
        raise CboxError("failed", f"ffprobe can't read {path.name}: {last_line(err)}")
    try:
        data = json.loads(out or "{}")
    except ValueError:
        raise CboxError("failed", f"ffprobe gave no usable data for {path.name}") from None
    streams = data.get("streams") or []
    try:
        duration = float((data.get("format") or {}).get("duration") or 0) or None
    except ValueError:
        duration = None
    return {"duration": duration,
            "title": ((data.get("format") or {}).get("tags") or {}).get("title"),
            "video": any(s.get("codec_type") == "video" and not (s.get("disposition") or {}).get("attached_pic")
                         for s in streams),
            "audio": any(s.get("codec_type") == "audio" for s in streams),
            "subs": [s for s in streams if s.get("codec_type") == "subtitle"
                     and s.get("codec_name") in ("subrip", "mov_text", "webvtt", "ass", "ssa", "text")]}


def ffmpeg_base() -> list[str]:
    return need_tool("ffmpeg") + ["-hide_banner", "-nostdin", "-y"]


def extract_keyframes(src: Path, outdir: Path, duration: float | None) -> list[tuple[float, str]]:
    """Scene changes plus one frame whenever 30 s (or more on long videos) passed
    without one; 640 px wide JPGs; thinned evenly to the keyframe cap."""
    cap = caps()["keyframes"]
    outdir.mkdir(parents=True, exist_ok=True)
    for old in outdir.glob("kf_*.jpg"):
        old.unlink()
    gap = max(30.0, (duration or 0) / cap)
    vf = (f"select='gt(scene,0.3)+isnan(prev_selected_t)+gte(t-prev_selected_t,{gap:g})',"
          "scale=640:-2,showinfo")
    fast = ["-skip_frame", "nokey"] if (duration or 0) > 1200 else []
    argv = ffmpeg_base() + fast + ["-i", str(src), "-an", "-sn", "-vf", vf, "-fps_mode", "vfr",
                                   "-frames:v", str(cap * 5), "-q:v", "4", str(outdir / "kf_%04d.jpg")]
    rc, _out, err = run(argv, max(300.0, (duration or 0) * 1.5), "ffmpeg keyframes")
    files = sorted(outdir.glob("kf_*.jpg"))
    if rc != 0 and not files:
        raise CboxError("failed", f"ffmpeg could not read frames: {last_line(err)}")
    times = [float(x) for x in re.findall(r"pts_time:\s*(-?[0-9.]+)", err)]
    frames = list(zip(times, (f.name for f in files)))
    if len(frames) > cap:
        keep = {round(i * (len(frames) - 1) / (cap - 1)) for i in range(cap)} if cap > 1 else {0}
        for i, (_t, name) in enumerate(frames):
            if i not in keep:
                (outdir / name).unlink(missing_ok=True)
        frames = [fr for i, fr in enumerate(frames) if i in keep]
    for f in files[len(times):]:  # frames without a timestamp (truncated log)
        f.unlink(missing_ok=True)
    return [(max(0.0, t), name) for t, name in frames]


def grab_frame(src: Path, t: float, out: Path) -> Path:
    if out.exists() and out.stat().st_size > 0:
        return out
    out.parent.mkdir(parents=True, exist_ok=True)
    tmp = out.with_name(f".{out.stem}.{os.getpid()}.tmp.jpg")
    err = ""
    for seek in (t, max(0.0, t - 1.0)):  # seeking to the very end gives no frame: step back
        argv = ffmpeg_base() + ["-loglevel", "error", "-ss", f"{seek:.3f}", "-i", str(src),
                                "-frames:v", "1", "-an", "-sn", "-vf", "scale=640:-2",
                                "-q:v", "3", "-update", "1", str(tmp)]
        rc, _o, err = run(argv, 120, "ffmpeg frame")
        if rc == 0 and tmp.exists() and tmp.stat().st_size > 0:
            os.replace(tmp, out)
            return out
    tmp.unlink(missing_ok=True)
    raise CboxError("failed", f"ffmpeg could not grab a frame at {fmt_ts(t)}: {last_line(err)}")


def _drawtext(label: str) -> str:
    font = ""
    if IS_WINDOWS:
        arial = Path(os.environ.get("WINDIR", r"C:\Windows")) / "Fonts" / "arial.ttf"
        if arial.is_file():
            font = "fontfile='" + arial.as_posix().replace(":", r"\:") + "':"
    return (f"drawtext={font}text='{label.replace(':', chr(92) + ':')}':x=6:y=6:fontsize=22:"
            "fontcolor=white:box=1:boxcolor=black@0.6:boxborderw=4")


def contact_sheet(frames: list[Path], times: list[float], out: Path) -> tuple[Path, str | None]:
    cols = min(4, len(frames))
    rows = -(-len(frames) // cols)
    tmp = out.with_name(f".{out.stem}.{os.getpid()}.tmp.jpg")
    inputs = [x for f in frames for x in ("-i", str(f))]
    err = ""
    for labels in (True, False):
        parts = []
        for i, t in enumerate(times):
            parts.append(f"[{i}:v]scale=320:-2" + (f",{_drawtext(label_ts(t))}" if labels else "") + f"[v{i}]")
        graph = ";".join(parts) + ";" + "".join(f"[v{i}]" for i in range(len(frames))) + \
            f"concat=n={len(frames)}:v=1:a=0,tile={cols}x{rows}:padding=4:color=black"
        argv = ffmpeg_base() + ["-loglevel", "error"] + inputs + [
            "-filter_complex", graph, "-frames:v", "1", "-q:v", "3", "-update", "1", str(tmp)]
        rc, _o, err = run(argv, 120, "ffmpeg contact sheet")
        if rc == 0 and tmp.exists() and tmp.stat().st_size > 0:
            os.replace(tmp, out)
            return out, None if labels else "contact sheet has no time labels (ffmpeg lacks drawtext)"
    tmp.unlink(missing_ok=True)
    raise CboxError("failed", f"ffmpeg could not build the contact sheet: {last_line(err)}")


# ---------------------------------------------------------------- whisper

def whisper_model() -> Path | None:
    env = os.environ.get("CBOX_WHISPER_MODEL")
    if env:
        return Path(env).expanduser() if Path(env).expanduser().is_file() else None
    base = Path.home() / ".cache" / "whisper"
    for name in ("ggml-large-v3-turbo-q5_0.bin", "ggml-small.en.bin", "ggml-base.bin"):
        if (base / name).is_file():
            return base / name
    return None


def whisper_ready(duration: float | None, warnings: list[str]) -> tuple[list[str], Path] | None:
    tool, model = find_tool("whisper-cli"), whisper_model()
    if not tool:
        warnings.append("no subtitles and whisper-cli is not installed: no transcript (frames still work)")
    elif not model:
        warnings.append("no subtitles and no whisper model found (set CBOX_WHISPER_MODEL): no transcript")
    elif duration and duration > caps()["whisper_max"]:
        warnings.append(f"no subtitles and the video is over {int(caps()['whisper_max'] // 60)} min: "
                        "no transcript (frames still work)")
    else:
        return tool, model
    return None


def run_whisper(ready, src: Path, entry: Path, duration: float | None, lang: str | None,
                warnings: list[str]) -> list[tuple[float, str]] | None:
    tool, model = ready
    wav = entry / "audio.16k.wav"
    try:
        rc, _o, err = run(ffmpeg_base() + ["-loglevel", "error", "-i", str(src), "-vn", "-ac", "1",
                                           "-ar", "16000", "-c:a", "pcm_s16le", str(wav)],
                          max(300.0, (duration or 0) / 2), "ffmpeg audio")
        if rc != 0 or not wav.exists():
            warnings.append(f"could not extract audio for whisper: {last_line(err)}")
            return None
        language = "en" if ".en." in model.name else (lang or "auto")
        out = entry / "whisper"
        rc, _o, err = run(tool + ["-m", str(model), "-f", str(wav), "-l", language, "-ovtt",
                                  "-of", str(out), "-np"],
                          max(900.0, (duration or 0) * 3), "whisper-cli")
        vtt = out.with_suffix(".vtt")
        if rc != 0 or not vtt.exists():
            warnings.append(f"whisper-cli failed: {last_line(err)}")
            return None
        segs = dedupe_cues(parse_subs(vtt.read_text(encoding="utf-8", errors="replace")))
        return segs or None
    finally:
        wav.unlink(missing_ok=True)


# ---------------------------------------------------------------- fetch

def find_download(entry: Path, stem: str) -> Path | None:
    for p in sorted(entry.glob(stem + ".*")):
        if (p.is_file() and p.stat().st_size > 0 and not p.name.startswith(".")
                and not re.search(r"\.(part|ytdl|tmp|temp)$|\.part-Frag|\.json$", p.name)):
            return p
    return None


def clean_partials(entry: Path) -> None:
    for p in entry.glob("*"):
        if re.search(r"\.(part|ytdl|temp)$|\.part-Frag", p.name):
            p.unlink(missing_ok=True)


def fetch_subtitles(url: str, info: dict, lang: str, entry: Path, warnings: list[str]):
    choice = pick_subs(info, lang)
    if not choice:
        return None, None
    key, auto = choice
    rc, _o, err = run_ytdlp(ytdlp_subs_args(url, key, auto, str(entry / "subs.%(ext)s")), 300,
                            "subtitles", raise_blocked=False)
    reason = block_reason(err) if rc != 0 else None
    if reason and "429" not in reason:
        raise blocked(reason)
    path = find_download(entry, "subs")
    if not path:
        warnings.append(f"subtitles ({key}) could not be downloaded: {last_line(err)}")
        return None, None
    segs = dedupe_cues(parse_subs(path.read_text(encoding="utf-8", errors="replace")))
    return (segs or None), f"{key}{' auto' if auto else ''}"


def download(url: str, args: list[str], entry: Path, stem: str, what: str, warnings: list[str],
             max_file: int | None = None):
    max_file = max_file or caps()["max_file"]
    try:
        # In-flight cap: --max-filesize can't stop a stream of unknown size or an ffmpeg section.
        rc, out, err = run_ytdlp(args, caps()["dl_timeout"], what, watch=(entry, max_file + 16 * 1024**2))
    except CboxError:
        clean_partials(entry)
        raise
    err = out + "\n" + err  # "File is larger than max-filesize" goes to stdout
    path = find_download(entry, stem)
    clean_partials(entry)
    if path and path.stat().st_size > max_file:
        path.unlink(missing_ok=True)
        path = None
        err = "File is larger than max-filesize"
    if not path:
        if "larger than max-filesize" in err:
            warnings.append(f"{what} is over the {max_file / 1024**3:.2g} GB cap: not downloaded; "
                            "frame/span fetch short clips instead")
        else:
            warnings.append(f"{what} download failed: {last_line(err)}")
    return path


def frames_index(entry: Path, frames) -> list[tuple[float, str]]:
    return [(t, str(entry / "frames" / name)) for t, name in frames]


def write_index(entry: Path, meta: dict, segs) -> None:
    lines = [f"# {meta['title']}", "", f"- id: {meta['id']}", f"- source: {meta['url']}"]
    if meta.get("uploader"):
        lines.append(f"- uploader: {meta['uploader']}")
    if meta.get("duration"):
        lines.append(f"- duration: {label_ts(meta['duration'])} ({int(meta['duration'])} s)")
    lines.append(f"- link_template: {meta['link_template']}")
    detail = f" ({meta['transcript_detail']})" if meta.get("transcript_detail") else ""
    lines.append(f"- transcript: {meta['transcript_source']}{detail}")
    lines.append(f"- fetched: {meta['fetched']}")
    lines += [f"- warning: {w}" for w in meta["warnings"]]
    lines += ["", "## Transcript", ""]
    lines += [f"[{fmt_ts(t)}] {text}" for t, text in chunk_segments(segs or [])] or ["(no transcript)"]
    lines += ["", "## Keyframes", ""]
    lines += [f"[{fmt_ts(t)}] {p}" for t, p in frames_index(entry, meta["frames"])] or ["(no keyframes)"]
    lines += ["", f"Seek: frame {meta['id']} <t> | span {meta['id']} <t1> <t2> | "
              f"transcript {meta['id']} <t1> <t2>", ""]
    write_atomic(entry / "index.md", "\n".join(lines))


def result_of(entry: Path, meta: dict) -> dict:
    return {"id": meta["id"], "title": meta["title"], "duration": meta.get("duration"),
            "uploader": meta.get("uploader"), "url": meta["url"],
            "link_template": meta["link_template"], "transcript_source": meta["transcript_source"],
            "dir": str(entry), "index": str(entry / "index.md"), "frames": len(meta["frames"]),
            "warnings": meta["warnings"]}


def finish(entry: Path, meta: dict, segs) -> dict:
    meta["fetched"] = datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%MZ")
    if meta.get("duration"):
        meta["duration"] = round(float(meta["duration"]), 1)
    write_atomic(entry / "transcript.json", json.dumps(segs or [], ensure_ascii=False))
    write_index(entry, meta, segs)
    write_atomic(entry / "meta.json", json.dumps(meta, ensure_ascii=False, indent=1))
    touch(entry)
    return result_of(entry, meta)


def cached(entry: Path, url: str) -> dict | None:
    """The finished entry for `url`, or None. An entry saved for another URL under the
    same id is wrong, not reusable: it is cleared so the fetch starts clean."""
    try:
        meta = json.loads((entry / "meta.json").read_text(encoding="utf-8"))
    except (OSError, ValueError):
        return None
    if meta.get("url") != url:
        shutil.rmtree(entry, ignore_errors=True)
        return None
    if not (entry / "index.md").exists():
        return None
    touch(entry)
    return result_of(entry, meta)


def local_subtitles(src: Path, info: dict, lang: str, entry: Path):
    for suffix in dict.fromkeys([f".{lang}.vtt", f".{lang}.srt", ".en.vtt", ".en.srt", ".vtt", ".srt"]):
        side = src.with_name(src.stem + suffix)
        if side.is_file():
            segs = dedupe_cues(parse_subs(side.read_text(encoding="utf-8", errors="replace")))
            if segs:
                return segs, side.name
    if info["subs"]:
        stream = info["subs"][0]
        out = entry / "subs.embedded.vtt"
        rc, _o, _e = run(ffmpeg_base() + ["-loglevel", "error", "-i", str(src), "-map",
                                          f"0:{stream.get('index', 0)}", "-f", "webvtt", str(out)],
                         300, "ffmpeg subtitles")
        if rc == 0 and out.exists():
            segs = dedupe_cues(parse_subs(out.read_text(encoding="utf-8", errors="replace")))
            if segs:
                return segs, "embedded"
    return None, None


def fetch_local(src: Path, lang: str, lang_given: bool) -> dict:
    need_tool("ffmpeg")
    need_tool("ffprobe")
    src = src.resolve()
    st = src.stat()
    vid = make_id("file", hashlib.sha1(f"{src}|{st.st_size}|{st.st_mtime_ns}".encode()).hexdigest()[:12])
    cache = cache_dir()
    gc(cache, keep=(vid,))
    entry = cache / vid
    with Lock(lock_path(cache, vid), vid):
        hit = cached(entry, str(src))
        if hit:
            return hit
        entry.mkdir(parents=True, exist_ok=True)
        info, warnings = probe(src), []
        if not info["video"] and not info["audio"]:
            raise CboxError("failed", f"{src.name} has no video or audio stream")
        meta = {"id": vid, "title": info["title"] or src.stem, "duration": info["duration"],
                "uploader": None, "url": str(src), "link_template": None, "source": "local",
                "local_path": str(src), "video": None, "warnings": warnings, "frames": [],
                "transcript_source": "none", "transcript_detail": None}
        if info["video"]:
            meta["frames"] = extract_keyframes(src, entry / "frames", info["duration"])
        else:
            warnings.append("audio only: no frames")
        segs, detail = local_subtitles(src, info, lang, entry)
        if segs:
            meta["transcript_source"], meta["transcript_detail"] = "subtitles", detail
        elif info["audio"]:
            ready = whisper_ready(info["duration"], warnings)
            if ready:
                segs = run_whisper(ready, src, entry, info["duration"], lang if lang_given else None, warnings)
                if segs:
                    meta["transcript_source"], meta["transcript_detail"] = "whisper", ready[1].name
        else:
            warnings.append("no subtitles and no audio: no transcript")
        return finish(entry, meta, segs)


def fetch_remote(url: str, lang: str, lang_given: bool) -> dict:
    need_tool("yt-dlp")
    need_tool("ffmpeg")
    need_tool("ffprobe")
    rc, out, err = run_ytdlp(ytdlp_meta_args(url), 180, "metadata")
    if rc != 0:
        if re.search(r"Unsupported URL", err):
            raise CboxError("unsupported", f"no video found at that link: {last_line(err)}")
        raise CboxError("failed", f"yt-dlp could not read the link: {last_line(err)}")
    try:
        info = json.loads(out)
    except ValueError:
        raise CboxError("failed", "yt-dlp returned no usable metadata") from None
    if info.get("_type") in ("playlist", "multi_video"):
        raise CboxError("unsupported", "that link is a playlist; send one video link")
    if info.get("is_live") or info.get("live_status") in ("is_live", "is_upcoming", "post_live"):
        raise CboxError("unsupported", "live streams and premieres can't be fetched; try after it ends")
    site = site_of(info.get("extractor_key") or info.get("extractor") or "")
    raw_id = str(info.get("id") or "")
    page = info.get("webpage_url") or url
    if site == "web":  # the generic extractor's id is the file stem: video.mp4 -> "video"
        vid = make_id(site, hashlib.sha1(page.encode("utf-8")).hexdigest()[:12])
    else:
        vid = make_id(site, raw_id or url)
    cache = cache_dir()
    gc(cache, keep=(vid,))
    entry = cache / vid
    with Lock(lock_path(cache, vid), vid):
        hit = cached(entry, page)
        if hit:
            return hit
        entry.mkdir(parents=True, exist_ok=True)
        warnings: list[str] = []
        duration = float(info["duration"]) if info.get("duration") else None
        meta = {"id": vid, "title": info.get("title") or raw_id or page,
                "duration": duration, "uploader": info.get("uploader") or info.get("channel"),
                "url": page, "link_template": link_template(site, raw_id, page), "source": "remote",
                "webpage_url": page, "video": None, "warnings": warnings, "frames": [],
                "transcript_source": "none", "transcript_detail": None}
        segs, detail = fetch_subtitles(page, info, lang, entry, warnings)
        if segs:
            meta["transcript_source"], meta["transcript_detail"] = "subtitles", detail
        lim = caps()
        video = None
        if duration and duration > lim["max_duration"]:
            warnings.append(f"video is longer than {lim['max_duration'] / 3600:g} h: transcript only; "
                            "frame/span fetch short clips")
        else:
            video = download(page, ytdlp_video_args(page, str(entry / "video.%(ext)s"), lim["max_file"]),
                             entry, "video", "video", warnings)
        vinfo = probe(video) if video else None
        if vinfo:
            meta["video"] = video.name
            meta["duration"] = duration = duration or vinfo["duration"]
            meta["frames"] = extract_keyframes(video, entry / "frames", duration)
        if not segs:
            ready = whisper_ready(duration, warnings)
            if ready:
                audio = video if vinfo and vinfo["audio"] else download(
                    page, ytdlp_audio_args(page, str(entry / "audio.%(ext)s"), lim["max_file"]),
                    entry, "audio", "audio", warnings)
                if audio:
                    segs = run_whisper(ready, audio, entry, duration, lang if lang_given else None, warnings)
                    if audio != video:
                        audio.unlink(missing_ok=True)
                    if segs:
                        meta["transcript_source"], meta["transcript_detail"] = "whisper", ready[1].name
        return finish(entry, meta, segs)


def cmd_fetch(args) -> int:
    lang = args.lang or "en"
    if not LANG_RE.fullmatch(lang):
        raise CboxError("usage", f"bad language code {lang!r}", EXIT_USAGE)
    target = args.target.strip()
    scheme = urlparse(target).scheme.lower()
    if scheme in ("http", "https"):
        result = fetch_remote(target, lang, bool(args.lang))
    else:
        path = Path(target[7:] if target.startswith("file://") else target).expanduser()
        if scheme and len(scheme) > 1 and scheme != "file":  # "c:" is a Windows drive, not a scheme
            raise CboxError("usage", "only http(s) links or an existing local file", EXIT_USAGE)
        if not path.is_file():
            raise CboxError("usage", f"not an http(s) link or an existing file: {target}", EXIT_USAGE)
        result = fetch_local(path, lang, bool(args.lang))
    print(json.dumps(result, ensure_ascii=False, indent=2))
    return EXIT_OK


# ---------------------------------------------------------------- seek commands

def check_t(meta: dict, t: float) -> float:
    dur = meta.get("duration")
    if dur and t > dur + 0.5:
        raise CboxError("usage", f"{label_ts(t)} is past the end ({label_ts(dur)})", EXIT_USAGE)
    return min(t, dur - 0.05) if dur else t


def source_for(entry: Path, meta: dict, start: float, end: float) -> tuple[Path, float]:
    """(file, offset): the cached video, the local original, or a short clip of
    [start, end] downloaded with --download-sections (videos over the caps)."""
    if meta.get("video") and (entry / meta["video"]).is_file():
        return entry / meta["video"], 0.0
    if meta.get("local_path"):
        path = Path(meta["local_path"])
        if not path.is_file():
            raise CboxError("not-found", f"the original file {path} is gone")
        return path, 0.0
    if not meta.get("webpage_url"):
        raise CboxError("not-found", "no video for this id; fetch it again")
    a, b = max(0.0, start - 1.0), end + 1.0
    if meta.get("duration"):
        b = min(b, meta["duration"])
    clips = entry / "clips"
    clips.mkdir(exist_ok=True)
    stem = f"clip_{int(a * 1000)}_{int(b * 1000)}"
    with Lock(lock_path(cache_dir(), f"{meta['id']}.{stem}"), meta["id"]):
        path = find_download(clips, stem)
        if not path:
            clip_max = caps()["clip_max"]
            prune_clips(clips, stem, 3 * clip_max)
            gc(cache_dir(), keep=(meta["id"],))
            warnings: list[str] = []
            path = download(meta["webpage_url"], ytdlp_section_args(meta["webpage_url"], a, b,
                            str(clips / f"{stem}.%(ext)s")), clips, stem, "clip", warnings, clip_max)
            if not path:
                raise CboxError("failed", warnings[0] if warnings else "clip download failed")
    return path, a


def cmd_frame(args) -> int:
    entry, meta = load_entry(args.id)
    t = check_t(meta, parse_time(args.t))
    src, offset = source_for(entry, meta, t, t + 2)
    out = grab_frame(src, t - offset, entry / "frames" / f"t_{int(round(t * 1000)):09d}.jpg")
    gc(cache_dir(), keep=(args.id,))
    print(out)
    return EXIT_OK


def cmd_span(args) -> int:
    entry, meta = load_entry(args.id)
    t1, t2 = parse_time(args.t1), parse_time(args.t2)
    if t2 <= t1:
        raise CboxError("usage", "t2 must be after t1", EXIT_USAGE)
    span_max = caps()["span_max"]
    if t2 - t1 > span_max:
        raise CboxError("cap", f"span is {int(t2 - t1)} s; the limit is {int(span_max)} s", EXIT_CAP)
    t1, t2 = check_t(meta, t1), check_t(meta, t2)
    length = t2 - t1
    if args.fps is not None:
        if args.fps <= 0:
            raise CboxError("usage", "--fps must be positive", EXIT_USAGE)
        want = int(length * args.fps) + 1
        if want > MAX_SPAN_FRAMES:
            print(f"warning: {want} frames asked, capped at {MAX_SPAN_FRAMES}", file=sys.stderr)
        n = max(1, min(MAX_SPAN_FRAMES, want))
    else:
        n = max(2, min(MAX_SPAN_FRAMES, int(length) + 1))
    times = [t1 + i * length / (n - 1) for i in range(n)] if n > 1 else [t1]
    src, offset = source_for(entry, meta, t1, t2)
    frames = [grab_frame(src, t - offset, entry / "frames" / f"t_{int(round(t * 1000)):09d}.jpg")
              for t in times]
    sheet, note = contact_sheet(frames, times, entry / "frames" /
                                f"sheet_{int(t1 * 1000)}_{int(t2 * 1000)}_{n}.jpg")
    gc(cache_dir(), keep=(args.id,))
    if note:
        print(f"warning: {note}", file=sys.stderr)
    print(sheet)
    for f in frames:
        print(f)
    return EXIT_OK


def cmd_transcript(args) -> int:
    entry, meta = load_entry(args.id)
    if (args.t1 is None) != (args.t2 is None):
        raise CboxError("usage", "give both t1 and t2, or neither", EXIT_USAGE)
    try:
        segs = json.loads((entry / "transcript.json").read_text(encoding="utf-8"))
    except (OSError, ValueError):
        segs = []
    if not segs:
        raise CboxError("no-transcript", "this video has no transcript (no subtitles, no whisper); "
                        "use frame/span to look at it")
    if args.t1 is None:
        lines = chunk_segments(segs)
    else:
        t1, t2 = parse_time(args.t1), parse_time(args.t2)
        if t2 < t1:
            raise CboxError("usage", "t2 must be after t1", EXIT_USAGE)
        lines = [(t, s) for t, s in segs if t1 - 0.01 <= t <= t2]
    for t, text in lines:
        print(f"[{fmt_ts(t)}] {text}")
    return EXIT_OK


def cmd_list(_args) -> int:
    cache, rows = cache_dir(), []
    for entry in cache.iterdir():
        meta_file = entry / "meta.json"
        if entry.is_dir() and meta_file.exists():
            try:
                meta = json.loads(meta_file.read_text(encoding="utf-8"))
            except ValueError:
                continue
            rows.append({"id": meta["id"], "title": meta.get("title"), "duration": meta.get("duration"),
                         "url": meta.get("url"), "transcript_source": meta.get("transcript_source"),
                         "frames": len(meta.get("frames") or []),
                         "size_mb": round(dir_size(entry) / 1024**2, 1),
                         "last_access": datetime.fromtimestamp(last_access(entry), timezone.utc)
                         .strftime("%Y-%m-%dT%H:%MZ"), "index": str(entry / "index.md")})
    rows.sort(key=lambda r: r["last_access"], reverse=True)
    print(json.dumps(rows, ensure_ascii=False, indent=2))
    return EXIT_OK


def cmd_gc(_args) -> int:
    print(json.dumps(gc(cache_dir()), ensure_ascii=False))
    return EXIT_OK


# ---------------------------------------------------------------- CLI

class Parser(argparse.ArgumentParser):
    def error(self, message):  # one-line usage error, exit 2, never argparse's own exit
        raise CboxError("usage", f"{message} (see: cbox_video.py -h)", EXIT_USAGE)


def build_parser() -> Parser:
    parser = Parser(prog="cbox_video.py", allow_abbrev=False,
                    description="Watch a video for a Claude session: transcript, keyframes, seeking.")
    sub = parser.add_subparsers(dest="cmd", required=True)
    p = sub.add_parser("fetch", allow_abbrev=False, help="fetch a video link or local file")
    p.add_argument("target", help="http(s) link or local file")
    p.add_argument("--lang", help="subtitle language (default en)")
    p.set_defaults(func=cmd_fetch)
    p = sub.add_parser("frame", allow_abbrev=False, help="one JPG at t")
    p.add_argument("id")
    p.add_argument("t")
    p.set_defaults(func=cmd_frame)
    p = sub.add_parser("span", allow_abbrev=False, help="contact sheet + frames for t1..t2 (<=120 s)")
    p.add_argument("id")
    p.add_argument("t1")
    p.add_argument("t2")
    p.add_argument("--fps", type=float)
    p.set_defaults(func=cmd_span)
    p = sub.add_parser("transcript", allow_abbrev=False, help="transcript lines (optionally t1..t2)")
    p.add_argument("id")
    p.add_argument("t1", nargs="?")
    p.add_argument("t2", nargs="?")
    p.set_defaults(func=cmd_transcript)
    sub.add_parser("list", allow_abbrev=False, help="cached videos").set_defaults(func=cmd_list)
    sub.add_parser("gc", allow_abbrev=False, help="drop expired / over-cap entries").set_defaults(func=cmd_gc)
    return parser


def main(argv: list[str] | None = None) -> int:
    for stream in (sys.stdout, sys.stderr):
        if hasattr(stream, "reconfigure"):
            stream.reconfigure(encoding="utf-8", errors="replace")
    try:
        args = build_parser().parse_args(argv)
        return args.func(args)
    except CboxError as exc:
        print(f"error: {exc.code}: {exc.message}", file=sys.stderr)
        return exc.exit_code
    except KeyboardInterrupt:
        print("error: interrupted: stopped", file=sys.stderr)
        return EXIT_OTHER
    except Exception as exc:  # noqa: BLE001 - one-line error, never a traceback to the model
        print(f"error: internal: {type(exc).__name__}: {exc}", file=sys.stderr)
        return EXIT_OTHER


if __name__ == "__main__":
    sys.exit(main())
