package dev.parthd.android.missions

import dev.parthd.android.MachineId
import dev.parthd.protocol.AvailableSession
import dev.parthd.protocol.MissionFeature
import dev.parthd.protocol.MissionProgressEntry
import dev.parthd.protocol.MissionSettings
import dev.parthd.protocol.MissionSnapshot
import dev.parthd.protocol.MissionState
import dev.parthd.protocol.ModelInfo
import dev.parthd.protocol.NonBlankString
import dev.parthd.protocol.SessionTag
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/** Desktop's Resume sends this to the orchestrator. */
const val MISSION_RESUME_TEXT = "[resume the mission]"

/** Desktop's Missions v1 tag; its metadata carries the role and the orchestrator's session id as the mission id. */
const val MISSION_TAG = "mission-session"
const val MODE_MISSION = "mission"
const val ROLE_ORCHESTRATOR = "orchestrator"
const val ROLE_WORKER = "worker"
private const val LEGACY_ORCHESTRATOR_TAG = "mission-orchestrator"
private const val LEGACY_WORKER_TAG = "mission-worker"
private const val V2_TAG = "mission-v2"

/** Desktop's status labels. Null for a state this client does not know. */
fun stateLabel(state: MissionState): String? = when (state) {
    MissionState.Planning -> "Planning"
    MissionState.AwaitingInput -> "Awaiting input"
    MissionState.Initializing -> "Initializing"
    MissionState.Running -> "Running"
    MissionState.Paused -> "Paused"
    MissionState.OrchestratorTurn -> "Orchestrator turn"
    MissionState.Completed -> "Completed"
    MissionState.Unknown -> null
}

/** Pause shows while the orchestrator is driving the run, as on desktop. */
fun canPause(state: MissionState) = state == MissionState.Running || state == MissionState.OrchestratorTurn

fun canResume(state: MissionState) = state == MissionState.Paused

/**
 * Desktop's resume mark: set only while paused, and changed by a new state or a new last progress
 * entry. A resume sent at one mark shows as Resuming until the mark moves on.
 */
fun resumeKey(mission: MissionSnapshot?): String? {
    if (mission?.state != MissionState.Paused) return null
    val last = mission.progressLog.lastOrNull()
    return "${mission.state.wire}:${mission.progressLog.size}:${last?.timestamp}:${last?.javaClass?.simpleName}"
}

data class MissionRow(
    val sessionId: String,
    val machineId: MachineId,
    val machineName: String,
    /** "Mission" when neither the mission nor the session has a title, as desktop shows it. */
    val title: String,
    val state: MissionState,
    /** The last segment of the working directory. */
    val repository: String?,
    val completedFeatures: Int,
    val totalFeatures: Int,
    /** Unix epoch seconds. */
    val createdAt: Long,
    /** Unix epoch seconds. */
    val updatedAt: Long,
    /** The daemon's active time for the run, when it reports one. */
    val elapsedMs: Long?,
    /** When the list was fetched, so a running mission's listed time can keep counting. */
    val fetchedAtMs: Long? = null,
    /** Neither the mission nor the session has a title, so [title] is the placeholder. */
    val untitled: Boolean = false,
    /** The full working directory path when reported by the daemon. */
    val workingDirectory: String? = null,
)

/** Desktop's Mission Control filters. Running is every state but Paused and Completed. */
enum class MissionFilter(val label: String, val empty: String) {
    All("All", "No missions yet"),
    Running("Running", "No running missions"),
    Paused("Paused", "No paused missions"),
    Completed("Completed", "No completed missions"),
    ;

    fun matches(state: MissionState): Boolean = when (this) {
        All -> true
        Running -> state != MissionState.Paused && state != MissionState.Completed
        Paused -> state == MissionState.Paused
        Completed -> state == MissionState.Completed
    }
}

/** Desktop's mission role for a session, from its type, its mission tag, or a legacy or v2 tag. */
internal fun missionRole(session: AvailableSession): String? {
    session.decompSessionType?.takeIf { it == ROLE_ORCHESTRATOR || it == ROLE_WORKER }?.let { return it }
    return missionRole(session.tags)
}

