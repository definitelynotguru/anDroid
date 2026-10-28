package dev.parthd.android.sessions

data class SessionKey(val machineId: String, val sessionId: String)

val SessionSummary.key: SessionKey get() = SessionKey(machineId, id)

data class ReadMarks(val unread: Set<SessionKey> = emptySet(), val active: Set<SessionKey> = emptySet(), val left: Map<SessionKey, Long> = emptyMap())

fun ReadMarks.next(sessions: List<SessionSummary>, viewing: SessionKey?): ReadMarks = this

fun ReadMarks.leftWorking(key: SessionKey, updatedAt: Long?): ReadMarks = this

fun shownStatus(status: SessionStatus, unread: Boolean, open: Boolean): SessionStatus = status

fun SessionsState.withUnread(unread: Set<SessionKey>, viewing: SessionKey?): SessionsState = this
