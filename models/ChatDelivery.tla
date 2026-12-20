---------------------------- MODULE ChatDelivery ----------------------------
EXTENDS Naturals, Sequences, FiniteSets

CONSTANTS
    BugMode,
    EnableOrdinary,
    EnableFirstTurn,
    OrdSessionMode,
    StartFromPersistedRefused,
    AllowOverlappingDurableSend,
    AllowConcurrentOrdinary,
    AllowRefreshBodyBlock,
    AllowCancelLagTicks,
    PersistentLoadErrors,
    MaxFaults,
    StartCheckBudget,
    MaxTransientErrors

VARIABLES
    connState,
    readyStretch,
    faults,
    daemonSessions,
    daemonMessages,
    chatStatus,
    chatStretch,
    chatLoadedIds,
    chatAttachIds,
    unanswered,
    ordSession,
    ordState,
    ordAttempts,
    ordLogical,
    ordLogical1Id,
    ordLogical2Id,
    ordRetryEnded,
    ordEndedWhileInFlight,
    ordSupersededByOrdinary,
    ordSub1Stored,
    ordRpc,
    ordRestoredDraft,
    ordLookupId,
    ordBStarted,
    ordBState,
    ordBAttempts,
    ordBLogical,
    ordBLogical1Id,
    ordBLogical2Id,
    ordBSub1Stored,
    ordRpcB,
    ordBRestoredDraft,
    ordBLookupId,
    restoredQueue,
    ftPhase,
    ftSessionId,
    ftCreated,
    ftResume,
    ftError,
    ftNextSid,
    ftRefusedRetries,
    ftUnknownRetries,
    ftRpc,
    pollState,
    pollCancelling,
    pollStretch,
    pollBudget,
    pollConnectedTicks,
    pollOfflineTicks,
    transientErrors

vars == <<
    connState, readyStretch, faults, daemonSessions, daemonMessages,
    chatStatus, chatStretch, chatLoadedIds, chatAttachIds, unanswered,
    ordSession, ordState, ordAttempts, ordLogical, ordLogical1Id, ordLogical2Id,
    ordRetryEnded, ordEndedWhileInFlight, ordSupersededByOrdinary, ordSub1Stored,
    ordRpc, ordRestoredDraft, ordLookupId,
    ordBStarted, ordBState, ordBAttempts, ordBLogical, ordBLogical1Id, ordBLogical2Id,
    ordBSub1Stored, ordRpcB, ordBRestoredDraft, ordBLookupId, restoredQueue,
    ftPhase, ftSessionId, ftCreated, ftResume, ftError, ftNextSid, ftRefusedRetries, ftUnknownRetries, ftRpc,
    pollState, pollCancelling, pollStretch, pollBudget, pollConnectedTicks, pollOfflineTicks,
    transientErrors
>>

ExistingSession == "s0"
AllSessions == {"s0", "s1", "s2"}
None == "none"

NoOrdRpc == [id |-> None, claim |-> None, sid |-> None, stretch |-> 0, reached |-> FALSE, reply |-> None, priorUncertain |-> FALSE]
NoFtRpc == [op |-> None, sid |-> None, stretch |-> 0, reached |-> FALSE, reply |-> None]
NoRestoredDraft == [present |-> FALSE, originalId |-> None, retryId |-> None, uncertain |-> FALSE]

InQueue(q, tag) == \E i \in 1..Len(q) : q[i] = tag

EnqueueRestored(q, tag) ==
    IF InQueue(q, tag) THEN q ELSE Append(q, tag)

RemoveTag(q, tag) ==
    IF Len(q) = 0 THEN <<>>
    ELSE IF Len(q) = 1 THEN IF q[1] = tag THEN <<>> ELSE q
    ELSE IF q[1] = tag THEN <<q[2]>>
    ELSE IF q[2] = tag THEN <<q[1]>>
    ELSE q

HeadIs(q, tag) == Len(q) > 0 /\ q[1] = tag

OrdId(n) == IF n = 1 THEN "ord1" ELSE "ord2"
OrdBId(n) == IF n = 1 THEN "ord_b1" ELSE "ord_b2"
OrdClaim(n) == IF n = 1 THEN "claim1" ELSE "claim2"
OrdBClaim(n) == IF n = 1 THEN "claim_b1" ELSE "claim_b2"
FirstSid(n) == IF n = 1 THEN "s1" ELSE "s2"

UseLegacySlot == BugMode \in {"durable_keeps_unanswered_8690eb3b", "fingerprint_reuse_fallback", "shared_lookup_slot"}
UseFingerprintFallback == BugMode \in {"durable_keeps_unanswered_8690eb3b", "fingerprint_reuse_fallback"}

HasMsgId(seq, mid) ==
    \E i \in 1..Len(seq) : seq[i].id = mid

HasText(seq, txt) ==
    \E i \in 1..Len(seq) : seq[i].text = txt

AppendUnique(seq, mid, txt) ==
    IF HasMsgId(seq, mid) THEN seq ELSE Append(seq, [id |-> mid, text |-> txt])

LoadedOrdIdsOf(seq) ==
    {seq[i].id : i \in 1..Len(seq)} \cap {"ord1", "ord2", "ord_b1", "ord_b2"}

LoadedOrdAIdsOf(seq) ==
    {seq[i].id : i \in 1..Len(seq)} \cap {"ord1", "ord2"}

AllowExistingOrd == EnableOrdinary /\ OrdSessionMode \in {"existing", "any"}
AllowSharedOrd == EnableOrdinary /\ EnableFirstTurn /\ OrdSessionMode \in {"shared", "any"}

ActiveChatSessions ==
    (IF AllowExistingOrd /\ ordSession \in {None, ExistingSession} THEN {ExistingSession} ELSE {})
    \cup
    (IF EnableFirstTurn /\ ftSessionId /= None /\ ftCreated /\ ftPhase \in {"Created", "Delivering", "Refused", "Unknown", "Delivered"}
     THEN {ftSessionId}
     ELSE {})

EligibleOrdSessions ==
    IF ordSession /= None THEN {ordSession}
    ELSE (IF AllowExistingOrd THEN {ExistingSession} ELSE {})
         \cup (IF AllowSharedOrd /\ ftSessionId /= None /\ ftCreated THEN {ftSessionId} ELSE {})

BudgetActive ==
    /\ BugMode /= "unbounded_start_reconcile_5b478328"
    /\ (ftResume \/ BugMode /= "unbounded_post_add_reconcile")

AllowUnlimitedLoadErrors ==
    \/ PersistentLoadErrors = "all"
    \/ (PersistentLoadErrors = "resume_only" /\ ftResume)

OfflineTickAllowed ==
    \/ (pollState = "RefreshingBody" /\ pollCancelling = TRUE)
    \/ (BugMode = "no_stretch_cancel_44ac58f7" /\ pollState = "Backoff")
    \/ AllowCancelLagTicks

MaxOfflineTicks == 2

BudgetAfter(budget, connectedTicks, offlineTicks) ==
    LET elapsed == connectedTicks + offlineTicks
    IN IF budget > elapsed THEN budget - elapsed ELSE 0

DebitAndExitPoll ==
    /\ pollState' = "Idle"
    /\ pollCancelling' = FALSE
    /\ pollStretch' = 0
    /\ LET debitedOffline == IF BugMode = "issue181_wall_clock_debit" THEN pollOfflineTicks ELSE 0
           nextBudget == BudgetAfter(pollBudget, pollConnectedTicks, debitedOffline)
       IN /\ pollBudget' = IF BudgetActive THEN nextBudget ELSE pollBudget
          /\ ftError' = IF BudgetActive /\ nextBudget = 0 THEN TRUE ELSE ftError
    /\ pollConnectedTicks' = 0
    /\ pollOfflineTicks' = 0

Init ==
    /\ connState = "Ready"
    /\ readyStretch = 1
    /\ faults = 0
    /\ daemonSessions = IF StartFromPersistedRefused THEN {ExistingSession, "s1"} ELSE {ExistingSession}
    /\ daemonMessages = [s \in AllSessions |-> <<>>]
    /\ chatStatus = [s \in AllSessions |->
                        IF (AllowExistingOrd /\ s = ExistingSession) \/ (StartFromPersistedRefused /\ s = "s1")
                        THEN "Ready"
                        ELSE "Connecting"]
    /\ chatStretch = [s \in AllSessions |->
                        IF (AllowExistingOrd /\ s = ExistingSession) \/ (StartFromPersistedRefused /\ s = "s1")
                        THEN 1
                        ELSE 0]
    /\ chatLoadedIds = [s \in AllSessions |-> {}]
    /\ chatAttachIds = [s \in AllSessions |-> {}]
    /\ unanswered = [s \in AllSessions |-> None]
    /\ ordSession = None
    /\ ordState = "NotSent"
    /\ ordAttempts = 0
    /\ ordLogical = 0
    /\ ordLogical1Id = None
    /\ ordLogical2Id = None
    /\ ordRetryEnded = FALSE
    /\ ordEndedWhileInFlight = FALSE
    /\ ordSupersededByOrdinary = FALSE
    /\ ordSub1Stored = FALSE
    /\ ordRpc = NoOrdRpc
    /\ ordRestoredDraft = NoRestoredDraft
    /\ ordLookupId = None
    /\ ordBStarted = FALSE
    /\ ordBState = "NotSent"
    /\ ordBAttempts = 0
    /\ ordBLogical = 0
    /\ ordBLogical1Id = None
    /\ ordBLogical2Id = None
    /\ ordBSub1Stored = FALSE
    /\ ordRpcB = NoOrdRpc
    /\ ordBRestoredDraft = NoRestoredDraft
    /\ ordBLookupId = None
    /\ restoredQueue = <<>>
    /\ ftPhase = IF StartFromPersistedRefused THEN "Refused" ELSE "NotStarted"
    /\ ftSessionId = IF StartFromPersistedRefused THEN "s1" ELSE None
    /\ ftCreated = StartFromPersistedRefused
    /\ ftResume = FALSE
    /\ ftError = FALSE
    /\ ftNextSid = IF StartFromPersistedRefused THEN 2 ELSE 1
    /\ ftRefusedRetries = 0
    /\ ftUnknownRetries = 0
    /\ ftRpc = NoFtRpc
    /\ pollState = "Idle"
    /\ pollCancelling = FALSE
    /\ pollStretch = 0
    /\ pollBudget = StartCheckBudget
    /\ pollConnectedTicks = 0
    /\ pollOfflineTicks = 0
    /\ transientErrors = 0

SocketDrop ==
    /\ connState = "Ready"
    /\ faults < MaxFaults
    /\ connState' = "Offline"
    /\ faults' = faults + 1
    \* ReadyStretch.end() runs onEnd synchronously under settingsLock, clearing Ready on this stretch.
    /\ chatStatus' = [s \in AllSessions |->
                        IF chatStatus[s] = "Ready" /\ chatStretch[s] = readyStretch
                        THEN "Connecting"
                        ELSE chatStatus[s]]
    /\ LET ordOutcomes ==
             IF ordRpc.id /= None /\ ordRpc.stretch = readyStretch /\ ordRpc.reply \notin {"lost", "pre_send_not_connected"}
             THEN IF ordRpc.reached = FALSE THEN {"lost", "pre_send_not_connected"} ELSE {"lost"}
             ELSE {ordRpc.reply}
           ordBOutcomes ==
             IF ordRpcB.id /= None /\ ordRpcB.stretch = readyStretch /\ ordRpcB.reply \notin {"lost", "pre_send_not_connected"}
             THEN IF ordRpcB.reached = FALSE THEN {"lost", "pre_send_not_connected"} ELSE {"lost"}
             ELSE {ordRpcB.reply}
       IN /\ \E r \in ordOutcomes : ordRpc' = [ordRpc EXCEPT !.reply = r]
          /\ \E rB \in ordBOutcomes : ordRpcB' = [ordRpcB EXCEPT !.reply = rB]
    /\ ftRpc' = IF ftRpc.op /= None /\ ftRpc.stretch = readyStretch /\ ftRpc.reply /= "lost"
                THEN [ftRpc EXCEPT !.reply = "lost"]
                ELSE ftRpc
    /\ pollCancelling' = IF BugMode /= "no_stretch_cancel_44ac58f7"
                            /\ pollState \in {"Checking", "Backoff", "RefreshingHeaders", "RefreshingBody"}
                            /\ pollStretch = readyStretch
                         THEN TRUE
                         ELSE pollCancelling
    /\ UNCHANGED <<readyStretch, daemonSessions, daemonMessages, chatStretch,
                   chatLoadedIds, chatAttachIds, unanswered, ordSession, ordState, ordAttempts, ordLogical,
                   ordLogical1Id, ordLogical2Id, ordRetryEnded, ordEndedWhileInFlight,
                   ordSupersededByOrdinary, ordSub1Stored, ordRestoredDraft, ordLookupId,
                   ordBStarted, ordBState, ordBAttempts, ordBLogical, ordBLogical1Id,
                   ordBLogical2Id, ordBSub1Stored, ordBRestoredDraft, ordBLookupId, restoredQueue,
                   ftPhase, ftSessionId, ftCreated, ftResume, ftError, ftNextSid, ftRefusedRetries, ftUnknownRetries,
                   pollState, pollStretch, pollBudget, pollConnectedTicks,
                   pollOfflineTicks, transientErrors>>

