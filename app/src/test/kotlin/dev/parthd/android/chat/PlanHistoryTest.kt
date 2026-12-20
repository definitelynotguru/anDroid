package dev.parthd.android.chat

import dev.parthd.android.MachineId

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.concurrent.CountDownLatch

/**
 * A plan whose TodoWrite is older than the 100 messages the chat loads, with a daemon that pages
 * history as droid 0.249.0 does: load_session answers the newest `messageLimit` messages oldest
 * first, and get_session_messages answers newest first from after its cursor.
 */
class PlanHistoryTest {
    private val chatScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val broker = ApprovalsBroker()
    private val daemons = DaemonHarness(broker)

    @After
    fun tearDown() {
        chatScope.cancel()
        daemons.close()
    }

    private fun todoWrite(id: String, toolId: String, vararg steps: Pair<String, String>) = buildJsonObject {
        put("id", id)
        put("role", "assistant")
        val todos = buildJsonArray { steps.forEach { (content, status) -> add(buildJsonObject { put("content", content); put("status", status) }) } }
        put("content", buildJsonArray {
            add(buildJsonObject { put("type", "tool_use"); put("id", toolId); put("name", "TodoWrite"); put("input", buildJsonObject { put("todos", todos) }) })
        })
    }

    private fun result(id: String, toolId: String, error: Boolean = false, hidden: Boolean = false) = buildJsonObject {
        put("id", id)
        put("role", "tool")
        if (hidden) put("hiddenFromUserViews", true)
        put("content", buildJsonArray {
            add(buildJsonObject { put("type", "tool_result"); put("toolUseId", toolId); put("content", "TODO List Updated"); put("isError", error) })
        })
    }

    private fun filler(count: Int) = (1..count).map { n ->
        buildJsonObject {
            put("id", "f$n")
            put("role", if (n % 2 == 1) "user" else "assistant")
            put("content", buildJsonArray { add(buildJsonObject { put("type", "text"); put("text", "message $n") }) })
        }
    }

    private fun historyDaemon(history: List<JsonObject>, readable: Boolean = true, working: Boolean = false) = ScriptedDaemon("[]").apply {
        if (!readable) errors = mapOf("daemon.get_session_messages" to """{"code":-32601,"message":"Method not found"}""")
        answerFor = { method, params ->
            when (method) {
                "daemon.load_session" -> {
                    val limit = params["messageLimit"]?.jsonPrimitive?.int ?: history.size
                    val window = history.takeLast(limit)
                    """{"session":{"messages":${JsonArray(window)},"title":"Long"},"settings":{"modelId":"m1","reasoningEffort":"high"},"hasOlderMessages":${window.size < history.size}${if (working) ""","isAgentLoopInProgress":true,"workingState":"executing_tool"""" else ""}}"""
                }
                "daemon.get_session_messages" -> {
                    val newestFirst = history.reversed()
                    val cursor = params["cursor"]?.jsonPrimitive?.content
                    val start = if (cursor == null) 0 else newestFirst.indexOfFirst { it.string("id") == cursor } + 1
                    val limit = params.getValue("limit").jsonPrimitive.int
                    val page = newestFirst.drop(start).take(limit)
                    val more = start + limit < newestFirst.size
                    """{"messages":${JsonArray(page)},"hasMore":$more${if (more) ""","nextCursor":"${page.last().string("id")}"""" else ""}}"""
                }
                else -> null
            }
        }
    }

    private fun open(daemon: ScriptedDaemon): Pair<MutableStateFlow<Map<MachineId, dev.parthd.protocol.ReadyStretch>>, ChatController> = runBlocking {
        val connections = MutableStateFlow(mapOf(MachineId("box") to daemons.connect(daemon)))
        connections to ChatController("box", SESSION, connections, syntheticCredentials, broker, chatScope)
    }

    private val readFixTest = arrayOf("Read" to "completed", "Fix" to "in_progress", "Test" to "pending")

    @Test
    fun aPlanOlderThanTheLoadWindowStillShows() = runBlocking {
        val history = listOf(todoWrite("a0", "t0", *readFixTest), result("r0", "t0")) + filler(150)
        val (_, chat) = open(historyDaemon(history))
        val plan = chat.state.await { it.plan != null }.plan
        assertEquals(listOf(PlanStep("Read", "completed"), PlanStep("Fix", "in_progress"), PlanStep("Test", "pending")), plan)
        assertEquals(100, chat.state.value.items.size)
        chat.close()
    }

    @Test
    fun aFailedOlderTodoWriteWhoseResultIsLoadedFallsBackToTheOneBefore() = runBlocking {
        val history = listOf(
            todoWrite("a0", "t0", *readFixTest),
            result("r0", "t0"),
            todoWrite("a1", "t1", "Broken" to "pending"),
            result("r1", "t1", error = true),
        ) + filler(99)
        val (_, chat) = open(historyDaemon(history))
        assertEquals(listOf("Read", "Fix", "Test"), chat.state.await { it.plan != null }.plan?.map { it.content })
        chat.close()
    }

    @Test
    fun aFailedTodoWriteWhoseResultIsOnANewerHistoryPageFallsBackToTheOneBefore() = runBlocking {
        // The window is the last 100 fillers; the first history page ends at t1's error, the second holds t1 and t0.
        val history = listOf(
            todoWrite("a0", "t0", *readFixTest),
            result("r0", "t0"),
            todoWrite("a1", "t1", "Broken" to "pending"),
        ) + filler(99).map { JsonObject(it + ("id" to JsonPrimitive("old-" + it.string("id")))) } + listOf(result("r1", "t1", error = true)) + filler(100)
        val daemon = historyDaemon(history)
        val (_, chat) = open(daemon)
        assertEquals(listOf("Read", "Fix", "Test"), chat.state.await { it.plan != null }.plan?.map { it.content })
        assertEquals(2, daemon.calls.count { it.first == "daemon.get_session_messages" })
        chat.close()
    }

