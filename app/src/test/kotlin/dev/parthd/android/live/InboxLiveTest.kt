package dev.parthd.android.live

import dev.parthd.android.MachineId
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.pressKey
import dev.parthd.android.chat.ChatStatus
import dev.parthd.android.chat.PendingRequest
import dev.parthd.android.inbox.InboxScreen
import dev.parthd.protocol.AddUserMessageParams
import dev.parthd.protocol.DaemonMethods
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/**
 * The Inbox against a real daemon, run with `scripts/live-lanes.sh run <port> '*InboxLiveTest*'`.
 * The droid asks for real, the Inbox shows what the phone's broker holds, and each lane checks the
 * daemon's own record of the answer, so a pass is not vacuous.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w400dp-h1200dp-xxhdpi")
class InboxLiveTest {
    @get:Rule val compose = createComposeRule()

    private var opened: LiveDaemon? = null
    private val titles = mutableMapOf<String, String>()

    private fun live() = LiveDaemon().also { opened = it }

    @After
    fun tearDown() {
        opened?.close()
    }

    @Test
    fun lane01AnAskUserAnsweredInTheInboxReachesTheDaemon() {
        val live = live()
        val id = asked(live, "anDroid live inbox question", COLOR_PROMPT)
        live.screenshot(compose, "inbox-question", prepare = {
            waitUntil(TURN_MS) { live.broker.pending.value.any { it is PendingRequest.Question && it.sessionId == id } }
            waitUntil(LOAD_MS) { count(COLOR_QUESTION) > 0 }
        }) { inbox(live) }
        compose.onNodeWithText("Red").performClick()
        compose.waitUntil(TURN_MS) { askResult(live, id) != null }
        compose.waitUntil(LOAD_MS) { count(EMPTY) > 0 }
        val result = askResult(live, id)
        println("LIVE lane 1 storedResult=$result pending=${live.broker.pending.value.size}")
        assertTrue("the stored result lacks the pick: $result", result.orEmpty().contains("Red"))
        assertEquals(emptyList<PendingRequest>(), live.broker.pending.value)
    }

    @Test
    fun lane02APermissionApprovedInTheInboxRunsTheTool() {
        val live = live()
        val id = asked(live, "anDroid live inbox permission", CREATE_PROMPT)
        val file = File(live.folder, CREATED)
        var label = ""
        live.screenshot(compose, "inbox-permission", prepare = {
            waitUntil(TURN_MS) { live.broker.pending.value.any { it is PendingRequest.Permission && it.sessionId == id } }
            label = proceedLabel(live, id)
            waitUntil(LOAD_MS) { count(label) > 0 }
        }) { inbox(live) }
        val before = file.exists()
        compose.onNodeWithText(label).performClick()
        compose.waitUntil(TURN_MS) { file.exists() }
        compose.waitUntil(LOAD_MS) { count(EMPTY) > 0 }
        println("LIVE lane 2 option=$label fileBefore=$before fileAfter=${file.exists()} text=${file.readText().trim()} pending=${live.broker.pending.value.size}")
        assertFalse(before)
        assertTrue(file.readText().contains("hello"))
        assertEquals(emptyList<PendingRequest>(), live.broker.pending.value)
    }

    @Test
    fun lane03APermissionArrivingWhileAnAnswerIsTypedLeavesTheFieldAndItsEnter() {
        val live = live()
        val asking = asked(live, "anDroid live inbox typing", COLOR_PROMPT)
        val file = File(live.folder, CREATED)
        var creating = ""
        var focusedAfterArrival = false
        live.screenshot(compose, "inbox-typing", prepare = {
            waitUntil(TURN_MS) { live.broker.pending.value.any { it is PendingRequest.Question && it.sessionId == asking } }
            waitUntil(LOAD_MS) { count(COLOR_QUESTION) > 0 }
            val field = onNode(hasSetTextAction())
            field.performTextInput("Green")
            field.assertIsFocused()

            creating = asked(live, "anDroid live inbox arriving", CREATE_PROMPT)
            waitUntil(TURN_MS) { live.broker.pending.value.any { it is PendingRequest.Permission && it.sessionId == creating } }
            val label = proceedLabel(live, creating)
            waitUntil(LOAD_MS) { count(label) > 0 }
            focusedAfterArrival = runCatching { field.assertIsFocused() }.isSuccess
        }) { inbox(live) }
        compose.onNode(isFocused()).performKeyInput { pressKey(Key.Enter) }
        Thread.sleep(QUIET_MS)
        val permissionWaits = live.broker.pending.value.any { it is PendingRequest.Permission && it.sessionId == creating }
        println("LIVE lane 3 focusedAfterArrival=$focusedAfterArrival permissionWaits=$permissionWaits fileCreated=${file.exists()} askResult=${askResult(live, asking)}")
        assertTrue("the arriving permission took the focus", focusedAfterArrival)
        assertTrue("Enter answered the permission", permissionWaits)
        assertFalse("the tool ran", file.exists())
    }

    private val apiKey: String get() = System.getenv("FACTORY_API_KEY")

    @Composable
    private fun inbox(live: LiveDaemon) {
        val pending by live.broker.pending.collectAsState()
        InboxScreen(
            pending = pending,
            titleOf = { titles[it.sessionId] },
            machineNameOf = { "Live daemon" },
            online = { it == MachineId(LIVE_MACHINE) },
            onBack = {},
            onOpen = {},
            onAnswerPermission = { request, answer -> live.broker.answer(request.key, answer) },
            onAnswerQuestion = { request, answer -> live.broker.answer(request.key, answer) },
        )
    }

    /** A new session whose droid was sent [prompt], loaded through the app's controller as the phone does. */
    private fun asked(live: LiveDaemon, title: String, prompt: String): String {
        val id = live.newSession(title).sessionId
        titles[id] = title
        val chat = live.chat(id)
        compose.waitUntil(LOAD_MS) { chat.status.value == ChatStatus.Ready }
        runBlocking { live.connection.call(DaemonMethods.AddUserMessage, AddUserMessageParams(id, prompt)) }
        return id
    }

    private fun proceedLabel(live: LiveDaemon, id: String): String {
        val request = live.broker.pending.value.filterIsInstance<PendingRequest.Permission>().single { it.sessionId == id }.request
        val option = request.options.firstOrNull { it.value.value == "proceed_once" } ?: request.options.first { it.value.value.startsWith("proceed") }
        println("LIVE options ${request.options.map { it.value.value }}")
        return option.label?.value ?: option.value.value
    }

    private fun count(text: String) = compose.onAllNodes(hasText(text, substring = true), useUnmergedTree = true).fetchSemanticsNodes().size

    private fun JsonObject.text(name: String) = (this[name] as? JsonPrimitive)?.contentOrNull

    /** [LiveDaemon.raw], retried because an idle daemon's authenticate can fail on its own API call. */
    private fun raw(live: LiveDaemon, method: String, params: JsonObject): JsonObject {
        repeat(RAW_ATTEMPTS - 1) {
            val result = runCatching { live.raw(method, params) }
            result.getOrNull()?.let { return it }
            val failure = result.exceptionOrNull()!!
            if (failure.message?.startsWith("daemon.authenticate failed") != true) throw failure
            Thread.sleep(1_000)
        }
        return live.raw(method, params)
    }

    private fun blocks(live: LiveDaemon, id: String) =
        raw(live, "daemon.load_session", buildJsonObject { put("sessionId", id); put("token", apiKey) })
            .getValue("session").jsonObject.getValue("messages").jsonArray
            .flatMap { it.jsonObject["content"]?.jsonArray.orEmpty() }.map { it.jsonObject }

    /** The stored result of the session's AskUser call, or null while it waits. */
    private fun askResult(live: LiveDaemon, id: String): String? {
        val all = blocks(live, id)
        val call = all.firstOrNull { it.text("type") == "tool_use" && it.text("name") == "AskUser" }?.text("id") ?: return null
        return all.firstOrNull { it.text("type") == "tool_result" && it.text("toolUseId") == call }
            ?.let { block -> block.text("content") ?: block["content"]?.toString() }
            ?.takeUnless { it == PENDING_RESULT }
    }

    private companion object {
        const val EMPTY = "Nothing needs you"
        const val CREATED = "inbox-lane.txt"
        const val COLOR_QUESTION = "Which color should the lane use?"
        const val COLOR_PROMPT = "This is an automated test of a phone app. Call the AskUser tool exactly once with one question: " +
            "topic Color, question \"Which color should the lane use?\", options Red and Blue. Do not use any other tool. " +
            "After you get the answer, or if the question is cancelled, reply with only the word done."
        const val CREATE_PROMPT = "This is an automated test of a phone app. Use the Create tool exactly once to create a file named " +
            "$CREATED in the current directory containing only the word hello. Do not use any other tool. After that, reply with only the word done."
        const val PENDING_RESULT = "__TOOL_RESULT_PENDING__"
        const val RAW_ATTEMPTS = 3
        const val QUIET_MS = 3_000L
        const val LOAD_MS = 30_000L
        const val TURN_MS = 180_000L
    }
}
