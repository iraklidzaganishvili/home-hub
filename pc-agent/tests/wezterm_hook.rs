//! The WezTerm hook (`src/cbox/wezterm-hook.lua`) run by `tests/wezterm_hook_harness.lua` in a Lua
//! 5.3+ interpreter against a fake `wezterm` that copies WezTerm's GUI <-> mux sync. 1.8.0 froze the user's
//! WezTerm GUI on Show on PC: the hook set a tab title, the GUI's post-spawn resync brought back the
//! mux's empty one, and the two bounced between GUI and mux without end. Also: it never starts a
//! WezTerm server (detached or missing `unix` domain) and keeps one timer. Skipped when no `lua5.4`,
//! `lua5.3` or `lua` is on PATH (pc has none; the reference app runs it).

use std::process::Command;

#[test]
fn the_hook_opens_tabs_without_title_traffic_focus_server_starts_or_timer_growth() {
    let root = env!("CARGO_MANIFEST_DIR");
    let harness = format!("{root}/tests/wezterm_hook_harness.lua");
    let hook = format!("{root}/src/cbox/wezterm-hook.lua");
    let tmp = tempfile::tempdir().unwrap();
    for lua in ["lua5.4", "lua5.3", "lua"] {
        let out = match Command::new(lua).arg(&harness).arg(&hook).arg(tmp.path()).output() {
            Ok(out) => out,
            Err(_) => continue,
        };
        let text = format!("{}{}", String::from_utf8_lossy(&out.stdout), String::from_utf8_lossy(&out.stderr));
        if text.starts_with("skip ") {
            continue; // older than 5.3
        }
        let summary = text.lines().rev().find(|l| l.ends_with(" failed")).unwrap_or("no summary");
        let passed: usize = summary.split(' ').next().and_then(|n| n.parse().ok()).unwrap_or(0);
        assert!(out.status.success() && summary.ends_with(" 0 failed") && passed >= 18, "{lua}: {text}");
        println!("{lua}: {summary}");
        return;
    }
    eprintln!("skipped: no Lua 5.3+ interpreter on PATH");
}
