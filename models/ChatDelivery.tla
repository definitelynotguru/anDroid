---------------------------- MODULE ChatDelivery ----------------------------
EXTENDS Naturals, Sequences, FiniteSets

CONSTANTS
    BugMode,
    EnableOrdinary,
    EnableFirstTurn,
    OrdSessionMode,
    StartFromPersistedRefused,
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
    unanswered,
    ordSession,
    ordState,
    ordAttempts,
    ordLogical,
    ordLogical1Id,
    ordLogical2Id,
    ordRetryEnded,
    ordSub1Stored,
    ordRpc,
    ftPhase,
    ftSessionId,
    ftCreated,
    ftResume,
    ftError,
    ftNextSid,
    ftRetries,
    ftRpc,
    pollState,
    pollCancelling,
    pollStretch,
    pollBudget,
    pollConnectedTicks,
    pollOfflineTicks,
    pollOfflineCauses,
    transientErrors,
    offlineBudgetSpent

vars == <<
    connState, readyStretch, faults, daemonSessions, daemonMessages,
    chatStatus, chatStretch, chatLoadedIds, unanswered,
    ordSession, ordState, ordAttempts, ordLogical, ordLogical1Id, ordLogical2Id,
    ordRetryEnded, ordSub1Stored, ordRpc,
    ftPhase, ftSessionId, ftCreated, ftResume, ftError, ftNextSid, ftRetries, ftRpc,
    pollState, pollCancelling, pollStretch, pollBudget, pollConnectedTicks, pollOfflineTicks, pollOfflineCauses,
    transientErrors, offlineBudgetSpent
>>

ExistingSession == "s0"
AllSessions == {"s0", "s1", "s2"}
None == "none"

NoOrdRpc == [id |-> None, sid |-> None, stretch |-> 0, reached |-> FALSE, reply |-> None]
NoFtRpc == [op |-> None, sid |-> None, stretch |-> 0, reached |-> FALSE, reply |-> None]

OrdId(n) == IF n = 1 THEN "ord1" ELSE "ord2"
FirstSid(n) == IF n = 1 THEN "s1" ELSE "s2"

HasMsgId(seq, mid) ==
    \E i \in 1..Len(seq) : seq[i].id = mid

HasText(seq, txt) ==
    \E i \in 1..Len(seq) : seq[i].text = txt

AppendUnique(seq, mid, txt) ==
    IF HasMsgId(seq, mid) THEN seq ELSE Append(seq, [id |-> mid, text |-> txt])

LoadedOrdIdsOf(seq) ==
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
    ftResume /\ BugMode /= "unbounded_start_reconcile_5b478328"

AllowUnlimitedLoadErrors ==
    \/ PersistentLoadErrors = "all"
    \/ (PersistentLoadErrors = "resume_only" /\ ftResume)

OfflineTickAllowed ==
    \/ (pollState = "RefreshingBody" /\ pollCancelling = TRUE)
    \/ (BugMode = "no_stretch_cancel_44ac58f7" /\ pollState = "Backoff")
    \/ AllowCancelLagTicks

MaxOfflineTicks == 2

DebitAndExitPoll ==
    /\ pollState' = "Idle"
    /\ pollCancelling' = FALSE
    /\ pollStretch' = 0
    /\ LET elapsed == pollConnectedTicks + pollOfflineTicks
           nextBudget == IF pollBudget > elapsed THEN pollBudget - elapsed ELSE 0
       IN /\ pollBudget' = IF BudgetActive THEN nextBudget ELSE pollBudget
          /\ offlineBudgetSpent' = IF BudgetActive /\ pollOfflineTicks > 0
                                   THEN offlineBudgetSpent + pollOfflineTicks
                                   ELSE offlineBudgetSpent
          /\ ftError' = IF BudgetActive /\ nextBudget = 0 THEN TRUE ELSE ftError
    /\ pollConnectedTicks' = 0
    /\ pollOfflineTicks' = 0
    /\ pollOfflineCauses' = {}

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
    /\ unanswered = [s \in AllSessions |-> None]
    /\ ordSession = None
    /\ ordState = "NotSent"
    /\ ordAttempts = 0
    /\ ordLogical = 0
    /\ ordLogical1Id = None
    /\ ordLogical2Id = None
    /\ ordRetryEnded = FALSE
    /\ ordSub1Stored = FALSE
    /\ ordRpc = NoOrdRpc
    /\ ftPhase = IF StartFromPersistedRefused THEN "Refused" ELSE "NotStarted"
    /\ ftSessionId = IF StartFromPersistedRefused THEN "s1" ELSE None
    /\ ftCreated = StartFromPersistedRefused
    /\ ftResume = FALSE
    /\ ftError = FALSE
    /\ ftNextSid = IF StartFromPersistedRefused THEN 2 ELSE 1
    /\ ftRetries = 0
    /\ ftRpc = NoFtRpc
    /\ pollState = "Idle"
    /\ pollCancelling = FALSE
    /\ pollStretch = 0
    /\ pollBudget = StartCheckBudget
    /\ pollConnectedTicks = 0
    /\ pollOfflineTicks = 0
    /\ pollOfflineCauses = {}
    /\ transientErrors = 0
    /\ offlineBudgetSpent = 0

