package dev.parthd.android.settings

import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import dev.parthd.android.chat.ApprovalsBroker
import dev.parthd.android.chat.DaemonHarness
import dev.parthd.android.chat.ScriptedDaemon
import dev.parthd.android.home.Account
import dev.parthd.android.machines.ConnectionMode
import dev.parthd.android.machines.Kind
import dev.parthd.android.machines.Machine
import dev.parthd.android.machines.MachineStatus
import dev.parthd.android.machines.MachineUi
import dev.parthd.android.ui.theme.FactoryTheme
import dev.parthd.protocol.DaemonConnection
import dev.parthd.protocol.DefaultSettings
import dev.parthd.protocol.DefaultsManagement
import dev.parthd.protocol.Managed
import dev.parthd.protocol.ModelInfo
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicReference
import kotlinx.serialization.json.jsonPrimitive

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w400dp-h900dp-xxhdpi")
class GeneralScreenTest {
    @get:Rule val compose = createComposeRule()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val daemons = DaemonHarness(ApprovalsBroker())

    @After
    fun tearDown() {
        scope.cancel()
        daemons.close()
    }

    private fun machine(id: String, name: String, status: MachineStatus = MachineStatus.Online) =
        MachineUi(Machine(id, name, Kind.BYOM, "", "", emptyList(), null, ConnectionMode.RELAY), status)

    private val boxA = machine("a", "Box A")
    private val boxB = machine("b", "Box B")

    private fun showEditor(connections: Map<String, DaemonConnection>, machines: List<MachineUi> = listOf(boxA, boxB)): SessionDefaultsEditor {
        val editor = SessionDefaultsEditor(scope, MutableStateFlow(connections))
        compose.setContent {
            val defaults by editor.state.collectAsState()
            FactoryTheme(dark = true) {
                GeneralScreen(
                    account = Account("ada@example.com"),
                    machines = machines,
                    online = connections.keys,
                    defaults = defaults,
                    onLoad = editor::load,
                    onWrite = editor::write,
                    onBack = {},
                )
            }
        }
        return editor
    }

    /** One default's row, which reads its label and its value. */
    private fun row(label: String, value: String): SemanticsNodeInteraction = compose.onNode(hasText(label) and hasText(value))

    private fun waitForRow(label: String, value: String) = compose.waitUntil(5_000) {
        compose.onAllNodes(hasText(label) and hasText(value)).fetchSemanticsNodes().isNotEmpty()
    }

    private fun waitForText(text: String) = compose.waitUntil(5_000) { compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() }

    @Test
    fun generalShowsTheAccountAndEachComputersOwnDefaults() {
        val a = ScriptedDaemon("[]")
        val b = ScriptedDaemon("[]", defaultSettings = """{"modelId":"m3","reasoningEffort":"low","autonomyLevel":"off","availableAutonomyLevels":["off","low","medium","high"]}""")
        showEditor(mapOf("a" to runBlocking { daemons.connect(a) }, "b" to runBlocking { daemons.connect(b) }))
        compose.onNodeWithText("Your account").assertIsDisplayed()
        compose.onNodeWithText("ada@example.com").assertIsDisplayed()
        waitForRow("Default model", "Model One")
        row("Default reasoning level", "High").assertIsDisplayed()
        row("Default autonomy level", "High").assertIsDisplayed()

        compose.onNodeWithText("Box B").performClick()
        waitForRow("Default model", "Model Three")
        row("Default reasoning level", "Low").assertIsDisplayed()
        row("Default autonomy level", "Off").assertIsDisplayed()
        assertEquals(1, a.calls.count { it.first == "daemon.get_default_settings" })
        assertEquals(1, b.calls.count { it.first == "daemon.get_default_settings" })
    }

