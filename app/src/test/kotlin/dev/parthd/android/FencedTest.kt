package dev.parthd.android

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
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

        assertFalse(first.isCurrent)
        assertTrue(second.isCurrent)
        assertFalse(first.commit { "answer-1" })
        assertEquals("loading-2", fenced.value)
        assertTrue(second.commit { "answer-2" })
        assertEquals("answer-2", fenced.value)
    }

    @Test
    fun ticketFromAnotherHolderIsRejectedAsParent() {
        val a = Fenced(mapOf("k" to "a"))
        val b = Fenced(mapOf("k" to "b"))
        val ticketA = a.begin()

        assertNull(b.beginKeyIf(ticketA, "k", { true }) { it + ("k" to "stolen") })
        assertFalse(b.invalidateKeys(ticketA, listOf("k")) { it + ("k" to "stolen") })
        assertEquals(mapOf("k" to "b"), b.value)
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

        assertFalse(a1.commit { it + ("m1" to "stale") })
        assertTrue(b1.commit { it + ("m2" to "ok-b") })
        assertTrue(a2.commit { it + ("m1" to "ok-a") })
        assertEquals(mapOf("m1" to "ok-a", "m2" to "ok-b"), fenced.value)

        val nextSearch = fenced.begin { emptyMap() }
        assertFalse(a2.commit { it + ("m1" to "late") })
        assertFalse(b1.commit { it + ("m2" to "late") })
        assertNull(fenced.beginKeyIf(search, "m1", { true }) { it })
        assertTrue(nextSearch.isCurrent)

        val keptA = fenced.beginKeyIf(nextSearch, "m1", { true }) { it }!!
        val keptB = fenced.beginKeyIf(nextSearch, "m2", { true }) { it }!!
        assertFalse(fenced.invalidateKeys(search, listOf("m1")) { it - "m1" })
        assertTrue(keptA.isCurrent)
        assertTrue(fenced.invalidateKeys(nextSearch, listOf("m1")) { it })
        assertFalse(keptA.commit { it + ("m1" to "dropped") })
        assertTrue(keptB.commit { it + ("m2" to "kept") })
        assertEquals(mapOf("m2" to "kept"), fenced.value)
        assertTrue(nextSearch.isCurrent)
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
    fun stateValueIsSynchronouslyCurrentInsideReEntrantTransition() = runBlocking {
        val fenced = Fenced("idle")
        var observedStateAfterInnerBegin: String? = null
        var observedTicketAfterInnerBegin: Fenced.Ticket<String>? = null
        var innerTicket: Fenced.Ticket<String>? = null
        val collector = launch(Dispatchers.Unconfined) {
            fenced.state.collect { v ->
                if (v == "first") {
                    innerTicket = fenced.begin { "second" }
                    observedStateAfterInnerBegin = fenced.state.value
                    observedTicketAfterInnerBegin = fenced.tickets.value
                }
            }
        }
        try {
            fenced.begin { "first" }
            assertEquals("second", observedStateAfterInnerBegin)
            assertEquals(innerTicket, observedTicketAfterInnerBegin)
            assertEquals("second", fenced.state.value)
        } finally {
            collector.cancel()
        }
    }

    @Test
    fun throwingOnCommittedStillAdvancesStateAndTickets() = runBlocking {
        val fenced = Fenced("idle", onCommitted = { throw IllegalStateException("observer failed") })
        val initialTicket = fenced.tickets.value
        val seenTickets = mutableListOf<Fenced.Ticket<String>>()
        val collector = launch(Dispatchers.Unconfined) {
            fenced.tickets.collect { seenTickets += it }
        }
        try {
            var threw = false
            try {
                fenced.begin { "next" }
            } catch (_: IllegalStateException) {
                threw = true
            }
            assertTrue(threw)
            assertEquals("next", fenced.state.value)
            assertNotEquals(initialTicket, fenced.tickets.value)
            assertEquals(fenced.tickets.value, seenTickets.last())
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
                    ticket.commit { "answer-1" }
                }
            }
            withTimeout(5_000) { firstStarted.await() }

            val secondTicket = query.run(onStart = { "q2" }) { ticket ->
                ticket.commit { "answer-2" }
            }
            releaseFirst.complete(Unit)

            withTimeout(5_000) { query.state.first { it == "answer-2" } }
            assertFalse(firstTicket.commit { "late-1" })
            assertTrue(secondTicket.isCurrent)
            assertEquals("answer-2", query.value)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun latestQueryCancelNeverCancelsNewerRun() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val firstStarted = CompletableDeferred<Unit>()
            val secondStarted = CompletableDeferred<Unit>()
            val releaseSecond = CompletableDeferred<Unit>()
            var startedNewerDuringCancel = false
            lateinit var query: LatestQuery<String>
            query = LatestQuery(scope, "idle") {
                if (query.value == "cancelling" && !startedNewerDuringCancel) {
                    startedNewerDuringCancel = true
                    query.run(onStart = { "q2" }) { ticket ->
                        secondStarted.complete(Unit)
                        releaseSecond.await()
                        ticket.commit { "answer-2" }
                    }
                }
            }

            query.run(onStart = { "q1" }) {
                firstStarted.complete(Unit)
                CompletableDeferred<Unit>().await()
            }
            withTimeout(5_000) { firstStarted.await() }

            query.cancel { "cancelling" }
            assertTrue(startedNewerDuringCancel)
            withTimeout(5_000) { secondStarted.await() }
            releaseSecond.complete(Unit)

            withTimeout(5_000) { query.state.first { it == "answer-2" } }
            assertEquals("answer-2", query.value)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun fencedJobRejectsStaleStartWithoutCancellingNewerJob() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val fenced = Fenced("idle")
            val slot = FencedJob()
            val t1 = fenced.begin { "first" }
            val t2 = fenced.begin { "second" }
            val secondStarted = CompletableDeferred<Unit>()
            val releaseSecond = CompletableDeferred<Unit>()

            val job2 = scope.launch(start = CoroutineStart.LAZY) {
                secondStarted.complete(Unit)
                releaseSecond.await()
                t2.commit { "done-2" }
            }
            assertTrue(slot.start(t2, job2))
            withTimeout(5_000) { secondStarted.await() }

            val job1 = scope.launch(start = CoroutineStart.LAZY) {
                t1.commit { "done-1" }
            }
            assertFalse(slot.start(t1, job1))
            assertTrue(job1.isCancelled)
            assertFalse(job2.isCancelled)

            releaseSecond.complete(Unit)
            withTimeout(5_000) { fenced.state.first { it == "done-2" } }
            assertEquals("done-2", fenced.value)
        } finally {
            scope.cancel()
        }
    }
}
