package dev.parthd.android.chat

import dev.parthd.android.MachineId

import android.app.Application
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.ResolveInfo
import android.speech.RecognizerIntent
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpRect
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import dev.parthd.android.ui.theme.FactoryTheme
import dev.parthd.protocol.ReadyStretch
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.concurrent.CountDownLatch
import kotlin.math.abs

// Native graphics, so text has its real width.
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w360dp-h800dp-xxhdpi")
class ComposerSettingsTest {
    @get:Rule val compose = createComposeRule()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val broker = ApprovalsBroker()
    private val daemons = DaemonHarness(broker)
    private val opened = mutableListOf<ChatController>()

    @Before
    fun recognizer() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val info = ResolveInfo().apply { activityInfo = ActivityInfo().apply { packageName = "com.example.voice"; name = "Recognizer"; applicationInfo = app.applicationInfo } }
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
        shadowOf(app.packageManager).addResolveInfoForIntent(intent, info)
    }

    @After
    fun tearDown() {
        opened.forEach { it.close() }
        daemons.close()
        scope.cancel()
    }

    private fun daemon(mode: String = "spec", autonomy: String? = "high", skillsHeld: CountDownLatch? = null, skillCount: Int = 74): ScriptedDaemon {
        val level = autonomy?.let { ""","autonomyLevel":"$it","availableAutonomyLevels":["off","low","medium","high"]""" }.orEmpty()
        return ScriptedDaemon(
            "[]",
            skills = (1..skillCount).joinToString(",", "[", "]") { """{"name":"skill$it"}""" },
            answers = mapOf(
                "daemon.load_session" to """{"session":{"messages":[],"title":"Fix the build"},"settings":{"modelId":"$SOL_ID","reasoningEffort":"high","interactionMode":"$mode"$level}}""",
                "daemon.list_models" to """{"models":[{"id":"$SOL_ID","displayName":"$SOL_NAME","modelProvider":"generic-chat-completion-api","isCustom":true,""" +
                    """"supportedReasoningEfforts":["none","low","medium","high","xhigh"],"defaultReasoningEffort":"high"}]}""",
            ),
        ).apply {
            beforeAnswer = { method ->
                if (method == "daemon.load_session") notify(MCP_FOUR)
            }
            deferUntil = { method, _ -> skillsHeld?.takeIf { method == "daemon.list_skills" } }
        }
    }

    private fun show(daemon: ScriptedDaemon, skillsLoad: Boolean = true, fontScale: Float = 1f): ChatController {
        val connection = runBlocking { daemons.connect(daemon) }
        val chat = ChatController("box", SESSION, MutableStateFlow(mapOf(MachineId("box") to connection)), syntheticCredentials, broker, scope).also { opened += it }
        runBlocking {
            chat.status.await { it == ChatStatus.Ready }
            chat.models.await { it.isNotEmpty() }
            chat.state.await { it.settings != null && it.mcpServers != null }
            if (skillsLoad) chat.skills.await { it != null }
        }
        setChat(chat, fontScale)
        return chat
    }

    private fun setChat(chat: ChatController, fontScale: Float = 1f) {
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, fontScale)) {
                FactoryTheme { ChatScreen(chat, "Title", onBack = {}) }
            }
        }
        compose.waitForIdle()
    }

    private fun bounds(description: String): DpRect = compose.onNode(hasContentDescription(description)).getBoundsInRoot()

    /** Every control shares one row, in order, without overlap, inside the screen. */
    private fun assertOneRow(screen: Dp, vararg descriptions: String) = assertOneRow(screen, descriptions.map { it to bounds(it) })

    private fun assertOneRow(screen: Dp, controls: List<Pair<String, DpRect>>) {
        val boxes = controls.map { it.second }
        val report = controls.joinToString { (name, box) -> "$name ${box.left}..${box.right} y ${box.top}..${box.bottom}" }
        val centers = boxes.map { (it.top + it.bottom).value / 2 }
        assertTrue("controls on more than one row: $report", centers.all { abs(it - centers.first()) < 1f })
        boxes.zipWithNext().forEach { (a, b) -> assertTrue("overlap or out of order: $report", a.right <= b.left + 0.5.dp) }
        assertTrue("a control is cut off: $report", boxes.first().left >= 0.dp && boxes.last().right <= screen)
        boxes.forEach { assertTrue("a control has no width: $report", it.right - it.left >= 20.dp) }
    }

    private val row = arrayOf(ATTACH, MODEL, REASONING, SETTINGS_SPEC, VOICE, SEND)

    @Test
    fun everyControlSitsOnOneRowAt360dpWithALongModelInSpecMode() {
        show(daemon())
        assertOneRow(360.dp, *row)
    }

    @Test
    @Config(qualifiers = "w411dp-h891dp-xxhdpi")
    fun everyControlSitsOnOneRowAt411dpWithALongModelInSpecMode() {
        show(daemon())
        assertOneRow(411.dp, *row)
    }

    @Test
    @Config(qualifiers = "w320dp-h640dp-xxhdpi")
    fun everyControlSitsOnOneRowAt320dpWithALongModelInSpecMode() {
        show(daemon())
        assertOneRow(320.dp, *row)
    }

    @Test
    @Config(qualifiers = "w320dp-h640dp-xxhdpi")
    fun everyControlSitsOnOneRowAt320dpWithLargeText() {
        show(daemon(), fontScale = 1.3f)
        assertOneRow(320.dp, *row)
    }

    @Test
    fun theLoadingChipsKeepTheRowAt360dpAndTheSettingsChipsNormalSize() = assertLoadingRow(360.dp)

    @Test
    @Config(qualifiers = "w320dp-h640dp-xxhdpi")
    fun theLoadingChipsKeepTheRowAt320dpAndTheSettingsChipsNormalSize() = assertLoadingRow(320.dp)

    private fun assertLoadingRow(screen: Dp) {
        val connections = MutableStateFlow<Map<MachineId, ReadyStretch>>(emptyMap())
        val chat = ChatController("box", SESSION, connections, syntheticCredentials, broker, scope).also { opened += it }
        setChat(chat)
        val (model, settings) = compose.onAllNodes(hasContentDescription(LOADING)).fetchSemanticsNodes().map { it.boundsInRoot.toDp() }
        assertOneRow(screen, listOf(ATTACH to bounds(ATTACH), LOADING to model, LOADING to settings, VOICE to bounds(VOICE), SEND to bounds(SEND)))
        connections.value = mapOf(MachineId("box") to runBlocking { daemons.connect(daemon(mode = "auto")) })
        runBlocking { chat.state.await { it.settings != null } }
        compose.waitForIdle()
        val chip = bounds("Session settings: Autonomy High, Normal Mode")
        assertEquals((settings.right - settings.left).value, (chip.right - chip.left).value, 0.5f)
    }

    private fun Rect.toDp() = with(compose.density) { DpRect(left.toDp(), top.toDp(), right.toDp(), bottom.toDp()) }

    @Test
    fun theSkillsRowOpensTheSkillsSheetWhenThereAreNone() {
        show(daemon(skillCount = 0))
        openSettings()
        compose.onNode(hasText("Skills") and hasClickAction()).performClick()
        compose.waitForIdle()
        compose.onNodeWithText("No skills available").assertIsDisplayed()
    }

    @Test
    fun stopJoinsTheSameRowDuringATurn() {
        val daemon = daemon()
        val chat = show(daemon)
        daemon.notify("""{"type":"droid_working_state_changed","newState":"thinking"}""")
        runBlocking { chat.state.await { it.working } }
        compose.onNode(hasSetTextAction()).performTextInput("and also this")
        compose.waitForIdle()
        assertOneRow(360.dp, ATTACH, MODEL, REASONING, SETTINGS_SPEC, VOICE, STOP, SEND)
    }

    @Test
    fun theModelChipDropsACustomModelsPrefixWhileTalkBackKeepsTheFullName() {
        show(daemon())
        compose.onNode(hasText("GPT 6.1 Sol"), useUnmergedTree = true).assertExists()
        assertEquals(0, compose.onAllNodesWithText(SOL_NAME, useUnmergedTree = true).fetchSemanticsNodes().size)
        compose.onNode(hasContentDescription(MODEL)).performClick()
        compose.waitForIdle()
        compose.onNode(hasText(SOL_NAME) and hasClickAction()).assertExists()
    }

    @Test
    fun theSettingsChipNamesTheModeOnlyWhenItIsNotNormal() {
        show(daemon())
        compose.onNode(hasContentDescription(SETTINGS_SPEC) and hasText("Spec")).assertIsDisplayed()
    }

    @Test
    fun theSettingsChipShowsOnlyBarsInNormalMode() {
        show(daemon(mode = "auto"))
        val chip = compose.onNode(hasContentDescription("Session settings: Autonomy High, Normal Mode"))
        chip.assertIsDisplayed()
        assertEquals(0, compose.onAllNodes(hasContentDescription("Session settings", substring = true) and (hasText("Normal") or hasText("Spec"))).fetchSemanticsNodes().size)
    }

    @Test
    fun theSettingsChipShowsMissionAndItsModeRowCannotChangeIt() {
        show(daemon(mode = "mission"))
        compose.onNode(hasContentDescription("Session settings: Autonomy High, Mission Mode") and hasText("Mission")).performClick()
        compose.waitForIdle()
        compose.onNode(hasText("Mode") and hasText("Mission Mode")).assertHasNoClickAction()
    }

    @Test
    fun withoutAnAutonomyLevelTheChipNamesTheMode() {
        show(daemon(mode = "auto", autonomy = null))
        compose.onNode(hasContentDescription("Session settings: Normal Mode") and hasText("Normal")).assertIsDisplayed()
    }

    @Test
    fun theSettingsRowsOpenTheAutonomySheetInPlace() {
        val daemon = daemon()
        show(daemon)
        openSettings()
        compose.onNode(settingRow("Autonomy", "High")).performClick()
        compose.waitForIdle()
        assertEquals(0, compose.onAllNodesWithText("SESSION SETTINGS").fetchSemanticsNodes().size)
        compose.onNodeWithText("AUTONOMY").assertIsDisplayed()
        compose.onNode(hasText("Medium") and hasClickAction()).performClick()
        assertEquals("medium", runBlocking { daemon.settingsCall("autonomyLevel") })
    }

    @Test
    fun theModeRowOpensTheModeSheet() {
        val daemon = daemon()
        show(daemon)
        openSettings()
        compose.onNode(settingRow("Mode", "Spec Mode")).performClick()
        compose.waitForIdle()
        compose.onNodeWithText("MODE").assertIsDisplayed()
        compose.onNode(hasText("Normal Mode") and hasClickAction()).performClick()
        assertEquals("auto", runBlocking { daemon.settingsCall("interactionMode") })
    }

    @Test
    fun theMcpRowOpensTheServerList() {
        show(daemon())
        openSettings()
        compose.onNode(settingRow("MCP", "4")).performClick()
        compose.waitForIdle()
        listOf("linear", "db", "github", "sentry").forEach { compose.onNodeWithText(it).assertIsDisplayed() }
        assertEquals(0, compose.onAllNodesWithText("SESSION SETTINGS").fetchSemanticsNodes().size)
    }

    @Test
    fun theSkillsRowOpensTheSkillsSheet() {
        show(daemon())
        openSettings()
        compose.onNode(settingRow("Skills", "74")).performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Browse and explore available skills").assertIsDisplayed()
        compose.onNodeWithText("skill1").assertIsDisplayed()
    }

    @Test
    fun theSkillsRowWaitsForTheList() {
        val held = CountDownLatch(1)
        val chat = show(daemon(skillsHeld = held), skillsLoad = false)
        openSettings()
        compose.onNodeWithText("Skills").assertHasNoClickAction()
        held.countDown()
        runBlocking { chat.skills.await { it != null } }
        compose.waitForIdle()
        compose.onNode(settingRow("Skills", "74")).assertExists()
    }

    private fun openSettings() {
        compose.onNode(hasContentDescription("Session settings", substring = true)).performClick()
        compose.waitForIdle()
        compose.onNodeWithText("SESSION SETTINGS").assertIsDisplayed()
    }

    private fun settingRow(label: String, value: String) = hasText(label) and hasText(value) and hasClickAction()

    private suspend fun ScriptedDaemon.settingsCall(key: String): String = withTimeout(5_000) {
        while (calls.none { it.first == "daemon.update_session_settings" && key in it.second }) delay(10)
        calls.first { it.first == "daemon.update_session_settings" && key in it.second }.second.getValue(key).jsonPrimitive.content
    }

    private companion object {
        const val SOL_ID = "custom:droidproxy-gpt-6.1-sol"
        const val SOL_NAME = "DroidProxy: GPT 6.1 Sol"
        const val MODEL = "Model: $SOL_NAME"
        const val REASONING = "Reasoning Level: High"
        const val SETTINGS_SPEC = "Session settings: Autonomy High, Spec Mode"
        const val ATTACH = "Attach file"
        const val VOICE = "Start voice dictation"
        const val STOP = "Stop agent"
        const val SEND = "Send"
        const val LOADING = "Loading session settings"
        const val MCP_FOUR = """{"type":"mcp_status_changed","servers":[{"name":"linear","status":"connected"},{"name":"db","status":"connected"},""" +
            """{"name":"github","status":"connected"},{"name":"sentry","status":"connected"}]}"""
    }
}