SocketDrop ==
    /\ connState = "Ready"
    /\ faults < MaxFaults
    /\ connState' = "Offline"
    /\ faults' = faults + 1
    /\ ordRpc' = IF ordRpc.id /= None /\ ordRpc.stretch = readyStretch /\ ordRpc.reply /= "lost"
                 THEN [ordRpc EXCEPT !.reply = "lost"]
                 ELSE ordRpc
    /\ ftRpc' = IF ftRpc.op /= None /\ ftRpc.stretch = readyStretch /\ ftRpc.reply /= "lost"
                THEN [ftRpc EXCEPT !.reply = "lost"]
                ELSE ftRpc
    /\ UNCHANGED <<readyStretch, daemonSessions, daemonMessages, chatStatus, chatStretch,
                   chatLoadedIds, unanswered, ordSession, ordState, ordAttempts, ordLogical,
                   ordLogical1Id, ordLogical2Id, ordRetryEnded, ordSub1Stored, ftPhase,
                   ftSessionId, ftCreated, ftResume, ftError, ftNextSid, ftRetries,
                   pollState, pollCancelling, pollStretch, pollBudget, pollConnectedTicks,
                   pollOfflineTicks, pollOfflineCauses, transientErrors, offlineBudgetSpent>>

SocketReconnect ==
    /\ connState = "Offline"
    /\ connState' = "Ready"
    /\ readyStretch' = readyStretch + 1
    /\ UNCHANGED <<faults, daemonSessions, daemonMessages, chatStatus, chatStretch,
                   chatLoadedIds, unanswered, ordSession, ordState, ordAttempts, ordLogical,
                   ordLogical1Id, ordLogical2Id, ordRetryEnded, ordSub1Stored, ordRpc,
                   ftPhase, ftSessionId, ftCreated, ftResume, ftError, ftNextSid, ftRetries,
                   ftRpc, pollState, pollCancelling, pollStretch, pollBudget,
                   pollConnectedTicks, pollOfflineTicks, pollOfflineCauses, transientErrors, offlineBudgetSpent>>

ChatObserveDisconnect(s) ==
    /\ s \in ActiveChatSessions
    /\ chatStatus[s] = "Ready"
    /\ (connState = "Offline" \/ chatStretch[s] /= readyStretch)
    /\ chatStatus' = [chatStatus EXCEPT ![s] = "Connecting"]
    /\ UNCHANGED <<connState, readyStretch, faults, daemonSessions, daemonMessages, chatStretch,
                   chatLoadedIds, unanswered, ordSession, ordState, ordAttempts, ordLogical,
                   ordLogical1Id, ordLogical2Id, ordRetryEnded, ordSub1Stored, ordRpc,
                   ftPhase, ftSessionId, ftCreated, ftResume, ftError, ftNextSid, ftRetries,
                   ftRpc, pollState, pollCancelling, pollStretch, pollBudget,
                   pollConnectedTicks, pollOfflineTicks, pollOfflineCauses, transientErrors, offlineBudgetSpent>>

ChatAttachReload(s) ==
    /\ s \in ActiveChatSessions
    /\ connState = "Ready"
    /\ chatStatus[s] = "Connecting"
    /\ s \in daemonSessions
    /\ chatStatus' = [chatStatus EXCEPT ![s] = "Ready"]
    /\ chatStretch' = [chatStretch EXCEPT ![s] = readyStretch]
    /\ LET loaded == LoadedOrdIdsOf(daemonMessages[s])
       IN /\ chatLoadedIds' = [chatLoadedIds EXCEPT ![s] = loaded]
          /\ ordState' \in IF s = ordSession /\ ordState = "RetryShown" /\ unanswered[s] /= None /\ unanswered[s] \in loaded
                           THEN {"Delivered", "RetryShown"}
                           ELSE {ordState}
    /\ UNCHANGED <<connState, readyStretch, faults, daemonSessions, daemonMessages, unanswered,
                   ordSession, ordAttempts, ordLogical, ordLogical1Id, ordLogical2Id,
                   ordRetryEnded, ordSub1Stored, ordRpc, ftPhase, ftSessionId, ftCreated,
                   ftResume, ftError, ftNextSid, ftRetries, ftRpc, pollState, pollCancelling,
                   pollStretch, pollBudget, pollConnectedTicks, pollOfflineTicks, pollOfflineCauses,
                   transientErrors, offlineBudgetSpent>>

