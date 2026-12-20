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
import dev.parthd.android.MachineId
import dev.parthd.android.auth.AuthController
import dev.parthd.android.auth.Credential
import dev.parthd.android.auth.CredentialSource
import dev.parthd.android.auth.WorkOsAuth
import dev.parthd.android.chat.ApprovalsBroker
import dev.parthd.android.chat.DaemonHarness
import dev.parthd.android.chat.ScriptedDaemon
import dev.parthd.android.chat.syntheticCredentials
import dev.parthd.android.home.Account
import dev.parthd.android.machines.ConnectionMode
import dev.parthd.android.machines.Kind
import dev.parthd.android.machines.Machine
import dev.parthd.android.machines.MachineStatus
import dev.parthd.android.machines.MachineUi
import dev.parthd.android.ui.theme.FactoryTheme
import dev.parthd.protocol.ReadyStretch
import dev.parthd.protocol.DefaultSettings
import dev.parthd.protocol.DefaultsManagement
import dev.parthd.protocol.Managed
import dev.parthd.protocol.ModelInfo
import dev.parthd.protocol.NonBlankString
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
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
import okhttp3.OkHttpClient
import org.junit.Assert.assertNull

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
        MachineUi(Machine(MachineId(id), name, Kind.BYOM, "", "", emptyList(), null, ConnectionMode.RELAY), status)

    private val boxA = machine("a", "Box A")
    private val boxB = machine("b", "Box B")

    private fun showEditor(connections: Map<MachineId, ReadyStretch>, machines: List<MachineUi> = listOf(boxA, boxB)): SessionDefaultsEditor =
        showEditor(MutableStateFlow(connections), machines)

    /** The screen shows a computer online while [connections] has it, as MainActivity passes the ready connections' keys. */
    private fun showEditor(
        connections: MutableStateFlow<Map<MachineId, ReadyStretch>>,
        machines: List<MachineUi> = listOf(boxA, boxB),
        beforeWrite: () -> Unit = {},
    ): SessionDefaultsEditor {
        val editor = SessionDefaultsEditor(scope, connections)
        compose.setContent {
            val defaults by editor.state.collectAsState()
            val ready by connections.collectAsState()
            FactoryTheme(dark = true) {
                GeneralScreen(
                    account = Account("ada@example.com"),
                    machines = machines,
                    online = ready.keys,
                    defaults = defaults,
                    onLoad = editor::load,
                    onWrite = { machine, write ->
                        beforeWrite()
                        editor.write(machine, write)
                    },
                    onBack = {},
                )
            }
        }
        return editor
    }

    private fun updates(daemon: ScriptedDaemon) = daemon.calls.filter { it.first == "daemon.update_session_defaults" }.map { it.second.toString() }

    private fun waitForNoText(text: String) = compose.waitUntil(5_000) { compose.onAllNodesWithText(text).fetchSemanticsNodes().isEmpty() }

    private val offDefaults = """{"modelId":"m3","reasoningEffort":"none","autonomyLevel":"off","availableAutonomyLevels":["off","low","medium","high"]}"""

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
        showEditor(mapOf(MachineId("a") to runBlocking { daemons.connect(a) }, MachineId("b") to runBlocking { daemons.connect(b) }))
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
        showEditor(mapOf(MachineId("a") to runBlocking { daemons.connect(daemon) }), listOf(boxA))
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
        showEditor(mapOf(MachineId("a") to runBlocking { daemons.connect(daemon) }), listOf(boxA))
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
        showEditor(mapOf(MachineId("a") to runBlocking { daemons.connect(daemon) }), listOf(boxA))
        waitForText("daemon.get_default_settings refused")
        daemon.failing = emptySet()
        compose.onNodeWithText("Retry").performClick()
        waitForRow("Default model", "Model One")
    }

    private val models = listOf(ModelInfo("m1", NonBlankString("Model One"), supportedReasoningEfforts = listOf("low", "medium", "high")))
    private val read = DefaultSettings(modelId = "m1", reasoningEffort = "high", autonomyLevel = "high", availableAutonomyLevels = listOf("off", "low", "medium", "high"))

    @Test
    fun anOfflineComputerShowsItsLastDefaultsReadOnlyAndOneNeverReadShowsTheLineAlone() {
        val loads = mutableListOf<MachineId>()
        val writes = mutableListOf<DefaultsWrite>()
        compose.setContent {
            FactoryTheme(dark = true) {
                GeneralScreen(
                    account = Account("ada@example.com"),
                    machines = listOf(machine("a", "Box A", MachineStatus.Offline), machine("b", "Box B", MachineStatus.Offline)),
                    online = emptySet(),
                    defaults = mapOf(MachineId("a") to shownDefaults("a", read, models)),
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
        assertEquals(emptyList<MachineId>(), loads)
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
                    online = setOf(MachineId("a")),
                    defaults = mapOf(MachineId("a") to shownDefaults("a", managed, models)),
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
        var online by mutableStateOf(setOf(MachineId("a"), MachineId("b")))
        val writes = mutableListOf<Pair<MachineId, DefaultsWrite>>()
        compose.setContent {
            FactoryTheme(dark = true) {
                GeneralScreen(
                    account = Account("ada@example.com"),
                    machines = listOf(boxA, boxB),
                    online = online,
                    defaults = mapOf(MachineId("a") to shownDefaults("a", read, models), MachineId("b") to shownDefaults("b", read, models)),
                    onLoad = {},
                    onWrite = { source, write -> writes += source.machineId to write },
                    onBack = {},
                )
            }
        }
        row("Default autonomy level", "High").performClick()
        compose.onNodeWithText("Low").assertIsDisplayed()

        online = setOf(MachineId("b"))
        compose.waitForIdle()
        compose.onAllNodesWithText("Low").assertCountEquals(0)
        assertEquals(emptyList<Pair<MachineId, DefaultsWrite>>(), writes)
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
        (editor.state.value[MachineId("a")] as? MachineDefaults.Loaded)?.let { it.saving == null && it.settings.modelId == modelId } == true
    }

    private fun keepOpus5() {
        compose.onNodeWithText("Show legacy models (1)").performClick()
        compose.onNodeWithText("Opus 5").performClick()
        compose.onNodeWithText("Keep using legacy").performClick()
    }

    @Test
    fun keepingALegacyDefaultModelAcknowledgesItSoPickingItAgainDoesNotAsk() {
        val daemon = legacyDaemon()
        val editor = showEditor(mapOf(MachineId("a") to runBlocking { daemons.connect(daemon) }), listOf(boxA))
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
        val editor = showEditor(mapOf(MachineId("a") to runBlocking { daemons.connect(daemon) }), listOf(boxA))
        waitForSavedModel(editor, "claude-opus-5-5")

        row("Default model", "Opus 5.5").performClick()
        keepOpus5()
        waitForSavedModel(editor, "claude-opus-5")
        compose.onAllNodesWithText("Couldn't save", substring = true).assertCountEquals(0)
        row("Default model", "Opus 5").assertIsDisplayed()
    }

    @Test
    fun aPickerRestoredAfterRecreationStaysWithTheComputerItOpenedFor() {
        var online = setOf(MachineId("a"), MachineId("b"))
        val writes = mutableListOf<Pair<MachineId, DefaultsWrite>>()
        val restoration = StateRestorationTester(compose)
        restoration.setContent {
            FactoryTheme(dark = true) {
                GeneralScreen(
                    account = Account("ada@example.com"),
                    machines = listOf(boxA, boxB),
                    online = online,
                    defaults = mapOf(MachineId("a") to shownDefaults("a", read, models), MachineId("b") to shownDefaults("b", read, models)),
                    onLoad = {},
                    onWrite = { source, write -> writes += source.machineId to write },
                    onBack = {},
                )
            }
        }
        row("Default autonomy level", "High").performClick()
        compose.onNodeWithText("Low").assertIsDisplayed()

        // Box A drops while the activity is gone, so the recreated screen shows Box B first.
        online = setOf(MachineId("b"))
        restoration.emulateSavedInstanceStateRestore()
        compose.onAllNodesWithText("Low").assertCountEquals(0)
        assertEquals(emptyList<Pair<MachineId, DefaultsWrite>>(), writes)
    }
    @Test
    fun aPickQueuedBehindAReadIsNotSentOnceTheAccountSignsOut() {
        val a = ScriptedDaemon("[]")
        val b = ScriptedDaemon("[]", defaultSettings = offDefaults)
        val connections = MutableStateFlow(mapOf(MachineId("a") to runBlocking { daemons.connect(a) }, MachineId("b") to runBlocking { daemons.connect(b) }))
        val active = androidx.compose.runtime.mutableStateOf<SessionDefaultsEditor?>(null)
        val signedIn = CompletableDeferred<SessionDefaultsEditor>()
        var first = true
        val auth = AuthController(
            MemoryVault(Credential.ApiKey("old-key")),
            WorkOsAuth(OkHttpClient()),
            validate = {},
            scope = scope,
            lifecycle = object : dev.parthd.android.auth.AccountLifecycle {
                override fun onSignedIn(credential: Credential, credentials: dev.parthd.android.auth.CredentialSource, restored: Boolean, commitAuth: () -> Unit): Boolean {
                    commitAuth()
                    val created = SessionDefaultsEditor(scope, connections)
                    active.value = created
                    if (!first) signedIn.complete(created)
                    first = false
                    return true
                }

                override fun onSignOut() {
                    active.value?.close()
                    active.value = null
                }
            },
        )
        compose.setContent {
            val current = active.value
            if (current != null) {
                androidx.compose.runtime.key(current) {
                    val defaults by current.state.collectAsState()
                    val ready by connections.collectAsState()
                    FactoryTheme(dark = true) {
                        GeneralScreen(
                            account = Account("ada@example.com"),
                            machines = listOf(boxA, boxB),
                            online = ready.keys,
                            defaults = defaults,
                            onLoad = current::load,
                            onWrite = current::write,
                            onBack = {},
                        )
                    }
                }
            }
        }
        waitForRow("Default autonomy level", "High")
        compose.onNodeWithText("Box B").performClick()
        waitForRow("Default autonomy level", "Off")

        // Box A's refresh holds the editor's calls, so Box B's refresh and the pick after it wait their turn.
        val asked = CountDownLatch(1)
        val held = CountDownLatch(1)
        a.deferUntil = { method, _ -> if (method == "daemon.get_default_settings") held.also { asked.countDown() } else null }
        compose.onNodeWithText("Box A").performClick()
        // The click's load starts on the next frame, which a wait on the latch alone would not run.
        compose.waitForIdle()
        compose.waitUntil(5_000) { asked.count == 0L }
        compose.onNodeWithText("Box B").performClick()
        row("Default autonomy level", "Off").performClick()
        compose.onNodeWithText("Low").performClick()
        waitForRow("Default autonomy level", "Low")

        val oldEditor = checkNotNull(active.value)
        auth.signOut()
        compose.waitForIdle()
        compose.onAllNodes(hasText("Default autonomy level") and hasText("Low")).assertCountEquals(0)
        held.countDown()

        auth.signInWithApiKey("new-key")
        val nextEditor = runBlocking { withTimeout(5_000) { signedIn.await() } }
        nextEditor.load(MachineId("b"))
        compose.waitUntil(5_000) { (nextEditor.state.value[MachineId("b")] as? MachineDefaults.Loaded)?.saving == null && nextEditor.state.value[MachineId("b")] is MachineDefaults.Loaded }
        assertEquals(emptyList<String>(), updates(b))
        assertNull("the old account's late read must not show", oldEditor.state.value[MachineId("a")])
        compose.onNodeWithText("Box B").performClick()
        waitForRow("Default autonomy level", "Off")
    }

    @Test
    fun aPickerClosesWhenAnotherDaemonTakesOverItsComputerAndTheRowsWaitForThatDaemonsDefaults() {
        val first = ScriptedDaemon("[]")
        val second = ScriptedDaemon("[]", defaultSettings = offDefaults)
        val secondRead = CountDownLatch(1)
        second.deferUntil = { method, _ -> secondRead.takeIf { method == "daemon.get_default_settings" } }
        val replacement = runBlocking { daemons.connect(second) }
        val connections = MutableStateFlow(mapOf(MachineId("a") to runBlocking { daemons.connect(first) }))
        showEditor(connections, listOf(boxA))
        waitForRow("Default autonomy level", "High")
        row("Default autonomy level", "High").performClick()
        compose.onNodeWithText("Low").assertIsDisplayed()

        connections.value = mapOf(MachineId("a") to replacement)
        waitForNoText("Low")
        compose.waitUntil(5_000) { second.calls.any { it.first == "daemon.get_default_settings" } }
        row("Default autonomy level", "High").assertHasNoClickAction()

        secondRead.countDown()
        waitForRow("Default autonomy level", "Off")
        row("Default autonomy level", "Off").performClick()
        compose.onNodeWithText("Low").performClick()
        compose.waitUntil(5_000) { updates(second).isNotEmpty() }
        assertEquals(listOf("""{"autonomyLevel":"low"}"""), updates(second))
        assertEquals(emptyList<String>(), updates(first))
    }

    @Test
    fun aPickMadeAfterItsComputerDisconnectedIsNotSentAndSaysSo() {
        val daemon = ScriptedDaemon("[]")
        val connections = MutableStateFlow(mapOf(MachineId("a") to runBlocking { daemons.connect(daemon) }))
        // The connection goes between the frame that showed the sheet and the tap's handler.
        showEditor(connections, listOf(boxA), beforeWrite = { connections.value = emptyMap() })
        waitForRow("Default autonomy level", "High")
        row("Default autonomy level", "High").performClick()
        compose.onNodeWithText("Low").performClick()

        waitForText("Couldn't save the default autonomy level. Box A disconnected before the change was sent.")
        row("Default autonomy level", "High").assertIsDisplayed()
        assertEquals(emptyList<String>(), updates(daemon))
    }

    @Test
    fun aRefreshThatFailsKeepsTheDefaultsItCouldNotReplaceAndSaysWhy() {
        val daemon = ScriptedDaemon("[]")
        val editor = showEditor(mapOf(MachineId("a") to runBlocking { daemons.connect(daemon) }), listOf(boxA))
        waitForRow("Default model", "Model One")

        daemon.failing = setOf("daemon.list_models")
        editor.load(MachineId("a"))
        waitForText("daemon.list_models refused")
        row("Default model", "Model One").assertIsDisplayed()
        row("Default autonomy level", "High").assertIsDisplayed()

        daemon.failing = emptySet()
        compose.onNodeWithText("Retry").performClick()
        waitForNoText("daemon.list_models refused")
        row("Default model", "Model One").assertIsDisplayed()
    }

    @Test
    fun aKeptLegacyModelIsNotSentWhenItsComputerDisconnectsDuringTheAcknowledgement() {
        val daemon = legacyDaemon()
        val acknowledged = CountDownLatch(1)
        daemon.deferUntil = { method, params -> acknowledged.takeIf { method == "daemon.update_session_defaults" && "acknowledgeLegacyModelId" in params } }
        val connections = MutableStateFlow(mapOf(MachineId("a") to runBlocking { daemons.connect(daemon) }))
        val editor = showEditor(connections, listOf(boxA))
        waitForSavedModel(editor, "claude-opus-5-5")

        row("Default model", "Opus 5.5").performClick()
        keepOpus5()
        compose.waitUntil(5_000) { updates(daemon).isNotEmpty() }
        connections.value = emptyMap()
        acknowledged.countDown()

        waitForText("Couldn't save the default model. Box A disconnected before the change was sent.")
        assertEquals(listOf("""{"acknowledgeLegacyModelId":"claude-opus-5"}"""), updates(daemon))
        row("Default model", "Opus 5.5").assertIsDisplayed()
    }
}
