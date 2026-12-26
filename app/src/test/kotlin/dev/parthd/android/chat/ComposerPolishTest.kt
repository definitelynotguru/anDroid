package dev.parthd.android.chat

import dev.parthd.android.MachineId

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextInputSelection
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.text.TextRange
import dev.parthd.android.machines.ConnectionMode
import dev.parthd.android.machines.Kind
import dev.parthd.android.machines.Machine
import dev.parthd.android.machines.MachineStatus
import dev.parthd.android.machines.MachineUi
import dev.parthd.android.ui.theme.FactoryTheme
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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The `/` and `@` popups, the empty session's title, and New session's folder error. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w400dp-h800dp")
class ComposerPolishTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val broker = ApprovalsBroker()
    private val daemons = DaemonHarness(broker)
    private val cleanups = mutableListOf<() -> Unit>()

    @After
    fun tearDown() {
        cleanups.asReversed().forEach { it() }
        scope.cancel()
        daemons.close()
    }

    private val skills = (1..40).map { SkillInfo("skill%02d".format(it), NonBlankString("Skill number $it")) }

    @Test
    fun theSlashMenuScrollsBackToTheTopWhenTheQueryChanges() {
        val draft = TextFieldState("/")
        compose.setContent { FactoryTheme { Column { SlashMenu(draft, emptyList(), skills) } } }
        compose.onNode(hasScrollToIndexAction()).performScrollToIndex(44)
        assertEquals(0, compose.onAllNodesWithText("/skill01").fetchSemanticsNodes().size)
        draft.setTextAndPlaceCursorAtEnd("/skill")
        compose.waitForIdle()
        compose.onNodeWithText("/skill01").assertIsDisplayed()
    }

    @Test
    fun theSlashMenuKeepsItsPlaceWhenSkillsArriveForTheSameQuery() {
        // "/skill" leaves only the skills, so the top of the list is /skill01.
        val draft = TextFieldState("/skill")
        var listed by mutableStateOf(skills)
        compose.setContent { FactoryTheme { Column { SlashMenu(draft, emptyList(), listed) } } }
        compose.onNode(hasScrollToIndexAction()).performScrollToIndex(40)
        assertEquals(0, compose.onAllNodesWithText("/skill01").fetchSemanticsNodes().size)
        listed = skills + SkillInfo("skill41", NonBlankString("Skill number 41"))
        compose.waitForIdle()
        compose.onNode(hasScrollToIndexAction()).assertIsDisplayed()
        assertEquals(0, compose.onAllNodesWithText("/skill01").fetchSemanticsNodes().size)
    }

    @Test
    fun theMentionMenuScrollsBackToTheTopWhenTheQueryChanges() {
        val files = (1..20).map { "src/file%02d.kt".format(it) }
        val draft = TextFieldState("@")
        var matches by mutableStateOf(FileMatches("", files, searching = false))
        compose.setContent { FactoryTheme { Column { MentionMenu(draft, matches) {} } } }
        compose.onNode(hasScrollToIndexAction()).performScrollToIndex(19)
        assertEquals(0, compose.onAllNodesWithText("src/file01.kt").fetchSemanticsNodes().size)
        draft.setTextAndPlaceCursorAtEnd("@file")
        matches = FileMatches("file", files, searching = false)
        compose.waitForIdle()
        compose.onNodeWithText("src/file01.kt").assertIsDisplayed()
    }

    @Test
    fun theMentionMenuScrollsBackToTheTopWhenFilesArriveForTheSameQuery() {
        val draft = TextFieldState("@file")
        var matches by mutableStateOf(FileMatches("file", (1..20).map { "old/file%02d.kt".format(it) }, searching = false))
        compose.setContent { FactoryTheme { Column { MentionMenu(draft, matches) {} } } }
        compose.onNode(hasScrollToIndexAction()).performScrollToIndex(19)
        matches = FileMatches("file", (1..20).map { "src/file%02d.kt".format(it) }, searching = false)
        compose.waitForIdle()
        compose.onNodeWithText("src/file01.kt").assertIsDisplayed()
    }

    @Test
    fun theFirstMessageWinsOverTheFolderName() {
        val folder = "/home/me/pocket-ledger"
        assertEquals("hello", headerTitle(null, null, listOf(TranscriptItem.UserMessage("u1", "hello")), folder))
        assertEquals("pocket-ledger", headerTitle("New Session", null, emptyList(), folder))
        assertEquals("pocket-ledger", headerTitle(null, null, listOf(TranscriptItem.UserMessage("u1", " \n")), folder))
        assertEquals("Fix it", headerTitle(null, null, listOf(TranscriptItem.UserMessage("u1", ""), TranscriptItem.UserMessage("u2", "Fix it")), folder))
        // A typed message, even one that reads like a placeholder, means the title is pending rather than the folder.
        assertNull(headerTitle(null, null, listOf(TranscriptItem.UserMessage("u1", "untitled")), folder))
    }

    @Test
    fun aFolderNamedLikeAPlaceholderStillTitlesTheSession() {
        assertEquals("untitled", headerTitle(null, null, emptyList(), "/home/me/untitled"))
        assertEquals("New Session", headerTitle("New Session", null, emptyList(), "/home/me/New Session"))
    }

    @Test
    fun onlyTheModelPickerStopsTheSheetScrolling() {
        assertEquals(listOf(ComposerPicker.Model), ComposerPicker.entries.filterNot(::pickerScrolls))
        assertTrue(pickerScrolls(null))
    }

    @Test
    fun slashRowsAndMentionRowsShareOneHeight() {
        compose.setContent {
            FactoryTheme {
                Column {
                    SlashMenu(TextFieldState("/rev"), emptyList(), listOf(SkillInfo("review", NonBlankString("Reviews a diff"))))
                    MentionMenu(TextFieldState("@"), FileMatches("", listOf("src/main.kt"), searching = false)) {}
                }
            }
        }
        val slash = compose.onNodeWithText("/review").getBoundsInRoot()
        val mention = compose.onNodeWithText("src/main.kt").getBoundsInRoot()
        assertEquals(48f, (slash.bottom - slash.top).value, 0.5f)
        assertEquals(48f, (mention.bottom - mention.top).value, 0.5f)
    }

    @Test
    fun mentionMenuUsesStartEllipsisSoLongPathsKeepFileNameVisible() {
        val longPath = "src/main/kotlin/com/example/very/deeply/nested/PaymentConfirmationBottomSheetViewModelFactory.kt"
        compose.setContent {
            FactoryTheme {
                Box(Modifier.width(240.dp)) {
                    MentionMenu(TextFieldState("@"), FileMatches("", listOf(longPath), searching = false)) {}
                }
            }
        }
        val results = mutableListOf<TextLayoutResult>()
        compose.onNodeWithText(longPath).performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(results) }
        val layout = results.single()
        assertEquals(1, layout.lineCount)
        assertTrue("long path should ellipsize in a 240dp menu", layout.isLineEllipsized(0))
        assertEquals(TextOverflow.StartEllipsis, layout.layoutInput.overflow)
    }

    private fun openChat(daemon: ScriptedDaemon, fallbackTitle: String? = "Title"): ChatController {
        val connection = runBlocking { daemons.connect(daemon) }
        val chat = ChatController("box", SESSION, MutableStateFlow(mapOf(MachineId("box") to connection)), syntheticCredentials, broker, scope)
        cleanups += { chat.close() }
        runBlocking { chat.status.await { it == ChatStatus.Ready } }
        runBlocking { chat.state.await { it.settings != null } }
        compose.setContent { FactoryTheme { ChatScreen(chat, fallbackTitle, onBack = {}) } }
        compose.waitForIdle()
        return chat
    }

    @Test
    fun noMessagesYetHidesWhileAPopupIsOpen() {
        openChat(ScriptedDaemon("[]"))
        compose.onNodeWithText("No messages yet").assertIsDisplayed()
        compose.onNode(hasSetTextAction()).performTextInput("/")
        compose.waitForIdle()
        compose.onNodeWithText("/compress").assertIsDisplayed()
        assertEquals(0, compose.onAllNodesWithText("No messages yet").fetchSemanticsNodes().size)
        compose.onNode(hasSetTextAction()).performTextReplacement("plain text")
        compose.waitForIdle()
        compose.onNodeWithText("No messages yet").assertIsDisplayed()
        compose.onNode(hasSetTextAction()).performTextReplacement("@")
        compose.waitForIdle()
        assertEquals(0, compose.onAllNodesWithText("No messages yet").fetchSemanticsNodes().size)
        compose.onNode(hasSetTextAction()).performTextReplacement("plain text")
        compose.waitForIdle()
        compose.onNodeWithText("No messages yet").assertIsDisplayed()
    }

    @Test
    fun noMessagesYetStaysWhileASlashIsSelectedRatherThanTyped() {
        openChat(ScriptedDaemon("[]"))
        compose.onNode(hasSetTextAction()).performTextReplacement("/re")
        compose.waitForIdle()
        assertEquals(0, compose.onAllNodesWithText("No messages yet").fetchSemanticsNodes().size)
        compose.onNode(hasSetTextAction()).performTextInputSelection(TextRange(1, 3))
        compose.waitForIdle()
        compose.onNodeWithText("No messages yet").assertIsDisplayed()
    }

    @Test
    fun anEmptyUntitledSessionShowsItsFolderName() {
        val load = """{"session":{"messages":[]},"cwd":"/home/me/pocket-ledger","settings":{"modelId":"m1","reasoningEffort":"high","autonomyLevel":"low"}}"""
        openChat(ScriptedDaemon("[]", answers = mapOf("daemon.load_session" to load)), fallbackTitle = null)
        compose.onNodeWithText("pocket-ledger").assertIsDisplayed()
        assertEquals(0, compose.onAllNodesWithText("Generating title...").fetchSemanticsNodes().size)
    }

    private val failure = "/gone is not on this machine. Choose another folder."

    private fun machine(id: String, name: String) =
        MachineUi(Machine(MachineId(id), name, Kind.BYOM, "", "", listOf("/gone", "/repo"), null, ConnectionMode.RELAY), MachineStatus.Online)

    private var screenShown by mutableStateOf(true)
    private var startTurn by mutableStateOf<FirstTurn?>(null)
    private var tries = 0
    private val started = mutableListOf<String>()

    /** Opens New session on [machines], sends from the first one's first folder, and fails that start. */
    private fun failFirstStart(machines: List<MachineUi>, restoration: StateRestorationTester? = null) {
        val defaults = SessionDefaults(SessionSettings("m1", "high", interactionMode = MODE_NORMAL, autonomyLevel = "low"), listOf(ModelInfo("m1", NonBlankString("Model One"))))
        val content: @Composable () -> Unit = {
            FactoryTheme {
                if (screenShown) {
                    NewSessionScreen(
                        machines = machines,
                        folders = { it.machine.repoDirs },
                        defaults = { defaults },
                        onLoadDefaults = {},
                        turn = startTurn,
                        onStart = { _, cwd, _, _, _ ->
                            started += cwd
                            true
                        },
                    )
                }
            }
        }
        if (restoration != null) restoration.setContent(content) else compose.setContent(content)
        startAndFail("/gone")
    }

    private fun startAndFail(folder: String) {
        startTurn = null
        compose.waitForIdle()
        compose.onAllNodes(hasSetTextAction())[0].performTextInput("Fix the login race")
        compose.onNode(hasContentDescription("Send")).performClick()
        assertEquals(folder, started.last())
        startTurn = FirstTurn("a${++tries}", "Fix the login race", "box", folder, phase = FirstTurnPhase.Failed(failure))
        compose.waitForIdle()
        compose.onNodeWithText(failure, substring = true).assertIsDisplayed()
    }

    private fun failureShown() = compose.onAllNodesWithText(failure, substring = true).fetchSemanticsNodes().isNotEmpty()

    private fun pickFolder(path: String) {
        compose.onNodeWithTag(NEW_SESSION_FOLDER_TAG).performClick()
        compose.onAllNodesWithText(dev.parthd.android.missions.lastSegment(path).ifBlank { path }).onLast().performClick()
        compose.waitForIdle()
    }

    @Test
    fun aMissingFolderErrorClearsWhenAnotherFolderIsPicked() {
        failFirstStart(listOf(machine("box", "Box")))
        pickFolder("/repo")
        assertEquals(false, failureShown())
    }

    @Test
    fun aMissingFolderErrorClearsWhenAnotherMachineIsPicked() {
        failFirstStart(listOf(machine("box", "Box"), machine("box2", "Second box")))
        compose.onNodeWithTag(NEW_SESSION_MACHINE_TAG).performClick()
        compose.onNodeWithText("Second box").performClick()
        compose.waitForIdle()
        compose.onAllNodesWithText("gone").onLast().performClick()
        compose.waitForIdle()
        // The folder chip shows the folder's last segment, so the new machine's own /gone reads "gone".
        compose.onNodeWithText("gone").assertIsDisplayed()
        assertEquals(false, failureShown())
    }

    @Test
    fun aMissingFolderErrorSurvivesRotation() {
        val restoration = StateRestorationTester(compose)
        failFirstStart(listOf(machine("box", "Box")), restoration)
        restoration.emulateSavedInstanceStateRestore()
        compose.waitForIdle()
        assertEquals(true, failureShown())
    }

    @Test
    fun aRetryInTheNewFolderShowsItsOwnFailure() {
        failFirstStart(listOf(machine("box", "Box")))
        pickFolder("/repo")
        compose.onAllNodes(hasSetTextAction())[0].performTextClearance()
        startAndFail("/repo")
    }

    @Test
    fun aFreshNewSessionScreenGivesBackAMessageThatNeverStartedWithItsReason() {
        failFirstStart(listOf(machine("box", "Box")))
        screenShown = false
        compose.waitForIdle()
        screenShown = true
        compose.waitForIdle()
        assertEquals(true, failureShown())
        compose.onNodeWithText("Fix the login race").assertIsDisplayed()
    }
}
