package dev.parthd.android.sessions

import dev.parthd.android.MachineId
import dev.parthd.android.SessionKey
import dev.parthd.android.missions.missionRole
import dev.parthd.protocol.AvailableSession
import dev.parthd.protocol.OpenedSession

/**
 * Desktop's sidebar statuses. The daemon's list gives the first three; Unread is the phone's own, from [UnreadSessions].
 * Offline is a session from the last list of a machine that is not connected now, so its live state is unknown.
 */
enum class SessionStatus { Working, WaitingForYou, Unread, Idle, Offline }

/** States observed live: idle, thinking, streaming_assistant_message, executing_tool, waiting_for_tool_confirmation. */
fun sessionStatus(workingState: String?, pendingPermissions: Int, pendingQuestions: Int): SessionStatus = when {
    pendingPermissions > 0 || pendingQuestions > 0 -> SessionStatus.WaitingForYou
    workingState != null && workingState.startsWith("waiting_for") -> SessionStatus.WaitingForYou
    workingState == null || workingState == "idle" -> SessionStatus.Idle
    else -> SessionStatus.Working
}

data class SessionSummary(
    val id: String,
    val machineId: String,
    /** "Untitled" when the daemon has no title. */
    val title: String,
    val status: SessionStatus,
    val cwd: String?,
    /** Unix epoch seconds. */
    val updatedAt: Long,
    /** Unix epoch seconds. The later of the stored and live times, which the Activity filter reads. */
    val activityAt: Long = updatedAt,
    /** `orchestrator` or `worker` for a mission session, from the list's tags. */
    val missionRole: String? = null,
)

/** Desktop's Activity filter buckets, in rolling 24-hour days. */
enum class AgeBucket { Day, ThreeDays, Week, Month, Older }

/** Both times in epoch milliseconds, so a time 1 ms past a boundary falls in the older bucket. A time in the future counts as the last day. */
fun ageBucket(nowMillis: Long, atMillis: Long): AgeBucket {
    val age = nowMillis - atMillis
    return when {
        age <= DAY_MILLIS -> AgeBucket.Day
        age <= 3 * DAY_MILLIS -> AgeBucket.ThreeDays
        age <= 7 * DAY_MILLIS -> AgeBucket.Week
        age <= 30 * DAY_MILLIS -> AgeBucket.Month
        else -> AgeBucket.Older
    }
}

private const val DAY_MILLIS = 86_400_000L

private const val UNTITLED_SESSION = "Untitled"

/**
 * One machine's sessions. [opened] is the live view, so it wins on status, time, and title, and
 * a session opened since [available] was fetched still shows. Subagent children and archived
 * sessions are hidden.
 */
fun mergeSessions(machineId: MachineId, available: List<AvailableSession>, opened: List<OpenedSession>): List<SessionSummary> {
    val live = opened.filter { it.callingSessionId == null }.associateBy { it.sessionId }
    val stored = available.filter { it.callingSessionId == null && it.archivedAt == null }
    val merged = stored.map { session ->
        val open = live[session.sessionId]
        SessionSummary(
            id = session.sessionId,
            machineId = machineId.value,
            title = (open?.title ?: session.title)?.value ?: UNTITLED_SESSION,
            status = if (open != null) {
                sessionStatus(open.workingState, open.pendingPermissionRequestCount, open.pendingAskUserRequestCount)
            } else {
                sessionStatus(session.workingState, session.pendingPermissionRequestCount, session.pendingAskUserRequestCount)
            },
            cwd = (open?.cwd ?: session.cwd)?.value,
            updatedAt = open?.updatedAt ?: session.updatedAt,
            activityAt = maxOf(open?.updatedAt ?: session.updatedAt, session.updatedAt),
            missionRole = missionRole(session) ?: open?.let { missionRole(it.tags) },
        )
    }
    val storedIds = available.map { it.sessionId }.toSet()
    val onlyOpened = live.values.filter { it.sessionId !in storedIds }.map { open ->
        SessionSummary(
            id = open.sessionId,
            machineId = machineId.value,
            title = open.title?.value ?: UNTITLED_SESSION,
            status = sessionStatus(open.workingState, open.pendingPermissionRequestCount, open.pendingAskUserRequestCount),
            cwd = open.cwd?.value,
            updatedAt = open.updatedAt,
            missionRole = missionRole(open.tags),
        )
    }
    return merged + onlyOpened
}

/** [machineId]'s subagent sessions, stored or live. */
fun subagentKeys(machineId: MachineId, available: List<AvailableSession>, opened: List<OpenedSession>): Set<SessionKey> =
    (available.filter { it.callingSessionId != null }.map { it.sessionId } + opened.filter { it.callingSessionId != null }.map { it.sessionId })
        .mapTo(mutableSetOf()) { SessionKey(machineId, it) }

data class ProjectGroup(
    val machineId: String,
    /** Set only when sessions from more than one machine are listed, so same-named folders can be told apart. */
    val machineName: String?,
    val cwd: String?,
    /** The last segment of [cwd]. Null for sessions with no folder. */
    val name: String?,
    /** Newest first. */
    val sessions: List<SessionSummary>,
) {
    val key: String get() = "$machineId|${cwd.orEmpty()}"
}

private fun folderName(cwd: String): String = cwd.trimEnd('/', '\\').substringAfterLast('/').substringAfterLast('\\').ifEmpty { cwd }

/**
 * Groups by machine and working directory, as desktop's sidebar groups by project. `repoRoot` is
 * not used: the daemon leaves it null for many sessions and sets it to a far parent for others.
 */
private data class ProjectKey(val machineId: MachineId, val cwd: String?)

fun groupProjects(sessions: List<SessionSummary>, machineNames: Map<MachineId, String>): List<ProjectGroup> {
    val showMachine = sessions.map { it.machineId }.distinct().size > 1
    return sessions
        .groupBy { ProjectKey(MachineId(it.machineId), it.cwd?.takeIf { cwd -> cwd.isNotBlank() }) }
        .map { (key, list) ->
            val (machineId, cwd) = key
            ProjectGroup(
                machineId = machineId.value,
                machineName = if (showMachine) machineNames[machineId] ?: machineId.value else null,
                cwd = cwd,
                name = cwd?.let(::folderName),
                sessions = list.sortedWith(compareByDescending<SessionSummary> { it.updatedAt }.thenBy { it.id }),
            )
        }
        .sortedWith(
            compareByDescending<ProjectGroup> { it.sessions.first().updatedAt }
                .thenBy { it.name?.lowercase() }
                .thenBy { it.machineId },
        )
}

/** Desktop's short ages: "now", "6m", "3h", "2d", "1w". */
fun relativeAge(nowSeconds: Long, updatedAt: Long): String {
    val seconds = (nowSeconds - updatedAt).coerceAtLeast(0)
    return when {
        seconds < 60 -> "now"
        seconds < 3_600 -> "${seconds / 60}m"
        seconds < 86_400 -> "${seconds / 3_600}h"
        seconds < 604_800 -> "${seconds / 86_400}d"
        else -> "${seconds / 604_800}w"
    }
}

/** [machineId]'s working directories, most recently used first, for the New session picker. */
fun recentCwds(sessions: List<SessionSummary>, machineId: String, limit: Int = 8): List<String> = sessions
    .filter { it.machineId == machineId && !it.cwd.isNullOrBlank() }
    .sortedByDescending { it.updatedAt }
    .mapNotNull { it.cwd }
    .distinct()
    .take(limit)