OrdinaryPost(s) ==
    /\ EnableOrdinary
    /\ s \in EligibleOrdSessions
    /\ chatStatus[s] = "Ready"
    /\ ordRpc.id = None
    /\ (ordState \in {"NotSent", "RetryShown"} \/ (ordState = "Delivered" /\ ordRetryEnded))
    /\ (~StartFromPersistedRefused \/ ~ordRetryEnded \/ ftPhase = "Delivered")
    /\ ordAttempts < 2
    /\ LET isNewLogical == (ordState = "NotSent") \/ ordRetryEnded
           nextLogical == IF isNewLogical THEN ordLogical + 1 ELSE ordLogical
           reuse == (BugMode /= "no_unanswered_reuse_288377fb") /\ unanswered[s] /= None
           mid == IF reuse THEN unanswered[s] ELSE OrdId(ordAttempts + 1)
       IN /\ ordSession' = s
          /\ ordLogical' = nextLogical
          /\ ordLogical1Id' = IF nextLogical = 1 /\ ordLogical1Id = None THEN mid ELSE ordLogical1Id
          /\ ordLogical2Id' = IF nextLogical = 2 THEN mid ELSE ordLogical2Id
          /\ ordRetryEnded' = FALSE
          /\ unanswered' = [unanswered EXCEPT ![s] = None]
          /\ ordAttempts' = ordAttempts + 1
          /\ IF reuse /\ mid \in chatLoadedIds[s] THEN
               /\ ordState' = "Delivered"
               /\ ordRpc' = NoOrdRpc
             ELSE
               /\ ordState' = "InFlight"
               /\ ordRpc' = [
                    id |-> mid,
                    sid |-> s,
                    stretch |-> readyStretch,
                    reached |-> FALSE,
                    reply |-> IF connState = "Ready" /\ chatStretch[s] = readyStretch THEN None ELSE "lost"
                  ]
    /\ UNCHANGED <<connState, readyStretch, faults, daemonSessions, daemonMessages,
                   chatStatus, chatStretch, chatLoadedIds, ordSub1Stored,
                   ftPhase, ftSessionId, ftCreated, ftResume, ftError, ftNextSid, ftRetries,
                   ftRpc, pollState, pollCancelling, pollStretch, pollBudget,
                   pollConnectedTicks, pollOfflineTicks, pollOfflineCauses, transientErrors, offlineBudgetSpent>>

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
                   chatLoadedIds, unanswered, ordSession, ordState, ordAttempts, ordLogical,
                   ordLogical1Id, ordLogical2Id, ordRetryEnded, ftPhase, ftSessionId,
                   ftCreated, ftResume, ftError, ftNextSid, ftRetries, ftRpc, pollState,
                   pollCancelling, pollStretch, pollBudget, pollConnectedTicks,
                   pollOfflineTicks, pollOfflineCauses, transientErrors, offlineBudgetSpent>>

OrdinaryRpcTimeout ==
    /\ ordRpc.id /= None
    /\ ordRpc.reply \in {None, "ok"}
    /\ faults < MaxFaults
    /\ faults' = faults + 1
    /\ ordRpc' = [ordRpc EXCEPT !.reply = "lost"]
    /\ UNCHANGED <<connState, readyStretch, daemonSessions, daemonMessages, chatStatus,
                   chatStretch, chatLoadedIds, unanswered, ordSession, ordState, ordAttempts,
                   ordLogical, ordLogical1Id, ordLogical2Id, ordRetryEnded, ordSub1Stored,
                   ftPhase, ftSessionId, ftCreated, ftResume, ftError, ftNextSid, ftRetries,
                   ftRpc, pollState, pollCancelling, pollStretch, pollBudget,
                   pollConnectedTicks, pollOfflineTicks, pollOfflineCauses, transientErrors, offlineBudgetSpent>>

OrdinaryPostFinish ==
    /\ ordRpc.id /= None
    /\ ordRpc.reply /= None
    /\ ordRpc' = NoOrdRpc
    /\ IF ordRpc.reply = "ok" THEN
         /\ ordState' = "Delivered"
         /\ chatLoadedIds' = [chatLoadedIds EXCEPT ![ordRpc.sid] = @ \cup {ordRpc.id}]
         /\ UNCHANGED <<unanswered, ordRetryEnded>>
       ELSE IF ordRpc.reply = "daemon_error" THEN
         /\ ordState' = "RetryShown"
         /\ ordRetryEnded' = FALSE
         /\ UNCHANGED <<chatLoadedIds, unanswered>>
       ELSE
         /\ ordState' = "RetryShown"
         /\ ordRetryEnded' = FALSE
         /\ unanswered' = IF BugMode = "no_unanswered_reuse_288377fb"
                          THEN unanswered
                          ELSE [unanswered EXCEPT ![ordRpc.sid] = ordRpc.id]
         /\ UNCHANGED chatLoadedIds
    /\ UNCHANGED <<connState, readyStretch, faults, daemonSessions, daemonMessages, chatStatus,
                   chatStretch, ordSession, ordAttempts, ordLogical, ordLogical1Id,
                   ordLogical2Id, ordSub1Stored, ftPhase, ftSessionId, ftCreated, ftResume,
                   ftError, ftNextSid, ftRetries, ftRpc, pollState, pollCancelling,
                   pollStretch, pollBudget, pollConnectedTicks, pollOfflineTicks, pollOfflineCauses,
                   transientErrors, offlineBudgetSpent>>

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
                   chatStretch, chatLoadedIds, unanswered, ordSession, ordState, ordAttempts,
                   ordLogical, ordLogical1Id, ordLogical2Id, ordRetryEnded, ordSub1Stored,
                   ordRpc, ftRetries, ftRpc, pollState, pollCancelling, pollStretch,
                   pollBudget, pollConnectedTicks, pollOfflineTicks, pollOfflineCauses, transientErrors,
                   offlineBudgetSpent>>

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
                   chatStretch, chatLoadedIds, unanswered, ordSession, ordState, ordAttempts,
                   ordLogical, ordLogical1Id, ordLogical2Id, ordRetryEnded, ordSub1Stored,
                   ordRpc, ftSessionId, ftCreated, ftResume, ftError, ftNextSid, ftRetries,
                   pollState, pollCancelling, pollStretch, pollBudget, pollConnectedTicks,
                   pollOfflineTicks, pollOfflineCauses, transientErrors, offlineBudgetSpent>>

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
                   chatLoadedIds, unanswered, ordSession, ordState, ordAttempts, ordLogical,
                   ordLogical1Id, ordLogical2Id, ordRetryEnded, ordSub1Stored, ordRpc,
                   ftPhase, ftSessionId, ftCreated, ftResume, ftError, ftNextSid, ftRetries,
                   pollState, pollCancelling, pollStretch, pollBudget, pollConnectedTicks,
                   pollOfflineTicks, pollOfflineCauses, transientErrors, offlineBudgetSpent>>

