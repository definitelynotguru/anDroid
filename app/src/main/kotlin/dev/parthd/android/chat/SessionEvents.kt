package dev.parthd.android.chat

import dev.parthd.protocol.SessionEvent
import kotlinx.coroutines.channels.Channel

/** A connection's events for one chat, in wire order, read by one attachment at a time. */
internal class SessionEvents {
    private val channel = Channel<SessionEvent>(Channel.UNLIMITED)

    fun add(event: SessionEvent) {
        channel.trySend(event)
    }

    suspend fun next(): SessionEvent = channel.receive()
}
