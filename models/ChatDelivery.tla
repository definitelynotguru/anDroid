---------------------------- MODULE ChatDelivery ----------------------------
EXTENDS Naturals, Sequences, FiniteSets

CONSTANTS
    BugMode,
    EnableOrdinary,
    EnableFirstTurn,
    AllowRefreshBodyBlock,
    AllowPersistentLoadFailure,
    MaxDrops,
    StartCheckBudget,
    MaxTransientErrors

VARIABLES
    connState,
    readyStretch,
    drops,
    daemonSessions,
    daemonMessages,
    chatStatus,
    chatLoadedIds,
    unanswered,
    ordState,
    ordAttempts,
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
    pollStretch,
    pollBudget,
    pollConnectedTicks,
    pollOfflineTicks,
    transientErrors,
    offlineBudgetSpent

vars == <<
    connState, readyStretch, drops, daemonSessions, daemonMessages,
    chatStatus, chatLoadedIds, unanswered, ordState, ordAttempts, ordRpc,
    ftPhase, ftSessionId, ftCreated, ftResume, ftError, ftNextSid, ftRetries, ftRpc,
    pollState, pollStretch, pollBudget, pollConnectedTicks, pollOfflineTicks,
    transientErrors, offlineBudgetSpent
>>

ExistingSession == "s0"
AllSessions == {"s0", "s1", "s2"}
None == "none"

NoOrdRpc == [id |-> None, stretch |-> 0, reached |-> FALSE, reply |-> None]
NoFtRpc == [op |-> None, sid |-> None, stretch |-> 0, reached |-> FALSE, reply |-> None]

OrdId(n) == IF n = 1 THEN "ord1" ELSE "ord2"
FirstSid(n) == IF n = 1 THEN "s1" ELSE "s2"

HasMsgId(seq, mid) ==
    \E i \in 1..Len(seq) : seq[i].id = mid

HasText(seq, txt) ==
    \E i \in 1..Len(seq) : seq[i].text = txt

AppendUnique(seq, mid, txt) ==
    IF HasMsgId(seq, mid) THEN seq ELSE Append(seq, [id |-> mid, text |-> txt])

LoadedIdsOf(seq) ==
    {seq[i].id : i \in 1..Len(seq)}

BudgetActive ==
    ftResume /\ BugMode /= "unbounded_start_reconcile_5b478328"

MaxOfflineTicks == 2

DebitAndExitPoll ==
    /\ pollState' = "Idle"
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

Init ==
    /\ connState = "Ready"
    /\ readyStretch = 1
    /\ drops = 0
    /\ daemonSessions = {ExistingSession}
    /\ daemonMessages = [s \in AllSessions |-> <<>>]
    /\ chatStatus = "Ready"
    /\ chatLoadedIds = {}
    /\ unanswered = None
    /\ ordState = "NotSent"
    /\ ordAttempts = 0
    /\ ordRpc = NoOrdRpc
    /\ ftPhase = "NotStarted"
    /\ ftSessionId = None
    /\ ftCreated = FALSE
    /\ ftResume = FALSE
    /\ ftError = FALSE
    /\ ftNextSid = 1
    /\ ftRetries = 0
    /\ ftRpc = NoFtRpc
    /\ pollState = "Idle"
    /\ pollStretch = 0
    /\ pollBudget = StartCheckBudget
    /\ pollConnectedTicks = 0
    /\ pollOfflineTicks = 0
    /\ transientErrors = 0
    /\ offlineBudgetSpent = 0

