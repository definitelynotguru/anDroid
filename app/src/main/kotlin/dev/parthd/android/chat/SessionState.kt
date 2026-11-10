package dev.parthd.android.chat

import dev.parthd.protocol.AskUserRequest
import dev.parthd.protocol.LoadSessionResult
import dev.parthd.protocol.MissionSnapshot
import dev.parthd.protocol.MissionState
import dev.parthd.protocol.PermissionRequest
import dev.parthd.protocol.SessionEvent
import dev.parthd.protocol.SessionSettings
import dev.parthd.protocol.WorkerState
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * A message waiting behind the running turn. [requestId] is the JSON-RPC id of its `add_user_message`,
 * which the daemon names it by when it drains it. [sent] holds the attachments of this phone's own send,
 * and is null for a message another client queued.
 */
data class QueuedMessage(
    val id: String,
    val text: String,
    val images: List<MessageImage> = emptyList(),
    val files: List<MessageFile> = emptyList(),
    val requestId: String? = null,
    val sent: List<Attachment>? = null,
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
    /** By tool use id, a shown run's streamed results whose messages have not yet said whether user views show them. */
    val streamedOutputs: Map<String, StreamedOutput> = emptyMap(),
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

fun initialState(load: LoadSessionResult): SessionState {
    val workingState = load.workingState ?: if (load.isAgentLoopInProgress) "thinking" else SessionState.IDLE
    return SessionState(
        items = transcriptOf(load.session.messages, inProgress = load.isAgentLoopInProgress || workingState != SessionState.IDLE),
        workingState = workingState,
        queued = load.queuedMessages.mapNotNull(::queuedOf),
        settings = load.settings,
        title = load.session.title,
        hasOlderMessages = load.hasOlderMessages,
        cwd = load.cwd,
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

/** A reload lists this phone's queued sends without their attachments, so the ones [before] knew keep theirs. */
fun keepSent(loaded: List<QueuedMessage>, before: List<QueuedMessage>): List<QueuedMessage> {
    val sent = before.filter { it.requestId != null && it.sent != null }.associateBy { it.requestId }
    return loaded.map { message -> sent[message.requestId]?.let { message.copy(sent = it.sent) } ?: message }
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
    attachments: List<Attachment> = emptyList(),
): SessionState =
    if (state.working) {
        state.copy(queued = state.queued + QueuedMessage(id, text, images, files, requestId, attachments))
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
    // Slot n is just before fresh[n], and slot fresh.size is last.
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

fun reduce(state: SessionState, event: SessionEvent): SessionState = when (event) {
    is SessionEvent.AssistantTextDelta -> appendText(state, event.messageId, event.blockIndex, event.textDelta, thinking = false)
    is SessionEvent.ThinkingTextDelta -> appendText(state, event.messageId, event.blockIndex, event.textDelta, thinking = true)
    is SessionEvent.AssistantTextComplete -> state.mapItem("${event.messageId}/${event.blockIndex}") {
        if (it is TranscriptItem.AssistantText) it.copy(streaming = false) else it
    }
    is SessionEvent.ThinkingTextComplete -> state.mapItem("${event.messageId}/${event.blockIndex}") {
        if (it is TranscriptItem.Thinking) it.copy(streaming = false, durationMs = event.durationMs ?: it.durationMs) else it
    }
    is SessionEvent.AssistantMessageRetracted -> state.copy(items = state.items.filterNot { messageIdOf(it) == event.messageId })
    is SessionEvent.CreateMessage -> createMessage(state, event.message)
    is SessionEvent.ToolCall -> {
        val run = toolRun(event.toolUse.id, event.toolUse.name, event.toolUse.input, ToolStatus.Pending)
        val existing = state.items.firstOrNull { it.key == run.key } as? TranscriptItem.ToolRun
        if (existing == null) {
            state.copy(items = state.items + run)
        } else {
            state.mapItem(run.key) { existing.copy(title = run.title, header = run.header, plan = run.plan ?: existing.plan) }
        }
    }
    // A turn-completed event buffered during load_session can belong to an older turn and cancel
    // this tool's row; executing proves the tool is alive, so it revives a Cancelled row too.
    is SessionEvent.ToolExecutionPhaseChanged -> if (event.phase == "executing") {
        state.mapItem(event.toolUseId) {
            if (it is TranscriptItem.ToolRun && (it.status == ToolStatus.Pending || it.status == ToolStatus.Cancelled)) it.copy(status = ToolStatus.Running) else it
        }
    } else {
        state
    }
    is SessionEvent.ToolResult -> {
        val run = state.items.firstOrNull { it.key == event.toolUseId } as? TranscriptItem.ToolRun
        if (run == null) {
            state
        } else {
            // As on reload and on desktop, a tool with any successful result did not fail.
            val failed = event.isError && run.status != ToolStatus.Done
            val output = resultText(event.content)
            val outputs = if (run.hidden) {
                state.streamedOutputs
            } else {
                val known = state.streamedOutputs[run.key] ?: StreamedOutput(shown = run.result, pending = emptyList())
                state.streamedOutputs + (run.key to known.copy(pending = known.pending.filterNot { it.first == event.messageId } + (event.messageId to output)))
            }
            state.copy(streamedOutputs = outputs).mapItem(run.key) { run.copy(status = settledStatus(run.name, failed, output), result = output) }
        }
    }
    is SessionEvent.WorkingStateChanged ->
        state.copy(workingState = event.newState, turnsEnded = state.turnsEnded + if (state.working && event.newState == SessionState.IDLE) 1 else 0)
    is SessionEvent.AgentTurnCompleted -> {
        val settled = state.copy(items = state.items.map(::settle), liveRows = state.liveRows + 1)
        if (event.reason == "cancelled") settled.withInterrupted("interrupted/${event.turnId ?: "live-${state.liveRows}"}") else settled
    }
    is SessionEvent.SettingsUpdated -> state.copy(settings = state.settings?.let { merge(it, event.settings) })
    is SessionEvent.TitleUpdated -> state.copy(title = event.title)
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
    else -> state
}

private fun SessionState.dequeued(requestIds: List<String>): SessionState = copy(queued = queued.filterNot { it.requestId in requestIds })

// A mission created moments ago can load with no snapshot yet, so its first event starts one.
private fun SessionState.withMission(transform: (MissionSnapshot) -> MissionSnapshot): SessionState =
    copy(mission = transform(mission ?: MissionSnapshot(state = MissionState.Unknown)))

private fun messageIdOf(item: TranscriptItem): String? = when (item) {
    is TranscriptItem.AssistantText -> item.messageId
    is TranscriptItem.Thinking -> item.messageId
    is TranscriptItem.ToolRun -> item.messageId
    else -> null
}

private fun SessionState.mapItem(key: String, transform: (TranscriptItem) -> TranscriptItem): SessionState {
    val index = items.indexOfFirst { it.key == key }
    if (index < 0) return this
    return copy(items = items.toMutableList().also { it[index] = transform(it[index]) })
}

private fun appendText(state: SessionState, messageId: String, blockIndex: Int, delta: String, thinking: Boolean): SessionState {
    val key = "$messageId/$blockIndex"
    val index = state.items.indexOfFirst { it.key == key }
    if (index < 0) {
        val item = if (thinking) {
            TranscriptItem.Thinking(key, messageId, delta, streaming = true)
        } else {
            TranscriptItem.AssistantText(key, messageId, delta, streaming = true)
        }
        return state.copy(items = state.items + item)
    }
    // A delta for a block that already completed was part of the loaded history, so it is not added twice.
    return state.mapItem(key) {
        when {
            it is TranscriptItem.AssistantText && it.streaming -> it.copy(text = it.text + delta)
            it is TranscriptItem.Thinking && it.streaming -> it.copy(text = it.text + delta)
            else -> it
        }
    }
}

/**
 * A full message replaces whatever streamed for it: its text and thinking blocks by message id,
 * its tool runs by tool use id, which keep the status and result they already reached.
 */
private fun createMessage(streamed: SessionState, message: JsonObject): SessionState {
    val id = message.string("id") ?: return streamed
    val state = streamed.settleOutput(id, toolResults(message).mapTo(mutableSetOf()) { it.first }, message.hiddenFromUserViews)
    val incoming = messageItems(message, id)
    if (message.string("role") == "user") {
        val queued = state.queued.filterNot { it.id == id }
        val user = incoming.singleOrNull() ?: return state.copy(queued = queued)
        val index = state.items.indexOfFirst { it.key == id }
        val items = if (index >= 0) state.items.toMutableList().also { it[index] = user } else state.items + user
        return state.copy(items = items, queued = queued)
    }
    if (message.string("role") == "system") {
        return when (val item = incoming.singleOrNull()) {
            is TranscriptItem.Interrupted -> state.copy(items = state.items.dropLastWhile { it is TranscriptItem.Interrupted } + item)
            is TranscriptItem.Notice -> state.copy(items = state.items.filterNot { it.key == item.key } + item)
            else -> state
        }
    }
    val existing = state.items.filterIsInstance<TranscriptItem.ToolRun>().associateBy { it.key }
    val merged = incoming.map { item ->
        if (item !is TranscriptItem.ToolRun) return@map item
        val known = existing[item.key]
        item.copy(status = known?.status ?: ToolStatus.Pending, result = known?.result)
    }
    // A hidden message brings only its TodoWrite runs, and streamed tool runs carry no message id, so they go by tool use id.
    val replaced = merged.map { it.key }.toSet() + toolUseIds(message)
    fun stale(item: TranscriptItem) = messageIdOf(item) == id || item.key in replaced
    // Everything before the first stale row is kept, so the message lands where it started streaming.
    val first = state.items.indexOfFirst(::stale)
    val kept = state.items.filterNot(::stale)
    val at = if (first < 0) kept.size else first
    return state.copy(items = kept.subList(0, at) + merged + kept.subList(at, kept.size))
}

/**
 * A shown run's output before its pending results, and those results by message id in arrival order. Droid 1.3.0 sends a
 * tool message only with a request id, so a result's message may never come or come after later results.
 */
data class StreamedOutput(val shown: String?, val pending: List<Pair<String, String?>>) {
    val latest: String? get() = if (pending.isEmpty()) shown else pending.last().second
}

/** As on reload, a shown run shows its latest result whose message is not hidden. */
private fun SessionState.settleOutput(messageId: String, toolUseIds: Set<String>, hidden: Boolean): SessionState {
    val outputs = streamedOutputs.toMutableMap()
    var items = items
    for (toolUseId in toolUseIds) {
        val known = outputs[toolUseId] ?: continue
        val index = known.pending.indexOfFirst { it.first == messageId }
        if (index < 0) continue
        val next = if (hidden) {
            known.copy(pending = known.pending.filterIndexed { i, _ -> i != index })
        } else {
            StreamedOutput(shown = known.pending[index].second, pending = known.pending.drop(index + 1))
        }
        if (next.pending.isEmpty()) outputs -= toolUseId else outputs[toolUseId] = next
        if (hidden) items = items.map { if (it is TranscriptItem.ToolRun && !it.hidden && it.key == toolUseId) it.copy(result = next.latest) else it }
    }
    return if (outputs == streamedOutputs) this else copy(items = items, streamedOutputs = outputs)
}

private fun toolUseIds(message: JsonObject): List<String> = (message["content"] as? JsonArray).orEmpty().mapNotNull { block ->
    (block as? JsonObject)?.takeIf { it.string("type") == "tool_use" }?.string("id")
}

private fun SessionState.withInterrupted(key: String): SessionState =
    if (items.lastOrNull() is TranscriptItem.Interrupted) this else copy(items = items + TranscriptItem.Interrupted(key))

/** At the end of a turn nothing streams, and a tool that never got a result was cancelled. */
private fun settle(item: TranscriptItem): TranscriptItem = when (item) {
    is TranscriptItem.AssistantText -> if (item.streaming) item.copy(streaming = false) else item
    is TranscriptItem.Thinking -> if (item.streaming) item.copy(streaming = false) else item
    is TranscriptItem.ToolRun -> if (item.status == ToolStatus.Pending || item.status == ToolStatus.Running) item.copy(status = ToolStatus.Cancelled) else item
    is TranscriptItem.UserMessage -> if (item.pending) item.copy(pending = false) else item
    else -> item
}

internal fun merge(settings: SessionSettings, patch: SessionEvent.SettingsPatch) = settings.copy(
    modelId = patch.modelId ?: settings.modelId,
    reasoningEffort = patch.reasoningEffort ?: settings.reasoningEffort,
    interactionMode = patch.interactionMode ?: settings.interactionMode,
    autonomyLevel = patch.autonomyLevel ?: settings.autonomyLevel,
    availableAutonomyLevels = patch.availableAutonomyLevels ?: settings.availableAutonomyLevels,
    specModeModelId = patch.specModeModelId ?: settings.specModeModelId,
    specModeReasoningEffort = patch.specModeReasoningEffort ?: settings.specModeReasoningEffort,
)