/** Desktop's mission role from a session's tags alone. */
internal fun missionRole(tags: List<SessionTag>): String? {
    // Any worker mark wins, so a session tagged both ways never lists as a mission of its own.
    val roles = tags.filter { it.name == MISSION_TAG }.mapNotNull { it.metadata?.get("role") }
    if (ROLE_WORKER in roles) return ROLE_WORKER
    if (ROLE_ORCHESTRATOR in roles) return ROLE_ORCHESTRATOR
    tags.firstOrNull { it.name == V2_TAG }?.metadata?.get("kind")?.let { return if (it == ROLE_ORCHESTRATOR) ROLE_ORCHESTRATOR else ROLE_WORKER }
    if (tags.any { it.name == LEGACY_ORCHESTRATOR_TAG }) return ROLE_ORCHESTRATOR
    if (tags.any { it.name == LEGACY_WORKER_TAG }) return ROLE_WORKER
    return null
}

/**
 * Orchestrators only, as desktop lists them: a session marked as one, or an unmarked session with
 * mission metadata and no tags at all. Workers, other tagged sessions, and archived ones are left out.
 */
fun missionRows(machineId: MachineId, machineName: String, sessions: List<AvailableSession>, fetchedAtMs: Long? = null): List<MissionRow> = sessions
    .filter { session ->
        val role = missionRole(session)
        session.archivedAt == null && (role == ROLE_ORCHESTRATOR || (role == null && session.mission != null && session.tags.isEmpty()))
    }
    .map { session ->
        val mission = session.mission
        val cwd = (mission?.workingDirectory ?: session.cwd)?.value
        val title = (mission?.title ?: session.title)?.value?.let(::decodeEntities)?.takeIf { it.isNotBlank() }
        MissionRow(
            sessionId = session.sessionId,
            machineId = machineId,
            machineName = machineName,
            title = title ?: "Mission",
            state = mission?.state ?: MissionState.Unknown,
            repository = cwd?.let(::lastSegment),
            completedFeatures = mission?.completedFeatures ?: 0,
            totalFeatures = mission?.totalFeatures ?: 0,
            createdAt = session.createdAt ?: mission?.createdAt?.let(::epochSeconds) ?: session.updatedAt,
            updatedAt = session.updatedAt,
            elapsedMs = mission?.elapsedMs,
            fetchedAtMs = fetchedAtMs,
            untitled = title == null,
            workingDirectory = cwd,
        )
    }

private val ENTITY = Regex("&(#[0-9]+|#[xX][0-9a-fA-F]+|amp|lt|gt|quot|apos);")

/** Titles can arrive HTML-escaped, so the common named entities and numeric ones are turned back into text. */
fun decodeEntities(text: String): String = ENTITY.replace(text) { match ->
    when (val name = match.groupValues[1]) {
        "amp" -> "&"
        "lt" -> "<"
        "gt" -> ">"
        "quot" -> "\""
        "apos" -> "'"
        else -> {
            val code = if (name[1] == 'x' || name[1] == 'X') name.drop(2).toIntOrNull(16) else name.drop(1).toIntOrNull()
            code?.takeIf { Character.isValidCodePoint(it) && it != 0 }?.let { String(Character.toChars(it)) } ?: match.value
        }
    }
}

fun lastSegment(path: String): String = path.trimEnd('/', '\\').substringAfterLast('/').substringAfterLast('\\').ifEmpty { path }

private val HOME_PREFIX = Regex("^/(?:home|Users)/[^/]+(?=/|$)")

/** Replaces a local home prefix with `~` so mission paths read cleanly on narrow screens. */
fun shortPath(path: String): String = HOME_PREFIX.replace(path.trimEnd('/'), "~").ifEmpty { path }

private val MISSION_DATE_FORMAT = DateTimeFormatter.ofPattern("d MMM, HH:mm", Locale.ENGLISH)

/** Formats a real epoch-second timestamp like `20 Oct, 17:17`, or empty for synthetic zero timestamps. */
fun missionTimestamp(epochSeconds: Long): String =
    if (epochSeconds <= 86_400L) "" else MISSION_DATE_FORMAT.format(Instant.ofEpochSecond(epochSeconds).atZone(ZoneId.systemDefault()))

internal fun epochMillis(iso: String): Long? = runCatching { Instant.parse(iso) }.recoverCatching { OffsetDateTime.parse(iso).toInstant() }
    .getOrNull()?.toEpochMilli()

