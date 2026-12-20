package dev.parthd.protocol

import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerializationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.JsonContentPolymorphicSerializer
import kotlinx.serialization.json.JsonDecoder
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonEncoder
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject

/**
 * Everything that happens in a session, in arrival order. Session notifications decode by their
 * `notification.type`. [PermissionRequest] and [AskUserRequest] come from server requests.
 */
@Serializable(with = SessionEventSerializer::class)
sealed interface SessionEvent {
    val sessionId: String

    @Serializable
    data class AssistantTextDelta(
        override val sessionId: String,
        val messageId: String,
        val blockIndex: Int,
        val textDelta: String,
    ) : SessionEvent

    @Serializable
    data class AssistantTextComplete(
        override val sessionId: String,
        val messageId: String,
        val blockIndex: Int,
    ) : SessionEvent

    @Serializable
    data class AssistantMessageRetracted(
        override val sessionId: String,
        val messageId: String,
    ) : SessionEvent

    @Serializable
    data class ThinkingTextDelta(
        override val sessionId: String,
        val messageId: String,
        val blockIndex: Int,
        val textDelta: String,
    ) : SessionEvent

    @Serializable
    data class ThinkingTextComplete(
        override val sessionId: String,
        val messageId: String,
        val blockIndex: Int,
        val durationMs: WireTimestamp? = null,
    ) : SessionEvent

    /** [message] is a full transcript message, rendered by the chat screen. */
    @Serializable
    data class CreateMessage(
        override val sessionId: String,
        val message: JsonObject,
        val parentId: String? = null,
        val requestId: String? = null,
    ) : SessionEvent

    @Serializable
    data class ToolCall(
        override val sessionId: String,
        val toolUse: ToolUse,
    ) : SessionEvent

    @Serializable
    data class ToolExecutionPhaseChanged(
        override val sessionId: String,
        val toolUseId: String,
        val toolName: String,
        /** `streaming_input`, `queued`, `executing`, `settled_after_execution`, ... */
        val phase: String,
    ) : SessionEvent

    @Serializable
    data class ToolProgressUpdate(
        override val sessionId: String,
        val toolUseId: String,
        val toolName: String,
        val update: JsonObject = JsonObject(emptyMap()),
    ) : SessionEvent

    /** [content] is a string or a list of content blocks. */
    @Serializable
    data class ToolResult(
        override val sessionId: String,
        val messageId: String,
        val toolUseId: String,
        val content: JsonElement? = null,
        val isError: Boolean = false,
    ) : SessionEvent

    @Serializable
    data class PermissionResolved(
        override val sessionId: String,
        val requestId: String,
        val toolUseIds: List<String> = emptyList(),
        val selectedOption: String,
    ) : SessionEvent

    @Serializable
    data class WorkingStateChanged(
        override val sessionId: String,
        /** `idle`, `thinking`, `streaming_assistant_message`, `waiting_for_tool_confirmation`, `executing_tool`, `compacting_conversation`. */
        val newState: String,
    ) : SessionEvent

    @Serializable
    data class SettingsUpdated(
        override val sessionId: String,
        val settings: SettingsPatch,
        val requestId: String? = null,
    ) : SessionEvent

    @Serializable
    data class SettingsPatch(
        val modelId: String? = null,
        val reasoningEffort: String? = null,
        val interactionMode: String? = null,
        val autonomyLevel: String? = null,
        val availableAutonomyLevels: List<String>? = null,
        val specModeModelId: String? = null,
        val specModeReasoningEffort: String? = null,
        /** A mission orchestrator's full mission settings, sent after each change to them. */
        val missionSettings: MissionSettings? = null,
    )

    @Serializable
    data class TitleUpdated(
        override val sessionId: String,
        val title: NullableNonBlankString = null,
        val updateType: String? = null,
    ) : SessionEvent

    /**
     * `spec_handoff_session_created`, on the session whose spec was approved in a new chat. The daemon
     * made [newSessionId]; the client loads it and sends [initialPrompt] as its first message.
     */
    @Serializable
    data class SpecHandoffSessionCreated(
        override val sessionId: String,
        val newSessionId: String,
        val initialPrompt: String,
        val specHandoffId: String? = null,
    ) : SessionEvent

    @Serializable
    data class TokenUsageChanged(
        override val sessionId: String,
        val tokenUsage: TokenUsage,
        val inclusiveTokenUsage: TokenUsage? = null,
        val lastCallTokenUsage: TokenUsage? = null,
    ) : SessionEvent

    @Serializable
    data class McpStatusChanged(
        override val sessionId: String,
        val servers: List<McpServer> = emptyList(),
        val summary: McpSummary? = null,
    ) : SessionEvent

