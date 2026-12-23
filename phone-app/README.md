# Home Hub (Android app)

Kotlin and Jetpack Compose. It talks to `pc-agent` (see `../pc-agent`) on the PC, and to a home server.

## Tabs

- **Agenda**: calendar and to-dos in one list, with a week strip and a month view. Deadlines found in emails show up as suggestions with "Add" and "Not needed". Reminders, a morning summary and a home screen widget.
- **Mail**: every email in one searchable list, with a summary and a deadline from the labeler in `../server/email`. What needs an answer comes first.
- **Files**: browse and search the PC (read only), and send files both ways, also from Android's share sheet.
- **Machines**: the state of each computer, terminals, power, system updates, and remote control of the PC's screen with touch, mouse and keyboard.
- **Claude**: chat with Claude Code sessions running on the PC. Start one in a chosen folder, watch it work, answer its questions as cards, attach files, dictate. Charts and diagrams in replies are drawn in a locked-down WebView.

## How it connects

- Everything goes over a Tailscale network. Plain HTTP is accepted only for Tailscale addresses, anything else must be HTTPS (`baseUrl` in `Api.kt`).
- Every request carries `Authorization: Bearer <token>`. The token is set in the app's Settings.
- The home server's API is not part of this copy. Without it the Agenda and Mail tabs have nothing to show.
- There is no push provider. With "Live alerts" on, the app listens on the phone's own Tailscale address and the server wakes it when something is new (`notify/PhoneWake.kt`).

## Main code

All under `app/src/main/java/com/ikohub/`:

- `MainActivity.kt`, `HubNav.kt`: the frame and the list of tabs. `ui/kit/`: the shared design.
- `agenda/`: `AgendaStore.kt` (the phone's own copy, and changes made offline), `AgendaAlarms.kt` (which reminder rings when), `AgendaNotify.kt`, `AgendaWidget.kt`, and the screens.
- `mail/`: list, reader and notifications.
- `voice/`: `LocalWhisper.kt` (speech to text on the NPU), `Endpointer.kt` (when the speaker is done), `Vocab.kt` (the word list). The native side is in `native/whisper/`.
- `claude/`: `CBoxApi.kt` and `CBoxWire.kt` (REST and SSE client), `CBoxStore.kt` (reducer for sessions and messages), `ClaudeBoxModel.kt`, `ClaudeBoxScreen.kt`, `CBoxChat.kt`, `viz/` (inline charts).
- `control/`, `ControlScreen.kt`: remote screen, H.264 decoding, input. `files/`, `machines/`, `term/`: the other tabs.
- `termux-terminal/` (next to `app/`): the Termux terminal emulator and view, vendored under Apache-2.0 (see its `LICENSE` and `NOTICE.md`), patched so a session's process runs on the remote machine.

## Build

Needs JDK 17 or newer and the Android SDK (compileSdk 37).

```bash
cd phone-app
cp local.properties.example local.properties   # SDK path, addresses, token
./gradlew :app:assembleDebug
./gradlew :app:testDebugUnitTest
```

Tests run on the JVM with Robolectric, including the Compose UI tests.

Speech to text needs the native libraries, which are not in the repository:

```bash
native/whisper/build.sh   # needs podman or docker
```

The script takes a pinned whisper.cpp, applies the two patches and builds it with Qualcomm's toolchain image. Without the libraries the app still builds, and the microphone uses Google's recognizer. The NPU path was tested on a Galaxy S24 with a Snapdragon chip.