private fun epochSeconds(iso: String): Long? = epochMillis(iso)?.div(1000)

private val RUN_STATES = setOf(MissionState.Initializing, MissionState.Running, MissionState.OrchestratorTurn)

/**
 * Desktop's active time: every run in the log, from a run start or resume to the next pause. A run
 * still open counts to [nowMs] while the mission runs, else to the last entry. Null before any run.
 */
internal fun loggedActiveMs(mission: MissionSnapshot, nowMs: Long): Long? {
    var total = 0L
    var open: Long? = null
    var last: Long? = null
    var ran = false
    for (entry in mission.progressLog) {
        val at = epochMillis(entry.timestamp) ?: continue
        last = at
        when (entry) {
            is MissionProgressEntry.MissionRunStarted, is MissionProgressEntry.MissionResumed -> {
                ran = true
                if (open == null) open = at
            }
            is MissionProgressEntry.MissionPaused -> {
                open?.let { total += (at - it).coerceAtLeast(0) }
                open = null
            }
            else -> {}
        }
    }
    open?.let { started -> (if (mission.state in RUN_STATES) nowMs else last)?.let { total += (it - started).coerceAtLeast(0) } }
    return if (ran) total.coerceAtLeast(0) else null
}

/**
 * The log's active time, as desktop prefers it. Else the daemon's [listed] time, counting on from
 * [listedAtMs] while the orchestrator drives the run. Null when neither is known. A log that ends
 * on an unclosed run start counts zero, so it gives way to a listed time.
 */
fun elapsedMs(listed: Long?, mission: MissionSnapshot, nowMs: Long, listedAtMs: Long? = null): Long? {
    loggedActiveMs(mission, nowMs)?.takeIf { it > 0 || listed == null }?.let { return it }
    if (listed == null) return null
    return if (listedAtMs != null && canPause(mission.state)) listed + (nowMs - listedAtMs).coerceAtLeast(0) else listed
}

/** Null while the active time is unknown, where desktop shows a dash. */
fun activeTime(ms: Long?): String? = ms?.let(::formatElapsed)

fun formatElapsed(ms: Long): String {
    val minutes = ms / 60_000
    return when {
        minutes < 1 -> "${ms / 1000}s"
        minutes < 60 -> "${minutes}m"
        else -> "${minutes / 60}h ${minutes % 60}m"
    }
}

private val VALIDATOR_SKILLS = setOf("scrutiny-validator", "user-testing-validator")

fun isValidator(feature: MissionFeature?) = feature?.skillName?.value in VALIDATOR_SKILLS

/** Desktop's label for an id: dashes become spaces and the first letter is capitalized. */
fun featureLabel(id: String): String = id.replace('-', ' ').replaceFirstChar { it.uppercaseChar() }

/** Desktop's milestone title: dashes become spaces and every word is capitalized. */
fun milestoneTitle(milestone: String): String =
    milestone.replace('-', ' ').split(' ').joinToString(" ") { word -> word.replaceFirstChar { it.uppercaseChar() } }

data class MilestoneGroup(val number: Int, val milestone: String, val features: List<MissionFeature>) {
    val heading: String get() = "Milestone $number · ${milestoneTitle(milestone)}"
}

private const val UNASSIGNED = "Unassigned"

private val STATUS_ORDER = listOf("completed", "in_progress", "pending", "cancelled")

/**
 * Desktop's grouping: by milestone in first-seen order, then finished milestones first, then
 * started ones, then pending ones, ties kept in plan order. Inside a milestone, completed
 * features come first, then in progress, pending, and cancelled.
 */
