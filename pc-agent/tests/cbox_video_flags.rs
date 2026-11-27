//! The vendored video helper (`src/cbox/cbox_video.py`), run with python3: every yt-dlp argv goes
//! direct (`--proxy=`) without geo bypass, children get no *_proxy variables, and a download that
//! writes past its in-flight cap is stopped.

use std::process::Command;

const SCRIPT: &str = r#"
import importlib.util, sys, tempfile, time
from pathlib import Path
spec = importlib.util.spec_from_file_location("cbox_video", sys.argv[1])
m = importlib.util.module_from_spec(spec)
spec.loader.exec_module(m)
u = "https://www.youtube.com/watch?v=x"
argvs = [m.ytdlp_meta_args(u), m.ytdlp_subs_args(u, "en", True, "o"), m.ytdlp_video_args(u, "o", 1),
         m.ytdlp_audio_args(u, "o", 1), m.ytdlp_section_args(u, 1, 2, "o")]
for a in argvs:
    assert "--proxy=" in a and "--no-geo-bypass" in a, a
    assert a.index("--proxy=") < a.index("--") and a.index("--no-geo-bypass") < a.index("--"), a
for bad in (["--proxy", "http://x"], ["--proxy=http://x"], ["--geo-bypass"], ["--geo-bypass-country", "US"]):
    try:
        m.guard_argv(m.ytdlp_base() + bad)
        raise SystemExit(f"allowed {bad}")
    except m.CboxError:
        pass
try:
    m.guard_argv(["--no-cookies", "--", u])
    raise SystemExit("allowed an argv without the no-bypass flags")
except m.CboxError:
    pass
env = m.child_env()
assert not [k for k in env if k.lower().endswith("_proxy")], sorted(env)
assert env["PYTHONUTF8"] == "1"
with tempfile.TemporaryDirectory() as d:
    writer = ("import time\nwith open(r'%s/x.part', 'wb') as f:\n for _ in range(200):\n"
              "  f.write(b'0' * 1048576); f.flush(); time.sleep(0.05)" % d)
    t0 = time.monotonic()
    try:
        m.run([sys.executable, "-c", writer], 60, "writer", watch=(Path(d), 2 * 1048576))
        raise SystemExit("not stopped")
    except m.CboxError as e:
        assert e.code == "cap", e.message
    assert time.monotonic() - t0 < 10
    size = (Path(d) / "x.part").stat().st_size
    time.sleep(0.3)
    assert (Path(d) / "x.part").stat().st_size == size, "the writer still runs"
print("ok", len(argvs))
"#;

#[test]
fn every_ytdlp_argv_goes_direct_without_geo_bypass_and_writes_are_capped() {
    let helper = concat!(env!("CARGO_MANIFEST_DIR"), "/src/cbox/cbox_video.py");
    let py = if cfg!(windows) { "python" } else { "python3" };
    let out = match Command::new(py)
        .args(["-I", "-B", "-c", SCRIPT, helper])
        .env("HTTPS_PROXY", "http://127.0.0.1:9")
        .env("all_proxy", "socks5://127.0.0.1:9")
        .env("No_Proxy", "x")
        .output()
    {
        Ok(out) => out,
        Err(e) => {
            eprintln!("skipped: no {py}: {e}");
            return;
        }
    };
    assert!(out.status.success(), "{}{}", String::from_utf8_lossy(&out.stdout), String::from_utf8_lossy(&out.stderr));
    assert_eq!(String::from_utf8_lossy(&out.stdout).trim(), "ok 5");
}
