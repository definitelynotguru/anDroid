package dev.parthd.android.live

import dev.parthd.android.MachineId
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.test.core.app.ApplicationProvider
import dev.parthd.android.chat.ChatScreen
import dev.parthd.android.chat.ChatSessions
import dev.parthd.android.chat.ChatStatus
import dev.parthd.android.chat.MODE_NORMAL
import dev.parthd.android.chat.NewSessionScreen
import dev.parthd.android.chat.SessionDefaults
import dev.parthd.android.chat.onNewSession
import dev.parthd.android.machines.ConnectionMode
import dev.parthd.android.machines.Kind
import dev.parthd.android.machines.Machine
import dev.parthd.android.machines.MachineStatus
import dev.parthd.android.machines.MachineUi
import dev.parthd.android.screens.saveShot
import dev.parthd.android.SessionKey
import dev.parthd.android.ui.theme.FactoryTheme
import dev.parthd.protocol.ArchiveSessionParams
import dev.parthd.protocol.DaemonMethods
import dev.parthd.protocol.ModelInfo
import dev.parthd.protocol.NonBlankString
import dev.parthd.protocol.SessionSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import ru.noties.jlatexmath.JLatexMathAndroid

/** A new session's first message against a real daemon: `scripts/live-lanes.sh run <port> '*FirstTurnLiveTest*'`. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w411dp-h914dp-xxhdpi")
class FirstTurnLiveTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun lane01BackBeforeTheSessionLoadsGivesExactlyOneUserMessageInTheDaemonSession() = LiveDaemon().use { live ->
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val chats = ChatSessions(scope, live.connections, live.credentials, live.broker)
        val settings = SessionSettings(LIVE_MODEL, "off", interactionMode = MODE_NORMAL, autonomyLevel = "off")
        val defaults = SessionDefaults(settings, listOf(ModelInfo(LIVE_MODEL, NonBlankString("Haiku"))))
        val machine = MachineUi(Machine(MachineId(LIVE_MACHINE), "Live", Kind.BYOM, "", "", listOf(live.folder.path), null, ConnectionMode.RELAY), MachineStatus.Online)
        var made: SessionKey? = null
        var loadedAtBack: ChatStatus? = null
        var reopened by mutableStateOf<SessionKey?>(null)
        try {
            // As the app lands a new session, except that Back closes its chat at once, before the session can load.
            scope.launch {
                chats.created.filterNotNull().collect { key ->
                    chats.acknowledge(key)
                    loadedAtBack = chats.open(key.machineId.value, key.sessionId).status.value
                    chats.close(key.machineId.value, key.sessionId)
                    made = key
                }
            }
            JLatexMathAndroid.init(ApplicationProvider.getApplicationContext())
            compose.setContent {
                val turns by chats.turns.collectAsState()
                FactoryTheme {
                    val key = reopened
                    if (key == null) {
                        NewSessionScreen(listOf(machine), { it.machine.repoDirs }, { defaults }, {}, turns.onNewSession(), { m, cwd, s, msg, r -> chats.create(m.value, cwd, s, msg, r) })
                    } else {
                        ChatScreen(remember(key) { chats.open(key.machineId.value, key.sessionId) }, "First turn", onBack = {})
                    }
                }
            }
            compose.onAllNodes(hasSetTextAction())[0].performTextInput(PROMPT)
            compose.onNode(hasContentDescription("Send")).performClick()
            compose.waitForIdle()
            val attempt = chats.turns.value.single().attempt
            compose.waitUntil(LOAD_MS) { made != null }
            val key = checkNotNull(made)
            println("LIVE first turn session=${key.sessionId} status at Back=$loadedAtBack")
            compose.waitUntil(LOAD_MS) { chats.turns.value.isEmpty() }
            settle(live, key.sessionId)

            val users = messages(live, key.sessionId).filter { it.text("role") == "user" && userText(it) != null }
            println("LIVE first turn user messages=${users.map { it.text("id") to userText(it) }} attempt=$attempt")
            assertEquals("one user message, the prompt", listOf(PROMPT), users.map(::userText))
            assertEquals("the daemon keeps the try's id, so a restart can ask for it", attempt, users.single().text("id"))

            reopened = key
            compose.waitUntil(LOAD_MS) { chats.open(key.machineId.value, key.sessionId).status.value == ChatStatus.Ready }
            compose.waitForIdle()
            compose.saveShot("first-turn-back-before-load", live.shots)
            val draft = compose.onAllNodes(hasSetTextAction())[0].fetchSemanticsNode().config[SemanticsProperties.EditableText].text
            assertEquals("the reopened session's composer is empty", "", draft)
        } finally {
            made?.let { runBlocking { runCatching { live.connection.call(DaemonMethods.ArchiveSession, ArchiveSessionParams(it.sessionId, force = true), LiveDaemon.CALL_TIMEOUT) } } }
            scope.cancel()
        }
    }

    /** [LiveDaemon.rawLoadSession], retried because an idle daemon's authenticate can fail on its own API call. */
    private fun load(live: LiveDaemon, id: String): JsonObject {
        repeat(RAW_ATTEMPTS - 1) {
            val result = runCatching { live.rawLoadSession(id) }
            result.getOrNull()?.let { return it }
            val failure = result.exceptionOrNull()!!
            if (failure.message?.startsWith("daemon.authenticate failed") != true) throw failure
            Thread.sleep(1_000)
        }
        return live.rawLoadSession(id)
    }

    private fun messages(live: LiveDaemon, id: String): List<JsonObject> =
        load(live, id).getValue("session").jsonObject.getValue("messages").jsonArray.map { it.jsonObject }

    /** What a person typed into [message], without the reminders the daemon adds as user messages. */
    private fun userText(message: JsonObject): String? = message["content"]?.jsonArray.orEmpty()
        .map { it.jsonObject }
        .filter { it.text("type") == "text" }
        .mapNotNull { it.text("text") }
        .filterNot { it.startsWith("<system-reminder>") }
        .joinToString("\n")
        .ifEmpty { null }

    /** Waits until the last stored message is the droid's and the session is idle, so a second send would have landed. */
    private fun settle(live: LiveDaemon, id: String) {
        val deadline = System.nanoTime() + TURN_MS * 1_000_000
        while (System.nanoTime() < deadline) {
            val load = load(live, id)
            val running = load["isAgentLoopInProgress"]?.jsonPrimitive?.booleanOrNull == true
            val last = load.getValue("session").jsonObject.getValue("messages").jsonArray.lastOrNull()?.jsonObject
            if (last?.text("role") == "assistant" && !running) return
            Thread.sleep(1_000)
        }
        error("Session $id did not settle within $TURN_MS ms")
    }

    private fun JsonObject.text(name: String) = (this[name] as? JsonPrimitive)?.contentOrNull

    private companion object {
        const val PROMPT = "Reply with exactly the word pong."
        const val LOAD_MS = 60_000L
        const val TURN_MS = 180_000L
        const val RAW_ATTEMPTS = 3
    }
}