fun groupFeatures(features: List<MissionFeature>): List<MilestoneGroup> {
    val groups = LinkedHashMap<String, MutableList<MissionFeature>>()
    val firstIndex = mutableMapOf<String, Int>()
    val firstWorkIndex = mutableMapOf<String, Int>()
    features.forEachIndexed { index, feature ->
        val key = feature.milestone?.value ?: UNASSIGNED
        groups.getOrPut(key) { mutableListOf() } += feature
        firstIndex.putIfAbsent(key, index)
        if (!isValidator(feature)) firstWorkIndex.putIfAbsent(key, index)
    }
    fun rank(list: List<MissionFeature>): Int {
        val completed = list.any { it.status == "completed" }
        val inProgress = list.any { it.status == "in_progress" }
        val pending = list.any { it.status == "pending" }
        return when {
            completed && !inProgress && !pending -> 0
            completed || inProgress -> 1
            pending -> 2
            else -> 3
        }
    }
    return groups.entries
        .sortedWith(compareBy({ rank(it.value) }, { firstWorkIndex[it.key] ?: firstIndex.getValue(it.key) }))
        .mapIndexed { index, (milestone, list) ->
            MilestoneGroup(index + 1, milestone, list.sortedBy { STATUS_ORDER.indexOf(it.status).let { order -> if (order < 0) STATUS_ORDER.size else order } })
        }
}

/** How a worker ended, or that it has not. */
sealed interface WorkerStatus {
    data object Running : WorkerStatus

    data object Done : WorkerStatus

    /** [reason] is the daemon's own text; [failureReason] its code when the text is blank. */
    data class Failed(val exitCode: Int?, val reason: String? = null, val failureReason: String? = null) : WorkerStatus
}

data class WorkerRow(
    val sessionId: String,
    /** "Worker #2" or "Validator #1", numbered separately as desktop does. */
    val name: String,
    val status: WorkerStatus,
    /** The feature it works on, as desktop labels it. */
    val feature: String?,
)

private fun featureOf(mission: MissionSnapshot, workerSessionId: String): MissionFeature? = mission.features.lastOrNull {
    workerSessionId in it.workerSessionIds || it.currentWorkerSessionId == workerSessionId || it.completedWorkerSessionId == workerSessionId
}

/**
 * The worker's last completed or failed log entry decides, since its state can miss its end or
 * record exit 0 for a crash. Completed counts as done only on success. Without either entry, a
 * non-zero exit is a failure and any other end is done.
 */
internal fun workerStatus(mission: MissionSnapshot, workerSessionId: String): WorkerStatus {
    val state = mission.workerStates[workerSessionId]
    val last = mission.progressLog.lastOrNull {
        (it is MissionProgressEntry.WorkerCompleted && it.workerSessionId == workerSessionId) ||
            (it is MissionProgressEntry.WorkerFailed && it.workerSessionId == workerSessionId)
    }
    return when (last) {
        is MissionProgressEntry.WorkerFailed ->
            WorkerStatus.Failed(last.exitCode ?: state?.exitCode, last.reason?.value?.trim(), last.failureReason)
        is MissionProgressEntry.WorkerCompleted ->
            if (last.successState == "success") WorkerStatus.Done else WorkerStatus.Failed(last.exitCode)
        else -> when {
            state?.exitCode != null && state.exitCode != 0 -> WorkerStatus.Failed(state.exitCode)
            state?.exitCode != null || state?.completedAt != null -> WorkerStatus.Done
            else -> WorkerStatus.Running
        }
    }
}

fun canStop(worker: WorkerRow) = worker.status == WorkerStatus.Running

enum class MissionRole { Worker, Validator }

fun MissionSettings.overlaid(patch: MissionSettings) = MissionSettings(
    workerModel = patch.workerModel ?: workerModel,
    workerReasoningEffort = patch.workerReasoningEffort ?: workerReasoningEffort,
    validationWorkerModel = patch.validationWorkerModel ?: validationWorkerModel,
    validationWorkerReasoningEffort = patch.validationWorkerReasoningEffort ?: validationWorkerReasoningEffort,
    skipScrutiny = patch.skipScrutiny ?: skipScrutiny,
    skipUserTesting = patch.skipUserTesting ?: skipUserTesting,
)

fun effortsFor(modelId: String?, models: List<ModelInfo>): List<String> =
    models.firstOrNull { it.id == modelId }?.supportedReasoningEfforts.orEmpty()

