---
name: verify-chat-delivery
description: Verify chat message delivery across socket drops with the TLA+ model before changing ordinary sends, first turns, reconciliation, start-check budgets, or DaemonConnection ready stretches.
---

# Verify chat message delivery

This skill checks the chat delivery protocol in `models/ChatDelivery.tla` with TLC. Use it whenever a change touches ordinary sends, first-turn creation or recovery, delivery reconciliation, start-check budgets, credential refresh cancellation during polling, or `DaemonConnection` ready stretches.

## Sync commit

- Last confirmed in step with code at commit `c51f2a9405a68a1dcb2109d153019f311df3e917`.
- Check for drift before trusting a pass. Run:

```bash
git diff c51f2a9405a68a1dcb2109d153019f311df3e917 -- \
  app/src/main/kotlin/dev/parthd/android/chat/ChatController.kt \
  app/src/main/kotlin/dev/parthd/android/chat/ChatScreen.kt \
  app/src/main/kotlin/dev/parthd/android/chat/FirstTurn.kt \
  app/src/main/kotlin/dev/parthd/android/auth/WorkOsAuth.kt \
  app/src/main/kotlin/dev/parthd/android/auth/AuthController.kt \
  protocol/src/main/kotlin/dev/parthd/protocol/DaemonConnection.kt
```

- Move the sync commit forward only after confirming that every action in `models/ChatDelivery.tla` still describes the covered Kotlin code at the new commit.

## Properties checked

1. `NoDuplicateMessage`. The daemon never holds the same user message twice. Harm prevented is double-posted prompts after a socket drop or timeout loses an `add_user_message` reply.
2. `SingleSessionNoGhost`. A first prompt creates at most one session and is never stranded in a ghost session. Harm prevented is orphaned empty sessions or duplicate sessions created on retry after a cut-off `initialize_session`.
3. `EventualDeliveryOrRetry` paired with `DeliveredMeansDaemonHasIt` and `FreshIdForNewLogicalSend`. A message the user sent is eventually either confirmed delivered on the daemon or shown as needing Retry, under fair reconnects, and a new logical send after an intervening durable send always gets a fresh wire `messageId` independent of daemon storage. Harm prevented is silent message loss, stale wire-id reuse after a recovered first-turn retry, or an infinite spinner that never offers Retry.
4. `OfflineTimeDoesNotSpendBudget`. Offline time does not spend the start-check budget. Harm prevented is premature start-check timeouts after a drop leaves the user tapping Retry unnecessarily.

## Current open findings

Three configs reproduce open bugs on `c51f2a9405a68a1dcb2109d153019f311df3e917`. `scripts/verify-models.sh` asserts each fails on a scenario-specific TLA+ property stating that finding's defining condition (so TLC itself decides without trace text matching), and runs a companion passing config on each finding's exact configuration to check every other general property.

1. **Issue `#181` (`ChatDeliveryIssue181.cfg`, `NoUninterruptibleRefreshBodyOfflineDebit`, violating `OfflineTimeDoesNotSpendBudget`; companion `ChatDeliveryIssue181Companion.cfg`).** `WorkOsAuth.execute` reads `it.body.string()` synchronously after HTTP headers arrive (`WorkOsAuth.kt:179-180`). When `DaemonConnection.dispatch` drops the socket during that read, `pollWhileReady`'s `watcher` cancels `worker` (`ChatController.kt:2350-2380`), but `coroutineScope` (`ChatController.kt:2348`) blocks until `body.string()` returns. `pollDelivery` then debits `started.elapsedNow()` (`ChatController.kt:2468`), charging offline time to `remaining`.
2. **Unbounded post-add reconciliation loop (`ChatDeliveryPostAddReconcileLoop.cfg`, `NoInfinitePostAddBackoffLoop`, violating `EventualDeliveryOrRetry`; companion `ChatDeliveryPostAddReconcileLoopCompanion.cfg`).** When a first turn's `add_user_message` reply is lost, `finishDelivery` enters `FirstTurnPhase.Unknown(sessionId, created = true)` with `resume = false` (`ChatController.kt:2242-2248`). `reconcile` passes `connectedTimeout = loadTimeout.takeIf { unknown.resume }` (`ChatController.kt:2491`), which is `null`. Non-terminal `load_session` errors retry forever (`ChatController.kt:2435-2456`) with no timeout and no Retry button (`ChatScreen.kt:425-452` offers Discard only).
3. **Async poll cancel-to-debit offline budget charge (`ChatDeliveryAsyncPollDebit.cfg`, `NoAsyncCancelLagOfflineDebit`, violating `OfflineTimeDoesNotSpendBudget`; companion `ChatDeliveryAsyncPollDebitCompanion.cfg`).** Even without a blocked WorkOS read, `DaemonConnection.dispatch` (`DaemonConnection.kt:196-204`), `pollWhileReady`'s `watcher` and `worker.cancel()` (`ChatController.kt:2348-2381`), worker cancellation unwind, and `pollDelivery`'s `started.elapsedNow()` debit (`ChatController.kt:2466-2472`) are separate asynchronous steps. Any monotonic clock time elapsed between socket disconnect and `started.elapsedNow()` is debited from `remaining`.