SocketReconnect ==
    /\ connState = "Offline"
    /\ connState' = "Ready"
    /\ readyStretch' = readyStretch + 1
    /\ UNCHANGED <<faults, daemonSessions, daemonMessages, chatStatus, chatStretch,
                   chatLoadedIds, chatAttachIds, unanswered, ordSession, ordState, ordAttempts, ordLogical,
                   ordLogical1Id, ordLogical2Id, ordRetryEnded, ordEndedWhileInFlight,
                   ordSupersededByOrdinary, ordSub1Stored, ordRpc, ordRestoredDraft, ordLookupId,
                   ordBStarted, ordBState, ordBAttempts, ordBLogical, ordBLogical1Id,
                   ordBLogical2Id, ordBSub1Stored, ordRpcB, ordBRestoredDraft, ordBLookupId, restoredQueue,
                   ftPhase, ftSessionId, ftCreated, ftResume, ftError, ftNextSid, ftRefusedRetries, ftUnknownRetries,
                   ftRpc, pollState, pollCancelling, pollStretch, pollBudget,
                   pollConnectedTicks, pollOfflineTicks, transientErrors>>

ChatObserveDisconnect(s) ==
    /\ s \in ActiveChatSessions
    /\ chatStatus[s] = "Ready"
    /\ (connState = "Offline" \/ chatStretch[s] /= readyStretch)
    /\ chatStatus' = [chatStatus EXCEPT ![s] = "Connecting"]
    /\ UNCHANGED <<connState, readyStretch, faults, daemonSessions, daemonMessages, chatStretch,
                   chatLoadedIds, chatAttachIds, unanswered, ordSession, ordState, ordAttempts, ordLogical,
                   ordLogical1Id, ordLogical2Id, ordRetryEnded, ordEndedWhileInFlight,
                   ordSupersededByOrdinary, ordSub1Stored, ordRpc, ordRestoredDraft, ordLookupId,
                   ordBStarted, ordBState, ordBAttempts, ordBLogical, ordBLogical1Id,
                   ordBLogical2Id, ordBSub1Stored, ordRpcB, ordBRestoredDraft, ordBLookupId, restoredQueue,
                   ftPhase, ftSessionId, ftCreated, ftResume, ftError, ftNextSid, ftRefusedRetries, ftUnknownRetries,
                   ftRpc, pollState, pollCancelling, pollStretch, pollBudget,
                   pollConnectedTicks, pollOfflineTicks, transientErrors>>

ChatAttachLoaded(s) ==
    /\ s \in ActiveChatSessions
    /\ connState = "Ready"
    /\ chatStatus[s] = "Connecting"
    /\ s \in daemonSessions
    /\ chatStatus' = [chatStatus EXCEPT ![s] = "Loaded"]
    /\ chatStretch' = [chatStretch EXCEPT ![s] = readyStretch]
    /\ chatAttachIds' = [chatAttachIds EXCEPT ![s] = LoadedOrdIdsOf(daemonMessages[s])]
    /\ UNCHANGED <<connState, readyStretch, faults, daemonSessions, daemonMessages,
                   chatLoadedIds, unanswered, ordSession, ordState, ordAttempts, ordLogical,
                   ordLogical1Id, ordLogical2Id, ordRetryEnded, ordEndedWhileInFlight,
                   ordSupersededByOrdinary, ordSub1Stored, ordRpc, ordRestoredDraft, ordLookupId,
                   ordBStarted, ordBState, ordBAttempts, ordBLogical, ordBLogical1Id,
                   ordBLogical2Id, ordBSub1Stored, ordRpcB, ordBRestoredDraft, ordBLookupId,
                   restoredQueue, ftPhase, ftSessionId, ftCreated, ftResume, ftError, ftNextSid,
                   ftRefusedRetries, ftUnknownRetries, ftRpc, pollState, pollCancelling, pollStretch, pollBudget,
                   pollConnectedTicks, pollOfflineTicks, transientErrors>>

ChatAttachPublish(s) ==
    /\ s \in ActiveChatSessions
    /\ chatStatus[s] = "Loaded"
    /\ chatAttachIds' = [chatAttachIds EXCEPT ![s] = {}]
    /\ IF connState = "Ready" /\ chatStretch[s] = readyStretch THEN
         LET loaded == chatAttachIds[s]
             ordChoices == IF s = ordSession /\ ordState = "RetryShown" /\ ordRestoredDraft.present /\ ordRestoredDraft.originalId \in loaded
                           THEN {"Delivered", "RetryShown"} ELSE {ordState}
             ordBChoices == IF s = ordSession /\ ordBState = "RetryShown" /\ ordBRestoredDraft.present /\ ordBRestoredDraft.originalId \in loaded
                            THEN {"Delivered", "RetryShown"} ELSE {ordBState}
         IN /\ chatStatus' = [chatStatus EXCEPT ![s] = "Ready"]
            /\ chatLoadedIds' = [chatLoadedIds EXCEPT ![s] = loaded]
            /\ \E nextOrd \in ordChoices, nextOrdB \in ordBChoices :
                 LET dropA == ordState = "RetryShown" /\ nextOrd = "Delivered"
                     dropB == ordBState = "RetryShown" /\ nextOrdB = "Delivered"
                     q1 == IF dropA THEN RemoveTag(restoredQueue, "A") ELSE restoredQueue
                     q2 == IF dropB THEN RemoveTag(q1, "B") ELSE q1
                 IN /\ ordState' = nextOrd
                    /\ ordBState' = nextOrdB
                    /\ ordRestoredDraft' = IF dropA THEN NoRestoredDraft ELSE ordRestoredDraft
                    /\ ordBRestoredDraft' = IF dropB THEN NoRestoredDraft ELSE ordBRestoredDraft
                    /\ restoredQueue' = q2
       ELSE
         /\ chatStatus' = [chatStatus EXCEPT ![s] = "Connecting"]
         /\ UNCHANGED <<chatLoadedIds, ordState, ordBState, ordRestoredDraft, ordBRestoredDraft, restoredQueue>>
    /\ UNCHANGED <<connState, readyStretch, faults, daemonSessions, daemonMessages, chatStretch, unanswered,
                   ordSession, ordAttempts, ordLogical, ordLogical1Id, ordLogical2Id,
                   ordRetryEnded, ordEndedWhileInFlight, ordSupersededByOrdinary, ordSub1Stored,
                   ordRpc, ordLookupId,
                   ordBStarted, ordBAttempts, ordBLogical, ordBLogical1Id, ordBLogical2Id,
                   ordBSub1Stored, ordRpcB, ordBLookupId,
                   ftPhase, ftSessionId, ftCreated, ftResume, ftError, ftNextSid, ftRefusedRetries, ftUnknownRetries,
                   ftRpc, pollState, pollCancelling, pollStretch, pollBudget,
                   pollConnectedTicks, pollOfflineTicks, transientErrors>>

\* New logical ordinary send for A (initial send, or new send after abandoning a restored draft / after overlap / after delivery).
OrdinaryPost(s) ==
    /\ EnableOrdinary
    /\ s \in EligibleOrdSessions
    /\ chatStatus[s] = "Ready"
    /\ connState = "Ready"
    /\ chatStretch[s] = readyStretch
    /\ ordRpc.id = None
    /\ ( \/ ordState = "NotSent"
         \/ (ordState = "RetryShown" /\ (~ordRestoredDraft.present \/ (HeadIs(restoredQueue, "A") /\ ordLogical < 2)))
         \/ (ordState = "Delivered" /\ ordRetryEnded) )
    /\ (~StartFromPersistedRefused \/ ~ordRetryEnded \/ ordSupersededByOrdinary \/ ftPhase = "Delivered")
    /\ ordAttempts < 2
    /\ ordLogical < 2
    /\ LET nextLogical == ordLogical + 1
           fallbackReuse == UseFingerprintFallback /\ unanswered[s] \in {"ord1", "ord2"}
           mid == IF fallbackReuse THEN unanswered[s] ELSE OrdId(ordAttempts + 1)
           claimTok == OrdClaim(ordAttempts + 1)
       IN /\ ordSession' = s
          /\ ordLogical' = nextLogical
          /\ ordLogical1Id' = IF nextLogical = 1 /\ ordLogical1Id = None THEN mid ELSE ordLogical1Id
          /\ ordLogical2Id' = IF nextLogical = 2 THEN mid ELSE ordLogical2Id
          /\ ordRetryEnded' = FALSE
          /\ ordEndedWhileInFlight' = FALSE
          /\ ordSupersededByOrdinary' = FALSE
          /\ ordRestoredDraft' = NoRestoredDraft
          /\ restoredQueue' = RemoveTag(restoredQueue, "A")
          /\ ordLookupId' = None
          /\ unanswered' = IF UseLegacySlot THEN [unanswered EXCEPT ![s] = claimTok] ELSE unanswered
          /\ ordAttempts' = ordAttempts + 1
          /\ IF fallbackReuse /\ mid \in chatLoadedIds[s] THEN
               /\ ordState' = "Delivered"
               /\ ordRpc' = NoOrdRpc
             ELSE
               /\ ordState' = "InFlight"
               /\ ordRpc' = [
                    id |-> mid,
                    claim |-> claimTok,
                    sid |-> s,
                    stretch |-> readyStretch,
                    reached |-> FALSE,
                    reply |-> None,
                    priorUncertain |-> FALSE
                  ]
    /\ UNCHANGED <<connState, readyStretch, faults, daemonSessions, daemonMessages,
                   chatStatus, chatStretch, chatLoadedIds, chatAttachIds, ordSub1Stored,
                   ordBStarted, ordBState, ordBAttempts, ordBLogical, ordBLogical1Id,
                   ordBLogical2Id, ordBSub1Stored, ordRpcB, ordBRestoredDraft, ordBLookupId,
                   ftPhase, ftSessionId, ftCreated, ftResume, ftError, ftNextSid, ftRefusedRetries, ftUnknownRetries,
                   ftRpc, pollState, pollCancelling, pollStretch, pollBudget,
                   pollConnectedTicks, pollOfflineTicks, transientErrors>>

