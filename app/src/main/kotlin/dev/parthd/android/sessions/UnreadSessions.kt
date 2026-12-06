package dev.parthd.android.sessions

import android.annotation.SuppressLint
import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/** Where the unread sessions are kept between launches. */
interface UnreadStorage {
    fun load(accountId: String? = null): Set<SessionKey>

    fun save(unread: Set<SessionKey>, accountId: String? = null): Boolean

    /** Durably removes records foreign to [accountId]; adopts untagged legacy records only when [adoptLegacy] is true. */
    fun prepare(accountId: String, adoptLegacy: Boolean): Boolean

    class Memory(private var saved: Set<SessionKey> = emptySet(), private var owner: String? = null) : UnreadStorage {
        override fun load(accountId: String?): Set<SessionKey> =
            if (accountId != null && owner != accountId) emptySet() else saved

        override fun save(unread: Set<SessionKey>, accountId: String?): Boolean {
            saved = unread
            owner = if (unread.isEmpty()) null else accountId
            return true
        }

        override fun prepare(accountId: String, adoptLegacy: Boolean): Boolean {
            if (owner == accountId) return true
            if (owner == null && adoptLegacy && saved.isNotEmpty()) {
                owner = accountId
                return true
            }
            saved = emptySet()
            owner = null
            return true
        }
    }
}

/** Plain preferences: which sessions have a turn the user has not looked at is not secret. */
class UnreadStore(private val prefs: SharedPreferences) : UnreadStorage {
    constructor(context: Context) : this(context.getSharedPreferences("unread", Context.MODE_PRIVATE))

    override fun load(accountId: String?): Set<SessionKey> {
        if (accountId != null && prefs.getString(ACCOUNT, null) != accountId) return emptySet()
        return prefs.getStringSet(SESSIONS, null).orEmpty().mapNotNull { entry ->
            val parts = entry.split(SEPARATOR, limit = 2)
            if (parts.size == 2) SessionKey(parts[0], parts[1]) else null
        }.toSet()
    }

    // KTX SharedPreferences.edit(commit = true) returns Unit and discards commit()'s boolean result.
    @SuppressLint("UseKtx")
    override fun prepare(accountId: String, adoptLegacy: Boolean): Boolean = synchronized(this) {
        val owner = prefs.getString(ACCOUNT, null)
        val sessions = prefs.getStringSet(SESSIONS, null)?.toSet()
        val keep = !sessions.isNullOrEmpty() && (owner == accountId || (owner == null && adoptLegacy))
        val editor = prefs.edit()
        if (keep) {
            editor.putStringSet(SESSIONS, sessions)
            editor.putString(ACCOUNT, accountId)
        } else {
            editor.remove(SESSIONS)
            editor.remove(ACCOUNT)
        }
        // Force SharedPreferencesImpl.commitToMemory() to mark changesMade=true when retrying after a failed commit().
        editor.putLong(WRITE_SEQ, prefs.getLong(WRITE_SEQ, 0L) + 1L)
        editor.commit()
    }

    // KTX SharedPreferences.edit(commit = true) returns Unit and discards commit()'s boolean result.
    @SuppressLint("UseKtx")
    override fun save(unread: Set<SessionKey>, accountId: String?): Boolean = synchronized(this) {
        val editor = prefs.edit()
        if (unread.isEmpty()) {
            editor.remove(SESSIONS)
            editor.remove(ACCOUNT)
            editor.putLong(WRITE_SEQ, prefs.getLong(WRITE_SEQ, 0L) + 1L)
            return editor.commit()
        }
        editor.putStringSet(SESSIONS, unread.map { it.machineId + SEPARATOR + it.sessionId }.toSet())
        if (accountId != null) editor.putString(ACCOUNT, accountId) else editor.remove(ACCOUNT)
        editor.apply()
        true
    }

    internal companion object {
        const val SESSIONS = "sessions"
        const val ACCOUNT = "unread_account"
        private const val WRITE_SEQ = "write_seq"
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
    private val accountId: String? = null,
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
    private val loaded = storage.load(accountId)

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
                        storage.save(unread, accountId)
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

    fun close(purge: Boolean = true) {
        synchronized(stateLock) {
            val next = snapshot.value.copy(closed = true, marks = ReadMarks())
            snapshot.value = next
            _state.value = next.shown
        }
        synchronized(saveLock) {
            saveClosed = true
            if (purge) storage.save(emptySet())
        }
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