/** Picking [model] for [role] keeps its level when the model offers it, else takes the model's default, as the composer does. */
fun modelPick(role: MissionRole, current: MissionSettings, model: ModelInfo): MissionSettings {
    val effort = if (role == MissionRole.Worker) current.workerReasoningEffort else current.validationWorkerReasoningEffort
    val keep = model.supportedReasoningEfforts.isEmpty() || effort in model.supportedReasoningEfforts
    val next = if (keep) null else model.defaultReasoningEffort
    return when (role) {
        MissionRole.Worker -> MissionSettings(workerModel = NonBlankString.of(model.id), workerReasoningEffort = next)
        MissionRole.Validator -> MissionSettings(validationWorkerModel = NonBlankString.of(model.id), validationWorkerReasoningEffort = next)
    }
}

/** Every worker the mission knows of, in the order they were reported. */
fun workerRows(mission: MissionSnapshot): List<WorkerRow> {
    val ids = (mission.workerSessionIds + mission.workerStates.keys).distinct()
    var workers = 0
    var validators = 0
    return ids.map { id ->
        val feature = featureOf(mission, id)
        val name = if (isValidator(feature)) "Validator #${++validators}" else "Worker #${++workers}"
        WorkerRow(sessionId = id, name = name, status = workerStatus(mission, id), feature = feature?.id?.let(::featureLabel))
    }
}

/** One progress log entry as a line of text, from desktop's templates. */
fun logLine(entry: MissionProgressEntry, mission: MissionSnapshot, orchestratorId: String): String {
    val names = workerRows(mission).associate { it.sessionId to it.name }
    val featureById = mission.features.associateBy { it.id }

    fun role(workerSessionId: String?, feature: MissionFeature?): String = when {
        workerSessionId != null && workerSessionId == orchestratorId -> "Orchestrator"
        workerSessionId != null && workerSessionId in names -> names.getValue(workerSessionId)
        isValidator(feature) -> "Validator"
        else -> "Worker"
    }

    fun feature(featureId: String?, workerSessionId: String?): MissionFeature? =
        featureId?.let(featureById::get) ?: workerSessionId?.let { featureOf(mission, it) }

    fun target(featureId: String?, workerSessionId: String?): String? =
        (feature(featureId, workerSessionId)?.id ?: featureId)?.trim()?.takeIf { it.isNotEmpty() }?.let(::featureLabel)

    return when (entry) {
        is MissionProgressEntry.MissionAccepted -> "Mission accepted"
        is MissionProgressEntry.MissionPaused -> "Mission paused"
        is MissionProgressEntry.MissionResumed -> "Mission resumed"
        is MissionProgressEntry.MissionRunStarted -> entry.message?.value?.let { "Run started · $it" } ?: "Run started"
        is MissionProgressEntry.HandoffItemsDismissed -> "Handoff items dismissed"
        is MissionProgressEntry.MilestoneValidationTriggered -> "Validator started ${milestoneTitle(entry.milestone)}"
        is MissionProgressEntry.WorkerStarted -> {
            val who = role(entry.workerSessionId, feature(entry.featureId, entry.workerSessionId))
            val what = target(entry.featureId, entry.workerSessionId) ?: entry.workerSessionId
            val from = entry.substitutedFromModelId
            if (from == null) "$who started $what" else "$who started $what ($from blocked by org policy, using ${entry.modelId ?: "fallback model"})"
        }
        is MissionProgressEntry.WorkerSelectedFeature ->
            "${role(entry.workerSessionId, feature(entry.featureId, entry.workerSessionId))} selected ${target(entry.featureId, entry.workerSessionId) ?: entry.featureId}"
        is MissionProgressEntry.WorkerCompleted ->
            "${role(entry.workerSessionId, feature(entry.featureId, entry.workerSessionId))} completed ${target(entry.featureId, entry.workerSessionId) ?: entry.featureId}"
        is MissionProgressEntry.WorkerPaused -> {
            val who = role(entry.workerSessionId, feature(entry.featureId, entry.workerSessionId))
            "$who paused ${target(entry.featureId, entry.workerSessionId) ?: entry.workerSessionId}"
        }
        is MissionProgressEntry.WorkerFailed -> {
            val who = role(entry.workerSessionId, feature(null, entry.workerSessionId))
            val what = target(null, entry.workerSessionId)
            val reason = entry.reason?.value?.trim()
            buildString {
                append("$who failed")
                what?.let { append(" $it") }
                reason?.let { append(" · $it") }
            }
        }
        is MissionProgressEntry.Unknown -> featureLabel(entry.type.replace('_', ' '))
    }
}