\* Explicit resend of A's restored draft, carrying its RetryAttempt identity.
OrdinaryResendRestoredDraft(s) ==
    /\ EnableOrdinary
    /\ s = ordSession
    /\ chatStatus[s] = "Ready"
    /\ connState = "Ready"
    /\ chatStretch[s] = readyStretch
    /\ ordRpc.id = None
    /\ ordState = "RetryShown"
    /\ ordRestoredDraft.present
    /\ HeadIs(restoredQueue, "A")
    /\ ordAttempts < 2
    /\ LET reuse == (BugMode /= "no_unanswered_reuse_288377fb") /\ ordRestoredDraft.retryId /= None
           mid == IF reuse THEN ordRestoredDraft.retryId ELSE OrdId(ordAttempts + 1)
           claimTok == OrdClaim(ordAttempts + 1)
       IN /\ ordRetryEnded' = FALSE
          /\ ordEndedWhileInFlight' = FALSE
          /\ ordSupersededByOrdinary' = FALSE
          /\ ordRestoredDraft' = NoRestoredDraft
          /\ restoredQueue' = Tail(restoredQueue)
          /\ ordLookupId' = None
          /\ unanswered' = IF UseLegacySlot THEN [unanswered EXCEPT ![s] = claimTok] ELSE unanswered
          /\ ordAttempts' = ordAttempts + 1
          /\ IF reuse /\ mid \in chatLoadedIds[s] THEN
               /\ ordState' = "Delivered"
               /\ ordRpc' = NoOrdRpc
             ELSE
               /\ ordState' = "InFlight"
               /\ ordRpc' = [
                    id |-> mid,
                    claim |-> claimTok,
                    sid |-> s,
                    stretch |-> readyStretch,
                    reached |-> FALSE,
                    reply |-> None,
                    priorUncertain |-> ordRestoredDraft.uncertain
                  ]
    /\ UNCHANGED <<connState, readyStretch, faults, daemonSessions, daemonMessages,
                   chatStatus, chatStretch, chatLoadedIds, chatAttachIds, ordSession, ordLogical,
                   ordLogical1Id, ordLogical2Id, ordSub1Stored,
                   ordBStarted, ordBState, ordBAttempts, ordBLogical, ordBLogical1Id,
                   ordBLogical2Id, ordBSub1Stored, ordRpcB, ordBRestoredDraft, ordBLookupId,
                   ftPhase, ftSessionId, ftCreated, ftResume, ftError, ftNextSid, ftRefusedRetries, ftUnknownRetries,
                   ftRpc, pollState, pollCancelling, pollStretch, pollBudget,
                   pollConnectedTicks, pollOfflineTicks, transientErrors>>

\* New logical ordinary send for B (symmetric with A: concurrent with A or later same-payload new send).
OrdinaryPostB ==
    /\ EnableOrdinary
    /\ AllowConcurrentOrdinary
    /\ ordSession /= None
    /\ chatStatus[ordSession] = "Ready"
    /\ connState = "Ready"
    /\ chatStretch[ordSession] = readyStretch
    /\ ordRpcB.id = None
    /\ ( \/ (ordBState = "NotSent" /\ ordState = "InFlight" /\ ordRpc.id /= None)
         \/ (ordBState = "RetryShown" /\ (~ordBRestoredDraft.present \/ (HeadIs(restoredQueue, "B") /\ ordBLogical < 2)))
         \/ ordBState = "Delivered" )
    /\ ordBAttempts < 2
    /\ ordBLogical < 2
    /\ LET nextLogical == ordBLogical + 1
           fallbackReuse == UseFingerprintFallback /\ unanswered[ordSession] \in {"ord_b1", "ord_b2"}
           mid == IF fallbackReuse THEN unanswered[ordSession] ELSE OrdBId(ordBAttempts + 1)
           claimTok == OrdBClaim(ordBAttempts + 1)
       IN /\ ordBStarted' = TRUE
          /\ ordBLogical' = nextLogical
          /\ ordBLogical1Id' = IF nextLogical = 1 /\ ordBLogical1Id = None THEN mid ELSE ordBLogical1Id
          /\ ordBLogical2Id' = IF nextLogical = 2 THEN mid ELSE ordBLogical2Id
          /\ ordRetryEnded' = IF ordState = "InFlight" THEN TRUE ELSE ordRetryEnded
          /\ ordSupersededByOrdinary' = IF ordState = "InFlight" THEN TRUE ELSE ordSupersededByOrdinary
          /\ ordBRestoredDraft' = NoRestoredDraft
          /\ restoredQueue' = RemoveTag(restoredQueue, "B")
          /\ ordBLookupId' = None
          /\ unanswered' = IF UseLegacySlot THEN [unanswered EXCEPT ![ordSession] = claimTok] ELSE unanswered
          /\ ordBAttempts' = ordBAttempts + 1
          /\ IF fallbackReuse /\ mid \in chatLoadedIds[ordSession] THEN
               /\ ordBState' = "Delivered"
               /\ ordRpcB' = NoOrdRpc
             ELSE
               /\ ordBState' = "InFlight"
               /\ ordRpcB' = [
                    id |-> mid,
                    claim |-> claimTok,
                    sid |-> ordSession,
                    stretch |-> readyStretch,
                    reached |-> FALSE,
                    reply |-> None,
                    priorUncertain |-> FALSE
                  ]
    /\ UNCHANGED <<connState, readyStretch, faults, daemonSessions, daemonMessages,
                   chatStatus, chatStretch, chatLoadedIds, chatAttachIds, ordSession, ordState, ordAttempts,
                   ordLogical, ordLogical1Id, ordLogical2Id, ordEndedWhileInFlight, ordSub1Stored,
                   ordRpc, ordRestoredDraft, ordLookupId, ordBSub1Stored,
                   ftPhase, ftSessionId, ftCreated, ftResume, ftError, ftNextSid, ftRefusedRetries, ftUnknownRetries,
                   ftRpc, pollState, pollCancelling, pollStretch, pollBudget,
                   pollConnectedTicks, pollOfflineTicks, transientErrors>>

\* Explicit resend of B's restored draft (symmetric with A).
OrdinaryResendRestoredDraftB ==
    /\ EnableOrdinary
    /\ AllowConcurrentOrdinary
    /\ ordSession /= None
    /\ chatStatus[ordSession] = "Ready"
    /\ connState = "Ready"
    /\ chatStretch[ordSession] = readyStretch
    /\ ordRpcB.id = None
    /\ ordBState = "RetryShown"
    /\ ordBRestoredDraft.present
    /\ HeadIs(restoredQueue, "B")
    /\ ordBAttempts < 2
    /\ LET reuse == (BugMode /= "no_unanswered_reuse_288377fb") /\ ordBRestoredDraft.retryId /= None
           mid == IF reuse THEN ordBRestoredDraft.retryId ELSE OrdBId(ordBAttempts + 1)
           claimTok == OrdBClaim(ordBAttempts + 1)
       IN /\ ordBRestoredDraft' = NoRestoredDraft
          /\ restoredQueue' = Tail(restoredQueue)
          /\ ordBLookupId' = None
          /\ unanswered' = IF UseLegacySlot THEN [unanswered EXCEPT ![ordSession] = claimTok] ELSE unanswered
          /\ ordBAttempts' = ordBAttempts + 1
          /\ IF reuse /\ mid \in chatLoadedIds[ordSession] THEN
               /\ ordBState' = "Delivered"
               /\ ordRpcB' = NoOrdRpc
             ELSE
               /\ ordBState' = "InFlight"
               /\ ordRpcB' = [
                    id |-> mid,
                    claim |-> claimTok,
                    sid |-> ordSession,
                    stretch |-> readyStretch,
                    reached |-> FALSE,
                    reply |-> None,
                    priorUncertain |-> ordBRestoredDraft.uncertain
                  ]
    /\ UNCHANGED <<connState, readyStretch, faults, daemonSessions, daemonMessages,
                   chatStatus, chatStretch, chatLoadedIds, chatAttachIds, ordSession, ordState, ordAttempts,
                   ordLogical, ordLogical1Id, ordLogical2Id, ordRetryEnded, ordEndedWhileInFlight,
                   ordSupersededByOrdinary, ordSub1Stored, ordRpc, ordRestoredDraft, ordLookupId,
                   ordBStarted, ordBLogical, ordBLogical1Id, ordBLogical2Id, ordBSub1Stored,
                   ftPhase, ftSessionId, ftCreated, ftResume, ftError, ftNextSid, ftRefusedRetries, ftUnknownRetries,
                   ftRpc, pollState, pollCancelling, pollStretch, pollBudget,
                   pollConnectedTicks, pollOfflineTicks, transientErrors>>

DaemonHandleOrdinarySend ==
    /\ ordRpc.id /= None
    /\ ordRpc.reached = FALSE
    /\ ordRpc.reply = None
    /\ connState = "Ready"
    /\ ordRpc.stretch = readyStretch
    /\ \/ /\ daemonMessages' = [daemonMessages EXCEPT ![ordRpc.sid] =
                                  AppendUnique(@, ordRpc.id, "m_ord")]
          /\ ordSub1Stored' = IF ordLogical = 1 THEN TRUE ELSE ordSub1Stored
          /\ ordRpc' = [ordRpc EXCEPT !.reached = TRUE, !.reply = "ok"]
       \/ /\ UNCHANGED <<daemonMessages, ordSub1Stored>>
          /\ ordRpc' = [ordRpc EXCEPT !.reached = TRUE, !.reply = "daemon_error"]
    /\ UNCHANGED <<connState, readyStretch, faults, daemonSessions, chatStatus, chatStretch,
                   chatLoadedIds, chatAttachIds, unanswered, ordSession, ordState, ordAttempts, ordLogical,
                   ordLogical1Id, ordLogical2Id, ordRetryEnded, ordEndedWhileInFlight,
                   ordSupersededByOrdinary, ordRestoredDraft, ordLookupId,
                   ordBStarted, ordBState, ordBAttempts, ordBLogical, ordBLogical1Id,
                   ordBLogical2Id, ordBSub1Stored, ordRpcB, ordBRestoredDraft, ordBLookupId, restoredQueue,
                   ftPhase, ftSessionId, ftCreated, ftResume, ftError, ftNextSid, ftRefusedRetries, ftUnknownRetries,
                   ftRpc, pollState, pollCancelling, pollStretch, pollBudget,
                   pollConnectedTicks, pollOfflineTicks, transientErrors>>

DaemonHandleOrdinaryB ==
    /\ ordRpcB.id /= None
    /\ ordRpcB.reached = FALSE
    /\ ordRpcB.reply = None
    /\ connState = "Ready"
    /\ ordRpcB.stretch = readyStretch
    /\ \/ /\ daemonMessages' = [daemonMessages EXCEPT ![ordRpcB.sid] =
                                  AppendUnique(@, ordRpcB.id, "m_ord_b")]
          /\ ordBSub1Stored' = IF ordBLogical = 1 THEN TRUE ELSE ordBSub1Stored
          /\ ordRpcB' = [ordRpcB EXCEPT !.reached = TRUE, !.reply = "ok"]
       \/ /\ UNCHANGED <<daemonMessages, ordBSub1Stored>>
          /\ ordRpcB' = [ordRpcB EXCEPT !.reached = TRUE, !.reply = "daemon_error"]
    /\ UNCHANGED <<connState, readyStretch, faults, daemonSessions, chatStatus, chatStretch,
                   chatLoadedIds, chatAttachIds, unanswered, ordSession, ordState, ordAttempts, ordLogical,
                   ordLogical1Id, ordLogical2Id, ordRetryEnded, ordEndedWhileInFlight,
                   ordSupersededByOrdinary, ordSub1Stored, ordRpc, ordRestoredDraft, ordLookupId,
                   ordBStarted, ordBState, ordBAttempts, ordBLogical, ordBLogical1Id,
                   ordBLogical2Id, ordBRestoredDraft, ordBLookupId, restoredQueue,
                   ftPhase, ftSessionId, ftCreated, ftResume, ftError, ftNextSid, ftRefusedRetries, ftUnknownRetries,
                   ftRpc, pollState, pollCancelling, pollStretch, pollBudget,
                   pollConnectedTicks, pollOfflineTicks, transientErrors>>

OrdinaryRpcTimeout ==
    /\ faults < MaxFaults
    /\ \/ /\ ordRpc.id /= None
          /\ ordRpc.reply \in {None, "ok"}
          /\ faults' = faults + 1
          /\ ordRpc' = [ordRpc EXCEPT !.reply = "lost"]
          /\ UNCHANGED ordRpcB
       \/ /\ ordRpcB.id /= None
          /\ ordRpcB.reply \in {None, "ok"}
          /\ faults' = faults + 1
          /\ ordRpcB' = [ordRpcB EXCEPT !.reply = "lost"]
          /\ UNCHANGED ordRpc
    /\ UNCHANGED <<connState, readyStretch, daemonSessions, daemonMessages, chatStatus,
                   chatStretch, chatLoadedIds, chatAttachIds, unanswered, ordSession, ordState, ordAttempts,
                   ordLogical, ordLogical1Id, ordLogical2Id, ordRetryEnded, ordEndedWhileInFlight,
                   ordSupersededByOrdinary, ordSub1Stored, ordRestoredDraft, ordLookupId,
                   ordBStarted, ordBState, ordBAttempts, ordBLogical, ordBLogical1Id,
                   ordBLogical2Id, ordBSub1Stored, ordBRestoredDraft, ordBLookupId, restoredQueue,
                   ftPhase, ftSessionId, ftCreated, ftResume, ftError, ftNextSid, ftRefusedRetries, ftUnknownRetries,
                   ftRpc, pollState, pollCancelling, pollStretch, pollBudget,
                   pollConnectedTicks, pollOfflineTicks, transientErrors>>

