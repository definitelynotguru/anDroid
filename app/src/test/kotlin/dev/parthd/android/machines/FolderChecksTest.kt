package dev.parthd.android.machines

import dev.parthd.android.chat.ApprovalsBroker
import dev.parthd.android.chat.DaemonHarness
import dev.parthd.android.chat.ScriptedDaemon
import dev.parthd.android.chat.await
import dev.parthd.protocol.DaemonConnection
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test

class FolderChecksTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val daemons = DaemonHarness(ApprovalsBroker())
    private val connections = MutableStateFlow<Map<String, DaemonConnection>>(emptyMap())
    private val checks = FolderChecks(scope, connections)

    @After
    fun tearDown() {
        scope.cancel()
        daemons.close()
    }

    private fun ScriptedDaemon.checked() = calls.filter { it.first == VALIDATE }.map { it.second.getValue("workingDirectory").jsonPrimitive.content }

    @Test
    fun aPresentPathIsAskedOnceAndAMissingOneEachTimeUntilItComesBack() = runBlocking {
        var gone = true
        val daemon = ScriptedDaemon(
            "[]",
            answerFor = { method, params ->
                if (method != VALIDATE) null
                else if (gone && params.getValue("workingDirectory").jsonPrimitive.content == "/gone") """{"isValid":false,"error":"Directory not found"}"""
                else """{"isValid":true}"""
            },
        )
        connections.value = mapOf("box" to daemons.connect(daemon))

        checks.check("box", listOf("/gone", "/here"))
        assertEquals(mapOf(("box" to "/gone") to false, ("box" to "/here") to true), checks.known.await { it.size == 2 })

        gone = false
        checks.check("box", listOf("/here", "/gone", "/new"))
        checks.known.await { it.size == 3 && it["box" to "/gone"] == true }
        assertEquals(listOf("/gone", "/here", "/gone", "/new"), daemon.checked())
        assertEquals(true, checks.known.value["box" to "/new"])

        checks.check("box", listOf("/here", "/gone", "/new"))
        delay(300)
        assertEquals(listOf("/gone", "/here", "/gone", "/new"), daemon.checked())
    }

    @Test
    fun aFolderTheMachineCannotReadIsNotMissing() = runBlocking {
        val daemon = ScriptedDaemon("[]", answers = mapOf(VALIDATE to """{"isValid":false,"error":"Permission denied"}"""))
        connections.value = mapOf("box" to daemons.connect(daemon))

        checks.check("box", listOf("/locked"))
        assertEquals(mapOf(("box" to "/locked") to true), checks.known.await { it.isNotEmpty() })
    }

    @Test
    fun aCheckThatFailsMidwayKeepsTheAnswersBeforeItAndAsksTheRestAgain() = runBlocking {
        // Anything but "/here" gets the scripted `{}`, which does not decode, so its check fails.
        val daemon = ScriptedDaemon(
            "[]",
            answerFor = { method, params ->
                if (method == VALIDATE && params.getValue("workingDirectory").jsonPrimitive.content == "/here") """{"isValid":true}""" else null
            },
        )
        connections.value = mapOf("box" to daemons.connect(daemon))

        checks.check("box", listOf("/here", "/gone"))
        assertEquals(mapOf(("box" to "/here") to true), checks.known.await { it.isNotEmpty() })
        withTimeout(5_000) { while (daemon.checked().size < 2) delay(10) }
        delay(300)

        checks.check("box", listOf("/here", "/gone"))
        withTimeout(5_000) { while (daemon.checked().size < 3) delay(10) }
        delay(300)
        assertEquals(listOf("/here", "/gone", "/gone"), daemon.checked())
    }

    @Test
    fun aFailingCheckLeavesTheFoldersUnknownAndIsAskedAgainNextTime() = runBlocking {
        val daemon = ScriptedDaemon("[]", errors = mapOf(VALIDATE to """{"code":-32601,"message":"Method not found"}"""))
        connections.value = mapOf("box" to daemons.connect(daemon))

        checks.check("box", listOf("/a", "/b"))
        withTimeout(5_000) { while (daemon.checked().isEmpty()) delay(10) }
        delay(300)
        assertEquals(emptyMap<Pair<String, String>, Boolean>(), checks.known.value)

        checks.check("box", listOf("/a", "/b"))
        withTimeout(5_000) { while (daemon.checked().size < 2) delay(10) }
        delay(300)
        assertEquals(listOf("/a", "/a"), daemon.checked())
        assertEquals(emptyMap<Pair<String, String>, Boolean>(), checks.known.value)
    }

    private companion object {
        const val VALIDATE = "daemon.validate_working_directory"
    }
}
