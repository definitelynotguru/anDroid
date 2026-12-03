package dev.parthd.android.chat

import dev.parthd.protocol.AskUserRequest
import dev.parthd.protocol.MissionSettings
import dev.parthd.protocol.PermissionRequest
import dev.parthd.protocol.SessionEvent
import kotlinx.coroutines.channels.Channel

/**
 * A connection's events for one chat, in wire order, read by one attachment at a time. An event
 * handed to an attachment that is cancelled before it runs, as a drop or a retry can do, is lost to
 * the channel (prompt cancellation), so it waits here and the next attachment takes it first. One
 * reader can lose at most one event, and the next reader starts only once the cancelled one is done.
 */
internal class SessionEvents {
    @Volatile
    private var undelivered: SessionEvent? = null
    private val channel = Channel<SessionEvent>(Channel.UNLIMITED, onUndeliveredElement = { undelivered = it })

    fun add(event: SessionEvent) {
        channel.trySend(event)
    }

    suspend fun next(): SessionEvent = undelivered?.also { undelivered = null } ?: channel.receive()
}

/** How [ChatController] handles an event arriving before the `load_session` response mark. */
internal sealed interface BeforeLoad {
    data object Skip : BeforeLoad
    data class Mark(val requestId: String) : BeforeLoad
    data class QueuedDiscard(val event: SessionEvent.QueuedMessagesDiscarded) : BeforeLoad
    data class QueuedHandBack(val event: SessionEvent.QueuedMessageHandedBack) : BeforeLoad
    data class SpecHandoff(val event: SessionEvent.SpecHandoffSessionCreated) : BeforeLoad
    data class McpStatus(val event: SessionEvent.McpStatusChanged) : BeforeLoad
    data class MissionSettingsEcho(val settings: MissionSettings) : BeforeLoad
}

internal fun classifyBeforeLoad(event: SessionEvent): BeforeLoad = when (event) {
    is SessionEvent.ResponseMark -> BeforeLoad.Mark(event.requestId)
    // load_session may read the queue before the drain is sent and never gives drained sends back to the composer.
    is SessionEvent.QueuedMessagesDiscarded -> BeforeLoad.QueuedDiscard(event)
    is SessionEvent.QueuedMessageHandedBack -> BeforeLoad.QueuedHandBack(event)
    // load_session does not carry spec handoff notifications or MCP server status.
    is SessionEvent.SpecHandoffSessionCreated -> BeforeLoad.SpecHandoff(event)
    is SessionEvent.McpStatusChanged -> BeforeLoad.McpStatus(event)
    // Pre-acceptance missions echo missionSettings during load_session before the answer drops them to defaults.
    is SessionEvent.SettingsUpdated -> event.settings.missionSettings?.let(BeforeLoad::MissionSettingsEcho) ?: BeforeLoad.Skip
    is SessionEvent.AssistantTextDelta,
    is SessionEvent.AssistantTextComplete,
    is SessionEvent.AssistantMessageRetracted,
    is SessionEvent.ThinkingTextDelta,
    is SessionEvent.ThinkingTextComplete,
    is SessionEvent.CreateMessage,
    is SessionEvent.ToolCall,
    is SessionEvent.ToolExecutionPhaseChanged,
    is SessionEvent.ToolProgressUpdate,
    is SessionEvent.ToolResult,
    is SessionEvent.WorkingStateChanged,
    is SessionEvent.TitleUpdated,
    is SessionEvent.TokenUsageChanged,
    is SessionEvent.AgentTurnCompleted,
    is SessionEvent.DroidError,
    is SessionEvent.MissionStateChanged,
    is SessionEvent.MissionFeaturesChanged,
    is SessionEvent.MissionProgressChanged,
    is SessionEvent.MissionHeartbeat,
    is SessionEvent.MissionWorkerStarted,
    is SessionEvent.MissionWorkerCompleted,
    is PermissionRequest,
    is AskUserRequest,
    is SessionEvent.PermissionResolved,
    is SessionEvent.TerminalData,
    is SessionEvent.TerminalExit,
    is SessionEvent.ArchiveStateChanged,
    is SessionEvent.Unknown,
    -> BeforeLoad.Skip
}