OrdinaryPostFinish ==
    /\ ordRpc.id /= None
    /\ ordRpc.reply /= None
    /\ ordRpc' = NoOrdRpc
    /\ IF ordRpc.reply = "ok" THEN
         /\ ordState' = "Delivered"
         /\ chatLoadedIds' = [chatLoadedIds EXCEPT ![ordRpc.sid] = @ \cup {ordRpc.id}]
         /\ UNCHANGED <<ordAttempts, unanswered, ordRestoredDraft, ordBRestoredDraft, restoredQueue, ordLookupId>>
       ELSE IF ordRpc.reply = "daemon_error" THEN
         /\ ordState' = "RetryShown"
         /\ ordRestoredDraft' = NoRestoredDraft
         /\ UNCHANGED <<ordAttempts, chatLoadedIds, unanswered, ordBRestoredDraft, restoredQueue, ordLookupId>>
       ELSE IF ordRpc.reply = "pre_send_not_connected" THEN
         /\ UNCHANGED <<chatLoadedIds, unanswered, ordLookupId>>
         /\ IF ordRpc.priorUncertain THEN
              LET collided == BugMode = "merge_restored_drafts" /\ Len(restoredQueue) > 0
                  dropRetry == BugMode = "drop_retry_on_presend_not_connected" \/ collided
              IN /\ ordState' = "RetryShown"
                 /\ ordAttempts' = IF ordAttempts > 0 THEN ordAttempts - 1 ELSE 0
                 /\ ordRestoredDraft' = [present |-> TRUE, originalId |-> ordRpc.id, retryId |-> IF dropRetry THEN None ELSE ordRpc.id, uncertain |-> TRUE]
                 /\ ordBRestoredDraft' = IF collided THEN [ordBRestoredDraft EXCEPT !.retryId = None] ELSE ordBRestoredDraft
                 /\ restoredQueue' = EnqueueRestored(restoredQueue, "A")
            ELSE
              /\ ordState' = "RetryShown"
              /\ ordRestoredDraft' = NoRestoredDraft
              /\ UNCHANGED <<ordAttempts, ordBRestoredDraft, restoredQueue>>
       ELSE
         /\ UNCHANGED <<ordAttempts, chatLoadedIds>>
         /\ unanswered' = IF UseLegacySlot /\ unanswered[ordRpc.sid] = ordRpc.claim
                          THEN [unanswered EXCEPT ![ordRpc.sid] = ordRpc.id]
                          ELSE unanswered
         /\ LET collided == BugMode = "merge_restored_drafts" /\ Len(restoredQueue) > 0
            IN \/ /\ ordState' = "RetryShown"
                  /\ ordRestoredDraft' = [present |-> TRUE, originalId |-> ordRpc.id, retryId |-> IF collided THEN None ELSE ordRpc.id, uncertain |-> TRUE]
                  /\ ordBRestoredDraft' = IF collided THEN [ordBRestoredDraft EXCEPT !.retryId = None] ELSE ordBRestoredDraft
                  /\ restoredQueue' = EnqueueRestored(restoredQueue, "A")
                  /\ ordLookupId' = None
               \/ /\ AllowConcurrentOrdinary
                  /\ ftPhase = "Refused"
                  /\ ordState' = "LookupPending"
                  /\ ordRestoredDraft' = NoRestoredDraft
                  /\ ordLookupId' = ordRpc.id
                  /\ UNCHANGED <<ordBRestoredDraft, restoredQueue>>
    /\ UNCHANGED <<connState, readyStretch, faults, daemonSessions, daemonMessages, chatStatus,
                   chatStretch, chatAttachIds, ordSession, ordLogical, ordLogical1Id,
                   ordLogical2Id, ordRetryEnded, ordEndedWhileInFlight, ordSupersededByOrdinary,
                   ordSub1Stored, ordBStarted, ordBState, ordBAttempts, ordBLogical,
                   ordBLogical1Id, ordBLogical2Id, ordBSub1Stored, ordRpcB,
                   ordBLookupId, ftPhase, ftSessionId, ftCreated, ftResume, ftError, ftNextSid,
                   ftRefusedRetries, ftUnknownRetries, ftRpc, pollState, pollCancelling, pollStretch, pollBudget,
                   pollConnectedTicks, pollOfflineTicks, transientErrors>>

OrdinaryPostBFinish ==
    /\ ordRpcB.id /= None
    /\ ordRpcB.reply /= None
    /\ ordRpcB' = NoOrdRpc
    /\ IF ordRpcB.reply = "ok" THEN
         /\ ordBState' = "Delivered"
         /\ chatLoadedIds' = [chatLoadedIds EXCEPT ![ordRpcB.sid] = @ \cup {ordRpcB.id}]
         /\ UNCHANGED <<ordBAttempts, unanswered, ordRestoredDraft, ordBRestoredDraft, restoredQueue, ordBLookupId>>
       ELSE IF ordRpcB.reply = "daemon_error" THEN
         /\ ordBState' = "RetryShown"
         /\ ordBRestoredDraft' = NoRestoredDraft
         /\ UNCHANGED <<ordBAttempts, chatLoadedIds, unanswered, ordRestoredDraft, restoredQueue, ordBLookupId>>
       ELSE IF ordRpcB.reply = "pre_send_not_connected" THEN
         /\ UNCHANGED <<chatLoadedIds, unanswered, ordBLookupId>>
         /\ IF ordRpcB.priorUncertain THEN
              LET collided == BugMode = "merge_restored_drafts" /\ Len(restoredQueue) > 0
                  dropRetry == BugMode = "drop_retry_on_presend_not_connected" \/ BugMode = "b_excluded_from_reuse" \/ collided
              IN /\ ordBState' = "RetryShown"
                 /\ ordBAttempts' = IF ordBAttempts > 0 THEN ordBAttempts - 1 ELSE 0
                 /\ ordBRestoredDraft' = [present |-> TRUE, originalId |-> ordRpcB.id, retryId |-> IF dropRetry THEN None ELSE ordRpcB.id, uncertain |-> TRUE]
                 /\ ordRestoredDraft' = IF collided THEN [ordRestoredDraft EXCEPT !.retryId = None] ELSE ordRestoredDraft
                 /\ restoredQueue' = EnqueueRestored(restoredQueue, "B")
            ELSE
              /\ ordBState' = "RetryShown"
              /\ ordBRestoredDraft' = NoRestoredDraft
              /\ UNCHANGED <<ordBAttempts, ordRestoredDraft, restoredQueue>>
       ELSE
         /\ UNCHANGED <<ordBAttempts, chatLoadedIds>>
         /\ unanswered' = IF UseLegacySlot /\ unanswered[ordRpcB.sid] = ordRpcB.claim
                          THEN [unanswered EXCEPT ![ordRpcB.sid] = ordRpcB.id]
                          ELSE unanswered
         /\ LET collided == BugMode = "merge_restored_drafts" /\ Len(restoredQueue) > 0
                bRetryId == IF BugMode = "b_excluded_from_reuse" \/ collided THEN None ELSE ordRpcB.id
            IN \/ /\ ordBState' = "RetryShown"
                  /\ ordBRestoredDraft' = [present |-> TRUE, originalId |-> ordRpcB.id, retryId |-> bRetryId, uncertain |-> TRUE]
                  /\ ordRestoredDraft' = IF collided THEN [ordRestoredDraft EXCEPT !.retryId = None] ELSE ordRestoredDraft
                  /\ restoredQueue' = EnqueueRestored(restoredQueue, "B")
                  /\ ordBLookupId' = None
               \/ /\ ftPhase = "Refused"
                  /\ ordBState' = "LookupPending"
                  /\ ordBRestoredDraft' = NoRestoredDraft
                  /\ ordBLookupId' = ordRpcB.id
                  /\ UNCHANGED <<ordRestoredDraft, restoredQueue>>
    /\ UNCHANGED <<connState, readyStretch, faults, daemonSessions, daemonMessages, chatStatus,
                   chatStretch, chatAttachIds, ordSession, ordState, ordAttempts, ordLogical, ordLogical1Id,
                   ordLogical2Id, ordRetryEnded, ordEndedWhileInFlight, ordSupersededByOrdinary,
                   ordSub1Stored, ordRpc, ordLookupId,
                   ordBStarted, ordBLogical, ordBLogical1Id, ordBLogical2Id,
                   ordBSub1Stored, ftPhase, ftSessionId, ftCreated, ftResume, ftError, ftNextSid,
                   ftRefusedRetries, ftUnknownRetries, ftRpc, pollState, pollCancelling, pollStretch, pollBudget,
                   pollConnectedTicks, pollOfflineTicks, transientErrors>>

\* Per-attempt replacement lookup completion for A (independent of B).
OrdinaryLookupFinishA ==
    /\ ordState = "LookupPending"
    /\ ordSession /= None
    /\ connState = "Ready"
    /\ ordSession \in daemonSessions
    /\ ordLookupId' = None
    /\ LET collided == BugMode = "merge_restored_drafts" /\ Len(restoredQueue) > 0
       IN IF BugMode = "shared_lookup_slot" /\ unanswered[ordSession] /= ordLookupId THEN
            /\ ordState' = IF HasMsgId(daemonMessages[ordSession], ordLookupId) THEN "Delivered" ELSE "DraftLost"
            /\ ordRestoredDraft' = NoRestoredDraft
            /\ UNCHANGED <<ordBRestoredDraft, restoredQueue>>
          ELSE IF HasMsgId(daemonMessages[ordSession], ordLookupId) THEN
            \/ /\ ordState' = "Delivered"
               /\ ordRestoredDraft' = NoRestoredDraft
               /\ UNCHANGED <<ordBRestoredDraft, restoredQueue>>
            \/ /\ ordState' = "RetryShown"
               /\ ordRestoredDraft' = [present |-> TRUE, originalId |-> ordLookupId, retryId |-> IF collided THEN None ELSE ordLookupId, uncertain |-> TRUE]
               /\ ordBRestoredDraft' = IF collided THEN [ordBRestoredDraft EXCEPT !.retryId = None] ELSE ordBRestoredDraft
               /\ restoredQueue' = EnqueueRestored(restoredQueue, "A")
          ELSE
            \/ /\ ordState' = "RetryShown"
               /\ ordRestoredDraft' = [present |-> TRUE, originalId |-> ordLookupId, retryId |-> None, uncertain |-> FALSE]
               /\ ordBRestoredDraft' = IF collided THEN [ordBRestoredDraft EXCEPT !.retryId = None] ELSE ordBRestoredDraft
               /\ restoredQueue' = EnqueueRestored(restoredQueue, "A")
            \/ /\ ordState' = "RetryShown"
               /\ ordRestoredDraft' = [present |-> TRUE, originalId |-> ordLookupId, retryId |-> IF collided THEN None ELSE ordLookupId, uncertain |-> TRUE]
               /\ ordBRestoredDraft' = IF collided THEN [ordBRestoredDraft EXCEPT !.retryId = None] ELSE ordBRestoredDraft
               /\ restoredQueue' = EnqueueRestored(restoredQueue, "A")
    /\ UNCHANGED <<connState, readyStretch, faults, daemonSessions, daemonMessages, chatStatus,
                   chatStretch, chatLoadedIds, chatAttachIds, unanswered, ordSession, ordAttempts, ordLogical,
                   ordLogical1Id, ordLogical2Id, ordRetryEnded, ordEndedWhileInFlight,
                   ordSupersededByOrdinary, ordSub1Stored, ordRpc,
                   ordBStarted, ordBState, ordBAttempts, ordBLogical, ordBLogical1Id,
                   ordBLogical2Id, ordBSub1Stored, ordRpcB, ordBLookupId,
                   ftPhase, ftSessionId, ftCreated, ftResume, ftError, ftNextSid, ftRefusedRetries, ftUnknownRetries,
                   ftRpc, pollState, pollCancelling, pollStretch, pollBudget,
                   pollConnectedTicks, pollOfflineTicks, transientErrors>>