    @Test
    fun aRefusedWriteShowsThePickWhileItIsOutThenRevertsTheRowAndSaysWhy() {
        val held = CountDownLatch(1)
        val daemon = ScriptedDaemon(
            "[]",
            errors = mapOf("daemon.update_session_defaults" to """{"code":-32602,"message":"Invalid session defaults request."}"""),
        )
        daemon.deferUntil = { method, _ -> held.takeIf { method == "daemon.update_session_defaults" } }
        showEditor(mapOf("a" to runBlocking { daemons.connect(daemon) }), listOf(boxA))
        waitForRow("Default autonomy level", "High")

        row("Default autonomy level", "High").performClick()
        compose.onNodeWithText("Low").performClick()
        waitForRow("Default autonomy level", "Low")
        held.countDown()

        waitForText("Couldn't save the default autonomy level. Invalid session defaults request.")
        row("Default autonomy level", "High").assertIsDisplayed()
        compose.onAllNodes(hasText("Default autonomy level") and hasText("Low")).assertCountEquals(0)
        val write = daemon.calls.single { it.first == "daemon.update_session_defaults" }.second
        assertEquals("""{"autonomyLevel":"low"}""", write.toString())
    }

    @Test
    fun anAcceptedWriteShowsTheDefaultsTheDaemonAnswersWith() {
        val daemon = ScriptedDaemon("[]")
        daemon.answerFor = { method, _ ->
            """{"success":true,"defaults":{"modelId":"m1","reasoningEffort":"medium","autonomyLevel":"high","availableAutonomyLevels":["off","low","medium","high"]}}"""
                .takeIf { method == "daemon.update_session_defaults" }
        }
        showEditor(mapOf("a" to runBlocking { daemons.connect(daemon) }), listOf(boxA))
        waitForRow("Default reasoning level", "High")

        row("Default reasoning level", "High").performClick()
        compose.onNodeWithText("Medium").performClick()

        waitForRow("Default reasoning level", "Medium")
        compose.onAllNodesWithText("Couldn't save", substring = true).assertCountEquals(0)
        assertEquals("""{"reasoningEffort":"medium"}""", daemon.calls.single { it.first == "daemon.update_session_defaults" }.second.toString())
    }

    @Test
    fun aFailedReadShowsItsReasonAndRetryReadsAgain() {
        val daemon = ScriptedDaemon("[]", failing = setOf("daemon.get_default_settings"))
        showEditor(mapOf("a" to runBlocking { daemons.connect(daemon) }), listOf(boxA))
        waitForText("daemon.get_default_settings refused")
        daemon.failing = emptySet()
        compose.onNodeWithText("Retry").performClick()
        waitForRow("Default model", "Model One")
    }

    private val models = listOf(ModelInfo("m1", "Model One", supportedReasoningEfforts = listOf("low", "medium", "high")))
    private val read = DefaultSettings(modelId = "m1", reasoningEffort = "high", autonomyLevel = "high", availableAutonomyLevels = listOf("off", "low", "medium", "high"))

    @Test
    fun anOfflineComputerShowsItsLastDefaultsReadOnlyAndOneNeverReadShowsTheLineAlone() {
        val loads = mutableListOf<String>()
        val writes = mutableListOf<DefaultsWrite>()
        compose.setContent {
            FactoryTheme(dark = true) {
                GeneralScreen(
                    account = Account("ada@example.com"),
                    machines = listOf(machine("a", "Box A", MachineStatus.Offline), machine("b", "Box B", MachineStatus.Offline)),
                    online = emptySet(),
                    defaults = mapOf("a" to MachineDefaults.Loaded(read, models)),
                    onLoad = { loads += it },
                    onWrite = { _, write -> writes += write },
                    onBack = {},
                )
            }
        }
        compose.onNodeWithText("Box A is offline. Its defaults can be changed once it reconnects.").assertIsDisplayed()
        row("Default model", "Model One").assertHasNoClickAction()
        row("Default reasoning level", "High").assertHasNoClickAction()
        row("Default autonomy level", "High").assertHasNoClickAction()

        compose.onNodeWithText("Box B").performClick()
        compose.onNodeWithText("Box B is offline. Its defaults can be changed once it reconnects.").assertIsDisplayed()
        compose.onAllNodesWithText("Default model").assertCountEquals(0)
        assertEquals(emptyList<String>(), loads)
        assertEquals(emptyList<DefaultsWrite>(), writes)
    }