When one of these findings is fixed in Kotlin:

1. Update `models/ChatDelivery.tla` to reflect the Kotlin fix (for example, recording the disconnect timestamp inside `DaemonConnection.dispatch` or bounding post-add reconciliation with a deadline and Retry path).
2. Remove the gating flag or fold that scenario into the main passing configs (`ChatDelivery.cfg`, `ChatDeliveryCrossSession.cfg`, and `ChatDeliveryLiveStartTimeout.cfg`) so the fixed path is checked alongside all six invariants and `EventualDeliveryOrRetry`.
3. Retire the finding config and its companion config from `models/` and `scripts/verify-models.sh`, or if keeping a standalone regression config, merge the full `INVARIANTS` and `PROPERTIES` (`EventualDeliveryOrRetry`) sections into it and switch its entry in `scripts/verify-models.sh` from `expect_fail` to `expect_pass` with a non-trivial distinct-state floor.

## One command to run

```bash
./scripts/verify-models.sh
```

The script downloads `tla2tools.jar` release `v1.7.4` with a pinned SHA-256 check, runs three preflight self-tests (removed invariant, quoted-comment fixture, and same-basename shadow fixture) through TLC's own `tlc2.tool.impl.ModelConfig` parser (`scripts/InspectCfg.java`, resolved by absolute path), verifies every `.cfg` file's selected `INVARIANTS` and `PROPERTIES` with `ModelConfig`, runs seven passing configs (`ChatDelivery.cfg`, `ChatDeliveryCrossSession.cfg`, `ChatDeliveryOrdinary.cfg`, `ChatDeliveryLiveStartTimeout.cfg`, and the three finding companion configs), runs the three open-finding configs asserting each fails on its scenario-specific TLA+ property, and runs five past-mistake witness configs (`288377fb~1`, `8690eb3b~1`, `a66efdd5~1`, `5b478328~1`, `44ac58f7~1`) asserting each fails on its scenario-specific TLA+ property (`NoDistinctWireIdDuplicateOnRetry`, `NoReuseOfUnclearedUnansweredAfterDurable`, `NoFailOnLostInitWithDaemonSession`, `NoInfiniteResumeBackoffLoop`, `StaleBackoffIsCancellable`). Pass `--log-dir <path>` to keep the raw TLC output for every run.

## Reading results

Inspect failures directly from the TLC counterexample trace by matching each `<ActionName ...>` header against the coverage record below. If the optional `/statechart` skill is installed in your environment, you may also use it to summarize traces or visualize passing state graphs.

- `Invariant NoDuplicateMessage is violated.` Check whether `UnansweredSend` was cleared before retry, skipped on a transport error, or bypassed on resend.
- `Invariant FreshIdForNewLogicalSend is violated.` Check whether a durable send (`deliverFirst` or `retryFirstTurn`) failed to clear `unanswered`, causing a later new ordinary send with the same text to reuse the prior wire `messageId`.
- `Invariant DeliveredMeansDaemonHasIt is violated.` Check whether a client reported delivery without the daemon storing the message.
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
3. Keep all five past-mistake configs (`Past_288377fb_NoUnansweredReuse.cfg`, `Past_8690eb3b_DurableKeepsUnanswered.cfg`, `Past_a66efdd5_FailOnStartDrop.cfg`, `Past_5b478328_UnboundedStartReconcile.cfg`, `Past_44ac58f7_NoStretchCancel.cfg`) failing on their scenario-specific properties, and keep `scripts/verify-models.sh`'s per-config required invariant and property lists in sync.
4. Run `./scripts/verify-models.sh` and confirm every check matches expectations.
5. Update the coverage record lines and sync commit in this file. For larger drift after unverified commits, run `/maintain-formal-verification-skill`.

