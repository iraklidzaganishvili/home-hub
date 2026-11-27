# Home Hub (Android app)

An Android app (Kotlin, Jetpack Compose) for using my home machines from my phone. It talks to
`pc-agent` (see `../pc-agent`) on a Windows PC, and to the laptop agent on Linux.

## Tabs

- **Claude**: chat with Claude Code sessions running on the PC or the laptop. Start a new session in a
  chosen folder and model, see the transcript stream in, answer permission prompts and menus as buttons,
  use "/" commands, attach files and photos, follow the live sub-agent tree, and open a raw terminal
  view of the session. Charts, Mermaid diagrams and small HTML visuals in replies render inline in a
  locked-down WebView.
- **Control**: the PC's screen (H.264 or JPEG stream) with touch-to-mouse, a trackpad mode and a
  keyboard; sleep, restart and wake.
- **Files**: browse the PC's folders, download files, and send files to the PC (also from Android's
  share sheet).
- **Machines**: status of each machine (CPU, memory, GPU, disks, network, services) and terminals.

## How it connects

- All traffic goes over a Tailscale tailnet. Plain HTTP is accepted only for Tailscale addresses;
  anything else must be HTTPS (`baseUrl` in `Api.kt`).
- Every request carries `Authorization: Bearer <token>`; the token is set in the app's Settings.
- The PC URL points at pc-agent. The home server URL points at a small separate service (not included
  here) that serves the machines list, Wake-on-LAN, files on the Linux machines, and app updates.

## Main code

- `MainActivity.kt`: tabs, settings, shared-file intake.
- `claude/`: the Claude tab. `CBoxApi.kt` and `CBoxWire.kt` (REST and SSE client), `CBoxStore.kt` (pure
  reducer for sessions and messages), `ClaudeBoxModel.kt`, `ClaudeBoxScreen.kt` and `CBoxChat.kt` (UI),
  `CBoxMachines.kt` (routes sessions to the PC or the laptop), `Markdown.kt`, `viz/` (inline charts).
- `ControlScreen.kt`, `ControlConnection.kt`, `control/`: remote screen, H.264 decoding, input.
- `FilesScreen.kt`, `files/`: file browsing and transfers.
- `machines/`, `term/`: machine status and terminal tabs.
- `termux-terminal/`: the Termux terminal emulator and view, vendored under Apache-2.0 (see its
  `LICENSE` and `NOTICE.md`), patched so a session's process runs on the remote machine.

## Build

Requires JDK 17 or newer and the Android SDK (compileSdk 37).

```
cd phone-app
./gradlew :app:assembleDebug
./gradlew :app:testDebugUnitTest
```

Endpoints and the token can be preset in `phone-app/local.properties`:

```
hub.url=https://...
pc.url=http://<pc tailscale ip>:8791
cbox.laptop.url=http://<laptop tailscale ip>:8793
api.token=...
```

Without them the app starts with placeholder URLs and an empty token; set them in Settings.
Unit tests run on the JVM with Robolectric, including Compose UI tests.
