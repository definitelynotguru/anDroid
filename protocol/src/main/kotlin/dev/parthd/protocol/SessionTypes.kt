package dev.parthd.protocol

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

@Serializable
data object NoParams

@Serializable
data object EmptyResult

@Serializable
data class SuccessResult(val success: Boolean)

@Serializable
data class AuthenticateParams(
    val apiKey: String? = null,
    val token: String? = null,
    val connectionId: String? = null,
    val caller: String = "sdk",
    val metadata: ConnectionMetadata = ConnectionMetadata(),
)

/** The daemon rejects `daemon.authenticate` with -32700 when this is missing. */
@Serializable
data class ConnectionMetadata(
    val tracing: Tracing = Tracing(),
    val sdk: SdkInfo = SdkInfo(),
) {
    @Serializable
    data class Tracing(
        val app: String = "sdk",
        val machineType: String = "local",
        val daemonTransport: String = "ws_localhost",
    )

    @Serializable
    data class SdkInfo(
        val language: String = "typescript",
        val version: String = "0.9.1",
    )
}

@Serializable
data class AuthenticateResult(val userId: String, val orgId: String)

@Serializable
data class ConnectionStatus(
    val isDroidCLIInPath: Boolean = false,
    val droidCLIVersion: String? = null,
    val homedir: String? = null,
    val platform: String? = null,
    val hostId: String? = null,
)

@Serializable
data class DefaultSettings(
    val modelId: String? = null,
    val reasoningEffort: String? = null,
    val interactionMode: String? = null,
    val autonomyLevel: String? = null,
    val autonomyMode: String? = null,
    val maxAutonomyLevel: String? = null,
    val availableAutonomyLevels: List<String> = emptyList(),
    val specModeModelId: String? = null,
    val specModeReasoningEffort: String? = null,
    val legacyModelOverrides: List<String> = emptyList(),
    /** The user's mission defaults, which a mission's settings start from. */
    val missionSettings: MissionSettings? = null,
    val management: DefaultsManagement? = null,
)

/** Which defaults a policy sets, so the user cannot change them. Only the fields the app edits are read. */
@Serializable
data class DefaultsManagement(
    val modelId: Managed? = null,
    val reasoningEffort: Managed? = null,
    val autonomyLevel: Managed? = null,
)

@Serializable
data class Managed(val disabled: Boolean = false, val source: String? = null)

/** A partial request: only the fields set go out. The daemon decides what follows from them, so the defaults it answers with are the ones to show. */
@Serializable
data class UpdateSessionDefaultsParams(
    val acknowledgeLegacyModelId: String? = null,
    val modelId: String? = null,
    val reasoningEffort: String? = null,
    val autonomyLevel: String? = null,
)

/** droid 1.17.2 answers with the defaults after the change. */
@Serializable
data class UpdateSessionDefaultsResult(val defaults: DefaultSettings? = null)

@Serializable
data class ListModelsParams(val includeDisabled: Boolean? = null)

@Serializable
data class ListModelsResult(val models: List<ModelInfo>)

@Serializable
data class ModelInfo(
    val id: String,
    val displayName: NullableNonBlankString = null,
    val shortDisplayName: NullableNonBlankString = null,
    val modelProvider: String? = null,
    val supportedReasoningEfforts: List<String> = emptyList(),
    val defaultReasoningEffort: String? = null,
    val isCustom: Boolean = false,
    val disabled: Boolean = false,
    val disabledReason: NullableNonBlankString = null,
    val kind: String? = null,
    val variantBadge: NullableNonBlankString = null,
    val isNew: Boolean = false,
    /** The cost against the base rate, after any promotion. Custom models have none. */
    val tokenMultiplier: Double? = null,
    val promoLabel: NullableNonBlankString = null,
    val noImageSupport: Boolean = false,
    /** The daemon reads a PDF only when this is true. Custom models leave it out and never read one. */
    val supportsPDFs: Boolean = false,
)