\* Per-attempt replacement lookup completion for B (symmetric with A; independent of A).
OrdinaryLookupFinishB ==
    /\ ordBState = "LookupPending"
    /\ ordSession /= None
    /\ connState = "Ready"
    /\ ordSession \in daemonSessions
    /\ ordBLookupId' = None
    /\ LET collided == BugMode = "merge_restored_drafts" /\ Len(restoredQueue) > 0
           bRetryId == IF BugMode = "b_excluded_from_reuse" \/ collided THEN None ELSE ordBLookupId
       IN IF BugMode = "shared_lookup_slot" /\ unanswered[ordSession] /= ordBLookupId THEN
            /\ ordBState' = IF HasMsgId(daemonMessages[ordSession], ordBLookupId) THEN "Delivered" ELSE "DraftLost"
            /\ ordBRestoredDraft' = NoRestoredDraft
            /\ UNCHANGED <<ordRestoredDraft, restoredQueue>>
          ELSE IF HasMsgId(daemonMessages[ordSession], ordBLookupId) THEN
            \/ /\ ordBState' = "Delivered"
               /\ ordBRestoredDraft' = NoRestoredDraft
               /\ UNCHANGED <<ordRestoredDraft, restoredQueue>>
            \/ /\ ordBState' = "RetryShown"
               /\ ordBRestoredDraft' = [present |-> TRUE, originalId |-> ordBLookupId, retryId |-> bRetryId, uncertain |-> TRUE]
               /\ ordRestoredDraft' = IF collided THEN [ordRestoredDraft EXCEPT !.retryId = None] ELSE ordRestoredDraft
               /\ restoredQueue' = EnqueueRestored(restoredQueue, "B")
          ELSE
            \/ /\ ordBState' = "RetryShown"
               /\ ordBRestoredDraft' = [present |-> TRUE, originalId |-> ordBLookupId, retryId |-> None, uncertain |-> FALSE]
               /\ ordRestoredDraft' = IF collided THEN [ordRestoredDraft EXCEPT !.retryId = None] ELSE ordRestoredDraft
               /\ restoredQueue' = EnqueueRestored(restoredQueue, "B")
            \/ /\ ordBState' = "RetryShown"
               /\ ordBRestoredDraft' = [present |-> TRUE, originalId |-> ordBLookupId, retryId |-> bRetryId, uncertain |-> TRUE]
               /\ ordRestoredDraft' = IF collided THEN [ordRestoredDraft EXCEPT !.retryId = None] ELSE ordRestoredDraft
               /\ restoredQueue' = EnqueueRestored(restoredQueue, "B")
    /\ UNCHANGED <<connState, readyStretch, faults, daemonSessions, daemonMessages, chatStatus,
                   chatStretch, chatLoadedIds, chatAttachIds, unanswered, ordSession, ordState, ordAttempts,
                   ordLogical, ordLogical1Id, ordLogical2Id, ordRetryEnded, ordEndedWhileInFlight,
                   ordSupersededByOrdinary, ordSub1Stored, ordRpc, ordLookupId,
                   ordBStarted, ordBAttempts, ordBLogical, ordBLogical1Id, ordBLogical2Id,
                   ordBSub1Stored, ordRpcB,
                   ftPhase, ftSessionId, ftCreated, ftResume, ftError, ftNextSid, ftRefusedRetries, ftUnknownRetries,
                   ftRpc, pollState, pollCancelling, pollStretch, pollBudget,
                   pollConnectedTicks, pollOfflineTicks, transientErrors>>

FirstTurnCreate ==
    /\ EnableFirstTurn
    /\ ftPhase \in {"NotStarted", "Failed"}
    /\ ftNextSid <= 2
    /\ ftRpc.op = None
    /\ pollState = "Idle"
    /\ ftSessionId' = FirstSid(ftNextSid)
    /\ ftNextSid' = ftNextSid + 1
    /\ ftPhase' = "Creating"
    /\ ftCreated' = FALSE
    /\ ftResume' = FALSE
    /\ ftError' = FALSE
    /\ UNCHANGED <<connState, readyStretch, faults, daemonSessions, daemonMessages, chatStatus,
                   chatStretch, chatLoadedIds, chatAttachIds, unanswered, ordSession, ordState, ordAttempts,
                   ordLogical, ordLogical1Id, ordLogical2Id, ordRetryEnded, ordEndedWhileInFlight,
                   ordSupersededByOrdinary, ordSub1Stored, ordRpc, ordRestoredDraft, ordLookupId,
                   ordBStarted, ordBState, ordBAttempts, ordBLogical, ordBLogical1Id,
                   ordBLogical2Id, ordBSub1Stored, ordRpcB, ordBRestoredDraft, ordBLookupId, restoredQueue,
                   ftRefusedRetries, ftUnknownRetries, ftRpc, pollState, pollCancelling, pollStretch,
                   pollBudget, pollConnectedTicks, pollOfflineTicks, transientErrors>>

FirstTurnStartSend ==
    /\ ftPhase = "Creating"
    /\ ftRpc.op = None
    /\ IF connState = "Offline" THEN
         /\ ftPhase' = "Failed"
         /\ UNCHANGED ftRpc
       ELSE
         /\ ftRpc' = [op |-> "init", sid |-> ftSessionId, stretch |-> readyStretch, reached |-> FALSE, reply |-> None]
         /\ UNCHANGED ftPhase
    /\ UNCHANGED <<connState, readyStretch, faults, daemonSessions, daemonMessages, chatStatus,
                   chatStretch, chatLoadedIds, chatAttachIds, unanswered, ordSession, ordState, ordAttempts,
                   ordLogical, ordLogical1Id, ordLogical2Id, ordRetryEnded, ordEndedWhileInFlight,
                   ordSupersededByOrdinary, ordSub1Stored, ordRpc, ordRestoredDraft, ordLookupId,
                   ordBStarted, ordBState, ordBAttempts, ordBLogical, ordBLogical1Id,
                   ordBLogical2Id, ordBSub1Stored, ordRpcB, ordBRestoredDraft, ordBLookupId, restoredQueue,
                   ftSessionId, ftCreated, ftResume, ftError, ftNextSid, ftRefusedRetries, ftUnknownRetries,
                   pollState, pollCancelling, pollStretch, pollBudget, pollConnectedTicks,
                   pollOfflineTicks, transientErrors>>

DaemonHandleInit ==
    /\ ftRpc.op = "init"
    /\ ftRpc.reached = FALSE
    /\ ftRpc.reply = None
    /\ connState = "Ready"
    /\ ftRpc.stretch = readyStretch
    /\ \/ /\ daemonSessions' = daemonSessions \cup {ftRpc.sid}
          /\ ftRpc' = [ftRpc EXCEPT !.reached = TRUE, !.reply = "ok"]
       \/ /\ UNCHANGED daemonSessions
          /\ ftRpc' = [ftRpc EXCEPT !.reached = TRUE, !.reply = "daemon_error"]
    /\ UNCHANGED <<connState, readyStretch, faults, daemonMessages, chatStatus, chatStretch,
                   chatLoadedIds, chatAttachIds, unanswered, ordSession, ordState, ordAttempts, ordLogical,
                   ordLogical1Id, ordLogical2Id, ordRetryEnded, ordEndedWhileInFlight,
                   ordSupersededByOrdinary, ordSub1Stored, ordRpc, ordRestoredDraft, ordLookupId,
                   ordBStarted, ordBState, ordBAttempts, ordBLogical, ordBLogical1Id,
                   ordBLogical2Id, ordBSub1Stored, ordRpcB, ordBRestoredDraft, ordBLookupId, restoredQueue,
                   ftPhase, ftSessionId, ftCreated, ftResume, ftError, ftNextSid, ftRefusedRetries, ftUnknownRetries,
                   pollState, pollCancelling, pollStretch, pollBudget, pollConnectedTicks,
                   pollOfflineTicks, transientErrors>>

FirstTurnRpcTimeout ==
    /\ ftRpc.op \in {"init", "add"}
    /\ ftRpc.reply \in {None, "ok"}
    /\ faults < MaxFaults
    /\ faults' = faults + 1
    /\ ftRpc' = [ftRpc EXCEPT !.reply = "lost"]
    /\ UNCHANGED <<connState, readyStretch, daemonSessions, daemonMessages, chatStatus,
                   chatStretch, chatLoadedIds, chatAttachIds, unanswered, ordSession, ordState, ordAttempts,
                   ordLogical, ordLogical1Id, ordLogical2Id, ordRetryEnded, ordEndedWhileInFlight,
                   ordSupersededByOrdinary, ordSub1Stored, ordRpc, ordRestoredDraft, ordLookupId,
                   ordBStarted, ordBState, ordBAttempts, ordBLogical, ordBLogical1Id,
                   ordBLogical2Id, ordBSub1Stored, ordRpcB, ordBRestoredDraft, ordBLookupId, restoredQueue,
                   ftPhase, ftSessionId, ftCreated, ftResume, ftError, ftNextSid,
                   ftRefusedRetries, ftUnknownRetries, pollState, pollCancelling, pollStretch, pollBudget,
                   pollConnectedTicks, pollOfflineTicks, transientErrors>>

FirstTurnStartFinish ==
    /\ ftPhase = "Creating"
    /\ ftRpc.op = "init"
    /\ ftRpc.reply /= None
    /\ ftRpc' = NoFtRpc
    /\ IF ftRpc.reply = "ok" THEN
         /\ ftPhase' = "Created"
         /\ ftCreated' = TRUE
         /\ ftResume' = FALSE
         /\ ftError' = FALSE
         /\ UNCHANGED pollBudget
       ELSE IF ftRpc.reply = "daemon_error" THEN
         /\ ftPhase' = "Failed"
         /\ UNCHANGED <<ftCreated, ftResume, ftError, pollBudget>>
       ELSE IF BugMode = "fail_on_start_drop_a66efdd5" THEN
         /\ ftPhase' = "Failed"
         /\ UNCHANGED <<ftCreated, ftResume, ftError, pollBudget>>
       ELSE
         /\ ftPhase' = "Unknown"
         /\ ftCreated' = FALSE
         /\ ftResume' = TRUE
         /\ ftError' = FALSE
         /\ pollBudget' = StartCheckBudget
    /\ UNCHANGED <<connState, readyStretch, faults, daemonSessions, daemonMessages, chatStatus,
                   chatStretch, chatLoadedIds, chatAttachIds, unanswered, ordSession, ordState, ordAttempts,
                   ordLogical, ordLogical1Id, ordLogical2Id, ordRetryEnded, ordEndedWhileInFlight,
                   ordSupersededByOrdinary, ordSub1Stored, ordRpc, ordRestoredDraft, ordLookupId,
                   ordBStarted, ordBState, ordBAttempts, ordBLogical, ordBLogical1Id,
                   ordBLogical2Id, ordBSub1Stored, ordRpcB, ordBRestoredDraft, ordBLookupId, restoredQueue,
                   ftSessionId, ftNextSid, ftRefusedRetries, ftUnknownRetries, pollState, pollCancelling,
                   pollStretch, pollConnectedTicks, pollOfflineTicks, transientErrors>>