## Coverage record

Each TLA+ action mirrors one atomic step on `origin/main` (`c51f2a94`).

| TLA+ action | Kotlin file | Function and lines | Atomic boundary |
|---|---|---|---|
| `SocketDrop` | `protocol/src/main/kotlin/dev/parthd/protocol/DaemonConnection.kt` | `DaemonConnection.dispatch` (196-204), `FailPending` (255-259) | `synchronized(lock)` sets `_state` offline and fails pending RPC deferreds |
| `SocketReconnect` | `protocol/src/main/kotlin/dev/parthd/protocol/DaemonConnection.kt` | `DaemonConnection.dispatch` (196-204) | `synchronized(lock)` increments `_readyStretch` and moves `_state` to `Ready` |
| `ChatObserveDisconnect` | `app/src/main/kotlin/dev/parthd/android/chat/ChatController.kt` | `ChatController.init` readyStretch collector (1319-1321) | Collector observes disconnect or new stretch and sets `_status` to `Connecting` |
| `ChatAttachReload` | `app/src/main/kotlin/dev/parthd/android/chat/ChatController.kt` | `ChatController.attach` (1054-1121) | `synchronized(settingsLock)` replaces transcript and clears delivered error rows (1101-1118), then sets `ChatStatus.Ready` (1121); see stated abstraction below |
| `OrdinaryPost` | `app/src/main/kotlin/dev/parthd/android/chat/ChatController.kt` | `ChatController.send` (701-708), `ChatController.post` (711-750), `UnansweredSend` (1543) | Synchronous pre-launch section consuming per-session `unanswered.getAndSet(null)` (725), transcript short-circuit (738-742), and queueing RPC |
| `DaemonHandleOrdinarySend` | Environment (`daemon.add_user_message`) | RPC invoked at `ChatController.kt:766` | Single daemon deduplicated message store or `DaemonError` |
| `OrdinaryRpcTimeout` | `protocol/src/main/kotlin/dev/parthd/protocol/DaemonConnection.kt` | `DaemonConnection.exchange` `CallTimeoutException` (164) | Per-call timeout firing on ordinary `add_user_message` without closing the socket |
| `OrdinaryPostFinish` | `app/src/main/kotlin/dev/parthd/android/chat/ChatController.kt` | `ChatController.post` async completion (764-782), `failInto` (1036-1051) | Catch/completion recording per-session `UnansweredSend` on non-`DaemonError` failure (772-775) and restoring draft |
| `FirstTurnCreate` | `app/src/main/kotlin/dev/parthd/android/chat/ChatController.kt`, `app/src/main/kotlin/dev/parthd/android/chat/FirstTurn.kt` | `ChatSessions.create` (2059-2078), `FirstTurnPhase.Creating` (`FirstTurn.kt:36`) | `synchronized(open)` persists `Creating(sessionId)` before launching `start` |
| `FirstTurnStartSend` | `app/src/main/kotlin/dev/parthd/android/chat/ChatController.kt` | `ChatSessions.start` (2151-2172), `initialize` (2640-2662) | Offline/auth fast-fail to `Failed` or sending `daemon.initialize_session`; see stated abstraction below |
| `DaemonHandleInit` | Environment (`daemon.initialize_session`) | RPC invoked at `ChatController.kt:2648-2659` | Single daemon session creation honoring requested `sessionId` or `DaemonError` |
| `FirstTurnRpcTimeout` | `protocol/src/main/kotlin/dev/parthd/protocol/DaemonConnection.kt` | `DaemonConnection.exchange` `CallTimeoutException` (164) | Per-call timeout firing on `initialize_session` or first-turn `add_user_message` without closing the socket |
| `FirstTurnStartFinish` | `app/src/main/kotlin/dev/parthd/android/chat/ChatController.kt`, `app/src/main/kotlin/dev/parthd/android/chat/FirstTurn.kt` | `ChatSessions.start` (2170-2193), `openAndHold` (2195-2207), `FirstTurnPhase` (`FirstTurn.kt:41, 56, 61`) | `synchronized(open)` transition to `Created`, `Failed`, or `Unknown(created = false, resume = true)` |
| `FirstTurnDeliverStart` | `app/src/main/kotlin/dev/parthd/android/chat/ChatController.kt`, `app/src/main/kotlin/dev/parthd/android/chat/FirstTurn.kt` | `ChatSessions.deliverHeld` (2209-2228), `ChatController.deliverFirst` (919-935), `ChatController.post` (725-750), `FirstTurnPhase.Delivering` (`FirstTurn.kt:46`) | Waits on session `ChatStatus.Ready` (926), `synchronized(open)` persists `Delivering`, consumes per-session `unanswered.getAndSet(null)` (725), and queues `add_user_message` with `messageId = attempt` |
| `DaemonHandleFirstAdd` | Environment (`daemon.add_user_message`) | RPC invoked at `ChatController.kt:932, 766` | Single daemon deduplicated message store or `DaemonError` |
| `FirstTurnDeliverFinish` | `app/src/main/kotlin/dev/parthd/android/chat/ChatController.kt`, `app/src/main/kotlin/dev/parthd/android/chat/FirstTurn.kt` | `ChatSessions.finishDelivery` (2230-2252), `FirstTurnPhase.Refused` / `Unknown` (`FirstTurn.kt:51, 61`) | `synchronized(open)` settlement to `Delivered`, `Refused`, or `Unknown(created = true, resume = false)` |
| `FirstTurnRetryRefused` | `app/src/main/kotlin/dev/parthd/android/chat/ChatController.kt` | `ChatController.retryFirstTurn` (511-520), `ChatSessions.retryFirstTurn` (2104-2149), `postDurable` (937-942), `post` (725-750) | Checks session `ChatStatus.Ready`, `synchronized(open)` persists `Delivering`, consumes per-session `unanswered.getAndSet(null)` (725), and resends with original `attempt` and `sessionId` |
| `FirstTurnRetryUnknown` | `app/src/main/kotlin/dev/parthd/android/chat/ChatController.kt` | `ChatSessions.retryUnknown` (1868-1878) | `synchronized(open)` clears `error` and restarts `reconcile` against the same `sessionId` |
| `PollEnterStretch` | `app/src/main/kotlin/dev/parthd/android/chat/ChatController.kt` | `ChatSessions.awaitReadyConnection` (2330-2335), `pollDelivery` (2459-2467), `reconcile` (2483-2502) | Marks `started = TimeSource.Monotonic.markNow()` on current `readyStretch` and starts `pollWhileReady` |
| `PollObserveDrop` | `app/src/main/kotlin/dev/parthd/android/chat/ChatController.kt` | `ChatSessions.pollWhileReady` watcher and `finally` cancel (2350-2355, 2375-2380) | Watcher observes `!isSameReadyStretch`, completes `result` with `Disconnected`, and parent calls `worker.cancel()`; see stated abstraction below |
| `PollWorkerExit` | `app/src/main/kotlin/dev/parthd/android/chat/ChatController.kt` | `ChatSessions.pollWhileReady` worker unwind (2348, 2359-2373, 2379-2381), `pollOnConnection` (2452-2454) | Cancelled or disconnected worker exits cancellable suspension point (`load_session`, `delay`, or `Call.await()`) so `coroutineScope` returns `Disconnected` |
| `PollRefreshHeadersArrived` | `app/src/main/kotlin/dev/parthd/android/auth/AuthController.kt`, `app/src/main/kotlin/dev/parthd/android/auth/WorkOsAuth.kt` | `AuthController.freshCredential` (159-165), `WorkOsAuth.execute` `await()` (179) | Cancellable HTTP header wait finishes and enters synchronous `body.string()` |
| `PollRefreshBodyDone` | `app/src/main/kotlin/dev/parthd/android/auth/WorkOsAuth.kt`, `app/src/main/kotlin/dev/parthd/android/chat/ChatController.kt` | `WorkOsAuth.execute` `it.body.string()` (180), `isSameReadyStretch` (2337-2340, 2429) | Synchronous body read returns; continues to `Checking` if still on the same stretch (or times out if budget already expired), else exits `coroutineScope` to `AwaitingDebit` |
| `PollCheckSuccess` | `app/src/main/kotlin/dev/parthd/android/chat/ChatController.kt`, `app/src/main/kotlin/dev/parthd/android/chat/FirstTurn.kt` | `ChatSessions.checkDelivered` (2383-2413), `reconcile` (2503-2526), `holdsExact` (`FirstTurn.kt:98-100`) | `load_session` / pagination answer (`Delivered`, `NotFound`, `Unverified`, `SessionGone`) settles turn under `synchronized(open)`; see stated abstraction below |
| `PollCheckTransientError` | `app/src/main/kotlin/dev/parthd/android/chat/ChatController.kt` | `pollOnConnection` catch branches (2439-2456) | Transient `DaemonError` or transport error enters `delay(reconcileRetry)` |
| `PollBackoffDone` | `app/src/main/kotlin/dev/parthd/android/chat/ChatController.kt` | `pollOnConnection` backoff loop (2427, 2431, 2451, 2455) | Backoff finishes, rechecks `isSameReadyStretch`, and either loops to `Checking` or exits `coroutineScope` to `AwaitingDebit` |
| `PollDebit` | `app/src/main/kotlin/dev/parthd/android/chat/ChatController.kt` | `ChatSessions.pollDelivery` debit (2468-2472) | Computes `remaining = budget - started.elapsedNow()` after `pollWhileReady` returns and sets timeout `error` if budget reached zero |
| `ClockTick` | `app/src/main/kotlin/dev/parthd/android/chat/ChatController.kt` | `pollWhileReady` `withTimeoutOrNull(timeout)` (2364-2365), `pollDelivery` `started.elapsedNow()` (2468) | Discrete tick advancing connected or offline elapsed time |