@Serializable
data class SessionSettings(
    val modelId: String,
    val reasoningEffort: String,
    val interactionMode: String? = null,
    val autonomyLevel: String? = null,
    val availableAutonomyLevels: List<String> = emptyList(),
    val specModeModelId: String? = null,
    val specModeReasoningEffort: String? = null,
    /** Null from load_session until the mission's proposal is accepted; the `settings_updated` echo carries it. */
    val missionSettings: MissionSettings? = null,
    val tags: List<SessionTag> = emptyList(),
)

@Serializable
data class SessionTag(val name: String, val metadata: Map<String, String>? = null)

@Serializable
data class SessionListFilter(
    val missionSessions: Boolean? = null,
    val includeBtwForks: Boolean? = null,
    /** `v1` or `v2`. Only `list_available_sessions` reads this and [missionStates]. */
    val missionVersion: String? = null,
    val missionStates: List<MissionState>? = null,
)

@Serializable
data class ListOpenedSessionsParams(val filter: SessionListFilter? = null)

@Serializable
data class ListOpenedSessionsResult(val sessions: List<OpenedSession>)

@Serializable
data class OpenedSession(
    val sessionId: String,
    val hostId: String? = null,
    /** Unix epoch seconds. */
    val updatedAt: WireTimestamp,
    val workingState: String,
    val title: NullableNonBlankString = null,
    val cwd: NullableNonBlankString = null,
    val repoRoot: NullableNonBlankString = null,
    val messagesCount: Int? = null,
    val pendingPermissionRequestCount: Int = 0,
    val pendingAskUserRequestCount: Int = 0,
    val callingSessionId: String? = null,
    val tags: List<SessionTag> = emptyList(),
)

@Serializable
data class ListAvailableSessionsParams(
    val limit: Int? = null,
    /** Unix epoch seconds cursor, from [ListAvailableSessionsResult.nextCursor]. */
    val endBefore: WireCursor? = null,
    val includeArchived: Boolean? = null,
    /** Fills [AvailableSession.mission] on mission orchestrators. */
    val includeMissionMetadata: Boolean? = null,
    val filter: SessionListFilter? = null,
)

@Serializable
data class ListAvailableSessionsResult(
    val sessions: List<AvailableSession>,
    val hasMore: Boolean = false,
    val nextCursor: WireCursor? = null,
)

@Serializable
data class AvailableSession(
    val sessionId: String,
    val hostId: String? = null,
    /** Unix epoch seconds. */
    val createdAt: WireTimestamp? = null,
    /** Unix epoch seconds. */
    val updatedAt: WireTimestamp,
    val title: NullableNonBlankString = null,
    val cwd: NullableNonBlankString = null,
    val repoRoot: NullableNonBlankString = null,
    val messagesCount: Int? = null,
    val archivedAt: String? = null,
    val workingState: String? = null,
    val pendingPermissionRequestCount: Int = 0,
    val pendingAskUserRequestCount: Int = 0,
    val callingSessionId: String? = null,
    val organizationId: String? = null,
    /** `orchestrator` or `worker` on a mission session. */
    val decompSessionType: String? = null,
    val tags: List<SessionTag> = emptyList(),
    @Serializable(with = MissionSummaryOrNull::class)
    val mission: MissionSummary? = null,
)

@Serializable
data class InitializeSessionParams(
    val cwd: String,
    /** The API key. The daemon refuses to create a session without it. */
    val token: String,
    val sessionId: String? = null,
    val machineId: String = "local",
    val autonomyLevel: String? = null,
    val interactionMode: String? = null,
    val modelId: String? = null,
    val reasoningEffort: String? = null,
    val title: String? = null,
    val sessionOriginHint: String? = null,
    val tags: List<SessionTag>? = null,
    /** `orchestrator` starts a mission orchestrator. */
    val decompSessionType: String? = null,
    val missionSettings: MissionSettings? = null,
    /** `private` or `organization`. */
    val privacyLevel: String? = null,
)

/** Messages are rendered later by the chat screen, so they stay untyped here. */
@Serializable
data class SessionSnapshot(
    val messages: List<JsonObject> = emptyList(),
    val title: NullableNonBlankString = null,
)