FirstTurnDeliverStart ==
    /\ ftPhase = "Created"
    /\ ftRpc.op = None
    /\ \/ /\ chatStatus[ftSessionId] = "Ready"
          /\ connState = "Ready"
          /\ chatStretch[ftSessionId] = readyStretch
          /\ (AllowOverlappingDurableSend \/ ~(ordSession = ftSessionId /\ ordState = "InFlight"))
          /\ ftPhase' = "Delivering"
          /\ ftRpc' = [
               op |-> "add",
               sid |-> ftSessionId,
               stretch |-> readyStretch,
               reached |-> FALSE,
               reply |-> None
             ]
          /\ unanswered' = IF BugMode = "durable_keeps_unanswered_8690eb3b"
                           THEN unanswered
                           ELSE [unanswered EXCEPT ![ftSessionId] = None]
          /\ ordRetryEnded' = IF ordSession = ftSessionId /\ ordState \in {"InFlight", "RetryShown", "Delivered"}
                              THEN TRUE
                              ELSE ordRetryEnded
          /\ ordEndedWhileInFlight' = IF ordSession = ftSessionId /\ ordState = "InFlight"
                                      THEN TRUE
                                      ELSE ordEndedWhileInFlight
       \/ /\ chatStatus[ftSessionId] \in {"Connecting", "Loaded"}
          /\ connState = "Offline"
          /\ ftPhase' = "Refused"
          /\ UNCHANGED <<ftRpc, unanswered, ordRetryEnded, ordEndedWhileInFlight>>
    /\ UNCHANGED <<connState, readyStretch, faults, daemonSessions, daemonMessages, chatStatus,
                   chatStretch, chatLoadedIds, chatAttachIds, ordSession, ordState, ordAttempts, ordLogical,
                   ordLogical1Id, ordLogical2Id, ordSupersededByOrdinary, ordSub1Stored, ordRpc,
                   ordRestoredDraft, ordLookupId,
                   ordBStarted, ordBState, ordBAttempts, ordBLogical, ordBLogical1Id,
                   ordBLogical2Id, ordBSub1Stored, ordRpcB, ordBRestoredDraft, ordBLookupId, restoredQueue,
                   ftSessionId, ftCreated, ftResume, ftError, ftNextSid, ftRefusedRetries, ftUnknownRetries, pollState,
                   pollCancelling, pollStretch, pollBudget, pollConnectedTicks,
                   pollOfflineTicks, transientErrors>>

DaemonHandleFirstAdd ==
    /\ ftRpc.op = "add"
    /\ ftRpc.reached = FALSE
    /\ ftRpc.reply = None
    /\ connState = "Ready"
    /\ ftRpc.stretch = readyStretch
    /\ \/ /\ ftRpc.sid \in daemonSessions
          /\ daemonMessages' = [daemonMessages EXCEPT ![ftRpc.sid] =
                                  AppendUnique(@, "m_first", "m_first")]
          /\ ftRpc' = [ftRpc EXCEPT !.reached = TRUE, !.reply = "ok"]
       \/ /\ UNCHANGED daemonMessages
          /\ ftRpc' = [ftRpc EXCEPT !.reached = TRUE, !.reply = "daemon_error"]
    /\ UNCHANGED <<connState, readyStretch, faults, daemonSessions, chatStatus, chatStretch,
                   chatLoadedIds, chatAttachIds, unanswered, ordSession, ordState, ordAttempts, ordLogical,
                   ordLogical1Id, ordLogical2Id, ordRetryEnded, ordEndedWhileInFlight,
                   ordSupersededByOrdinary, ordSub1Stored, ordRpc, ordRestoredDraft, ordLookupId,
                   ordBStarted, ordBState, ordBAttempts, ordBLogical, ordBLogical1Id,
                   ordBLogical2Id, ordBSub1Stored, ordRpcB, ordBRestoredDraft, ordBLookupId, restoredQueue,
                   ftPhase, ftSessionId, ftCreated, ftResume, ftError, ftNextSid, ftRefusedRetries, ftUnknownRetries,
                   pollState, pollCancelling, pollStretch, pollBudget, pollConnectedTicks,
                   pollOfflineTicks, transientErrors>>

FirstTurnDeliverFinish ==
    /\ ftPhase = "Delivering"
    /\ ftRpc.op = "add"
    /\ ftRpc.reply /= None
    /\ ftRpc' = NoFtRpc
    /\ IF ftRpc.reply = "ok" THEN
         /\ ftPhase' = "Delivered"
         /\ UNCHANGED <<ftCreated, ftResume, ftError, pollBudget>>
       ELSE IF ftRpc.reply = "daemon_error" THEN
         /\ ftPhase' = "Refused"
         /\ UNCHANGED <<ftCreated, ftResume, ftError, pollBudget>>
       ELSE
         /\ ftPhase' = "Unknown"
         /\ ftCreated' = TRUE
         /\ ftResume' = FALSE
         /\ ftError' = FALSE
         /\ pollBudget' = StartCheckBudget
    /\ UNCHANGED <<connState, readyStretch, faults, daemonSessions, daemonMessages, chatStatus,
                   chatStretch, chatLoadedIds, chatAttachIds, unanswered, ordSession, ordState, ordAttempts,
                   ordLogical, ordLogical1Id, ordLogical2Id, ordRetryEnded, ordEndedWhileInFlight,
                   ordSupersededByOrdinary, ordSub1Stored, ordRpc, ordRestoredDraft, ordLookupId,
                   ordBStarted, ordBState, ordBAttempts, ordBLogical, ordBLogical1Id,
                   ordBLogical2Id, ordBSub1Stored, ordRpcB, ordBRestoredDraft, ordBLookupId, restoredQueue,
                   ftSessionId, ftNextSid, ftRefusedRetries, ftUnknownRetries, pollState, pollCancelling,
                   pollStretch, pollConnectedTicks, pollOfflineTicks,
                   transientErrors>>

FirstTurnRetryRefused ==
    /\ ftPhase = "Refused"
    /\ chatStatus[ftSessionId] = "Ready"
    /\ connState = "Ready"
    /\ chatStretch[ftSessionId] = readyStretch
    /\ (AllowOverlappingDurableSend \/ ~(ordSession = ftSessionId /\ ordState = "InFlight"))
    /\ ftRpc.op = None
    /\ ftRefusedRetries < 1
    /\ ftRefusedRetries' = ftRefusedRetries + 1
    /\ ftPhase' = "Delivering"
    /\ ftRpc' = [
         op |-> "add",
         sid |-> ftSessionId,
         stretch |-> readyStretch,
         reached |-> FALSE,
         reply |-> None
       ]
    /\ unanswered' = IF BugMode = "durable_keeps_unanswered_8690eb3b"
                     THEN unanswered
                     ELSE [unanswered EXCEPT ![ftSessionId] = None]
    /\ ordRetryEnded' = IF ordSession = ftSessionId /\ ordState \in {"InFlight", "RetryShown", "Delivered"}
                        THEN TRUE
                        ELSE ordRetryEnded
    /\ ordEndedWhileInFlight' = IF ordSession = ftSessionId /\ ordState = "InFlight"
                                THEN TRUE
                                ELSE ordEndedWhileInFlight
    /\ UNCHANGED <<connState, readyStretch, faults, daemonSessions, daemonMessages, chatStatus,
                   chatStretch, chatLoadedIds, chatAttachIds, ordSession, ordState, ordAttempts, ordLogical,
                   ordLogical1Id, ordLogical2Id, ordSupersededByOrdinary, ordSub1Stored, ordRpc,
                   ordRestoredDraft, ordLookupId,
                   ordBStarted, ordBState, ordBAttempts, ordBLogical, ordBLogical1Id,
                   ordBLogical2Id, ordBSub1Stored, ordRpcB, ordBRestoredDraft, ordBLookupId, restoredQueue,
                   ftSessionId, ftCreated, ftResume, ftError, ftNextSid, ftUnknownRetries, pollState, pollCancelling,
                   pollStretch, pollBudget, pollConnectedTicks, pollOfflineTicks,
                   transientErrors>>

FirstTurnRetryUnknown ==
    /\ ftPhase = "Unknown"
    /\ ftError = TRUE
    /\ pollState = "Idle"
    /\ ftUnknownRetries < 1
    /\ ftUnknownRetries' = ftUnknownRetries + 1
    /\ ftError' = FALSE
    /\ pollBudget' = StartCheckBudget
    /\ UNCHANGED <<connState, readyStretch, faults, daemonSessions, daemonMessages, chatStatus,
                   chatStretch, chatLoadedIds, chatAttachIds, unanswered, ordSession, ordState, ordAttempts,
                   ordLogical, ordLogical1Id, ordLogical2Id, ordRetryEnded, ordEndedWhileInFlight,
                   ordSupersededByOrdinary, ordSub1Stored, ordRpc, ordRestoredDraft, ordLookupId,
                   ordBStarted, ordBState, ordBAttempts, ordBLogical, ordBLogical1Id,
                   ordBLogical2Id, ordBSub1Stored, ordRpcB, ordBRestoredDraft, ordBLookupId, restoredQueue,
                   ftPhase, ftSessionId, ftCreated, ftResume, ftNextSid, ftRefusedRetries, ftRpc,
                   pollState, pollCancelling, pollStretch, pollConnectedTicks,
                   pollOfflineTicks, transientErrors>>

PollEnterStretch ==
    /\ ftPhase = "Unknown"
    /\ ftError = FALSE
    /\ pollState = "Idle"
    /\ connState = "Ready"
    /\ IF BudgetActive /\ pollBudget = 0 THEN
         /\ ftError' = TRUE
         /\ UNCHANGED <<pollState, pollCancelling, pollStretch, pollConnectedTicks, pollOfflineTicks>>
       ELSE
         /\ pollStretch' = readyStretch
         /\ pollCancelling' = FALSE
         /\ pollConnectedTicks' = 0
         /\ pollOfflineTicks' = 0
         /\ pollState' \in IF AllowRefreshBodyBlock THEN {"Checking", "RefreshingHeaders"} ELSE {"Checking"}
         /\ UNCHANGED ftError
    /\ UNCHANGED <<connState, readyStretch, faults, daemonSessions, daemonMessages, chatStatus,
                   chatStretch, chatLoadedIds, chatAttachIds, unanswered, ordSession, ordState, ordAttempts,
                   ordLogical, ordLogical1Id, ordLogical2Id, ordRetryEnded, ordEndedWhileInFlight,
                   ordSupersededByOrdinary, ordSub1Stored, ordRpc, ordRestoredDraft, ordLookupId,
                   ordBStarted, ordBState, ordBAttempts, ordBLogical, ordBLogical1Id,
                   ordBLogical2Id, ordBSub1Stored, ordRpcB, ordBRestoredDraft, ordBLookupId, restoredQueue,
                   ftPhase, ftSessionId, ftCreated, ftResume, ftNextSid, ftRefusedRetries, ftUnknownRetries,
                   ftRpc, pollBudget, transientErrors>>

PollWorkerExit ==
    /\ \/ (pollCancelling = TRUE /\ pollState \in {"Checking", "Backoff", "RefreshingHeaders"})
       \/ (BugMode = "no_stretch_cancel_44ac58f7" /\ pollState = "Checking" /\ ~(connState = "Ready" /\ pollStretch = readyStretch))
    /\ pollState' = "AwaitingDebit"
    /\ pollCancelling' = FALSE
    /\ UNCHANGED <<connState, readyStretch, faults, daemonSessions, daemonMessages, chatStatus,
                   chatStretch, chatLoadedIds, chatAttachIds, unanswered, ordSession, ordState, ordAttempts,
                   ordLogical, ordLogical1Id, ordLogical2Id, ordRetryEnded, ordEndedWhileInFlight,
                   ordSupersededByOrdinary, ordSub1Stored, ordRpc, ordRestoredDraft, ordLookupId,
                   ordBStarted, ordBState, ordBAttempts, ordBLogical, ordBLogical1Id,
                   ordBLogical2Id, ordBSub1Stored, ordRpcB, ordBRestoredDraft, ordBLookupId, restoredQueue,
                   ftPhase, ftSessionId, ftCreated, ftResume, ftError, ftNextSid,
                   ftRefusedRetries, ftUnknownRetries, ftRpc, pollStretch, pollBudget, pollConnectedTicks,
                   pollOfflineTicks, transientErrors>>

