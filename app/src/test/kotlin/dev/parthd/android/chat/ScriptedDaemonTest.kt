package dev.parthd.android.chat

import dev.parthd.protocol.DaemonMethods
import dev.parthd.protocol.SearchFilesParams
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import java.util.concurrent.CountDownLatch

class ScriptedDaemonTest {
    private val daemons = DaemonHarness(ApprovalsBroker())

    @After
    fun tearDown() = daemons.close()

    @Test
    fun aDeferredReplyWaitsForItsLatchHoweverLongItTakes() = runBlocking {
        val held = CountDownLatch(1)
        val daemon = ScriptedDaemon("[]", answers = mapOf("daemon.search_files" to """{"files":["a.kt"]}"""))
        daemon.deferUntil = { method, _ -> held.takeIf { method == "daemon.search_files" } }
        val connection = daemons.connect(daemon)
        val reply = async(Dispatchers.IO) { connection.call(DaemonMethods.SearchFiles, SearchFilesParams(SESSION, "a")) }
        delay(6_000)
        assertFalse(reply.isCompleted)
        held.countDown()
        assertEquals(listOf("a.kt"), withTimeout(5_000) { reply.await() }.files)
    }

    @Test
    fun closingTheHarnessReleasesAReplyStillHeld() = runBlocking {
        val held = CountDownLatch(1)
        val daemon = ScriptedDaemon("[]")
        daemon.deferUntil = { method, _ -> held.takeIf { method == "daemon.search_files" } }
        val harness = DaemonHarness(ApprovalsBroker())
        val connection = harness.connect(daemon)
        val reply = async(Dispatchers.IO) { runCatching { connection.call(DaemonMethods.SearchFiles, SearchFilesParams(SESSION, "a")) } }
        withTimeout(5_000) { while (daemon.calls.none { it.first == "daemon.search_files" }) delay(10) }
        harness.close()
        assertEquals(0L, held.count)
        reply.cancel()
    }
}
