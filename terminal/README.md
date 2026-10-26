# terminal

Termux's `terminal-emulator` and `terminal-view` libraries, merged into one module. They are
Apache 2.0 (see `LICENSE`), copied from
[termux-play-store/termux-apps](https://github.com/termux-play-store/termux-apps) at
`f21274517effceba9f1d126d37943f9fd76c7ad2`. That repository is GPLv3 except these two libraries,
which its `LICENSE.md` lists as Apache 2.0 code from Jack Palevich's
[Android Terminal Emulator](https://github.com/jackpal/Android-Terminal-Emulator). Upstream ships
no `NOTICE` file.

Changes from upstream:

- `RemoteIO` is new. `TerminalSession` drives a `RemoteIO`, a terminal that runs somewhere else,
  instead of a local process. The app's `RemoteIO` is a PTY on a Droid machine, reached with
  `daemon.create_terminal`, `daemon.write_terminal_data`, `daemon.resize_terminal`,
  `daemon.close_terminal`, and the `daemon.terminal_data` notification.
- `TerminalSession` takes a `RemoteIO` in place of the shell path, folder, arguments, and
  environment. It drops the members that only a local process has: `mHandle`, `mSessionName`,
  the spawn and exit times, `getPid()`, and `getCwd()`. `finishIfRunning()` asks the remote to
  close instead of sending SIGKILL. One writer thread replaces the reader, writer, and waiter
  threads.
- When the remote closes, `TerminalSession` first draws output still queued, then prints
  `[Process completed]` or `[Process completed (code N)]`, without upstream's "press Enter" and
  signal wording. Messages that arrive after the close are ignored.
- The remote's output queue holds 64 KiB, up from 4 KiB, and remote output goes in as 4 KiB pieces
  with a drain posted after each, so a restored screen larger than the queue cannot block.
- `TerminalEmulator` ignores OSC 52, so output from the remote machine cannot set the phone's
  clipboard. Copying a selection still goes through `onCopyTextToClipboard`.
- `JNI.java` and the native PTY library (`src/main/jni`) are gone, so the build needs no NDK.
- The two libraries share one namespace, `com.termux.view`, for the text selection resources.
  The module targets Java 17 instead of 21, for the app's JDK 17 test runner.
- Upstream's unit tests under `src/test` are not copied.

Every other file under `src/main` is byte for byte upstream. Keep changes to it small, so a later
upstream fix can be copied over.