SocketDrop ==
    /\ connState = "Ready"
    /\ drops < MaxDrops
    /\ connState' = "Offline"
    /\ drops' = drops + 1
    /\ chatStatus' = "Connecting"
    /\ ordRpc' = IF ordRpc.id /= None /\ ordRpc.stretch = readyStretch /\ ordRpc.reply /= "lost"
                 THEN [ordRpc EXCEPT !.reply = "lost"]
                 ELSE ordRpc
    /\ ftRpc' = IF ftRpc.op /= None /\ ftRpc.stretch = readyStretch /\ ftRpc.reply /= "lost"
                THEN [ftRpc EXCEPT !.reply = "lost"]
                ELSE ftRpc
    /\ IF pollState /= "Idle" /\ pollStretch = readyStretch THEN
         IF BugMode = "no_stretch_cancel_44ac58f7" THEN
           IF pollState = "Checking" THEN
             DebitAndExitPoll
           ELSE
             UNCHANGED <<pollState, pollStretch, pollBudget, pollConnectedTicks, pollOfflineTicks, offlineBudgetSpent, ftError>>
         ELSE IF pollState \in {"Checking", "Backoff", "RefreshingHeaders"} THEN
           DebitAndExitPoll
         ELSE
           \* WorkOsAuth.execute blocks in synchronous body.string(), so coroutineScope waits past cancel.
           UNCHANGED <<pollState, pollStretch, pollBudget, pollConnectedTicks, pollOfflineTicks, offlineBudgetSpent, ftError>>
       ELSE
         UNCHANGED <<pollState, pollStretch, pollBudget, pollConnectedTicks, pollOfflineTicks, offlineBudgetSpent, ftError>>
    /\ UNCHANGED <<readyStretch, daemonSessions, daemonMessages, chatLoadedIds, unanswered,
                   ordState, ordAttempts, ftPhase, ftSessionId, ftCreated, ftResume,
                   ftNextSid, ftRetries, transientErrors>>

SocketReconnect ==
    /\ connState = "Offline"
    /\ connState' = "Ready"
    /\ readyStretch' = readyStretch + 1
    /\ UNCHANGED <<drops, daemonSessions, daemonMessages, chatStatus, chatLoadedIds,
                   unanswered, ordState, ordAttempts, ordRpc, ftPhase, ftSessionId,
                   ftCreated, ftResume, ftError, ftNextSid, ftRetries, ftRpc,
                   pollState, pollStretch, pollBudget, pollConnectedTicks, pollOfflineTicks,
                   transientErrors, offlineBudgetSpent>>

ChatAttachReload ==
    /\ EnableOrdinary
    /\ connState = "Ready"
    /\ chatStatus = "Connecting"
    /\ chatStatus' = "Ready"
    /\ LET loaded == LoadedIdsOf(daemonMessages[ExistingSession])
       IN /\ chatLoadedIds' = loaded
          /\ ordState' \in IF ordState = "RetryShown" /\ unanswered /= None /\ unanswered \in loaded
                           THEN {"Delivered", "RetryShown"}
                           ELSE {ordState}
    /\ UNCHANGED <<connState, readyStretch, drops, daemonSessions, daemonMessages,
                   unanswered, ordAttempts, ordRpc, ftPhase, ftSessionId, ftCreated,
                   ftResume, ftError, ftNextSid, ftRetries, ftRpc, pollState, pollStretch,
                   pollBudget, pollConnectedTicks, pollOfflineTicks, transientErrors, offlineBudgetSpent>>

OrdinaryPost ==
    /\ EnableOrdinary
    /\ connState = "Ready"
    /\ chatStatus = "Ready"
    /\ ordRpc.id = None
    /\ ordState \in {"NotSent", "RetryShown"}
    /\ ordAttempts < 2
    /\ LET reuse == (BugMode /= "no_unanswered_reuse_288377fb") /\ unanswered /= None
           mid == IF reuse THEN unanswered ELSE OrdId(ordAttempts + 1)
       IN /\ unanswered' = None
          /\ ordAttempts' = ordAttempts + 1
          /\ IF reuse /\ mid \in chatLoadedIds THEN
               /\ ordState' = "Delivered"
               /\ ordRpc' = NoOrdRpc
             ELSE
               /\ ordState' = "InFlight"
               /\ ordRpc' = [id |-> mid, stretch |-> readyStretch, reached |-> FALSE, reply |-> None]
    /\ UNCHANGED <<connState, readyStretch, drops, daemonSessions, daemonMessages,
                   chatStatus, chatLoadedIds, ftPhase, ftSessionId, ftCreated, ftResume,
                   ftError, ftNextSid, ftRetries, ftRpc, pollState, pollStretch, pollBudget,
                   pollConnectedTicks, pollOfflineTicks, transientErrors, offlineBudgetSpent>>

