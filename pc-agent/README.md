# pc-agent

The PC side of Home Hub. A single Rust binary that runs on the PC, on Windows or Linux, and lets the Home Hub Android
app (see `../phone-app`) use that PC remotely: chat with Claude Code sessions running on it, view and
control the screen, browse and transfer files, open terminals, and read system status.

On Linux it has three modes: `serve --linux-pc` for a desktop (chats, screen, files, terminal, system updates),
`serve --cbox-only` for a machine that only hosts Claude Code sessions, and `serve --updates-only`.

## How it connects

- The agent listens only on the machine's Tailscale address (`BIND` in `src/server.rs`, `DEFAULT_BIND` in
  `src/laptop.rs`; both are placeholders to set before building). It refuses to bind `0.0.0.0` or `::`.
- Every route except the health probe requires `Authorization: Bearer <token>`. The token is read from
  `%LOCALAPPDATA%\home-hub\.token` and compared in constant time (`src/protocol.rs`).
- The phone talks plain HTTP and WebSocket over the tailnet; Tailscale provides the encryption.

## Main modules

- `server.rs`: axum router, bearer middleware, startup. Routes: `/api/health`, `/api/sysinfo`,
  `/api/control/*`, `/api/browse/*`, `/api/files`, `/api/term/*`, `/api/cbox/*`.
- `cbox/`: Claude Code sessions driven from the phone.
  - `live.rs`: live state of a session from Claude Code's own hook events.
  - `sessions.rs`, `state.rs`, `deliver.rs`: session manager, an explicit state machine per session, and
    delivery of typed messages into Claude's input box.
  - `mux.rs`, `wezpane.rs`, `pty.rs`: hosting. Sessions run as panes in the user's WezTerm mux (default),
    or in an in-process ConPTY.
  - `hook.rs`, `registry.rs`, `inbox.rs`: a global Claude Code `SessionStart` hook (`pc-agent install-hook`)
    records how each running session can be reached; messages from the phone are then posted into the
    session's own inbox pipe instead of being typed into the terminal.
  - `prewarm.rs`: keeps one warm spare session so a new chat is ready without Claude's cold start.
  - `transcript.rs`, `tree.rs`, `model.rs`: read Claude's jsonl transcripts and sub-agent tree into the
    message model the app renders; changes stream to the phone over SSE (`/api/cbox/events`).
  - `prompts.rs`: parses permission prompts and menus from the terminal screen so the phone can show
    them as buttons.
  - `slash.rs`: the "/" command list (built-ins, user and project commands, enabled plugins).
  - `discover.rs`, `computer.rs`, `pidfile.rs`: lists Claude sessions the user started on the PC itself
    and makes them readable from the phone.
  - `viewer.rs`: "Show on PC" opens a session in a WezTerm tab through a local named pipe with
    single-use tickets.
- `desktop.rs`, `display.rs`, `pointer.rs`, `video.rs`: screen capture (DXGI), JPEG frames or H.264 via
  ffmpeg, and mouse/keyboard input.
- `browse.rs`, `files.rs`: read-only browsing of user folders and drives, and a phone drop folder.
- `term.rs`: WebSocket terminal broker (local PowerShell and SSH consoles to configured hosts).
- `sysinfo.rs`, `power.rs`: status snapshot for the Machines tab; sleep, restart and shut down.
- `laptop.rs`: the Linux modes.
- `linux/`: remote control of a Hyprland desktop (screen capture, hardware H.264 encoding, input) and system updates.
- `cbox/tmuxpane.rs`, `cbox/computer/linux.rs`: Claude sessions the user started in tmux on Linux.

## Build

Windows (GNU toolchain, as in `deploy/build.ps1`):

```
rustup toolchain install stable-x86_64-pc-windows-gnu
cd pc-agent
cargo test --locked
cargo build --locked --release
```

`deploy/build.ps1` does the same and provides the `dlltool` the GNU target needs. `deploy/install.ps1`
copies the binary to `%LOCALAPPDATA%\home-hub`, restricts the token file to the user, and registers a
logon task that runs the agent in the user's interactive session (needed for screen capture and input).
`deploy/ffmpeg.ps1` fetches a pinned ffmpeg build for hardware video.

Linux laptop agent: `cargo build --release`, then see `deploy/home-hub-laptop-agent.service` and `deploy/home-hub-linux-agent.service`.

Some tests start a fake `claude` written in Python (`tests/fixtures/cbox/fake`), so `python3` should be
on the PATH. Tests marked `#[ignore]` need a real Claude Code install.
