package dev.parthd.android.sessions

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/** Where the unread sessions are kept between launches. */
interface UnreadStorage {
    fun load(): Set<SessionKey>

    fun save(unread: Set<SessionKey>): Boolean

    class Memory(private var saved: Set<SessionKey> = emptySet()) : UnreadStorage {
        override fun load(): Set<SessionKey> = saved

        override fun save(unread: Set<SessionKey>): Boolean {
            saved = unread
            return true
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

    override fun save(unread: Set<SessionKey>): Boolean {
        val editor = prefs.edit()
        editor.putStringSet(SESSIONS, unread.map { it.machineId + SEPARATOR + it.sessionId }.toSet())
        return if (unread.isEmpty()) {
            editor.commit()
        } else {
            editor.apply()
            true
        }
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
        val closed: Boolean = false,
    ) {
        val viewing: SessionKey? get() = open.takeIf { front }
        val shown: SessionsState get() = if (closed) SessionsState.NoMachine else list.withUnread(marks.unread, viewing)

        fun read(): Snapshot = if (closed) this else copy(marks = marks.next(list.summaries(), viewing))
    }

    private val stateLock = Any()
    private val saveLock = Any()
    private var saveClosed = false
    private val loaded = storage.load()

    // The first list is read now, so a session it shows working counts even when its turn ends before the collector starts.
    private val snapshot = MutableStateFlow(Snapshot(sessions.value, null, foreground.value, ReadMarks(unread = loaded)).read())
    private val _state = MutableStateFlow(snapshot.value.shown)

    val state: StateFlow<SessionsState> = _state.asStateFlow()

    init {
        scope.launch { sessions.collect { list -> mutate { it.copy(list = list).read() } } }
        scope.launch { foreground.collect { front -> mutate { it.copy(front = front).read() } } }
        scope.launch {
            var saved = loaded
            snapshot.map { it.marks.unread }.collect { unread ->
                if (unread == saved) return@collect
                val wrote = synchronized(saveLock) {
                    if (saveClosed) {
                        false
                    } else {
                        storage.save(unread)
                        true
                    }
                }
                if (wrote) saved = unread
            }
        }
    }

    /** The session on screen, or null when none is. Any thread. */
    fun view(key: SessionKey?) = mutate { it.copy(open = key).read() }

    /**
     * A chat left while its turn ran, which the polled list may never show working. Leaving takes it
     * off screen in the same change, before the screen reports it. Any thread.
     */
    fun closedWhileWorking(key: SessionKey) = mutate { current ->
        if (current.closed) return@mutate current
        val listed = current.list.summaries().firstOrNull { it.key == key }
        current.copy(open = current.open.takeUnless { it == key }, marks = current.marks.leftWorking(key, listed?.updatedAt)).read()
    }

    fun close(purge: Boolean = true): Boolean {
        synchronized(saveLock) {
            if (purge && !storage.save(emptySet())) return false
            saveClosed = true
        }
        synchronized(stateLock) {
            val next = snapshot.value.copy(closed = true, marks = ReadMarks())
            snapshot.value = next
            _state.value = next.shown
        }
        return true
    }

    private inline fun mutate(transform: (Snapshot) -> Snapshot) {
        synchronized(stateLock) {
            val current = snapshot.value
            if (current.closed) return
            val next = transform(current)
            snapshot.value = next
            _state.value = next.shown
        }
    }
}
