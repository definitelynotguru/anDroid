package dev.parthd.android.chat

import dev.parthd.protocol.AskUserRequest
import dev.parthd.protocol.LoadSessionResult
import dev.parthd.protocol.MissionSnapshot
import dev.parthd.protocol.MissionState
import dev.parthd.protocol.PermissionRequest
import dev.parthd.protocol.SessionEvent
import dev.parthd.protocol.SessionSettings
import dev.parthd.protocol.WorkerState
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * A message waiting behind the running turn. [requestId] is the JSON-RPC id of its `add_user_message`,
 * which the daemon names it by when it drains it.
 */
data class QueuedMessage(
    val id: String,
    val text: String,
    val images: List<MessageImage> = emptyList(),
    val files: List<MessageFile> = emptyList(),
    val requestId: String? = null,
)

/**
 * One session as the chat shows it. [items] is the flat transcript, with hidden TodoWrite runs for
 * the plan; [transcript] drops those and folds explore runs for display. The pending lists come
 * from the approvals broker, not from the reducer.
 */
data class SessionState(
    val items: List<TranscriptItem> = emptyList(),
    /** `idle`, `thinking`, `streaming_assistant_message`, `waiting_for_tool_confirmation`, `executing_tool`, `compacting_conversation`. */
    val workingState: String = IDLE,
    val pendingPermissions: List<PermissionRequest> = emptyList(),
    val pendingQuestions: List<AskUserRequest> = emptyList(),
    val queued: List<QueuedMessage> = emptyList(),
    val settings: SessionSettings? = null,
    val title: String? = null,
    val hasOlderMessages: Boolean = false,
    val cwd: String? = null,
    /** Null until the daemon reports MCP status; load_session does not carry it. */
    val mcpServers: List<SessionEvent.McpServer>? = null,
    /** Set on a mission orchestrator, from load_session and then the `mission_*` events. */
    val mission: MissionSnapshot? = null,
    /** The plan from history older than [items], while [items] hold no TodoWrite that finished without failing. */
    val olderPlan: List<PlanStep>? = null,
    /** From load_session, which knows a subagent or mission session even when no session list shows it. */
    val callingSessionId: String? = null,
    val decompSessionType: String? = null,
    /** Turns seen to end, so a watcher that missed a short turn's working state still sees it end. */
    val turnsEnded: Int = 0,
    val toolOutcomes: Map<String, ToolOutcome> = emptyMap(),
    val retiredToolResults: Set<Pair<String, String>> = emptySet(),
    val settledInterruptIds: Set<String> = emptySet(),
    /** Numbers the rows an event adds with no id of its own. The list can shrink, so its size would repeat a key. */
    val liveRows: Int = 0,
) {
    val working: Boolean get() = workingState != IDLE
    val transcript: List<TranscriptItem> get() = markRunningGitAction(foldExplored(items.filterNot { it is TranscriptItem.ToolRun && it.hidden }.dedupeInterrupted()), working)

    /**
     * The plan from the session's latest TodoWrite call that did not fail, or null before the first.
     * TodoWrite sends the whole list each time, so the latest call is the current plan.
     */
    val plan: List<PlanStep>? get() = loadedPlan ?: olderPlan

    val loadedPlan: List<PlanStep>? get() = latestPlan { it != ToolStatus.Error }

    /** The plan that stays if every TodoWrite still running fails. */
    val settledPlan: List<PlanStep>? get() = latestPlan { it == ToolStatus.Done || it == ToolStatus.Cancelled } ?: olderPlan

    private fun latestPlan(counts: (ToolStatus) -> Boolean) = items.lastOrNull { it is TranscriptItem.ToolRun && it.plan != null && counts(it.status) }
        ?.let { (it as TranscriptItem.ToolRun).plan }

    companion object {
        const val IDLE = "idle"
    }
}

fun initialState(load: LoadSessionResult): SessionState = initialState(load, nowMs = null)

fun initialState(load: LoadSessionResult, nowMs: Long?): SessionState {
    val workingState = load.workingState ?: if (load.isAgentLoopInProgress) "thinking" else SessionState.IDLE
    val projection = projectTranscript(
        load.session.messages,
        inProgress = load.isAgentLoopInProgress || workingState != SessionState.IDLE,
        nowMs = nowMs,
    )
    return SessionState(
        items = projection.items,
        toolOutcomes = projection.toolOutcomes,
        retiredToolResults = projection.retiredToolResults,
        settledInterruptIds = projection.settledInterruptIds,
        workingState = workingState,
        queued = load.queuedMessages.mapNotNull(::queuedOf),
        settings = load.settings,
        title = load.session.title?.value,
        hasOlderMessages = load.hasOlderMessages,
        cwd = load.cwd?.value,
        mission = load.mission,
        callingSessionId = load.callingSessionId,
        decompSessionType = load.decompSessionType,
    )
}

