# anDroid build plan

anDroid is a native Android client for Factory Droid. It drives Droid sessions on your own machines (BYOM) and on managed Droid Computers, with the Factory Desktop look. `SPEC.md` is the source of truth for the protocol and the UI.

The stack is Kotlin, Jetpack Compose, OkHttp, and kotlinx.serialization. App size is not a constraint. Speed and polish are.

Work lands as ten PRs on `definitelynotguru/anDroid`, each stacked on the one before. Each PR ends with passing unit tests, a release build, and a short list of things to try on the phone. You test on your phone and merge.

## How each PR is done

1. Branch from the previous PR's head.
2. Build the change. Keep `protocol/` free of Android imports so its tests run on the JVM.
3. Run `./gradlew :protocol:test :app:testDebugUnitTest :app:lintRelease :app:assembleRelease`. All must pass. P1 has no `:protocol` yet.
4. Open the PR with what changed, the test output, the APK size, and the phone checklist.
5. You install `app-release.apk` on your phone, run the checklist, and merge.

Protocol tests that need a live daemon run with `-Pdaemon=ws://127.0.0.1:47125` against `droid daemon --port 47125` on cachyos.

Release builds are signed with the building machine's debug key unless a shared key is set. Android only installs an update signed with the same key as the installed app, so an APK built on aevum will not install over one built on cachyos, and uninstalling first deletes the saved sign-in.

The shared key is cachyos's `~/.android/debug.keystore`. Every preview release so far is signed with it (certificate SHA-256 `240c73cf…89c4`), so phones that installed a preview keep updating in place. cachyos needs no setting. On any other machine that builds release APKs, copy that file to `~/.android/anDroid-shared.keystore` and add this to `~/.gradle/gradle.properties`, outside the repo:

```
anDroidKeystore=/home/you/.android/anDroid-shared.keystore
anDroidKeystorePassword=android
anDroidKeyAlias=androiddebugkey
anDroidKeyPassword=android
```

`apksigner verify --print-certs app/build/outputs/apk/release/app-release.apk` shows which key signed a build.

## P1. Scaffold the app and the theme

Build.
- Gradle Kotlin DSL with a version catalog and the `:app` module. P2 adds `:protocol`.
- `app` with R8 and resource shrinking on, minSdk 26, package `dev.parthd.android`, app name anDroid.
- `FactoryTheme` with the Core UI v2 tokens from `SPEC.md` for light and dark, `FactoryType` in Geist and Geist Mono, and `FactoryShapes` with 2dp controls and 4dp surfaces. It follows the system dark setting.
- Geist 300, 400, 500 and Geist Mono 400 in `res/font`, with the OFL license.
- An empty Home with desktop's empty-state copy, "No sessions yet" and "Start a session and it will show up here."
- `docs/UI-REFERENCE.md`, the desktop extraction, so it survives `/tmp` being cleared.

Tests. `FactoryThemeTest` asserts page, surface, text primary, and accent fill hex values in both modes.

On your phone.
- The app opens to the empty Home, `#060505` in dark mode and `#ffffff` in light mode, set in Geist.

## P2. Speak the daemon protocol

Build, all in `protocol/`.
- The JSON-RPC envelope, and `daemon.authenticate` with the metadata that avoids `-32700`.
- One typed request and result per method in the `SPEC.md` tables, with `ignoreUnknownKeys`.
- A sealed `SessionEvent` decoded by `type`, with an `Unknown` case so new daemon events never crash the app.
- `DaemonConnection`, one OkHttp WebSocket per machine. It is a state machine of Idle, Connecting, RelayAuth, Authenticating, Ready, and Backoff. It answers `daemon.request_permission` and `daemon.ask_user` through handlers.
- Relay sign-in with `relay.authenticate`, mapping close code 4000 to ComputerOffline.
- The REST calls from `SPEC.md`, including `computerId` on message calls.

Tests.
- `FrameDecodeTest` decodes every frame captured during the probes, with the API key replaced, and asserts literal values such as `modelId` `glm-5.3-flash` and the option label `Yes, allow`.
- `LiveDaemonTest` runs connect, create, stream, permission, AskUser, interrupt, git diff, file read and write, terminal, and archive against a live daemon.

On your phone. Nothing new to see. This PR has no screens.

## P3. Sign in and list machines

Build.
- Sign-in with "Sign in with Factory" (WorkOS device code, opened in a Custom Tab) and "Use an API key".
- Credentials encrypted with an Android Keystore key.
- Home lists machines from `GET /api/v0/computers` with an online dot, the kind badge, and Wake on paused Droid Computers.
- Per-machine connection mode, Relay, Direct, or Auto, with the plain `ws://` warning on Direct.

Tests. Machine merging from the captured computers JSON. Credential round trip under Robolectric.

On your phone.
- Sign in both ways. Both machines show.
- Pause aevum, tap Wake, and watch it come online.
- Kill and reopen the app. You stay signed in.

## P4. Show sessions and the inbox

Build.
- Sessions from each Ready machine's daemon, `daemon.list_available_sessions` merged with `daemon.list_opened_sessions`, grouped by project (machine and working directory) with Working, Waiting for you, Unread, and Idle.
- Inbox with every pending permission and question across machines.
- All sessions with Machine, Status, and Activity filters and search. Desktop's age buckets are the Activity filter there, not Home's groups.

