package dev.parthd.android.sessions

import android.content.Context
import androidx.core.content.edit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** Where the unread sessions are kept between launches. */
interface UnreadStorage {
    fun load(): Set<SessionKey>

    fun save(unread: Set<SessionKey>)

    class Memory(private var saved: Set<SessionKey> = emptySet()) : UnreadStorage {
        override fun load(): Set<SessionKey> = saved

        override fun save(unread: Set<SessionKey>) {
            saved = unread
        }
    }
}

/** Plain preferences: which sessions have a turn the user has not looked at is not secret. */
class UnreadStore(context: Context) : UnreadStorage {
    private val prefs = context.getSharedPreferences("unread", Context.MODE_PRIVATE)

    override fun load(): Set<SessionKey> = prefs.getStringSet(SESSIONS, null).orEmpty().mapNotNull { entry ->
        val parts = entry.split(SEPARATOR, limit = 2)
        if (parts.size == 2) SessionKey(parts[0], parts[1]) else null
    }.toSet()

    override fun save(unread: Set<SessionKey>) = prefs.edit {
        putStringSet(SESSIONS, unread.map { it.machineId + SEPARATOR + it.sessionId }.toSet())
    }

    private companion object {
        const val SESSIONS = "sessions"
        const val SEPARATOR = '\n'
    }
}

/**
 * Home's and All Sessions' list with desktop's Unread folded in. [sessions] is the daemon's list
 * and [foreground] whether the app is in front; the screen reports the session it shows through [view].
 */
class UnreadSessions(
    scope: CoroutineScope,
    sessions: StateFlow<SessionsState>,
    foreground: StateFlow<Boolean>,
    private val storage: UnreadStorage = UnreadStorage.Memory(),
) {
    /** One value, so the list shown and the marks it was read with always match. */
    private data class Snapshot(val list: SessionsState, val viewing: SessionKey?, val marks: ReadMarks) {
        val shown: SessionsState get() = list.withUnread(marks.unread, viewing)
    }

    private val open = MutableStateFlow<SessionKey?>(null)
    private val loaded = storage.load()

    // The first list is read now, so a session it shows working counts even when its turn ends before the collector starts.
    private val snapshot = MutableStateFlow(Snapshot(sessions.value, null, ReadMarks(unread = loaded).next(sessions.value.summaries(), viewing = null)))

    val state: StateFlow<SessionsState> = snapshot.map { it.shown }.stateIn(scope, SharingStarted.Eagerly, snapshot.value.shown)

    init {
        scope.launch {
            combine(sessions, open, foreground) { list, key, front -> list to key.takeIf { front } }.collect { (list, viewing) ->
                snapshot.update { it.copy(list = list, viewing = viewing, marks = it.marks.next(list.summaries(), viewing)) }
            }
        }
        scope.launch {
            var saved = loaded
            snapshot.map { it.marks.unread }.collect { unread ->
                if (unread == saved) return@collect
                storage.save(unread)
                saved = unread
            }
        }
    }

    /** The session on screen, or null when none is. Any thread. */
    fun view(key: SessionKey?) {
        open.value = key
    }

    /** A chat left while its turn ran, which the polled list may never show working. Any thread. */
    fun closedWhileWorking(key: SessionKey) = snapshot.update { current ->
        val listed = current.list.summaries().firstOrNull { it.key == key }
        current.copy(marks = current.marks.leftWorking(key, listed?.updatedAt))
    }

    /**
     * Clears the marks each time [signedIn] is false, so one account's marks never reach the next. A
     * launch that starts signed out clears too, since a process that died after Log out may not have saved the clear.
     */
    suspend fun clearWhenSignedOut(signedIn: Flow<Boolean>) {
        signedIn.collect { now ->
            if (!now) snapshot.update { it.copy(marks = ReadMarks()) }
        }
    }
}