    @Test
    fun aLoadedTodoWriteWhoseHiddenResultFailedStillReadsTheOlderPlan() = runBlocking {
        val history = listOf(todoWrite("a0", "t0", *readFixTest), result("r0", "t0")) + filler(150) +
            listOf(todoWrite("a1", "t1", "New plan" to "in_progress"), result("r1", "t1", error = true, hidden = true))
        val daemon = historyDaemon(history)
        val (_, chat) = open(daemon)
        val plan = withTimeoutOrNull(5_000) { chat.state.first { it.olderPlan != null } }?.plan
        assertEquals(listOf("Read", "Fix", "Test"), plan?.map { it.content })
        assertEquals(1, daemon.calls.count { it.first == "daemon.get_session_messages" })
        chat.close()
    }

    @Test
    fun aReconnectKeepsTheKnownPlanWhenHistoryCannotBeRead() = runBlocking {
        val history = listOf(todoWrite("a0", "t0", *readFixTest), result("r0", "t0")) + filler(150)
        val (connections, chat) = open(historyDaemon(history))
        chat.state.await { it.plan != null }

        val second = historyDaemon(history, readable = false)
        connections.value = mapOf(MachineId("box") to daemons.connect(second))
        withTimeout(5_000) { while (second.calls.none { it.first == "daemon.get_session_messages" }) delay(10) }
        delay(200)
        assertEquals(ChatStatus.Ready, chat.status.value)
        assertEquals(listOf("Read", "Fix", "Test"), chat.state.value.plan?.map { it.content })
        chat.close()
    }

    @Test
    fun anOlderPlanShowsWhenTheLoadedTodoWriteStillRunningFails() = runBlocking {
        val history = listOf(todoWrite("a0", "t0", *readFixTest), result("r0", "t0")) + filler(150) + todoWrite("a1", "t1", "Broken" to "in_progress")
        val daemon = historyDaemon(history, working = true)
        val (_, chat) = open(daemon)
        assertEquals(listOf("Broken"), chat.state.await { it.plan != null }.plan?.map { it.content })

        daemon.notify("""{"type":"tool_result","messageId":"r1","toolUseId":"t1","content":"bad input","isError":true}""")
        chat.state.await { state -> state.items.any { it is TranscriptItem.ToolRun && it.key == "t1" && it.status == ToolStatus.Error } }
        val plan = withTimeoutOrNull(5_000) { chat.state.first { it.plan != null } }?.plan
        assertEquals(listOf("Read", "Fix", "Test"), plan?.map { it.content })
        chat.close()
    }

    @Test
    fun aLivePlanBeatsAnOlderPlanReadThatAnswersLate() = runBlocking {
        val history = listOf(todoWrite("a0", "t0", *readFixTest), result("r0", "t0")) + filler(150)
        val daemon = historyDaemon(history, working = true)
        val release = CountDownLatch(1)
        daemon.deferUntil = { method, _ -> release.takeIf { method == "daemon.get_session_messages" } }
        val (_, chat) = open(daemon)
        withTimeout(5_000) { while (daemon.calls.none { it.first == "daemon.get_session_messages" }) delay(10) }

        daemon.notify("""{"type":"tool_call","toolUse":{"id":"t2","name":"TodoWrite","input":{"todos":[{"content":"Live","status":"in_progress"}]}}}""")
        chat.state.await { it.plan != null }
        release.countDown()
        chat.state.await { it.olderPlan != null }
        assertEquals(listOf("Live"), chat.state.value.plan?.map { it.content })
        chat.close()
    }

    @Test
    fun aReconnectDropsTheOlderPlanReadOfTheConnectionBefore() = runBlocking {
        val stale = listOf(todoWrite("a0", "t0", "Stale" to "pending"), result("r0", "t0")) + filler(150)
        val first = historyDaemon(stale)
        val release = CountDownLatch(1)
        first.deferUntil = { method, _ -> release.takeIf { method == "daemon.get_session_messages" } }
        val (connections, chat) = open(first)
        withTimeout(5_000) { while (first.calls.none { it.first == "daemon.get_session_messages" }) delay(10) }

        val second = historyDaemon(listOf(todoWrite("a0", "t0", *readFixTest), result("r0", "t0")) + filler(150))
        connections.value = mapOf(MachineId("box") to daemons.connect(second))
        assertEquals(listOf("Read", "Fix", "Test"), chat.state.await { it.plan != null }.plan?.map { it.content })
        release.countDown()
        delay(300)
        assertEquals(listOf("Read", "Fix", "Test"), chat.state.value.plan?.map { it.content })
        chat.close()
    }

    @Test
    fun aLoadedTodoWriteNeedsNoHistoryRead() = runBlocking {
        val history = filler(150) + listOf(todoWrite("a0", "t0", *readFixTest), result("r0", "t0"))
        val daemon = historyDaemon(history)
        val (_, chat) = open(daemon)
        assertEquals(listOf("Read", "Fix", "Test"), chat.state.await { it.plan != null }.plan?.map { it.content })
        delay(200)
        assertEquals(0, daemon.calls.count { it.first == "daemon.get_session_messages" })
        chat.close()
    }
}
