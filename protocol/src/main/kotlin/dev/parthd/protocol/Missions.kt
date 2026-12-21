package dev.parthd.protocol

import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerializationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.descriptors.nullable
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.JsonDecoder
import kotlinx.serialization.json.JsonEncoder
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject

/** A mission orchestrator's state. A value this client does not know decodes to [Unknown]. */
@Serializable(with = MissionStateSerializer::class)
enum class MissionState(val wire: String) {
    Planning("planning"),
    AwaitingInput("awaiting_input"),
    Initializing("initializing"),
    Running("running"),
    Paused("paused"),
    OrchestratorTurn("orchestrator_turn"),
    Completed("completed"),
    Unknown("unknown"),
    ;

    companion object {
        fun fromWire(value: String): MissionState = entries.firstOrNull { it.wire == value } ?: Unknown
    }
}

object MissionStateSerializer : KSerializer<MissionState> {
    override val descriptor: SerialDescriptor = PrimitiveSerialDescriptor("dev.parthd.protocol.MissionState", PrimitiveKind.STRING)

    override fun deserialize(decoder: Decoder): MissionState = MissionState.fromWire(decoder.decodeString())

    override fun serialize(encoder: Encoder, value: MissionState) = encoder.encodeString(value.wire)
}

/** The `mission` field of an `include_mission_metadata` session list row. Times are ISO strings. */
@Serializable
data class MissionSummary(
    val state: MissionState,
    val title: NullableNonBlankString = null,
    val workingDirectory: NullableNonBlankString = null,
    val createdAt: String? = null,
    val updatedAt: String? = null,
    val elapsedMs: WireTimestamp? = null,
    val completedFeatures: Int? = null,
    val totalFeatures: Int? = null,
)

/** The `mission` field of `load_session` on an orchestrator. */
@Serializable
data class MissionSnapshot(
    val state: MissionState,
    val updatedAt: String? = null,
    val title: NullableNonBlankString = null,
    val workingDirectory: NullableNonBlankString = null,
    val features: List<MissionFeature> = emptyList(),
    val progressLog: List<MissionProgressEntry> = emptyList(),
    val workerSessionIds: List<String> = emptyList(),
    val workerStates: Map<String, WorkerState> = emptyMap(),
    val tokenUsage: TokenUsage? = null,
    val tokenUsageBySessionId: Map<String, TokenUsage> = emptyMap(),
)

@Serializable
data class WorkerState(
    val startedAt: String,
    val completedAt: String? = null,
    val exitCode: Int? = null,
)

@Serializable
data class MissionFeature(
    val id: String,
    val description: String = "",
    /** `pending`, `in_progress`, `completed` or `cancelled`. */
    val status: String,
    val skillName: NullableNonBlankString = null,
    val preconditions: List<String> = emptyList(),
    val expectedBehavior: List<String> = emptyList(),
    val fulfills: List<String> = emptyList(),
    val milestone: NullableNonBlankString = null,
    val workerSessionIds: List<String> = emptyList(),
    val currentWorkerSessionId: String? = null,
    val completedWorkerSessionId: String? = null,
)

/** One line of the mission's progress log, keyed by its wire `type`. */
@Serializable(with = MissionProgressEntrySerializer::class)
sealed interface MissionProgressEntry {
    val timestamp: String

    @Serializable
    data class MissionAccepted(override val timestamp: String, val title: String) : MissionProgressEntry

    @Serializable
    data class MissionPaused(
        override val timestamp: String,
        /** `unrecoverable_usage_402`, `feature_retry_limit_exceeded` or `scope_growth_limit_exceeded`. */
        val pauseReason: String? = null,
    ) : MissionProgressEntry

    @Serializable
    data class MissionResumed(override val timestamp: String, val resumeWorkerSessionId: String? = null) : MissionProgressEntry

    @Serializable
    data class MissionRunStarted(override val timestamp: String, val message: NullableNonBlankString = null) : MissionProgressEntry

    @Serializable
    data class WorkerStarted(
        override val timestamp: String,
        val workerSessionId: String,
        val spawnId: String,
        val featureId: String? = null,
        val modelId: NullableNonBlankString = null,
        val substitutedFromModelId: NullableNonBlankString = null,
    ) : MissionProgressEntry

    @Serializable
    data class WorkerSelectedFeature(
        override val timestamp: String,
        val workerSessionId: String,
        val featureId: String,
    ) : MissionProgressEntry

    @Serializable
    data class WorkerCompleted(
        override val timestamp: String,
        val workerSessionId: String,
        val featureId: String,
        /** `success`, `partial` or `failure`. */
        val successState: String,
        val returnToOrchestrator: Boolean = false,
        val commitId: String? = null,
        val repoPath: String? = null,
        val exitCode: Int,
        val validatorsPassed: Boolean? = null,
        @Serializable(with = WorkerHandoffOrNull::class)
        val handoff: WorkerHandoff? = null,
    ) : MissionProgressEntry