PollRefreshHeadersArrived ==
    /\ pollState = "RefreshingHeaders"
    /\ pollCancelling = FALSE
    /\ connState = "Ready"
    /\ pollStretch = readyStretch
    /\ pollState' = "RefreshingBody"
    /\ UNCHANGED <<connState, readyStretch, faults, daemonSessions, daemonMessages, chatStatus,
                   chatStretch, chatLoadedIds, chatAttachIds, unanswered, ordSession, ordState, ordAttempts,
                   ordLogical, ordLogical1Id, ordLogical2Id, ordRetryEnded, ordEndedWhileInFlight,
                   ordSupersededByOrdinary, ordSub1Stored, ordRpc, ordRestoredDraft, ordLookupId,
                   ordBStarted, ordBState, ordBAttempts, ordBLogical, ordBLogical1Id,
                   ordBLogical2Id, ordBSub1Stored, ordRpcB, ordBRestoredDraft, ordBLookupId, restoredQueue,
                   ftPhase, ftSessionId, ftCreated, ftResume, ftError, ftNextSid,
                   ftRefusedRetries, ftUnknownRetries, ftRpc, pollCancelling, pollStretch, pollBudget,
                   pollConnectedTicks, pollOfflineTicks, transientErrors>>

PollRefreshBodyDone ==
    /\ pollState = "RefreshingBody"
    /\ IF connState = "Ready" /\ pollStretch = readyStretch /\ pollCancelling = FALSE THEN
         IF BudgetActive /\ pollConnectedTicks >= pollBudget THEN
           /\ pollState' = "Idle"
           /\ pollCancelling' = FALSE
           /\ pollStretch' = 0
           /\ pollBudget' = 0
           /\ pollConnectedTicks' = 0
           /\ pollOfflineTicks' = 0
           /\ ftError' = TRUE
         ELSE
           /\ pollState' = "Checking"
           /\ UNCHANGED <<pollCancelling, pollStretch, pollBudget, pollConnectedTicks, pollOfflineTicks, ftError>>
       ELSE
         /\ pollState' = "AwaitingDebit"
         /\ pollCancelling' = FALSE
         /\ UNCHANGED <<pollStretch, pollBudget, pollConnectedTicks, pollOfflineTicks, ftError>>
    /\ UNCHANGED <<connState, readyStretch, faults, daemonSessions, daemonMessages, chatStatus,
                   chatStretch, chatLoadedIds, chatAttachIds, unanswered, ordSession, ordState, ordAttempts,
                   ordLogical, ordLogical1Id, ordLogical2Id, ordRetryEnded, ordEndedWhileInFlight,
                   ordSupersededByOrdinary, ordSub1Stored, ordRpc, ordRestoredDraft, ordLookupId,
                   ordBStarted, ordBState, ordBAttempts, ordBLogical, ordBLogical1Id,
                   ordBLogical2Id, ordBSub1Stored, ordRpcB, ordBRestoredDraft, ordBLookupId, restoredQueue,
                   ftPhase, ftSessionId, ftCreated, ftResume, ftNextSid, ftRefusedRetries, ftUnknownRetries,
                   ftRpc, transientErrors>>

PollCheckSuccess ==
    /\ pollState = "Checking"
    /\ pollCancelling = FALSE
    /\ connState = "Ready"
    /\ pollStretch = readyStretch
    /\ pollState' = "Idle"
    /\ pollCancelling' = FALSE
    /\ pollStretch' = 0
    /\ pollConnectedTicks' = 0
    /\ pollOfflineTicks' = 0
    /\ IF ftSessionId \notin daemonSessions THEN
         /\ ftPhase' = "Failed"
         /\ UNCHANGED <<ftCreated, ftResume>>
       ELSE IF HasMsgId(daemonMessages[ftSessionId], "m_first") THEN
         \/ /\ ftPhase' = "Delivered"
            /\ UNCHANGED <<ftCreated, ftResume>>
         \/ /\ ftPhase' = "Refused"
            /\ ftCreated' = TRUE
            /\ ftResume' = FALSE
       ELSE IF ftResume THEN
         \/ /\ ftPhase' = "Created"
            /\ ftCreated' = TRUE
            /\ ftResume' = FALSE
         \/ /\ ftPhase' = "Refused"
            /\ ftCreated' = TRUE
            /\ ftResume' = FALSE
       ELSE
         /\ ftPhase' = "Refused"
         /\ ftCreated' = TRUE
         /\ ftResume' = FALSE
    /\ UNCHANGED <<connState, readyStretch, faults, daemonSessions, daemonMessages, chatStatus,
                   chatStretch, chatLoadedIds, chatAttachIds, unanswered, ordSession, ordState, ordAttempts,
                   ordLogical, ordLogical1Id, ordLogical2Id, ordRetryEnded, ordEndedWhileInFlight,
                   ordSupersededByOrdinary, ordSub1Stored, ordRpc, ordRestoredDraft, ordLookupId,
                   ordBStarted, ordBState, ordBAttempts, ordBLogical, ordBLogical1Id,
                   ordBLogical2Id, ordBSub1Stored, ordRpcB, ordBRestoredDraft, ordBLookupId, restoredQueue,
                   ftSessionId, ftError, ftNextSid, ftRefusedRetries, ftUnknownRetries, ftRpc, pollBudget,
                   transientErrors>>

PollCheckTransientError ==
    /\ pollState = "Checking"
    /\ pollCancelling = FALSE
    /\ connState = "Ready"
    /\ pollStretch = readyStretch
    /\ (AllowUnlimitedLoadErrors \/ transientErrors < MaxTransientErrors)
    /\ pollState' = "Backoff"
    /\ transientErrors' = IF transientErrors < MaxTransientErrors THEN transientErrors + 1 ELSE transientErrors
    /\ UNCHANGED <<connState, readyStretch, faults, daemonSessions, daemonMessages, chatStatus,
                   chatStretch, chatLoadedIds, chatAttachIds, unanswered, ordSession, ordState, ordAttempts,
                   ordLogical, ordLogical1Id, ordLogical2Id, ordRetryEnded, ordEndedWhileInFlight,
                   ordSupersededByOrdinary, ordSub1Stored, ordRpc, ordRestoredDraft, ordLookupId,
                   ordBStarted, ordBState, ordBAttempts, ordBLogical, ordBLogical1Id,
                   ordBLogical2Id, ordBSub1Stored, ordRpcB, ordBRestoredDraft, ordBLookupId, restoredQueue,
                   ftPhase, ftSessionId, ftCreated, ftResume, ftError, ftNextSid,
                   ftRefusedRetries, ftUnknownRetries, ftRpc, pollCancelling, pollStretch, pollBudget,
                   pollConnectedTicks, pollOfflineTicks>>

PollBackoffDone ==
    /\ pollState = "Backoff"
    /\ IF connState = "Ready" /\ pollStretch = readyStretch /\ pollCancelling = FALSE THEN
         /\ pollState' = "Checking"
         /\ UNCHANGED pollCancelling
       ELSE
         /\ pollState' = "AwaitingDebit"
         /\ pollCancelling' = FALSE
    /\ UNCHANGED <<connState, readyStretch, faults, daemonSessions, daemonMessages, chatStatus,
                   chatStretch, chatLoadedIds, chatAttachIds, unanswered, ordSession, ordState, ordAttempts,
                   ordLogical, ordLogical1Id, ordLogical2Id, ordRetryEnded, ordEndedWhileInFlight,
                   ordSupersededByOrdinary, ordSub1Stored, ordRpc, ordRestoredDraft, ordLookupId,
                   ordBStarted, ordBState, ordBAttempts, ordBLogical, ordBLogical1Id,
                   ordBLogical2Id, ordBSub1Stored, ordRpcB, ordBRestoredDraft, ordBLookupId, restoredQueue,
                   ftPhase, ftSessionId, ftCreated, ftResume, ftError, ftNextSid,
                   ftRefusedRetries, ftUnknownRetries, ftRpc, pollStretch, pollBudget, pollConnectedTicks,
                   pollOfflineTicks, transientErrors>>

PollDebit ==
    /\ pollState = "AwaitingDebit"
    /\ DebitAndExitPoll
    /\ UNCHANGED <<connState, readyStretch, faults, daemonSessions, daemonMessages, chatStatus,
                   chatStretch, chatLoadedIds, chatAttachIds, unanswered, ordSession, ordState, ordAttempts,
                   ordLogical, ordLogical1Id, ordLogical2Id, ordRetryEnded, ordEndedWhileInFlight,
                   ordSupersededByOrdinary, ordSub1Stored, ordRpc, ordRestoredDraft, ordLookupId,
                   ordBStarted, ordBState, ordBAttempts, ordBLogical, ordBLogical1Id,
                   ordBLogical2Id, ordBSub1Stored, ordRpcB, ordBRestoredDraft, ordBLookupId, restoredQueue,
                   ftPhase, ftSessionId, ftCreated, ftResume, ftNextSid, ftRefusedRetries, ftUnknownRetries,
                   ftRpc, transientErrors>>

ClockTick ==
    /\ pollState /= "Idle"
    /\ BudgetActive
    /\ IF connState = "Ready" /\ pollStretch = readyStretch /\ pollState /= "AwaitingDebit" /\ pollCancelling = FALSE THEN
         /\ pollConnectedTicks < pollBudget
         /\ LET nextConn == pollConnectedTicks + 1
            IN IF nextConn >= pollBudget /\ pollState /= "RefreshingBody" THEN
                 /\ pollState' = "Idle"
                 /\ pollCancelling' = FALSE
                 /\ pollStretch' = 0
                 /\ pollBudget' = 0
                 /\ pollConnectedTicks' = 0
                 /\ pollOfflineTicks' = 0
                 /\ ftError' = TRUE
               ELSE
                 /\ pollConnectedTicks' = nextConn
                 /\ UNCHANGED <<pollState, pollCancelling, pollStretch, pollBudget, pollOfflineTicks, ftError>>
       ELSE
         /\ OfflineTickAllowed
         /\ pollOfflineTicks < MaxOfflineTicks
         /\ pollOfflineTicks' = pollOfflineTicks + 1
         /\ UNCHANGED <<pollState, pollCancelling, pollStretch, pollBudget, pollConnectedTicks, ftError>>
    /\ UNCHANGED <<connState, readyStretch, faults, daemonSessions, daemonMessages, chatStatus,
                   chatStretch, chatLoadedIds, chatAttachIds, unanswered, ordSession, ordState, ordAttempts,
                   ordLogical, ordLogical1Id, ordLogical2Id, ordRetryEnded, ordEndedWhileInFlight,
                   ordSupersededByOrdinary, ordSub1Stored, ordRpc, ordRestoredDraft, ordLookupId,
                   ordBStarted, ordBState, ordBAttempts, ordBLogical, ordBLogical1Id,
                   ordBLogical2Id, ordBSub1Stored, ordRpcB, ordBRestoredDraft, ordBLookupId, restoredQueue,
                   ftPhase, ftSessionId, ftCreated, ftResume, ftNextSid, ftRefusedRetries, ftUnknownRetries,
                   ftRpc, transientErrors>>

Next ==
    \/ SocketDrop
    \/ SocketReconnect
    \/ \E s \in AllSessions : ChatObserveDisconnect(s)
    \/ \E s \in AllSessions : ChatAttachLoaded(s)
    \/ \E s \in AllSessions : ChatAttachPublish(s)
    \/ \E s \in AllSessions : OrdinaryPost(s)
    \/ \E s \in AllSessions : OrdinaryResendRestoredDraft(s)
    \/ OrdinaryPostB
    \/ OrdinaryResendRestoredDraftB
    \/ DaemonHandleOrdinarySend
    \/ DaemonHandleOrdinaryB
    \/ OrdinaryRpcTimeout
    \/ OrdinaryPostFinish
    \/ OrdinaryPostBFinish
    \/ OrdinaryLookupFinishA
    \/ OrdinaryLookupFinishB
    \/ FirstTurnCreate
    \/ FirstTurnStartSend
    \/ DaemonHandleInit
    \/ FirstTurnRpcTimeout
    \/ FirstTurnStartFinish
    \/ FirstTurnDeliverStart
    \/ DaemonHandleFirstAdd
    \/ FirstTurnDeliverFinish
    \/ FirstTurnRetryRefused
    \/ FirstTurnRetryUnknown
    \/ PollEnterStretch
    \/ PollWorkerExit
    \/ PollRefreshHeadersArrived
    \/ PollRefreshBodyDone
    \/ PollCheckSuccess
    \/ PollCheckTransientError
    \/ PollBackoffDone
    \/ PollDebit
    \/ ClockTick