// The shape of a queued message is not measured, so both a plain text field and content blocks are read.
private fun queuedOf(message: JsonObject): QueuedMessage? {
    val id = message.string("id") ?: message.string("messageId") ?: return null
    val asUser = JsonObject(message + ("role" to JsonPrimitive("user")) - "visibility")
    val shown = messageItems(asUser, id).firstOrNull() as? TranscriptItem.UserMessage
    val text = message.string("text") ?: shown?.text ?: return null
    return QueuedMessage(id, text, shown?.images.orEmpty(), shown?.files.orEmpty(), message.string("requestId"))
}


/**
 * The phone sent [text] as message [id]. While idle it shows at once as a pending bubble; during a
 * turn the daemon queues it, so it waits in [SessionState.queued] until the daemon echoes it.
 */
fun sent(
    state: SessionState,
    id: String,
    text: String,
    images: List<MessageImage> = emptyList(),
    files: List<MessageFile> = emptyList(),
    requestId: String? = null,
): SessionState =
    if (state.working) {
        state.copy(queued = state.queued + QueuedMessage(id, text, images, files, requestId))
    } else {
        state.copy(items = state.items + TranscriptItem.UserMessage(id, text, pending = true, images = images, files = files))
    }

/** `add_user_message` failed for message [id]. A reload may have shown its error already. */
fun unsent(state: SessionState, id: String, message: String): SessionState = state.copy(
    items = state.items.filterNot { (it is TranscriptItem.UserMessage && it.key == id && it.pending) || it.key == "error/$id" } +
        TranscriptItem.Error("error/$id", message),
    queued = state.queued.filterNot { it.id == id },
)

/**
 * A reload's [fresh] rows with each [kept] error back where it sat among the [shown] rows, after
 * the newest row before it that [fresh] holds. When rows came before it, [fresh] holds none of
 * them, and [fresh] starts partway through the history, the error happened before the loaded
 * messages and is dropped. Otherwise it goes before the oldest row after it that [fresh] holds, or last.
 * Error rows before it do not count, since no reload holds them.
 */
internal fun keptInPlace(shown: List<TranscriptItem>, fresh: List<TranscriptItem>, kept: List<TranscriptItem.Error>, wholeHistory: Boolean): List<TranscriptItem> {
    val freshIndex = fresh.withIndex().associate { (index, item) -> item.key to index }
    val slots = kept.mapNotNull { error ->
        val at = shown.indexOfFirst { it.key == error.key }.takeIf { it >= 0 } ?: return@mapNotNull fresh.size to error
        val before = shown.subList(0, at).filterNot { it is TranscriptItem.Error }
        val slot = before.asReversed().firstNotNullOfOrNull { freshIndex[it.key] }?.plus(1) ?: when {
            before.isEmpty() || wholeHistory -> shown.subList(at + 1, shown.size).firstNotNullOfOrNull { freshIndex[it.key] } ?: fresh.size
            else -> null
        }
        slot?.let { it to error }
    }.groupBy({ it.first }, { it.second })
    return (0..fresh.size).flatMap { slot -> slots[slot].orEmpty() + listOfNotNull(fresh.getOrNull(slot)) }
}

fun reduce(state: SessionState, event: SessionEvent): SessionState = reduce(state, event, nowMs = null)