FirstTurnRpcTimeout ==
    /\ ftRpc.op \in {"init", "add"}
    /\ ftRpc.reply \in {None, "ok"}
    /\ faults < MaxFaults
    /\ faults' = faults + 1
    /\ ftRpc' = [ftRpc EXCEPT !.reply = "lost"]
    /\ UNCHANGED <<connState, readyStretch, daemonSessions, daemonMessages, chatStatus,
                   chatStretch, chatLoadedIds, unanswered, ordSession, ordState, ordAttempts,
                   ordLogical, ordLogical1Id, ordLogical2Id, ordRetryEnded, ordSub1Stored,
                   ordRpc, ftPhase, ftSessionId, ftCreated, ftResume, ftError, ftNextSid,
                   ftRetries, pollState, pollCancelling, pollStretch, pollBudget,
                   pollConnectedTicks, pollOfflineTicks, pollOfflineCauses, transientErrors, offlineBudgetSpent>>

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
                   chatStretch, chatLoadedIds, unanswered, ordSession, ordState, ordAttempts,
                   ordLogical, ordLogical1Id, ordLogical2Id, ordRetryEnded, ordSub1Stored,
                   ordRpc, ftSessionId, ftNextSid, ftRetries, pollState, pollCancelling,
                   pollStretch, pollConnectedTicks, pollOfflineTicks, pollOfflineCauses, transientErrors,
                   offlineBudgetSpent>>

FirstTurnDeliverStart ==
    /\ ftPhase = "Created"
    /\ ftRpc.op = None
    /\ \/ /\ chatStatus[ftSessionId] = "Ready"
          /\ ftPhase' = "Delivering"
          /\ ftRpc' = [
               op |-> "add",
               sid |-> ftSessionId,
               stretch |-> readyStretch,
               reached |-> FALSE,
               reply |-> IF connState = "Ready" /\ chatStretch[ftSessionId] = readyStretch THEN None ELSE "lost"
             ]
          /\ unanswered' = IF BugMode = "durable_keeps_unanswered_8690eb3b"
                           THEN unanswered
                           ELSE [unanswered EXCEPT ![ftSessionId] = None]
          /\ ordRetryEnded' = IF ordSession = ftSessionId /\ ordState \in {"RetryShown", "Delivered"}
                              THEN TRUE
                              ELSE ordRetryEnded
       \/ /\ chatStatus[ftSessionId] = "Connecting"
          /\ connState = "Offline"
          /\ ftPhase' = "Refused"
          /\ UNCHANGED <<ftRpc, unanswered, ordRetryEnded>>
    /\ UNCHANGED <<connState, readyStretch, faults, daemonSessions, daemonMessages, chatStatus,
                   chatStretch, chatLoadedIds, ordSession, ordState, ordAttempts, ordLogical,
                   ordLogical1Id, ordLogical2Id, ordSub1Stored, ordRpc, ftSessionId,
                   ftCreated, ftResume, ftError, ftNextSid, ftRetries, pollState,
                   pollCancelling, pollStretch, pollBudget, pollConnectedTicks,
                   pollOfflineTicks, pollOfflineCauses, transientErrors, offlineBudgetSpent>>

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
                   chatLoadedIds, unanswered, ordSession, ordState, ordAttempts, ordLogical,
                   ordLogical1Id, ordLogical2Id, ordRetryEnded, ordSub1Stored, ordRpc,
                   ftPhase, ftSessionId, ftCreated, ftResume, ftError, ftNextSid, ftRetries,
                   pollState, pollCancelling, pollStretch, pollBudget, pollConnectedTicks,
                   pollOfflineTicks, pollOfflineCauses, transientErrors, offlineBudgetSpent>>