DaemonHandleOrdinarySend ==
    /\ ordRpc.id /= None
    /\ ordRpc.reached = FALSE
    /\ ordRpc.reply = None
    /\ connState = "Ready"
    /\ ordRpc.stretch = readyStretch
    /\ \/ /\ daemonMessages' = [daemonMessages EXCEPT ![ExistingSession] =
                                  AppendUnique(@, ordRpc.id, "m_ord")]
          /\ ordRpc' = [ordRpc EXCEPT !.reached = TRUE, !.reply = "ok"]
       \/ /\ UNCHANGED daemonMessages
          /\ ordRpc' = [ordRpc EXCEPT !.reached = TRUE, !.reply = "daemon_error"]
    /\ UNCHANGED <<connState, readyStretch, drops, daemonSessions, chatStatus, chatLoadedIds,
                   unanswered, ordState, ordAttempts, ftPhase, ftSessionId, ftCreated,
                   ftResume, ftError, ftNextSid, ftRetries, ftRpc, pollState, pollStretch,
                   pollBudget, pollConnectedTicks, pollOfflineTicks, transientErrors, offlineBudgetSpent>>

OrdinaryRpcTimeout ==
    /\ ordRpc.id /= None
    /\ ordRpc.reply \in {None, "ok"}
    /\ drops < MaxDrops
    /\ drops' = drops + 1
    /\ ordRpc' = [ordRpc EXCEPT !.reply = "lost"]
    /\ UNCHANGED <<connState, readyStretch, daemonSessions, daemonMessages, chatStatus,
                   chatLoadedIds, unanswered, ordState, ordAttempts, ftPhase, ftSessionId,
                   ftCreated, ftResume, ftError, ftNextSid, ftRetries, ftRpc, pollState,
                   pollStretch, pollBudget, pollConnectedTicks, pollOfflineTicks,
                   transientErrors, offlineBudgetSpent>>

OrdinaryPostFinish ==
    /\ ordRpc.id /= None
    /\ ordRpc.reply /= None
    /\ ordRpc' = NoOrdRpc
    /\ IF ordRpc.reply = "ok" THEN
         /\ ordState' = "Delivered"
         /\ chatLoadedIds' = chatLoadedIds \cup {ordRpc.id}
         /\ UNCHANGED unanswered
       ELSE IF ordRpc.reply = "daemon_error" THEN
         /\ ordState' = "RetryShown"
         /\ UNCHANGED <<chatLoadedIds, unanswered>>
       ELSE
         /\ ordState' = "RetryShown"
         /\ unanswered' = IF BugMode = "no_unanswered_reuse_288377fb" THEN unanswered ELSE ordRpc.id
         /\ UNCHANGED chatLoadedIds
    /\ UNCHANGED <<connState, readyStretch, drops, daemonSessions, daemonMessages, chatStatus,
                   ordAttempts, ftPhase, ftSessionId, ftCreated, ftResume, ftError, ftNextSid,
                   ftRetries, ftRpc, pollState, pollStretch, pollBudget, pollConnectedTicks,
                   pollOfflineTicks, transientErrors, offlineBudgetSpent>>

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
    /\ UNCHANGED <<connState, readyStretch, drops, daemonSessions, daemonMessages, chatStatus,
                   chatLoadedIds, unanswered, ordState, ordAttempts, ordRpc, ftRetries, ftRpc,
                   pollState, pollStretch, pollBudget, pollConnectedTicks, pollOfflineTicks,
                   transientErrors, offlineBudgetSpent>>

