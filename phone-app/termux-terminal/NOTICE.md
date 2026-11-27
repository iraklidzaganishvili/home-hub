# termux-terminal (vendored)

Sources of the Termux `terminal-emulator` and `terminal-view` libraries, merged into one Android library
module (namespace `com.termux.view`; Java packages unchanged: `com.termux.terminal`, `com.termux.view`).

- Upstream: https://github.com/termux/termux-app, tag `v0.118.3` (commit 5b657c6adf4304e5198951ce815fe0205dcac29c).
- License: Apache License 2.0 (see `LICENSE`). termux-app as a whole is GPLv3, but its LICENSE.md exempts
  these two libraries, which derive from jackpal's Android-Terminal-Emulator (Apache-2.0).
  Copyright (C) 2007 The Android Open Source Project; Copyright the Termux contributors.
- Not on Maven Central (JitPack only), hence vendored. The app resolves from google()/mavenCentral() only.

## Changes from upstream (Home Hub)
1. `JNI.java` and `src/main/jni/` (native pty fork, `termux.c`) are dropped: no NDK build.
2. `TerminalSession.java` is rewritten as a **remote** session: no local process. Typed bytes go to a
   `TerminalSession.Remote` (`write`, `resize`); remote pty bytes come in through `feed(...)`; `markFinished`/
   `markRunning` replace the process-exit handling. The surface `TerminalView` uses is unchanged.
   Constructor: `TerminalSession(Integer transcriptRows, TerminalSessionClient client, Remote remote)`.
3. Build file rewritten for this project (Kotlin DSL, AGP 9.5, minSdk 31, Java 17). Upstream unit tests are not vendored.

Every other file is byte-identical to the tag (`git diff` against the first vendoring commit shows the patch).