@Serializable
data class InitializeSessionResult(
    val sessionId: String,
    val hostId: String? = null,
    val session: SessionSnapshot = SessionSnapshot(),
    val settings: SessionSettings,
)

@Serializable
data class LoadSessionParams(
    val sessionId: String,
    /** The API key. */
    val token: String,
    val messageLimit: Int? = null,
    val loadAllMessages: Boolean? = null,
)

@Serializable
data class LoadSessionResult(
    val session: SessionSnapshot = SessionSnapshot(),
    val settings: SessionSettings,
    val isAgentLoopInProgress: Boolean = false,
    val workingState: String? = null,
    val hasOlderMessages: Boolean = false,
    val pendingPermissions: List<PendingPermission> = emptyList(),
    val pendingAskUserRequests: List<PendingAskUser> = emptyList(),
    val queuedMessages: List<JsonObject> = emptyList(),
    val cwd: NullableNonBlankString = null,
    /** Unix epoch seconds. */
    val updatedAt: WireTimestamp? = null,
    val tokenUsage: TokenUsage? = null,
    val inclusiveTokenUsage: TokenUsage? = null,
    val lastCallTokenUsage: TokenUsage? = null,
    /** Set only on a mission orchestrator. */
    @Serializable(with = MissionSnapshotOrNull::class)
    val mission: MissionSnapshot? = null,
    /** The session that started this one: a subagent's caller, or a worker's mission. */
    val callingSessionId: String? = null,
    /** `orchestrator` or `worker` on a mission session. */
    val decompSessionType: String? = null,
)

@Serializable
data class PendingPermission(
    val requestId: String,
    val toolUses: List<ToolConfirmation> = emptyList(),
    @Serializable(with = ValidPermissionOptionsSerializer::class)
    val options: List<PermissionOption> = emptyList(),
)

@Serializable
data class PendingAskUser(
    val requestId: String,
    val toolCallId: String? = null,
    val questions: List<AskUserQuestion> = emptyList(),
)

@Serializable
data class TokenUsage(
    val inputTokens: Long = 0,
    val outputTokens: Long = 0,
    val cacheCreationTokens: Long = 0,
    val cacheReadTokens: Long = 0,
    val thinkingTokens: Long = 0,
    val factoryCredits: Double? = null,
)

@Serializable
data class AddUserMessageParams(
    val sessionId: String,
    val text: String,
    val messageId: String? = null,
    val userMessageSource: String? = null,
    /** Records the message without starting a turn. */
    val skipAgentLoop: Boolean? = null,
    /** `user_only` shows it without sending it to the model; `llm_only` the reverse. */
    val visibility: String? = null,
    /** Dropped by droid 0.244 when [skipAgentLoop] is set, as are [files]. */
    val images: List<ImageSource>? = null,
    val files: List<FileSource>? = null,
)

/** [mediaType] is `image/jpeg`, `image/png`, `image/gif`, or `image/webp`. */
@Serializable
data class ImageSource(val data: String, val mediaType: String = "image/jpeg", val type: String = "base64")

@Serializable
sealed interface FileSource {
    val name: String?

    @Serializable
    @SerialName("base64")
    data class Pdf(val data: String, override val name: String? = null, val mediaType: String = "application/pdf") : FileSource

    @Serializable
    @SerialName("text")
    data class Text(val data: String, override val name: String? = null, val mediaType: String = "text/plain") : FileSource
}

@Serializable
data class SessionIdParams(val sessionId: String)

@Serializable
data class UpdateSessionSettingsParams(
    val sessionId: String,
    val modelId: String? = null,
    val reasoningEffort: String? = null,
    /** `auto`, `spec`, `agi` or `mission`. */
    val interactionMode: String? = null,
    val autonomyLevel: String? = null,
    val specModeModelId: String? = null,
    val specModeReasoningEffort: String? = null,
    val missionSettings: MissionSettings? = null,
)

@Serializable
data class GetSessionMessagesParams(
    val sessionId: String,
    val limit: Int? = null,
    val cursor: String? = null,
    val role: String? = null,
)

@Serializable
data class GetSessionMessagesResult(
    val messages: List<JsonObject>,
    val hasMore: Boolean = false,
    val nextCursor: String? = null,
)

