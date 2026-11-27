package dev.parthd.android.live

import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.ComposeContentTestRule
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import dev.parthd.android.chat.ChatSessions
import dev.parthd.android.chat.MODE_SPEC
import dev.parthd.android.chat.NewSessionScreen
import dev.parthd.android.chat.syntheticCredentials
import dev.parthd.android.home.Account
import dev.parthd.android.machines.ConnectionMode
import dev.parthd.android.machines.Kind
import dev.parthd.android.machines.Machine
import dev.parthd.android.machines.MachineStatus
import dev.parthd.android.machines.MachineUi
import dev.parthd.android.screens.saveShot
import dev.parthd.android.settings.DefaultField
import dev.parthd.android.settings.DefaultsWrite
import dev.parthd.android.settings.GeneralScreen
import dev.parthd.android.settings.MachineDefaults
import dev.parthd.android.settings.Refusal
import dev.parthd.android.settings.SessionDefaultsEditor
import dev.parthd.android.ui.theme.FactoryTheme
import dev.parthd.protocol.ArchiveSessionParams
import dev.parthd.protocol.DaemonMethods
import dev.parthd.protocol.InitializeSessionParams
import dev.parthd.protocol.InitializeSessionResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Settings' General against a real daemon: it shows the daemon's own session defaults, a pick there is what the daemon then
 * reads back, and a pick the daemon refuses leaves its value on screen with the reason. Every default a lane changes is put
 * back before its assertions run.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w412dp-h915dp-xxhdpi")
class SettingsLiveTest {
    @get:Rule val compose = createComposeRule()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var opened: LiveDaemon? = null
    private val restores = mutableListOf<() -> Unit>()

    @After
    fun tearDown() {
        try {
            restores.asReversed().forEach { it() }
        } finally {
            scope.cancel()
            opened?.close()
        }
    }

    private val machine = MachineUi(Machine(LIVE_MACHINE, "Live box", Kind.BYOM, "", "", emptyList(), null, ConnectionMode.RELAY), MachineStatus.Online)

    private fun daemonDefaults(live: LiveDaemon): JsonObject = live.raw("daemon.get_default_settings")

    /** Puts [field] back to [value] through the daemon itself, so a failed lane still leaves the defaults as it found them. */
    private fun restore(live: LiveDaemon, field: String, value: String) {
        restores += { live.raw("daemon.update_session_defaults", buildJsonObject { put(field, value) }) }
    }

    private fun show(live: LiveDaemon, name: String, prepare: ComposeContentTestRule.() -> Unit = {}): SessionDefaultsEditor {
        val editor = SessionDefaultsEditor(scope, live.connections, syntheticCredentials)
        live.screenshot(compose, name, prepare = {
            waitUntil(LOAD_MS) { editor.state.value[LIVE_MACHINE] is MachineDefaults.Loaded }
            waitForIdle()
            prepare()
        }) {
            val defaults by editor.state.collectAsState()
            GeneralScreen(Account("Live lane"), listOf(machine), setOf(LIVE_MACHINE), defaults, editor::load, editor::write, onBack = {})
        }
        return editor
    }

    private fun loaded(editor: SessionDefaultsEditor) = editor.state.value[LIVE_MACHINE] as MachineDefaults.Loaded

    @Test
    fun generalShowsTheDaemonsOwnDefaults() {
        val live = LiveDaemon().also { opened = it }
        val wire = daemonDefaults(live)
        val editor = show(live, "settings-general-live")
        val shown = loaded(editor).settings
        println("LIVE settings defaults wire=${wire.filterKeys { it in FIELDS }} shown=${listOf(shown.modelId, shown.reasoningEffort, shown.autonomyLevel)}")
        assertEquals(wire["modelId"]?.jsonPrimitive?.content, shown.modelId)
        assertEquals(wire["reasoningEffort"]?.jsonPrimitive?.content, shown.reasoningEffort)
        assertEquals(wire["autonomyLevel"]?.jsonPrimitive?.content, shown.autonomyLevel)
        compose.onNode(hasText("Default autonomy level") and hasText(LEVELS.getValue(shown.autonomyLevel!!))).assertExists()
    }

