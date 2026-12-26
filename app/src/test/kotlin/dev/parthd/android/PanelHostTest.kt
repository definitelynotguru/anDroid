package dev.parthd.android

import android.app.Activity
import android.app.ActivityManager
import android.app.Application
import android.os.Bundle
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.saveable.SaverScope
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.WindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertLeftPositionInRootIsEqualTo
import androidx.compose.ui.test.assertWidthIsEqualTo
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.isSelected
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import com.termux.view.TerminalView
import dev.parthd.android.chat.ActivitySpillTracker
import dev.parthd.android.chat.ApprovalsBroker
import dev.parthd.android.chat.ChatController
import dev.parthd.android.chat.ChatScreen
import dev.parthd.android.chat.ChatSessions
import dev.parthd.android.chat.ChatStatus
import dev.parthd.android.chat.DaemonHarness
import dev.parthd.android.chat.PANEL_DRAFTS_DIR
import dev.parthd.android.chat.PANEL_TABS_TAG
import dev.parthd.android.chat.PanelDraftSpills
import dev.parthd.android.chat.PanelState
import dev.parthd.android.chat.PanelTab
import dev.parthd.android.chat.SESSION
import dev.parthd.android.chat.SessionPanelSaved
import dev.parthd.android.chat.SpillKey
import dev.parthd.android.chat.ScriptedDaemon
import dev.parthd.android.chat.ToolStatus
import dev.parthd.android.chat.TranscriptItem
import dev.parthd.android.chat.await
import dev.parthd.android.chat.files.FileView
import dev.parthd.android.chat.files.FilesController
import dev.parthd.android.chat.files.SavedOpenFile
import dev.parthd.android.chat.syntheticCredentials
import dev.parthd.android.chat.terminal.TerminalController
import dev.parthd.android.ui.theme.FactoryTheme
import dev.parthd.protocol.ReadyStretch
import java.io.File
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RuntimeEnvironment
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowAppTask
import java.util.concurrent.TimeUnit

