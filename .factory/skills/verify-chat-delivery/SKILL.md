---
name: verify-chat-delivery
description: Verify chat message delivery across socket drops with the TLA+ model before changing ordinary sends, first turns, reconciliation, start-check budgets, or DaemonConnection ready stretches.
---

# Verify chat message delivery

This skill checks the chat delivery protocol in `models/ChatDelivery.tla` with TLC. Use it whenever a change touches ordinary sends, first-turn creation or recovery, delivery reconciliation, start-check budgets, credential refresh cancellation during polling, or `DaemonConnection` ready stretches.

## Sync commit

- Last confirmed in step with code at commit `a33b3a1c6c2a0c124d0e9fa8bd6b3a53e225b306`.
- Check for drift before trusting a pass. Run:

```bash
git diff a33b3a1c6c2a0c124d0e9fa8bd6b3a53e225b306 -- \
  app/src/main/kotlin/dev/parthd/android/chat/ChatController.kt \
  app/src/main/kotlin/dev/parthd/android/chat/FirstTurn.kt \
  app/src/main/kotlin/dev/parthd/android/auth/WorkOsAuth.kt \
  app/src/main/kotlin/dev/parthd/android/auth/AuthController.kt \
  protocol/src/main/kotlin/dev/parthd/protocol/DaemonConnection.kt
```

- Move the sync commit forward only after confirming that every action in `models/ChatDelivery.tla` still describes the covered Kotlin code at the new commit.

## Properties checked

1. `NoDuplicateMessage`. The daemon never holds the same user message twice. Harm prevented is double-posted prompts after a socket drop or timeout loses an `add_user_message` reply.
2. `SingleSessionNoGhost`. A first prompt creates at most one session and is never stranded in a ghost session. Harm prevented is orphaned empty sessions or duplicate sessions created on retry after a cut-off `initialize_session`.
3. `EventualDeliveryOrRetry` paired with `DeliveredMeansDaemonHasIt`. A message the user sent is eventually either confirmed delivered on the daemon or shown as needing Retry, under fair reconnects. Harm prevented is silent message loss or an infinite spinner that never offers Retry.
4. `OfflineTimeDoesNotSpendBudget`. Offline time does not spend the start-check budget. Harm prevented is premature start-check timeouts after a drop leaves the user tapping Retry unnecessarily.

## Current open finding

- Issue `#181` breaks `OfflineTimeDoesNotSpendBudget` on `a33b3a1c6c2a0c124d0e9fa8bd6b3a53e225b306`.
- `ChatDeliveryIssue181.cfg` models `WorkOsAuth.execute` reading `it.body.string()` synchronously after HTTP headers arrive (`WorkOsAuth.kt:179-180`). When the daemon socket drops during that read, `pollWhileReady` cancels `worker` (`ChatController.kt:2332`), but `coroutineScope` (`ChatController.kt:2301`) waits for `body.string()` to finish before returning. `pollDelivery` then debits `started.elapsedNow()` (`ChatController.kt:2421`), charging offline time to `remaining`.
- `scripts/verify-models.sh` asserts that `ChatDeliveryIssue181.cfg` fails on `OfflineTimeDoesNotSpendBudget` until `#181` is fixed. When `#181` is fixed in Kotlin, update `models/ChatDelivery.tla` to record the stretch end time at disconnect and change `ChatDeliveryIssue181.cfg` in `scripts/verify-models.sh` from `expect_fail` to `expect_pass`.

## One command to run

```bash
./scripts/verify-models.sh
```

The script downloads `tla2tools.jar` release `v1.7.4` with a pinned SHA-256 check, runs the current model (`ChatDelivery.cfg`, `ChatDeliveryLiveStartTimeout.cfg`, `ChatDeliveryIssue181.cfg`), and runs four past-mistake configs asserting each fails with its named property. Pass `--log-dir <path>` to keep the raw TLC output for every run.

## Reading results