    @Test
    fun aDefaultTheOrganizationSetsShowsItsValueAndDoesNotOpen() {
        val managed = read.copy(management = DefaultsManagement(autonomyLevel = Managed(disabled = true, source = "org")))
        compose.setContent {
            FactoryTheme(dark = true) {
                GeneralScreen(
                    account = Account("ada@example.com"),
                    machines = listOf(boxA),
                    online = setOf("a"),
                    defaults = mapOf("a" to MachineDefaults.Loaded(managed, models)),
                    onLoad = {},
                    onWrite = { _, _ -> },
                    onBack = {},
                )
            }
        }
        row("Default autonomy level", "High").assertHasNoClickAction()
        row("Default autonomy level", "Set by your organization").assertIsDisplayed()
        row("Default reasoning level", "High").performClick()
        compose.onNodeWithText("Medium").assertIsDisplayed()
    }

    @Test
    fun aPickerOpenForTheShownComputerClosesWhenAnotherComputerTakesItsPlace() {
        var online by mutableStateOf(setOf("a", "b"))
        val writes = mutableListOf<Pair<String, DefaultsWrite>>()
        compose.setContent {
            FactoryTheme(dark = true) {
                GeneralScreen(
                    account = Account("ada@example.com"),
                    machines = listOf(boxA, boxB),
                    online = online,
                    defaults = mapOf("a" to MachineDefaults.Loaded(read, models), "b" to MachineDefaults.Loaded(read, models)),
                    onLoad = {},
                    onWrite = { id, write -> writes += id to write },
                    onBack = {},
                )
            }
        }
        row("Default autonomy level", "High").performClick()
        compose.onNodeWithText("Low").assertIsDisplayed()

        online = setOf("b")
        compose.waitForIdle()
        compose.onAllNodesWithText("Low").assertCountEquals(0)
        assertEquals(emptyList<Pair<String, DefaultsWrite>>(), writes)
    }

    /** A daemon with Opus 5.5 and its legacy Opus 5, which keeps the default model and the acknowledged legacy models it is sent. */
    private fun legacyDaemon(): ScriptedDaemon {
        val model = AtomicReference("claude-opus-5-5")
        val kept = AtomicReference(emptyList<String>())
        fun defaults() = """{"modelId":"${model.get()}","reasoningEffort":"high","autonomyLevel":"high","availableAutonomyLevels":["off","low","medium","high"],""" +
            """"legacyModelOverrides":[${kept.get().joinToString { "\"$it\"" }}]}"""
        return ScriptedDaemon("[]").apply {
            answerFor = { method, params ->
                when (method) {
                    "daemon.list_models" ->
                        """{"models":[{"id":"claude-opus-5-5","displayName":"Opus 5.5","shortDisplayName":"Opus 5.5","modelProvider":"anthropic","tokenMultiplier":1.6},""" +
                            """{"id":"claude-opus-5","displayName":"Opus 5","shortDisplayName":"Opus 5","modelProvider":"anthropic","tokenMultiplier":2.0}]}"""
                    "daemon.get_default_settings" -> defaults()
                    "daemon.update_session_defaults" -> {
                        params["acknowledgeLegacyModelId"]?.let { id -> kept.updateAndGet { it + id.jsonPrimitive.content } }
                        params["modelId"]?.let { model.set(it.jsonPrimitive.content) }
                        """{"success":true,"defaults":${defaults()}}"""
                    }
                    else -> null
                }
            }
        }
    }

    /** Waits for the daemon's answer, not the pick, which the row shows while it is out. */
    private fun waitForSavedModel(editor: SessionDefaultsEditor, modelId: String) = compose.waitUntil(5_000) {
        (editor.state.value["a"] as? MachineDefaults.Loaded)?.let { it.saving == null && it.settings.modelId == modelId } == true
    }