FirstTurnStartSend ==
    /\ ftPhase = "Creating"
    /\ ftRpc.op = None
    /\ IF connState = "Offline" THEN
         /\ ftPhase' = "Failed"
         /\ UNCHANGED ftRpc
       ELSE
         /\ ftRpc' = [op |-> "init", sid |-> ftSessionId, stretch |-> readyStretch, reached |-> FALSE, reply |-> None]
         /\ UNCHANGED ftPhase
    /\ UNCHANGED <<connState, readyStretch, drops, daemonSessions, daemonMessages, chatStatus,
                   chatLoadedIds, unanswered, ordState, ordAttempts, ordRpc, ftSessionId,
                   ftCreated, ftResume, ftError, ftNextSid, ftRetries, pollState, pollStretch,
                   pollBudget, pollConnectedTicks, pollOfflineTicks, transientErrors, offlineBudgetSpent>>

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
    /\ UNCHANGED <<connState, readyStretch, drops, daemonMessages, chatStatus, chatLoadedIds,
                   unanswered, ordState, ordAttempts, ordRpc, ftPhase, ftSessionId, ftCreated,
                   ftResume, ftError, ftNextSid, ftRetries, pollState, pollStretch, pollBudget,
                   pollConnectedTicks, pollOfflineTicks, transientErrors, offlineBudgetSpent>>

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
    /\ UNCHANGED <<connState, readyStretch, drops, daemonSessions, daemonMessages, chatStatus,
                   chatLoadedIds, unanswered, ordState, ordAttempts, ordRpc, ftSessionId,
                   ftNextSid, ftRetries, pollState, pollStretch, pollConnectedTicks,
                   pollOfflineTicks, transientErrors, offlineBudgetSpent>>

FirstTurnDeliverStart ==
    /\ ftPhase = "Created"
    /\ ftRpc.op = None
    /\ IF connState = "Ready" THEN
         /\ ftPhase' = "Delivering"
         /\ ftRpc' = [op |-> "add", sid |-> ftSessionId, stretch |-> readyStretch, reached |-> FALSE, reply |-> None]
       ELSE
         /\ ftPhase' = "Refused"
         /\ UNCHANGED ftRpc
    /\ UNCHANGED <<connState, readyStretch, drops, daemonSessions, daemonMessages, chatStatus,
                   chatLoadedIds, unanswered, ordState, ordAttempts, ordRpc, ftSessionId,
                   ftCreated, ftResume, ftError, ftNextSid, ftRetries, pollState, pollStretch,
                   pollBudget, pollConnectedTicks, pollOfflineTicks, transientErrors, offlineBudgetSpent>>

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
    /\ UNCHANGED <<connState, readyStretch, drops, daemonSessions, chatStatus, chatLoadedIds,
                   unanswered, ordState, ordAttempts, ordRpc, ftPhase, ftSessionId, ftCreated,
                   ftResume, ftError, ftNextSid, ftRetries, pollState, pollStretch, pollBudget,
                   pollConnectedTicks, pollOfflineTicks, transientErrors, offlineBudgetSpent>>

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
    /\ UNCHANGED <<connState, readyStretch, drops, daemonSessions, daemonMessages, chatStatus,
                   chatLoadedIds, unanswered, ordState, ordAttempts, ordRpc, ftSessionId,
                   ftNextSid, ftRetries, pollState, pollStretch, pollBudget, pollConnectedTicks,
                   pollOfflineTicks, transientErrors, offlineBudgetSpent>>

FirstTurnRetryRefused ==
    /\ ftPhase = "Refused"
    /\ connState = "Ready"
    /\ ftRpc.op = None
    /\ ftRetries < 1
    /\ ftRetries' = ftRetries + 1
    /\ ftPhase' = "Delivering"
    /\ ftRpc' = [op |-> "add", sid |-> ftSessionId, stretch |-> readyStretch, reached |-> FALSE, reply |-> None]
    /\ UNCHANGED <<connState, readyStretch, drops, daemonSessions, daemonMessages, chatStatus,
                   chatLoadedIds, unanswered, ordState, ordAttempts, ordRpc, ftSessionId,
                   ftCreated, ftResume, ftError, ftNextSid, pollState, pollStretch, pollBudget,
                   pollConnectedTicks, pollOfflineTicks, transientErrors, offlineBudgetSpent>>

