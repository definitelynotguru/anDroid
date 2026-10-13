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
    fun eachPathIsAskedOnceAndTheAnswerIsKeptPerMachine() = runBlocking {
        val daemon = ScriptedDaemon(
            "[]",
            answerFor = { method, params ->
                if (method != VALIDATE) null
                else if (params.getValue("workingDirectory").jsonPrimitive.content == "/gone") """{"isValid":false,"error":"Directory not found"}"""
                else """{"isValid":true}"""
            },
        )
        connections.value = mapOf("box" to daemons.connect(daemon))

        checks.check("box", listOf("/gone", "/here"))
        assertEquals(mapOf(("box" to "/gone") to false, ("box" to "/here") to true), checks.known.await { it.size == 2 })

        checks.check("box", listOf("/here", "/gone", "/new"))
        checks.known.await { it.size == 3 }
        assertEquals(listOf("/gone", "/here", "/new"), daemon.checked())
        assertEquals(true, checks.known.value["box" to "/new"])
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
