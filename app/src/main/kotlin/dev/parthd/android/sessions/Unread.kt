package dev.parthd.android.sessions

/** A session on its machine, since two machines can hold sessions with the same id. */
data class SessionKey(val machineId: String, val sessionId: String)

val SessionSummary.key: SessionKey get() = SessionKey(machineId, id)

/**
 * Desktop's read tracking, which compares no times: a session is unread when this client saw a turn
 * end while the session was not on screen in front. [unread] holds those. [active] holds sessions
 * seen working or waiting whose turn has not been seen to end. [left] holds chats closed while their
 * turn ran, with the session's `updatedAt` at that moment, so a list from before the send is not
 * taken for the turn's end.
 */
data class ReadMarks(
    val unread: Set<SessionKey> = emptySet(),
    val active: Set<SessionKey> = emptySet(),
    val left: Map<SessionKey, Long> = emptyMap(),
)

/**
 * The marks after a session list. A session seen working or waiting that is now idle ended a turn,
 * which leaves it unread unless it is [viewing], the session on screen with the app in front, and
 * viewing a session reads it. A session missing from [sessions] or offline keeps its marks, since its
 * machine may only be reconnecting.
 */
fun ReadMarks.next(sessions: List<SessionSummary>, viewing: SessionKey?): ReadMarks {
    val unread = unread.toMutableSet()
    val active = active.toMutableSet()
    val left = left.toMutableMap()
    for (session in sessions) {
        val key = session.key
        if (session.status == SessionStatus.Offline) continue
        if (session.status != SessionStatus.Idle) {
            active += key
            left -= key
            continue
        }
        val since = left[key]
        val ended = active.remove(key) || since != null && session.updatedAt > since
        if (ended) left -= key
        if (ended && key != viewing) unread += key
    }
    viewing?.let {
        unread -= it
        left -= it
    }
    return ReadMarks(unread, active, left)
}

/** A chat closed while its turn ran. [updatedAt] is what the list last said, null when the session is not listed yet. */
fun ReadMarks.leftWorking(key: SessionKey, updatedAt: Long?): ReadMarks =
    if (key in active) this else copy(left = left + (key to (updatedAt ?: Long.MIN_VALUE)))

/** Desktop's order: a session working or waiting shows that, and only an idle one shows Unread. */
fun shownStatus(status: SessionStatus, unread: Boolean, open: Boolean): SessionStatus =
    if (status == SessionStatus.Idle && unread && !open) SessionStatus.Unread else status

fun SessionsState.withUnread(unread: Set<SessionKey>, viewing: SessionKey?): SessionsState {
    if (this !is SessionsState.Loaded || unread.isEmpty()) return this
    return copy(
        groups = groups.map { group ->
            group.copy(sessions = group.sessions.map { it.copy(status = shownStatus(it.status, it.key in unread, it.key == viewing)) })
        },
    )
}

internal fun SessionsState.summaries(): List<SessionSummary> = (this as? SessionsState.Loaded)?.groups?.flatMap { it.sessions }.orEmpty()
