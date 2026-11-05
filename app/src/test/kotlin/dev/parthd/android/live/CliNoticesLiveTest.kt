package dev.parthd.android.live

import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import dev.parthd.android.chat.ChatScreen
import dev.parthd.android.chat.ChatStatus
import dev.parthd.protocol.AddUserMessageParams
import dev.parthd.protocol.DaemonMethods
import dev.parthd.protocol.UpdateSessionSettingsParams
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * The notes the CLI adds to a transcript, against a real daemon, run with `scripts/live-lanes.sh run <port> '*CliNoticesLiveTest*'`.
 * Each lane prints every stored message's role, flags, and blocks, so the app's reading of them rests on what the daemon sends.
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
    fun lane01KeepIteratingStoresTheCliNote() {
        val live = LiveDaemon().also { opened = it }
        val id = live.newSession("anDroid live keep iterating note").sessionId
        runBlocking { live.connection.call(DaemonMethods.UpdateSessionSettings, UpdateSessionSettingsParams(id, interactionMode = "spec", autonomyLevel = "medium")) }
        val chat = live.chat(id)
        compose.waitUntil(LOAD_MS) { chat.status.value == ChatStatus.Ready }
        send(live, id, PLAN_PROMPT)
        live.screenshot(compose, "keep-iterating-note", prepare = {
            waitUntil(TURN_MS) { chat.state.value.pendingPermissions.isNotEmpty() }
            waitUntil(LOAD_MS) { onAllNodes(hasText(KEEP_ITERATING)).fetchSemanticsNodes().isNotEmpty() }
            runCatching { onNode(hasText(KEEP_ITERATING)).performScrollTo() }
            onNode(hasText(KEEP_ITERATING)).performClick()
            waitUntil(TURN_MS) { stored(live, id).any { NOTE in describe(it) } }
            waitUntil(LOAD_MS) { chat.state.value.transcript.any { NOTE in it.toString() && it !is dev.parthd.android.chat.TranscriptItem.ToolRun } }
        }) { ChatScreen(chat, "Live note", onBack = {}) }
        dump("lane 1", stored(live, id))
        println("LIVE lane 1 app rows=${chat.state.value.transcript.map { it::class.simpleName + ":" + it.toString().take(160) }}")
    }

    @Test
    fun lane02ASessionStartedOnALegacyModelStoresTheCliNotice() {
        val live = LiveDaemon().also { opened = it }
        val id = live.newSession("anDroid live legacy notice", modelId = LEGACY_ID).sessionId
        dump("lane 2 before switch", stored(live, id))
        runBlocking { live.connection.call(DaemonMethods.UpdateSessionSettings, UpdateSessionSettingsParams(id, modelId = LIVE_MODEL)) }
        val chat = live.chat(id)
        compose.waitUntil(LOAD_MS) { chat.status.value == ChatStatus.Ready }
        send(live, id, "This is an automated test. Reply with the single word ok.")
        live.screenshot(compose, "legacy-notice", prepare = {
            waitUntil(TURN_MS) { stored(live, id).any { it.text("role") == "assistant" } }
            waitUntil(LOAD_MS) { !chat.state.value.working }
        }) { ChatScreen(chat, "Live legacy", onBack = {}) }
        dump("lane 2", stored(live, id))
        println("LIVE lane 2 app rows=${chat.state.value.transcript.map { it::class.simpleName + ":" + it.toString().take(160) }}")
    }

    private fun send(live: LiveDaemon, id: String, text: String) {
        runBlocking { live.connection.call(DaemonMethods.AddUserMessage, AddUserMessageParams(id, text)) }
    }

    private fun stored(live: LiveDaemon, id: String): List<JsonObject> =
        runCatching { live.rawLoadSession(id) }.getOrNull()?.get("session")?.jsonObject?.get("messages")?.jsonArray?.map { it.jsonObject }.orEmpty()

    private fun dump(lane: String, messages: List<JsonObject>) = messages.forEachIndexed { index, message ->
        println("LIVE $lane message $index ${describe(message)}")
    }

    private fun describe(message: JsonObject): String {
        val flags = message.filterKeys { it != "content" }.mapValues { (_, value) -> value.toString().take(80) }
        val blocks = (message["content"] as? kotlinx.serialization.json.JsonArray).orEmpty().map { it.jsonObject }.map { block ->
            val text = block.text("text") ?: block["content"]?.toString()
            "${block.text("type")}${block.filterKeys { it !in setOf("type", "text", "content", "input", "source") }.keys}:${text?.take(160)}"
        }
        return "$flags $blocks"
    }

    private fun JsonObject.text(name: String) = (this[name] as? JsonPrimitive)?.contentOrNull

    private companion object {
        const val KEEP_ITERATING = "Keep iterating"
        const val NOTE = "Plan not approved"
        const val LEGACY_ID = "gpt-6-sol"
        const val PLAN_PROMPT = "This is an automated test of a phone app. Plan a change that creates a file named hello.txt " +
            "holding the word hello. Do not use any tool except ExitSpecMode. Call ExitSpecMode right away with a two-bullet plan."
        const val LOAD_MS = 30_000L
        const val TURN_MS = 180_000L
    }
}
