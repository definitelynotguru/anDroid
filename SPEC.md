# anDroid spec

anDroid is a native Android client for Factory Droid. It drives Droid sessions on the user's own machines (BYOM) and on managed Droid Computers, with the full Factory Desktop experience adapted for a phone.

Every row marked "measured" was observed on 2026-10-07 against `droid` 0.235.0 (daemon protocol 1.248.0) and `@factory/droid-sdk` 0.9.1. The probe scripts live in `/tmp/droid-android-probe`. They are throwaway.

## Product decisions

| Area | Decision |
|---|---|
| Sign-in | Both. **Sign in with Factory** (WorkOS device code) is the primary path. Pasting an API key is the fallback. |
| Notifications | No server. An Android foreground service holds the WebSocket while any session is running or waiting for input, and posts notifications with **Approve** and **Deny** actions. |
| Scope | The full desktop feature set in v1: chat, tool approvals, AskUser, spec mode and plan approval, model, reasoning, and autonomy controls, git diff, commit, push, and PR, file browsing and editing, terminal, session search, rename, fork, archive, and context usage. |
| Connection | Each machine has a connection mode: **Relay**, **Direct**, or **Auto**. Auto tries the saved direct address first and falls back to the relay. |
| Default model | Read from `daemon.get_default_settings` at connect time. Never hardcoded. It is `glm-5.3-flash` today. |
| UI | Factory Desktop 0.191.0 design language, adapted to Android. See [UI reference](#ui-reference). Desktop's sounds, wording, and visual assets ship as they are, approved by the owner (a Factory ambassador). |
| Stack | Kotlin, Jetpack Compose, OkHttp WebSocket. No embedded Node. The only WebView draws Mermaid diagrams, which have no native renderer. Chosen for native rendering speed. App size is not a constraint. For reference, a minimal release APK measured 1,050,059 bytes against 22,018,438 for React Native with the SDK (`docs/PLAN.md`). |

## Core data shape

```kotlin
data class Machine(
	val id: String,              // computer id from GET /api/v0/computers
	val name: String,
	val kind: Kind,              // BYOM (providerType "byom") or MANAGED (any other providerType, e.g. "e2b")
	val relayClientUrl: String,  // wss://relay.factory.ai/v0/computer/{id}/client
	val remoteUser: String,
	val repoDirs: List<String>,  // clonedRepoDirectories, managed only
	val direct: DirectEndpoint?, // user-entered ws://host:port, Direct and Auto modes only
	val mode: ConnectionMode,    // RELAY, DIRECT, AUTO
)

data class SessionSummary(
	val id: String,
	val machineId: String?,      // null for sessions that ran outside a Droid Computer
	val title: String,
	val workingState: String,    // "idle", "waiting_for_tool_confirmation", ...
	val pendingPermissions: Int,
	val pendingQuestions: Int,
	val cwd: String?,
	val updatedAt: Long,
)

sealed interface SessionEvent  // one case per daemon.session_notification type, plus PermissionRequest and AskUserRequest
```

The app renders `List<SessionEvent>` per session. The machine list, the session list, and the composer feed or read that list.

## Authentication

| Credential | Where it works | Status |
|---|---|---|
| Factory API key (`fk-...`) | REST `Authorization: Bearer`, relay `relay.authenticate`, `daemon.authenticate`, and the `token` field of `daemon.initialize_session` and `daemon.load_session` | measured |
| WorkOS access token from the device-code flow | REST `Authorization: Bearer`, relay `relay.authenticate` `token`, and `daemon.authenticate` `token`. A token without an org goes through `GET /api/cli/org` and a refresh with `organization_id` | from the CLI source, not tested end to end |

The device-code flow is the one `droid /login` uses. `POST https://api.workos.com/user_management/authorize/device` with `client_id=client_01HNM792M5G5G1A2THWPXKFMXB` returns a user code and `verification_uri` `https://auth.factory.ai/device` (measured). That client id belongs to Factory's CLI, so Factory can revoke third-party use of it. The API key path stays as the fallback for that reason.

## Machine reachability

| Machine kind | Condition to be reachable | Wake | Status |
|---|---|---|---|
| BYOM over relay | `droid daemon --remote-access` runs, or the Factory App has **Remote Access** on | none. The relay closes with code `4000` "computer not connected" while the daemon is off | measured |
| Managed over relay | always, after a wake | `POST /api/v0/computers/{id}/restart` returned `{"wasRestarted":true}` after 12.6 s from paused | measured |
| Any machine, direct | `droid daemon --host <ip> --port <port>` runs and the phone can reach that address | none | measured over the LAN IP |

`POST /api/v0/computers/{id}/activity` advances the idle clock of a managed computer and answers `{"lastActiveAt": <epoch ms>}`. The app sends it while a session or mission screen on a Droid Computer is in front: once the machine's connection is ready, then every 5 minutes while it stays ready. A paused computer gets nothing, so viewing a session does not wake one, and BYOM machines are skipped. The idle timeout itself is not measured; 5 minutes is a guess well under any plausible one.

Direct mode uses plain `ws://`, so the API key crosses the network unencrypted. Show that in the connection settings and recommend a private network such as Tailscale.

Each daemon process keeps its own set of live sessions. A daemon started for Direct mode does not see sessions that are live in the Factory App's daemon, and the reverse is also true. Both read the same session files on disk.

## Connection sequence

1. Open a WebSocket to `relayClientUrl`, or to the direct address.
2. Relay only: send `{"method":"relay.authenticate","token":"<API_KEY>"}`.
3. Relay only: wait for `{"type":"relay.auth_ok","clientId":"..."}`. A `relay.auth_error` frame means rejection.
4. Send `daemon.authenticate`. The result is `{ userId, orgId }`.
5. Send requests, answer server requests, and read notifications on the same socket.

Every frame uses this envelope:

```json
{"jsonrpc":"2.0","factoryApiVersion":"1.0.0","factoryProtocolVersion":"1.201.1","type":"request","id":"<uuid>","method":"daemon.authenticate","params":{"apiKey":"<API_KEY>","connectionId":"<uuid>","caller":"sdk","metadata":{"tracing":{"app":"sdk","machineType":"local","daemonTransport":"ws_localhost"},"sdk":{"language":"typescript","version":"0.9.1"}}}}
```

- `daemon.authenticate` without `metadata` fails with `-32700 Parse error` (measured).
- Droid 0.244.0 speaks protocol 1.269.0 and accepts any client version, including 1.201.1 and none. When the versions differ, it adds `protocolVersionMismatch` to the data of every error it sends and changes nothing else. Factory Desktop sends 1.257.0 (measured).
- Every `daemon.authenticate` failure answers `-32001`. Only `data.reason` tells them apart (measured, droid 0.244.0):
  - `user_mismatch`, `organization_selection_mismatch`, or `organization_access_denied`: the credential belongs to someone else. The app goes offline as rejected.
  - `verification_unavailable`: the check could not run. The app backs off and retries.
  - No reason, message `Internal error`: a wrong key, or the daemon's own key check against the Factory API timing out after 10 s. The two look the same. The timeout often hits the first connection to a daemon that has been quiet, and up to 3 in a row have been seen. So the app backs off and retries, and goes offline as rejected only once 4 attempts in a row were refused this way.
- Server requests arrive with `"type":"request"`. Answer them with `"type":"response"` and the same `id`.

## Daemon methods

All rows are measured unless marked otherwise. Session-scoped methods take `sessionId`.

### Connection and sessions

| Method | Purpose | Notes |
|---|---|---|
| `daemon.authenticate` | open the connection | 0.41 to 0.47 s on localhost, 0.86 s over the LAN IP |
| `daemon.get_default_settings` | default model, reasoning, autonomy, interaction mode, and `missionSettings` | returned `glm-5.3-flash`, `high`, `auto`, autonomy `high`. On droid 0.243 it also returns `legacyModelOverrides`, the legacy models the user chose to keep (`[]` here) |
| `daemon.update_session_defaults` | change the defaults | on droid 0.243 `acknowledgeLegacyModelId` adds a legacy model to `legacyModelOverrides` in the user's `settings.json`, as desktop's "Keep using legacy" does. Its code refuses a model that is not legacy ("Model is not legacy"), which was not tested |
| `daemon.list_models` | model picker | each model has `supportedReasoningEfforts` and `defaultReasoningEffort`. On droid 0.243 (69 models), `isNew` (true on 4), `tokenMultiplier` (on every built-in model, after any promotion), `promoLabel` such as "50% off" (on 6), and `noImageSupport` (true on 9). No model has `tier`. On droid 0.245.0 (72 models), `supportsPDFs` is true on 44, false on 23, and left out on the 5 custom models. The daemon reads a PDF only for a model whose `supportsPDFs` is true, never for a custom model, and passes any other model a placeholder in its place |
| `daemon.list_available_sessions` | every session stored on the machine, including TUI sessions | |
| `daemon.list_opened_sessions` | sessions live in this daemon | includes `workingState`, `pendingPermissionRequestCount`, `pendingAskUserRequestCount` |
| `daemon.initialize_session` | create a session | requires `token`. Takes `machineId: "local"`, `cwd`, `sessionId`, `autonomyLevel` |
| `daemon.load_session` | attach to a session, including mid-turn | requires `token`. Returns messages, settings, `isAgentLoopInProgress`, `workingState`, `pendingPermissions`, `pendingMessageRequestIds`, token usage. A session the machine no longer has, as one whose files were removed, answers -32004 "Session not found: <id>" (droid 0.245.0) |
| `daemon.add_user_message` | send a prompt | a message sent during a turn is queued and runs after the current one |
| `daemon.interrupt_session` | stop the turn | |
| `daemon.update_session_settings` | `modelId`, `reasoningEffort`, `interactionMode` (`auto` or `spec`), `autonomyLevel`, and on a mission orchestrator `missionSettings` (`workerModel`, `workerReasoningEffort`, `validationWorkerModel`, `validationWorkerReasoningEffort`, `skipScrutiny`, `skipUserTesting`), merged into the session's | emits `settings_updated`. A mission's `settings_updated` carries the full `missionSettings`, and `missionSettings: {}` changes nothing and echoes it, so the app reads the session's values that way. The echo reaches only clients that loaded the session. A client that has not loaded it gets `{}` and no echo, so the app repeats the read every 2 s until an echo reaches that connection. Until its proposal is accepted, a mission's settings live only in the daemon's memory, and each `load_session` echoes them, answers with `missionSettings` null, then drops them to the user's defaults without an echo (droid 0.244.0). So when an orchestrator's own `load_session` answers null, the app sends back the `missionSettings` of the last echo before the answer. A put back that fails goes out again, up to 3 tries 1 s apart. One cut off by the connection stays owed, and the next connection's load sends the owed values back in place of its own echo, which by then carries the defaults. A change accepted while values are owed, as one held through the reconnect is, goes into them, so the put back keeps it. Owed values belong to the session on its machine rather than to one chat, so a chat closed before the reconnect leaves them for the next one. If all 3 tries fail while the connection stays up, the app gives up and the Mission settings sheet shows the user's defaults, which the drop leaves. Each `load_session` holds the session's mission settings writes on its connection until that put back is answered, or until the load answers with nothing to send back, so a change made during the load or the put back goes out after both and wins over the put back and the drop. A load whose turn a change already holds, as one held through a socket reconnect does, waits for that change before it goes out, so its echo and put back carry the change. The drop can land after a change sent on the loading connection during the load (lost in 2 of 5 tries on droid 0.244.0), and a change sent right after the load's answer was kept in 5 of 5. Without this order the put back's older values replaced a worker model picked at the load's echo. A plain chat that was ever sent `missionSettings` also echoes them on each load and answers without them, so the app sends them back only when the load answers `interactionMode` `mission`, which an orchestrator does before acceptance too. Accepting the proposal writes the session's values to `~/.factory/missions/<missionId>/model-settings.json`, and from then on `load_session` returns and keeps them, with no echo. `load_session` takes no parameter that keeps them. An effort outside the daemon's enum answers -32602; an unknown model id is accepted. A closed session answers -32603 "No active session found for ID" until a client loads it again, and a session the machine no longer has answers the same, so that refusal alone cannot tell a gone session from one whose load has not landed yet (droid 0.245.0) |
| `daemon.kill_worker_session` | stop a mission worker | `sessionId` is the orchestrator, `workerSessionId` the worker. Answered `{}` in 42 ms; the worker's `worker_failed` (`reason: "Killed by user"`) arrived 0.5 s later and the mission moved to `paused`. A worker that already ended answers -32603 "Kill worker session request failed"; a wrong orchestrator answers -32603 "No active orchestrator session found for ID" |
| `daemon.get_session_messages` | paged history | |
| `daemon.rename_session` | set the title | |
| `daemon.fork_session` | copy a session | returns `newSessionId` |
| `daemon.compact_session` | compress the history | takes `customInstructions`, and `mode: "handoff"` for a new session. Without `mode` it compresses in place: `newSessionId` is the same session (droid 0.244.0, 10 messages, `removedCount` 10, 4.4 s; the same probe took 124 s hours later, so the app waits up to 10 minutes for the answer), and `session_compacted` follows with `summaryId`, `removedCount`, and `visibleBoundaryMessageId`. No working state event arrives during it, and `load_session` still returns the old messages afterward |
| `daemon.archive_session` | archive | emits `daemon.session.archive_state_changed` |
| `daemon.search_sessions` | full-text search across sessions | 7.9 s cold on this machine. Returns hits with context |
| `daemon.get_context_breakdown` | context usage by category | returns `contextBudget`, `usedTokens`, `freeTokens`, and categories with `colorKey` |
| `daemon.list_commands` | custom slash commands | |
| `daemon.list_skills` | skills for the composer | |

### Server requests

| Method | Purpose | Answer |
|---|---|---|
| `daemon.request_permission` | tool approval, including `ExitSpecMode` plan approval (`confirmationType: "exit_spec_mode"`, plan text in `details.plan`) | `{ sessionId, selectedOption }`, for example `proceed_once` |
| `daemon.ask_user` | AskUser questionnaire with `questions[]` of `{ index, topic, question, options }` | `{ sessionId, cancelled, answers: [{ index, question, answer }] }` |

A pending permission survives a client disconnect. When a new client connects, `daemon.list_opened_sessions` reports `waiting_for_tool_confirmation` with one pending permission, and `daemon.load_session` re-sends the `daemon.request_permission` to that client (measured). The notification **Approve** action relies on this.

### Git

| Method | Purpose | Notes |
|---|---|---|
| `daemon.get_git_diff` | unified diff plus per-file stats, branch, base branch, remote, and commits | `statsOnly: true` omits the diff text |
| `daemon.list_git_branches` | branches, current, default, and checked-out worktrees | takes `cwd` |
| `daemon.get_git_branch_divergence` | ahead and behind counts | went 0/0, then 1/0 after commit, then 0/0 after push. A branch with no upstream returns `{status: "no_remote"}` |
| `daemon.git_commit` | commit all session changes with a message | 7 to 10 ms |
| `daemon.git_push` | push the current branch | works against a local bare remote and against GitHub. A new branch gets its upstream set (1.9 s to GitHub) |
| `daemon.create_pr` | open a pull request with `title`, `body`, `baseBranch`, `draft`, and linked tickets | opened draft PR [#1](https://github.com/definitelynotguru/D-D-Battle-Arena/pull/1) in 2.3 s. Returns `{ number, title, url, state, draft }`. The daemon uses the machine's own GitHub CLI login (inferred from the SDK comment "provider CLI run"), so a machine without `gh` signed in cannot open PRs |
| `daemon.resolve_pull_request_statuses` | PR status per session branch, up to 20 per call | `lookups: [{ subject: { kind: "branch", sessionId }, invalidate }]`. Returns `open` with URL and title, `none`, or `unavailable`, plus `provider: "github"` and `staleAfterMs` (60 s for `none`, 300 s for `open`). Cached, so after `create_pr` it still said `none` until called with `invalidate: true` |

### Files

| Method | Purpose | Notes |
|---|---|---|
| `daemon.list_files` | file tree | `path` and `showHidden` options |
| `daemon.search_files` | file search | `maxResults` defaults to 60 (SDK schema) |
| `daemon.get_workspace_file_content` | read a file | returns `content`, `byteLength`, `encoding`, and `fingerprint` (SHA-256 of the content) |
| `daemon.write_workspace_file_content` | save an edited file | pass `baseFingerprint`. A stale fingerprint returns `-32006` "File changed since the edit started". Writing a file that does not exist fails with "Failed to stat file" |

### Terminal

| Method | Purpose | Notes |
|---|---|---|
| `daemon.create_terminal` | start a PTY in the session's `cwd` | requires `sessionId` and a client-chosen `terminalId`. Without `sessionId` it fails with "Internal error". Pass the session's `cwd`. Without it the PTY starts in the daemon's own working directory (measured on droid 0.247.0) |
| `daemon.write_terminal_data` | send keystrokes | |
| `daemon.resize_terminal` | change `cols` and `rows` | |
| `daemon.close_terminal` | stop the PTY | emits `daemon.terminal_exit` with exit code and signal |
| `daemon.list_terminals` | open terminals with a serialized screen state | use it to restore a terminal after reconnect |

Terminal output arrives as `daemon.session_notification` with `notification.type: "daemon.terminal_data"` and the raw bytes, including ANSI escapes, in `notification.data`.

### Notifications

`daemon.connection_status` arrives once after connecting. Types observed in `daemon.session_notification`: `assistant_text_delta`, `assistant_text_complete`, `thinking_text_delta`, `thinking_text_complete`, `create_message`, `tool_call`, `tool_execution_phase_changed`, `tool_progress_update`, `tool_result`, `permission_resolved`, `droid_working_state_changed`, `settings_updated`, `session_title_updated`, `session_token_usage_changed`, `mcp_status_changed`, `agent_turn_completed`, `daemon.terminal_data`, `daemon.terminal_exit`.

The SDK also defines these, not observed yet: `assistant_message_retracted`, `structured_output`, `mcp_auth_required`, `mcp_auth_completed`, `hook_execution_started`, `hook_execution_completed`, `session_unsubscribed`, and the `mission_*` family. Unknown types must render as nothing, not crash.

## Multi-client behavior

- A second connection that calls `daemon.load_session` during a turn receives the remaining notifications for that turn (measured).
- Whether a connection receives status changes for sessions it has not loaded is untested. Until it is, the machine screen polls `daemon.list_opened_sessions`.
- Sessions started in the interactive `droid` TUI are not hosted by the daemon. They appear in `daemon.list_available_sessions` but not in `daemon.list_opened_sessions` (measured). The phone can read and resume them but cannot follow a TUI turn live.

## REST API

Base URL `https://api.factory.ai`. This org has access (measured).

| Call | Behavior | Status |
|---|---|---|
| `GET /api/v0/computers` | machines with `relayClientUrl`, `providerType`, `status`, `remoteUser`, `clonedRepoDirectories` | measured |
| `GET /api/v0/sessions` | all sessions on the account, including local CLI sessions and ones run on machines that are now off | measured |
| `GET /api/v0/sessions/{id}/messages` | history for any listed session, machine on or off | measured |
| `POST /api/v0/sessions` | `{ computerId, cwd }` creates a session | measured |
| `POST /api/v0/sessions/{id}/messages` | needs `computerId` in the body or returns 404 | measured |
| `GET /api/v0/sessions/{id}?computerId=` | status. Needs the query parameter for computer sessions | measured |

The REST API has no streaming endpoint and no way to answer a permission prompt. The app uses it for the offline inbox, history, the machine list, and waking computers.

## Measured latency

Relay numbers are request-to-response round trips from the captured frames (`frames-relay*.jsonl`). The phone and both machines were on the same home connection, so a mobile network will add to them.

| Step | Local daemon | Relay to BYOM | Relay to managed |
|---|---|---|---|
| `relay.auth_ok` after socket open | n/a | 1.4 s | 1.5 to 1.8 s |
| `daemon.authenticate` | 0.41 to 0.47 s | 2.5 s | 2.9 s |
| `daemon.list_available_sessions` | not captured | 0.55 s | 0.68 s |
| `daemon.add_user_message` | 2 to 7 ms | 0.49 s | 0.28 s |
| `daemon.interrupt_session` | not captured | 0.50 s | 0.28 s |
| `daemon.initialize_session` | 0.57 s | not captured | not captured |
| Git, file, and terminal calls | 1 to 66 ms | not captured | not captured |

A cold relay connection takes about 4 s before the first useful call. The app should keep one socket per machine open while in the foreground and show cached data during the handshake.

Model time dominates a turn. With `glm-5.3-flash`, a turn with one file write and one AskUser took 8.8 s.

## UI reference

Source: Factory Desktop 0.191.0. The full extraction is in `docs/UI-REFERENCE.md`, with character offsets into the bundle. I spot-checked 20 of its claims against the bundle (tokens, copy, motion curve, terminal options) and all matched. Desktop ships two design systems behind a flag. anDroid copies the newer one, "Core UI v2", which the session view, the composer, and the command palette use.

### Design tokens

These map one to one into a Compose `FactoryTheme`. Light and dark follow the system setting.

| Token | Light | Dark |
|---|---|---|
| page | #ffffff | #060505 |
| surface | #fcfafa | #0c0b0a |
| surface raised | #faf8f7 | #100e0d |
| hover / pressed | #f4f1ef | #151311 |
| selected | #e9e4e1 | #26211f |
| border outer / inner / strong | #f4f1ef / #b5ada7 / #998f89 | #1d1a18 / #2e2926 / #564e4a |
| text primary / secondary / tertiary | #1d1a18 / #564e4a / #998f89 | #fdfcfb / #b5ada7 / #80756f |
| accent fill / hover / active | #ff5a00 / #d94d00 / #b34000 | same |
| accent text / dim background | #b34000 / #fff3ed | #ffa675 / #210b00 |
| text on accent | #000000 | #000000 |
| success fill / text | #4f8f41 / #3b6f32 | #4f8f41 / #6fae5d |
| warning fill / text | #ee9611 / #93570a | #ee9611 / #f7a828 |
| error fill / text | #d72d17 / #a91f10 | #d72d17 / #f0442e |
| code background | #f7f5f3 | #151311 |
| modal shadow | 0 8 12 at 14% black | 0 8 12 at 50% black |

Shape and spacing come straight from desktop: radius 2dp for controls and 4dp for surfaces, 1dp borders, spacing steps 2, 4, 6, 8, 10, 12, 16, 20, 24. The only shadows are on menus and sheets.

Type is Geist and Geist Mono at weights 300, 400, and 500 only. Desktop sizes are tuned for a mouse at arm's length, so anDroid scales them up for a phone in hand:

| Role | Desktop | anDroid |
|---|---|---|
| Chat body | 13px, line height 1.725 | 15sp, line height 1.6 |
| UI text, buttons | 12px | 14sp |
| Tool rows, code, terminal | 11px mono, line height 1.55 | 12sp mono, line height 1.55 |
| Section labels | 11px mono uppercase, weight 500 | 11sp mono uppercase, weight 500 |

Visual control heights stay 32 to 40dp. Touch targets are padded to 48dp.

Appearance presets from desktop (Factory, Midnight, OLED, GitHub, Catppuccin, Dracula, Nord, Solarized, and 13 more) are five colors each. anDroid ships them in Settings, because they are just data. The default is Midnight, which equals the raw v2 tokens above.

### Motion

| Use | Value |
|---|---|
| Hover, press, color changes | 100ms ease-out |
| Tool card expand / collapse | 280ms / 200ms on `cubic-bezier(0.22, 1, 0.36, 1)`. Children enter from 8dp lower at 98.5% scale |
| Sheets and panels | 220ms on `cubic-bezier(0.16, 1, 0.3, 1)` |
| Dialog scrim | in 162ms ease-out, out 126ms ease-in |
| Running tool label | text shimmer sweep, 2s linear loop |
| Spinner | Braille frames `⠋⠙⠹⠸⠼⠴⠦⠧⠇⠏`, 80ms per frame |
| Streaming text | 200ms fade-in for the placeholder, then deltas append with no animation |

When the system animator scale is 0 (Android's "Remove animations"), every duration becomes 0, as desktop does for Reduce motion.

### Screens

Desktop's sidebar plus right pane does not fit a phone. anDroid keeps the same pieces and stacks them.

| anDroid screen | Desktop source | Contents |
|---|---|---|
| **Home** | sidebar | Inbox count at the top. Then machines, each with an online dot, kind badge (desktop's "Local" / "Droid Computer"), and a wake action when a managed one is paused. REST `status` is only `provisioning`, `active`, or `error`, so paused shows up as relay close code 4000. Then sessions grouped by desktop's age buckets ("Last 24 hours", "1–3 days ago", ...) with desktop's statuses: Working, Waiting for you, Unread, Idle. An orange dot marks Waiting and Unread. A floating New session button |
| **Inbox** | `/inbox` | Every pending permission and AskUser across all machines, answerable in place |
| **New session** | `/sessions/new` | Machine picker ("Local" becomes the list of BYOM machines, then "Droid Computers"), working directory (repo dirs for managed, recent `cwd`s for BYOM), branch choice, composer with placeholder "What would you like to work on?", model, reasoning, and autonomy controls. Loading copy "Initializing Session" |
| **Session** | `/sessions/$id` | Top bar: title (an empty session shows its folder name, the last segment of its path, even one named "untitled", until it has a title or a message with text; "Generating title..." while a title is pending after that), working state, overflow menu with Rename, Fork, Archive, Copy Session ID, Copy Working Directory, Session details. Below it, a tab row: **Chat**, **Changes**, **Files**, **Terminal**. Plan (the todo list) is a collapsible strip above the composer, as on desktop |
| **Session details** | Session details dialog | Session ID, machine, directory, daemon version, model, context usage |
| **All sessions** | `/sessions/all` | REST-backed list across machines, with search via `daemon.search_sessions` when the machine is online and REST otherwise. Filters: Machine, Status |
| **Settings** | `/settings` | Account and sign-out, machines and connection modes, appearance presets, notifications and sounds, session defaults (model, reasoning, autonomy) |
| **Missions** | Mission Control | Opened from the "Missions" button beside Projects on Home. Desktop's Missions v1. Desktop's filters All, Running (every state but Paused and Completed), Paused, Completed, each with its count ("All (3)"); rows with title, state chip, repository, machine, feature progress, and age, from `daemon.list_available_sessions` with `includeMissionMetadata` and the filter `{missionSessions: true, missionVersion: "v1"}`. A row is an orchestrator: `decompSessionType: "orchestrator"`, a `mission-session` tag with `metadata.role: "orchestrator"`, or untagged with mission metadata. Workers (`role: "worker"` wins over orchestrator), chats forked from a mission, other sessions, and archived ones are left out. Titles decode HTML entities ("&amp;" reads "&"). Empty copy "No missions yet" (or "No running/paused/completed missions"). Opening Mission Control starts at the top of the list, the newest mission, instead of the last scroll offset, as does picking another filter; rotation and Back from a mission keep the place. A list sitting at its top stays there when a newer mission is listed. Rows show as each machine answers, but the empty copy waits until every Ready machine has answered once. New Mission takes a name, goal, machine, and folder, runs `daemon.inspect_mission_readiness` ("Repository not agent-ready" with desktop's full warning for `low_score`, `no_report`, `no_remote`, `no_git`; "Send /readiness-report in a Git project" for the first two; "Read about agent readiness" opens docs.factory.ai; "Proceed anyway" acknowledges), then `initialize_session` in `mission` mode with `decompSessionType: "orchestrator"` and the tag `{name: "mission-session", metadata: {role: "orchestrator", missionId}}`, with a client-made id, and sends the goal. If the session comes back in another mode, the droid does not support missions, and the form says "The machine started a plain session instead of a mission. Its droid may not support missions yet." Folder suggestions leave out `/tmp`, `/private/tmp`, `/var/folders`, anything under `.factory`, and hidden folders directly in a home directory, and the chosen folder is not listed again under the field. New Mission and New session check their machine's suggestions with `daemon.validate_working_directory` and drop any it reports missing ("Directory not found" only; a folder it cannot read stays), asking again on each opening; an auto-filled folder that drops out moves to the next suggestion, a typed one stays, and a failed check changes nothing. A folder the daemon answers "Directory not found" for fails with "<folder> is not on this machine. Choose another folder." (in New session the error clears once another folder or machine is chosen, or the sheet closes), before `initialize_session` when the readiness check finds it gone. If the goal fails to send, Start again resends it to the same orchestrator unless the name, machine, or folder changed. Back and the scrim keep a started draft for the next opening; Cancel, a started mission, or closing a blank form clear it. Dismissing it while a mission starts lists that mission without opening it, and Mission Control starts at the top again so the new mission shows. Detail: title (the mission's title, else the session's, which starts as the name typed in New Mission; a listed row's "Mission" placeholder never replaces a known name), state chip, "Active time: 35m" (desktop's sum of run intervals from `mission_run_started`/`resumed` to `mission_paused`, an open run counting to now while Initializing, Running, or OrchestratorTurn; else the snapshot's `elapsedMs`; with neither, the header leaves the line out instead of desktop's "—"), "n/m features", Pause (`interrupt_session`) or Resume (desktop's "[resume the mission]"), which shows a disabled "Resuming" button and chip until the state or log moves on, or "Could not resume the mission." with the reason. An orchestrator's folder (the snapshot's `workingDirectory`, else the session cwd) is checked on each connection and again on each Resume; if its machine reports it missing, the detail says "This mission's folder is gone, so it cannot resume: <folder>" and Resume answers "Could not resume the mission." without sending, since the orchestrator dies on its first tool call there (measured: `posix_spawn '/bin/bash'` ENOENT, exit code 1). If the orchestrator's `load_session` answers -32004 "Session not found", the detail says "This mission's session is gone from its machine, so it cannot resume." and offers neither Pause nor Resume, and the Mission settings sheet stops reading and shows "Could not load this mission's settings." with the reason in place of the settings. A retried load that lands, or fails another way, clears this. A read refused with "No active session found for ID" decides nothing, since a session whose load has not landed is refused the same way, so it is sent again every 2 s until the load answers. Tabs **Chat**, **Features** (grouped by milestone), **Log**, **Workers** ("Worker #N" or "Validator #N", Running, Done, or Failed in the error color ("Failed, exit N" for a nonzero exit, a failed or unsuccessful log entry, or a `failureReason`), with the reason below ("Ran out of usage", "Exited without a handoff", or the log's reason), done from its log entry when it has no worker state, desktop's "Needs your approval" for a pending permission, else "Has questions for you" for a pending AskUser, since the opened sessions list counts requests rather than questions; tap opens the worker's chat). The snapshot comes from `load_session` and follows mission events. An orchestrator's mode chip reads "Mission Mode" (filled) and does not open the mode sheet, as desktop locks a mission session in Mission mode once it has started. Desktop's mode menu also lists Mission Mode on a normal session and switches it in place (`interactionMode: "mission"` plus an orchestrator tag); anDroid instead offers "Start a mission" there, which opens New Mission with the session's machine and folder filled in. A running worker row has **Stop worker**, which asks "Stop this worker?" with "It shows as failed and the mission pauses. Resume the mission to let the orchestrator decide what to do next." and the buttons Stop worker and Cancel, then sends `kill_worker_session`. The row reads "Stopping" until its `worker_failed` entry arrives, a row still running 10 s after an accepted stop offers Stop worker again, and a refused or unsent stop says "Could not stop the worker." with the reason while the row stays running. Done and failed rows have no stop. The header's **Mission settings** opens a sheet with Worker model, Worker reasoning level, Validator model, Validator reasoning level, and desktop's Skip scrutiny ("Skip the scrutiny validation phase at milestone boundaries.") and Skip user testing ("Skip the user testing validation phase at milestone boundaries."). It shows the session's values from the `settings_updated` echo, and the user's `get_default_settings` values until the echo lands. Reconnecting or opening the mission before its proposal is accepted keeps the session's values, including ones set on another client, and a change made while it loads goes out once the load's put back is answered, so the change wins. If the put back cannot land, the sheet shows the user's defaults the session fell back to and says "Could not restore this mission's settings, so it runs on your defaults." with the reason, until a later change or put back lands. A refused change leaves the notice up. A model's levels are its `supportedReasoningEfforts`, and picking a model whose levels lack the current one also sends that model's default. Each change shows at once and goes out as `update_session_settings` with only the changed fields of `missionSettings`, in tap order; a refusal restores the old value and says "Could not change the mission settings." with the reason. The list follows `nextCursor`, past empty pages, until `hasMore` is false or the cursor stops moving older. Not in v1: handoffs, and switching a session into Mission mode in place |

On tablets and foldables wider than 840dp, Home becomes a 320dp left pane and the session tabs become a right pane, matching desktop. The chat column caps at 768dp.

Desktop features not in anDroid v1: Software Factory, Automations, Customize (skills, plugins, MCP setup), Review, the in-app Browser, Side chat, the Agents tab, org and admin settings, and analytics. All of them need either screens that do not fit a phone or methods not probed.

### Chat components

| Component | Behavior, with desktop copy |
|---|---|
| User message | Bubble on the selected color with a 1dp border, full markdown. Long press: "Copy message", "Rewind conversation to this message" (`daemon.get_rewind_info`, `daemon.execute_rewind`, not probed). Desktop's hidden tags are cut from user text with everything between them: `system-reminder`, `system-notification`, `remote-delegation-instructions`, `user-delegation-instructions`, `slack-thread`, and `slack-image-manifest`. A tag with no closing tag stays as typed. A text block left blank is dropped, and a message left with no text shows no row. On droid 0.243 the droid stores an image's path on the machine in a `system-reminder` beside the typed text, and a `/greet Bob` project command as its expanded prompt in a `system-notification` followed by a user-only "/greet is running" (measured) |
| Assistant message | Markdown with no bubble. Code blocks in mono on the code background, syntax highlighted, with a copy button |
| Thinking | Collapsed row. "Thinking" with shimmer while streaming, then "Thought for 12s". Desktop's 92 rotating phrases are included, with a setting to turn them off |
| Tool row | 34dp min row: lucide icon, verb in secondary text, arguments in tertiary text, status at the end. Tap expands to output, max 300dp tall. Desktop verbs: "Grepped for", "Searched files for", "Listed content of", "Searched the web for". Runs of Read, Grep, Glob, and LS collapse into "Explored N files" or "Explored N searches". Tabular numbers so live counts do not jitter |
| Edit, MultiEdit, Create, ApplyPatch | `+N -M` beside the path; expanding the row shows the inline diff |
| Execute | Command as header, output with "Time elapsed", "Copy contents". Placeholder "Output will appear here once you approve" while waiting |
| Approvals and AskUser | Both take the composer's input segment; Send and the mic hide, while the status line ("Waiting for your input…"), the chips, and Stop stay. A permission shows desktop's pending-tools panel, then the daemon's `options` as a numbered list (number, then label, wrapping when long). Desktop shows the label as sent; here a blank or missing label falls back to a name from the option's value, such as "Proceed always", so no row is empty. Row 1 starts highlighted with the selected fill; tap picks, and a hardware keyboard moves the highlight with Up and Down and picks with Enter. The list locks once an answer is sent. `proceed_edit` is left out ("Editing the plan is only available on desktop."), and Cancel stands in when no option is left. Panel: "Approval {n} of {total}" on the right once 2 or more requests queue; one row per tool use, with a `script` confirmation's `details.calls[]` spread into a row each. A row is a 12dp accent `terminal` icon, the title (`input.summary` for Execute, else the tool's display name), then "Low Risk", "Medium Risk", or "High Risk" from `details.impactLevel`, falling back to `input.riskLevel` (secondary, warning, error), " • ", and the command or path in mono. The command wraps to 3 lines; a tap shows it all with `riskLevelReason` below, since phones have no hover. `droid_shield_violation` titles the row "Droid-Shield approval required" in warning, with "Show Droid-Shield details" / "Hide Droid-Shield details" for `details.reason`. Spec plans (`details.plan`) and mission proposals (`propose_mission`, `details.proposal`) render as markdown in the panel; a proposal's row is titled with `details.title`, else desktop's "Propose Mission". `start_mission_run` is desktop's "Start Mission Run", with "{n} other mission(s) running on this computer" in warning when `runningMissionCount` is above 0. `recommend_mission` is "Recommend Mission" with `details.reason` as plain text under it, as desktop shows it. AskUser goes one question at a time: topic tabs joined by "→" when there are several (tap to switch, the active one in accent), the question, "Select all that apply" for multi-select, then numbered borderless rows (2dp radius, selected fill when picked, a 14dp checkbox for multi-select) and a last row "Or type your own answer…". A single-select pick answers at once and moves to the next unanswered question, or sends once all are answered. The primary button reads "Next question" while others are open, else "Submit", and stays dim until something is checked or typed. Answers join the checked options in their order, then the trimmed text, with ", ". Drafts stay per question across tabs and rotation. Cancel opens desktop's "Exit AskUser?" dialog, as a sheet, with "What would you like to do?" and the buttons "Cancel (Stay)" and "Abort Message". Stay, Back, and the scrim close only the dialog, and the question keeps its picks and drafts. Abort sends `{answers: [], cancelled: true}`, and the daemon ends the turn with "Tool execution cancelled by user" (measured). Going offline closes the dialog, and it stays closed after the reconnect. While the session is not Ready, "Offline. Reconnect to answer." shows and the rows lock. No asker line: on droid 0.244 a Task subagent cannot call AskUser, even a droid that lists it in `tools` ("Tool AskUser is registered but is not available for the active model or session"), and a mission worker has no AskUser tool at all, even when its feature and skill require the call (`ToolSearch` answers "Not found: AskUser"), so no question from another session reaches the phone (measured). Not in v1: desktop's "Restart AskUser" button, digit shortcuts |
| Spec approval | Plan rendered as markdown, then desktop's bar in place of the numbered list: **Approve Spec** and **Keep iterating**, right-aligned. Keep iterating sends `cancel`. Approve Spec opens "Proceed with Spec" with an "Autonomy level" radio list, Auto (Off), (Low), (Medium), (High), mapping to `proceed_once` and `proceed_auto_run_low/medium/high`, then Cancel and Confirm. Desktop limits the levels to the session's maximum autonomy; here only the levels whose value is in the request's `options` show, so the phone never sends a value the daemon did not offer. Medium starts picked, or the first level when Medium is not offered. A spec request with none of those values keeps the numbered list. A Script holding an ExitSpecMode call gets the bar too. Desktop 0.202.0 adds **Continue in**: "This chat" ("Keep the current conversation") or "New chat" ("Start fresh with only the approved spec", then "(N% context savings)" from `details.contextSavingsPercent`), shown when `details.supportsClientStartedHandoff` is true and the options hold a `proceed_new_session[_low/_medium/_high]` value. droid 0.249.0 sets the flag and offers all four (measured live). New chat sends that value with `clientStartsHandoffSession: true` and a fresh `specHandoffId`, and the title reads "Proceed with Spec in a new chat". The levels follow what is offered in the place picked. "Starting new chat…" shows above the composer until the daemon sends `spec_handoff_session_created` (`newSessionId`, `initialPrompt`, `specHandoffId`) on the old session. With the phone's id, the phone closes the old chat, loads the new session, sends `initialPrompt` once it is Ready, and opens it, as desktop does. If the new session fails to load, `initialPrompt` goes into its composer instead, so it can be sent after a retry; with another id it only opens it. The app, not the chat screen, waits for the notification, so a handoff the phone asked for still finishes when the old chat was left or was reloading after a reconnect when it came: the new session gets `initialPrompt` and waits in the session list, and the app opens it only when the old chat is on screen. The chat offers New chat; the mission screen's embedded chat does not. Inline comments on the spec are not in v1 |
| Plan strip | The latest TodoWrite call that did not fail is the session's plan, since TodoWrite sends the whole list each time; it comes from live `tool_call`s and from `load_session`'s transcript. droid 0.249.0 sends `todos` as one string with a line per step, such as `1. [in_progress] Read`, and the phone reads it as the daemon does: a `[pending]`, `[in_progress]`, `[completed]`, `[x]`, or `[ ]` marker sets the status, a line without one is pending, and a JSON array of steps or of lines also works. Each call's first `tool_call` carries an empty input, so a `tool_call` without `todos` keeps the list its call already had. When the loaded messages hold no TodoWrite that did not fail and the session has older messages, the phone reads back from the oldest loaded message through `daemon.get_session_messages`, newest first, up to 1,000 messages, for the latest one. A reload keeps the plan it knew unless that read finds another. A bordered strip above the queued messages and the composer shows it while any step is open, or while a turn runs so the last tick shows. It hides while a permission or AskUser question waits, so the approval controls keep their room on a short screen. Collapsed (the default), one 48dp row: `list` icon, the step in progress (else the first open one, else the last), "{done}/{total}" in mono, and a chevron. A tap lists every step under "Plan", up to 200dp, then scrolls: `✓` and struck-through tertiary text for completed, an accent `●` for in progress, `○` for pending. A screen reader reads each step as one item, its text and then "Completed", "In progress", or "Pending", and skips the mark. Desktop draws its list inside the composer; its exact layout is not extracted |
| Queued messages | "Queued messages" strip above the composer with "Remove from queue" and "Edit message" |
| Interrupted | `⎿ Interrupted` in tertiary text |
| Composer | Desktop's stacked bordered segments (1dp border, 4dp radius): a status line, the input, and a controls row. The input grows to 250dp, then scrolls. Placeholders: "What would you like to work on?", "Type your message…", "Send follow-up" while working, "Waiting for session…", "Select an option…" with a pending permission, "Respond to the questionnaire above…". The status line shows "Droid is thinking…", "Droid is streaming…", "Waiting for your input…", or "Compressing history…", then desktop's rotating phrases (92 ponders, 10 responds, 77 waits) every 10 s with a 400ms fade, and "{n} message(s) queued" on the right. Send is a 24dp accent square with `chevron-up`; it dims to 50% and reads out why (empty, not ready, pending permission or question). Stop is a 24dp `#342f2d` square with an 8dp inner square, "Stop agent". Controls: the model chip (short name; tap opens the model sheet) with the reasoning meter (6x11dp bars, 2dp gap; tap cycles `supportedReasoningEfforts`, none first when offered; "Reasoning Level: High"), the Autonomy chip with 0 to 3 bars (bars cycle `availableAutonomyLevels`; the label opens a sheet with desktop's descriptions), the mode chip ("Normal Mode" or "Spec Mode" via `interactionMode` `auto`/`spec`, Spec filled with the inverted surface; tap opens the mode sheet with an accent check), "MCP (N)" with a status dot once `mcp_status_changed` arrives (read-only server list), "Skills (N)" from `daemon.list_skills` (desktop's button: plain "Skills" when there are none, muted and inert until the list answers), and a mic that hands off to the system recognizer. The chips wrap onto a second line instead of scrolling, so none is hidden on a phone. The Skills sheet is read-only: a tap on a skill opens its details under it, as desktop's browser does (full description, location such as "Project" or "Built-in", file path, then the skill's `content` as markdown or "No detailed documentation available for this skill."). When any skill is "Model only", a caption says "Droid uses Model only skills on its own. You cannot run them as a command.", since desktop leaves those skills out of its slash commands. Until `load_session` answers, the model and autonomy chips show desktop's loading state at their usual size: a blank label and three muted bars ("Loading session settings"). `list_models` goes out alongside `load_session`, so the model's name is there when the settings arrive. Settings changes show at once and go out in tap order; a refusal restores the old value. The model chip shows the model's short name from `list_models`; a model missing from the list shows its id, with a custom model's `custom:` prefix dropped as on desktop. Model sheet: "Search Models" (every word, letters and digits only, against name, short name, id, and variant badge; it stays pinned above the list, which scrolls on its own), a router's variant badge in parentheses after its name, then Factory routers and desktop's favorites, provider groups (Anthropic, OpenAI, Google, xAI, Droid Core, Other), "Custom models", then desktop's "Legacy" group; the current model is marked, cannot be re-picked, and scrolls into view. A row shows desktop's "NEW" badge (accent text on a 12% accent fill) when `isNew` is true, and on the right its `tokenMultiplier` with `promoLabel`, as desktop writes it ("2x", "0.8x 50% off"), "Dynamic" for a router, or a small "Custom" tag (our copy) for a custom model, since `list_models` sends custom models without a `tokenMultiplier` (measured on droid 0.243). A model is legacy when a newer generation of its family is in the list with a multiplier of at most 5, desktop's limit, and that newest such generation replaces it. The families come from desktop's table, newest generation first, with Fast Mode variants sharing their generation's place; `anDroid-ref/spikes/legacy-table.mjs` regenerates `chat/LegacyModels.kt` from a desktop bundle. The Legacy group lists legacy models that are not among the top models, collapsed under "Show legacy models (N)" ("Hide legacy models" when open), and open when the current model is in it; search still finds them. Picking a legacy model that is not the current one and not in `legacyModelOverrides` asks first with desktop's copy, "This model is no longer the latest version" and "{name} has been superseded by a newer version. You can keep using it, or switch now to get the latest improvements.", in place of the list, since a sheet cannot hold a dialog that screenshots capture. "Keep using legacy" picks it and sends `acknowledgeLegacyModelId` to `daemon.update_session_defaults`, so neither the phone nor desktop asks again; a refused acknowledgement only means the next pick asks again. "Switch to latest ({replacement})" picks the replacement, and Cancel (our copy) or Back returns to the list and keeps the current model. Names are `shortDisplayName`, as desktop's dialog uses ("Opus 5" and "Opus 5.5" on droid 0.243). A `/` at the very start of the draft, with the cursor still in that first word, opens desktop's command menu above the composer: "Built-in commands" (`compress`, its alias `compact`, `context`, `rename`, and `fork`, with desktop's descriptions), "Custom commands" from `daemon.list_commands` ("{description} • {argumentHint}" when it has a hint), and "Skills" from `daemon.list_skills`, leaving out skills with `enabled` or `userInvocable` false. As on desktop, a command or skill named like a built-in is left out, and so is a skill named like a custom command. A name that starts with the query sorts before one that only contains it. "Loading commands..." shows above the built-ins until `list_commands` answers, and "No commands found" when nothing matches. The `/` and `@` menus scroll back to their first row when the query changes, share one row shape (12dp side padding, 6dp vertical padding, at least 48dp tall), and hide "No messages yet" while one is open. A `/` later in the text opens nothing. A pick replaces the token with `/name ` and keeps the keyboard open. `list_commands` loads once per session, and a refusal leaves only the built-ins and skills; `list_skills` still loads on every connection. On send, `/compress [instructions]` or `/compact` calls `daemon.compact_session` with the instructions as `customInstructions`; the session keeps its id, the status line reads "Compressing history…" until it answers, and then "Compressed {n} messages." shows above the composer (our copy, since desktop shows nothing). A second `/compress` stays in the draft until the first has answered and its count has shown. `/context` opens the Context usage sheet. `/rename <title>` calls `daemon.rename_session`; with no title it shows "Add a title, for example /rename My Title" and sends nothing. `/fork` calls `daemon.fork_session` and opens the new session, from a mission's chat too. Everything else, custom commands and skills included, goes out as plain text, since the machine expands them itself. A refused command shows its reason in the transcript. An `@` at the start of the draft or after whitespace, with the cursor in that word, opens a file list above the composer. A bare `@` shows the first 20 paths from `daemon.list_files`. Anything after it calls `daemon.search_files` with `maxResults` 20, 150 ms after the last keystroke, and an answer to an older query is dropped. Paths are relative to the session folder, and folders come back with a trailing `/` and list too (measured on droid 0.244.0). "Searching files" shows while a search runs, and "No files found" when nothing matches. An `@` inside a word, as in `me@example.com`, opens nothing, and a leading `/` token keeps its own menu. A pick replaces the token with `@path ` in plain text. The machine tags the file and reads it into the turn itself (measured: `llm_only` reminders "User tagged file" and "Contents of"). Attach: "Attach file" in the controls row opens two rows, "Photos" for the system photo picker (up to 10) and "Files" for the document picker (PDF and plain text). A message holds at most 10 attachments, and at most 12 MiB of them as sent, since droid 0.244 drops a WebSocket frame of 16 MiB or more along with the connection (measured); a file past that budget is skipped as over the message limit. A photo is re-encoded as JPEG at quality 85 with its long edge at most 2048 px, since the daemon compresses it again to 1024 px, and goes out in `images`. A PDF goes out as base64 and a text file as text in `files`, each with its name. A file over 5 MB or of another type is skipped, and so is one past the message limit or past the tenth. A line under the strip names the file and the limit (our copy, since desktop's "Skipped: {n} too large" names neither): "Skipped {name}, unsupported format", "Skipped {name}, over 5 MB", "Skipped {name}, over the 12 MB message limit", or "Skipped {name}, over the limit of 10". When several are skipped it names the first and counts the rest, as in "Skipped {name}, over 5 MB, and {n} more". A long name is cut in the middle. The line clears when an attachment is added or removed and when the message is sent; a refused send brings it back with its attachments. The strip above the input shows "{n} attached" (our copy), then numbered thumbnails ("Attached image {n}", with an x for "Remove image {n}") and name chips ("Remove file {name}"), both 56dp tall. It scrolls sideways and fades at an edge with more to see. The strip belongs to the session, so it survives rotation. With an image attached and a model whose `noImageSupport` is true, Send dims and "{model} can't read images. Remove them or pick another model." shows under the strip. With a PDF attached and a model whose `supportsPDFs` is not true, as on the daemon, Send dims the same way and "{model} can't read PDFs. Remove them or pick another model." shows under the strip. Send also dims, reading "Adding attachments" (our copy), while a pick is still being read, so a photo cannot miss its message. A message whose text and attachments would pass 15 MiB as sent, the largest frame droid 0.244 took (measured), dims Send with "Too long to send. Shorten the message or remove attachments." (our copy) and stays in the draft. Picked files are read one at a time, so a file of unknown size that turns out too large does not hold a slot. With attachments and no text, Send still shows during a turn. A refused send puts the text and the attachments back, in front of any picked since, keeping at most 10. A photo's EXIF turn or flip is applied before it is encoded. A user message shows its `image` blocks as thumbnails and its `document` blocks as file chips, "Untitled Document" when one has no name, and a block with no source shows nothing. A message queued during a turn shows its attachments in the queued strip too. Thumbnails decode off the main thread. A file whose provider gives no stream counts as an unsupported format. On droid 0.244 `skipAgentLoop` drops a message's attachments (measured), so the app never sends attachments with it. Not in v1: `imagePaths`, desktop's other slash commands, connectors in the `@` list, paths with spaces in a mention, switching into Mission mode in place (see Missions). New session uses the same model, effort, autonomy, and mode chips, seeded from `daemon.get_default_settings` and sent with `initialize_session` |
| Context usage | Bottom sheet titled "Context Usage" from `daemon.get_context_breakdown`, opened by `/context`: the model's name, desktop's "{used}/{budget} tokens ({percent}) · compaction at {budget}" with its K, M, and B rounding, one bar split by the categories above 0 tokens and then free space, a row per category and "Free Space" with "{tokens} tokens ({percent})", and desktop's footnote "Token counts reflect raw LLM tokens and not Factory Standard Credits." It reads "Loading context breakdown..." until the answer and "Failed to load context breakdown." on a refusal |

### Changes, Files, and Terminal tabs

- **Changes**: a tab beside Chat. Desktop's four diff sources (Uncommitted, Local, Committed, Branch), each with its file count and `+N -M`, then a collapsible, syntax-highlighted unified diff per file with old and new line numbers. Addition and deletion rows tint the page with 22% (light) or 16% (dark) of the success or error fill, as desktop does. Uncommitted work gets desktop's "Commit message" box, which calls `daemon.git_commit` directly. The split button offers Commit, Commit and push, Push, Create PR, Create draft PR, and View PR, in desktop's order and with its disabled copy ("No changes to commit", "Droid is currently running"). Like desktop, those actions go to the droid: a user-only `<factory-git-action>` marker with `skipAgentLoop`, which the transcript draws as a "Committing changes" row, then desktop's llm-only instructions word for word. That way the droid follows repository conventions, asks before pushing to the default branch, writes the PR title and body, and uses a PR skill when one exists. Stacked PRs are not offered yet. Hunks load only while the Changes tab is selected and the app is in front (started). Otherwise a settled turn asks `get_git_diff` with `statsOnly`, so the badge stays current without diff text, and coming back to the tab loads one full diff. A rotation keeps the tab shown, so it sends no extra full diff.
- **Files**: tree from `daemon.list_files`, search from `daemon.search_files`, a syntax-highlighted viewer with line numbers, and an edit mode that saves with `baseFingerprint`. A conflict (`-32006`) shows "File changed since the edit started" with Reload and Overwrite.
- **Terminal**: desktop's 50,000-line scrollback and its ANSI palettes for light and dark, on the page color. Tabs with "Create new terminal" and "(exited)". An extra key row above the keyboard: Esc, Tab, Ctrl, arrows, and `|`, `~`, `/`. Ctrl applies to the next key only, and the arrows repeat while held (400ms, then every 50ms) until the finger lifts or the key locks. Pinch changes the font size. The emulator core is Termux's `terminal-emulator` and `terminal-view` (Apache 2.0), copied into the `:terminal` module with the local PTY replaced by a `RemoteIO` (see `terminal/README.md`). A PTY is created in the session's folder at the view's size when its tab first lays out. A terminal opened before the session has loaded waits for the load, then starts, instead of failing. After a reconnect each running terminal is redrawn from `daemon.list_terminals`' `state.serialized`, and one missing from that list shows as exited. The redraw takes the answer's place among the output, so output sent after the answer shows on top of the redrawn screen. A terminal closed while offline is closed on the machine at the reconnect. A running terminal whose screen fails to load stays open and loads it on the next connection, since only the daemon's list can say a terminal ended. While the session is offline, "Offline. Reconnect to type." shows above the extra keys and they lock. Keys typed then are not sent, even after the reconnect, since the screen they answered may have changed. The cursor does not blink, since Termux's view has no blink. OSC 52 is ignored, so a program in the terminal cannot set the phone's clipboard. Copying a selection still works.

### Notifications and sounds

- `SessionsService`, a foreground service (`specialUse`), holds the machine connections open in the background while any session works or waits, or a request is pending. Android refuses to start one from the background, so it starts while the app is in front and work is running. A message, git action, mission start, mission Resume, or `/compress` sent from the phone counts as work from the moment the user sends it, before any folder or readiness check, before the session list (polled every 15 s) shows the turn, and for 60 s after, so leaving the app right after sending keeps the connections. It stops 30 s after the last session goes idle, so a turn that ends and a reply that follows share one service. Its ongoing notification reads "{N} sessions working" and "{N} waiting for you".
- Whether a connection gets requests for a session it never loaded is untested, and `daemon.load_session` re-sends a pending one (measured). So a session that `list_opened_sessions` reports waiting while the app is in the background, with no request on the phone, is loaded once, and its request becomes a notification. That chat closes again once the session stops waiting, the app comes back, or the user signs out, unless the screen opened the session meanwhile, so a background load leaves nothing running.
- "Droid needs input" with the session title and the first tool ("Execute: rm -rf build (+1 more)") in the body, posted only while the app is in the background, one per request. **Deny** sends `cancel`. **Approve** sends `proceed_once` and never a broader option. It is left out for requests that must be read first: spec approval, mission proposals, recommendations and runs, and Droid Shield findings, also inside a Script. Each button carries its machine and request id, so a button left over from an answered request sends nothing. AskUser opens the app. A request answered anywhere else, or on return to the app, clears its notification.
- "Droid finished" with the session title, for a turn this phone saw last at least 60 s. Shorter turns are left out, since a notification for every quick reply is noise.
- Tapping a notification opens its session.
- The app asks for the notification permission once, the first time a signed-in Home shows. Refused, the app works and stays silent in the background.
- Sounds are desktop's defaults: "Droid needs input" plays its "Acknowledge tone" (`fx-ack01`) and "Droid finished" its "Soft chime" (`fx-ok01`), copied from Factory Desktop 0.191.0 and re-encoded to Ogg Vorbis in `res/raw`. A channel keeps the sound it was made with, so a change in Android settings wins.

### Libraries

| Need | Choice | Status |
|---|---|---|
| WebSocket, REST | OkHttp, kotlinx.serialization | standard |
| Markdown | `org.commonmark` 0.30 with the GFM tables, strikethrough, autolink, and task list extensions, plus a `$math$` inline parser, drawn by our own Compose renderer with desktop's spacing | parser is plain Java and fast on long messages. The renderer keeps desktop's sizes in ratio to the 15sp body |
| Math | `ru.noties:jlatexmath-android` 0.2.0, native TeX layout to a Drawable. Inline math is inline text content at KaTeX's 1.21em | desktop uses KaTeX. A formula that does not parse shows its source in the error color, as KaTeX does with `throwOnError: false` |
| Mermaid | mermaid 11 bundled in assets, drawn in a WebView with desktop's palette and theme variables. JavaScript only runs the bundled page and every other URL is refused. Tap opens a zoomable full-screen viewer | a fence shows as code while it streams or when it does not parse |
| Code and diff highlighting | `dev.snipme:highlights` 1.0.0 (Kotlin, regex-based; 1.1.0 ships Java 21 bytecode, which the JDK 17 test runner cannot load). Desktop's Core UI v2 palette: keywords accent, strings and functions success, numbers warning, comments tertiary. 121 KB jar before R8 shrinking, and its only dependencies are kotlinx-coroutines and kotlinx-serialization, which the app already uses. 17 languages: C, C++, C#, CoffeeScript, Dart, Go, Java, JavaScript, Kotlin, Perl, PHP, Python, Ruby, Rust, Shell, Swift, TypeScript, plus a generic fallback. JSON, YAML, HTML, CSS, and Markdown fall back to the generic one. Highlight only blocks on screen, off the main thread, and skip files over 2,000 lines | size measured. Speed on a phone not measured (no JVM on this machine). Prism4j 2.0.0 is smaller (28 KB core) but generates Java grammars at build time through an annotation processor, so it was not chosen. Shiki, which desktop uses, needs a JS engine |
| Icons | lucide SVGs converted to vector drawables (ISC license) | same icon names as desktop |
| Fonts | Geist and Geist Mono (OFL 1.1) | check license file before shipping |
| Terminal | Termux `terminal-emulator` and `terminal-view`, copied into `:terminal` and driven by `RemoteIO` | built, unit tested against a scripted daemon |
| Storage | DataStore for settings, the Android Keystore for the API key or tokens | standard |
