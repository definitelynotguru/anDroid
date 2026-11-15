package dev.parthd.android.chat

import dev.parthd.protocol.SessionEvent
import kotlinx.coroutines.channels.Channel

/**
 * A connection's events for one chat, in wire order, read by one attachment at a time. An event
 * handed to an attachment that is cancelled before it runs, as a drop or a retry can do, is lost to
 * the channel (prompt cancellation), so it waits here and the next attachment takes it first. One
 * reader can lose at most one event, and the next reader starts only once the cancelled one is done.
 */
internal class SessionEvents {
    @Volatile
    private var undelivered: SessionEvent? = null
    private val channel = Channel<SessionEvent>(Channel.UNLIMITED, onUndeliveredElement = { undelivered = it })

    fun add(event: SessionEvent) {
        channel.trySend(event)
    }

    suspend fun next(): SessionEvent = undelivered?.also { undelivered = null } ?: channel.receive()
}