    private fun keepOpus5() {
        compose.onNodeWithText("Show legacy models (1)").performClick()
        compose.onNodeWithText("Opus 5").performClick()
        compose.onNodeWithText("Keep using legacy").performClick()
    }

    @Test
    fun keepingALegacyDefaultModelAcknowledgesItSoPickingItAgainDoesNotAsk() {
        val daemon = legacyDaemon()
        val editor = showEditor(mapOf("a" to runBlocking { daemons.connect(daemon) }), listOf(boxA))
        waitForSavedModel(editor, "claude-opus-5-5")

        row("Default model", "Opus 5.5").performClick()
        keepOpus5()
        waitForSavedModel(editor, "claude-opus-5")
        assertEquals(
            listOf("""{"acknowledgeLegacyModelId":"claude-opus-5"}""", """{"modelId":"claude-opus-5"}"""),
            daemon.calls.filter { it.first == "daemon.update_session_defaults" }.map { it.second.toString() },
        )

        row("Default model", "Opus 5").performClick()
        compose.onNodeWithText("Opus 5.5").performClick()
        waitForSavedModel(editor, "claude-opus-5-5")
        row("Default model", "Opus 5.5").performClick()
        compose.onNodeWithText("Show legacy models (1)").performClick()
        compose.onNodeWithText("Opus 5").performClick()
        waitForSavedModel(editor, "claude-opus-5")
        compose.onAllNodesWithText("Keep using legacy").assertCountEquals(0)
        assertEquals(1, daemon.calls.count { it.first == "daemon.update_session_defaults" && "acknowledgeLegacyModelId" in it.second })
    }

    @Test
    fun aLegacyModelTheDaemonWillNotAcknowledgeIsStillSaved() {
        val daemon = legacyDaemon()
        daemon.errors = mapOf("daemon.update_session_defaults" to """{"code":-32602,"message":"Model is not legacy"}""")
        // Only the acknowledgement, the first write, is refused.
        daemon.beforeAnswer = { method ->
            if (method == "daemon.update_session_defaults" && daemon.calls.count { it.first == method } > 1) daemon.errors = emptyMap()
        }
        val editor = showEditor(mapOf("a" to runBlocking { daemons.connect(daemon) }), listOf(boxA))
        waitForSavedModel(editor, "claude-opus-5-5")

        row("Default model", "Opus 5.5").performClick()
        keepOpus5()
        waitForSavedModel(editor, "claude-opus-5")
        compose.onAllNodesWithText("Couldn't save", substring = true).assertCountEquals(0)
        row("Default model", "Opus 5").assertIsDisplayed()
    }

    @Test
    fun aPickerRestoredAfterRecreationStaysWithTheComputerItOpenedFor() {
        var online = setOf("a", "b")
        val writes = mutableListOf<Pair<String, DefaultsWrite>>()
        val restoration = StateRestorationTester(compose)
        restoration.setContent {
            FactoryTheme(dark = true) {
                GeneralScreen(
                    account = Account("ada@example.com"),
                    machines = listOf(boxA, boxB),
                    online = online,
                    defaults = mapOf("a" to MachineDefaults.Loaded(read, models), "b" to MachineDefaults.Loaded(read, models)),
                    onLoad = {},
                    onWrite = { id, write -> writes += id to write },
                    onBack = {},
                )
            }
        }
        row("Default autonomy level", "High").performClick()
        compose.onNodeWithText("Low").assertIsDisplayed()

        // Box A drops while the activity is gone, so the recreated screen shows Box B first.
        online = setOf("b")
        restoration.emulateSavedInstanceStateRestore()
        compose.onAllNodesWithText("Low").assertCountEquals(0)
        assertEquals(emptyList<Pair<String, DefaultsWrite>>(), writes)
    }
}