    @Serializable
    data class McpServer(
        val name: String,
        val status: String,
        val source: String? = null,
        val serverType: String? = null,
    )

    @Serializable
    data class McpSummary(
        val total: Int = 0,
        val connected: Int = 0,
        val connecting: Int = 0,
        val failed: Int = 0,
        val disabled: Int = 0,
    )

    @Serializable
    data class AgentTurnCompleted(
        override val sessionId: String,
        /** `completed`, `cancelled`, `error`, `permission_rejected`, ... */
        val reason: String,
        val turnId: String? = null,
        val tokenUsage: TokenUsage? = null,
        val durationMs: WireTimestamp? = null,
    ) : SessionEvent

    @Serializable
    data class DroidError(
        override val sessionId: String,
        val message: String,
        val errorType: String? = null,
        val timestamp: String? = null,
    ) : SessionEvent

    /** Raw PTY output, ANSI escapes included. */
    @Serializable
    data class TerminalData(
        override val sessionId: String,
        val terminalId: String,
        val data: String,
    ) : SessionEvent

    @Serializable
    data class TerminalExit(
        override val sessionId: String,
        val terminalId: String,
        val exitCode: Int,
        val signal: String? = null,
    ) : SessionEvent

    /** `daemon.session.archive_state_changed`. A null [archivedAt] means unarchived. */
    @Serializable
    data class ArchiveStateChanged(
        override val sessionId: String,
        val archivedAt: String? = null,
    ) : SessionEvent

    @Serializable
    data class MissionStateChanged(
        override val sessionId: String,
        val state: MissionState,
        val updatedAt: String? = null,
    ) : SessionEvent

    /** Always the full feature list. */
    @Serializable
    data class MissionFeaturesChanged(
        override val sessionId: String,
        val features: List<MissionFeature> = emptyList(),
    ) : SessionEvent

    /** `mission_progress_entry`. Always the full progress log, not just the new entry. */
    @Serializable
    data class MissionProgressChanged(
        override val sessionId: String,
        val progressLog: List<MissionProgressEntry> = emptyList(),
    ) : SessionEvent

    @Serializable
    data class MissionHeartbeat(override val sessionId: String, val timestamp: String) : SessionEvent

    @Serializable
    data class MissionWorkerStarted(override val sessionId: String, val workerSessionId: String) : SessionEvent

    @Serializable
    data class MissionWorkerCompleted(
        override val sessionId: String,
        val workerSessionId: String,
        val exitCode: Int,
    ) : SessionEvent

    /**
     * The daemon took queued messages out of its queue without running them. A Stop drains
     * [drainedRequestIds] and lists in [messages] those it hands back to a composer, which leaves out
     * end-of-loop and automation messages. Ids are the JSON-RPC ids of the `add_user_message` calls.
     * After a [QueuedMessageHandedBack] it comes again with both lists empty.
     */
    @Serializable
    data class QueuedMessagesDiscarded(
        override val sessionId: String,
        val drainedRequestIds: List<String>? = null,
        val messages: List<DiscardedMessage>? = null,
        val text: String = "",
        val requestId: String? = null,
    ) : SessionEvent {
        // Without the lists, which the SDK reads as an older daemon's event, it names one message.
        val handedBack: List<DiscardedMessage> get() = messages ?: listOf(DiscardedMessage(requestId, text))
        val drained: List<String> get() = drainedRequestIds ?: handedBack.mapNotNull { it.requestId }
    }

    @Serializable
    data class DiscardedMessage(val requestId: String? = null, val text: String)

    /** A queued message whose attachments the daemon could not prepare, handed back unsent. */
    @Serializable
    data class QueuedMessageHandedBack(
        override val sessionId: String,
        val requestId: String,
        val text: String,
    ) : SessionEvent

    /**
     * Published by [DaemonConnection.callMarked] where the response to [requestId] arrived among
     * the events. Never decoded from a notification.
     */
    data class ResponseMark(override val sessionId: String, val requestId: String) : SessionEvent

    /** A type this client does not know. The UI renders nothing for it. */
    data class Unknown(
        override val sessionId: String,
        val type: String,
        val raw: JsonObject,
    ) : SessionEvent