fun reduce(state: SessionState, event: SessionEvent, nowMs: Long?): SessionState = when (event) {
    is SessionEvent.AssistantTextDelta -> appendText(state, event.messageId, event.blockIndex, event.textDelta, thinking = false, nowMs = nowMs)
    is SessionEvent.ThinkingTextDelta -> appendText(state, event.messageId, event.blockIndex, event.textDelta, thinking = true, nowMs = nowMs)
    is SessionEvent.AssistantTextComplete -> state.mapItem("${event.messageId}/${event.blockIndex}") {
        if (it is TranscriptItem.AssistantText) it.copy(streaming = false) else it
    }
    is SessionEvent.ThinkingTextComplete -> state.mapItem("${event.messageId}/${event.blockIndex}") {
        if (it is TranscriptItem.Thinking) {
            it.copy(
                streaming = false,
                durationMs = event.durationMs ?: it.durationMs ?: freezeThinkingDuration(it.startedAtMs, nowMs),
                startedAtMs = null,
            )
        } else {
            it
        }
    }
    is SessionEvent.AssistantMessageRetracted -> {
        val retractedTools = state.items.mapNotNullTo(HashSet()) { item ->
            (item as? TranscriptItem.ToolRun)?.takeIf { item.messageId == event.messageId }?.key
        }
        state.copy(
            items = state.items.filterNot { messageIdOf(it) == event.messageId },
            toolOutcomes = if (retractedTools.isEmpty()) state.toolOutcomes else state.toolOutcomes - retractedTools,
            retiredToolResults = if (retractedTools.isEmpty() || state.retiredToolResults.isEmpty()) {
                state.retiredToolResults
            } else {
                state.retiredToolResults.filterNotTo(LinkedHashSet()) { it.first in retractedTools }
            },
        )
    }
    is SessionEvent.CreateMessage -> {
        val id = event.message.string("id") ?: return state
        val projection = state.projection().applyMessage(event.message, fallbackId = id, nowMs = nowMs)
        val queued = if (event.message.string("role") == "user") state.queued.filterNot { it.id == id } else state.queued
        state.withProjection(projection, queued = queued)
    }
    is SessionEvent.ToolCall -> state.withProjection(
        state.projection().applyToolCall(event.toolUse.id, event.toolUse.name, event.toolUse.input),
    )
    // A turn-completed event buffered during load_session can belong to an older turn and cancel
    // this tool's row; executing proves the tool is alive, so it revives a Cancelled row too.
    is SessionEvent.ToolExecutionPhaseChanged -> if (event.phase == "executing") {
        state.mapItem(event.toolUseId) {
            if (it is TranscriptItem.ToolRun && (it.status == ToolStatus.Pending || it.status == ToolStatus.Cancelled)) it.copy(status = ToolStatus.Running) else it
        }
    } else {
        state
    }
    is SessionEvent.ToolResult -> state.withProjection(
        state.projection().applyToolResult(event.messageId, event.toolUseId, event.content, event.isError),
    )
    is SessionEvent.WorkingStateChanged ->
        state.copy(workingState = event.newState, turnsEnded = state.turnsEnded + if (state.working && event.newState == SessionState.IDLE) 1 else 0)
    is SessionEvent.AgentTurnCompleted -> {
        val settled = state.withProjection(state.projection().settle(nowMs = nowMs)).copy(liveRows = state.liveRows + 1)
        if (event.reason == "cancelled") settled.withInterrupted("interrupted/${event.turnId ?: "live-${state.liveRows}"}") else settled
    }
    is SessionEvent.SettingsUpdated -> state.copy(settings = state.settings?.let { merge(it, event.settings) })
    is SessionEvent.TitleUpdated -> state.copy(title = event.title?.value)
    is SessionEvent.McpStatusChanged -> state.copy(mcpServers = event.servers)
    is SessionEvent.QueuedMessagesDiscarded -> state.dequeued(event.drained)
    is SessionEvent.QueuedMessageHandedBack -> state.dequeued(listOf(event.requestId))
    is SessionEvent.DroidError -> state.copy(items = state.items + TranscriptItem.Error("error/live-${state.liveRows}", event.message), liveRows = state.liveRows + 1)
    // Desktop ignores a state it does not know, so the last known one stays.
    is SessionEvent.MissionStateChanged -> state.withMission {
        it.copy(state = if (event.state == MissionState.Unknown) it.state else event.state, updatedAt = event.updatedAt ?: it.updatedAt)
    }
    is SessionEvent.MissionFeaturesChanged -> state.withMission { it.copy(features = event.features) }
    is SessionEvent.MissionProgressChanged -> state.withMission { it.copy(progressLog = event.progressLog) }
    is SessionEvent.MissionWorkerStarted -> state.withMission {
        if (event.workerSessionId in it.workerSessionIds) it else it.copy(workerSessionIds = it.workerSessionIds + event.workerSessionId)
    }
    is SessionEvent.MissionWorkerCompleted -> state.withMission {
        val worker = it.workerStates[event.workerSessionId] ?: WorkerState(startedAt = "")
        it.copy(
            workerSessionIds = if (event.workerSessionId in it.workerSessionIds) it.workerSessionIds else it.workerSessionIds + event.workerSessionId,
            workerStates = it.workerStates + (event.workerSessionId to worker.copy(exitCode = event.exitCode)),
        )
    }
    is SessionEvent.ToolProgressUpdate,
    is SessionEvent.PermissionResolved,
    is SessionEvent.SpecHandoffSessionCreated,
    is SessionEvent.TokenUsageChanged,
    is SessionEvent.TerminalData,
    is SessionEvent.TerminalExit,
    is SessionEvent.ArchiveStateChanged,
    is SessionEvent.MissionHeartbeat,
    is SessionEvent.ResponseMark,
    is PermissionRequest,
    is AskUserRequest,
    is SessionEvent.Unknown,
    -> state
}

