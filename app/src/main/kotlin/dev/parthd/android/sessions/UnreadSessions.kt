package dev.parthd.android.sessions

import android.content.Context
import androidx.core.content.edit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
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
    private val sessions: StateFlow<SessionsState>,
    foreground: StateFlow<Boolean>,
    private val storage: UnreadStorage = UnreadStorage.Memory(),
) {
    /**
     * One value, so the list shown and the marks it was read with always match. The screen lives in
     * it too, so each change reads the screen as it is then and a stale screen cannot undo a mark.
     */
    private data class Snapshot(
        val list: SessionsState,
        val open: SessionKey?,
        val front: Boolean,
        val marks: ReadMarks,
        val signedIn: Boolean = true,
        /** The repository has shown no machine since the last sign-out, so [list] is no longer the old account's. */
        val reset: Boolean = true,
    ) {
        val viewing: SessionKey? get() = open.takeIf { front }
        val shown: SessionsState get() = list.withUnread(marks.unread, viewing)

        fun read(): Snapshot = if (signedIn && reset) copy(marks = marks.next(list.summaries(), viewing)) else this
    }

    private val loaded = storage.load()

    // The first list is read now, so a session it shows working counts even when its turn ends before the collector starts.
    private val snapshot = MutableStateFlow(Snapshot(sessions.value, null, foreground.value, ReadMarks(unread = loaded)).read())

    val state: StateFlow<SessionsState> = snapshot.map { it.shown }.stateIn(scope, SharingStarted.Eagerly, snapshot.value.shown)

    init {
        scope.launch { sessions.collect { list -> snapshot.update { it.copy(list = list, reset = it.reset || list == SessionsState.NoMachine).read() } } }
        scope.launch { foreground.collect { front -> snapshot.update { it.copy(front = front).read() } } }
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
    fun view(key: SessionKey?) = snapshot.update { it.copy(open = key).read() }

    /**
     * A chat left while its turn ran, which the polled list may never show working. Leaving takes it
     * off screen in the same change, before the screen reports it. Any thread.
     */
    fun closedWhileWorking(key: SessionKey) = snapshot.update { current ->
        if (!current.signedIn) return@update current
        val listed = current.list.summaries().firstOrNull { it.key == key }
        current.copy(open = current.open.takeUnless { it == key }, marks = current.marks.leftWorking(key, listed?.updatedAt)).read()
    }

    /**
     * Clears the marks each time [signedIn] is false, so one account's marks never reach the next. A
     * launch that starts signed out clears too, since a process that died after Log out may not have saved the clear.
     * While signed out a late list may still be the old account's, so lists and closes mark nothing until [signedIn] is true again,
     * and signing in reads the list as the repository has it then, not one the tracker kept from before. The repository drops the
     * old account's list on its own collector, so until it has shown no machine since the sign-out, lists mark nothing either.
     */
    suspend fun clearWhenSignedOut(signedIn: Flow<Boolean>) {
        signedIn.collect { now ->
            snapshot.update {
                val list = sessions.value
                when {
                    !now -> it.copy(signedIn = false, marks = ReadMarks(), reset = list == SessionsState.NoMachine)
                    it.signedIn -> it
                    else -> it.copy(signedIn = true, list = list, reset = it.reset || list == SessionsState.NoMachine)
                }
            }
        }
    }
}
