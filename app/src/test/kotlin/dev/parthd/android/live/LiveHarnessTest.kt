package dev.parthd.android.live

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.ComposeContentTestRule
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.unit.dp
import dev.parthd.android.chat.ChatScreen
import dev.parthd.android.chat.ChatStatus
import dev.parthd.android.chat.TranscriptItem
import dev.parthd.android.ui.theme.FactoryTheme
import dev.parthd.protocol.AddUserMessageParams
import dev.parthd.protocol.DaemonMethods
import dev.parthd.protocol.ListAvailableSessionsParams
import dev.parthd.protocol.ListModelsParams
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.net.ServerSocket

/** The harness's own lanes, run against a real daemon with `scripts/live-lanes.sh run <port> '*LiveHarnessTest*'`. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w400dp-h900dp-xxhdpi")
class LiveHarnessTest {
    @get:Rule val compose = createComposeRule()

    private var opened: LiveDaemon? = null

    private fun live() = LiveDaemon().also { opened = it }

    @After
    fun tearDown() {
        opened?.close()
    }

    @Test
    fun connects() {
        val live = live()
        val models = runBlocking { live.connection.call(DaemonMethods.ListModels, ListModelsParams()).models }
        assertTrue("The daemon listed no models", models.isNotEmpty())
        println("LIVE models=${models.size} first=${models.first().id}")
        live.screenshot(compose, "harness-connect") {
            Lines(listOf("Ready on ${live.url}", "${models.size} models") + models.take(24).map { it.displayName?.value ?: it.id })
        }
    }

    @Test
    fun theModelCountMatchesARawList() {
        val live = live()
        val models = runBlocking { live.connection.call(DaemonMethods.ListModels, ListModelsParams()).models }
        val raw = live.raw("daemon.list_models").getValue("models").jsonArray
        println("LIVE models=${models.size} raw=${raw.size}")
        assertTrue("The daemon listed no models", raw.isNotEmpty())
        assertEquals(raw.size, models.size)
        live.screenshot(compose, "harness-models") {
            Lines(listOf("App ${models.size}, raw daemon.list_models ${raw.size}") + models.map { "${it.displayName}  ${it.id}" })
        }
    }

    @Test
    fun createsASessionInTheThrowawayFolder() {
        val live = live()
        val session = live.newSession()
        val cwd = live.rawLoadSession(session.sessionId)["cwd"]?.jsonPrimitive?.content
        println("LIVE session=${session.sessionId} cwd=$cwd")
        assertTrue(session.sessionId.isNotBlank())
        assertTrue(live.folder.path, live.folder.path.startsWith("/tmp/anDroid-live/"))
        assertEquals(live.folder.path, cwd)
        live.screenshot(compose, "harness-session") {
            Lines(listOf("Session ${session.sessionId}", "Folder $cwd", "Model ${session.settings.modelId}"))
        }
    }

    @Test
    fun theChatScreenShowsTheNewSessionPlaceholder() {
        val live = live()
        val chat = live.chat(live.newSession().sessionId)
        live.screenshot(compose, "harness-chat", prepare = { waitForText(PLACEHOLDER) }) {
            ChatScreen(chat, "Live harness", onBack = {})
        }
        compose.onNodeWithText(PLACEHOLDER, useUnmergedTree = true).assertExists()
    }

    @Test
    fun aMessageSentWithoutATurnShowsAfterLoadSession() {
        val live = live()
        val id = live.newSession().sessionId
        val text = "Recorded without a turn by the live harness"
        runBlocking { live.connection.call(DaemonMethods.AddUserMessage, AddUserMessageParams(id, text, skipAgentLoop = true)) }
        val messages = live.rawLoadSession(id).getValue("session").jsonObject.getValue("messages").jsonArray
        assertTrue(messages.toString(), messages.toString().contains(text))
        val chat = live.chat(id)
        live.screenshot(compose, "harness-send", prepare = { waitForText(text) }) {
            ChatScreen(chat, "Live harness", onBack = {})
        }
        assertTrue(chat.state.value.items.any { it is TranscriptItem.UserMessage && it.text == text })
    }

    @Test
    fun oneRealTurnSettlesWithAReply() {
        val live = live()
        val chat = live.chat(live.newSession().sessionId)
        var seconds = 0.0
        live.screenshot(compose, "harness-turn", prepare = {
            waitUntil(LOAD_MS) { chat.status.value == ChatStatus.Ready }
            onNode(hasSetTextAction()).performTextInput("Reply with only the word ok. Do not use tools.")
            val started = System.nanoTime()
            onNodeWithContentDescription("Send").performClick()
            waitUntil(TURN_MS) {
                val state = chat.state.value
                !state.working && state.items.any { it is TranscriptItem.AssistantText && it.text.isNotBlank() }
            }
            seconds = (System.nanoTime() - started) / 1e9
        }) {
            ChatScreen(chat, "Live harness", onBack = {})
        }
        val reply = chat.state.value.items.filterIsInstance<TranscriptItem.AssistantText>().last().text
        println("LIVE turn settled in %.1f s, reply=%s".format(seconds, reply))
        assertTrue("took $seconds s", seconds < 60)
    }

    @Test
    fun aRawCallSurfacesTheDaemonError() {
        val live = live()
        val failure = runCatching { live.raw("daemon.no_such_method") }.exceptionOrNull()
        println("LIVE unknown method failed with: ${failure?.message}")
        assertTrue("$failure", failure is IllegalStateException && failure.message.orEmpty().startsWith("daemon.no_such_method failed: "))
    }

    @Test
    fun closeArchivesItsSessionsAndDeletesItsFolder() {
        val (id, folder) = LiveDaemon().use { first ->
            val id = first.newSession("anDroid live harness close").sessionId
            // The daemon leaves a session with no messages out of list_available_sessions.
            runBlocking { first.connection.call(DaemonMethods.AddUserMessage, AddUserMessageParams(id, "Archived on close", skipAgentLoop = true)) }
            id to first.folder
        }
        assertFalse(folder.path, folder.exists())
        val live = live()
        val sessions = runBlocking {
            live.connection.call(DaemonMethods.ListAvailableSessions, ListAvailableSessionsParams(limit = 50, includeArchived = true)).sessions
        }
        val archivedAt = sessions.single { it.sessionId == id }.archivedAt
        println("LIVE closed session $id archivedAt=$archivedAt")
        assertNotNull("$id was not archived", archivedAt)
    }

    @Test
    fun aClosedPortFailsFast() {
        assumeTrue(liveConfigured)
        val port = ServerSocket(0).use { it.localPort }
        val started = System.nanoTime()
        val failure = runCatching { LiveDaemon(url = "ws://127.0.0.1:$port").close() }.exceptionOrNull()
        val seconds = (System.nanoTime() - started) / 1e9
        println("LIVE closed port $port failed in %.1f s: %s".format(seconds, failure?.message))
        assertTrue("$failure", failure is AssertionError && failure.message.orEmpty().startsWith("Could not connect"))
        assertTrue("took $seconds s", seconds < 15)
    }

    private fun ComposeContentTestRule.waitForText(text: String) = waitUntil(LOAD_MS) {
        onAllNodes(hasText(text), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
    }

    private companion object {
        const val PLACEHOLDER = "What would you like to work on?"
        const val LOAD_MS = 20_000L

        // The turn's own budget is 60 s; the margin lets the assertion report how long it took.
        const val TURN_MS = 90_000L
    }
}

@Composable
private fun Lines(lines: List<String>) {
    val colors = FactoryTheme.colors
    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        lines.forEach { BasicText(it, style = FactoryTheme.type.ui.copy(color = colors.textPrimary)) }
    }
}