Fairness ==
    /\ WF_vars(SocketReconnect)
    /\ \A s \in AllSessions : WF_vars(ChatObserveDisconnect(s))
    /\ \A s \in AllSessions : WF_vars(ChatAttachLoaded(s))
    /\ \A s \in AllSessions : WF_vars(ChatAttachPublish(s))
    /\ WF_vars(DaemonHandleOrdinarySend)
    /\ WF_vars(DaemonHandleOrdinaryB)
    /\ WF_vars(OrdinaryPostFinish)
    /\ WF_vars(OrdinaryPostBFinish)
    /\ WF_vars(OrdinaryLookupFinishA)
    /\ WF_vars(OrdinaryLookupFinishB)
    /\ WF_vars(FirstTurnStartSend)
    /\ WF_vars(DaemonHandleInit)
    /\ WF_vars(FirstTurnStartFinish)
    /\ WF_vars(FirstTurnDeliverStart)
    /\ WF_vars(DaemonHandleFirstAdd)
    /\ WF_vars(FirstTurnDeliverFinish)
    /\ WF_vars(PollEnterStretch)
    /\ WF_vars(PollWorkerExit)
    /\ WF_vars(PollRefreshHeadersArrived)
    /\ WF_vars(PollRefreshBodyDone)
    /\ WF_vars(PollBackoffDone)
    /\ WF_vars(PollDebit)
    /\ WF_vars(PollCheckSuccess \/ PollCheckTransientError)
    /\ WF_vars(ClockTick)

Spec == Init /\ [][Next]_vars /\ Fairness

TypeOK ==
    /\ connState \in {"Ready", "Offline"}
    /\ readyStretch \in 1..(MaxFaults + 1)
    /\ faults \in 0..MaxFaults
    /\ daemonSessions \subseteq AllSessions
    /\ ExistingSession \in daemonSessions
    /\ \A s \in AllSessions : chatStatus[s] \in {"Ready", "Connecting", "Loaded"}
    /\ \A s \in AllSessions : chatStretch[s] \in 0..(MaxFaults + 1)
    /\ \A s \in AllSessions : chatLoadedIds[s] \subseteq {"ord1", "ord2", "ord_b1", "ord_b2"}
    /\ \A s \in AllSessions : chatAttachIds[s] \subseteq {"ord1", "ord2", "ord_b1", "ord_b2"}
    /\ \A s \in AllSessions : unanswered[s] \in {None, "claim1", "claim2", "claim_b1", "claim_b2", "ord1", "ord2", "ord_b1", "ord_b2"}
    /\ ordSession \in {None} \cup AllSessions
    /\ ordState \in {"NotSent", "InFlight", "LookupPending", "RetryShown", "Delivered", "DraftLost"}
    /\ ordAttempts \in 0..2
    /\ ordLogical \in 0..2
    /\ ordLogical1Id \in {None, "ord1", "ord2"}
    /\ ordLogical2Id \in {None, "ord1", "ord2"}
    /\ ordRetryEnded \in BOOLEAN
    /\ ordEndedWhileInFlight \in BOOLEAN
    /\ ordSupersededByOrdinary \in BOOLEAN
    /\ ordSub1Stored \in BOOLEAN
    /\ ordRestoredDraft.present \in BOOLEAN
    /\ ordRestoredDraft.originalId \in {None, "ord1", "ord2"}
    /\ ordRestoredDraft.retryId \in {None, "ord1", "ord2"}
    /\ ordRestoredDraft.uncertain \in BOOLEAN
    /\ ordLookupId \in {None, "ord1", "ord2"}
    /\ ordBStarted \in BOOLEAN
    /\ ordBState \in {"NotSent", "InFlight", "LookupPending", "RetryShown", "Delivered", "DraftLost"}
    /\ ordBAttempts \in 0..2
    /\ ordBLogical \in 0..2
    /\ ordBLogical1Id \in {None, "ord_b1", "ord_b2"}
    /\ ordBLogical2Id \in {None, "ord_b1", "ord_b2"}
    /\ ordBSub1Stored \in BOOLEAN
    /\ ordBRestoredDraft.present \in BOOLEAN
    /\ ordBRestoredDraft.originalId \in {None, "ord_b1", "ord_b2"}
    /\ ordBRestoredDraft.retryId \in {None, "ord_b1", "ord_b2"}
    /\ ordBRestoredDraft.uncertain \in BOOLEAN
    /\ ordBLookupId \in {None, "ord_b1", "ord_b2"}
    /\ restoredQueue \in {<<>>, <<"A">>, <<"B">>, <<"A", "B">>, <<"B", "A">>}
    /\ (InQueue(restoredQueue, "A") <=> ordRestoredDraft.present)
    /\ (InQueue(restoredQueue, "B") <=> ordBRestoredDraft.present)
    /\ ftPhase \in {"NotStarted", "Creating", "Created", "Delivering", "Refused", "Failed", "Unknown", "Delivered"}
    /\ ftSessionId \in {None, "s1", "s2"}
    /\ ftCreated \in BOOLEAN
    /\ ftResume \in BOOLEAN
    /\ ftError \in BOOLEAN
    /\ ftNextSid \in 1..3
    /\ ftRefusedRetries \in 0..1
    /\ ftUnknownRetries \in 0..1
    /\ pollState \in {"Idle", "RefreshingHeaders", "RefreshingBody", "Checking", "Backoff", "AwaitingDebit"}
    /\ pollCancelling \in BOOLEAN
    /\ pollStretch \in 0..(MaxFaults + 1)
    /\ pollBudget \in 0..StartCheckBudget
    /\ pollConnectedTicks \in 0..StartCheckBudget
    /\ pollOfflineTicks \in 0..MaxOfflineTicks
    /\ transientErrors \in 0..MaxTransientErrors

CountText(seq, txt) ==
    Cardinality({i \in 1..Len(seq) : seq[i].text = txt})

NoDuplicateMessage ==
    \A s \in daemonSessions :
        /\ CountText(daemonMessages[s], "m_ord") <= IF s = ordSession THEN ordLogical ELSE 0
        /\ CountText(daemonMessages[s], "m_ord_b") <= IF s = ordSession THEN ordBLogical ELSE 0
        /\ CountText(daemonMessages[s], "m_first") <= 1

FirstTurnSessions == daemonSessions \ {ExistingSession}

SingleSessionNoGhost ==
    /\ Cardinality(FirstTurnSessions) <= 1
    /\ (ftPhase = "Failed" => FirstTurnSessions = {})

ExpectedOrdCount ==
    IF ordLogical = 2 /\ ordSub1Stored THEN 2 ELSE 1

ExpectedOrdBCount ==
    IF ordBLogical = 2 /\ ordBSub1Stored THEN 2 ELSE 1

DeliveredMeansDaemonHasIt ==
    /\ (ordState = "Delivered" =>
          ordSession /= None /\ CountText(daemonMessages[ordSession], "m_ord") >= ExpectedOrdCount)
    /\ (ordBState = "Delivered" =>
          ordSession /= None /\ CountText(daemonMessages[ordSession], "m_ord_b") >= ExpectedOrdBCount)
    /\ (ftPhase = "Delivered" =>
          ftSessionId \in FirstTurnSessions /\ HasText(daemonMessages[ftSessionId], "m_first"))

FreshIdForNewLogicalSend ==
    /\ (ordLogical2Id /= None => ordLogical2Id /= ordLogical1Id)
    /\ (ordBLogical2Id /= None => ordBLogical2Id /= ordBLogical1Id)

NoLookupDraftLost ==
    ordState /= "DraftLost" /\ ordBState /= "DraftLost"

FirstTurnSettled ==
    \/ ftPhase = "NotStarted"
    \/ ftPhase = "Delivered"
    \/ ftPhase = "Failed"
    \/ ftPhase = "Refused"
    \/ (ftPhase = "Unknown" /\ ftError = TRUE)

EventualDeliveryOrRetry ==
    /\ [](ordState \in {"InFlight", "LookupPending"} => <>(ordState \in {"Delivered", "RetryShown"}))
    /\ [](ordBState \in {"InFlight", "LookupPending"} => <>(ordBState \in {"Delivered", "RetryShown"}))
    /\ []((ftPhase \in {"Creating", "Created", "Delivering"} \/ (ftPhase = "Unknown" /\ ftError = FALSE))
            => <>FirstTurnSettled)

PollDebitMatchesConnectedOnly ==
    PollDebit =>
        pollBudget' = IF BudgetActive
                      THEN BudgetAfter(pollBudget, pollConnectedTicks, 0)
                      ELSE pollBudget

OfflineTimeDoesNotSpendBudget ==
    [][PollDebitMatchesConnectedOnly]_vars

PollDebitWithinConnectedStretch ==
    [][PollDebitMatchesConnectedOnly]_vars

NoStaleIdReuseAfterOverlappingDurable ==
    [][~( /\ ordRetryEnded
          /\ ordEndedWhileInFlight
          /\ ordSession /= None
          /\ ordLogical' = 2
          /\ ordLogical2Id' = ordLogical1Id
        )]_vars

NoStaleIdReuseAfterOverlappingOrdinary ==
    [][~( /\ ordRetryEnded
          /\ ordSupersededByOrdinary
          /\ ordSession /= None
          /\ ordLogical' = 2
          /\ ordLogical2Id' = ordLogical1Id
        )]_vars

RestoredDraftRetryReusesOriginalId ==
    [][ /\ (( /\ ordRestoredDraft.present
              /\ ordRestoredDraft.uncertain
              /\ ordState = "RetryShown"
              /\ ordRpc'.id /= None
              /\ ordLogical' = ordLogical
            ) => ordRpc'.id = ordRestoredDraft.originalId)
        /\ (( /\ ordBRestoredDraft.present
              /\ ordBRestoredDraft.uncertain
              /\ ordBState = "RetryShown"
              /\ ordRpcB'.id /= None
              /\ ordBLogical' = ordBLogical
            ) => ordRpcB'.id = ordBRestoredDraft.originalId)
      ]_vars

NoBExcludedFromReuse ==
    [][( /\ ordBRestoredDraft.present
         /\ ordBRestoredDraft.uncertain
         /\ ordBState = "RetryShown"
         /\ ordRpcB'.id /= None
         /\ ordBLogical' = ordBLogical
       ) => ordRpcB'.id = ordBRestoredDraft.originalId]_vars

NoBStaleReuseAfterDelivery ==
    [][( /\ ordBState = "Delivered"
         /\ ordBLogical = 1
         /\ ordBLogical' = 2
       ) => ordBLogical2Id' /= ordBLogical1Id]_vars

NoInfinitePostAddBackoffLoop ==
    ~(<>[] (ftPhase = "Unknown" /\ ~ftResume /\ ~ftError)
      /\ []<><<PollCheckTransientError>>_vars)

NoDistinctWireIdDuplicateOnRetry ==
    (ordLogical = 1 /\ ordSession /= None) =>
        Cardinality(LoadedOrdAIdsOf(daemonMessages[ordSession])) <= 1

NoReuseOfUnclearedUnansweredAfterDurable ==
    [][~( /\ ordRetryEnded
          /\ ftPhase = "Delivered"
          /\ ftSessionId /= None
          /\ unanswered[ftSessionId] \in {"ord1", "ord2"}
          /\ ordLogical' = 2
          /\ ordLogical2Id' = unanswered[ftSessionId]
          /\ ordLogical2Id' = ordLogical1Id
        )]_vars

NoFailOnLostInitWithDaemonSession ==
    [][~( /\ ftPhase = "Creating"
          /\ ftRpc.op = "init"
          /\ ftRpc.reply = "lost"
          /\ ftSessionId \in FirstTurnSessions
          /\ ftPhase' = "Failed"
        )]_vars

NoInfiniteResumeBackoffLoop ==
    ~(<>[] (ftPhase = "Unknown" /\ ftResume /\ ~ftError)
      /\ []<><<PollCheckTransientError>>_vars)

StaleBackoffIsCancellable ==
    (pollState = "Backoff" /\ ~(connState = "Ready" /\ pollStretch = readyStretch))
      => ENABLED PollWorkerExit

=============================================================================
