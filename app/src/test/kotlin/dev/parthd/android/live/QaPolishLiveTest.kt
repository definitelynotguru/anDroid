package dev.parthd.android.live

import dev.parthd.android.MachineId

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.dp
import dev.parthd.android.chat.ChatScreen
import dev.parthd.android.chat.ChatStatus
import dev.parthd.android.chat.ComposerPicker
import dev.parthd.android.chat.PickerContent
import dev.parthd.android.chat.multiplierText
import dev.parthd.android.missions.MISSION_TAG
import dev.parthd.android.missions.MODE_MISSION
import dev.parthd.android.missions.MissionControls
import dev.parthd.android.missions.MissionScreen
import dev.parthd.android.missions.ROLE_ORCHESTRATOR
import dev.parthd.android.missions.missionRows
import dev.parthd.protocol.AddUserMessageParams
import dev.parthd.protocol.ArchiveSessionParams
import dev.parthd.protocol.DaemonMethods
import dev.parthd.protocol.InitializeSessionParams
import dev.parthd.protocol.ListAvailableSessionsParams
import dev.parthd.protocol.ListModelsParams
import dev.parthd.protocol.SessionSettings
import dev.parthd.protocol.SessionTag
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.UUID

/** The QA polish lanes that depend on what the daemon answers, run with `scripts/live-lanes.sh run <port> '*QaPolishLiveTest*'`. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w400dp-h800dp-xxhdpi")
class QaPolishLiveTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private var opened: LiveDaemon? = null
    private val cleanups = mutableListOf<() -> Unit>()

    private fun live() = LiveDaemon().also { opened = it }

    @After
    fun tearDown() {
        val failures = cleanups.asReversed().mapNotNull { runCatching(it).exceptionOrNull()?.message }
        opened?.close()
        if (failures.isNotEmpty()) throw AssertionError("lane cleanup failed: $failures")
    }

    private fun initialize(live: LiveDaemon, params: InitializeSessionParams): String {
        val id = checkNotNull(params.sessionId)
        cleanups += {
            runBlocking { live.connection.call(DaemonMethods.ArchiveSession, ArchiveSessionParams(id, force = true)) }
            println("LIVE archived $id")
        }
        runBlocking { live.connection.call(DaemonMethods.InitializeSession, params) }
        return id
    }

    @Test
    fun aNewMissionsHeaderShowsTheTypedNameWhileItsRowIsUntitled() {
        val live = live()
        val id = UUID.randomUUID().toString()
        initialize(
            live,
            InitializeSessionParams(
                cwd = live.folder.path,
                token = KEY,
                sessionId = id,
                autonomyLevel = "off",
                interactionMode = MODE_MISSION,
                modelId = LIVE_MODEL,
                reasoningEffort = "off",
                title = TYPED,
                decompSessionType = ROLE_ORCHESTRATOR,
                tags = listOf(SessionTag(MISSION_TAG, mapOf("role" to ROLE_ORCHESTRATOR, "missionId" to id))),
            ),
        )
        // The goal is recorded without a turn, so the session lists as a mission without running one.
        runBlocking { live.connection.call(DaemonMethods.AddUserMessage, AddUserMessageParams(id, "Build a stopwatch", skipAgentLoop = true)) }
        val loadTitle = live.rawLoadSession(id)["session"]?.jsonObject?.get("title")?.jsonPrimitive?.content
        val sessions = runBlocking { live.connection.call(DaemonMethods.ListAvailableSessions, ListAvailableSessionsParams(limit = 50)).sessions }
        val listed = missionRows(MachineId(LIVE_MACHINE), "Live", sessions).single { it.sessionId == id }
        val raw = sessions.single { it.sessionId == id }
        println("LIVE load_session title=$loadTitle listed title=${listed.title} session title=${raw.title} mission title=${raw.mission?.title}")
        val chat = live.chat(id)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO).also { scope -> cleanups += { scope.cancel() } }
        val controls = MissionControls(MachineId(LIVE_MACHINE), id, live.connections, scope)
        live.screenshot(compose, "qa-c-live-mission-header", prepare = {
            waitUntil(LOAD_MS) { chat.status.value == ChatStatus.Ready && chat.state.value.title != null }
            waitForIdle()
        }) {
            Box(Modifier.size(400.dp, 800.dp)) { MissionScreen(chat, listed, null, { null }, {}, {}, controls) }
        }
        assertEquals(TYPED, loadTitle)
        compose.onNodeWithText(TYPED).assertIsDisplayed()
    }

    @Test
    fun anUntitledSessionWithNoMessagesShowsItsFolderName() {
        val live = live()
        val id = initialize(
            live,
            InitializeSessionParams(cwd = live.folder.path, token = KEY, sessionId = UUID.randomUUID().toString(), autonomyLevel = "off", modelId = LIVE_MODEL, reasoningEffort = "off"),
        )
        val load = live.rawLoadSession(id)
        println("LIVE untitled load_session title=${load["session"]?.jsonObject?.get("title")} cwd=${load["cwd"]}")
        val chat = live.chat(id)
        live.screenshot(compose, "qa-c-live-empty-session", prepare = {
            waitUntil(LOAD_MS) { chat.status.value == ChatStatus.Ready && chat.state.value.settings != null }
            waitForIdle()
        }) {
            ChatScreen(chat, null, onBack = {})
        }
        compose.onNodeWithText(live.folder.name).assertIsDisplayed()
        assertEquals(0, compose.onAllNodesWithText("Generating title...").fetchSemanticsNodes().size)
    }

    @Test
    fun everyCustomModelWithoutAMultiplierShowsTheCustomTag() {
        val live = live()
        val models = runBlocking { live.connection.call(DaemonMethods.ListModels, ListModelsParams()).models }.filter { !it.disabled }
        val tagged = models.filter { it.isCustom && multiplierText(it) == null }
        println("LIVE custom models without a multiplier: ${tagged.map { it.id }}")
        assertTrue("The daemon listed no custom model, so the lane proves nothing", tagged.isNotEmpty())
        val current = models.first { !it.isCustom }
        live.screenshot(compose, "qa-c-live-custom-tag") {
            Column {
                PickerContent(ComposerPicker.Model, SessionSettings(current.id, "high"), models, emptyList(), emptyList(), {}, {}, {})
            }
        }
        compose.onNodeWithText("Custom models").assertExists()
        assertEquals(tagged.size, compose.onAllNodes(hasText("Custom"), useUnmergedTree = true).fetchSemanticsNodes().size)
    }

    private companion object {
        val KEY: String = System.getenv("FACTORY_API_KEY").orEmpty()
        const val TYPED = "Stopwatch test"
        const val LOAD_MS = 20_000L
    }
}
