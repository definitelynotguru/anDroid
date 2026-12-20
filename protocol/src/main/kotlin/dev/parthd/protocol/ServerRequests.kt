package dev.parthd.protocol

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/**
 * `daemon.request_permission`. [requestId] is the JSON-RPC id of the server request, which
 * `permission_resolved` repeats once any client answers it.
 */
@Serializable
data class PermissionRequest(
    override val sessionId: String,
    val requestId: String,
    val toolUses: List<ToolConfirmation> = emptyList(),
    @Serializable(with = ValidPermissionOptionsSerializer::class)
    val options: List<PermissionOption> = emptyList(),
) : SessionEvent

@Serializable
data class ToolConfirmation(
    val toolUse: ToolUse,
    /** `exec`, `edit`, `create`, `apply_patch`, `exit_spec_mode`, `propose_mission`, `start_mission_run`, `mcp_tool`, `droid_shield_violation`, `script`, ... */
    val confirmationType: String,
    val details: ConfirmationDetails? = null,
) {
    companion object {
        const val DROID_SHIELD = "droid_shield_violation"
        const val SCRIPT = "script"
    }
}

@Serializable
data class ToolUse(
    val id: String,
    val name: String,
    val input: JsonObject = JsonObject(emptyMap()),
)

@Serializable
data class PermissionOption(val label: NullableNonBlankString = null, val value: NonBlankString)

/** The union of every confirmation detail shape. Which fields are set depends on [type]. */
@Serializable
data class ConfirmationDetails(
    // Defaulted so one malformed Script call does not fail the whole request.
    val type: String = "",
    val fullCommand: NullableNonBlankString = null,
    val command: NullableNonBlankString = null,
    val extractedCommands: List<String> = emptyList(),
    val impactLevel: String? = null,
    val riskLevelReason: NullableNonBlankString = null,
    val filePath: NullableNonBlankString = null,
    val fileName: NullableNonBlankString = null,
    val content: String? = null,
    val oldContent: String? = null,
    val newContent: String? = null,
    val patchContent: String? = null,
    /** The spec mode plan, for `exit_spec_mode`. */
    val plan: NullableNonBlankString = null,
    /**
     * `exit_spec_mode` only: the daemon can create a fresh session for the approved spec and leave
     * starting it to the client.
     */
    val supportsClientStartedHandoff: Boolean? = null,
    /** `exit_spec_mode` only: how much context a fresh session saves, as a percentage. */
    val contextSavingsPercent: Double? = null,
    val title: NullableNonBlankString = null,
    val toolName: NullableNonBlankString = null,
    val serverName: NullableNonBlankString = null,
    /** Why to switch, for `recommend_mission`. */
    val reason: NullableNonBlankString = null,
    /** The mission plan as markdown, for `propose_mission`. */
    val proposal: NullableNonBlankString = null,
    /** For `start_mission_run`: the missions already running. */
    val runningMissionCount: Int? = null,
    val runningMissionSessionIds: List<String> = emptyList(),
    /** The tool calls a `script` confirmation bundles, each with its own confirmation. */
    val calls: List<ScriptCall> = emptyList(),
)

@Serializable
data class ScriptCall(
    val toolName: NullableNonBlankString = null,
    val toolInput: JsonElement? = null,
    val confirmation: ConfirmationDetails? = null,
)

data class PermissionAnswer(
    /** One of the request's [PermissionOption.value]s, for example `proceed_once` or `cancel`. */
    val selectedOption: String,
    val comment: String? = null,
    /** Required by the daemon when [selectedOption] is `proceed_edit`. */
    val editedSpecContent: String? = null,
    /**
     * With a `proceed_new_session*` option: the daemon creates the new session and announces it with
     * `spec_handoff_session_created`, and this client loads it and sends its first message.
     */
    val clientStartsHandoffSession: Boolean? = null,
    /** Echoed in `spec_handoff_session_created`, so the client knows the session is the one it asked for. */
    val specHandoffId: String? = null,
)

/** `daemon.ask_user`, the AskUser questionnaire. */
@Serializable
data class AskUserRequest(
    override val sessionId: String,
    val requestId: String,
    val toolCallId: String? = null,
    val questions: List<AskUserQuestion> = emptyList(),
) : SessionEvent

@Serializable
data class AskUserQuestion(
    /** 1-based. */
    val index: Int,
    val topic: String = "",
    val question: String,
    val options: List<String> = emptyList(),
    val multiSelect: Boolean = false,
)

data class AskUserAnswer(
    val answers: List<Answer>,
    val cancelled: Boolean = false,
) {
    @Serializable
    data class Answer(val index: Int, val question: String, val answer: String)
}

/** Answers the daemon's server requests. The returned value is sent back as the response. */
interface ServerRequestHandlers {
    suspend fun onPermission(request: PermissionRequest): PermissionAnswer

    suspend fun onAskUser(request: AskUserRequest): AskUserAnswer
}

@Serializable
internal data class PermissionResponse(
    val sessionId: String,
    val selectedOption: String,
    val comment: String? = null,
    val editedSpecContent: String? = null,
    val clientStartsHandoffSession: Boolean? = null,
    val specHandoffId: String? = null,
)

@Serializable
internal data class AskUserResponse(
    val sessionId: String,
    val cancelled: Boolean,
    val answers: List<AskUserAnswer.Answer>,
)

object ServerMethods {
    const val REQUEST_PERMISSION = "daemon.request_permission"
    const val ASK_USER = "daemon.ask_user"
}