FirstTurnRetryUnknown ==
    /\ ftPhase = "Unknown"
    /\ ftError = TRUE
    /\ pollState = "Idle"
    /\ ftRetries < 1
    /\ ftRetries' = ftRetries + 1
    /\ ftError' = FALSE
    /\ pollBudget' = StartCheckBudget
    /\ UNCHANGED <<connState, readyStretch, drops, daemonSessions, daemonMessages, chatStatus,
                   chatLoadedIds, unanswered, ordState, ordAttempts, ordRpc, ftPhase, ftSessionId,
                   ftCreated, ftResume, ftNextSid, ftRpc, pollState, pollStretch,
                   pollConnectedTicks, pollOfflineTicks, transientErrors, offlineBudgetSpent>>

PollEnterStretch ==
    /\ ftPhase = "Unknown"
    /\ ftError = FALSE
    /\ pollState = "Idle"
    /\ connState = "Ready"
    /\ IF BudgetActive /\ pollBudget = 0 THEN
         /\ ftError' = TRUE
         /\ UNCHANGED <<pollState, pollStretch, pollConnectedTicks, pollOfflineTicks>>
       ELSE
         /\ pollStretch' = readyStretch
         /\ pollConnectedTicks' = 0
         /\ pollOfflineTicks' = 0
         /\ pollState' \in IF AllowRefreshBodyBlock THEN {"Checking", "RefreshingHeaders"} ELSE {"Checking"}
         /\ UNCHANGED ftError
    /\ UNCHANGED <<connState, readyStretch, drops, daemonSessions, daemonMessages, chatStatus,
                   chatLoadedIds, unanswered, ordState, ordAttempts, ordRpc, ftPhase, ftSessionId,
                   ftCreated, ftResume, ftNextSid, ftRetries, ftRpc, pollBudget,
                   transientErrors, offlineBudgetSpent>>

PollRefreshHeadersArrived ==
    /\ pollState = "RefreshingHeaders"
    /\ connState = "Ready"
    /\ pollStretch = readyStretch
    /\ pollState' = "RefreshingBody"
    /\ UNCHANGED <<connState, readyStretch, drops, daemonSessions, daemonMessages, chatStatus,
                   chatLoadedIds, unanswered, ordState, ordAttempts, ordRpc, ftPhase, ftSessionId,
                   ftCreated, ftResume, ftError, ftNextSid, ftRetries, ftRpc, pollStretch,
                   pollBudget, pollConnectedTicks, pollOfflineTicks, transientErrors, offlineBudgetSpent>>

PollRefreshBodyDone ==
    /\ pollState = "RefreshingBody"
    /\ IF connState = "Ready" /\ pollStretch = readyStretch THEN
         /\ pollState' = "Checking"
         /\ UNCHANGED <<pollStretch, pollBudget, pollConnectedTicks, pollOfflineTicks, offlineBudgetSpent, ftError>>
       ELSE
         DebitAndExitPoll
    /\ UNCHANGED <<connState, readyStretch, drops, daemonSessions, daemonMessages, chatStatus,
                   chatLoadedIds, unanswered, ordState, ordAttempts, ordRpc, ftPhase, ftSessionId,
                   ftCreated, ftResume, ftNextSid, ftRetries, ftRpc, transientErrors>>

PollCheckSuccess ==
    /\ pollState = "Checking"
    /\ connState = "Ready"
    /\ pollStretch = readyStretch
    /\ pollState' = "Idle"
    /\ pollStretch' = 0
    /\ pollConnectedTicks' = 0
    /\ pollOfflineTicks' = 0
    /\ IF ftSessionId \notin daemonSessions THEN
         /\ ftPhase' = "Failed"
         /\ UNCHANGED <<ftCreated, ftResume>>
       ELSE IF HasMsgId(daemonMessages[ftSessionId], "m_first") THEN
         /\ ftPhase' = "Delivered"
         /\ UNCHANGED <<ftCreated, ftResume>>
       ELSE IF ftResume THEN
         /\ ftPhase' = "Created"
         /\ ftCreated' = TRUE
         /\ ftResume' = FALSE
       ELSE
         /\ ftPhase' = "Refused"
         /\ UNCHANGED <<ftCreated, ftResume>>
    /\ UNCHANGED <<connState, readyStretch, drops, daemonSessions, daemonMessages, chatStatus,
                   chatLoadedIds, unanswered, ordState, ordAttempts, ordRpc, ftSessionId,
                   ftError, ftNextSid, ftRetries, ftRpc, pollBudget, transientErrors, offlineBudgetSpent>>