FirstTurnDeliverFinish ==
    /\ ftPhase = "Delivering"
    /\ ftRpc.op = "add"
    /\ ftRpc.reply /= None
    /\ ftRpc' = NoFtRpc
    /\ IF ftRpc.reply = "ok" THEN
         /\ ftPhase' = "Delivered"
         /\ UNCHANGED <<ftCreated, ftResume, ftError>>
       ELSE IF ftRpc.reply = "daemon_error" THEN
         /\ ftPhase' = "Refused"
         /\ UNCHANGED <<ftCreated, ftResume, ftError>>
       ELSE
         /\ ftPhase' = "Unknown"
         /\ ftCreated' = TRUE
         /\ ftResume' = FALSE
         /\ ftError' = FALSE
    /\ UNCHANGED <<connState, readyStretch, faults, daemonSessions, daemonMessages, chatStatus,
                   chatStretch, chatLoadedIds, unanswered, ordSession, ordState, ordAttempts,
                   ordLogical, ordLogical1Id, ordLogical2Id, ordRetryEnded, ordSub1Stored,
                   ordRpc, ftSessionId, ftNextSid, ftRetries, pollState, pollCancelling,
                   pollStretch, pollBudget, pollConnectedTicks, pollOfflineTicks, pollOfflineCauses,
                   transientErrors, offlineBudgetSpent>>

FirstTurnRetryRefused ==
    /\ ftPhase = "Refused"
    /\ chatStatus[ftSessionId] = "Ready"
    /\ ftRpc.op = None
    /\ ftRetries < 1
    /\ ftRetries' = ftRetries + 1
    /\ ftPhase' = "Delivering"
    /\ ftRpc' = [
         op |-> "add",
         sid |-> ftSessionId,
         stretch |-> readyStretch,
         reached |-> FALSE,
         reply |-> IF connState = "Ready" /\ chatStretch[ftSessionId] = readyStretch THEN None ELSE "lost"
       ]
    /\ unanswered' = IF BugMode = "durable_keeps_unanswered_8690eb3b"
                     THEN unanswered
                     ELSE [unanswered EXCEPT ![ftSessionId] = None]
    /\ ordRetryEnded' = IF ordSession = ftSessionId /\ ordState \in {"RetryShown", "Delivered"}
                        THEN TRUE
                        ELSE ordRetryEnded
    /\ UNCHANGED <<connState, readyStretch, faults, daemonSessions, daemonMessages, chatStatus,
                   chatStretch, chatLoadedIds, ordSession, ordState, ordAttempts, ordLogical,
                   ordLogical1Id, ordLogical2Id, ordSub1Stored, ordRpc, ftSessionId,
                   ftCreated, ftResume, ftError, ftNextSid, pollState, pollCancelling,
                   pollStretch, pollBudget, pollConnectedTicks, pollOfflineTicks, pollOfflineCauses,
                   transientErrors, offlineBudgetSpent>>

FirstTurnRetryUnknown ==
    /\ ftPhase = "Unknown"
    /\ ftError = TRUE
    /\ pollState = "Idle"
    /\ ftRetries < 1
    /\ ftRetries' = ftRetries + 1
    /\ ftError' = FALSE
    /\ pollBudget' = StartCheckBudget
    /\ UNCHANGED <<connState, readyStretch, faults, daemonSessions, daemonMessages, chatStatus,
                   chatStretch, chatLoadedIds, unanswered, ordSession, ordState, ordAttempts,
                   ordLogical, ordLogical1Id, ordLogical2Id, ordRetryEnded, ordSub1Stored,
                   ordRpc, ftPhase, ftSessionId, ftCreated, ftResume, ftNextSid, ftRpc,
                   pollState, pollCancelling, pollStretch, pollConnectedTicks,
                   pollOfflineTicks, pollOfflineCauses, transientErrors, offlineBudgetSpent>>

PollEnterStretch ==
    /\ ftPhase = "Unknown"
    /\ ftError = FALSE
    /\ pollState = "Idle"
    /\ connState = "Ready"
    /\ IF BudgetActive /\ pollBudget = 0 THEN
         /\ ftError' = TRUE
         /\ UNCHANGED <<pollState, pollCancelling, pollStretch, pollConnectedTicks, pollOfflineTicks, pollOfflineCauses>>
       ELSE
         /\ pollStretch' = readyStretch
         /\ pollCancelling' = FALSE
         /\ pollConnectedTicks' = 0
         /\ pollOfflineTicks' = 0
         /\ pollOfflineCauses' = {}
         /\ pollState' \in IF AllowRefreshBodyBlock THEN {"Checking", "RefreshingHeaders"} ELSE {"Checking"}
         /\ UNCHANGED ftError
    /\ UNCHANGED <<connState, readyStretch, faults, daemonSessions, daemonMessages, chatStatus,
                   chatStretch, chatLoadedIds, unanswered, ordSession, ordState, ordAttempts,
                   ordLogical, ordLogical1Id, ordLogical2Id, ordRetryEnded, ordSub1Stored,
                   ordRpc, ftPhase, ftSessionId, ftCreated, ftResume, ftNextSid, ftRetries,
                   ftRpc, pollBudget, transientErrors, offlineBudgetSpent>>