    @Test
    fun aPickedAutonomyLevelIsWhatTheDaemonReadsBack() {
        val live = LiveDaemon().also { opened = it }
        val before = daemonDefaults(live)["autonomyLevel"]!!.jsonPrimitive.content
        restore(live, "autonomyLevel", before)
        val editor = show(live, "settings-general-live-before-pick")
        // A level whose label no row shows yet, so the sheet's option is the only node with it.
        val target = LEVELS.keys.first { it != before && compose.onAllNodesWithText(LEVELS.getValue(it)).fetchSemanticsNodes().isEmpty() }
        compose.onNode(hasText("Default autonomy level") and hasText(LEVELS.getValue(before))).performClick()
        compose.waitUntil(LOAD_MS) { compose.onAllNodesWithText(LEVELS.getValue(target)).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText(LEVELS.getValue(target)).performClick()
        compose.waitUntil(LOAD_MS) { loaded(editor).let { it.saving == null && it.settings.autonomyLevel == target } }
        compose.waitForIdle()
        compose.saveShot("settings-general-live-after-pick", live.shots)
        val after = daemonDefaults(live)["autonomyLevel"]!!.jsonPrimitive.content
        println("LIVE settings autonomy before=$before picked=$target daemon=$after")
        assertEquals(target, after)
        assertNull(loaded(editor).refused)
        compose.onNode(hasText("Default autonomy level") and hasText(LEVELS.getValue(target))).assertExists()
    }

    @Test
    fun aModelTheDaemonRefusesLeavesItsModelOnScreenWithTheReason() {
        val live = LiveDaemon().also { opened = it }
        val before = daemonDefaults(live)["modelId"]!!.jsonPrimitive.content
        restore(live, "modelId", before)
        val editor = show(live, "settings-general-live-before-refusal")
        editor.write(loaded(editor).source, DefaultsWrite(DefaultField.Model, "anDroid-no-such-model"))
        compose.waitUntil(LOAD_MS) { loaded(editor).refused != null }
        compose.waitForIdle()
        compose.saveShot("settings-general-live-refused", live.shots)
        val refused = loaded(editor).refused as Refusal.Refused
        println("LIVE settings refusal field=${refused.field} message=${refused.message} shownModel=${loaded(editor).settings.modelId}")
        assertEquals(DefaultField.Model, refused.field)
        assertEquals(before, loaded(editor).settings.modelId)
        assertEquals(before, daemonDefaults(live)["modelId"]!!.jsonPrimitive.content)
        compose.onNode(hasText("Couldn't save the default model.", substring = true)).assertExists()
    }

    @Test
    fun aDefaultChangedInSettingsReachesTheNextNewSession() {
        val live = LiveDaemon().also { opened = it }
        val before = daemonDefaults(live)["autonomyLevel"]!!.jsonPrimitive.content
        restore(live, "autonomyLevel", before)
        val liveBox = MachineUi(Machine(LIVE_MACHINE, "Live box", Kind.BYOM, "", "", listOf(live.folder.path), null, ConnectionMode.RELAY), MachineStatus.Online)
        val chats = ChatSessions(scope, live.connections, live.credentials, live.broker)
        val editor = SessionDefaultsEditor(scope, live.connections, syntheticCredentials)
        var inSettings by mutableStateOf(false)
        var started: InitializeSessionResult? = null
        compose.setContent {
            val saved = rememberSaveableStateHolder()
            val chatDefaults by chats.defaults.collectAsState()
            val editorDefaults by editor.state.collectAsState()
            FactoryTheme(dark = true) {
                if (!inSettings) {
                    saved.SaveableStateProvider("new session") {
                        NewSessionScreen(
                            machines = listOf(liveBox),
                            folders = { it.machine.repoDirs },
                            defaults = { chatDefaults[it] },
                            onLoadDefaults = chats::loadDefaults,
                            turn = null,
                            onStart = { _, cwd, settings, _, _ ->
                                val result = runBlocking {
                                    val token = live.credentials.freshCredential(forceRefresh = false)!!.bearer
                                    live.connection.call(
                                        DaemonMethods.InitializeSession,
                                        InitializeSessionParams(
                                            cwd = cwd,
                                            token = token,
                                            autonomyLevel = settings?.autonomyLevel,
                                            interactionMode = settings?.interactionMode,
                                            modelId = settings?.modelId?.ifEmpty { null },
                                            reasoningEffort = settings?.reasoningEffort?.ifEmpty { null },
                                        ),
                                        LiveDaemon.CALL_TIMEOUT,
                                    )
                                }
                                restores += {
                                    runBlocking {
                                        runCatching { live.connection.call(DaemonMethods.ArchiveSession, ArchiveSessionParams(result.sessionId, force = true), LiveDaemon.CALL_TIMEOUT) }
                                    }
                                }
                                started = result
                                true
                            },
                        )
                    }
                } else {
                    GeneralScreen(Account("Live lane"), listOf(liveBox), setOf(LIVE_MACHINE), editorDefaults, editor::load, editor::write, onBack = { inSettings = false })
                }
            }
        }
        compose.waitUntil(LOAD_MS) { chats.defaults.value[LIVE_MACHINE] != null }
        compose.waitForIdle()
        compose.onNodeWithText("Normal Mode").performClick()
        compose.onNodeWithText("Spec Mode").performClick()
        compose.waitForIdle()

        inSettings = true
        compose.waitForIdle()
        compose.waitUntil(LOAD_MS) { editor.state.value[LIVE_MACHINE] is MachineDefaults.Loaded }
        compose.waitForIdle()
        val target = LEVELS.keys.first { it != before && compose.onAllNodesWithText(LEVELS.getValue(it)).fetchSemanticsNodes().isEmpty() }
        compose.onNode(hasText("Default autonomy level") and hasText(LEVELS.getValue(before))).performClick()
        compose.waitUntil(LOAD_MS) { compose.onAllNodesWithText(LEVELS.getValue(target)).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText(LEVELS.getValue(target)).performClick()
        compose.waitUntil(LOAD_MS) { loaded(editor).let { it.saving == null && it.settings.autonomyLevel == target } }

        inSettings = false
        compose.waitForIdle()
        compose.waitUntil(LOAD_MS) { chats.defaults.value[LIVE_MACHINE]?.settings?.autonomyLevel == target }
        compose.waitForIdle()
        compose.saveShot("settings-new-session-live", live.shots)
        compose.onAllNodes(hasSetTextAction())[0].performTextInput("Check changed default")
        compose.onNode(hasContentDescription("Send")).performClick()
        compose.waitForIdle()

        val result = checkNotNull(started) { "New session did not initialize a session" }
        println("LIVE settings->new session autonomy before=$before target=$target started=${result.settings.autonomyLevel} mode=${result.settings.interactionMode}")
        assertEquals(target, result.settings.autonomyLevel)
        assertEquals(MODE_SPEC, result.settings.interactionMode)
    }

    private companion object {
        const val LOAD_MS = 30_000L
        val FIELDS = setOf("modelId", "reasoningEffort", "autonomyLevel")
        val LEVELS = mapOf("off" to "Off", "low" to "Low", "medium" to "Medium", "high" to "High")
    }
}
