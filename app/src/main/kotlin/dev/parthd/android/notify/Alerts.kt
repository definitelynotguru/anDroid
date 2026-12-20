package dev.parthd.android.notify

import dev.parthd.android.MachineId
import dev.parthd.android.RequestKey
import dev.parthd.android.SessionKey
import dev.parthd.android.chat.PendingRequest
import dev.parthd.android.chat.pendingTools
import dev.parthd.android.chat.toolCommand
import dev.parthd.android.chat.toolTitle
import dev.parthd.android.sessions.SessionStatus
import dev.parthd.android.sessions.SessionSummary
import dev.parthd.android.sessions.key
import dev.parthd.protocol.PermissionRequest
import dev.parthd.protocol.ToolConfirmation

/** A "Droid needs input" notification. [approve] and [deny] are option values, null when that button is not offered. */
data class InputAlert(
    val machineId: String,
    val sessionId: String,
    val requestId: String,
    val sessionTitle: String,
    val text: String,
    val approve: String?,
    val deny: String?,
) {
    val key: RequestKey get() = RequestKey(MachineId(machineId), requestId)

    /** One notification per request, so a second request in the same session gets its own buttons. */
    val tag: String get() = requestTag(key)
}

internal fun requestTag(key: RequestKey): String = "${key.machineId.value.length}:${key.machineId.value}/${key.requestId}"

internal fun sessionTag(key: SessionKey): String = "${key.machineId.value.length}:${key.machineId.value}/${key.sessionId}"

private const val PROCEED_ONCE = "proceed_once"
private const val CANCEL = "cancel"

/**
 * Requests whose answer needs what only the app shows: a plan, a mission proposal, or a Droid
 * Shield finding. Approve from the lock screen would accept them unread, so only Deny is offered.
 */
private val READ_FIRST = setOf(
    "exit_spec_mode",
    "propose_mission",
    "start_mission_run",
    "recommend_mission",
    ToolConfirmation.DROID_SHIELD,
)

/** `proceed_once`, when the request offers it and nothing in it must be read first. Never a broader option. */
fun approveOption(request: PermissionRequest): String? {
    if (request.options.none { it.value.value == PROCEED_ONCE }) return null
    val tools = pendingTools(request)
    if (tools.isEmpty() || tools.any { it.confirmationType in READ_FIRST }) return null
    return PROCEED_ONCE
}

fun denyOption(request: PermissionRequest): String? = CANCEL.takeIf { value -> request.options.any { it.value.value == value } }

fun inputAlert(request: PendingRequest, sessionTitle: String): InputAlert = when (request) {
    is PendingRequest.Permission -> {
        val tools = pendingTools(request.request)
        val first = tools.firstOrNull()
        val text = buildString {
            if (first != null) {
                append(toolTitle(first))
                toolCommand(first)?.let { append(": ").append(it) }
            }
            if (tools.size > 1) append(" (+${tools.size - 1} more)")
        }
        InputAlert(
            request.machineId,
            request.sessionId,
            request.requestId,
            sessionTitle,
            text,
            approveOption(request.request),
            denyOption(request.request),
        )
    }
    is PendingRequest.Question -> InputAlert(
        request.machineId,
        request.sessionId,
        request.requestId,
        sessionTitle,
        request.request.questions.firstOrNull()?.question.orEmpty(),
        approve = null,
        deny = null,
    )
}

/**
 * Notices turns that end. A session seen working and then idle again finished a turn; the turn
 * counts from when this phone first saw it working, so it is a lower bound. Short turns are left
 * out: a notification for every quick reply is noise.
 */
class TurnWatch(private val minTurnMillis: Long = MIN_TURN_MILLIS) {
    private val since = mutableMapOf<SessionKey, Long>()

    /** The sessions that finished a long enough turn since the last call. */
    fun update(sessions: List<SessionSummary>, now: Long): List<SessionSummary> {
        val finished = mutableListOf<SessionSummary>()
        val seen = mutableSetOf<SessionKey>()
        for (session in sessions) {
            if (session.status == SessionStatus.Offline) continue
            val key = session.key
            seen += key
            when (session.status) {
                SessionStatus.Working, SessionStatus.WaitingForYou -> since.getOrPut(key) { now }
                SessionStatus.Unread, SessionStatus.Idle -> since.remove(key)?.let { started -> if (now - started >= minTurnMillis) finished += session }
                SessionStatus.Offline -> {}
            }
        }
        // A session gone from the list or offline has no known end.
        since.keys.retainAll(seen)
        return finished
    }

    companion object {
        const val MIN_TURN_MILLIS = 60_000L
    }
}

fun needsConnection(sessions: List<SessionSummary>, pending: List<PendingRequest>): Boolean =
    pending.isNotEmpty() || sessions.any { it.status == SessionStatus.Working || it.status == SessionStatus.WaitingForYou }