PollObserveDrop ==
    /\ BugMode /= "no_stretch_cancel_44ac58f7"
    /\ pollState \in {"Checking", "Backoff", "RefreshingHeaders", "RefreshingBody"}
    /\ pollCancelling = FALSE
    /\ ~(connState = "Ready" /\ pollStretch = readyStretch)
    /\ pollCancelling' = TRUE
    /\ UNCHANGED <<connState, readyStretch, faults, daemonSessions, daemonMessages, chatStatus,
                   chatStretch, chatLoadedIds, unanswered, ordSession, ordState, ordAttempts,
                   ordLogical, ordLogical1Id, ordLogical2Id, ordRetryEnded, ordSub1Stored,
                   ordRpc, ftPhase, ftSessionId, ftCreated, ftResume, ftError, ftNextSid,
                   ftRetries, ftRpc, pollState, pollStretch, pollBudget, pollConnectedTicks,
                   pollOfflineTicks, pollOfflineCauses, transientErrors, offlineBudgetSpent>>

PollWorkerExit ==
    /\ \/ (pollCancelling = TRUE /\ pollState \in {"Checking", "Backoff", "RefreshingHeaders"})
       \/ (BugMode = "no_stretch_cancel_44ac58f7" /\ pollState = "Checking" /\ ~(connState = "Ready" /\ pollStretch = readyStretch))
    /\ pollState' = "AwaitingDebit"
    /\ pollCancelling' = FALSE
    /\ UNCHANGED <<connState, readyStretch, faults, daemonSessions, daemonMessages, chatStatus,
                   chatStretch, chatLoadedIds, unanswered, ordSession, ordState, ordAttempts,
                   ordLogical, ordLogical1Id, ordLogical2Id, ordRetryEnded, ordSub1Stored,
                   ordRpc, ftPhase, ftSessionId, ftCreated, ftResume, ftError, ftNextSid,
                   ftRetries, ftRpc, pollStretch, pollBudget, pollConnectedTicks,
                   pollOfflineTicks, pollOfflineCauses, transientErrors, offlineBudgetSpent>>

PollRefreshHeadersArrived ==
    /\ pollState = "RefreshingHeaders"
    /\ pollCancelling = FALSE
    /\ connState = "Ready"
    /\ pollStretch = readyStretch
    /\ pollState' = "RefreshingBody"
    /\ UNCHANGED <<connState, readyStretch, faults, daemonSessions, daemonMessages, chatStatus,
                   chatStretch, chatLoadedIds, unanswered, ordSession, ordState, ordAttempts,
                   ordLogical, ordLogical1Id, ordLogical2Id, ordRetryEnded, ordSub1Stored,
                   ordRpc, ftPhase, ftSessionId, ftCreated, ftResume, ftError, ftNextSid,
                   ftRetries, ftRpc, pollCancelling, pollStretch, pollBudget,
                   pollConnectedTicks, pollOfflineTicks, pollOfflineCauses, transientErrors, offlineBudgetSpent>>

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
           /\ pollOfflineCauses' = {}
           /\ ftError' = TRUE
         ELSE
           /\ pollState' = "Checking"
           /\ UNCHANGED <<pollCancelling, pollStretch, pollBudget, pollConnectedTicks, pollOfflineTicks, pollOfflineCauses, ftError>>
       ELSE
         /\ pollState' = "AwaitingDebit"
         /\ pollCancelling' = FALSE
         /\ UNCHANGED <<pollStretch, pollBudget, pollConnectedTicks, pollOfflineTicks, pollOfflineCauses, ftError>>
    /\ UNCHANGED <<connState, readyStretch, faults, daemonSessions, daemonMessages, chatStatus,
                   chatStretch, chatLoadedIds, unanswered, ordSession, ordState, ordAttempts,
                   ordLogical, ordLogical1Id, ordLogical2Id, ordRetryEnded, ordSub1Stored,
                   ordRpc, ftPhase, ftSessionId, ftCreated, ftResume, ftNextSid, ftRetries,
                   ftRpc, transientErrors, offlineBudgetSpent>>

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
    /\ pollOfflineCauses' = {}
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
                   chatStretch, chatLoadedIds, unanswered, ordSession, ordState, ordAttempts,
                   ordLogical, ordLogical1Id, ordLogical2Id, ordRetryEnded, ordSub1Stored,
                   ordRpc, ftSessionId, ftError, ftNextSid, ftRetries, ftRpc, pollBudget,
                   transientErrors, offlineBudgetSpent>>

PollCheckTransientError ==
    /\ pollState = "Checking"
    /\ pollCancelling = FALSE
    /\ connState = "Ready"
    /\ pollStretch = readyStretch
    /\ (AllowUnlimitedLoadErrors \/ transientErrors < MaxTransientErrors)
    /\ pollState' = "Backoff"
    /\ transientErrors' = IF transientErrors < MaxTransientErrors THEN transientErrors + 1 ELSE transientErrors
    /\ UNCHANGED <<connState, readyStretch, faults, daemonSessions, daemonMessages, chatStatus,
                   chatStretch, chatLoadedIds, unanswered, ordSession, ordState, ordAttempts,
                   ordLogical, ordLogical1Id, ordLogical2Id, ordRetryEnded, ordSub1Stored,
                   ordRpc, ftPhase, ftSessionId, ftCreated, ftResume, ftError, ftNextSid,
                   ftRetries, ftRpc, pollCancelling, pollStretch, pollBudget,
                   pollConnectedTicks, pollOfflineTicks, pollOfflineCauses, offlineBudgetSpent>>

