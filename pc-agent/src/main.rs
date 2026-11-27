#![cfg_attr(all(windows, not(test)), windows_subsystem = "windows")]
#![cfg_attr(all(not(windows), test), allow(dead_code))]

// `/api/health` machine/features (both agents).
#[cfg_attr(not(windows), allow(dead_code))]
mod agentinfo;
#[cfg(windows)]
mod desktop;
#[cfg(windows)]
mod display;
#[cfg_attr(not(windows), allow(dead_code))]
mod browse;
#[cfg_attr(not(windows), allow(dead_code))]
mod cbox;
mod files;
// The laptop agent: pc-agent on Linux in cbox-only mode (`serve --cbox-only`).
#[cfg(not(windows))]
mod laptop;
// Pure trackpad math used by desktop.rs; unit-tested on every platform.
#[cfg_attr(not(windows), allow(dead_code))]
mod pointer;
mod power;
mod protocol;
#[cfg_attr(not(windows), allow(dead_code))]
mod sysinfo;
#[cfg_attr(not(windows), allow(dead_code))]
mod term;
#[cfg(windows)]
mod server;
mod video;

#[cfg(windows)]
fn main() {
    let args: Vec<String> = std::env::args().skip(1).collect();
    match args.first().map(String::as_str) {
        // Claude Code hook sink: `pc-agent.exe hook <event> <chat id>` (stdin = hook payload), and
        // `pc-agent.exe hook register`, the global SessionStart hook that writes the hook record.
        Some("hook") => cbox::hook::main_from_env(&args[1..]),
        // Deploy: the global SessionStart hook (`<this exe> hook register`) in the user's Claude
        // settings; one line per settings file, exit 1 on any error. `uninstall-hook` = rollback.
        // Both take no arguments: anything after them (e.g. `--help`) is refused, never run.
        Some(verb @ ("install-hook" | "uninstall-hook")) if args.len() > 1 => {
            eprintln!("usage: pc-agent {verb} (no arguments): edits ~/.claude and ~/.claude-2 settings.json");
            std::process::exit(64)
        }
        Some("install-hook") => std::process::exit(cbox::hook::install_main(true)),
        Some("uninstall-hook") => std::process::exit(cbox::hook::install_main(false)),
        // Dev check: post one message through a session's inbox (`inbox-post <session id> <text>`).
        Some("inbox-post") => std::process::exit(cbox::inbox::post_main(&args[1..])),
        // PC window for a Claude box session: `pc-agent.exe view <session id> <ticket>` (a one-shot
        // viewer ticket from the agent; the hub bearer token is never read).
        Some("view") => std::process::exit(cbox::viewer::view_main(&args[1..])),
        // A phone chat's pane in the user's WezTerm mux: `pc-agent.exe run-claude <spec.json>` (env shim:
        // `wezterm cli spawn` can't set env; Claude runs in this process's Job).
        Some("run-claude") => std::process::exit(cbox::mux::run_claude(&args[1..])),
        _ => server::run(),
    }
}

#[cfg(not(windows))]
fn main() {
    let args: Vec<String> = std::env::args().skip(1).collect();
    match args.first().map(String::as_str) {
        // Claude Code hook sink, as on Windows (the manager sets the hooks root in the env).
        Some("hook") => cbox::hook::main_from_env(&args[1..]),
        // Everything else: the laptop agent (refuses to start without `--cbox-only`).
        _ => std::process::exit(laptop::run(&args)),
    }
}
