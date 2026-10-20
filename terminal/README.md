# terminal

Termux's `terminal-emulator` and `terminal-view` libraries, merged into one module. They are
Apache 2.0 (see `LICENSE`), copied from
[termux-play-store/termux-apps](https://github.com/termux-play-store/termux-apps) at
`f21274517effceba9f1d126d37943f9fd76c7ad2`.

Changes from upstream:

- `TerminalSession` drives a `RemoteIO`, a terminal that runs somewhere else, instead of a local
  process. The app's `RemoteIO` is a PTY on a Droid machine, reached with `daemon.create_terminal`,
  `daemon.write_terminal_data`, `daemon.resize_terminal`, `daemon.close_terminal`, and the
  `daemon.terminal_data` notification.
- `JNI.java` and the native PTY library are gone, so the build needs no NDK.
- The two libraries share one namespace, `com.termux.view`, for the text selection resources.

Everything else is upstream code. Keep changes to it small, so a later upstream fix can be
copied over.
