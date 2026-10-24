package dev.parthd.android.live

import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import dev.parthd.android.chat.ChatController
import dev.parthd.android.chat.ChatScreen
import dev.parthd.android.chat.ChatStatus
import dev.parthd.android.chat.PlanStep
import dev.parthd.protocol.AddUserMessageParams
import dev.parthd.protocol.DaemonMethods
import dev.parthd.protocol.SessionEvent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.Collections

/** The TodoWrite plan strip against a real daemon: `scripts/live-lanes.sh run <port> '*PlanStripLiveTest*'`. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w400dp-h900dp-xxhdpi")
class PlanStripLiveTest {
    @get:Rule val compose = createComposeRule()

    private var opened: LiveDaemon? = null
    private val cleanups = mutableListOf<() -> Unit>()

    private fun live() = LiveDaemon().also { opened = it }

    @After
    fun tearDown() {
        cleanups.asReversed().forEach { it() }
        opened?.close()
    }

    @Test
    fun lane01ARealTodoWriteShowsTheStripWithItsStepsAndStatuses() {
        val live = live()
        val id = live.newSession("anDroid live plan strip").sessionId
        val calls = Collections.synchronizedList(mutableListOf<SessionEvent.ToolCall>())
        val collector = CoroutineScope(Dispatchers.IO).also { scope -> cleanups += { scope.cancel() } }
        collector.launch(start = CoroutineStart.UNDISPATCHED) {
            live.connection.events.collect { if (it is SessionEvent.ToolCall && it.sessionId == id && it.toolUse.name == TODO_WRITE) calls += it }
        }
        val chat = live.chat(id)
        live.screenshot(compose, "plan-strip-live-turn", prepare = {
            waitUntil(LOAD_MS) { chat.status.value == ChatStatus.Ready }
            assertTrue(chat.send(PROMPT))
            waitUntil(TURN_MS) { chat.state.value.let { !it.working && it.plan != null } }
            onNodeWithText("Read").assertIsDisplayed()
            onNodeWithText("0/3").assertIsDisplayed()
            onNodeWithText("Read").performClick()
            waitForIdle()
        }) { ChatScreen(chat, "Live plan strip", onBack = {}) }

        assertEquals(EXPECTED, chat.state.value.plan)
        listOf("Read" to "In progress", "Fix" to "Pending", "Test" to "Pending").forEach { (step, status) ->
            compose.onNode(hasText(step) and SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, status)).assertIsDisplayed()
        }
        val todos = todoInputs(live, id).single()
        println("LIVE TodoWrite todos=${todos["todos"]} toolCalls=${calls.map { it.toolUse.input.keys }}")
        assertTrue("droid sent todos as $todos", todos["todos"] is JsonPrimitive)
        // Measured on droid 0.249.0: each call's first tool_call has an empty input, then the list follows.
        assertTrue(calls.toString(), calls.first().toolUse.input.isEmpty() && calls.last().toolUse.input.containsKey("todos"))
    }

    @Test
    fun lane02APlanOlderThanTheLoadWindowShowsOnAColdOpen() {
        val live = live()
        val id = live.newSession("anDroid live plan history").sessionId
        val writer = live.chat(id).also { cleanups += { it.close() } }
        runBlocking {
            writer.status.awaitLive { it == ChatStatus.Ready }
            assertTrue(writer.send(PROMPT))
            writer.state.awaitLive(TURN_MS) { !it.working && it.plan != null }
        }
        writer.close()
        runBlocking {
            repeat(FILLER) { n -> live.connection.call(DaemonMethods.AddUserMessage, AddUserMessageParams(id, "Filler message ${n + 1}", skipAgentLoop = true)) }
        }
        val window = live.raw(
            "daemon.load_session",
            buildJsonObject {
                put("sessionId", id)
                put("token", System.getenv("FACTORY_API_KEY"))
                put("messageLimit", ChatController.MESSAGE_LIMIT)
            },
        )
        val windowMessages = window.getValue("session").jsonObject.getValue("messages").jsonArray
        assertEquals(true, window["hasOlderMessages"]?.jsonPrimitive?.content?.toBoolean())
        assertTrue("the window still holds the TodoWrite", TODO_WRITE !in windowMessages.toString())

        val chat = live.chat(id)
        live.screenshot(compose, "plan-strip-live-cold-open", prepare = {
            waitUntil(LOAD_MS) { chat.status.value == ChatStatus.Ready && chat.state.value.plan != null }
            onNodeWithText("Read").assertIsDisplayed()
            onNodeWithText("0/3").assertIsDisplayed()
        }) { ChatScreen(chat, "Live plan history", onBack = {}) }
        println("LIVE cold open: window=${windowMessages.size} items=${chat.state.value.items.size} plan=${chat.state.value.plan}")
        assertEquals(EXPECTED, chat.state.value.plan)
    }

    private fun todoInputs(live: LiveDaemon, id: String): List<JsonObject> =
        live.rawLoadSession(id).getValue("session").jsonObject.getValue("messages").jsonArray
            .flatMap { it.jsonObject["content"]?.jsonArray.orEmpty() }
            .map { it.jsonObject }
            .filter { it["type"]?.jsonPrimitive?.content == "tool_use" && it["name"]?.jsonPrimitive?.content == TODO_WRITE }
            .map { it.getValue("input").jsonObject }

    private suspend fun <T> StateFlow<T>.awaitLive(ms: Long = LOAD_MS, predicate: (T) -> Boolean): T = withTimeout(ms) { first(predicate) }

    private companion object {
        const val TODO_WRITE = "TodoWrite"
        // Without the reason, the model has declined a list with no real task behind it.
        const val PROMPT = "This tests how a todo list displays, so the steps are placeholders with no real work behind them. " +
            "Call the TodoWrite tool exactly once with three steps: \"Read\" in_progress, \"Fix\" pending, \"Test\" pending. " +
            "Use no other tool. Then reply with only the word done."
        val EXPECTED = listOf(PlanStep("Read", "in_progress"), PlanStep("Fix", "pending"), PlanStep("Test", "pending"))
        const val FILLER = 110
        const val LOAD_MS = 30_000L
        const val TURN_MS = 120_000L
    }
}
