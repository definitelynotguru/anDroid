# State machines in anDroid

This file lists every piece of lifecycle state in the app and says how it is modelled. Read it before you change stateful code, and update the row when you change a machine.

A machine is **explicit** when one sealed type or enum holds the state and one place moves it. It is **implicit** when several booleans, nullable fields, jobs, or counters must agree with each other.

The audit of 2026-11-11 produced this list by reading the code. Only the terminal findings were reproduced with tests. Every other gap is marked as traced (the code path was followed end to end), likely, or theoretical, and none of those has a failing test yet.

## How reconnects work

One fact causes bugs in more than one machine, so it comes first.

A `DaemonConnection` reconnects its own socket. After a drop, `ConnectionReducer` moves Ready, Backoff, Connecting, Ready on the same object. `MachinesRepository.readyConnections` drops that object from its map while the socket is down and puts the same object back.

So a new `DaemonConnection` object is not the only sign of a reconnect. Code that compares connections with `===` to decide whether it reconnected misses the common case. Compare against a value that is new for each stretch of readiness, as `TerminalController.Link.Online` does.

Tests reproduce this with `DaemonHarness.connect(daemon, sockets = 2)` and a `connections` flow built from `connection.state`, then `daemon.socket.close(1001, null)`.

## Connection, machines, and sign-in

| Machine | Where | Model | Known gaps |
|---|---|---|---|
| Socket and handshake | `ConnectionState`, `ConnectionReducer` in `:protocol` | Explicit. `DaemonConnection.dispatch` is the only place that moves it | None found |
| Socket side state | `DaemonConnection` (`socket`, `generation`, `retryJob`, `handshakeJob`, `pending`) | Implicit, guarded by one lock and a generation number | Likely: no WebSocket ping is set on the `OkHttpClient`, so a path that dies without a close frame stays Ready and each call times out after 30 s |
| Per-machine link | `MachinesRepository` (`jobs`, `links`, `waking`, plus watcher coroutines) | Implicit, moved from about eight places | Traced: Auto mode settles on one endpoint and never tries the other again. Traced: `refresh()` skips a machine that has a link, so a machine that settled offline or was rejected cannot be retried by hand. Traced: Backoff does not shorten when the app returns to the front. Theoretical: `waking` can stay set if the wake job is cancelled before it starts |
| Session liveness | `MachinesRepository` (`foreground`, `held`, `signedIn`, `session`) | Implicit, three setters and `sync()` on one thread | None found |
| Sign-in | `AuthState`, `reduceAuth` | Explicit | None found |

## Chat

| Machine | Where | Model | Known gaps |
|---|---|---|---|
| Chat status | `ChatStatus` | Explicit | None found |
| Session load | `ChatController` (`_status`, `session`, `confirmedSettings`, `failedSends`, `retries`) | Implicit, about ten mutation sites | Traced: while the status is Connecting, the settings chips and Stop still take taps, and each tap adds a "not connected" row |
| Send pipeline | `ChatController` and `SessionState` (pending bubble, `queued`, `failedSends`, unsent channel, draft) | Implicit | Traced: a kept error row is appended after the newest message on every reload and is never removed, so an old failure reads as a new one |
| Transcript row keys | `SessionState` reducer | Implicit: keys come from `items.size` | Likely: an error, a retraction, then another error give two rows the same key, and the list throws on a duplicate key. Whether the daemon sends that order is not known |
| Settings with rollback | `ChatController` (`confirmedSettings`, `pendingSettings`) | Implicit, lock guarded | Sound apart from the offline taps above |
| Git action | `gitActionInFlight`, `gitActionTurn`, `session.working` | Implicit | Traced, minor: `gitActionTurn` stays set when the action fails to start, so the next ordinary turn skips the pull request cache once |
| Mission settings put back | `MissionSettingsTurns` | Implicit and intricate, well tested | None found |
| Approvals | `ApprovalsBroker` | Explicit enough: one locked map | None found |
| Rewind, compaction, new session, context sheet | `Rewind`, `Compaction`, `NewSessionState`, `ContextUsage` | Explicit | None found |

## Session panes

| Machine | Where | Model | Known gaps |
|---|---|---|---|
| Terminal link | `TerminalController.Link` (Unloaded, Online, Offline) | Explicit since this audit. One collector moves it | Fixed and tested: redraw, screen fetch retry, create, and resize after a socket that drops and comes back |
| One terminal | `DaemonTerminal` (`existing`, `created`, `stopped`, `job`) and `TerminalTab.exited` | Implicit | None found. A sealed phase would remove the flags, at the cost of a large diff |
| Terminal list ordering | `Listing` (Begin, Answer, End) | Explicit | None found |
| File editor | `OpenFile` (`view`, `editing`, `saving`, `reloading`, `conflict`, `saveError`), `PendingLeave` | Implicit, about twelve mutation sites, heavily tested | None found |
| File tree and search | `FilesController` revision counters | Partly explicit | Traced: opening the tab while offline shows a spinner with no offline note, and a failed listing has no Retry |
| Changes fetch and pull request lookup | `ChangesController` | Implicit, lock guarded | Traced: a refresh that fails after a stats-only diff arrived shows no error, because the pane reads `error` only when there is no diff |

## App shell

| Machine | Where | Model | Known gaps |
|---|---|---|---|
| Navigation and sheets | `Screen`, `NavStack`, `HomeSheets` | Explicit | None found |
| Mission and session creation | `MissionCreator` state, sheet visibility, `missionFrom` in `MainActivity` | Implicit | Traced: a start whose sheet was dismissed and then fails or is not ready shows nothing, and the next opening clears the failure unseen. `MissionCreator` is not reset on sign-out |
| Mission Control list | `MissionsRepository` (`lists`, `watches`, `refreshRequests`) | Implicit | Traced: a machine whose first poll fails shows Loading for ever. Pull to refresh has no in-progress state |
| Foreground service | `Notifier` (`running`, `sent`, grace timer) | Implicit | Theoretical: a stop followed at once by a start can leave `running` false under a live service |
| Request notifications | `Notifier` (`posted`, `finishedPosted`, `loading`) | Implicit, well tested | None found |
| Session list retention | `SessionsRepository` (`kept`, `stored`, `watches`, `owing`) | Implicit and the most intricate here, 40 tests | None found. A failed listing has no failed state |
| Search | `SearchState`, `Cloud` | Explicit | None found |
| Unread marks | `UnreadSessions.Snapshot` | Explicit | By design, a turn that ends after the process died is not marked Unread |

## What to fix next

In order of value for the user, with the size of the change:

1. Show a mission or session start that failed after its sheet was dismissed. About 20 lines in `MainActivity`.
2. Set a WebSocket ping. About 3 lines, after one measurement that the relay and the daemon answer pings.
3. Let pull to refresh retry a machine that settled offline, and reconnect at once when the app comes to the front. About 12 lines in `MachinesRepository`.
4. Give transcript error rows keys that cannot repeat. About 10 lines in `SessionState`.
5. Lock the settings chips and Stop while the session is not ready. About 15 lines in `Composer` and `ChatScreen`.
6. Show a failed refresh over an existing diff. About 10 lines in `ChangesPane`.
7. Give Mission Control a failed state with Retry. About 40 lines.