/**
 * The session panel at each window class: a page on phones, an overlay at Medium, a column beside the chat from 840dp. Native
 * graphics give the terminal's font real metrics, so its view can size the PTY.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PanelHostTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val broker = ApprovalsBroker()
    private val daemons = DaemonHarness(broker)
    private val cleanups = mutableListOf<() -> Unit>()
    private var router = NavRouter(NavStack(listOf(Screen.Session(OpenSession(MachineId("box"), SESSION, TITLE)))))
    private val sidebar = SidebarState()

    /** A sheet of the sidebar's, such as the account sheet, open over the content. */
    private var sheetOpen by mutableStateOf(false)
    private lateinit var daemon: ScriptedDaemon
    private lateinit var chat: ChatController
    private lateinit var inputMode: InputModeManager
    private var composeContentSet = false

    @After
    fun tearDown() {
        cleanups.asReversed().forEach { it() }
        scope.cancel()
        daemons.close()
    }

    @Test
    @Config(qualifiers = "w412dp-h915dp")
    fun onAPhoneTheChipOpensChangesAsAPageInPlaceOfTheChatAndBackClosesItBeforeTheSession() {
        show()
        openChanges()
        panel().assertLeftPositionInRootIsEqualTo(0.dp).assertWidthIsEqualTo(412.dp)
        assertTrue("the page replaces the chat", compose.onAllNodes(hasContentDescription(MENU)).fetchSemanticsNodes().isEmpty())

        back()
        assertPanelClosed("Back")
        chatShows()
        assertEquals("Back closes the page, not the session", 1, router.screens.size)
        back()
        assertTrue("the next Back leaves the session", router.screens.isEmpty())
    }

    @Test
    @Config(qualifiers = "w412dp-h915dp")
    fun onAPhoneThePagesBackArrowClosesIt() {
        show()
        openChanges()
        compose.onNode(hasContentDescription(CLOSE) and inPanel).performClick()
        compose.waitForIdle()
        assertPanelClosed("the back arrow")
        chatShows()
    }

    @Test
    @Config(qualifiers = "w673dp-h841dp")
    fun atMediumThePanelCoversTheRightOfTheMountedChatAndTheScrimClosesIt() {
        show()
        compose.onNode(hasSetTextAction()).performTextInput("half a thought")
        openChanges()
        panel().assertLeftPositionInRootIsEqualTo(213.dp).assertWidthIsEqualTo(460.dp)
        chatShows()
        compose.onNodeWithText("half a thought").assertIsDisplayed()

        compose.onRoot().performTouchInput { click(Offset(40f, centerY)) }
        compose.waitForIdle()
        assertPanelClosed("the scrim")
        compose.onNodeWithText("half a thought").assertIsDisplayed()
        assertEquals(1, router.screens.size)
    }

    @Test
    @Config(qualifiers = "w673dp-h841dp")
    fun atMediumBackClosesTheOverlayBeforeTheSession() {
        show()
        openChanges()
        back()
        assertPanelClosed("Back")
        assertEquals("Back closes the overlay, not the session", 1, router.screens.size)
    }

    @Test
    @Config(qualifiers = "w900dp-h600dp")
    fun atExpandedThePanelTakesTheDockedSidebarsPlaceAndGivesItBackWhenItCloses() {
        show()
        compose.onNodeWithTag(SIDEBAR_TAG).assertIsDisplayed().assertWidthIsEqualTo(260.dp)
        openChanges()
        assertTrue("the sidebar steps aside", compose.onAllNodesWithTag(SIDEBAR_TAG).fetchSemanticsNodes().isEmpty())
        panel().assertLeftPositionInRootIsEqualTo(440.dp).assertWidthIsEqualTo(460.dp)
        chatShows()
        assertTrue("no toggle while the panel holds the sidebar's place", compose.onAllNodes(hasContentDescription("Toggle sidebar")).fetchSemanticsNodes().isEmpty())

        compose.onNode(hasContentDescription(CLOSE) and inPanel).performClick()
        compose.waitForIdle()
        assertPanelClosed("the close button")
        compose.onNodeWithTag(SIDEBAR_TAG).assertIsDisplayed().assertWidthIsEqualTo(260.dp)
    }

    @Test
    @Config(qualifiers = "w900dp-h600dp")
    fun atExpandedACollapsedSidebarStaysCollapsedAfterThePanelAndBackClosesThePanelFirst() {
        sidebar.toggle(WindowClass.Expanded)
        show()
        openChanges()
        back()
        assertPanelClosed("Back")
        assertEquals(1, router.screens.size)
        assertTrue("the sidebar comes back as it was left", compose.onAllNodesWithTag(SIDEBAR_TAG).fetchSemanticsNodes().isEmpty())
        compose.onNode(hasContentDescription("Toggle sidebar")).assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "w1280dp-h800dp")
    fun atLargeTheSidebarTheChatAndThePanelAllShow() {
        show()
        openChanges()
        compose.onNodeWithTag(SIDEBAR_TAG).assertIsDisplayed().assertWidthIsEqualTo(300.dp)
        panel().assertLeftPositionInRootIsEqualTo(820.dp).assertWidthIsEqualTo(460.dp)
        chatShows()
    }

    @Test
    @Config(qualifiers = "w1200dp-h800dp")
    fun atLargeThePanelNarrowsSoTheChatKeeps480dp() {
        show()
        openChanges()
        compose.onNodeWithTag(SIDEBAR_TAG).assertIsDisplayed().assertWidthIsEqualTo(300.dp)
        panel().assertLeftPositionInRootIsEqualTo(782.dp).assertWidthIsEqualTo(418.dp)
    }

    @Test
    @Config(qualifiers = "w412dp-h915dp")
    fun thePlusListsChangesFilesAndTerminalAndAPickAddsItsTab() {
        show()
        openChanges()
        compose.onNode(hasContentDescription(ADD)).performClick()
        compose.onNodeWithText("Open panel").assertIsDisplayed()
        compose.onNodeWithText("Review the session's code changes").assertIsDisplayed()
        compose.onNodeWithText("Browse the session's workspace").assertIsDisplayed()
        compose.onNodeWithText("A shell on the session computer").assertIsDisplayed()
        compose.onAllNodesWithText("Open").assertCountEquals(1)
        assertTrue("panels not built yet stay out", compose.onAllNodesWithText("Browser").fetchSemanticsNodes().isEmpty())

        compose.onNodeWithText("Browse the session's workspace").performClick()
        compose.waitForIdle()
        awaitText("f00.txt")
        pill("Files").assert(isSelected())
        pill("Changes").assert(!isSelected())
        assertTrue("the sheet closes on a pick", compose.onAllNodesWithText("Open panel").fetchSemanticsNodes().isEmpty())

        pill("Changes").performClick()
        compose.waitForIdle()
        compose.onNode(hasText("Uncommitted", substring = true) and inPanel).assertIsDisplayed()
        pill("Changes").assert(isSelected())
    }

    @Test
    @Config(qualifiers = "w360dp-h800dp")
    fun thePlusHidesOnceAllTabsAreOpenSoAllThreeTabsFitOn360dp() {
        show()
        openChanges()
        compose.onNode(hasContentDescription(ADD)).assertIsDisplayed().performClick()
        compose.onNodeWithText("Browse the session's workspace").performClick()
        awaitText("f00.txt")
        compose.onNode(hasContentDescription(ADD)).assertIsDisplayed().performClick()
        compose.onNodeWithText("A shell on the session computer").performClick()
        awaitText("Create new terminal")

        assertTrue("Add panel is hidden once all tabs are open", compose.onAllNodes(hasContentDescription(ADD)).fetchSemanticsNodes().isEmpty())
        val tabsBounds = compose.onNodeWithTag(PANEL_TABS_TAG).fetchSemanticsNode().boundsInRoot
        for (tab in listOf("Changes", "Files", "Terminal")) {
            val pillBounds = pill(tab).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            assertTrue("$tab right (${pillBounds.right}) fits within tab strip right (${tabsBounds.right})", pillBounds.right <= tabsBounds.right + 1f)
        }
    }

    @Test
    @Config(qualifiers = "w412dp-h915dp")
    fun theSessionMenuOpensTheTerminal() {
        show()
        compose.onNode(hasContentDescription(MENU)).performClick()
        compose.onNodeWithText("Open Machine Terminal").performClick()
        awaitText("Create new terminal")
        compose.onNodeWithText("Create new terminal").assertIsDisplayed()
        pill("Terminal").assert(isSelected())
    }

    @Test
    @Config(qualifiers = "w412dp-h915dp")
    fun aRotationToLargeKeepsTheTabsTheOneShownEachScrollAndTheTerminal() {
        val content = show()
        openTabs()

        cross("w1280dp-h800dp", content)

        assertTabsKept()
    }

    @Test
    @Config(qualifiers = "w1280dp-h900dp")
    fun aResizeWithoutARecreationKeepsTheTabsTheOneShownEachScrollAndTheTerminal() {
        var width by mutableStateOf(412)
        showResizable { width }
        openTabs()

        for (next in listOf(673, 900, 1280, 412)) {
            width = next
            compose.waitForIdle()
            assertTabsKept()
            pill("Terminal").performClick()
            compose.waitForIdle()
        }
    }

    @Test
    @Config(qualifiers = "w412dp-h915dp")
    fun theChatThePageCoveredKeepsItsScrollWhenThePanelCloses() {
        show(transcript = MESSAGES)
        compose.onNodeWithTag(TRANSCRIPT).performScrollToNode(hasText("Message 0"))
        compose.onNodeWithText("Message 0").assertIsDisplayed()
        openChanges()
        compose.onNode(hasContentDescription(CLOSE) and inPanel).performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Message 0").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "w673dp-h841dp")
    fun atMediumATapOnBlankPanelSpaceKeepsTheOverlayOpen() {
        show(listing = EMPTY_LISTING)
        openChanges()
        compose.onNode(hasContentDescription(ADD)).performClick()
        compose.onNodeWithText("Browse the session's workspace").performClick()
        awaitText("No files in this workspace.")
        compose.onRoot().performTouchInput { click(Offset(600f, 700f)) }
        compose.waitForIdle()
        panel()
        pill("Files").assert(isSelected())
    }

    @Test
    @Config(qualifiers = "w412dp-h915dp")
    fun afterARecreationBackClosesTheSidebarsSheetBeforeTheFilesViewer() {
        val content = show()
        openChanges()
        compose.onNode(hasContentDescription(ADD)).performClick()
        compose.onNodeWithText("Browse the session's workspace").performClick()
        awaitText("f00.txt")
        compose.onNodeWithText("f00.txt").performClick()
        awaitUntil("the viewer to open") { chat.files.state.value.open != null }
        sheetOpen = true
        compose.waitForIdle()

        cross("w412dp-h915dp", content)
        back()

        assertTrue("Back closes the sheet over the content first", !sheetOpen)
        assertTrue("the viewer stays open", chat.files.state.value.open != null)
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    @Config(qualifiers = "w673dp-h841dp")
    fun atMediumAPermissionUnderTheOverlayLeavesFilesSearchItsFocusAndItsEnter() {
        focusFilesSearch()
        askPermission()
        search().assertIsFocused()
        compose.onNode(isFocused()).performKeyInput { pressKey(Key.Enter) }
        compose.waitForIdle()
        assertNull("Enter meant for Files answered the hidden permission", daemon.responses.poll(QUIET_MS, TimeUnit.MILLISECONDS))
        search().assertIsFocused()
        repeat(12) {
            compose.onNode(isFocused()).performKeyInput { pressKey(Key.Tab) }
            compose.waitForIdle()
            assertTrue("Tab moved focus into the covered chat", compose.onAllNodes(isFocused() and !inPanel).fetchSemanticsNodes().isEmpty())
        }
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    @Config(qualifiers = "w673dp-h841dp")
    fun atMediumAPermissionFocusedBeforeTheOverlayOpensTakesNoEnterUnderIt() {
        show()
        askPermission()
        awaitUntil("the prompt to take focus") { compose.onAllNodes(isFocused()).fetchSemanticsNodes().isNotEmpty() }
        openChanges()
        compose.onRoot().performKeyInput { pressKey(Key.Enter) }
        compose.waitForIdle()
        assertNull("Enter answered the permission under the overlay", daemon.responses.poll(QUIET_MS, TimeUnit.MILLISECONDS))
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    @Config(qualifiers = "w412dp-h915dp")
    fun aPermissionArrivingUnderAHomeSheetTakesNoFocusAndAnswersNoEnter() {
        show()
        sheetOpen = true
        compose.waitForIdle()
        askPermission()
        compose.onRoot().performKeyInput { pressKey(Key.Enter) }
        compose.waitForIdle()
        assertNull("Enter answered a permission that arrived under a Home sheet", daemon.responses.poll(QUIET_MS, TimeUnit.MILLISECONDS))
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    @Config(qualifiers = "w412dp-h915dp")
    fun aPermissionArrivingUnderAChatSheetTakesNoFocusAndAnswersNoEnter() {
        show()
        compose.onNode(hasContentDescription("Session menu")).performClick()
        compose.waitForIdle()
        askPermission()
        compose.onRoot().performKeyInput { pressKey(Key.Enter) }
        compose.waitForIdle()
        assertNull("Enter answered a permission that arrived under a ChatScreen sheet", daemon.responses.poll(QUIET_MS, TimeUnit.MILLISECONDS))
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    @Config(qualifiers = "w412dp-h915dp")
    fun aPermissionArrivingUnderAnOpenDrawerTakesNoFocusAndAnswersNoEnter() {
        show()
        compose.onNode(hasContentDescription("Toggle sidebar")).performClick()
        compose.waitForIdle()
        compose.onNodeWithTag(SIDEBAR_TAG).assertIsDisplayed()
        askPermission()
        assertTrue(
            "a permission under an open drawer must not focus the chat",
            compose.onAllNodes(isFocused() and !hasAnyAncestor(hasTestTag(SIDEBAR_TAG))).fetchSemanticsNodes().isEmpty(),
        )
        compose.onRoot().performKeyInput { pressKey(Key.Enter) }
        compose.waitForIdle()
        assertNull("Enter answered a permission that arrived under an open drawer", daemon.responses.poll(QUIET_MS, TimeUnit.MILLISECONDS))
    }

    @Test
    @Config(qualifiers = "w900dp-h600dp")
    fun besideTheChatAnArrivingPermissionLeavesTheFocusedFilesSearchAlone() {
        focusFilesSearch()
        askPermission()
        search().assertIsFocused()
    }

    @Test
    @Config(qualifiers = "w412dp-h915dp")
    fun aPaneKeepsItsScrollWhenThePanelClosesAndOpensAgain() {
        show()
        openChanges()
        openFiles()
        compose.onNode(hasScrollToIndexAction() and inPanel).performScrollToNode(hasText(LAST_FILE))
        val scrolled = topFile()
        assertTrue("the tree scrolled", scrolled != "f00.txt")
        compose.onNode(hasContentDescription(CLOSE) and inPanel).performClick()
        compose.waitForIdle()
        assertPanelClosed("the back arrow")

        openChanges()
        pill("Files").performClick()
        awaitText(scrolled)
        assertEquals("the tree keeps its scroll", scrolled, topFile())
    }

    @Test
    @Config(qualifiers = "w412dp-h915dp")
    fun theMessageTheReaderLeftStaysInPlaceWhileRowsArriveUnderThePage() {
        show(transcript = MESSAGES)
        daemon.notify("""{"type":"droid_working_state_changed","newState":"streaming_assistant_message"}""")
        awaitUntil("the turn to start") { chat.state.value.working }
        compose.onNodeWithTag(TRANSCRIPT).performTouchInput { swipeDown() }
        compose.waitForIdle()
        val message = compose.onAllNodes(hasText("Message ", substring = true) and hasAnyAncestor(hasTestTag(TRANSCRIPT)))
            .fetchSemanticsNodes()
            .sortedBy { it.boundsInRoot.top }
            .let { it[it.size / 2] }
        val read = message.config[SemanticsProperties.Text].single().text
        val top = message.boundsInRoot.top
        assertTrue("the reader scrolled back", read != "Message 39")
        openChanges()
        for (i in 0 until 5) daemon.notify("""{"type":"assistant_text_delta","messageId":"a$i","blockIndex":0,"textDelta":"Reply $i"}""")
        awaitUntil("the new rows") { chat.state.value.transcript.count { it is TranscriptItem.AssistantText } == 5 }
        compose.onNode(hasContentDescription(CLOSE) and inPanel).performClick()
        compose.waitForIdle()
        compose.onNodeWithText(read).assertIsDisplayed()
        assertEquals("$read stays where the reader left it", top, compose.onNodeWithText(read).fetchSemanticsNode().boundsInRoot.top)
    }

    @OptIn(ExperimentalTestApi::class, ExperimentalComposeUiApi::class)
    @Test
    @Config(qualifiers = "w900dp-h600dp")
    fun besideTheChatLeavingThePanelForAChatControlLeavesAPendingPermissionUnfocused() {
        show()
        askPermission()
        openChanges()
        openFiles()
        search().requestFocus()
        compose.waitForIdle()
        search().assertIsFocused()
        // Keyboard mode, where the chat's buttons can take focus as they do for a hardware keyboard.
        compose.runOnIdle { inputMode.requestInputMode(InputMode.Keyboard) }
        val menu = compose.onNode(hasContentDescription(MENU))
        menu.requestFocus()
        compose.waitForIdle()
        menu.assertIsFocused()
        compose.onNode(isFocused()).performKeyInput { pressKey(Key.Enter) }
        compose.waitForIdle()
        assertNull("Enter meant for the session menu answered the permission", daemon.responses.poll(QUIET_MS, TimeUnit.MILLISECONDS))
    }

    @Test
    @Config(qualifiers = "w900dp-h600dp")
    fun theReviewChipOpensUncommittedAfterAnotherScopeWasPicked() {
        show()
        openChanges()
        pickCommitted()
        review()
        assertUncommitted("the chip beside the open panel")

        pickCommitted()
        compose.onNode(hasContentDescription(CLOSE) and inPanel).performClick()
        compose.waitForIdle()
        assertPanelClosed("the close button")
        review()
        assertUncommitted("the chip after the panel closed")
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    @Config(qualifiers = "w1280dp-h900dp")
    fun aPermissionThatArrivedUnderTheOverlayTakesNoFocusWhenAResizeDocksThePanel() {
        var width by mutableStateOf(673)
        showResizable { width }
        openChanges()
        openFiles()
        askPermission()
        search().requestFocus()
        compose.waitForIdle()
        search().assertIsFocused()

        width = 900
        compose.waitForIdle()
        search().assertIsFocused()
        compose.onNode(isFocused()).performKeyInput { pressKey(Key.Enter) }
        compose.waitForIdle()
        assertNull("Enter meant for Files answered the permission after the panel docked", daemon.responses.poll(QUIET_MS, TimeUnit.MILLISECONDS))
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    @Config(qualifiers = "w1280dp-h900dp")
    fun aFocusedPermissionCoveredByFilesOverlayDoesNotStealFocusWhenResizeDocksThePanel() {
        var width by mutableStateOf(673)
        showResizable { width }
        askPermission()
        awaitUntil("permission to take focus") { compose.onAllNodes(isFocused()).fetchSemanticsNodes().isNotEmpty() }

        openChanges()
        openFiles()
        search().requestFocus()
        compose.waitForIdle()
        search().assertIsFocused()

        width = 900
        compose.waitForIdle()
        search().assertIsFocused()
        compose.onNode(isFocused()).performKeyInput { pressKey(Key.Enter) }
        compose.waitForIdle()
        assertNull("Enter meant for Files search approved the uncovered permission after docking", daemon.responses.poll(QUIET_MS, TimeUnit.MILLISECONDS))
    }

    @Test
    @Config(qualifiers = "w900dp-h600dp")
    fun theReviewChipKeepsTheCommitDraftOpenOrAfterThePanelCloses() {
        show()
        openChanges()
        compose.onNode(hasContentDescription("More changes actions") and inPanel).performClick()
        compose.onNodeWithText("Commit changes…").performClick()
        compose.onNode(hasSetTextAction() and inPanel).performTextInput(DRAFT)
        review()
        compose.onNodeWithText(DRAFT).assertIsDisplayed()

        compose.onNode(hasContentDescription(CLOSE) and inPanel).performClick()
        compose.waitForIdle()
        assertPanelClosed("the close button")
        review()
        compose.onNodeWithText(DRAFT).assertIsDisplayed()

        pickCommitted()
        compose.onNode(hasContentDescription(CLOSE) and inPanel).performClick()
        compose.waitForIdle()
        assertPanelClosed("the close button on another scope")
        review()
        compose.onNodeWithText(DRAFT).assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "w412dp-h915dp")
    fun terminalScrollbackSurvivesAClassChange() {
        val content = show()
        compose.onNode(hasContentDescription(MENU)).performClick()
        compose.onNodeWithText("Open Machine Terminal").performClick()
        awaitText("Create new terminal")
        compose.onNodeWithText("Create new terminal").performClick()
        awaitUntil("a terminal to start") { creates() == 1 }
        val tab = chat.terminals.state.value.tabs.single()
        val lines = (0 until 120).joinToString("\\r\\n") { "hist-%03d".format(it) } + "\\r\\n"
        daemon.notify("""{"type":"daemon.terminal_data","terminalId":"${tab.id}","data":"$lines"}""")
        awaitUntil("scrollback to fill") {
            val emu = findTerminalView()?.currentSession?.emulator
            emu != null && emu.screen.activeTranscriptRows >= 60
        }
        val before = findTerminalView()!!
        compose.runOnUiThread {
            before.topRow = -40
            before.invalidate()
        }
        compose.waitForIdle()
        val visibleBefore = visibleText(before)
        assertTrue("history lines are visible before crossing", visibleBefore.contains("hist-0"))
        assertFalse("bottom line is off screen before crossing", visibleBefore.contains("hist-119"))

        cross("w900dp-h600dp", content)
        awaitText("Terminal 1")
        awaitUntil("new TerminalView to attach and lay out") {
            val v = findTerminalView()
            v != null && v.width > 0 && v.currentSession?.emulator != null
        }
        val after = findTerminalView()!!
        val visibleAfter = visibleText(after)
        assertTrue("crossing a class must keep scrollback (topRow=${after.topRow})", after.topRow < 0)
        assertTrue("history lines stay visible after crossing", visibleAfter.contains("hist-0"))
        assertFalse("bottom line stays off screen after crossing", visibleAfter.contains("hist-119"))
    }

    @Test
    @Config(qualifiers = "w412dp-h915dp")
    fun changesOpensDirectlyWhenTheWorkingTreeIsClean() {
        showWith(
            ScriptedDaemon(
                "[]",
                gitDiff = CLEAN_DIFF,
                answers = mapOf("daemon.list_files" to EMPTY_LISTING, "daemon.list_terminals" to """{"terminals":[]}"""),
            ),
            waitForDiff = true,
        )
        assertTrue("clean working tree has no Review chip", compose.onAllNodesWithText("Review").fetchSemanticsNodes().isEmpty())

        compose.onNode(hasContentDescription(SHOW_PANEL)).performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Open panel").assertIsDisplayed()
        compose.onNodeWithText("Review the session's code changes").performClick()
        compose.waitForIdle()
        awaitText("Branch", substring = true)
        panel()
        assertEquals("never had to open Terminal", 0, creates())

        compose.onNode(hasContentDescription(CLOSE) and inPanel).performClick()
        compose.waitForIdle()
        assertPanelClosed("Close")
        compose.onNode(hasContentDescription(SHOW_PANEL)).performClick()
        compose.waitForIdle()
        awaitText("Branch", substring = true)
        panel()
    }

    @Test
    @Config(qualifiers = "w412dp-h915dp")
    fun changesOpensDirectlyWhenDiffLookupFails() {
        showWith(
            ScriptedDaemon(
                "[]",
                failing = setOf("daemon.get_git_diff"),
                answers = mapOf("daemon.list_files" to EMPTY_LISTING, "daemon.list_terminals" to """{"terminals":[]}"""),
            ),
            waitForDiff = false,
        )
        awaitUntil("diff error to land") { chat.changes.state.value.error != null }
        compose.waitForIdle()
        assertTrue("failed diff has no Review chip", compose.onAllNodesWithText("Review").fetchSemanticsNodes().isEmpty())

        compose.onNode(hasContentDescription(SHOW_PANEL)).performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Review the session's code changes").performClick()
        compose.waitForIdle()
        awaitText("Retry")
        panel()
    }

    @Test
    @Config(qualifiers = "w412dp-h915dp")
    fun processDeathKeepsAnUnsavedFileEditAndTheSelectedShell() {
        val fileDaemon = ScriptedDaemon(
            "[]",
            gitDiff = DIFF,
            answers = mapOf(
                "daemon.list_files" to """{"files":["app/Main.kt"],"totalFiles":1,"truncated":false}""",
                "daemon.get_workspace_file_content" to """{"path":"app/Main.kt","content":"val x = 1\n","byteLength":10,"isBinary":false,"fingerprint":"fp-1"}""",
                "daemon.write_workspace_file_content" to """{"path":"app/Main.kt","byteLength":17,"fingerprint":"fp-2"}""",
                "daemon.list_terminals" to """{"terminals":[{"id":"term-1","cols":80,"rows":24,"state":{"serialized":"one$ ","plainText":"one$ ","cols":80,"rows":24}},{"id":"term-2","cols":80,"rows":24,"state":{"serialized":"two$ ","plainText":"two$ ","cols":80,"rows":24}}]}""",
            ),
        )
        val content = showWith(fileDaemon, waitForDiff = true)
        openChanges()
        compose.onNode(hasContentDescription(ADD)).performClick()
        compose.onNodeWithText("Browse the session's workspace").performClick()
        awaitText("app")
        compose.onNodeWithText("app").performClick()
        awaitText("Main.kt")
        compose.onNodeWithText("Main.kt").performClick()
        awaitText("Edit")
        compose.onNodeWithText("Edit").performClick()
        compose.waitForIdle()
        compose.onNode(hasSetTextAction() and inPanel).performTextInput("val y = 2\n")
        compose.waitForIdle()
        assertTrue("unsaved edit exists before process death", chat.files.hasUnsavedEdit())

        compose.onNode(hasContentDescription(ADD)).performClick()
        compose.onNodeWithText("A shell on the session computer").performClick()
        awaitText("Terminal 2")
        compose.onNodeWithText("Terminal 2").performClick()
        compose.waitForIdle()
        assertEquals("term-2", chat.terminals.state.value.selected)
        pill("Files").performClick()
        compose.waitForIdle()

        simulateProcessDeath(fileDaemon, content)
        awaitText("Save")
        assertTrue("unsaved edit survives process death", chat.files.hasUnsavedEdit())
        assertTrue("restored draft contains typed text", chat.files.editor.text.toString().contains("val y = 2"))

        compose.onNodeWithText("Save").performClick()
        awaitUntil("save call") { fileDaemon.calls.any { it.first == "daemon.write_workspace_file_content" } }
        val write = fileDaemon.calls.last { it.first == "daemon.write_workspace_file_content" }.second
        assertEquals("fp-1", write["baseFingerprint"]?.jsonPrimitive?.content)
        assertTrue("saved text contains restored draft", write["content"]?.jsonPrimitive?.content?.contains("val y = 2") == true)

        pill("Terminal").performClick()
        awaitUntil("terminals rediscovered") { chat.terminals.state.value.tabs.size == 2 }
        assertEquals("selected remote shell survives process death", "term-2", chat.terminals.state.value.selected)
    }

    @Test
    @Config(qualifiers = "w412dp-h915dp")
    fun processDeathKeepsALargeUnsavedFileEdit() {
        val original = ("a".repeat(79) + "\n").repeat(1_000)
        val jsonContent = original.replace("\n", "\\n")
        val fileDaemon = ScriptedDaemon(
            "[]",
            gitDiff = DIFF,
            answers = mapOf(
                "daemon.list_files" to """{"files":["app/Big.kt"],"totalFiles":1,"truncated":false}""",
                "daemon.get_workspace_file_content" to """{"path":"app/Big.kt","content":"$jsonContent","byteLength":${original.length},"isBinary":false,"fingerprint":"fp-big"}""",
                "daemon.write_workspace_file_content" to """{"path":"app/Big.kt","byteLength":${original.length + 12},"fingerprint":"fp-big-2"}""",
                "daemon.list_terminals" to """{"terminals":[]}""",
            ),
        )
        val content = showWith(fileDaemon, waitForDiff = true)
        openChanges()
        compose.onNode(hasContentDescription(ADD)).performClick()
        compose.onNodeWithText("Browse the session's workspace").performClick()
        awaitText("app")
        compose.onNodeWithText("app").performClick()
        awaitText("Big.kt")
        compose.onNodeWithText("Big.kt").performClick()
        awaitText("Edit")
        compose.onNodeWithText("Edit").performClick()
        compose.waitForIdle()
        compose.runOnUiThread { chat.files.editor.edit { replace(0, 0, "EXTRA_LINE\n") } }
        compose.waitForIdle()
        assertTrue("large unsaved edit exists before process death", chat.files.hasUnsavedEdit())

        simulateProcessDeath(fileDaemon, content)
        awaitText("Save")
        assertTrue("large unsaved edit survives process death", chat.files.hasUnsavedEdit())
        assertTrue("restored draft contains typed prefix", chat.files.editor.text.toString().startsWith("EXTRA_LINE\n"))

        compose.onNodeWithText("Save").performClick()
        awaitUntil("save call for large edit") { fileDaemon.calls.any { it.first == "daemon.write_workspace_file_content" } }
        val write = fileDaemon.calls.last { it.first == "daemon.write_workspace_file_content" }.second
        assertEquals("fp-big", write["baseFingerprint"]?.jsonPrimitive?.content)
        assertTrue("saved text contains restored prefix", write["content"]?.jsonPrimitive?.content?.startsWith("EXTRA_LINE\n") == true)

        val spillDir = File(ApplicationProvider.getApplicationContext<Application>().noBackupFilesDir, PANEL_DRAFTS_DIR)
        awaitUntil("spill file is deleted after restore and save") { spillDir.listFiles().orEmpty().isEmpty() }

        awaitText("Edit")
        compose.onNodeWithText("Edit").performClick()
        compose.waitForIdle()
        compose.runOnUiThread { chat.files.editor.edit { replace(0, 0, "SECOND_EDIT\n") } }
        compose.waitForIdle()
        compose.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
        compose.activityRule.scenario.onActivity { activity ->
            InstrumentationRegistry.getInstrumentation().callActivityOnSaveInstanceState(activity, Bundle())
        }
        awaitUntil("spill file written on Activity background save") { spillDir.listFiles().orEmpty().count { it.name.endsWith(".json") } == 1 }

        compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        compose.waitForIdle()
        awaitText("Save")
        compose.onNodeWithText("Cancel").performClick()
        awaitText("Save changes before closing the editor?")
        compose.onNodeWithText("Discard").performClick()
        compose.waitForIdle()
        assertEquals("Discard keeps spill while prior saved state still references it", 1, spillDir.listFiles().orEmpty().count { it.name.endsWith(".json") })

        compose.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
        compose.activityRule.scenario.onActivity { activity ->
            InstrumentationRegistry.getInstrumentation().callActivityOnSaveInstanceState(activity, Bundle())
        }
        awaitUntil("spill file is deleted once a newer saved state drops editing") { spillDir.listFiles().orEmpty().isEmpty() }
    }

    @Test
    fun sessionPanelSavedHandlesSpillFailureCorruptAndStaleSpills() {
        val base = File(ApplicationProvider.getApplicationContext<Application>().noBackupFilesDir, "panel-drafts-test")
        base.mkdirs()
        cleanups += { base.deleteRecursively() }

        val blocker = File(base, "not-a-dir").apply { writeText("x") }
        val bigFile = SavedOpenFile(
            path = "app/Big.kt",
            editing = true,
            originalContent = "a".repeat(80_000),
            fingerprint = "fp-1",
            draft = "b".repeat(80_000),
        )
        val session1 = SessionKey(MachineId("m1"), "sess-1")
        val failSaved = SessionPanelSaved(pendingFile = bigFile, pendingTerminal = "term-9", spillDir = blocker, session = session1, taskId = 1).save()
        val failRestored = SessionPanelSaved.restore(failSaved.values, blocker, session1, taskId = 1)
        val failFiles = FilesController(SESSION, { error("offline") }, MutableStateFlow(false), scope)
        val failTerminals = TerminalController(SESSION, MutableStateFlow(null), MutableStateFlow(null), scope)
        failRestored.attach(failFiles, failTerminals)
        awaitUntil("failed spill restore settles without editing") {
            failFiles.state.value.open?.path == "app/Big.kt" && !failFiles.state.value.open!!.editing && failRestored.save().values == listOf("term-9", "app/Big.kt", "0", "")
        }

        val spillDir = File(base, "spills").apply { mkdirs() }
        val corruptKey = SpillKey.create(1, session1)
        val corrupt = File(spillDir, corruptKey.fileName).apply { writeText("{bad json") }
        val restoredCorrupt = SessionPanelSaved.restore(listOf("term-9", "app/Big.kt", "1", corruptKey.fileName), spillDir, session1, taskId = 1)
        val corruptFiles = FilesController(SESSION, { error("offline") }, MutableStateFlow(false), scope)
        val corruptTerminals = TerminalController(SESSION, MutableStateFlow(null), MutableStateFlow(null), scope)
        restoredCorrupt.attach(corruptFiles, corruptTerminals)
        awaitUntil("corrupt spill file deleted on restore") { !corrupt.exists() }
        assertEquals(listOf("term-9", "app/Big.kt", "0", ""), restoredCorrupt.save().values)

        val restoredTruncated = SessionPanelSaved.restore(listOf("term-9"), spillDir, session1, taskId = 1)
        assertEquals(listOf("term-9"), restoredTruncated.save().values)

        val liveTaskSpill = File(spillDir, SpillKey.create(7, SessionKey(MachineId("m1"), "sess-live")).fileName).apply { writeText("{}") }
        val deadTaskSpill = File(spillDir, SpillKey.create(99, SessionKey(MachineId("m1"), "sess-dead")).fileName).apply { writeText("{}") }
        val legacySpill = File(spillDir, "legacy.json").apply { writeText("{}") }
        runBlocking { PanelDraftSpills.reapUnreferencedSpills(spillDir, unloadedTaskIds = setOf(7)) }
        assertTrue("live-task spill survives cold-start reap", liveTaskSpill.exists())
        assertFalse("dead-task spill is reaped immediately", deadTaskSpill.exists())
        assertFalse("legacy spill without a task id is reaped immediately", legacySpill.exists())
    }

    @Test
    fun savedPanelStateNeverPutsFileContentsInTheBundle() {
        val spillDir = File(ApplicationProvider.getApplicationContext<Application>().noBackupFilesDir, "panel-drafts-bundle-test")
        spillDir.mkdirs()
        cleanups += { spillDir.deleteRecursively() }

        val smallEdit = SavedOpenFile(
            path = "app/Main.kt",
            editing = true,
            originalContent = "val x = 1\n",
            fingerprint = "fp-1",
            draft = "SECRET_DRAFT_LINE\nval x = 1\n",
        )
        val bundleSession = SessionKey(MachineId("m1"), "sess-bundle")
        val savedSmall = SessionPanelSaved(pendingFile = smallEdit, pendingTerminal = "term-1", spillDir = spillDir, session = bundleSession, taskId = 1).save().values
        assertTrue("small edit must not put original content in the Bundle", savedSmall.none { it.contains("val x = 1") })
        assertTrue("small edit must not put draft text in the Bundle", savedSmall.none { it.contains("SECRET_DRAFT_LINE") })

        val mediumEdit = SavedOpenFile(
            path = "app/Medium.kt",
            editing = true,
            originalContent = "a".repeat(60_000),
            fingerprint = "fp-med",
            draft = "b".repeat(65_000),
        )
        val savedMedium = SessionPanelSaved(pendingFile = mediumEdit, pendingTerminal = "term-2", spillDir = spillDir, session = bundleSession, taskId = 1).save().values
        val bundleChars = savedMedium.sumOf { it.length }
        assertTrue("Bundle must hold only path, flag, and spill ref (chars=$bundleChars)", bundleChars < 512)
        val restored = SessionPanelSaved.restore(savedMedium, spillDir, bundleSession, taskId = 1)
        val files = FilesController(SESSION, { error("offline") }, MutableStateFlow(false), scope)
        val terminals = TerminalController(SESSION, MutableStateFlow(null), MutableStateFlow(null), scope)
        restored.attach(files, terminals)
        awaitUntil("medium edit restored asynchronously from spill") {
            files.state.value.open?.path == "app/Medium.kt" &&
                files.state.value.open?.editing == true &&
                files.state.value.open?.view is dev.parthd.android.chat.files.FileView.Text
        }
        assertEquals("b".repeat(65_000), files.editor.text.toString())
    }

    @Test
    @Config(qualifiers = "w412dp-h915dp")
    fun saveAfterBackgroundStateKeepsSpillAndMissingSpillKeepsOpenFilePath() {
        val original = ("a".repeat(79) + "\n").repeat(1_000)
        val jsonContent = original.replace("\n", "\\n")
        val fileDaemon = ScriptedDaemon(
            "[]",
            gitDiff = DIFF,
            answers = mapOf(
                "daemon.list_files" to """{"files":["app/Big.kt"],"totalFiles":1,"truncated":false}""",
                "daemon.get_workspace_file_content" to """{"path":"app/Big.kt","content":"$jsonContent","byteLength":${original.length},"isBinary":false,"fingerprint":"fp-big"}""",
                "daemon.write_workspace_file_content" to """{"path":"app/Big.kt","byteLength":${original.length + 13},"fingerprint":"fp-big-2"}""",
                "daemon.list_terminals" to """{"terminals":[]}""",
            ),
        )
        showWith(fileDaemon, waitForDiff = true)
        openChanges()
        compose.onNode(hasContentDescription(ADD)).performClick()
        compose.onNodeWithText("Browse the session's workspace").performClick()
        awaitText("app")
        compose.onNodeWithText("app").performClick()
        awaitText("Big.kt")
        compose.onNodeWithText("Big.kt").performClick()
        awaitText("Edit")
        compose.onNodeWithText("Edit").performClick()
        compose.waitForIdle()
        compose.runOnUiThread { chat.files.editor.edit { replace(0, 0, "PENDING_EDIT\n") } }
        compose.waitForIdle()

        val spillDir = File(ApplicationProvider.getApplicationContext<Application>().noBackupFilesDir, PANEL_DRAFTS_DIR)
        compose.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
        compose.activityRule.scenario.onActivity { activity ->
            InstrumentationRegistry.getInstrumentation().callActivityOnSaveInstanceState(activity, Bundle())
        }
        awaitUntil("spill file exists after background save") { spillDir.listFiles().orEmpty().count { it.name.endsWith(".json") } == 1 }

        compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        compose.waitForIdle()
        awaitText("Save")
        compose.onNodeWithText("Save").performClick()
        awaitUntil("save call completes") { fileDaemon.calls.any { it.first == "daemon.write_workspace_file_content" } && !chat.files.hasUnsavedEdit() }
        compose.waitForIdle()
        assertEquals("Save must not delete the spill still referenced by Android saved state", 1, spillDir.listFiles().orEmpty().count { it.name.endsWith(".json") })

        val spillTestDir = File(ApplicationProvider.getApplicationContext<Application>().noBackupFilesDir, "panel-drafts-missing-test").apply { mkdirs() }
        cleanups += { spillTestDir.deleteRecursively() }
        val missingSession = SessionKey(MachineId("m1"), "sess-missing")
        val saved = SessionPanelSaved(
            pendingFile = SavedOpenFile("app/Big.kt", editing = true, originalContent = original, fingerprint = "fp-big", draft = "PENDING_EDIT\n$original"),
            pendingTerminal = "term-1",
            spillDir = spillTestDir,
            session = missingSession,
            taskId = 1,
        ).save().values
        awaitUntil("spill written before deleting it") { spillTestDir.listFiles().orEmpty().any { it.name.endsWith(".json") } }
        spillTestDir.listFiles()?.forEach { it.delete() }
        val restored = SessionPanelSaved.restore(saved, spillTestDir, missingSession, taskId = 1)
        val files = FilesController(SESSION, { error("offline") }, MutableStateFlow(false), scope)
        val terminals = TerminalController(SESSION, MutableStateFlow(null), MutableStateFlow(null), scope)
        restored.attach(files, terminals)
        awaitUntil("missing spill restore finishes") {
            files.state.value.open?.path == "app/Big.kt" && restored.save().values == listOf("term-1", "app/Big.kt", "0", "")
        }
        assertFalse("missing spill reopens viewer without editing", files.state.value.open?.editing == true)
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    @Config(qualifiers = "w1280dp-h900dp")
    fun aPermissionThatArrivedUnderTheCompactPageTakesNoFocusWhenAResizeDocksThePanel() {
        var width by mutableStateOf(412)
        showResizable { width }
        openChanges()
        askPermission()

        width = 900
        compose.waitForIdle()
        compose.onRoot().performKeyInput { pressKey(Key.Enter) }
        compose.waitForIdle()
        assertNull("Enter must not answer a permission that arrived under the Compact page", daemon.responses.poll(QUIET_MS, TimeUnit.MILLISECONDS))
    }

    @Test
    @Config(qualifiers = "w412dp-h915dp")
    fun processDeathWhileOfflineRestoresEditAndSelectedShellOnReconnect() {
        val fileDaemon = ScriptedDaemon(
            "[]",
            gitDiff = DIFF,
            answers = mapOf(
                "daemon.list_files" to """{"files":["app/Main.kt"],"totalFiles":1,"truncated":false}""",
                "daemon.get_workspace_file_content" to """{"path":"app/Main.kt","content":"val x = 1\n","byteLength":10,"isBinary":false,"fingerprint":"fp-1"}""",
                "daemon.list_terminals" to """{"terminals":[{"id":"term-1","cols":80,"rows":24,"state":{"serialized":"one$ ","plainText":"one$ ","cols":80,"rows":24}},{"id":"term-2","cols":80,"rows":24,"state":{"serialized":"two$ ","plainText":"two$ ","cols":80,"rows":24}}]}""",
            ),
        )
        val content = showWith(fileDaemon, waitForDiff = true)
        openChanges()
        compose.onNode(hasContentDescription(ADD)).performClick()
        compose.onNodeWithText("Browse the session's workspace").performClick()
        awaitText("app")
        compose.onNodeWithText("app").performClick()
        awaitText("Main.kt")
        compose.onNodeWithText("Main.kt").performClick()
        awaitText("Edit")
        compose.onNodeWithText("Edit").performClick()
        compose.waitForIdle()
        compose.onNode(hasSetTextAction() and inPanel).performTextInput("val offline = true\n")
        compose.waitForIdle()

        compose.onNode(hasContentDescription(ADD)).performClick()
        compose.onNodeWithText("A shell on the session computer").performClick()
        awaitText("Terminal 2")
        compose.onNodeWithText("Terminal 2").performClick()
        compose.waitForIdle()
        pill("Files").performClick()
        compose.waitForIdle()

        val connections = simulateProcessDeathOffline(content)
        awaitText("Save")
        assertTrue("edit restored even before reconnect", chat.files.hasUnsavedEdit())
        assertTrue("draft present while offline", chat.files.editor.text.toString().contains("val offline = true"))

        pill("Terminal").performClick()
        compose.waitForIdle()
        val reconnected = runBlocking { daemons.connect(fileDaemon) }
        connections.value = mapOf(MachineId("box") to reconnected)
        awaitUntil("terminals rediscovered after reconnect") { chat.terminals.state.value.tabs.size == 2 }
        assertEquals("selected shell restored on cold reconnect", "term-2", chat.terminals.state.value.selected)
    }

    @Test
    fun panelStateSaverAndReopenHandleRoundTripAndMalformedSavedLists() {
        val scope = SaverScope { true }
        val fresh = PanelState()
        assertFalse("reopen returns false with no open tabs", fresh.reopen())

        fresh.open(PanelTab.Changes)
        fresh.open(PanelTab.Files)
        fresh.close()
        val saved = with(PanelState.Saver) { scope.save(fresh) }!!
        val restored = PanelState.Saver.restore(saved)!!
        assertNull("panel stays closed after restore", restored.shown)
        assertEquals(listOf(PanelTab.Changes, PanelTab.Files), restored.tabs)
        assertTrue("reopen returns true once tabs exist", restored.reopen())
        assertEquals("reopen restores lastShown", PanelTab.Files, restored.shown)

        val empty = PanelState.Saver.restore(ArrayList())!!
        assertNull(empty.shown)
        assertEquals(emptyList<PanelTab>(), empty.tabs)
        assertFalse(empty.reopen())

        val unknown = PanelState.Saver.restore(ArrayList(listOf("Unknown", "AlsoUnknown", "Changes", "Nope")))!!
        assertNull(unknown.shown)
        assertEquals(listOf(PanelTab.Changes), unknown.tabs)
        assertTrue(unknown.reopen())
        assertEquals(PanelTab.Changes, unknown.shown)

        val duplicates = PanelState.Saver.restore(ArrayList(listOf("Files", "Files", "Changes", "Files", "Changes", "Files")))!!
        assertEquals(listOf(PanelTab.Changes, PanelTab.Files), duplicates.tabs)
        assertEquals(PanelTab.Files, duplicates.shown)

        val missingShown = PanelState.Saver.restore(ArrayList(listOf("Terminal", "Terminal", "Changes", "Files")))!!
        assertEquals(listOf(PanelTab.Changes, PanelTab.Files), missingShown.tabs)
        assertNull("shown tab missing from tabs falls back to closed", missingShown.shown)
        assertTrue(missingShown.reopen())
        assertEquals("reopen ignores lastShown missing from tabs", PanelTab.Files, missingShown.shown)
        assertEquals(listOf(PanelTab.Changes, PanelTab.Files), missingShown.tabs)

        val missingLast = PanelState.Saver.restore(ArrayList(listOf("Files", "Terminal", "Changes", "Files")))!!
        assertEquals(PanelTab.Files, missingLast.shown)
        missingLast.close()
        assertTrue(missingLast.reopen())
        assertEquals(PanelTab.Files, missingLast.shown)
    }

    @Test
    @Config(qualifiers = "w412dp-h915dp")
    fun cancelAfterProcessDeathRestoreAsksBeforeDroppingTheEdit() {
        val fileDaemon = ScriptedDaemon(
            "[]",
            gitDiff = DIFF,
            answers = mapOf(
                "daemon.list_files" to """{"files":["app/Main.kt"],"totalFiles":1,"truncated":false}""",
                "daemon.get_workspace_file_content" to """{"path":"app/Main.kt","content":"val x = 1\n","byteLength":10,"isBinary":false,"fingerprint":"fp-1"}""",
                "daemon.list_terminals" to """{"terminals":[]}""",
            ),
        )
        val content = showWith(fileDaemon, waitForDiff = true)
        openChanges()
        compose.onNode(hasContentDescription(ADD)).performClick()
        compose.onNodeWithText("Browse the session's workspace").performClick()
        awaitText("app")
        compose.onNodeWithText("app").performClick()
        awaitText("Main.kt")
        compose.onNodeWithText("Main.kt").performClick()
        awaitText("Edit")
        compose.onNodeWithText("Edit").performClick()
        compose.waitForIdle()
        compose.onNode(hasSetTextAction() and inPanel).performTextInput("QAEDIT\n")
        compose.waitForIdle()

        simulateProcessDeath(fileDaemon, content)
        awaitText("Save")
        compose.onNodeWithText("Cancel").performClick()
        awaitText("Save changes before closing the editor?")
        assertTrue("draft kept when Cancel asks first", chat.files.editor.text.toString().contains("QAEDIT"))
    }

    @Test
    @Config(qualifiers = "w412dp-h915dp")
    fun spillsForDifferentMachinesWithTheSameSessionIdDoNotOverwriteEachOther() {
        val spillDir = File(ApplicationProvider.getApplicationContext<Application>().noBackupFilesDir, PANEL_DRAFTS_DIR)
        spillDir.deleteRecursively()
        val fileDaemon = ScriptedDaemon(
            "[]",
            gitDiff = DIFF,
            answers = mapOf(
                "daemon.list_files" to """{"files":["app/Main.kt"],"totalFiles":1,"truncated":false}""",
                "daemon.get_workspace_file_content" to """{"path":"app/Main.kt","content":"val x = 1\n","byteLength":10,"isBinary":false,"fingerprint":"fp-1"}""",
                "daemon.list_terminals" to """{"terminals":[]}""",
            ),
        )
        val connA = runBlocking { daemons.connect(fileDaemon) }
        val connB = runBlocking { daemons.connect(fileDaemon) }
        val chatA = ChatController("machine-a", SESSION, MutableStateFlow(mapOf(MachineId("machine-a") to connA)), syntheticCredentials, broker, scope)
        val chatB = ChatController("machine-b", SESSION, MutableStateFlow(mapOf(MachineId("machine-b") to connB)), syntheticCredentials, broker, scope)
        cleanups += { chatA.close(); chatB.close() }
        runBlocking {
            chatA.status.await { it == ChatStatus.Ready }
            chatB.status.await { it == ChatStatus.Ready }
        }
        var current by mutableStateOf(chatA)
        composeContentSet = true
        compose.setContent {
            FactoryTheme {
                key(current.machineId, current.sessionId) {
                    ChatScreen(current, TITLE, onBack = {})
                }
            }
        }
        compose.waitForIdle()
        compose.runOnUiThread { chatA.files.open("app/Main.kt") }
        awaitUntil("machine-a file loaded") { chatA.files.state.value.open?.view is dev.parthd.android.chat.files.FileView.Text }
        compose.runOnUiThread {
            chatA.files.edit()
            chatA.files.editor.edit { replace(0, length, "DRAFT_MACHINE_A\n") }
        }
        compose.waitForIdle()
        compose.activityRule.scenario.onActivity { activity ->
            InstrumentationRegistry.getInstrumentation().callActivityOnSaveInstanceState(activity, Bundle())
        }
        awaitUntil("machine-a spill written") { spillDir.listFiles().orEmpty().any { it.name.endsWith(".json") } }
        val spillA = spillDir.listFiles().orEmpty().single { it.name.endsWith(".json") }
        val savedA = spillA.readText()
        assertTrue("machine-a spill holds its draft", savedA.contains("DRAFT_MACHINE_A"))

        val spillAName = spillA.name
        current = chatB
        compose.waitForIdle()
        compose.runOnUiThread { chatB.files.open("app/Main.kt") }
        awaitUntil("machine-b file loaded") { chatB.files.state.value.open?.view is dev.parthd.android.chat.files.FileView.Text }
        compose.runOnUiThread {
            chatB.files.edit()
            chatB.files.editor.edit { replace(0, length, "DRAFT_MACHINE_B\n") }
        }
        compose.waitForIdle()
        compose.activityRule.scenario.onActivity { activity ->
            InstrumentationRegistry.getInstrumentation().callActivityOnSaveInstanceState(activity, Bundle())
        }
        awaitUntil("machine-b spill written") { spillDir.listFiles().orEmpty().any { it.name.endsWith(".json") && it.readText().contains("DRAFT_MACHINE_B") } }
        val spillB = spillDir.listFiles().orEmpty().single { it.name.endsWith(".json") && it.readText().contains("DRAFT_MACHINE_B") }
        assertTrue("machine-b uses a distinct filename from machine-a", spillB.name != spillAName)
    }

    @Test
    @Config(qualifiers = "w412dp-h915dp")
    fun leavingASessionAndBackgroundingDeletesItsSavedSpillImmediately() {
        val spillDir = File(ApplicationProvider.getApplicationContext<Application>().noBackupFilesDir, PANEL_DRAFTS_DIR)
        spillDir.deleteRecursively()
        val fileDaemon = ScriptedDaemon(
            "[]",
            gitDiff = DIFF,
            answers = mapOf(
                "daemon.list_files" to """{"files":["app/Main.kt"],"totalFiles":1,"truncated":false}""",
                "daemon.get_workspace_file_content" to """{"path":"app/Main.kt","content":"val x = 1\n","byteLength":10,"isBinary":false,"fingerprint":"fp-1"}""",
                "daemon.list_terminals" to """{"terminals":[]}""",
            ),
        )
        showWith(fileDaemon, waitForDiff = true)
        openChanges()
        compose.onNode(hasContentDescription(ADD)).performClick()
        compose.onNodeWithText("Browse the session's workspace").performClick()
        awaitText("app")
        compose.onNodeWithText("app").performClick()
        awaitText("Main.kt")
        compose.onNodeWithText("Main.kt").performClick()
        awaitText("Edit")
        compose.onNodeWithText("Edit").performClick()
        compose.waitForIdle()
        compose.onNode(hasSetTextAction() and inPanel).performTextInput("ABANDONED_EDIT\n")
        compose.waitForIdle()

        compose.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
        compose.activityRule.scenario.onActivity { activity ->
            InstrumentationRegistry.getInstrumentation().callActivityOnSaveInstanceState(activity, Bundle())
        }
        awaitUntil("spill written on background") { spillDir.listFiles().orEmpty().any { it.name.endsWith(".json") } }

        compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        compose.waitForIdle()
        back()
        awaitText("Save changes before closing the editor?")
        compose.onNodeWithText("Discard").performClick()
        compose.waitForIdle()
        router.requestFromHome(null)
        compose.waitForIdle()

        compose.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
        compose.activityRule.scenario.onActivity { activity ->
            InstrumentationRegistry.getInstrumentation().callActivityOnSaveInstanceState(activity, Bundle())
        }
        awaitUntil("abandoned spill deleted once Home saves state") { spillDir.listFiles().orEmpty().isEmpty() }
    }

    @Test
    @Config(qualifiers = "w412dp-h915dp")
    fun finishingTheActivityDeletesItsSavedSpillImmediately() {
        val spillDir = File(ApplicationProvider.getApplicationContext<Application>().noBackupFilesDir, PANEL_DRAFTS_DIR)
        spillDir.deleteRecursively()
        val fileDaemon = ScriptedDaemon(
            "[]",
            gitDiff = DIFF,
            answers = mapOf(
                "daemon.list_files" to """{"files":["app/Main.kt"],"totalFiles":1,"truncated":false}""",
                "daemon.get_workspace_file_content" to """{"path":"app/Main.kt","content":"val x = 1\n","byteLength":10,"isBinary":false,"fingerprint":"fp-1"}""",
                "daemon.list_terminals" to """{"terminals":[]}""",
            ),
        )
        showWith(fileDaemon, waitForDiff = true)
        openChanges()
        compose.onNode(hasContentDescription(ADD)).performClick()
        compose.onNodeWithText("Browse the session's workspace").performClick()
        awaitText("app")
        compose.onNodeWithText("app").performClick()
        awaitText("Main.kt")
        compose.onNodeWithText("Main.kt").performClick()
        awaitText("Edit")
        compose.onNodeWithText("Edit").performClick()
        compose.waitForIdle()
        compose.onNode(hasSetTextAction() and inPanel).performTextInput("FINISHING_EDIT\n")
        compose.waitForIdle()

        compose.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
        compose.activityRule.scenario.onActivity { activity ->
            InstrumentationRegistry.getInstrumentation().callActivityOnSaveInstanceState(activity, Bundle())
        }
        awaitUntil("spill written on background") { spillDir.listFiles().orEmpty().any { it.name.endsWith(".json") } }

        compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        compose.activityRule.scenario.onActivity { it.finish() }
        compose.activityRule.scenario.moveToState(Lifecycle.State.DESTROYED)
        awaitUntil("spill deleted when Activity finishes") { spillDir.listFiles().orEmpty().isEmpty() }
    }

    @Test
    @Config(qualifiers = "w412dp-h915dp")
    fun unsavedEditIsPersistedInTheBackgroundBeforeActivityStateSave() {
        val spillDir = File(ApplicationProvider.getApplicationContext<Application>().noBackupFilesDir, PANEL_DRAFTS_DIR)
        spillDir.deleteRecursively()
        val fileDaemon = ScriptedDaemon(
            "[]",
            gitDiff = DIFF,
            answers = mapOf(
                "daemon.list_files" to """{"files":["app/Main.kt"],"totalFiles":1,"truncated":false}""",
                "daemon.get_workspace_file_content" to """{"path":"app/Main.kt","content":"val x = 1\n","byteLength":10,"isBinary":false,"fingerprint":"fp-1"}""",
                "daemon.list_terminals" to """{"terminals":[]}""",
            ),
        )
        showWith(fileDaemon, waitForDiff = true)
        openChanges()
        compose.onNode(hasContentDescription(ADD)).performClick()
        compose.onNodeWithText("Browse the session's workspace").performClick()
        awaitText("app")
        compose.onNodeWithText("app").performClick()
        awaitText("Main.kt")
        compose.onNodeWithText("Main.kt").performClick()
        awaitText("Edit")
        compose.onNodeWithText("Edit").performClick()
        compose.waitForIdle()
        compose.onNode(hasSetTextAction() and inPanel).performTextInput("BG_SPILL\n")
        compose.waitForIdle()
        compose.mainClock.advanceTimeBy(PanelDraftSpills.DEBOUNCE_MS + 50)
        compose.waitForIdle()

        awaitUntil("debounced background spill written before onSaveInstanceState") {
            spillDir.listFiles().orEmpty().any { it.name.endsWith(".json") && it.readText().contains("BG_SPILL") }
        }
        val stagedName = spillDir.listFiles().orEmpty().single { it.name.endsWith(".json") }.name
        compose.activityRule.scenario.onActivity { activity ->
            InstrumentationRegistry.getInstrumentation().callActivityOnSaveInstanceState(activity, Bundle())
        }
        compose.waitForIdle()
        assertEquals("onSaveInstanceState adopts the staged spill without rewriting", listOf(stagedName), spillDir.listFiles().orEmpty().map { it.name })
    }

    @Test
    fun saveHandsUnstagedEditToIoWithoutBlockingMainThreadAndReadAwaitsIt() {
        val base = File(ApplicationProvider.getApplicationContext<Application>().noBackupFilesDir, "panel-drafts-async-save-test")
        base.mkdirs()
        cleanups += { base.deleteRecursively() }

        val blocker = File(base, "not-a-dir").apply { writeText("x") }
        val edit = SavedOpenFile(
            path = "app/Main.kt",
            editing = true,
            originalContent = "val x = 1\n",
            fingerprint = "fp-1",
            draft = "UNSTAGED_DRAFT\nval x = 1\n",
        )
        val failSession = SessionKey(MachineId("m1"), "sess-fail")
        val blockerSaved = SessionPanelSaved(spillDir = blocker, session = failSession, taskId = 1, pendingFile = edit, pendingTerminal = "term-9").save()
        assertTrue("save must not touch the filesystem synchronously on main thread", blockerSaved.spillKey != null)
        val failedRestored = SessionPanelSaved.restore(blockerSaved.values, blocker, failSession, taskId = 1)
        val failedFiles = FilesController(SESSION, { error("offline") }, MutableStateFlow(false), scope)
        val failedTerminals = TerminalController(SESSION, MutableStateFlow(null), MutableStateFlow(null), scope)
        failedRestored.attach(failedFiles, failedTerminals)
        awaitUntil("failed async spill settles cleanly without editing") {
            failedFiles.state.value.open?.path == "app/Main.kt" && failedFiles.state.value.open?.editing == false
        }

        val spillDir = File(base, "spills").apply { mkdirs() }
        val pausedIo = kotlinx.coroutines.test.StandardTestDispatcher()
        PanelDraftSpills.ioDispatcher = pausedIo
        cleanups += { PanelDraftSpills.ioDispatcher = Dispatchers.IO }

        val asyncSession = SessionKey(MachineId("m1"), "sess-async")
        val saved = SessionPanelSaved(spillDir = spillDir, session = asyncSession, taskId = 1, pendingFile = edit, pendingTerminal = "term-1").save()
        val spillKey = saved.spillKey
        assertTrue("async save records a spill key immediately", spillKey != null)
        assertTrue("save must write zero files synchronously on main thread", spillDir.listFiles().orEmpty().isEmpty())

        val restored = SessionPanelSaved.restore(saved.values, spillDir, asyncSession, taskId = 1)
        val files = FilesController(SESSION, { error("offline") }, MutableStateFlow(false), scope)
        val terminals = TerminalController(SESSION, MutableStateFlow(null), MutableStateFlow(null), scope)
        restored.attach(files, terminals)
        pausedIo.scheduler.advanceUntilIdle()
        awaitUntil("read awaits in-flight async write and restores draft") {
            pausedIo.scheduler.advanceUntilIdle()
            files.state.value.open?.editing == true && files.state.value.open?.restoring == false
        }
        assertEquals("UNSTAGED_DRAFT\nval x = 1\n", files.editor.text.toString())
    }

    @Test
    fun freshMainActivityLaunchSweepDoesNotDeleteThisTasksFreshSpill() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val spillDir = File(app.noBackupFilesDir, PANEL_DRAFTS_DIR).apply { deleteRecursively(); mkdirs() }
        cleanups += { spillDir.deleteRecursively() }

        val am = app.getSystemService(ActivityManager::class.java)!!
        Shadows.shadowOf(am).setAppTasks(listOf(fakeAppTask(0), fakeAppTask(12)))
        cleanups += { Shadows.shadowOf(am).setAppTasks(emptyList()) }

        val staleOwn = File(spillDir, SpillKey.create(0, SessionKey(MachineId("m1"), "sess-old")).fileName).apply { writeText("{}") }
        val otherTask = File(spillDir, SpillKey.create(12, SessionKey(MachineId("m1"), "sess-other")).fileName).apply { writeText("{}") }
        val deadTask = File(spillDir, SpillKey.create(99, SessionKey(MachineId("m1"), "sess-dead")).fileName).apply { writeText("{}") }

        val pausedSweepIo = kotlinx.coroutines.test.StandardTestDispatcher()
        PanelDraftSpills.ioDispatcher = pausedSweepIo
        cleanups += { PanelDraftSpills.ioDispatcher = Dispatchers.IO }

        val controller = Robolectric.buildActivity(MainActivity::class.java).create()
        cleanups += {
            controller.get().finish()
            controller.destroy()
        }
        PanelDraftSpills.ioDispatcher = Dispatchers.IO

        val activity = controller.get()
        val tracker = ActivitySpillTracker.forActivity(activity, spillDir)
        val edit = SavedOpenFile("app/Fresh.kt", editing = true, originalContent = "old\n", fingerprint = "fp-1", draft = "FRESH_DRAFT\n")
        val freshSession = SessionKey(MachineId("m1"), "sess-fresh")
        val panel = SessionPanelSaved(spillDir = spillDir, session = freshSession, taskId = activity.taskId, pendingFile = edit)
        tracker.register(freshSession, panel)
        val savedBundle = Bundle()
        controller.saveInstanceState(savedBundle)
        awaitUntil("fresh spill written and settled") {
            spillDir.listFiles().orEmpty().any { it.name.startsWith("t0-") && it.name != staleOwn.name && it.name.endsWith(".json") } &&
                PanelDraftSpills.inFlightWrites.isEmpty()
        }
        val freshSpill = spillDir.listFiles().orEmpty().single { it.name.startsWith("t0-") && it.name != staleOwn.name && it.name.endsWith(".json") }

        pausedSweepIo.scheduler.advanceUntilIdle()
        assertTrue("fresh spill owned by this task must survive startup sweep", freshSpill.isFile)
        assertTrue("other live task spill must survive startup sweep", otherTask.isFile)
        assertFalse("stale unreferenced spill of this task must be reaped", staleOwn.exists())
        assertFalse("dead task spill must be reaped", deadTask.exists())
    }

    @Test
    fun restartedMainActivityReapsObsoleteSpillsOfItsOwnTaskWhileKeepingRestoredSpill() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val spillDir = File(app.noBackupFilesDir, PANEL_DRAFTS_DIR).apply { deleteRecursively(); mkdirs() }
        cleanups += { spillDir.deleteRecursively() }

        val am = app.getSystemService(ActivityManager::class.java)!!
        Shadows.shadowOf(am).setAppTasks(listOf(fakeAppTask(0), fakeAppTask(12)))
        cleanups += { Shadows.shadowOf(am).setAppTasks(emptyList()) }

        val first = Robolectric.buildActivity(MainActivity::class.java).create()
        val firstTracker = ActivitySpillTracker.forActivity(first.get(), spillDir)
        val edit = SavedOpenFile("app/Live.kt", editing = true, originalContent = "old\n", fingerprint = "fp-1", draft = "LIVE_DRAFT\n")
        val liveSession = SessionKey(MachineId("m1"), "sess-live")
        val panel = SessionPanelSaved(spillDir = spillDir, session = liveSession, taskId = first.get().taskId, pendingFile = edit)
        firstTracker.register(liveSession, panel)
        val savedState = Bundle()
        first.saveInstanceState(savedState)
        awaitUntil("restored spill written before simulated process death") {
            spillDir.listFiles().orEmpty().any { it.name.endsWith(".json") } && PanelDraftSpills.inFlightWrites.isEmpty()
        }
        val restoredSpill = spillDir.listFiles().orEmpty().single { it.name.endsWith(".json") }
        first.destroy()

        val obsoleteOwn = File(spillDir, SpillKey.create(0, SessionKey(MachineId("m1"), "sess-obsolete")).fileName).apply { writeText("{}") }
        val otherTask = File(spillDir, SpillKey.create(12, SessionKey(MachineId("m1"), "sess-other")).fileName).apply { writeText("{}") }
        val deadTask = File(spillDir, SpillKey.create(99, SessionKey(MachineId("m1"), "sess-dead")).fileName).apply { writeText("{}") }

        val pausedSweepIo = kotlinx.coroutines.test.StandardTestDispatcher()
        PanelDraftSpills.ioDispatcher = pausedSweepIo
        cleanups += { PanelDraftSpills.ioDispatcher = Dispatchers.IO }

        val restarted = Robolectric.buildActivity(MainActivity::class.java).create(savedState)
        cleanups += {
            restarted.get().finish()
            restarted.destroy()
        }
        PanelDraftSpills.ioDispatcher = Dispatchers.IO
        pausedSweepIo.scheduler.advanceUntilIdle()
        assertTrue("spill referenced by restored savedInstanceState must survive", restoredSpill.isFile)
        assertTrue("spill of another live background task must survive", otherTask.isFile)
        assertFalse("obsolete spill of this live task not referenced by savedInstanceState must be reaped", obsoleteOwn.exists())
        assertFalse("dead task spill must be reaped", deadTask.exists())
    }

    @Test
    fun twoTasksOnOneSessionRestoreIndependentSpillsAndKeepSeparateEditors() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val spillDir = File(app.noBackupFilesDir, PANEL_DRAFTS_DIR).apply { deleteRecursively(); mkdirs() }
        cleanups += { spillDir.deleteRecursively() }

        val fileDaemon = ScriptedDaemon(
            "[]",
            gitDiff = DIFF,
            answers = mapOf(
                "daemon.list_files" to """{"files":["app/Main.kt"],"totalFiles":1,"truncated":false}""",
                "daemon.get_workspace_file_content" to """{"path":"app/Main.kt","content":"val x = 1\n","byteLength":10,"isBinary":false,"fingerprint":"fp-1"}""",
                "daemon.list_terminals" to """{"terminals":[]}""",
            ),
        )
        val conn = runBlocking { daemons.connect(fileDaemon) }
        val connections = MutableStateFlow(mapOf(MachineId("box") to conn))

        fun saveTaskBundle(taskId: Int, draft: String): Bundle {
            val controller = Robolectric.buildActivity(TaskSpillTestActivity::class.java)
            controller.get().fakeTaskId = taskId
            controller.create()
            val tracker = ActivitySpillTracker.forActivity(controller.get(), spillDir)
            val edit = SavedOpenFile("app/Main.kt", editing = true, originalContent = "val x = 1\n", fingerprint = "fp-1", draft = draft)
            val boxSession = SessionKey(MachineId("box"), SESSION)
            val savedPanel = SessionPanelSaved(spillDir = spillDir, session = boxSession, taskId = taskId, pendingFile = edit)
            tracker.register(boxSession, savedPanel)
            val out = Bundle()
            controller.saveInstanceState(out)
            awaitUntil("spill for task $taskId written") {
                spillDir.listFiles().orEmpty().any { it.name.startsWith("t$taskId-") && it.name.endsWith(".json") } &&
                    PanelDraftSpills.inFlightWrites.isEmpty()
            }
            controller.destroy()
            return out
        }

        val bundleA = saveTaskBundle(10, "TASK_A_EDIT\n")
        val bundleB = saveTaskBundle(20, "TASK_B_EDIT\n")

        val sessions = ChatSessions(scope, connections, syntheticCredentials, broker)
        cleanups += {
            sessions.close("box", SESSION, taskId = 10)
            sessions.close("box", SESSION, taskId = 20)
        }

        val actA = Robolectric.buildActivity(TaskSpillTestActivity::class.java)
        actA.get().fakeTaskId = 10
        actA.create(bundleA).start().resume().visible()
        cleanups += { actA.get().finish(); actA.destroy() }
        val chatA = sessions.open("box", SESSION, taskId = 10)
        runBlocking { chatA.status.await { it == ChatStatus.Ready } }
        actA.get().setContent { FactoryTheme { ChatScreen(chatA, TITLE, onBack = {}) } }
        awaitUntil("task A restores its spill") {
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            chatA.filesFor(10).state.value.open?.restoring == false &&
                chatA.filesFor(10).editor.text.toString().contains("TASK_A_EDIT")
        }

        val actB = Robolectric.buildActivity(TaskSpillTestActivity::class.java)
        actB.get().fakeTaskId = 20
        actB.create(bundleB).start().resume().visible()
        cleanups += { actB.get().finish(); actB.destroy() }
        val chatB = sessions.open("box", SESSION, taskId = 20)
        actB.get().setContent { FactoryTheme { ChatScreen(chatB, TITLE, onBack = {}) } }
        awaitUntil("task B restores its spill") {
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            chatB.filesFor(20).state.value.open?.restoring == false &&
                chatB.filesFor(20).editor.text.toString().contains("TASK_B_EDIT")
        }

        val outA = Bundle()
        actA.saveInstanceState(outA)
        val outB = Bundle()
        actB.saveInstanceState(outB)
        awaitUntil("both tasks write their own saved spills") {
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            val names = spillDir.listFiles().orEmpty().map { it.name }
            names.any { it.startsWith("t10-") && it.endsWith(".json") } &&
                names.any { it.startsWith("t20-") && it.endsWith(".json") } &&
                PanelDraftSpills.inFlightWrites.isEmpty()
        }
        val textA = spillDir.listFiles().orEmpty().single { it.name.startsWith("t10-") && it.name.endsWith(".json") }.readText()
        val textB = spillDir.listFiles().orEmpty().single { it.name.startsWith("t20-") && it.name.endsWith(".json") }.readText()
        assertTrue("task A must keep TASK_A_EDIT, got $textA", textA.contains("TASK_A_EDIT"))
        assertTrue("task B must restore TASK_B_EDIT instead of task A's edit, got $textB", textB.contains("TASK_B_EDIT"))
        assertFalse("task B must not inherit task A's edit", textB.contains("TASK_A_EDIT"))

        sessions.close("box", SESSION, taskId = 10)
        assertTrue("closing task A must leave task B's editor untouched", chatB.filesFor(20).editor.text.toString().contains("TASK_B_EDIT"))
    }

    @Test
    fun saveAfterCompletedCheckpointPreservesCheckpointWhenPendingWriteNeverLands() {
        val spillDir = File(ApplicationProvider.getApplicationContext<Application>().noBackupFilesDir, "panel-drafts-checkpoint-loss-test")
        spillDir.deleteRecursively()
        spillDir.mkdirs()
        cleanups += { spillDir.deleteRecursively() }

        val files = FilesController(SESSION, { error("offline") }, MutableStateFlow(false), scope)
        val terminals = TerminalController(SESSION, MutableStateFlow(null), MutableStateFlow(null), scope)
        compose.runOnUiThread {
            files.restore(SavedOpenFile("app/Main.kt", editing = true, originalContent = "val x = 1\n", fingerprint = "fp-1", draft = "CHECKPOINT_A\n"))
        }
        val cpSession = SessionKey(MachineId("m1"), "sess-cp")
        val panel = SessionPanelSaved(spillDir = spillDir, session = cpSession, taskId = 1)
        panel.attach(files, terminals)
        val persistJob = scope.launch { panel.persistEdits(files) }
        cleanups += {
            persistJob.cancel()
            panel.dispose()
        }

        awaitUntil("checkpoint A lands on disk") {
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            spillDir.listFiles().orEmpty().any { it.name.endsWith(".json") && it.readText().contains("CHECKPOINT_A") } &&
                PanelDraftSpills.inFlightWrites.isEmpty()
        }

        val pausedIo = kotlinx.coroutines.test.StandardTestDispatcher()
        PanelDraftSpills.ioDispatcher = pausedIo
        cleanups += { PanelDraftSpills.ioDispatcher = Dispatchers.IO }

        compose.runOnUiThread {
            files.editor.edit { replace(0, length, "CHECKPOINT_A_PLUS_ONE\n") }
        }
        val saved = panel.save()
        val pendingSpillKey = saved.spillKey
        assertTrue("save records a spill key", pendingSpillKey != null)

        PanelDraftSpills.inFlightWrites[File(spillDir, pendingSpillKey!!.fileName).absolutePath]?.cancel()
        pausedIo.scheduler.advanceUntilIdle()
        PanelDraftSpills.ioDispatcher = Dispatchers.IO

        val restored = SessionPanelSaved.restore(saved.values, spillDir, cpSession, taskId = 1)
        val freshFiles = FilesController(SESSION, { error("offline") }, MutableStateFlow(false), scope)
        val freshTerminals = TerminalController(SESSION, MutableStateFlow(null), MutableStateFlow(null), scope)
        restored.attach(freshFiles, freshTerminals)
        cleanups += { restored.dispose() }
        awaitUntil("restore settles after process death before pending write lands") {
            freshFiles.state.value.open?.path == "app/Main.kt" && freshFiles.state.value.open?.restoring == false
        }
        assertTrue("completed checkpoint A must survive process death when newer write never lands", freshFiles.state.value.open?.editing == true)
        assertEquals("CHECKPOINT_A\n", freshFiles.editor.text.toString())
    }

    @Test
    fun finishingMainActivityTaskReleasesItsEditorAndClosesChatWhenLastTask() {
        val app = ApplicationProvider.getApplicationContext<AnDroidApp>()
        val am = app.getSystemService(ActivityManager::class.java)!!
        Shadows.shadowOf(am).setAppTasks(listOf(fakeAppTask(0), fakeAppTask(10)))
        cleanups += { Shadows.shadowOf(am).setAppTasks(emptyList()) }

        app.sessions.onSignedIn(dev.parthd.android.auth.Credential.ApiKey("panel-test-key"), dev.parthd.android.auth.CredentialSource { null })
        val chats = checkNotNull(app.session.value).chats
        val sharedSession = "sess-finish-shared"
        val soleSession = "sess-finish-sole"
        cleanups += {
            chats.close("box", sharedSession, taskId = 10)
            chats.close("box", sharedSession, taskId = 0)
            chats.close("box", soleSession, taskId = 0)
            app.signOut()
        }

        val sharedA = chats.open("box", sharedSession, taskId = 10)
        compose.runOnUiThread {
            sharedA.filesFor(10).restore(SavedOpenFile("app/Main.kt", editing = true, originalContent = "old\n", fingerprint = "fp-1", draft = "TASK_A_KEEP\n"))
        }

        val mainB = Robolectric.buildActivity(MainActivity::class.java).create().start().resume()
        val taskB = mainB.get().taskId
        val sharedB = chats.open("box", sharedSession, taskId = taskB)
        assertTrue("both tasks share one ChatController", sharedA === sharedB)
        val filesB = sharedB.filesFor(taskB)
        compose.runOnUiThread {
            filesB.restore(SavedOpenFile("app/Main.kt", editing = true, originalContent = "old\n", fingerprint = "fp-1", draft = "TASK_B_DROP\n"))
        }
        val soleBefore = chats.open("box", soleSession, taskId = taskB)

        mainB.get().finish()
        mainB.destroy()

        assertTrue("finishing task B leaves task A's editor intact", sharedA.filesFor(10).editor.text.toString().contains("TASK_A_KEEP"))
        val filesBAfter = sharedA.filesFor(taskB)
        assertTrue("finishing task B releases its FilesController", filesBAfter !== filesB)
        assertNull("released task B slot starts with no open file", filesBAfter.state.value.open)

        val soleAfter = chats.open("box", soleSession, taskId = taskB)
        assertTrue("finishing the last task on a session closes its ChatController", soleAfter !== soleBefore)
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test
    fun editTypedBeforeRestoreFinishListenerRunsSurvivesProcessDeath() {
        val spillDir = File(ApplicationProvider.getApplicationContext<Application>().noBackupFilesDir, "panel-drafts-restore-race-test")
        spillDir.deleteRecursively()
        spillDir.mkdirs()
        cleanups += { spillDir.deleteRecursively() }

        val raceSession = SessionKey(MachineId("m1"), "sess-restore-race")
        val spillKey = SpillKey.create(1, raceSession)
        File(spillDir, spillKey.fileName).writeText(
            """{"path":"app/Main.kt","editing":true,"originalContent":"val x = 1\n","fingerprint":"fp-1","draft":"RESTORED_A\n"}""",
        )

        val held = ConcurrentLinkedQueue<Runnable>()
        var filesRef: FilesController? = null
        val controllerDispatcher = object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) {
                if (filesRef?.state?.value?.open?.restoring == false) held.add(block)
                else Dispatchers.Default.dispatch(context, block)
            }
        }
        val controllerScope = CoroutineScope(SupervisorJob() + controllerDispatcher)
        cleanups += { controllerScope.cancel() }

        val persistDispatcher = kotlinx.coroutines.test.StandardTestDispatcher()
        val persistScope = CoroutineScope(SupervisorJob() + persistDispatcher)
        cleanups += { persistScope.cancel() }

        val files = FilesController(SESSION, { error("offline") }, MutableStateFlow(false), controllerScope)
        filesRef = files
        val terminals = TerminalController(SESSION, MutableStateFlow(null), MutableStateFlow(null), scope)
        val panel = SessionPanelSaved.restore(listOf("", "app/Main.kt", "1", spillKey.fileName), spillDir, raceSession, taskId = 1)
        panel.attach(files, terminals)
        val persistJob = persistScope.launch { panel.persistEdits(files) }
        cleanups += {
            persistJob.cancel()
            panel.dispose()
        }
        persistDispatcher.scheduler.runCurrent()

        awaitUntil("restored buffer A published while finish listener is held") {
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            files.state.value.open?.restoring == false &&
                files.editor.text.toString() == "RESTORED_A\n" &&
                held.isNotEmpty()
        }

        compose.runOnUiThread {
            files.editor.edit { replace(0, length, "TYPED_B\n") }
            Snapshot.sendApplyNotifications()
        }
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        persistDispatcher.scheduler.runCurrent()

        compose.runOnUiThread {
            while (true) {
                val next = held.poll() ?: break
                next.run()
            }
        }
        Shadows.shadowOf(Looper.getMainLooper()).idle()

        persistDispatcher.scheduler.advanceTimeBy(PanelDraftSpills.DEBOUNCE_MS + 1)
        persistDispatcher.scheduler.runCurrent()
        awaitUntil("debounced spill write settles") {
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            PanelDraftSpills.inFlightWrites.isEmpty()
        }

        val saved = panel.save()
        awaitUntil("saved spill write settles") {
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            PanelDraftSpills.inFlightWrites.isEmpty()
        }

        val restored = SessionPanelSaved.restore(saved.values, spillDir, raceSession, taskId = 1)
        val freshFiles = FilesController(SESSION, { error("offline") }, MutableStateFlow(false), scope)
        val freshTerminals = TerminalController(SESSION, MutableStateFlow(null), MutableStateFlow(null), scope)
        restored.attach(freshFiles, freshTerminals)
        cleanups += { restored.dispose() }
        awaitUntil("process-death restore settles") {
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            freshFiles.state.value.open?.path == "app/Main.kt" && freshFiles.state.value.open?.restoring == false
        }
        assertEquals("edit typed before restore finish listener ran must survive process death", "TYPED_B\n", freshFiles.editor.text.toString())
    }

    @Test
    fun finishingMainActivityWhenIsTaskRootTurnsFalseStillClosesTaskAndReleasesSpill() {
        val app = ApplicationProvider.getApplicationContext<AnDroidApp>()
        val spillDir = File(app.noBackupFilesDir, PANEL_DRAFTS_DIR).apply { deleteRecursively(); mkdirs() }
        cleanups += { spillDir.deleteRecursively() }

        val am = app.getSystemService(ActivityManager::class.java)!!
        Shadows.shadowOf(am).setAppTasks(listOf(fakeAppTask(0), fakeAppTask(10)))
        cleanups += { Shadows.shadowOf(am).setAppTasks(emptyList()) }

        app.sessions.onSignedIn(dev.parthd.android.auth.Credential.ApiKey("panel-test-key"), dev.parthd.android.auth.CredentialSource { null })
        val chats = checkNotNull(app.session.value).chats
        val sharedSession = "sess-finish-root-false-shared"
        val soleSession = "sess-finish-root-false-sole"
        cleanups += {
            chats.close("box", sharedSession, taskId = 10)
            chats.close("box", sharedSession, taskId = 0)
            chats.close("box", soleSession, taskId = 0)
            app.signOut()
        }

        val sharedA = chats.open("box", sharedSession, taskId = 10)
        compose.runOnUiThread {
            sharedA.filesFor(10).restore(SavedOpenFile("app/Main.kt", editing = true, originalContent = "old\n", fingerprint = "fp-1", draft = "TASK_A_KEEP\n"))
        }

        val mainB = Robolectric.buildActivity(MainActivity::class.java).create().start().resume()
        val taskB = mainB.get().taskId
        val sharedB = chats.open("box", sharedSession, taskId = taskB)
        assertTrue("both tasks share one ChatController", sharedA === sharedB)
        val filesB = sharedB.filesFor(taskB)
        compose.runOnUiThread {
            filesB.restore(SavedOpenFile("app/Main.kt", editing = true, originalContent = "old\n", fingerprint = "fp-1", draft = "TASK_B_DROP\n"))
        }
        val soleBefore = chats.open("box", soleSession, taskId = taskB)

        val auxB = Robolectric.buildActivity(TaskSpillTestActivity::class.java)
        auxB.get().fakeTaskId = taskB
        Shadows.shadowOf(auxB.get()).setIsTaskRoot(false)
        auxB.create().start().resume()
        val auxTracker = ActivitySpillTracker.forActivity(auxB.get(), spillDir)
        val sharedKey = SessionKey(MachineId("box"), sharedSession)
        val auxPanel = SessionPanelSaved(spillDir = spillDir, session = sharedKey, taskId = taskB)
        auxPanel.attach(filesB, sharedB.terminals)
        auxTracker.register(sharedKey, auxPanel)
        auxB.saveInstanceState(Bundle())
        awaitUntil("parked task B spill written") {
            spillDir.listFiles().orEmpty().any { it.name.startsWith("t$taskB-") && it.name.endsWith(".json") } &&
                PanelDraftSpills.inFlightWrites.isEmpty()
        }
        val parkedSpill = spillDir.listFiles().orEmpty().single { it.name.startsWith("t$taskB-") && it.name.endsWith(".json") }
        auxB.destroy()
        val parkedKey = checkNotNull(SpillKey.parse(parkedSpill.name))
        assertTrue("non-finishing auxiliary activity parks spill for task B", PanelDraftSpills.isPinned(parkedKey))

        mainB.get().finish()
        Shadows.shadowOf(mainB.get()).setIsTaskRoot(false)
        mainB.destroy()

        assertTrue("finishing task B leaves task A's editor intact", sharedA.filesFor(10).editor.text.toString().contains("TASK_A_KEEP"))
        val filesBAfter = sharedA.filesFor(taskB)
        assertTrue("finishing task B releases its FilesController even when isTaskRoot turns false", filesBAfter !== filesB)
        assertNull("released task B slot starts with no open file", filesBAfter.state.value.open)
        val soleAfter = chats.open("box", soleSession, taskId = taskB)
        assertTrue("finishing the last task on a session closes its ChatController even when isTaskRoot turns false", soleAfter !== soleBefore)
        assertFalse("finishing task B releases parked spills even when isTaskRoot turns false", PanelDraftSpills.isPinned(parkedKey))
        awaitUntil("parked spill of finished task B deleted from disk") { !parkedSpill.exists() }
    }

    @Test
    fun resumingMainActivityPrunesDetachedRemovedTaskSpillAndChat() {
        val app = ApplicationProvider.getApplicationContext<AnDroidApp>()
        val spillDir = File(app.noBackupFilesDir, PANEL_DRAFTS_DIR).apply { deleteRecursively(); mkdirs() }
        cleanups += { spillDir.deleteRecursively() }

        val am = app.getSystemService(ActivityManager::class.java)!!
        Shadows.shadowOf(am).setAppTasks(listOf(fakeAppTask(0), fakeAppTask(20)))
        cleanups += { Shadows.shadowOf(am).setAppTasks(emptyList()) }

        app.sessions.onSignedIn(dev.parthd.android.auth.Credential.ApiKey("panel-test-key"), dev.parthd.android.auth.CredentialSource { null })
        val chats = checkNotNull(app.session.value).chats
        val sessionId = "sess-detached-reap"
        cleanups += {
            chats.close("box", sessionId, taskId = 0)
            chats.close("box", sessionId, taskId = 20)
            app.signOut()
        }

        val mainA = Robolectric.buildActivity(MainActivity::class.java).create().start().resume()
        cleanups += {
            mainA.get().finish()
            mainA.destroy()
        }
        val chatA = chats.open("box", sessionId, taskId = mainA.get().taskId)
        compose.runOnUiThread {
            chatA.filesFor(mainA.get().taskId).restore(SavedOpenFile("app/Main.kt", editing = true, originalContent = "old\n", fingerprint = "fp-1", draft = "TASK_A_LIVE\n"))
        }

        val actB = Robolectric.buildActivity(TaskSpillTestActivity::class.java)
        actB.get().fakeTaskId = 20
        actB.create().start().resume()
        val chatB = chats.open("box", sessionId, taskId = 20)
        val filesB = chatB.filesFor(20)
        compose.runOnUiThread {
            filesB.restore(SavedOpenFile("app/Main.kt", editing = true, originalContent = "old\n", fingerprint = "fp-1", draft = "TASK_B_DETACHED\n"))
        }
        val trackerB = ActivitySpillTracker.forActivity(actB.get(), spillDir)
        val detachedKey = SessionKey(MachineId("box"), sessionId)
        val panelB = SessionPanelSaved(spillDir = spillDir, session = detachedKey, taskId = 20)
        panelB.attach(filesB, chatB.terminals)
        trackerB.register(detachedKey, panelB)
        actB.saveInstanceState(Bundle())
        awaitUntil("detached task B spill written") {
            spillDir.listFiles().orEmpty().any { it.name.startsWith("t20-") && it.name.endsWith(".json") } &&
                PanelDraftSpills.inFlightWrites.isEmpty()
        }
        val spillB = spillDir.listFiles().orEmpty().single { it.name.startsWith("t20-") && it.name.endsWith(".json") }

        actB.destroy()
        val spillBKey = checkNotNull(SpillKey.parse(spillB.name))
        assertTrue("non-finishing destroy parks task B spill while task stays in Recents", PanelDraftSpills.isPinned(spillBKey))
        assertTrue("parked spill remains on disk", spillB.isFile)

        Shadows.shadowOf(am).setAppTasks(listOf(fakeAppTask(0)))
        mainA.pause().resume()

        assertFalse("resuming task A prunes pins of detached task B removed from Recents", PanelDraftSpills.isPinned(spillBKey))
        awaitUntil("removed detached task B spill deleted from disk on resume") { !spillB.exists() }
        assertTrue("task A editor remains untouched", chatA.filesFor(mainA.get().taskId).editor.text.toString().contains("TASK_A_LIVE"))
        assertTrue("removed detached task B FilesController is released on resume", chatA.filesFor(20) !== filesB)
    }

    @Test
    fun saveAfterOpeningAnotherFileDuringPendingSpillRestoreSavesTheNewFile() {
        val spillDir = File(ApplicationProvider.getApplicationContext<Application>().noBackupFilesDir, "panel-drafts-stale-restore-test")
        spillDir.mkdirs()
        cleanups += { spillDir.deleteRecursively() }

        val staleSession = SessionKey(MachineId("m1"), "sess-stale")
        val oldSpillKey = SpillKey.create(1, staleSession)
        File(spillDir, oldSpillKey.fileName).writeText("""{"path":"app/Old.kt","editing":true,"originalContent":"old\n","fingerprint":"fp-old","draft":"edited old\n"}""")
        val restored = SessionPanelSaved.restore(listOf("term-1", "app/Old.kt", "1", oldSpillKey.fileName), spillDir, staleSession, taskId = 1)
        val paused = CoroutineScope(SupervisorJob() + kotlinx.coroutines.test.StandardTestDispatcher())
        cleanups += { paused.cancel() }
        val files = FilesController(SESSION, { error("offline") }, MutableStateFlow(false), paused)
        val terminals = TerminalController(SESSION, MutableStateFlow(null), MutableStateFlow(null), paused)

        restored.attach(files, terminals)
        files.open("app/New.kt")

        val reSaved = restored.save()
        assertEquals("save must record the newly opened file, not the superseded spill path", listOf("term-1", "app/New.kt", "0", ""), reSaved.values)
        assertNull("superseded spill must not be re-advertised", reSaved.spillKey)
    }


    @Test
    fun saveDuringInFlightRestoreKeepsSpillAfterRestoreFinishes() {
        val spillDir = File(ApplicationProvider.getApplicationContext<Application>().noBackupFilesDir, "panel-drafts-resave-inflight-test")
        spillDir.mkdirs()
        cleanups += { spillDir.deleteRecursively() }

        val resaveSession = SessionKey(MachineId("m1"), "sess-resave")
        val spillKey = SpillKey.create(1, resaveSession)
        val spillFile = File(spillDir, spillKey.fileName)
        spillFile.writeText("""{"path":"app/Keep.kt","editing":true,"originalContent":"old\n","fingerprint":"fp-1","draft":"edited\n"}""")
        val restored = SessionPanelSaved.restore(listOf("term-1", "app/Keep.kt", "1", spillKey.fileName), spillDir, resaveSession, taskId = 1)
        val dispatcher = kotlinx.coroutines.test.StandardTestDispatcher()
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        cleanups += { scope.cancel() }
        val files = FilesController(SESSION, { error("offline") }, MutableStateFlow(false), scope)
        val terminals = TerminalController(SESSION, MutableStateFlow(null), MutableStateFlow(null), scope)

        restored.attach(files, terminals)
        val reSaved = restored.save()
        assertEquals(listOf("term-1", "app/Keep.kt", "1", spillKey.fileName), reSaved.values)
        assertEquals(spillKey, reSaved.spillKey)

        dispatcher.scheduler.runCurrent()
        val deadline = System.currentTimeMillis() + 5_000
        while (files.state.value.open?.restoring == true && System.currentTimeMillis() < deadline) {
            dispatcher.scheduler.runCurrent()
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
        dispatcher.scheduler.runCurrent()
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        Thread.sleep(50)

        assertEquals(false, files.state.value.open?.restoring)
        assertEquals("edited\n", files.editor.text.toString())
        assertTrue("re-saved spill must survive restore completion", spillFile.isFile)
    }

    @Test
    fun rotationDuringInFlightSpillRestoreKeepsSpillUntilRestoreFinishes() {
        val spillDir = File(ApplicationProvider.getApplicationContext<Application>().noBackupFilesDir, "panel-drafts-rotate-inflight-test")
        spillDir.mkdirs()
        cleanups += { spillDir.deleteRecursively() }

        val rotateSession = SessionKey(MachineId("m1"), "sess-rotate")
        val spillKey = SpillKey.create(1, rotateSession)
        val spillFile = File(spillDir, spillKey.fileName)
        spillFile.writeText("""{"path":"app/Rotate.kt","editing":true,"originalContent":"orig\n","fingerprint":"fp-r","draft":"rotated edit\n"}""")
        val dispatcher = kotlinx.coroutines.test.StandardTestDispatcher()
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        cleanups += { scope.cancel() }
        val files = FilesController(SESSION, { error("offline") }, MutableStateFlow(false), scope)
        val terminals = TerminalController(SESSION, MutableStateFlow(null), MutableStateFlow(null), scope)

        val beforeRotation = SessionPanelSaved.restore(listOf("term-1", "app/Rotate.kt", "1", spillKey.fileName), spillDir, rotateSession, taskId = 1)
        beforeRotation.attach(files, terminals)
        val savedAcrossRotation = beforeRotation.save()
        assertEquals(spillKey, savedAcrossRotation.spillKey)

        val afterRotation = SessionPanelSaved.restore(savedAcrossRotation.values, spillDir, rotateSession, taskId = 1)
        afterRotation.attach(files, terminals)
        Thread.sleep(100)

        assertTrue("new activity attaching during in-flight restore must not delete the spill", spillFile.isFile)

        dispatcher.scheduler.runCurrent()
        val deadline = System.currentTimeMillis() + 5_000
        while (files.state.value.open?.restoring == true && System.currentTimeMillis() < deadline) {
            dispatcher.scheduler.runCurrent()
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
        dispatcher.scheduler.runCurrent()
        Shadows.shadowOf(Looper.getMainLooper()).idle()

        assertEquals("rotated edit\n", files.editor.text.toString())
        assertEquals(true, files.state.value.open?.editing)
    }

    @Test
    fun spillStorageRejectsTraversalAndAbsoluteSpillNames() {
        val baseDir = File(ApplicationProvider.getApplicationContext<Application>().noBackupFilesDir, "panel-drafts-traversal-parent")
        val spillDir = File(baseDir, "spills")
        spillDir.mkdirs()
        cleanups += { baseDir.deleteRecursively() }

        val absTarget = File(baseDir, "abs.json")
        val valid = SpillKey.create(1, SessionKey(MachineId("m1"), "sess-valid"))
        assertEquals(valid, SpillKey.parse(valid.fileName))
        val nonCanonical = "t01-${valid.machineHash}-${valid.sessionHash}-${valid.snapshot}.json"
        val hostile = listOf("../evil.json", "a/b.json", "", absTarget.absolutePath, nonCanonical)

        for (name in hostile) {
            assertNull("SpillKey.parse must reject $name", SpillKey.parse(name))
        }
        assertEquals(valid, ActivitySpillTracker.spillKeyFrom(listOf("term-1", "app/Hostile.kt", "1", valid.fileName)))
        assertNull(ActivitySpillTracker.spillKeyFrom(listOf("term-1", "app/Hostile.kt", "0", valid.fileName)))
        assertNull(ActivitySpillTracker.spillKeyFrom(listOf("term-1", "app/Hostile.kt", "1", nonCanonical)))
        assertNull(ActivitySpillTracker.spillKeyFrom(listOf("term-1", "app/Hostile.kt", "1", "../evil.json")))
        assertEquals("no file must be written outside spillDir", false, File(baseDir, "evil.json").exists())
        assertEquals("no file must be written at absolute path", false, absTarget.exists())

        val restored = SessionPanelSaved.restore(listOf("term-1", "app/Hostile.kt", "1", "../evil.json"), spillDir, SessionKey(MachineId("m1"), "sess-hostile"), taskId = 1)
        val scope = CoroutineScope(SupervisorJob() + kotlinx.coroutines.test.StandardTestDispatcher())
        cleanups += { scope.cancel() }
        val files = FilesController(SESSION, { error("offline") }, MutableStateFlow(false), scope)
        val terminals = TerminalController(SESSION, MutableStateFlow(null), MutableStateFlow(null), scope)
        restored.attach(files, terminals)
        val saved = restored.save()
        assertEquals(listOf("term-1", "app/Hostile.kt", "0", ""), saved.values)
        assertNull(saved.spillKey)
    }

    @Test
    fun activitySpillTrackerDistinguishesNullAndColonSessionKeysAcrossRestore() {
        val spillDir = File(ApplicationProvider.getApplicationContext<Application>().noBackupFilesDir, "panel-drafts-key-encoding-test").apply {
            deleteRecursively()
            mkdirs()
        }
        cleanups += { spillDir.deleteRecursively() }

        val keyNullA = SessionKey(MachineId("m\u0000n"), "s")
        val keyNullB = SessionKey(MachineId("m"), "n\u0000s")
        val keyColon = SessionKey(MachineId("m:1"), "s:2")

        val first = Robolectric.buildActivity(TaskSpillTestActivity::class.java).create()
        val firstTracker = ActivitySpillTracker.forActivity(first.get(), spillDir)
        firstTracker.register(keyNullA, SessionPanelSaved(spillDir = spillDir, session = keyNullA, pendingTerminal = "term-null-a"))
        firstTracker.register(keyNullB, SessionPanelSaved(spillDir = spillDir, session = keyNullB, pendingTerminal = "term-null-b"))
        firstTracker.register(keyColon, SessionPanelSaved(spillDir = spillDir, session = keyColon, pendingTerminal = "term-colon"))

        val savedState = Bundle()
        first.saveInstanceState(savedState)
        first.destroy()

        val restored = Robolectric.buildActivity(TaskSpillTestActivity::class.java).create(savedState)
        cleanups += {
            restored.get().finish()
            restored.destroy()
        }
        val restoredTracker = ActivitySpillTracker.forActivity(restored.get(), spillDir)

        assertEquals("term-null-a", restoredTracker.peek(keyNullA)?.firstOrNull())
        assertEquals("term-null-b", restoredTracker.peek(keyNullB)?.firstOrNull())
        assertEquals("term-colon", restoredTracker.peek(keyColon)?.firstOrNull())

        val keyEmptySession = SessionKey(MachineId("m"), "")
        assertTrue(ActivitySpillTracker.encodeKey(keyNullA) != ActivitySpillTracker.encodeKey(keyNullB))
        for (key in listOf(keyNullA, keyNullB, keyColon, keyEmptySession)) {
            val encoded = ActivitySpillTracker.encodeKey(key)
            assertEquals(key, ActivitySpillTracker.decodeKey(encoded))
        }
        val malformed = listOf(
            "",
            "no-colon",
            ":a:b",
            "0::s",
            "-1:a:b",
            "01:a:b",
            "+1:a:b",
            "2147483647:a:b",
            "5:ab:s",
            "1:a",
            "2:abXs",
            "m\u0000s",
            "m\u0000n:s",
        )
        for (token in malformed) {
            assertNull("decodeKey must reject $token", ActivitySpillTracker.decodeKey(token))
        }
    }

    @Test
    fun reapUnreferencedSpillsSkipsInFlightWrites() {
        val spillDir = File(ApplicationProvider.getApplicationContext<Application>().noBackupFilesDir, "panel-drafts-reap-inflight-test")
        spillDir.mkdirs()
        cleanups += { spillDir.deleteRecursively() }

        val spillKey = SpillKey.create(999, SessionKey(MachineId("m1"), "sess-inflight"))
        val spillFile = File(spillDir, spillKey.fileName)
        val tmpFile = File(spillDir, "${spillKey.fileName}.tmp")
        spillFile.writeText("""{"path":"app/InFlight.kt","editing":true,"originalContent":"a\n","fingerprint":"fp","draft":"b\n"}""")
        tmpFile.writeText("partial")

        val pending = kotlinx.coroutines.CompletableDeferred<Boolean>()
        PanelDraftSpills.inFlightWrites[spillFile.absolutePath] = pending
        try {
            runBlocking { PanelDraftSpills.reapUnreferencedSpills(spillDir, unloadedTaskIds = emptySet()) }
            assertTrue("spill file with an in-flight write must survive cold-start reap", spillFile.isFile)
            assertTrue("tmp file with an in-flight write must survive cold-start reap", tmpFile.isFile)
        } finally {
            PanelDraftSpills.inFlightWrites.remove(spillFile.absolutePath, pending)
        }

        runBlocking { PanelDraftSpills.reapUnreferencedSpills(spillDir, unloadedTaskIds = emptySet()) }
        assertFalse("settled dead-task spill is reaped once no write is in flight", spillFile.exists())
        assertFalse("settled dead-task tmp file is reaped once no write is in flight", tmpFile.exists())
    }

    @Test
    @Config(qualifiers = "w412dp-h915dp")
    fun coveredChatStopsAnimatingAndRenderingUnderTheCompactPage() {
        show()
        daemon.notify("""{"type":"droid_working_state_changed","newState":"executing_tool"}""")
        daemon.notify("""{"type":"create_message","message":{"id":"tc-1","role":"assistant","content":[{"type":"tool_use","id":"call-1","name":"Execute","input":{"command":"sleep 10"}}]}}""")
        runBlocking { chat.state.await { it.working && it.transcript.any { r -> r is TranscriptItem.ToolRun && r.key == "call-1" && r.status == ToolStatus.Pending } } }
        compose.waitForIdle()

        openChanges()
        compose.mainClock.autoAdvance = false
        repeat(5) { compose.mainClock.advanceTimeByFrame() }

        var uiUpdates = 0
        val observer = Snapshot.registerApplyObserver { _, _ -> uiUpdates++ }
        try {
            for (i in 0 until 20) {
                daemon.notify("""{"type":"assistant_text_delta","messageId":"m-cov","blockIndex":0,"textDelta":"chunk$i "}""")
                runBlocking { chat.state.await { s -> s.transcript.any { it is TranscriptItem.AssistantText && it.text.contains("chunk$i") } } }
                compose.mainClock.advanceTimeBy(16)
            }
            repeat(20) { compose.mainClock.advanceTimeBy(16) }
        } finally {
            observer.dispose()
        }
        assertEquals("covered chat must not keep animating or rendering under the Compact page", 0, uiUpdates)

        compose.mainClock.autoAdvance = true
        compose.onNode(hasContentDescription(CLOSE) and inPanel).performClick()
        compose.waitForIdle()
        awaitUntil("streamed text to show after uncovering") {
            compose.onAllNodesWithText("chunk19", substring = true).fetchSemanticsNodes().isNotEmpty()
        }
    }

    /** The file at the top of the Files tree once it is scrolled, which a kept scroll keeps at the top. */
    private var scrolledTo = ""

    /** Changes, then Files scrolled to its last file, then Terminal with one terminal running, shown. */
    private fun openTabs() {
        openChanges()
        compose.onNode(hasContentDescription(ADD)).performClick()
        compose.onNodeWithText("Browse the session's workspace").performClick()
        awaitText("f00.txt")
        compose.onNode(hasScrollToIndexAction() and inPanel).performScrollToNode(hasText(LAST_FILE))
        compose.onNodeWithText(LAST_FILE).assertIsDisplayed()
        scrolledTo = topFile()
        assertTrue("the tree scrolled", scrolledTo != "f00.txt")
        compose.onNode(hasContentDescription(ADD)).performClick()
        compose.onNodeWithText("A shell on the session computer").performClick()
        awaitText("Create new terminal")
        compose.onNodeWithText("Create new terminal").performClick()
        awaitUntil("a terminal to start") { creates() == 1 }
        awaitText("Terminal 1")
    }

    private fun assertTabsKept() {
        for (tab in listOf("Changes", "Files", "Terminal")) pill(tab).assertIsDisplayed()
        pill("Terminal").assert(isSelected())
        awaitText("Terminal 1")
        assertEquals("the terminal is the one already running", 1, creates())
        pill("Files").performClick()
        compose.waitForIdle()
        awaitText(scrolledTo)
        assertEquals("the tree keeps its scroll", scrolledTo, topFile())
    }

    private fun topFile(): String {
        val list = compose.onNode(hasScrollToIndexAction() and inPanel).fetchSemanticsNode().boundsInRoot
        return compose.onAllNodes(hasText(".txt", substring = true) and inPanel, useUnmergedTree = true)
            .fetchSemanticsNodes()
            .filter { it.layoutInfo.isPlaced && !it.boundsInRoot.isEmpty && it.boundsInRoot.bottom > list.top && it.boundsInRoot.top < list.bottom }
            .minBy { it.boundsInRoot.top }
            .config[SemanticsProperties.Text]
            .single()
            .text
    }

    private fun openFiles() {
        compose.onNode(hasContentDescription(ADD)).performClick()
        compose.onNodeWithText("Browse the session's workspace").performClick()
        awaitText("f00.txt")
    }

    private fun search() = compose.onNode(hasSetTextAction() and inPanel)

    private fun focusFilesSearch() {
        show()
        openChanges()
        openFiles()
        search().requestFocus()
        compose.waitForIdle()
        search().assertIsFocused()
    }

    private fun askPermission() {
        daemon.request("req-1", "daemon.request_permission", PERMISSION)
        runBlocking { chat.state.await { it.pendingPermissions.isNotEmpty() } }
        compose.waitForIdle()
    }

    private fun pickCommitted() {
        compose.onNode(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.DropdownList) and inPanel).performClick()
        compose.onNodeWithText("Committed").performClick()
        awaitText(NO_COMMITTED)
    }

    private fun review() {
        compose.onNode(hasText("Review") and !inPanel).performClick()
        compose.waitForIdle()
        awaitText("Uncommitted", substring = true)
    }

    private fun assertUncommitted(by: String) {
        assertTrue("$by must show Uncommitted", compose.onAllNodesWithText(NO_COMMITTED).fetchSemanticsNodes().isEmpty())
    }

    private fun creates() = daemon.calls.count { it.first == "daemon.create_terminal" }

    private val inPanel = hasAnyAncestor(hasTestTag(PANEL))

    /** The chat's header, the session menu at its end, is on screen. */
    private fun chatShows() {
        compose.onNode(hasContentDescription(MENU)).assertIsDisplayed()
    }

    private fun panel(): SemanticsNodeInteraction = compose.onNodeWithTag(PANEL).assertIsDisplayed()

    private fun pill(label: String) = compose.onNode(hasText(label) and inPanel and hasAnyAncestor(hasTestTag(PANEL_TABS)))

    private fun openChanges() {
        awaitText("Review")
        compose.onNodeWithText("Review").performClick()
        compose.waitForIdle()
        awaitText("Uncommitted", substring = true)
        panel()
    }

    private fun assertPanelClosed(by: String) {
        assertTrue("$by must close the panel", compose.onAllNodesWithTag(PANEL).fetchSemanticsNodes().isEmpty())
        assertTrue("$by must close Changes", compose.onAllNodesWithText("Uncommitted", substring = true).fetchSemanticsNodes().isEmpty())
    }

    private fun show(transcript: String = "[]", listing: String = LISTING): @Composable () -> Unit {
        openChat(transcript, listing)
        val content: @Composable () -> Unit = {
            inputMode = LocalInputModeManager.current
            FactoryTheme { Nav() }
        }
        composeContentSet = true
        compose.setContent(content)
        compose.waitForIdle()
        return content
    }

    private fun showWith(customDaemon: ScriptedDaemon, waitForDiff: Boolean): @Composable () -> Unit {
        daemon = customDaemon
        val connection = runBlocking { daemons.connect(daemon) }
        chat = ChatController("box", SESSION, MutableStateFlow(mapOf(MachineId("box") to connection)), syntheticCredentials, broker, scope)
        cleanups += { chat.close() }
        runBlocking {
            chat.status.await { it == ChatStatus.Ready }
            if (waitForDiff) chat.changes.state.await { it.diff != null }
        }
        val content: @Composable () -> Unit = {
            inputMode = LocalInputModeManager.current
            FactoryTheme { Nav() }
        }
        composeContentSet = true
        compose.setContent(content)
        compose.waitForIdle()
        return content
    }

    /** Android process death: saves Bundle from live controller, destroys Activity, recreates with a brand-new ChatController. */
    private fun simulateProcessDeath(backing: ScriptedDaemon, content: @Composable () -> Unit) {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val recreated = object : Application.ActivityLifecycleCallbacks {
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {
                if (savedInstanceState != null) {
                    chat.close()
                    val connection = runBlocking { daemons.connect(backing) }
                    chat = ChatController("box", SESSION, MutableStateFlow(mapOf(MachineId("box") to connection)), syntheticCredentials, broker, scope)
                    cleanups += { chat.close() }
                    runBlocking { chat.status.await { it == ChatStatus.Ready } }
                    (activity as ComponentActivity).setContent(content = content)
                }
            }

            override fun onActivityStarted(activity: Activity) {}
            override fun onActivityResumed(activity: Activity) {}
            override fun onActivityPaused(activity: Activity) {}
            override fun onActivityStopped(activity: Activity) {}
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
            override fun onActivityDestroyed(activity: Activity) {}
        }
        app.registerActivityLifecycleCallbacks(recreated)
        cleanups += { app.unregisterActivityLifecycleCallbacks(recreated) }
        compose.activityRule.scenario.recreate()
        compose.waitForIdle()
    }

    /** Process death where the recreated Activity mounts before the WebSocket reconnects. */
    private fun simulateProcessDeathOffline(content: @Composable () -> Unit): MutableStateFlow<Map<MachineId, ReadyStretch>> {
        val connections = MutableStateFlow<Map<MachineId, ReadyStretch>>(emptyMap())
        val app = ApplicationProvider.getApplicationContext<Application>()
        val recreated = object : Application.ActivityLifecycleCallbacks {
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {
                if (savedInstanceState != null) {
                    chat.close()
                    chat = ChatController("box", SESSION, connections, syntheticCredentials, broker, scope)
                    cleanups += { chat.close() }
                    (activity as ComponentActivity).setContent(content = content)
                }
            }

            override fun onActivityStarted(activity: Activity) {}
            override fun onActivityResumed(activity: Activity) {}
            override fun onActivityPaused(activity: Activity) {}
            override fun onActivityStopped(activity: Activity) {}
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
            override fun onActivityDestroyed(activity: Activity) {}
        }
        app.registerActivityLifecycleCallbacks(recreated)
        cleanups += { app.unregisterActivityLifecycleCallbacks(recreated) }
        compose.activityRule.scenario.recreate()
        compose.waitForIdle()
        return connections
    }

    private fun findTerminalView(): TerminalView? {
        var found: TerminalView? = null
        compose.runOnUiThread {
            fun walk(v: View) {
                if (found != null) return
                if (v is TerminalView) {
                    found = v
                    return
                }
                if (v is ViewGroup) for (i in 0 until v.childCount) walk(v.getChildAt(i))
            }
            walk(compose.activity.window.decorView)
        }
        return found
    }

    private fun visibleText(view: TerminalView): String {
        var text = ""
        compose.runOnUiThread {
            val emu = view.currentSession?.emulator ?: return@runOnUiThread
            text = emu.screen.getSelectedText(0, view.topRow, emu.mColumns, view.topRow + emu.mRows - 1)
        }
        return text
    }

    /** The session in a 1280dp window whose content is [width] wide, so a width change resizes it without a recreation. */
    private fun showResizable(width: () -> Int) {
        openChat()
        composeContentSet = true
        compose.setContent {
            val density = LocalDensity.current
            val window = object : WindowInfo {
                override val isWindowFocused = true
                override val containerSize get() = with(density) { IntSize(width().dp.roundToPx(), 900.dp.roundToPx()) }
            }
            CompositionLocalProvider(LocalWindowInfo provides window) { FactoryTheme { Box(Modifier.width(width().dp)) { Nav() } } }
        }
        compose.waitForIdle()
    }

    /** MainActivity's wiring in small: the session in AdaptiveNav beside a stand-in sidebar. */
    @Composable
    private fun Nav() {
        AdaptiveNav(
            router = router,
            sidebarState = sidebar,
            sidebar = { toggle ->
                Column {
                    SidebarToggle(toggle)
                    BasicText("Sidebar list")
                }
            },
            home = { BasicText("New session screen", Modifier.testTag("home")) },
            screen = { screen ->
                if (screen is Screen.Session) key(screen.open.sessionId) { ChatScreen(chat, TITLE, onBack = { router.requestClose(screen) }) }
            },
            overlay = {
                if (sheetOpen) {
                    BackHandler { sheetOpen = false }
                    BasicText("Account sheet")
                }
            },
            overlayShown = sheetOpen,
        )
    }

    private fun openChat(transcript: String = "[]", listing: String = LISTING) {
        daemon = ScriptedDaemon(
            transcript,
            gitDiff = DIFF,
            answers = mapOf(
                "daemon.list_files" to listing,
                "daemon.list_terminals" to """{"terminals":[]}""",
                "daemon.create_terminal" to """{"success":true}""",
            ),
        )
        val connection = runBlocking { daemons.connect(daemon) }
        chat = ChatController("box", SESSION, MutableStateFlow(mapOf(MachineId("box") to connection)), syntheticCredentials, broker, scope)
        cleanups += { chat.close() }
        runBlocking {
            chat.status.await { it == ChatStatus.Ready }
            // The chip waits on the stats-only diff the settled session asks for.
            chat.changes.state.await { it.diff != null }
        }
    }

    /** A window class change the way Android makes one: a configuration change that recreates the activity. */
    private fun cross(qualifiers: String, content: @Composable () -> Unit) {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val recreated = object : Application.ActivityLifecycleCallbacks {
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {
                if (savedInstanceState != null) (activity as ComponentActivity).setContent(content = content)
            }

            override fun onActivityStarted(activity: Activity) {}
            override fun onActivityResumed(activity: Activity) {}
            override fun onActivityPaused(activity: Activity) {}
            override fun onActivityStopped(activity: Activity) {}
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
            override fun onActivityDestroyed(activity: Activity) {}
        }
        app.registerActivityLifecycleCallbacks(recreated)
        cleanups += { app.unregisterActivityLifecycleCallbacks(recreated) }
        RuntimeEnvironment.setQualifiers(qualifiers)
        compose.activityRule.scenario.recreate()
        compose.waitForIdle()
    }

    private fun back() {
        compose.runOnUiThread { compose.activity.onBackPressedDispatcher.onBackPressed() }
        compose.waitForIdle()
    }

    private fun awaitText(text: String, substring: Boolean = false) = awaitUntil("\"$text\" to show") { compose.onAllNodesWithText(text, substring = substring).fetchSemanticsNodes().isNotEmpty() }

    /** Idles Compose when a resumed root exists, otherwise drains the main looper directly to avoid ComposeRootRegistry's 2 s wait. */
    private fun awaitUntil(what: String, done: () -> Boolean) {
        val deadline = System.nanoTime() + 5_000_000_000
        while (true) {
            if (composeContentSet && runCatching { compose.activityRule.scenario.state }.getOrNull() == Lifecycle.State.RESUMED) {
                compose.waitForIdle()
            } else {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
            }
            if (done()) return
            check(System.nanoTime() < deadline) { "timed out waiting for $what" }
            Thread.sleep(10)
        }
    }

    private fun fakeAppTask(id: Int): ActivityManager.AppTask {
        val task = ShadowAppTask.newInstance()
        val info = ActivityManager.RecentTaskInfo().apply {
            taskId = id
            @Suppress("DEPRECATION")
            persistentId = id
        }
        Shadow.extract<ShadowAppTask>(task).setTaskInfo(info)
        return task
    }

    private companion object {
        const val TITLE = "Fix queued discard"
        const val PANEL = "session panel"
        const val PANEL_TABS = "session panel tabs"
        const val CLOSE = "Close panel"
        const val ADD = "Add panel"
        const val SHOW_PANEL = "Show panel"
        const val MENU = "Session menu"
        const val LAST_FILE = "f59.txt"
        const val QUIET_MS = 300L
        const val NO_COMMITTED = "No committed changes detected."
        const val DRAFT = "Document the retry behavior"
        const val PERMISSION = """{"sessionId":"$SESSION","toolUses":[{"toolUse":{"id":"t1","name":"Execute","input":{"command":"ls"}},"confirmationType":"exec"}],""" +
            """"options":[{"label":"Yes","value":"proceed_once"},{"label":"No","value":"cancel"}]}"""
        const val TRANSCRIPT = "transcript"
        const val EMPTY_LISTING = """{"files":[],"totalFiles":0,"truncated":false}"""
        val MESSAGES = (0 until 40).joinToString(",", "[", "]") { """{"id":"u$it","role":"user","content":[{"type":"text","text":"Message $it"}]}""" }
        const val CLEAN_DIFF = """{"success":true,"data":{"diff":"","branch":"feature","baseBranch":"main",""" +
            """"unstagedFiles":[],"unstagedTotalAdditions":0,"unstagedTotalDeletions":0}}"""
        const val DIFF = """{"success":true,"data":{"diff":"","branch":"feature","baseBranch":"main",""" +
            """"unstagedFiles":[{"path":"app/Queue.kt","additions":41,"deletions":9,"status":"modified"}],"unstagedTotalAdditions":41,"unstagedTotalDeletions":9}}"""
        val LISTING = (0 until 60).joinToString(",", """{"files":[""", """],"totalFiles":60,"truncated":false}""") { "\"f%02d.txt\"".format(it) }
    }
}

internal class TaskSpillTestActivity : ComponentActivity() {
    var fakeTaskId: Int = 0

    override fun getTaskId(): Int = fakeTaskId
}

@RunWith(RobolectricTestRunner::class)
class PanelDraftSpillsSdkTest {
    @Test
    @Config(sdk = [28])
    @Suppress("DEPRECATION")
    fun recentTaskIdPreservesStoppedBackgroundTasksOnApi28() {
        val stoppedLegacy = ActivityManager.RecentTaskInfo().apply {
            id = -1
            persistentId = 42
        }
        assertEquals(42, PanelDraftSpills.recentTaskId(stoppedLegacy))
        assertNull(PanelDraftSpills.recentTaskId(null))
    }

    @Test
    @Config(sdk = [29])
    @Suppress("DEPRECATION")
    fun recentTaskIdReadsTaskIdOnApi29() {
        val modern = ActivityManager.RecentTaskInfo().apply {
            taskId = 77
            persistentId = -1
        }
        assertEquals(77, PanelDraftSpills.recentTaskId(modern))
        assertNull(PanelDraftSpills.recentTaskId(null))
    }
}
