package dev.parthd.android.sessions

import dev.parthd.protocol.AvailableSession
import dev.parthd.protocol.OpenedSession
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/** Desktop's sidebar statuses, minus Unread, which needs local read tracking. */
enum class SessionStatus { Working, WaitingForYou, Idle }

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
)

private fun titleOf(title: String?): String = title?.takeIf { it.isNotBlank() } ?: "Untitled"

/**
 * One machine's sessions. [opened] is the live view, so it wins on status, time, and title, and
 * a session opened since [available] was fetched still shows. Subagent children and archived
 * sessions are hidden.
 */
fun mergeSessions(machineId: String, available: List<AvailableSession>, opened: List<OpenedSession>): List<SessionSummary> {
    val live = opened.filter { it.callingSessionId == null }.associateBy { it.sessionId }
    val stored = available.filter { it.callingSessionId == null && it.archivedAt == null }
    val merged = stored.map { session ->
        val open = live[session.sessionId]
        SessionSummary(
            id = session.sessionId,
            machineId = machineId,
            title = titleOf(open?.title ?: session.title),
            status = if (open != null) {
                sessionStatus(open.workingState, open.pendingPermissionRequestCount, open.pendingAskUserRequestCount)
            } else {
                sessionStatus(session.workingState, session.pendingPermissionRequestCount, session.pendingAskUserRequestCount)
            },
            cwd = open?.cwd ?: session.cwd,
            updatedAt = open?.updatedAt ?: session.updatedAt,
        )
    }
    val storedIds = available.map { it.sessionId }.toSet()
    val onlyOpened = live.values.filter { it.sessionId !in storedIds }.map { open ->
        SessionSummary(
            id = open.sessionId,
            machineId = machineId,
            title = titleOf(open.title),
            status = sessionStatus(open.workingState, open.pendingPermissionRequestCount, open.pendingAskUserRequestCount),
            cwd = open.cwd,
            updatedAt = open.updatedAt,
        )
    }
    return merged + onlyOpened
}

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
fun groupProjects(sessions: List<SessionSummary>, machineNames: Map<String, String>): List<ProjectGroup> {
    val showMachine = sessions.map { it.machineId }.distinct().size > 1
    return sessions
        .groupBy { it.machineId to it.cwd?.takeIf { cwd -> cwd.isNotBlank() } }
        .map { (key, list) ->
            val (machineId, cwd) = key
            ProjectGroup(
                machineId = machineId,
                machineName = if (showMachine) machineNames[machineId] ?: machineId else null,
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

/** One line of the read-only history. P5 replaces it with the full transcript. */
sealed interface HistoryItem {
    val key: String

    data class UserText(override val key: String, val text: String) : HistoryItem

    data class AssistantText(override val key: String, val text: String) : HistoryItem

    data class ToolUse(override val key: String, val name: String) : HistoryItem
}

private fun JsonObject.string(name: String): String? = (this[name] as? JsonPrimitive)?.contentOrNull

/**
 * [messages] as `daemon.get_session_messages` returns them, newest first. Returns oldest first.
 * Thinking, tool results (role `tool`), images, and user messages meant only for the model
 * (`visibility: "llm_only"`, such as system reminders) are left out.
 */
fun historyItems(messages: List<JsonObject>): List<HistoryItem> = messages.asReversed().withIndex().flatMap { (position, message) ->
    // List keys must be unique, so a message without an id falls back to its position.
    val id = message.string("id") ?: "#$position"
    val blocks = (message["content"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
    when (message.string("role")) {
        "user" -> {
            if (message.string("visibility") == "llm_only") return@flatMap emptyList()
            val text = blocks.filter { it.string("type") == "text" }.mapNotNull { it.string("text") }.filter { it.isNotBlank() }
            if (text.isEmpty()) emptyList() else listOf(HistoryItem.UserText(id, text.joinToString("\n\n").trim()))
        }
        "assistant" -> blocks.mapIndexedNotNull { index, block ->
            when (block.string("type")) {
                "text" -> block.string("text")?.trim()?.takeIf { it.isNotEmpty() }?.let { HistoryItem.AssistantText("$id/$index", it) }
                "tool_use" -> HistoryItem.ToolUse("$id/$index", block.string("name") ?: "Tool")
                else -> null
            }
        }
        else -> emptyList()
    }
}
