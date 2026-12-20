# State machines in anDroid

This file lists every piece of lifecycle state in the app and says how it is modelled. Read it before you change stateful code, and update the row when you change a machine.

A machine is **explicit** when one sealed type or enum holds the state and one place moves it. It is **implicit** when several booleans, nullable fields, jobs, or counters must agree with each other.

Known gaps live in GitHub issues, not here, so this file stays true as they are fixed.

## How reconnects work

One fact causes bugs in more than one machine, so it comes first.

A `DaemonConnection` reconnects its own socket. After a drop, `ConnectionReducer` moves Ready, Backoff, Connecting, Ready on the same object. Entering Ready creates a fresh `ReadyStretch` on `DaemonConnection.readyStretch`, and leaving Ready cancels that stretch's scope synchronously and clears `readyStretch` to null. `MachinesRepository.readyConnections` exposes `StateFlow<Map<String, ReadyStretch>>`, so every reconnect produces a distinct `ReadyStretch` even if a collector conflates the offline state.

Stretch-bound work runs inside `stretch.whileActive { ... }` and calls RPCs through `stretch.call(...)` / `stretch.callMarked(...)`, which fail immediately once the stretch ends instead of leaking onto a later stretch.

Tests reproduce same-connection reconnects with `DaemonHarness.connect(daemon, sockets = 2)` and `daemons.follow(scope, machineId, stretch.connection)`, then `daemon.socket.close(1001, null)`.

## Connection, machines, and sign-in

| Machine | Where | Model |
|---|---|---|
| Socket and handshake | `ConnectionState`, `ConnectionReducer` in `:protocol` | Explicit. `DaemonConnection.dispatch` is the only place that moves it |
| Socket side state | `DaemonConnection` (`socket`, `generation`, `retryJob`, `handshakeJob`, `pending`) | Implicit, guarded by one lock and a generation number |
| Per-machine link | `MachinesRepository` (`jobs`, `links`, `waking`, plus watcher coroutines) | Implicit, moved from about eight places |
| Session liveness | `MachinesRepository` (`foreground`, `held`, `signedIn`, `session`) | Implicit, three setters and `sync()` on one thread |
| Sign-in | `AuthState`, `reduceAuth` | Explicit |

## Chat

| Machine | Where | Model |
|---|---|---|
| Chat status | `ChatStatus` | Explicit |
| Session load | `ChatController` (`_status`, `session`, `confirmedSettings`, `failedSends`, `retries`) | Implicit, about ten mutation sites |
| Send pipeline | `ChatController` and `SessionState` (pending bubble, `queued`, `failedSends`, unsent channel, draft) | Implicit |
| Transcript row keys | `SessionState` reducer | Loaded and sent rows take message ids. An event's row with no id of its own takes a `live-` number from `liveRows`, which counts up until a reload starts it over along with the rows that used it. Back-to-back interruptions take the newest message's id, live and loaded, since a load can start between them |
| Settings with rollback | `ChatController` (`confirmedSettings`, `pendingSettings`) | Implicit, lock guarded |
| Git action | `gitActionInFlight`, `gitActionTurn`, `session.working` | Implicit |
| Mission settings put back | `MissionSettingsTurns` | Implicit and intricate, well tested |
| Approvals | `ApprovalsBroker` | Explicit enough: one locked map |
| Rewind, compaction, new session, context sheet | `Rewind`, `Compaction`, `NewSessionState`, `ContextUsage` | Explicit |

## Session panes

| Machine | Where | Model |
|---|---|---|
| Terminal link | `TerminalController.Link` (Unloaded, Online, Offline) | Explicit. One collector moves it |
| One terminal | `DaemonTerminal` (`CreateCloseGate`, `job`) and `TerminalTab.exited` | Explicit create-vs-close gate |
| Terminal list ordering | `Listing` (Begin, Answer, End) | Explicit |
| File editor | `OpenFile` (`view`, `editing`, `saving`, `reloading`, `conflict`, `saveError`), `PendingLeave` | Implicit, about twelve mutation sites, heavily tested |
| File tree and search | `FilesController` revision counters | Partly explicit |
| Changes fetch and pull request lookup | `ChangesController` | Implicit, lock guarded |

## App shell

| Machine | Where | Model |
|---|---|---|
| Navigation and sheets | `Screen`, `NavStack`, `HomeSheets` | Explicit |
| Mission and session creation | `MissionCreator` state, sheet visibility, `missionFrom` in `MainActivity` | Implicit |
| Mission Control list | `MissionsRepository` (`lists`, `watches`, `refreshRequests`) | Implicit |
| Foreground service | `Notifier` (`running`, `sent`, grace timer) | Implicit |
| Request notifications | `Notifier` (`posted`, `finishedPosted`, `loading`) | Implicit, well tested |
| Session list retention | `SessionsRepository` (`kept`, `stored`, `watches`, `owing`) | Implicit and the most intricate here, 40 tests |
| Search | `SearchState`, `Cloud` | Explicit |
| Unread marks | `UnreadSessions.Snapshot` | Explicit |