PollBackoffDone ==
    /\ pollState = "Backoff"
    /\ IF connState = "Ready" /\ pollStretch = readyStretch /\ pollCancelling = FALSE THEN
         /\ pollState' = "Checking"
         /\ UNCHANGED pollCancelling
       ELSE
         /\ pollState' = "AwaitingDebit"
         /\ pollCancelling' = FALSE
    /\ UNCHANGED <<connState, readyStretch, faults, daemonSessions, daemonMessages, chatStatus,
                   chatStretch, chatLoadedIds, unanswered, ordSession, ordState, ordAttempts,
                   ordLogical, ordLogical1Id, ordLogical2Id, ordRetryEnded, ordSub1Stored,
                   ordRpc, ftPhase, ftSessionId, ftCreated, ftResume, ftError, ftNextSid,
                   ftRetries, ftRpc, pollStretch, pollBudget, pollConnectedTicks,
                   pollOfflineTicks, pollOfflineCauses, transientErrors, offlineBudgetSpent>>

PollDebit ==
    /\ pollState = "AwaitingDebit"
    /\ DebitAndExitPoll
    /\ UNCHANGED <<connState, readyStretch, faults, daemonSessions, daemonMessages, chatStatus,
                   chatStretch, chatLoadedIds, unanswered, ordSession, ordState, ordAttempts,
                   ordLogical, ordLogical1Id, ordLogical2Id, ordRetryEnded, ordSub1Stored,
                   ordRpc, ftPhase, ftSessionId, ftCreated, ftResume, ftNextSid, ftRetries,
                   ftRpc, transientErrors>>

ClockTick ==
    /\ pollState /= "Idle"
    /\ BudgetActive
    /\ IF connState = "Ready" /\ pollStretch = readyStretch /\ pollState /= "AwaitingDebit" /\ pollCancelling = FALSE THEN
         /\ pollConnectedTicks < pollBudget
         /\ LET nextConn == pollConnectedTicks + 1
            IN IF nextConn + pollOfflineTicks >= pollBudget /\ pollState /= "RefreshingBody" THEN
                 /\ pollState' = "Idle"
                 /\ pollCancelling' = FALSE
                 /\ pollStretch' = 0
                 /\ pollBudget' = 0
                 /\ pollConnectedTicks' = 0
                 /\ pollOfflineTicks' = 0
                 /\ pollOfflineCauses' = {}
                 /\ ftError' = TRUE
               ELSE
                 /\ pollConnectedTicks' = nextConn
                 /\ UNCHANGED <<pollState, pollCancelling, pollStretch, pollBudget, pollOfflineTicks, pollOfflineCauses, ftError>>
       ELSE
         /\ OfflineTickAllowed
         /\ pollOfflineTicks < MaxOfflineTicks
         /\ pollOfflineTicks' = pollOfflineTicks + 1
         /\ pollOfflineCauses' = pollOfflineCauses \cup {
              IF pollState = "RefreshingBody" /\ pollCancelling /\ ~ENABLED PollWorkerExit THEN "refresh_body"
              ELSE IF pollState = "Backoff" THEN "backoff"
              ELSE "cancel_lag"
            }
         /\ UNCHANGED <<pollState, pollCancelling, pollStretch, pollBudget, pollConnectedTicks, ftError>>
    /\ UNCHANGED <<connState, readyStretch, faults, daemonSessions, daemonMessages, chatStatus,
                   chatStretch, chatLoadedIds, unanswered, ordSession, ordState, ordAttempts,
                   ordLogical, ordLogical1Id, ordLogical2Id, ordRetryEnded, ordSub1Stored,
                   ordRpc, ftPhase, ftSessionId, ftCreated, ftResume, ftNextSid, ftRetries,
                   ftRpc, transientErrors, offlineBudgetSpent>>