private fun SessionState.projection(): TranscriptProjection =
    TranscriptProjection(items, toolOutcomes, retiredToolResults, settledInterruptIds)

private fun SessionState.withProjection(
    projection: TranscriptProjection,
    queued: List<QueuedMessage> = this.queued,
): SessionState =
    if (
        projection.items == items &&
        projection.toolOutcomes == toolOutcomes &&
        projection.retiredToolResults == retiredToolResults &&
        projection.settledInterruptIds == settledInterruptIds &&
        queued == this.queued
    ) {
        this
    } else {
        copy(
            items = projection.items,
            toolOutcomes = projection.toolOutcomes,
            retiredToolResults = projection.retiredToolResults,
            settledInterruptIds = projection.settledInterruptIds,
            queued = queued,
        )
    }

private fun SessionState.dequeued(requestIds: List<String>): SessionState = copy(queued = queued.filterNot { it.requestId in requestIds })

// A mission created moments ago can load with no snapshot yet, so its first event starts one.
private fun SessionState.withMission(transform: (MissionSnapshot) -> MissionSnapshot): SessionState =
    copy(mission = transform(mission ?: MissionSnapshot(state = MissionState.Unknown)))

private fun SessionState.mapItem(key: String, transform: (TranscriptItem) -> TranscriptItem): SessionState {
    val index = items.indexOfFirst { it.key == key }
    if (index < 0) return this
    return copy(items = items.toMutableList().also { it[index] = transform(it[index]) })
}

internal fun mergeThinkingTiming(previous: List<TranscriptItem>, fresh: List<TranscriptItem>, nowMs: Long?): List<TranscriptItem> {
    val priorThinking = HashMap<String, TranscriptItem.Thinking>()
    for (item in previous) {
        if (item is TranscriptItem.Thinking) priorThinking[item.key] = item
    }
    if (priorThinking.isEmpty()) return fresh
    return fresh.map { item ->
        if (item !is TranscriptItem.Thinking) return@map item
        val prior = priorThinking[item.key] ?: return@map item
        if (item.streaming) {
            item.copy(
                durationMs = item.durationMs ?: prior.durationMs,
                startedAtMs = prior.startedAtMs ?: item.startedAtMs,
            )
        } else {
            item.copy(
                durationMs = item.durationMs ?: prior.durationMs ?: freezeThinkingDuration(prior.startedAtMs, nowMs),
                startedAtMs = null,
            )
        }
    }
}

private fun appendText(state: SessionState, messageId: String, blockIndex: Int, delta: String, thinking: Boolean, nowMs: Long?): SessionState {
    val key = "$messageId/$blockIndex"
    val index = state.items.indexOfFirst { it.key == key }
    if (index < 0) {
        val item = if (thinking) {
            TranscriptItem.Thinking(key, messageId, delta, streaming = true, startedAtMs = nowMs)
        } else {
            TranscriptItem.AssistantText(key, messageId, delta, streaming = true)
        }
        return state.copy(items = state.items + item)
    }
    // A delta for a block that already completed was part of the loaded history, so it is not added twice.
    return state.mapItem(key) {
        when {
            it is TranscriptItem.AssistantText && it.streaming -> it.copy(text = it.text + delta)
            it is TranscriptItem.Thinking && it.streaming -> it.copy(text = it.text + delta, startedAtMs = it.startedAtMs ?: nowMs)
            else -> it
        }
    }
}

private fun SessionState.withInterrupted(key: String): SessionState =
    if (items.lastOrNull() is TranscriptItem.Interrupted) this else copy(items = items + TranscriptItem.Interrupted(key))

internal fun merge(settings: SessionSettings, patch: SessionEvent.SettingsPatch) = settings.copy(
    modelId = patch.modelId ?: settings.modelId,
    reasoningEffort = patch.reasoningEffort ?: settings.reasoningEffort,
    interactionMode = patch.interactionMode ?: settings.interactionMode,
    autonomyLevel = patch.autonomyLevel ?: settings.autonomyLevel,
    availableAutonomyLevels = patch.availableAutonomyLevels ?: settings.availableAutonomyLevels,
    specModeModelId = patch.specModeModelId ?: settings.specModeModelId,
    specModeReasoningEffort = patch.specModeReasoningEffort ?: settings.specModeReasoningEffort,
)
