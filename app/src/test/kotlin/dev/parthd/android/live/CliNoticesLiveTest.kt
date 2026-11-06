package dev.parthd.android.live

import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import dev.parthd.android.chat.ChatScreen
import dev.parthd.android.chat.ChatStatus
import dev.parthd.android.chat.ToolStatus
import dev.parthd.android.chat.TranscriptItem
import dev.parthd.android.screens.saveShot
import dev.parthd.protocol.AddUserMessageParams
import dev.parthd.protocol.DaemonMethods
import dev.parthd.protocol.UpdateSessionSettingsParams
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * The note the CLI stores when the user keeps iterating on a spec, against a real daemon, run with
 * `scripts/live-lanes.sh run <port> '*CliNoticesLiveTest*'`. The lane prints every stored message's role, flags, and blocks,
 * then reopens the session and checks the note reads as a notice and the spec call as kept iterating.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w400dp-h900dp-xxhdpi")
class CliNoticesLiveTest {
    @get:Rule val compose = createComposeRule()

    private var opened: LiveDaemon? = null

    @After
    fun tearDown() {
        opened?.close()
    }

    @Test
    fun lane01KeepIteratingShowsTheCliNoteAsANoticeOnReopen() {
        val live = LiveDaemon().also { opened = it }
        val id = live.newSession("anDroid live keep iterating note").sessionId
        runBlocking { live.connection.call(DaemonMethods.UpdateSessionSettings, UpdateSessionSettingsParams(id, interactionMode = "spec", autonomyLevel = "medium")) }
        val chat = live.chat(id)
        compose.waitUntil(LOAD_MS) { chat.status.value == ChatStatus.Ready }
        runBlocking { live.connection.call(DaemonMethods.AddUserMessage, AddUserMessageParams(id, PLAN_PROMPT)) }
        // A test rule sets content once, so the reopened session replaces the first one in the same composition.
        var shown by mutableStateOf(chat)
        live.screenshot(compose, "keep-iterating", prepare = {
            waitUntil(TURN_MS) { chat.state.value.pendingPermissions.isNotEmpty() }
            waitUntil(LOAD_MS) { onAllNodes(hasText(KEEP_ITERATING)).fetchSemanticsNodes().isNotEmpty() }
            runCatching { onNode(hasText(KEEP_ITERATING)).performScrollTo() }
            onNode(hasText(KEEP_ITERATING)).performClick()
            waitUntil(TURN_MS) { stored(live, id).any { NOTE in describe(it) && it.text("role") == "user" } }
        }) { key(shown) { ChatScreen(shown, "Live note", onBack = {}) } }
        stored(live, id).forEachIndexed { index, message -> println("LIVE lane 1 message $index ${describe(message)}") }

        val reopened = live.chat(id)
        shown = reopened
        compose.waitUntil(LOAD_MS) { reopened.state.value.transcript.any { it is TranscriptItem.Notice } }
        compose.waitForIdle()
        compose.saveShot("keep-iterating-reopened", live.shots)
        val items = reopened.state.value.transcript
        println("LIVE lane 1 reopened rows=${items.map { it::class.simpleName + ":" + it.toString().take(140) }}")
        assertEquals(listOf(ToolStatus.Declined), items.filterIsInstance<TranscriptItem.ToolRun>().filter { it.name == "ExitSpecMode" }.map { it.status })
        assertEquals(1, items.filterIsInstance<TranscriptItem.Notice>().count { NOTE in it.text })
        assertEquals(listOf(PLAN_PROMPT), items.filterIsInstance<TranscriptItem.UserMessage>().map { it.text })
    }

    private fun stored(live: LiveDaemon, id: String): List<JsonObject> =
        runCatching { live.rawLoadSession(id) }.getOrNull()?.get("session")?.jsonObject?.get("messages")?.jsonArray?.map { it.jsonObject }.orEmpty()

    private fun describe(message: JsonObject): String {
        val flags = message.filterKeys { it != "content" }.mapValues { (_, value) -> value.toString().take(80) }
        val blocks = (message["content"] as? JsonArray).orEmpty().map { it.jsonObject }.map { block ->
            val text = block.text("text") ?: block["content"]?.toString()
            "${block.text("type")}${block.filterKeys { it !in setOf("type", "text", "content", "input", "source") }.keys}:${text?.take(160)}"
        }
        return "$flags $blocks"
    }

    private fun JsonObject.text(name: String) = (this[name] as? JsonPrimitive)?.contentOrNull

    private companion object {
        const val KEEP_ITERATING = "Keep iterating"
        const val NOTE = "Plan not approved"
        const val PLAN_PROMPT = "This is an automated test of a phone app. Plan a change that creates a file named hello.txt " +
            "holding the word hello. Do not use any tool except ExitSpecMode. Call ExitSpecMode right away with a two-bullet plan."
        const val LOAD_MS = 30_000L
        const val TURN_MS = 180_000L
    }
}
