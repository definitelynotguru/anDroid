package dev.parthd.android.chat

import dev.parthd.protocol.SessionEvent
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Test

class SessionEventsTest {
    /**
     * As when a drop or a retry cancels an attachment the drain has just been handed to. runBlocking runs
     * on one thread, so the reader is cancelled after the add hands it the event and before it runs again.
     */
    @Test
    fun anEventHandedToAReaderCancelledBeforeItRanGoesToTheNextReaderFirst() = runBlocking {
        val events = SessionEvents()
        val handled = mutableListOf<SessionEvent>()
        val cancelled = launch(start = CoroutineStart.UNDISPATCHED) { handled += events.next() }

        events.add(SessionEvent.ResponseMark("s1", "handed"))
        cancelled.cancel()
        cancelled.join()
        events.add(SessionEvent.ResponseMark("s1", "after"))

        assertEquals(emptyList<SessionEvent>(), handled)
        assertEquals(SessionEvent.ResponseMark("s1", "handed"), withTimeout(1_000) { events.next() })
        assertEquals(SessionEvent.ResponseMark("s1", "after"), withTimeout(1_000) { events.next() })
    }
}