PollCheckTransientError ==
    /\ pollState = "Checking"
    /\ connState = "Ready"
    /\ pollStretch = readyStretch
    /\ ((AllowPersistentLoadFailure /\ ftResume) \/ transientErrors < MaxTransientErrors)
    /\ pollState' = "Backoff"
    /\ transientErrors' = IF transientErrors < MaxTransientErrors THEN transientErrors + 1 ELSE transientErrors
    /\ UNCHANGED <<connState, readyStretch, drops, daemonSessions, daemonMessages, chatStatus,
                   chatLoadedIds, unanswered, ordState, ordAttempts, ordRpc, ftPhase, ftSessionId,
                   ftCreated, ftResume, ftError, ftNextSid, ftRetries, ftRpc, pollStretch,
                   pollBudget, pollConnectedTicks, pollOfflineTicks, offlineBudgetSpent>>

PollBackoffDone ==
    /\ pollState = "Backoff"
    /\ IF connState = "Ready" /\ pollStretch = readyStretch THEN
         /\ pollState' = "Checking"
         /\ UNCHANGED <<pollStretch, pollBudget, pollConnectedTicks, pollOfflineTicks, offlineBudgetSpent, ftError>>
       ELSE
         DebitAndExitPoll
    /\ UNCHANGED <<connState, readyStretch, drops, daemonSessions, daemonMessages, chatStatus,
                   chatLoadedIds, unanswered, ordState, ordAttempts, ordRpc, ftPhase, ftSessionId,
                   ftCreated, ftResume, ftNextSid, ftRetries, ftRpc, transientErrors>>

ClockTick ==
    /\ pollState /= "Idle"
    /\ BudgetActive
    /\ IF connState = "Ready" /\ pollStretch = readyStretch THEN
         /\ pollConnectedTicks < pollBudget
         /\ LET nextConn == pollConnectedTicks + 1
            IN IF nextConn + pollOfflineTicks >= pollBudget /\ pollState /= "RefreshingBody" THEN
                 /\ pollState' = "Idle"
                 /\ pollStretch' = 0
                 /\ pollBudget' = 0
                 /\ pollConnectedTicks' = 0
                 /\ pollOfflineTicks' = 0
                 /\ ftError' = TRUE
               ELSE
                 /\ pollConnectedTicks' = nextConn
                 /\ UNCHANGED <<pollState, pollStretch, pollBudget, pollOfflineTicks, ftError>>
       ELSE
         /\ pollOfflineTicks < MaxOfflineTicks
         /\ pollOfflineTicks' = pollOfflineTicks + 1
         /\ UNCHANGED <<pollState, pollStretch, pollBudget, pollConnectedTicks, ftError>>
    /\ UNCHANGED <<connState, readyStretch, drops, daemonSessions, daemonMessages, chatStatus,
                   chatLoadedIds, unanswered, ordState, ordAttempts, ordRpc, ftPhase, ftSessionId,
                   ftCreated, ftResume, ftNextSid, ftRetries, ftRpc, transientErrors, offlineBudgetSpent>>