Tests. Merging a captured `list_available_sessions` page with a captured `list_opened_sessions` result into literal statuses and project groups.

On your phone.
- Sessions show under their project folder.
- Leave a permission pending on cachyos. It shows in Inbox.
- Search "hi from phone" and find the probe session.

## P5. Chat with a session

Build.
- `SessionState`, a reducer from `SessionEvent` to the transcript. Read, Grep, Glob, and LS runs fold into "Explored N files".
- A tool registry table from tool name to display name, lucide icon, and header pattern, copied from desktop.
- The message list, capped at 768dp wide, with user bubbles, markdown, thinking rows, and tool rows.
- Code highlighting with `dev.snipme:highlights`, off the main thread.
- The composer with send, stop, queued messages, and chips for model, reasoning, autonomy, and spec mode.
- New session with a machine and working directory picker.

Tests. Replaying captured notification streams through the reducer and asserting the literal final transcript.

On your phone.
- Start a session on cachyos and watch the reply stream.
- Tap Stop mid-turn. The transcript shows "⎿ Interrupted".
- Send a second message mid-turn. It queues and runs next.
- Open a long session. It lands at the bottom and scrolls smoothly.

## P6. Answer approvals from anywhere

Build.
- The permission card with the daemon's own labels and the risk badge.
- The AskUser pager and spec approval with "Approve Spec" and "Keep iterating".
- A foreground service that holds connections while any session is working or waiting.
- Notifications "Droid needs input" with Approve and Deny, and "Droid finished", using desktop's two sounds.

Tests. Mapping captured permission, AskUser, and spec frames to UI models and back to literal responses.

On your phone.
- Approve a command from the card.
- Lock the phone, trigger a permission, and approve it from the notification.
- Swipe the app away, trigger a permission, and get the notification anyway.

## P7. Review and ship changes

Build.
- The Changes tab with files, `+N -M`, and a highlighted unified diff with desktop's tints.
- Commit, Commit and push, Push, and Create pull request with a Draft toggle. After a PR, refresh status with `invalidate` and show "View PR".
- A readable error when the machine has no `gh` sign-in.

Tests. Parsing a captured diff into literal hunks and line kinds.

On your phone.
- Let Droid edit a file, commit, push, and open a draft PR in `D-D-Battle-Arena`.

## P8. Browse and edit files

Build.
- The Files tab with a tree, search, and a highlighted viewer with line numbers.
- Editing that saves with `baseFingerprint` and handles `-32006` with Reload and Overwrite.

Tests. The conflict path keeps your text and shows the literal message.

On your phone.
- Edit a file and save. It changes on cachyos.
- Change the same file on cachyos mid-edit, then save. The conflict prompt shows.

## P9. Run a terminal

Build.
- Spike first. Feed `daemon.terminal_data` into Termux's `terminal-emulator`. If it cannot run without a local process, stop and pick another emulator core before building more.
- Terminal tabs with "Create new terminal" and "(exited)", restore after reconnect, and resize on rotation.
- An extra key row with Esc, Tab, Ctrl, arrows, and the pipe, tilde, and slash keys.

Tests. Feeding captured terminal bytes and asserting the literal screen text.

On your phone.
- Run `ls --color`, `top`, and Ctrl then C on `sleep 100`.

## P10. Finish settings, appearance, and tablets

Build.
- The 21 desktop appearance presets, Midnight by default.
- One flat Settings screen with Appearance (a preset for light and one for dark) and Preferences (desktop's dynamic loading statuses switch). Account and Log out stay on Home, machines stay in each machine's sheet, and notifications and sounds stay in Android's channel settings. Session defaults are not in v1 (SPEC.md, Settings row).
- The session menu with Rename, Fork, Archive, Copy Session ID, Copy Working Directory, and Session details.
- The "CONTEXT USAGE" sheet.
- A two-pane layout over 840dp.

Tests. The preset count is 21 and three preset colors match `docs/UI-REFERENCE.md`.

On your phone.
- Switch to Dracula and back.
- Rename, fork, and archive a session.
- Do a full tour from a fresh install.

## Evidence behind the choices

Native Compose was picked over React Native. Both were built as release APKs for arm64-v8a with R8 on. Compose came out at 1,050,059 bytes and React Native with the Factory SDK at 22,018,438 bytes. Size no longer matters, but Compose also renders natively with no JavaScript bridge between the socket and the screen, which keeps streaming and scrolling fast.

The official SDK does run outside Node. A browser-style bundle streamed a turn, answered a permission, and interrupted against a local daemon, and its controller connected through the relay in 2.9 s. Its main value would be reconnect and approval replay, and the daemon already replays pending approvals on `load_session`, so a small state machine in P2 covers it.

`daemon.create_pr` opened draft PR https://github.com/definitelynotguru/D-D-Battle-Arena/pull/1 in 2.3 s.

## Risks

- Device sign-in borrows Factory CLI's WorkOS client id. Factory can block it. The API key path stays as the fallback.
- The daemon protocol moves. The daemon reports 1.248.0 and the SDK speaks 1.201.1. The `Unknown` event case and the frame fixtures catch drift.
- The Termux library may need a local process. P9 spikes it first.
- Creating PRs needs `gh` signed in on the machine. P7 shows a readable error.
- Direct mode sends the API key over plain `ws://`. Settings say so and recommend a private network such as Tailscale.
