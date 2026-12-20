package dev.parthd.android.machines

import dev.parthd.android.MachineId

import dev.parthd.android.FolderKey

import dev.parthd.android.chat.ApprovalsBroker
import dev.parthd.android.chat.DaemonHarness
import dev.parthd.android.chat.ScriptedDaemon
import dev.parthd.android.chat.await
import dev.parthd.protocol.ReadyStretch
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.job
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.concurrent.ConcurrentLinkedQueue

class FolderChecksTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val daemons = DaemonHarness(ApprovalsBroker())
    private val connections = MutableStateFlow<Map<MachineId, ReadyStretch>>(emptyMap())
    private val checks = FolderChecks(scope, connections)

    @After
    fun tearDown() {
        scope.cancel()
        daemons.close()
    }

    private fun ScriptedDaemon.checked() = calls.filter { it.first == VALIDATE }.map { it.second.getValue("workingDirectory").jsonPrimitive.content }

    @Test
    fun everyOpeningAsksAgainAndTheLastAnswerStands() = runBlocking {
        var gone = true
        val daemon = ScriptedDaemon(
            "[]",
            answerFor = { method, params ->
                if (method != VALIDATE) null
                else if (gone && params.getValue("workingDirectory").jsonPrimitive.content == "/gone") """{"isValid":false,"error":"Directory not found"}"""
                else """{"isValid":true}"""
            },
        )
        connections.value = mapOf(MachineId("box") to daemons.connect(daemon))

        checks.check(MachineId("box"), listOf("/gone", "/here"))
        assertEquals(mapOf(FolderKey(MachineId("box"), "/gone") to false, FolderKey(MachineId("box"), "/here") to true), checks.known.await { it.size == 2 })

        gone = false
        checks.check(MachineId("box"), listOf("/here", "/gone", "/new"))
        checks.known.await { it.size == 3 && it[FolderKey(MachineId("box"), "/gone")] == true }
        assertEquals(listOf("/gone", "/here", "/here", "/gone", "/new"), daemon.checked())
        assertEquals(true, checks.known.value[FolderKey(MachineId("box"), "/new")])
    }

    @Test
    fun onlyAFolderTheMachineCannotFindIsMissing() = runBlocking {
        val answers = mapOf(
            "/gone" to """{"isValid":false,"error":"Directory not found"}""",
            "/locked" to """{"isValid":false,"error":"Permission denied"}""",
            "/file" to """{"isValid":false,"error":"Path is not a directory"}""",
            "/silent" to """{"isValid":false}""",
            "/odd" to """{"isValid":true,"error":"Directory not found"}""",
        )
        val daemon = ScriptedDaemon("[]", answerFor = { method, params -> if (method == VALIDATE) answers[params.getValue("workingDirectory").jsonPrimitive.content] else null })
        connections.value = mapOf(MachineId("box") to daemons.connect(daemon))

        checks.check(MachineId("box"), answers.keys.toList())
        assertEquals(
            mapOf("/gone" to false, "/locked" to true, "/file" to true, "/silent" to true, "/odd" to true).mapKeys { FolderKey(MachineId("box"), it.key) },
            checks.known.await { it.size == answers.size },
        )
    }

    @Test
    fun entityNotFoundOnValidateWorkingDirectoryStaysUnknown() = runBlocking {
        val daemon = ScriptedDaemon(
            "[]",
            errors = mapOf(VALIDATE to """{"code":-32004,"message":"Session not found"}"""),
        )
        connections.value = mapOf(MachineId("box") to daemons.connect(daemon))

        checks.check(MachineId("box"), listOf("/maybe"))
        withTimeout(5_000) { while (daemon.checked().isEmpty()) delay(10) }
        delay(200)

        assertEquals(emptyMap<FolderKey, Boolean>(), checks.known.value)
    }

    @Test
    fun directoryNotFoundInvalidParamsMarksFolderMissing() = runBlocking {
        val daemon = ScriptedDaemon(
            "[]",
            errors = mapOf(VALIDATE to """{"code":-32602,"message":"Directory not found"}"""),
        )
        connections.value = mapOf(MachineId("box") to daemons.connect(daemon))

        checks.check(MachineId("box"), listOf("/gone"))
        assertEquals(mapOf(FolderKey(MachineId("box"), "/gone") to false), checks.known.await { it.size == 1 })
    }

    @Test
    fun aCheckThatFailsMidwayStopsThereKeepsTheAnswersBeforeItAndTheNextOpeningAsksAgain() = runBlocking {
        // Anything but "/here" gets the scripted `{}`, which does not decode, so its check fails.
        val daemon = ScriptedDaemon(
            "[]",
            answerFor = { method, params ->
                if (method == VALIDATE && params.getValue("workingDirectory").jsonPrimitive.content == "/here") """{"isValid":true}""" else null
            },
        )
        connections.value = mapOf(MachineId("box") to daemons.connect(daemon))

        checks.check(MachineId("box"), listOf("/here", "/gone", "/after"))
        assertEquals(mapOf(FolderKey(MachineId("box"), "/here") to true), checks.known.await { it.isNotEmpty() })
        withTimeout(5_000) { while (daemon.checked().size < 2) delay(10) }
        delay(300)
        assertEquals(listOf("/here", "/gone"), daemon.checked())

        checks.check(MachineId("box"), listOf("/here", "/gone", "/after"))
        withTimeout(5_000) { while (daemon.checked().size < 4) delay(10) }
        delay(300)
        assertEquals(listOf("/here", "/gone", "/here", "/gone"), daemon.checked())
    }

    @Test
    fun anOpeningTheMomentAnAnswerLandsAsksAboutThatFolderAgain() = runBlocking {
        val daemon = ScriptedDaemon("[]", answerFor = { method, _ -> if (method == VALIDATE) """{"isValid":true}""" else null })
        connections.value = mapOf(MachineId("box") to daemons.connect(daemon))

        // Unconfined resumes this collector inside the update that publishes the answer, so the
        // second opening runs before the first check's coroutine takes another step.
        val reopened = launch(Dispatchers.Unconfined) {
            checks.known.first { it.isNotEmpty() }
            checks.check(MachineId("box"), listOf("/here", "/next"))
        }
        checks.check(MachineId("box"), listOf("/here", "/next"))
        reopened.join()
        withTimeout(5_000) { while (daemon.checked().size < 3) delay(10) }
        delay(300)
        // "/next" was still in flight when the sheet reopened, so only "/here" is asked twice.
        assertEquals(mapOf("/here" to 2, "/next" to 1), daemon.checked().groupingBy { it }.eachCount())
    }

    @Test
    fun aFailingCheckLeavesTheFoldersUnknownAndIsAskedAgainNextTime() = runBlocking {
        val daemon = ScriptedDaemon("[]", errors = mapOf(VALIDATE to """{"code":-32601,"message":"Method not found"}"""))
        connections.value = mapOf(MachineId("box") to daemons.connect(daemon))

        checks.check(MachineId("box"), listOf("/a", "/b"))
        withTimeout(5_000) { while (daemon.checked().isEmpty()) delay(10) }
        delay(300)
        assertEquals(emptyMap<FolderKey, Boolean>(), checks.known.value)

        checks.check(MachineId("box"), listOf("/a", "/b"))
        withTimeout(5_000) { while (daemon.checked().size < 2) delay(10) }
        delay(300)
        assertEquals(listOf("/a", "/a"), daemon.checked())
        assertEquals(emptyMap<FolderKey, Boolean>(), checks.known.value)
    }

    @Test
    fun aCheckCancelledBeforeItStartsReleasesItsInFlightKeys() = runBlocking {
        val daemon = ScriptedDaemon("[]", answerFor = { method, _ -> if (method == VALIDATE) """{"isValid":true}""" else null })
        connections.value = mapOf(MachineId("box") to daemons.connect(daemon))
        val queued = ConcurrentLinkedQueue<Runnable>()
        val manual = object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) {
                queued.add(block)
            }
        }
        val queuedScope = CoroutineScope(SupervisorJob() + manual)
        val queuedChecks = FolderChecks(queuedScope, connections)
        try {
            queuedChecks.check(MachineId("box"), listOf("/here"))
            queuedScope.coroutineContext.job.children.single().cancel()
            while (true) {
                val next = queued.poll() ?: break
                next.run()
            }
            assertEquals(emptyList<String>(), daemon.checked())

            queuedChecks.check(MachineId("box"), listOf("/here"))
            withTimeout(5_000) {
                while (daemon.checked().isEmpty()) {
                    while (true) {
                        val next = queued.poll() ?: break
                        next.run()
                    }
                    delay(10)
                }
            }
            assertEquals(listOf("/here"), daemon.checked())
        } finally {
            queuedScope.cancel()
        }
    }

    private companion object {
        const val VALIDATE = "daemon.validate_working_directory"
    }
}