Next ==
    \/ SocketDrop
    \/ SocketReconnect
    \/ ChatAttachReload
    \/ OrdinaryPost
    \/ DaemonHandleOrdinarySend
    \/ OrdinaryRpcTimeout
    \/ OrdinaryPostFinish
    \/ FirstTurnCreate
    \/ FirstTurnStartSend
    \/ DaemonHandleInit
    \/ FirstTurnStartFinish
    \/ FirstTurnDeliverStart
    \/ DaemonHandleFirstAdd
    \/ FirstTurnDeliverFinish
    \/ FirstTurnRetryRefused
    \/ FirstTurnRetryUnknown
    \/ PollEnterStretch
    \/ PollRefreshHeadersArrived
    \/ PollRefreshBodyDone
    \/ PollCheckSuccess
    \/ PollCheckTransientError
    \/ PollBackoffDone
    \/ ClockTick

Fairness ==
    /\ WF_vars(SocketReconnect)
    /\ WF_vars(ChatAttachReload)
    /\ WF_vars(DaemonHandleOrdinarySend)
    /\ WF_vars(OrdinaryPostFinish)
    /\ WF_vars(FirstTurnStartSend)
    /\ WF_vars(DaemonHandleInit)
    /\ WF_vars(FirstTurnStartFinish)
    /\ WF_vars(FirstTurnDeliverStart)
    /\ WF_vars(DaemonHandleFirstAdd)
    /\ WF_vars(FirstTurnDeliverFinish)
    /\ WF_vars(PollEnterStretch)
    /\ WF_vars(PollRefreshHeadersArrived)
    /\ WF_vars(PollRefreshBodyDone)
    /\ WF_vars(PollBackoffDone)
    /\ WF_vars(PollCheckSuccess \/ PollCheckTransientError)
    /\ WF_vars(ClockTick)

Spec == Init /\ [][Next]_vars /\ Fairness

TypeOK ==
    /\ connState \in {"Ready", "Offline"}
    /\ readyStretch \in 1..(MaxDrops + 1)
    /\ drops \in 0..MaxDrops
    /\ daemonSessions \subseteq AllSessions
    /\ ExistingSession \in daemonSessions
    /\ chatStatus \in {"Ready", "Connecting"}
    /\ chatLoadedIds \subseteq {"ord1", "ord2"}
    /\ unanswered \in {None, "ord1", "ord2"}
    /\ ordState \in {"NotSent", "InFlight", "RetryShown", "Delivered"}
    /\ ordAttempts \in 0..2
    /\ ftPhase \in {"NotStarted", "Creating", "Created", "Delivering", "Refused", "Failed", "Unknown", "Delivered"}
    /\ ftSessionId \in {None, "s1", "s2"}
    /\ ftCreated \in BOOLEAN
    /\ ftResume \in BOOLEAN
    /\ ftError \in BOOLEAN
    /\ ftNextSid \in 1..3
    /\ ftRetries \in 0..1
    /\ pollState \in {"Idle", "RefreshingHeaders", "RefreshingBody", "Checking", "Backoff"}
    /\ pollStretch \in 0..(MaxDrops + 1)
    /\ pollBudget \in 0..StartCheckBudget
    /\ pollConnectedTicks \in 0..StartCheckBudget
    /\ pollOfflineTicks \in 0..MaxOfflineTicks
    /\ transientErrors \in 0..MaxTransientErrors
    /\ offlineBudgetSpent \in Nat

CountText(seq, txt) ==
    Cardinality({i \in 1..Len(seq) : seq[i].text = txt})

NoDuplicateMessage ==
    \A s \in daemonSessions :
        /\ CountText(daemonMessages[s], "m_ord") <= 1
        /\ CountText(daemonMessages[s], "m_first") <= 1

FirstTurnSessions == daemonSessions \ {ExistingSession}

SingleSessionNoGhost ==
    /\ Cardinality(FirstTurnSessions) <= 1
    /\ (ftPhase = "Failed" => FirstTurnSessions = {})

DeliveredMeansDaemonHasIt ==
    /\ (ordState = "Delivered" => HasText(daemonMessages[ExistingSession], "m_ord"))
    /\ (ftPhase = "Delivered" =>
          ftSessionId \in FirstTurnSessions /\ HasText(daemonMessages[ftSessionId], "m_first"))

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

=============================================================================