Read every TLC result with the `/statechart` skill. When TLC reports a violation, `/statechart` renders the shortest counterexample path in plain words. When TLC passes, `/statechart` draws how the system moves between states.

To inspect a failure directly from the TLC trace, trace each `<ActionName ...>` header against the coverage record below:

- `Invariant NoDuplicateMessage is violated.` Check whether `UnansweredSend` was cleared before retry, skipped on a transport error, or bypassed on resend.
- `Invariant SingleSessionNoGhost is violated.` Check whether an unanswered `initialize_session` transitioned straight to `FirstTurnPhase.Failed` instead of `FirstTurnPhase.Unknown(resume = true)`, or whether retry allocated a second `sessionId`.
- `Temporal properties were violated.` Look for the `Back to state N` lasso line. That cycle shows where the client spins without reaching `Delivered`, `Failed`, `Refused`, or `Unknown(error != null)`.
- `Invariant OfflineTimeDoesNotSpendBudget is violated.` Check whether `pollDelivery` debited elapsed time across a state where the socket was already offline or on a newer `readyStretch`.

## Distinguishing a real bug from a modeling error

1. Read the failing trace actions in order and map each action to its Kotlin function in the coverage record.
2. Check whether every step in the trace is reachable in the actual Kotlin code. Pay attention to lock boundaries (`synchronized(open)`, `synchronized(settingsLock)`, `synchronized(lock)` in `DaemonConnection`), coroutine suspension points, and `isSameReadyStretch` guards.
3. If the Kotlin code really allows that step sequence, the trace is a real bug. Report it in the code's words or fix the Kotlin code if asked. Do not weaken the invariant to make TLC pass.
4. If the Kotlin code forbids one of the trace transitions (for example, a guard exists in Kotlin that the model omitted), the trace is a modeling error. Tighten the action's precondition in `models/ChatDelivery.tla` to match the real code and rerun `./scripts/verify-models.sh`.

## Updating the model on an intended change

1. Check the diff against the sync commit above to list every changed function.
2. Update the matching action(s) in `models/ChatDelivery.tla` so one TLA+ action remains one indivisible Kotlin step (one coroutine segment without suspension or one `synchronized` block).
3. Keep all four past-mistake configs (`Past_288377fb_NoUnansweredReuse.cfg`, `Past_a66efdd5_FailOnStartDrop.cfg`, `Past_5b478328_UnboundedStartReconcile.cfg`, `Past_44ac58f7_NoStretchCancel.cfg`) failing on their named properties.
4. Run `./scripts/verify-models.sh` and confirm every check matches expectations.
5. Update the coverage record lines and sync commit in this file. For larger drift after unverified commits, run `/maintain-formal-verification-skill`.

## Coverage record

Each TLA+ action mirrors one atomic step on `origin/main` (`a33b3a1c`).