    @Serializable
    data class WorkerFailed(
        override val timestamp: String,
        val workerSessionId: String? = null,
        val spawnId: String,
        val exitCode: Int? = null,
        val reason: NullableNonBlankString = null,
        /** `unrecoverable_usage_402` or `worker_exited_without_handoff`. */
        val failureReason: String? = null,
    ) : MissionProgressEntry

    @Serializable
    data class WorkerPaused(
        override val timestamp: String,
        val workerSessionId: String,
        val featureId: String? = null,
    ) : MissionProgressEntry

    @Serializable
    data class HandoffItemsDismissed(
        override val timestamp: String,
        val dismissals: List<HandoffDismissal> = emptyList(),
    ) : MissionProgressEntry

    @Serializable
    data class MilestoneValidationTriggered(
        override val timestamp: String,
        val milestone: String,
        val featureId: String,
    ) : MissionProgressEntry

    /** A type this client does not know, or a known type whose shape no longer matches. */
    data class Unknown(override val timestamp: String, val type: String, val raw: JsonObject) : MissionProgressEntry
}

@Serializable
data class HandoffDismissal(
    /** `discovered_issue`, `critical_context` or `incomplete_work`. */
    val type: String,
    val sourceFeatureId: String,
    val summary: String,
    val justification: String,
)

/** What a worker reports when it finishes a feature. */
@Serializable
data class WorkerHandoff(
    val salientSummary: String? = null,
    val whatWasImplemented: String = "",
    val whatWasLeftUndone: String = "",
    val verification: Verification = Verification(),
    val tests: Tests = Tests(),
    val discoveredIssues: List<Issue> = emptyList(),
    val skillFeedback: SkillFeedback? = null,
) {
    @Serializable
    data class Verification(
        val commandsRun: List<CommandRun> = emptyList(),
        val interactiveChecks: List<InteractiveCheck> = emptyList(),
    )

    @Serializable
    data class CommandRun(val command: String, val exitCode: Int, val observation: String = "")

    @Serializable
    data class InteractiveCheck(val action: String, val observed: String)

    @Serializable
    data class Tests(
        val added: List<TestFile> = emptyList(),
        val updated: List<String> = emptyList(),
        val coverage: String = "",
    )

    @Serializable
    data class TestFile(val file: String, val cases: List<TestCase> = emptyList())

    @Serializable
    data class TestCase(val name: String, val verifies: String)

    @Serializable
    data class Issue(
        /** `blocking`, `non_blocking` or `suggestion`. */
        val severity: String,
        val description: String,
        val suggestedFix: String? = null,
    )

    @Serializable
    data class SkillFeedback(
        val followedProcedure: Boolean,
        val deviations: List<Deviation> = emptyList(),
        val suggestedChanges: List<String> = emptyList(),
    )

    @Serializable
    data class Deviation(val step: String, val whatIDidInstead: String, val why: String)
}

/** Model overrides for a mission's workers and validators. */
@Serializable
data class MissionSettings(
    val workerModel: NullableNonBlankString = null,
    val workerReasoningEffort: String? = null,
    val validationWorkerModel: NullableNonBlankString = null,
    val validationWorkerReasoningEffort: String? = null,
    val skipScrutiny: Boolean? = null,
    val skipUserTesting: Boolean? = null,
)

@Serializable
data class CwdParams(val cwd: String)

@Serializable
data class WorkingDirectoryParams(val workingDirectory: String)

/** Checked on the daemon's machine. [error] is e.g. `Directory not found`, `Permission denied` or `Path is not a directory`. */
@Serializable
data class WorkingDirectoryCheck(
    val isValid: Boolean,
    val error: NullableNonBlankString = null,
    val resolvedPath: NullableNonBlankString = null,
)

@Serializable
data class MissionReadiness(
    val isGitRepo: Boolean,
    val hasRemote: Boolean,
    val remoteUrl: String? = null,
    val isEmpty: Boolean,
    @Serializable(with = ReadinessWarningOrNull::class)
    val warning: ReadinessWarning? = null,
) {
    @Serializable
    data class ReadinessWarning(
        /** `ok`, `no_git`, `no_remote`, `no_report` or `low_score`. */
        val state: String,
        /** 1 to 5. */
        val level: Int? = null,
        val repoUrl: String? = null,
    )
}

@Serializable
data class KillWorkerSessionParams(
    /** The orchestrator session. */
    val sessionId: String,
    val workerSessionId: String,
)

object MissionProgressEntrySerializer : KSerializer<MissionProgressEntry> {
    override val descriptor: SerialDescriptor = JsonObject.serializer().descriptor

    override fun deserialize(decoder: Decoder): MissionProgressEntry {
        val json = (decoder as JsonDecoder).json
        val obj = decoder.decodeJsonElement().jsonObject
        val type = obj.string("type").orEmpty()
        val unknown = MissionProgressEntry.Unknown(obj.string("timestamp").orEmpty(), type, obj)
        val serializer = serializerFor(type) ?: return unknown
        // A single bad entry must not drop the whole progress log.
        return try {
            json.decodeFromJsonElement(serializer, obj)
        } catch (e: SerializationException) {
            unknown
        } catch (e: IllegalArgumentException) {
            unknown
        }
    }

