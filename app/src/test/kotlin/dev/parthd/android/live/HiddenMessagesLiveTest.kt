package dev.parthd.android.live

import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.ComposeContentTestRule
import androidx.compose.ui.test.junit4.createComposeRule
import dev.parthd.android.chat.ChatScreen
import dev.parthd.android.chat.TranscriptItem
import dev.parthd.protocol.ArchiveSessionParams
import dev.parthd.protocol.DaemonMethods
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.util.UUID

/**
 * Messages flagged `hiddenFromUserViews`, against a real daemon:
 * `scripts/live-lanes.sh run <port> '*HiddenMessagesLiveTest*'`. No droid code sets the flag, so a
 * lane plants a session file that holds it, as another tool could, and opens it through the app.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w360dp-h800dp-xxhdpi")
class HiddenMessagesLiveTest {
    @get:Rule val compose = createComposeRule()

    private var opened: LiveDaemon? = null
    private val cleanups = mutableListOf<() -> Unit>()

    private fun live() = LiveDaemon().also { opened = it }

    @After
    fun tearDown() {
        val failures = cleanups.reversed().mapNotNull { runCatching(it).exceptionOrNull()?.toString() }
        opened?.close()
        if (failures.isNotEmpty()) fail("Lane cleanup failed: ${failures.joinToString()}")
    }

    /** Writes a session file the daemon reads on `load_session`, beside a real session in [LiveDaemon.folder]. */
    private fun plant(live: LiveDaemon, lines: List<String>): String {
        // The daemon serves a session only to its own organization, so the header copies a real session's.
        val template = live.newSession("anDroid hidden messages template").sessionId
        val dir = File(System.getProperty("user.home"), ".factory/sessions/${live.folder.path.replace('/', '-')}")
        val header = Json.parseToJsonElement(File(dir, "$template.jsonl").readLines().first()).jsonObject
        val id = UUID.randomUUID().toString()
        // The daemon writes companions such as <id>.settings.json beside the file, so every <id>.* goes.
        cleanups += {
            val left = dir.listFiles { it: File -> it.name.startsWith("$id.") }.orEmpty().filterNot { it.delete() }
            check(left.isEmpty()) { "could not delete $left" }
        }
        cleanups += {
            runBlocking { live.connection.call(DaemonMethods.ArchiveSession, ArchiveSessionParams(id, force = true), LiveDaemon.CALL_TIMEOUT) }
        }
        val start = JsonObject(header + mapOf("id" to JsonPrimitive(id), "title" to JsonPrimitive("anDroid hidden messages")))
        File(dir, "$id.jsonl").writeText((listOf(start.toString()) + lines).joinToString("\n", postfix = "\n"))
        return id
    }

    private fun line(id: String, role: String, text: String, hidden: Boolean? = null): String {
        val message = buildJsonObject {
            put("role", role)
            put("content", buildJsonArray { add(buildJsonObject { put("type", "text"); put("text", text) }) })
            if (hidden != null) put("hiddenFromUserViews", hidden)
        }
        return """{"type":"message","id":"$id","timestamp":"2026-10-31T16:40:00.000Z","message":$message}"""
    }

    private fun stored(live: LiveDaemon, id: String): List<JsonObject> =
        live.rawLoadSession(id).getValue("session").jsonObject.getValue("messages").jsonArray.map { it.jsonObject }

    @Test
    fun aLoadedSessionShowsNoMessageHiddenFromUserViews() {
        val live = live()
        val id = plant(
            live,
            listOf(
                line("u1", "user", VISIBLE_QUESTION),
                line("a1", "assistant", HIDDEN_ANSWER, hidden = true),
                line("u2", "user", HIDDEN_QUESTION, hidden = true),
                line("s1", "system", "Request interrupted by user", hidden = true),
                line("a2", "assistant", VISIBLE_ANSWER, hidden = false),
            ),
        )
        val flags = stored(live, id).associate { it.getValue("id").jsonPrimitive.content to it["hiddenFromUserViews"]?.jsonPrimitive?.content }
        println("LIVE stored flags $flags")
        assertEquals(mapOf("u1" to null, "a1" to "true", "u2" to "true", "s1" to "true", "a2" to "false"), flags)

        val chat = live.chat(id)
        live.screenshot(compose, "hidden-load", prepare = { waitForText(VISIBLE_ANSWER) }) {
            ChatScreen(chat, "Hidden messages", onBack = {})
        }
        assertEquals(
            listOf(TranscriptItem.UserMessage("u1", VISIBLE_QUESTION), TranscriptItem.AssistantText("a2/0", "a2", VISIBLE_ANSWER, streaming = false)),
            chat.state.value.items,
        )
        listOf(HIDDEN_ANSWER, HIDDEN_QUESTION, "Interrupted").forEach {
            assertTrue("$it is on screen", compose.onAllNodes(hasText(it, substring = true), useUnmergedTree = true).fetchSemanticsNodes().isEmpty())
        }
    }

    @Test
    fun addUserMessageDropsTheFlagSoTheMessageShows() {
        val live = live()
        val id = live.newSession("anDroid hidden messages add").sessionId
        live.raw(
            "daemon.add_user_message",
            buildJsonObject {
                put("sessionId", id)
                put("text", SENT_HIDDEN)
                put("skipAgentLoop", true)
                put("hiddenFromUserViews", true)
            },
        )
        val sent = stored(live, id).single { it.toString().contains(SENT_HIDDEN) }
        println("LIVE stored $sent")
        assertEquals(null, sent["hiddenFromUserViews"])

        val chat = live.chat(id)
        live.screenshot(compose, "hidden-add-user-message", prepare = { waitForText(SENT_HIDDEN) }) {
            ChatScreen(chat, "Hidden messages", onBack = {})
        }
        assertTrue(chat.state.value.items.any { it is TranscriptItem.UserMessage && it.text == SENT_HIDDEN })
    }

    private fun ComposeContentTestRule.waitForText(text: String) = waitUntil(LOAD_MS) {
        onAllNodes(hasText(text), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
    }

    private companion object {
        const val VISIBLE_QUESTION = "Planted visible question"
        const val VISIBLE_ANSWER = "Planted visible answer"
        const val HIDDEN_ANSWER = "Planted hidden answer"
        const val HIDDEN_QUESTION = "Planted hidden question"
        const val SENT_HIDDEN = "Sent with hiddenFromUserViews true"
        const val LOAD_MS = 20_000L
    }
}