## Scope, bounds, and stated abstractions

- **Bounds.** `MaxFaults` (`faults` variable) is a shared fault bound covering socket drops (`SocketDrop`) and per-call RPC timeouts (`OrdinaryRpcTimeout`, `FirstTurnRpcTimeout`) combined. `ChatDelivery.cfg` sets `OrdSessionMode = "shared"`, `MaxFaults = 2`, `StartCheckBudget = 2`, and `MaxTransientErrors = 1`. `ChatDeliveryCrossSession.cfg` sets `OrdSessionMode = "any"`, `MaxFaults = 1`, covering both cross-session (`"s0"` concurrent with `"s1"`/`"s2"`) and shared-session interleavings in one passing config. `ChatDeliveryOrdinary.cfg` sets `OrdSessionMode = "existing"` with `MaxFaults = 2`. `ChatDeliveryLiveStartTimeout.cfg` sets `PersistentLoadErrors = "resume_only"` with `MaxFaults = 2`. Each of the three finding companion configs (`ChatDeliveryIssue181Companion.cfg`, `ChatDeliveryPostAddReconcileLoopCompanion.cfg`, `ChatDeliveryAsyncPollDebitCompanion.cfg`) keeps its finding's exact constants and checks every property not known to fail there. Scope limit on the `ChatDeliveryAsyncPollDebit` pair: both `ChatDeliveryAsyncPollDebit.cfg` and `ChatDeliveryAsyncPollDebitCompanion.cfg` set `MaxTransientErrors = 0`, which isolates the async cancel-to-debit path from backoff and therefore does not check async cancel lag combined with backoff in either config. `models/ChatDelivery.tla` fixes `MaxOfflineTicks = 2`, up to 2 ordinary send attempts and 2 logical ordinary submissions, up to 2 allocated first-turn session IDs (`s1`, `s2`), and 1 user retry from `Refused` or timed-out `Unknown`.
- **Fairness.** Weak fairness on `SocketReconnect`, `ChatObserveDisconnect`, `ChatAttachReload`, daemon replies, client completion steps, poll cancellation/exit/debit steps, and `ClockTick`.
- **Stated abstractions (and why none changes a verdict on the properties):**
  - `ChatAttachReload` combines `synchronized(settingsLock)` transcript update (`ChatController.kt:1103-1118`) and setting `_status.value = ChatStatus.Ready` (`ChatController.kt:1121`). Between lines 1118 and 1121, `_status` is still `Loading`, so `post`, `retryFirstTurn`, and `deliverFirst` cannot run. An in-flight `OrdinaryPostFinish` running `failInto` between 1118 and 1121 produces the same state as running immediately after 1121, and a socket drop cancelling `attach` between 1118 and 1121 forces a fresh reload before `_status` can become `Ready`.
  - `FirstTurnStartSend` collapses `ChatSessions.start`'s `credentials.freshCredential` suspension (`ChatController.kt:2151-2171`) into the pre-RPC decision. No `initialize_session` RPC has been sent before line 2171, and no start-check budget runs during `start`. A credential failure or disconnect before line 2171 either fast-fails to `Failed` with zero daemon sessions created or hits `ConnectionLostException` in `initialize` and reconciles `SessionGone -> Failed`, preserving all four properties.
  - `DaemonHandleInit` assumes the daemon honors the client-supplied `sessionId` (`ChatController.kt:2653, 2661`). This is a wire-protocol contract assumption parallel to daemon `messageId` deduplication; a daemon ignoring the requested `sessionId` cannot be reconciled after a lost `initialize_session` reply.
  - `PollObserveDrop` combines `pollWhileReady`'s `watcher` completing `result` with `PollOutcome.Disconnected` (`ChatController.kt:2350-2355`) and the parent coroutine waking from `result.await()` to call `worker?.cancel()` in `finally` (`ChatController.kt:2375-2380`). Once `SocketDrop` fires, `~(connState = "Ready" /\ pollStretch = readyStretch)` holds and stays true across reconnects because `readyStretch` increments. In Kotlin, `checkDelivered` is a read-only `load_session`, and any `PollOutcome.Settled(...)` returned by `worker` after `result.complete(PollOutcome.Disconnected)` is discarded by `CompletableDeferred.complete`, so `reconcile` never mutates `ftPhase` or `FirstTurnStore`. In the model, `PollCheckSuccess`, `PollRefreshHeadersArrived`, and `PollCheckTransientError` are already disabled once `~(connState = "Ready" /\ pollStretch = readyStretch)`, while `PollBackoffDone` and `PollRefreshBodyDone` transition to `AwaitingDebit` regardless of `pollCancelling`. The only observable effect of a scheduling gap between `result.complete` and `worker.cancel()` is additional offline wall-clock elapsed time, which is already modeled in `ChatDeliveryAsyncPollDebit.cfg` (`AllowCancelLagTicks = TRUE`) across `SocketDrop -> PollObserveDrop -> PollWorkerExit -> PollDebit`.
  - `PollCheckSuccess` combines `checkDelivered`'s daemon read (`ChatController.kt:2383-2413`) and `reconcile`'s `synchronized(open)` settlement (`ChatController.kt:2503-2526`). While `ftPhase = "Unknown"`, no client action issues `initialize_session` or first-turn `add_user_message` for `ftSessionId`, and `reconcile` settles from the returned `DeliveryCheck` regardless of subsequent connection drops. The read and settlement therefore commute with all other enabled transitions. (Frames delayed in transit on the server after a client-side `CallTimeoutException` are bounded out; a timed-out call models the daemon having either already applied it before timeout or never applying it.)
  - Main passing configs (`ChatDelivery.cfg`, `ChatDeliveryCrossSession.cfg`, `ChatDeliveryOrdinary.cfg`, `ChatDeliveryLiveStartTimeout.cfg`) set `AllowRefreshBodyBlock = FALSE`, `AllowCancelLagTicks = FALSE`, and do not enable persistent `load_session` errors for `resume = false` turns, because those three paths are checked as open current-code findings in `ChatDeliveryIssue181.cfg`, `ChatDeliveryAsyncPollDebit.cfg`, and `ChatDeliveryPostAddReconcileLoop.cfg` alongside their three companion passing configs (`ChatDeliveryIssue181Companion.cfg`, `ChatDeliveryAsyncPollDebitCompanion.cfg`, `ChatDeliveryPostAddReconcileLoopCompanion.cfg`).
- **Not modeled.** `sendReplacement`, `FirstTurnStore` disk commit failures and flush retries, `observeAuth` sign-out epochs, `SpecHandoffs`, `SessionState` transcript ordering, and paginated `get_session_messages` cursor mechanics beyond `DeliveryCheck.Unverified -> Refused`.
