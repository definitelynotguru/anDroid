package dev.parthd.android.screens

import dev.parthd.android.MachineId

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.unit.dp
import dev.parthd.android.chat.ApprovalsBroker
import dev.parthd.android.chat.ChatController
import dev.parthd.android.chat.ChatScreen
import dev.parthd.android.chat.ChatStatus
import dev.parthd.android.chat.ComposerPicker
import dev.parthd.android.chat.DaemonHarness
import dev.parthd.android.chat.FileMatches
import dev.parthd.android.chat.FirstTurn
import dev.parthd.android.chat.FirstTurnPhase
import dev.parthd.android.chat.MODE_NORMAL
import dev.parthd.android.chat.MentionMenu
import dev.parthd.android.chat.NEW_SESSION_FOLDER_TAG
import dev.parthd.android.chat.NewSessionScreen
import dev.parthd.android.chat.PickerContent
import dev.parthd.android.chat.SESSION
import dev.parthd.android.chat.ScriptedDaemon
import dev.parthd.android.chat.SessionDefaults
import dev.parthd.android.chat.SlashMenu
import dev.parthd.android.chat.await
import dev.parthd.android.chat.syntheticCredentials
import dev.parthd.android.machines.ConnectionMode
import dev.parthd.android.machines.Kind
import dev.parthd.android.machines.Machine
import dev.parthd.android.machines.MachineStatus
import dev.parthd.android.machines.MachineUi
import dev.parthd.android.missions.MissionRow
import dev.parthd.android.missions.MissionsScreen
import dev.parthd.android.missions.MissionsState
import dev.parthd.protocol.MissionState
import dev.parthd.protocol.ModelInfo
import dev.parthd.protocol.SessionSettings
import dev.parthd.protocol.NonBlankString
import dev.parthd.protocol.SkillInfo
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Screens the QA polish changed, written to build/screenshots for review. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w400dp-h800dp-xxhdpi")
class PolishScreenshotTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val daemons = DaemonHarness(ApprovalsBroker())
    private val cleanups = mutableListOf<() -> Unit>()

    @After
    fun tearDown() {
        cleanups.asReversed().forEach { it() }
        scope.cancel()
        daemons.close()
    }

    private val sonnet55 = ModelInfo("claude-sonnet-5-5", NonBlankString("Sonnet 5.5"), NonBlankString("Sonnet 5.5"), "anthropic", tokenMultiplier = 0.8)
    private val opus55 = ModelInfo("claude-opus-5-5", NonBlankString("Opus 5.5"), NonBlankString("Opus 5.5"), "anthropic", tokenMultiplier = 1.6)
    private val opus5 = ModelInfo("claude-opus-5", NonBlankString("Opus 5"), NonBlankString("Opus 5"), "anthropic", tokenMultiplier = 2.0)
    private val customs = listOf(
        ModelInfo("custom:GLM-5.3-Flash-[GMI-Cloud]-0", NonBlankString("GLM-5.3-Flash [GMI Cloud]"), modelProvider = "generic-chat-completion-api", isCustom = true),
        ModelInfo("custom:MiMo-V2.6-Pro-[GMI-Cloud]-0", NonBlankString("MiMo V2.6 Pro [GMI Cloud]"), modelProvider = "generic-chat-completion-api", isCustom = true),
    )

    private fun chat(daemon: ScriptedDaemon): ChatController {
        val connection = runBlocking { daemons.connect(daemon) }
        val chat = ChatController("box", SESSION, MutableStateFlow(mapOf(MachineId("box") to connection)), syntheticCredentials, ApprovalsBroker(), scope)
        cleanups += { chat.close() }
        runBlocking { chat.status.await { it == ChatStatus.Ready } }
        runBlocking { chat.state.await { it.settings != null } }
        return chat
    }

    @Test
    fun modelSheetPinnedSearch() {
        val rows = (1..30).joinToString(",") { """{"id":"a$it","displayName":"Alpha $it","modelProvider":"anthropic","tokenMultiplier":1}""" }
        val models = """{"models":[$rows,{"id":"m1","displayName":"Model One","modelProvider":"elsewhere","tokenMultiplier":1}]}"""
        val chat = chat(ScriptedDaemon("[]", answers = mapOf("daemon.list_models" to models)))
        runBlocking { chat.models.await { it.size == 31 } }
        compose.screenshot("qa-c-model-sheet-pinned-search", prepare = { onNodeWithText("Model One").performClick() }) {
            Box(Modifier.size(400.dp, 800.dp)) { ChatScreen(chat, "Title", onBack = {}) }
        }
    }

    @Test
    fun modelSheetCustomTag() = compose.screenshot("qa-c-model-sheet-custom-tag") {
        Column { PickerContent(ComposerPicker.Model, SessionSettings(sonnet55.id, "high"), listOf(sonnet55, opus55) + customs, emptyList(), emptyList(), {}, {}, {}) }
    }

    @Test
    fun legacyPromptWithCancel() = compose.screenshot("qa-c-legacy-prompt-cancel", prepare = {
        onNodeWithText("Show legacy models (1)").performClick()
        onNodeWithText("Opus 5").performClick()
    }) {
        Column { PickerContent(ComposerPicker.Model, SessionSettings(sonnet55.id, "high"), listOf(sonnet55, opus55, opus5), emptyList(), emptyList(), {}, {}, {}) }
    }

    @Test
    fun popupRows() = compose.screenshot("qa-c-popup-rows") {
        Column {
            SlashMenu(TextFieldState("/rev"), emptyList(), listOf(SkillInfo("review", NonBlankString("Reviews a diff")), SkillInfo("revert", NonBlankString("Reverts a commit"))))
            MentionMenu(TextFieldState("@"), FileMatches("", listOf("src/main.kt", "src/app/", "README.md"), searching = false)) {}
        }
    }

    @Test
    fun chatWithPopupOpen() {
        val chat = chat(ScriptedDaemon("[]"))
        compose.screenshot("qa-c-chat-popup-open", prepare = { onNode(hasSetTextAction()).performTextInput("/") }) {
            Box(Modifier.size(400.dp, 800.dp)) { ChatScreen(chat, "Title", onBack = {}) }
        }
    }

    @Test
    fun emptySessionFolderTitle() {
        val load = """{"session":{"messages":[]},"cwd":"/home/me/pocket-ledger","settings":{"modelId":"m1","reasoningEffort":"high","autonomyLevel":"low"}}"""
        val chat = chat(ScriptedDaemon("[]", answers = mapOf("daemon.load_session" to load)))
        compose.screenshot("qa-c-empty-session-folder-title") {
            Box(Modifier.size(400.dp, 800.dp)) { ChatScreen(chat, null, onBack = {}) }
        }
    }

    private var turn by mutableStateOf<FirstTurn?>(null)

    private fun newSession(name: String, pickOther: Boolean) {
        val machine = MachineUi(Machine(MachineId("box"), "Box", Kind.BYOM, "", "", listOf("/gone", "/repo"), null, ConnectionMode.RELAY), MachineStatus.Online)
        val defaults = SessionDefaults(SessionSettings("m1", "high", interactionMode = MODE_NORMAL, autonomyLevel = "low"), listOf(ModelInfo("m1", NonBlankString("Model One"))))
        compose.screenshot(name, prepare = {
            onAllNodes(hasSetTextAction())[0].performTextInput("Fix the login race")
            onNode(hasContentDescription("Send")).performClick()
            turn = FirstTurn("a1", "Fix the login race", "box", "/gone", phase = FirstTurnPhase.Failed("/gone is not on this machine. Choose another folder."))
            waitForIdle()
            if (pickOther) {
                onNodeWithTag(NEW_SESSION_FOLDER_TAG).performClick()
                onAllNodesWithText("repo").onLast().performClick()
                waitForIdle()
            }
        }) {
            Box(Modifier.size(400.dp, 800.dp)) {
                NewSessionScreen(listOf(machine), { it.machine.repoDirs }, { defaults }, {}, turn, { _, _, _, _, _ -> true })
            }
        }
    }

    @Test
    fun newSessionErrorShown() = newSession("qa-c-new-session-error-shown", pickOther = false)

    @Test
    fun newSessionErrorCleared() = newSession("qa-c-new-session-error-cleared", pickOther = true)

    @Test
    fun missionControlAtTheTop() {
        val rows = (1..12).map { MissionRow("o$it", MachineId("box"), "Workstation", "Mission %02d".format(it), MissionState.Running, "shop", 0, 0, 1_000L - it, 0, null) }
        compose.screenshot("qa-c-mission-control-top") {
            Box(Modifier.size(400.dp, 800.dp)) { MissionsScreen(MissionsState.Loaded(rows), onBack = {}, onMission = {}, onNewMission = {}, canStart = true) }
        }
    }
}
