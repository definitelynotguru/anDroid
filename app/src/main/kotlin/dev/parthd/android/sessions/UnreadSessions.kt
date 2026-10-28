package dev.parthd.android.sessions

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

interface UnreadStorage {
    fun load(): Set<SessionKey>

    fun save(unread: Set<SessionKey>)

    class Memory : UnreadStorage {
        override fun load(): Set<SessionKey> = emptySet()

        override fun save(unread: Set<SessionKey>) {}
    }
}

class UnreadStore(context: Context) : UnreadStorage {
    override fun load(): Set<SessionKey> = emptySet()

    override fun save(unread: Set<SessionKey>) {}
}

class UnreadSessions(
    scope: CoroutineScope,
    sessions: StateFlow<SessionsState>,
    foreground: StateFlow<Boolean>,
    storage: UnreadStorage = UnreadStorage.Memory(),
) {
    val state: StateFlow<SessionsState> = sessions

    fun view(key: SessionKey?) {}

    fun closedWhileWorking(key: SessionKey) {}

    suspend fun clearWhenSignedOut(signedIn: Flow<Boolean>) {}
}