    override fun serialize(encoder: Encoder, value: MissionProgressEntry) {
        val json = (encoder as JsonEncoder).json
        val (type, element) = when (value) {
            is MissionProgressEntry.Unknown -> return encoder.encodeJsonElement(value.raw)
            is MissionProgressEntry.MissionAccepted -> "mission_accepted" to json.encodeToJsonElement(MissionProgressEntry.MissionAccepted.serializer(), value)
            is MissionProgressEntry.MissionPaused -> "mission_paused" to json.encodeToJsonElement(MissionProgressEntry.MissionPaused.serializer(), value)
            is MissionProgressEntry.MissionResumed -> "mission_resumed" to json.encodeToJsonElement(MissionProgressEntry.MissionResumed.serializer(), value)
            is MissionProgressEntry.MissionRunStarted -> "mission_run_started" to json.encodeToJsonElement(MissionProgressEntry.MissionRunStarted.serializer(), value)
            is MissionProgressEntry.WorkerStarted -> "worker_started" to json.encodeToJsonElement(MissionProgressEntry.WorkerStarted.serializer(), value)
            is MissionProgressEntry.WorkerSelectedFeature -> "worker_selected_feature" to json.encodeToJsonElement(MissionProgressEntry.WorkerSelectedFeature.serializer(), value)
            is MissionProgressEntry.WorkerCompleted -> "worker_completed" to json.encodeToJsonElement(MissionProgressEntry.WorkerCompleted.serializer(), value)
            is MissionProgressEntry.WorkerFailed -> "worker_failed" to json.encodeToJsonElement(MissionProgressEntry.WorkerFailed.serializer(), value)
            is MissionProgressEntry.WorkerPaused -> "worker_paused" to json.encodeToJsonElement(MissionProgressEntry.WorkerPaused.serializer(), value)
            is MissionProgressEntry.HandoffItemsDismissed -> "handoff_items_dismissed" to json.encodeToJsonElement(MissionProgressEntry.HandoffItemsDismissed.serializer(), value)
            is MissionProgressEntry.MilestoneValidationTriggered -> "milestone_validation_triggered" to json.encodeToJsonElement(MissionProgressEntry.MilestoneValidationTriggered.serializer(), value)
        }
        encoder.encodeJsonElement(JsonObject(mapOf("type" to JsonPrimitive(type)) + element.jsonObject))
    }

    private fun serializerFor(type: String): KSerializer<out MissionProgressEntry>? = when (type) {
        "mission_accepted" -> MissionProgressEntry.MissionAccepted.serializer()
        "mission_paused" -> MissionProgressEntry.MissionPaused.serializer()
        "mission_resumed" -> MissionProgressEntry.MissionResumed.serializer()
        "mission_run_started" -> MissionProgressEntry.MissionRunStarted.serializer()
        "worker_started" -> MissionProgressEntry.WorkerStarted.serializer()
        "worker_selected_feature" -> MissionProgressEntry.WorkerSelectedFeature.serializer()
        "worker_completed" -> MissionProgressEntry.WorkerCompleted.serializer()
        "worker_failed" -> MissionProgressEntry.WorkerFailed.serializer()
        "worker_paused" -> MissionProgressEntry.WorkerPaused.serializer()
        "handoff_items_dismissed" -> MissionProgressEntry.HandoffItemsDismissed.serializer()
        "milestone_validation_triggered" -> MissionProgressEntry.MilestoneValidationTriggered.serializer()
        else -> null
    }
}

/**
 * Decodes to null instead of throwing when the value no longer matches [inner]. Mirrors the
 * desktop's `.optional().catch(undefined)`, so one malformed nested object cannot fail its parent.
 */
open class OrNullSerializer<T : Any>(private val inner: KSerializer<T>) : KSerializer<T?> {
    override val descriptor: SerialDescriptor = inner.descriptor.nullable

    override fun deserialize(decoder: Decoder): T? {
        val json = (decoder as JsonDecoder).json
        val element = decoder.decodeJsonElement()
        if (element is JsonNull) return null
        return try {
            json.decodeFromJsonElement(inner, element)
        } catch (e: SerializationException) {
            null
        } catch (e: IllegalArgumentException) {
            null
        }
    }

    override fun serialize(encoder: Encoder, value: T?) {
        if (value == null) encoder.encodeNull() else encoder.encodeSerializableValue(inner, value)
    }
}

object MissionSummaryOrNull : OrNullSerializer<MissionSummary>(MissionSummary.serializer())

object MissionSnapshotOrNull : OrNullSerializer<MissionSnapshot>(MissionSnapshot.serializer())

object WorkerHandoffOrNull : OrNullSerializer<WorkerHandoff>(WorkerHandoff.serializer())

object ReadinessWarningOrNull : OrNullSerializer<MissionReadiness.ReadinessWarning>(MissionReadiness.ReadinessWarning.serializer())
