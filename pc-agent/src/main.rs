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
// The Linux agents: `serve --cbox-only` (laptop), `serve --linux-pc` (pc-arch) and `serve --updates-only` (a laptop).
#[cfg(not(windows))]
mod laptop;
// Remote control on `--linux-pc` (monitors, input, power), and Arch updates.
#[cfg(not(windows))]
mod linux;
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
        // Manual check: what `GET /api/cbox/usage` reads from the real files, keyed by Claude
        // session id (read-only, no GC). Prints JSON.
        Some("usage-dump") => println!("{}", cbox::usage::dump()),
        // Deploy: the global SessionStart hook (`<this exe> hook register`) in the user's Claude
        // settings; one line per settings file, exit 1 on any error. `uninstall-hook` = rollback.
        // Both take no arguments: anything after them (e.g. `--help`) is refused, never run.
        Some(verb @ ("install-hook" | "uninstall-hook")) if args.len() > 1 => {
            eprintln!("usage: pc-agent {verb} (no arguments): edits ~/.claude and ~/.claude-2 settings.json");
            std::process::exit(64)
        }
        Some("install-hook") => std::process::exit(cbox::hook::install_main(true)),
        Some("uninstall-hook") => std::process::exit(cbox::hook::install_main(false)),
        // Debug: the live-state timeline of one event log (`live-replay <events.jsonl>`).
        Some("live-replay") => std::process::exit(cbox::live::replay_main(&args[1..], &mut *cbox::hook::cli_out())),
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
        // Deploy (pc-arch, design §7 step 4): the global hooks (`<this exe> hook register` on
        // SessionStart, `<this exe> hook ev` on the live events) in `~/.claude-2/settings.json` and
        // `~/.claude/settings.json` where those dirs exist, each file once; a symlinked
        // settings.json is written through to its target (the link stays). First write keeps
        // `settings.json.pre-live`. `uninstall-hook` = rollback. No arguments: anything after them
        // (e.g. `--help`) is refused, never run.
        Some(verb @ ("install-hook" | "uninstall-hook")) if args.len() > 1 => {
            eprintln!("usage: pc-agent {verb} (no arguments): edits ~/.claude-2/settings.json and ~/.claude/settings.json (where they exist)");
            std::process::exit(64)
        }
        Some("install-hook") => std::process::exit(cbox::hook::install_main(true)),
        Some("uninstall-hook") => std::process::exit(cbox::hook::install_main(false)),
        // Debug: the live-state timeline of one event log (`live-replay <events.jsonl>`).
        Some("live-replay") => std::process::exit(cbox::live::replay_main(&args[1..], &mut *cbox::hook::cli_out())),
        // Dev check: post one message through a session's message socket (`inbox-post <session id> <text>`).
        Some("inbox-post") => std::process::exit(cbox::inbox::post_main(&args[1..])),
        // PC window for a phone chat (a tab in the user's kitty): `pc-agent view <session id> <ticket>` (a
        // one-shot viewer ticket from the agent, socket path in HOME_HUB_VIEW_SOCK; never the hub token).
        Some("view") => std::process::exit(cbox::viewer::view_main(&args[1..])),
        // Everything else: the agent (`serve --cbox-only` laptop, `serve --linux-pc` pc-arch, `serve --updates-only` a laptop).
        _ => std::process::exit(laptop::run(&args)),
    }
}