    companion object {
        const val SESSION_NOTIFICATION = "daemon.session_notification"
        const val ARCHIVE_STATE_CHANGED = "daemon.session.archive_state_changed"
        const val CONNECTION_STATUS = "daemon.connection_status"

        /**
         * Decodes a daemon notification into a session event, or null when it is not about a
         * session. A known type whose shape no longer matches decodes to [Unknown] rather than
         * throwing, so a daemon update cannot crash the client.
         */
        fun fromNotification(frame: Frame.Notification): SessionEvent? {
            val params = frame.params ?: return null
            val sessionId = params.string("sessionId") ?: return null
            val body = when (frame.method) {
                SESSION_NOTIFICATION -> params["notification"] as? JsonObject ?: return null
                ARCHIVE_STATE_CHANGED -> JsonObject(params + ("type" to JsonPrimitive(ARCHIVE_STATE_CHANGED)))
                else -> JsonObject(params + ("type" to JsonPrimitive(frame.method)))
            }
            val merged = JsonObject(body + ("sessionId" to JsonPrimitive(sessionId)))
            return try {
                FrameCodec.json.decodeFromJsonElement(SessionEventSerializer, merged)
            } catch (e: SerializationException) {
                Unknown(sessionId, merged.string("type").orEmpty(), merged)
            } catch (e: IllegalArgumentException) {
                Unknown(sessionId, merged.string("type").orEmpty(), merged)
            }
        }
    }
}

object SessionEventSerializer : JsonContentPolymorphicSerializer<SessionEvent>(SessionEvent::class) {
    override fun selectDeserializer(element: JsonElement): DeserializationStrategy<SessionEvent> =
        when (element.jsonObject.string("type")) {
            "assistant_text_delta" -> SessionEvent.AssistantTextDelta.serializer()
            "assistant_text_complete" -> SessionEvent.AssistantTextComplete.serializer()
            "assistant_message_retracted" -> SessionEvent.AssistantMessageRetracted.serializer()
            "thinking_text_delta" -> SessionEvent.ThinkingTextDelta.serializer()
            "thinking_text_complete" -> SessionEvent.ThinkingTextComplete.serializer()
            "create_message" -> SessionEvent.CreateMessage.serializer()
            "tool_call" -> SessionEvent.ToolCall.serializer()
            "tool_execution_phase_changed" -> SessionEvent.ToolExecutionPhaseChanged.serializer()
            "tool_progress_update" -> SessionEvent.ToolProgressUpdate.serializer()
            "tool_result" -> SessionEvent.ToolResult.serializer()
            "permission_resolved" -> SessionEvent.PermissionResolved.serializer()
            "droid_working_state_changed" -> SessionEvent.WorkingStateChanged.serializer()
            "settings_updated" -> SessionEvent.SettingsUpdated.serializer()
            "session_title_updated" -> SessionEvent.TitleUpdated.serializer()
            "spec_handoff_session_created" -> SessionEvent.SpecHandoffSessionCreated.serializer()
            "session_token_usage_changed" -> SessionEvent.TokenUsageChanged.serializer()
            "mcp_status_changed" -> SessionEvent.McpStatusChanged.serializer()
            "agent_turn_completed" -> SessionEvent.AgentTurnCompleted.serializer()
            "error" -> SessionEvent.DroidError.serializer()
            "mission_state_changed" -> SessionEvent.MissionStateChanged.serializer()
            "mission_features_changed" -> SessionEvent.MissionFeaturesChanged.serializer()
            "mission_progress_entry" -> SessionEvent.MissionProgressChanged.serializer()
            "mission_heartbeat" -> SessionEvent.MissionHeartbeat.serializer()
            "mission_worker_started" -> SessionEvent.MissionWorkerStarted.serializer()
            "mission_worker_completed" -> SessionEvent.MissionWorkerCompleted.serializer()
            "queued_messages_discarded" -> SessionEvent.QueuedMessagesDiscarded.serializer()
            "queued_message_handed_back" -> SessionEvent.QueuedMessageHandedBack.serializer()
            "daemon.terminal_data" -> SessionEvent.TerminalData.serializer()
            "daemon.terminal_exit" -> SessionEvent.TerminalExit.serializer()
            SessionEvent.ARCHIVE_STATE_CHANGED -> SessionEvent.ArchiveStateChanged.serializer()
            else -> UnknownEventSerializer
        }
}

private object UnknownEventSerializer : KSerializer<SessionEvent.Unknown> {
    override val descriptor: SerialDescriptor = JsonObject.serializer().descriptor

    override fun deserialize(decoder: Decoder): SessionEvent.Unknown {
        val obj = (decoder as JsonDecoder).decodeJsonElement().jsonObject
        return SessionEvent.Unknown(obj.string("sessionId").orEmpty(), obj.string("type").orEmpty(), obj)
    }

    override fun serialize(encoder: Encoder, value: SessionEvent.Unknown) {
        (encoder as JsonEncoder).encodeJsonElement(value.raw)
    }
}