| TLA+ action | Kotlin file | Function and lines | Atomic boundary |
|---|---|---|---|
| `SocketDrop` | `protocol/src/main/kotlin/dev/parthd/protocol/DaemonConnection.kt`, `app/src/main/kotlin/dev/parthd/android/chat/ChatController.kt` | `DaemonConnection.dispatch` (196-204), `FailPending` (255-259), `ChatController.init` readyStretch collector (1272-1274), `ChatSessions.pollWhileReady` watcher cancel (2295-2334), `pollDelivery` debit (2421) | `synchronized(lock)` transition plus immediate `watcher` cancellation of cancellable suspension points |
| `SocketReconnect` | `protocol/src/main/kotlin/dev/parthd/protocol/DaemonConnection.kt` | `DaemonConnection.dispatch` (196-204) | `synchronized(lock)` increments `_readyStretch` and moves `_state` to `Ready` |
| `ChatAttachReload` | `app/src/main/kotlin/dev/parthd/android/chat/ChatController.kt` | `ChatController.attach` (1054-1121) | `synchronized(settingsLock)` replaces transcript, clears delivered error rows (1101-1107), sets `ChatStatus.Ready` (1121) |
| `OrdinaryPost` | `app/src/main/kotlin/dev/parthd/android/chat/ChatController.kt` | `ChatController.send` (699-706), `ChatController.post` (709-748), `UnansweredSend` (1496) | Synchronous pre-launch section consuming `unanswered.getAndSet(null)` (723), transcript short-circuit (736-740), and queueing RPC |
| `DaemonHandleOrdinarySend` | Environment (`daemon.add_user_message`) | RPC invoked at `ChatController.kt:764` | Single daemon deduplicated message store or `DaemonError` |
| `OrdinaryRpcTimeout` | `protocol/src/main/kotlin/dev/parthd/protocol/DaemonConnection.kt` | `DaemonConnection.exchange` `CallTimeoutException` (164) | Per-call timeout firing without closing the socket |
| `OrdinaryPostFinish` | `app/src/main/kotlin/dev/parthd/android/chat/ChatController.kt` | `ChatController.post` async completion (762-780), `failInto` (1036-1051) | Catch/completion recording `UnansweredSend` on non-`DaemonError` failure (770-773) and restoring draft |
| `FirstTurnCreate` | `app/src/main/kotlin/dev/parthd/android/chat/ChatController.kt`, `app/src/main/kotlin/dev/parthd/android/chat/FirstTurn.kt` | `ChatSessions.create` (2012-2031), `FirstTurnPhase.Creating` (`FirstTurn.kt:36`) | `synchronized(open)` persists `Creating(sessionId)` before launching `start` |
| `FirstTurnStartSend` | `app/src/main/kotlin/dev/parthd/android/chat/ChatController.kt` | `ChatSessions.start` (2104-2125), `initialize` (2593-2615) | Offline fast-fail to `Failed` or sending `daemon.initialize_session` |
| `DaemonHandleInit` | Environment (`daemon.initialize_session`) | RPC invoked at `ChatController.kt:2601-2612` | Single daemon session creation or `DaemonError` |
| `FirstTurnStartFinish` | `app/src/main/kotlin/dev/parthd/android/chat/ChatController.kt`, `app/src/main/kotlin/dev/parthd/android/chat/FirstTurn.kt` | `ChatSessions.start` (2123-2146), `openAndHold` (2148-2160), `FirstTurnPhase` (`FirstTurn.kt:41, 56, 61`) | `synchronized(open)` transition to `Created`, `Failed`, or `Unknown(created = false, resume = true)` |
| `FirstTurnDeliverStart` | `app/src/main/kotlin/dev/parthd/android/chat/ChatController.kt`, `app/src/main/kotlin/dev/parthd/android/chat/FirstTurn.kt` | `ChatSessions.deliverHeld` (2162-2181), `ChatController.deliverFirst` (919-935), `FirstTurnPhase.Delivering` (`FirstTurn.kt:46`) | `synchronized(open)` `onSending` persists `Delivering` and sends `add_user_message` with `messageId = attempt` |
| `DaemonHandleFirstAdd` | Environment (`daemon.add_user_message`) | RPC invoked at `ChatController.kt:932, 764` | Single daemon deduplicated message store or `DaemonError` |
| `FirstTurnDeliverFinish` | `app/src/main/kotlin/dev/parthd/android/chat/ChatController.kt`, `app/src/main/kotlin/dev/parthd/android/chat/FirstTurn.kt` | `ChatSessions.finishDelivery` (2183-2205), `FirstTurnPhase.Refused` / `Unknown` (`FirstTurn.kt:51, 61`) | `synchronized(open)` settlement to `Delivered`, `Refused`, or `Unknown(created = true, resume = false)` |
| `FirstTurnRetryRefused` | `app/src/main/kotlin/dev/parthd/android/chat/ChatController.kt` | `ChatController.retryFirstTurn` (509-518), `ChatSessions.retryFirstTurn` (2057-2102), `postDurable` (937-942) | `synchronized(open)` persists `Delivering` and resends with original `attempt` and `sessionId` |
| `FirstTurnRetryUnknown` | `app/src/main/kotlin/dev/parthd/android/chat/ChatController.kt` | `ChatSessions.retryUnknown` (1821-1831) | `synchronized(open)` clears `error` and restarts `reconcile` against the same `sessionId` |
| `PollEnterStretch` | `app/src/main/kotlin/dev/parthd/android/chat/ChatController.kt` | `ChatSessions.awaitReadyConnection` (2283-2288), `pollDelivery` (2412-2420), `reconcile` (2436-2455) | Marks `started = TimeSource.Monotonic.markNow()` on current `readyStretch` and starts `pollWhileReady` |
| `PollRefreshHeadersArrived` | `app/src/main/kotlin/dev/parthd/android/auth/AuthController.kt`, `app/src/main/kotlin/dev/parthd/android/auth/WorkOsAuth.kt` | `AuthController.freshCredential` (159-165), `WorkOsAuth.execute` `await()` (179) | Cancellable HTTP header wait finishes and enters `body.string()` |
| `PollRefreshBodyDone` | `app/src/main/kotlin/dev/parthd/android/auth/WorkOsAuth.kt`, `app/src/main/kotlin/dev/parthd/android/chat/ChatController.kt` | `WorkOsAuth.execute` `it.body.string()` (180), `isSameReadyStretch` (2290-2293, 2382), `pollDelivery` debit (2421-2425) | Synchronous body read returns, `coroutineScope` joins, and `pollDelivery` debits `started.elapsedNow()` |
| `PollCheckSuccess` | `app/src/main/kotlin/dev/parthd/android/chat/ChatController.kt`, `app/src/main/kotlin/dev/parthd/android/chat/FirstTurn.kt` | `ChatSessions.checkDelivered` (2336-2366), `reconcile` (2456-2479), `holdsExact` (`FirstTurn.kt:98-100`) | `load_session` answer settles turn under `synchronized(open)` |
| `PollCheckTransientError` | `app/src/main/kotlin/dev/parthd/android/chat/ChatController.kt` | `pollOnConnection` catch branches (2392-2409) | Transient `DaemonError` or transport error enters `delay(reconcileRetry)` |
| `PollBackoffDone` | `app/src/main/kotlin/dev/parthd/android/chat/ChatController.kt` | `pollOnConnection` backoff loop (2380, 2384, 2404, 2408), `pollDelivery` debit (2421-2425) | Backoff finishes, rechecks `isSameReadyStretch`, and debits on disconnect |
| `ClockTick` | `app/src/main/kotlin/dev/parthd/android/chat/ChatController.kt` | `pollWhileReady` `withTimeoutOrNull(timeout)` (2317-2318), `pollDelivery` `started.elapsedNow()` (2421) | Discrete tick advancing connected or offline elapsed time |

## Scope, bounds, and assumptions

- **Bounds.** `ChatDelivery.cfg` sets `MaxDrops = 2`, `StartCheckBudget = 2`, and `MaxTransientErrors = 1`. `models/ChatDelivery.tla` fixes `MaxOfflineTicks = 2`, one existing session (`s0`) with up to 2 ordinary send attempts, and one first prompt with up to 2 allocated session IDs (`s1`, `s2`) and 1 user retry from `Refused` or timed-out `Unknown`.
- **Fairness.** Weak fairness on `SocketReconnect`, daemon replies, client completion steps, and `ClockTick`. `ChatDeliveryLiveStartTimeout.cfg` drops the bound on transient `load_session` errors during live-start recovery (`unknown.resume = true`).
- **Not modeled.** `sendReplacement`, `FirstTurnStore` disk commit failures and flush retries, `observeAuth` sign-out epochs, `SpecHandoffs`, `SessionState` transcript ordering, and paginated `get_session_messages` beyond the `load_session` outcome abstraction.