@Serializable
data class RenameSessionParams(val sessionId: String, val title: String)

@Serializable
data class ForkSessionParams(val sessionId: String, val title: String? = null)

@Serializable
data class ForkSessionResult(val newSessionId: String)

/** A file `daemon.get_rewind_info` lists; [contentHash] and [size] come only with a file it can restore. */
@Serializable
data class RewindFile(val filePath: String, val contentHash: String? = null, val size: Long? = null)

/**
 * Makes a new session holding the messages before [messageId], titled [forkTitle]. The daemon leaves
 * the source session as it was, and touches only the files the lists name.
 */
@Serializable
data class ExecuteRewindParams(
    val sessionId: String,
    val messageId: String,
    val filesToRestore: List<RewindFile> = emptyList(),
    val filesToDelete: List<RewindFile> = emptyList(),
    val forkTitle: String,
)

@Serializable
data class ExecuteRewindResult(
    val newSessionId: String,
    val restoredCount: Int = 0,
    val deletedCount: Int = 0,
    val failedRestoreCount: Int = 0,
    val failedDeleteCount: Int = 0,
)

@Serializable
data class CompactSessionParams(
    val sessionId: String,
    val customInstructions: String? = null,
    /** `handoff` starts a new session from the summary. Without it the session is compressed in place. */
    val mode: String? = null,
)

/** In place, [newSessionId] is the session that was compressed. */
@Serializable
data class CompactSessionResult(val newSessionId: String, val removedCount: Int)

@Serializable
data class ArchiveSessionParams(
    val sessionId: String,
    /** Archive even while a turn is running. Without it the daemon refuses a busy session. */
    val force: Boolean? = null,
)

@Serializable
data class ArchiveSessionResult(val success: Boolean, val archivedAt: String)

@Serializable
data class SearchSessionsParams(
    val query: String,
    val kind: String? = null,
    val limitSessions: Int? = null,
    val limitHitsPerSession: Int? = null,
    val contextChars: Int? = null,
)

@Serializable
data class SearchSessionsResult(val query: String, val sessions: List<SessionSearchResult>)

@Serializable
data class SessionSearchResult(
    val sessionId: String,
    val title: NullableNonBlankString = null,
    /** Unix epoch milliseconds. */
    val updatedAt: WireTimestamp? = null,
    val hits: List<SessionSearchHit> = emptyList(),
)

@Serializable
data class SessionSearchHit(
    val docId: String,
    val kind: String,
    val score: Double? = null,
    val toolName: NullableNonBlankString = null,
    val messageRole: String? = null,
    val snippets: List<String> = emptyList(),
)

@Serializable
data class ContextBreakdown(
    val modelId: String,
    val modelDisplayName: NullableNonBlankString = null,
    val contextBudget: Long,
    val usedTokens: Long,
    val freeTokens: Long,
    val lastCallCompactionTokens: Long? = null,
    val categories: List<ContextCategory> = emptyList(),
    val skills: List<ContextEntry> = emptyList(),
    val mcpServers: List<ContextEntry> = emptyList(),
    val droids: List<ContextEntry> = emptyList(),
)

@Serializable
data class ContextCategory(val name: String, val tokens: Long, val colorKey: String)

@Serializable
data class ContextEntry(
    val name: String,
    val tokens: Long,
    val location: String? = null,
    val toolCount: Int? = null,
)

@Serializable
data class ListCommandsResult(val commands: List<CustomCommand>)

@Serializable
data class CustomCommand(
    val name: String,
    val description: String,
    val argumentHint: NullableNonBlankString = null,
    val isExecutable: Boolean = false,
)

@Serializable
data class ListSkillsResult(val skills: List<SkillInfo>, val projectAvailable: Boolean? = null)

@Serializable
data class SkillInfo(
    val name: String,
    val description: NullableNonBlankString = null,
    val location: NullableNonBlankString = null,
    val filePath: NullableNonBlankString = null,
    val enabled: Boolean? = null,
    val userInvocable: Boolean? = null,
    val content: NullableNonBlankString = null,
)
