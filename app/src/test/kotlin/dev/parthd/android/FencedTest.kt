package dev.parthd.android

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FencedTest {
    @Test
    fun staleTicketIsRejectedAfterNewBegin() {
        val fenced = Fenced("idle")
        val first = fenced.begin { "loading-1" }
        val second = fenced.begin { "loading-2" }

        assertFalse(fenced.isCurrent(first))
        assertTrue(fenced.isCurrent(second))
        assertFalse(fenced.commit(first) { "answer-1" })
        assertEquals("loading-2", fenced.value)
        assertTrue(fenced.commit(second) { "answer-2" })
        assertEquals("answer-2", fenced.value)
    }

    @Test
    fun ticketFromAnotherHolderIsRejected() {
        val a = Fenced("a")
        val b = Fenced("b")
        val ticketA = a.begin()

        assertFalse(b.isCurrent(ticketA))
        assertFalse(b.commit(ticketA) { "stolen" })
        assertEquals("b", b.value)
    }

    @Test
    fun ticketsFlowNeverConflatesIdenticalValueTransitions() {
        val fenced = Fenced("A")
        val t1 = fenced.begin { "A" }
        val t2 = fenced.begin { "A" }

        assertNotEquals(t1, t2)
        assertEquals(t2, fenced.tickets.value)
    }

    @Test
    fun keyedTicketsFenceEachKeyIndependentlyAndClearOnRootBegin() {
        val fenced = Fenced(mapOf<String, String>())
        val search = fenced.begin()
        val a1 = fenced.beginKeyIf(search, "m1", { true }) { it }!!
        val b1 = fenced.beginKeyIf(search, "m2", { true }) { it }!!
        val a2 = fenced.beginKeyIf(search, "m1", { true }) { it }!!

        assertFalse(fenced.commit(a1) { it + ("m1" to "stale") })
        assertTrue(fenced.commit(b1) { it + ("m2" to "ok-b") })
        assertTrue(fenced.commit(a2) { it + ("m1" to "ok-a") })
        assertEquals(mapOf("m1" to "ok-a", "m2" to "ok-b"), fenced.value)

        val nextSearch = fenced.begin { emptyMap() }
        assertFalse(fenced.commit(a2) { it + ("m1" to "late") })
        assertFalse(fenced.commit(b1) { it + ("m2" to "late") })
        assertNull(fenced.beginKeyIf(search, "m1", { true }) { it })
        assertTrue(fenced.isCurrent(nextSearch))
    }

    @Test
    fun unconfinedCollectorCallingInvalidateDoesNotDeadlockAndSeesFinalState() = runBlocking {
        val fenced = Fenced("idle")
        val seen = mutableListOf<String>()
        val collector = launch(Dispatchers.Unconfined) {
            fenced.live { it }.collect { v ->
                seen += v
                if (v == "loading") fenced.invalidate { "cleared" }
            }
        }
        try {
            fenced.begin { "loading" }
            assertEquals("cleared", fenced.value)
            assertEquals("cleared", fenced.state.value)
            assertEquals("cleared", seen.last())
        } finally {
            collector.cancel()
        }
    }

    @Test
    fun latestQueryDropsLateAnswerFromCancelledWork() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val query = LatestQuery(scope, "idle")
            val firstStarted = CompletableDeferred<Unit>()
            val releaseFirst = CompletableDeferred<Unit>()

            val firstTicket = query.run(onStart = { "q1" }) { ticket ->
                firstStarted.complete(Unit)
                try {
                    releaseFirst.await()
                } finally {
                    query.commit(ticket) { "answer-1" }
                }
            }
            withTimeout(5_000) { firstStarted.await() }

            val secondTicket = query.run(onStart = { "q2" }) { ticket ->
                query.commit(ticket) { "answer-2" }
            }
            releaseFirst.complete(Unit)

            withTimeout(5_000) { query.state.first { it == "answer-2" } }
            assertFalse(query.commit(firstTicket) { "late-1" })
            assertTrue(query.isCurrent(secondTicket))
            assertEquals("answer-2", query.value)
        } finally {
            scope.cancel()
        }
    }
}
