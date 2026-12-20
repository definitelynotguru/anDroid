package dev.parthd.android

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.CoroutineContext

class HeldTest {

    @Test
    fun holdRunsItsReleaseActionAtMostOnce() {
        val count = AtomicInteger()
        val hold = Hold.once { count.incrementAndGet() }

        hold.close()
        hold.close()
        hold.use {}

        assertEquals(1, count.get())
    }

    @Test
    fun launchHeldReleasesOnNormalCompletion() = runBlocking {
        val released = AtomicInteger()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val job = scope.launchHeld(Hold.once { released.incrementAndGet() }) {}
            job.join()
            assertEquals(1, released.get())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun launchHeldReleasesImmediatelyWhenScopeIsAlreadyCancelled() {
        val released = AtomicInteger()
        val ran = AtomicBoolean(false)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default).apply { cancel() }

        scope.launchHeld(Hold.once { released.incrementAndGet() }) {
            ran.set(true)
        }

        assertFalse(ran.get())
        assertEquals(1, released.get())
    }

    @Test
    fun launchHeldReleasesWhenCancelledBeforeStarting() = runBlocking {
        val queued = ArrayDeque<Runnable>()
        val manual = object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) {
                queued.addLast(block)
            }
        }
        val scope = CoroutineScope(SupervisorJob() + manual)
        val released = AtomicInteger()
        val ran = AtomicBoolean(false)
        try {
            val job = scope.launchHeld(Hold.once { released.incrementAndGet() }) {
                ran.set(true)
            }
            job.cancel()
            while (queued.isNotEmpty()) queued.removeFirst().run()
            assertFalse(ran.get())
            assertEquals(1, released.get())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun launchHeldReleasesWhenCancelledMidFlight() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val released = CountDownLatch(1)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val job = scope.launchHeld(Hold.once { released.countDown() }) {
                started.complete(Unit)
                awaitCancellation()
            }
            started.await()
            job.cancel()
            job.join()
            assertEquals(0L, released.count)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun launchHeldReleasesWhenStartThrows() {
        val failing = object : CoroutineDispatcher() {
            override fun isDispatchNeeded(context: CoroutineContext): Boolean {
                throw IllegalStateException("dispatcher unavailable")
            }

            override fun dispatch(context: CoroutineContext, block: Runnable) = Unit
        }
        val scope = CoroutineScope(SupervisorJob() + failing)
        val released = AtomicInteger()
        try {
            val result = runCatching {
                scope.launchHeld(Hold.once { released.incrementAndGet() }) {}
            }
            assertTrue(result.exceptionOrNull() is IllegalStateException)
            assertEquals(1, released.get())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun createCloseGateClosesImmediatelyWhileWaitingWithoutRemoteClose() {
        val closes = AtomicInteger()
        val gate = CreateCloseGate(alreadyCreated = false) { closes.incrementAndGet() }

        assertFalse(gate.isCreated)
        assertFalse(gate.isClosed)
        assertTrue(gate.close())
        assertTrue(gate.isClosed)
        assertEquals(0, closes.get())

        assertFalse(gate.beginCreate())
        assertFalse(gate.close())
        assertEquals(0, closes.get())
    }

    @Test
    fun createCloseGateClosesOnceWhenClosedAfterCreate() {
        val closes = AtomicInteger()
        val gate = CreateCloseGate(alreadyCreated = false) { closes.incrementAndGet() }

        assertFalse(gate.isCreated)
        assertTrue(gate.beginCreate())
        assertFalse(gate.beginCreate())
        assertTrue(gate.onCreated())
        assertTrue(gate.isCreated)
        assertEquals(0, closes.get())

        assertTrue(gate.close())
        assertTrue(gate.isClosed)
        assertEquals(1, closes.get())

        assertFalse(gate.close())
        assertEquals(1, closes.get())
    }

    @Test
    fun createCloseGateDefersRemoteCloseUntilInFlightCreateCompletes() {
        val closes = AtomicInteger()
        val gate = CreateCloseGate(alreadyCreated = false) { closes.incrementAndGet() }

        assertTrue(gate.beginCreate())
        assertFalse(gate.close())
        assertEquals(0, closes.get())

        assertFalse(gate.onCreated())
        assertTrue(gate.isClosed)
        assertEquals(1, closes.get())

        assertFalse(gate.close())
        assertEquals(1, closes.get())
    }

    @Test
    fun createCloseGateSettlesToClosedWithoutRemoteCloseWhenCreateFails() {
        val closes = AtomicInteger()
        val gate = CreateCloseGate(alreadyCreated = false) { closes.incrementAndGet() }

        assertTrue(gate.beginCreate())
        gate.onCreateFailed()
        assertTrue(gate.isClosed)
        assertFalse(gate.isCreated)
        assertFalse(gate.close())
        assertEquals(0, closes.get())
    }

    @Test
    fun createCloseGateNeverClosesWhenInFlightCreateFailsAfterClose() {
        val closes = AtomicInteger()
        val gate = CreateCloseGate(alreadyCreated = false) { closes.incrementAndGet() }

        assertTrue(gate.beginCreate())
        assertFalse(gate.close())
        assertFalse(gate.close())
        gate.onCreateFailed()
        assertTrue(gate.isClosed)
        assertFalse(gate.onCreated())
        assertEquals(0, closes.get())
    }

    @Test
    fun createCloseGateAlreadyCreatedClosesOnce() {
        val closes = AtomicInteger()
        val gate = CreateCloseGate(alreadyCreated = true) { closes.incrementAndGet() }

        assertTrue(gate.isCreated)
        assertFalse(gate.beginCreate())
        assertTrue(gate.close())
        assertTrue(gate.isClosed)
        assertEquals(1, closes.get())
        assertFalse(gate.close())
        assertEquals(1, closes.get())
    }

    @Test
    fun createCloseGateConcurrentCloseAndOnCreatedClosesExactlyOnce() {
        val pool = Executors.newFixedThreadPool(2)
        try {
            repeat(200) {
                val closes = AtomicInteger()
                val gate = CreateCloseGate(alreadyCreated = false) { closes.incrementAndGet() }
                assertTrue(gate.beginCreate())
                val barrier = CyclicBarrier(2)
                val createdFuture = pool.submit<Boolean> {
                    barrier.await(5, TimeUnit.SECONDS)
                    gate.onCreated()
                }
                val closeFuture = pool.submit<Boolean> {
                    barrier.await(5, TimeUnit.SECONDS)
                    gate.close()
                }
                val createdReturn = createdFuture.get(5, TimeUnit.SECONDS)
                val closeReturn = closeFuture.get(5, TimeUnit.SECONDS)
                assertEquals(1, closes.get())
                assertEquals(createdReturn, closeReturn)
                assertFalse(gate.isCreated)
                assertTrue(gate.isClosed)
            }
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun createCloseGateConcurrentBeginCreateAndCloseAdmitsOnlyOneWinner() {
        val pool = Executors.newFixedThreadPool(2)
        try {
            repeat(200) {
                val closes = AtomicInteger()
                val gate = CreateCloseGate(alreadyCreated = false) { closes.incrementAndGet() }
                val barrier = CyclicBarrier(2)
                val beginFuture = pool.submit<Boolean> {
                    barrier.await(5, TimeUnit.SECONDS)
                    gate.beginCreate()
                }
                val closeFuture = pool.submit<Boolean> {
                    barrier.await(5, TimeUnit.SECONDS)
                    gate.close()
                }
                val began = beginFuture.get(5, TimeUnit.SECONDS)
                val closedImmediately = closeFuture.get(5, TimeUnit.SECONDS)
                assertEquals(!began, closedImmediately)
                assertEquals(0, closes.get())
                if (began) {
                    assertFalse(gate.onCreated())
                    assertEquals(1, closes.get())
                }
                assertTrue(gate.isClosed)
            }
        } finally {
            pool.shutdownNow()
        }
    }
}