Next ==
    \/ SocketDrop
    \/ SocketReconnect
    \/ \E s \in AllSessions : ChatObserveDisconnect(s)
    \/ \E s \in AllSessions : ChatAttachReload(s)
    \/ \E s \in AllSessions : OrdinaryPost(s)
    \/ DaemonHandleOrdinarySend
    \/ OrdinaryRpcTimeout
    \/ OrdinaryPostFinish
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
    \/ PollObserveDrop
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
    /\ \A s \in AllSessions : WF_vars(ChatAttachReload(s))
    /\ WF_vars(DaemonHandleOrdinarySend)
    /\ WF_vars(OrdinaryPostFinish)
    /\ WF_vars(FirstTurnStartSend)
    /\ WF_vars(DaemonHandleInit)
    /\ WF_vars(FirstTurnStartFinish)
    /\ WF_vars(FirstTurnDeliverStart)
    /\ WF_vars(DaemonHandleFirstAdd)
    /\ WF_vars(FirstTurnDeliverFinish)
    /\ WF_vars(PollEnterStretch)
    /\ WF_vars(PollObserveDrop)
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
    /\ \A s \in AllSessions : chatStatus[s] \in {"Ready", "Connecting"}
    /\ \A s \in AllSessions : chatStretch[s] \in 0..(MaxFaults + 1)
    /\ \A s \in AllSessions : chatLoadedIds[s] \subseteq {"ord1", "ord2"}
    /\ \A s \in AllSessions : unanswered[s] \in {None, "ord1", "ord2"}
    /\ ordSession \in {None} \cup AllSessions
    /\ ordState \in {"NotSent", "InFlight", "RetryShown", "Delivered"}
    /\ ordAttempts \in 0..2
    /\ ordLogical \in 0..2
    /\ ordLogical1Id \in {None, "ord1", "ord2"}
    /\ ordLogical2Id \in {None, "ord1", "ord2"}
    /\ ordRetryEnded \in BOOLEAN
    /\ ordSub1Stored \in BOOLEAN
    /\ ftPhase \in {"NotStarted", "Creating", "Created", "Delivering", "Refused", "Failed", "Unknown", "Delivered"}
    /\ ftSessionId \in {None, "s1", "s2"}
    /\ ftCreated \in BOOLEAN
    /\ ftResume \in BOOLEAN
    /\ ftError \in BOOLEAN
    /\ ftNextSid \in 1..3
    /\ ftRetries \in 0..1
    /\ pollState \in {"Idle", "RefreshingHeaders", "RefreshingBody", "Checking", "Backoff", "AwaitingDebit"}
    /\ pollCancelling \in BOOLEAN
    /\ pollStretch \in 0..(MaxFaults + 1)
    /\ pollBudget \in 0..StartCheckBudget
    /\ pollConnectedTicks \in 0..StartCheckBudget
    /\ pollOfflineTicks \in 0..MaxOfflineTicks
    /\ pollOfflineCauses \subseteq {"refresh_body", "backoff", "cancel_lag"}
    /\ transientErrors \in 0..MaxTransientErrors
    /\ offlineBudgetSpent \in Nat

CountText(seq, txt) ==
    Cardinality({i \in 1..Len(seq) : seq[i].text = txt})

NoDuplicateMessage ==
    \A s \in daemonSessions :
        /\ CountText(daemonMessages[s], "m_ord") <= IF s = ordSession THEN ordLogical ELSE 0
        /\ CountText(daemonMessages[s], "m_first") <= 1

FirstTurnSessions == daemonSessions \ {ExistingSession}

SingleSessionNoGhost ==
    /\ Cardinality(FirstTurnSessions) <= 1
    /\ (ftPhase = "Failed" => FirstTurnSessions = {})

ExpectedOrdCount ==
    IF ordLogical = 2 /\ ordSub1Stored THEN 2 ELSE 1

DeliveredMeansDaemonHasIt ==
    /\ (ordState = "Delivered" =>
          ordSession /= None /\ CountText(daemonMessages[ordSession], "m_ord") >= ExpectedOrdCount)
    /\ (ftPhase = "Delivered" =>
          ftSessionId \in FirstTurnSessions /\ HasText(daemonMessages[ftSessionId], "m_first"))

FreshIdForNewLogicalSend ==
    ordLogical2Id /= None => ordLogical2Id /= ordLogical1Id

FirstTurnSettled ==
    \/ ftPhase = "NotStarted"
    \/ ftPhase = "Delivered"
    \/ ftPhase = "Failed"
    \/ ftPhase = "Refused"
    \/ (ftPhase = "Unknown" /\ ftError = TRUE)

EventualDeliveryOrRetry ==
    /\ [](ordState = "InFlight" => <>(ordState = "Delivered" \/ ordState = "RetryShown"))
    /\ []((ftPhase \in {"Creating", "Created", "Delivering"} \/ (ftPhase = "Unknown" /\ ftError = FALSE))
            => <>FirstTurnSettled)

OfflineTimeDoesNotSpendBudget ==
    offlineBudgetSpent = 0

NoUninterruptibleRefreshBodyOfflineDebit ==
    [][~( /\ offlineBudgetSpent' > offlineBudgetSpent
          /\ "refresh_body" \in pollOfflineCauses
        )]_vars

NoInfinitePostAddBackoffLoop ==
    ~(<>[] (ftPhase = "Unknown" /\ ~ftResume /\ ~ftError)
      /\ []<>(pollState = "Checking")
      /\ []<>(pollState = "Backoff"))

NoAsyncCancelLagOfflineDebit ==
    [][~( /\ offlineBudgetSpent' > offlineBudgetSpent
          /\ "cancel_lag" \in pollOfflineCauses
        )]_vars

NoDistinctWireIdDuplicateOnRetry ==
    (ordLogical = 1 /\ ordSession /= None) =>
        Cardinality(LoadedOrdIdsOf(daemonMessages[ordSession])) <= 1

NoReuseOfUnclearedUnansweredAfterDurable ==
    [][~( /\ ordRetryEnded
          /\ ftPhase = "Delivered"
          /\ ftSessionId /= None
          /\ unanswered[ftSessionId] /= None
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
      /\ []<>(pollState = "Checking")
      /\ []<>(pollState = "Backoff"))

StaleBackoffIsCancellable ==
    (pollState = "Backoff" /\ ~(connState = "Ready" /\ pollStretch = readyStretch))
      => IF pollCancelling THEN ENABLED PollWorkerExit ELSE ENABLED PollObserveDrop

=============================================================================
