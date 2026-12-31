package dev.parthd.android

import android.app.Activity
import android.app.Application
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.WindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertAll
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertLeftPositionInRootIsEqualTo
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.assertWidthIsEqualTo
import androidx.compose.ui.test.click
import androidx.compose.ui.test.swipe
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.test.swipeRight
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isSelected
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import dev.parthd.android.chat.ApprovalsBroker
import dev.parthd.android.chat.BindSessionDrafts
import dev.parthd.android.chat.ChatController
import dev.parthd.android.chat.ChatScreen
import dev.parthd.android.chat.ChatSessions
import dev.parthd.android.chat.ChatStatus
import dev.parthd.android.chat.DaemonHarness
import dev.parthd.android.chat.LocalSessionDraftStore
import dev.parthd.android.chat.SESSION
import dev.parthd.android.chat.ScriptedDaemon
import dev.parthd.android.chat.SessionDraftStore
import dev.parthd.android.chat.await
import dev.parthd.android.chat.closePanel
import dev.parthd.android.chat.showPanel
import dev.parthd.android.chat.syntheticCredentials
import dev.parthd.android.debug.export.ExportState
import dev.parthd.android.home.ACCOUNT_FOOTER_TAG
import dev.parthd.android.home.Account
import dev.parthd.android.home.AccountSheet
import dev.parthd.android.home.Connection
import dev.parthd.android.home.Sidebar
import dev.parthd.android.home.projectTag
import dev.parthd.android.machines.ConnectionMode
import dev.parthd.android.machines.Kind
import dev.parthd.android.machines.Machine
import dev.parthd.android.machines.MachinePrefs
import dev.parthd.android.machines.MachineSheet
import dev.parthd.android.machines.MachineStatus
import dev.parthd.android.machines.MachineUi
import dev.parthd.android.sessions.ProjectGroup
import dev.parthd.android.sessions.SearchState
import dev.parthd.android.sessions.SessionSearch
import dev.parthd.android.sessions.SessionStatus
import dev.parthd.android.sessions.SessionSummary
import dev.parthd.android.sessions.SessionsState
import dev.parthd.android.ui.components.BottomSheet
import dev.parthd.android.ui.theme.FactoryTheme
import dev.parthd.protocol.ReadyStretch
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** The shell at each window class: a docked sidebar from 840dp, a drawer below, and one stack of screens at every size. */
@RunWith(RobolectricTestRunner::class)
class TwoPaneTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val broker = ApprovalsBroker()
    private val daemons = DaemonHarness(broker)
    private val cleanups = mutableListOf<() -> Unit>()
    private val sidebar = SidebarState()
    private var fontScale by mutableStateOf(1f)
    private val connections = MutableStateFlow<Map<MachineId, ReadyStretch>>(emptyMap())
    private val chats = ChatSessions(scope, connections, syntheticCredentials, broker)
    private val drafts = SessionDraftStore("acct-test")
    private val search = SessionSearch(scope, connections)
    private var router = NavRouter(closeChat = { m, s -> chats.close(m.value, s) }, clearSearch = search::clear)

    private fun seed(vararg screens: Screen) {
        router = NavRouter(NavStack(screens.toList()), closeChat = { m, s -> chats.close(m.value, s) }, clearSearch = search::clear)
    }

    /** As MainActivity takes a sidebar tap: the drawer closes and the tap replaces what is open. */
    private fun tap(screen: Screen?) {
        router.requestFromHome(screen, sidebar)
    }

    @After
    fun tearDown() {
        cleanups.asReversed().forEach { it() }
        scope.cancel()
        daemons.close()
    }

    @Test
    fun theWindowClassesSplitAt600And840And1200() {
        assertEquals(WindowClass.Compact, WindowClass.of(599.dp))
        assertEquals(WindowClass.Medium, WindowClass.of(600.dp))
        assertEquals(WindowClass.Medium, WindowClass.of(839.dp))
        assertEquals(WindowClass.Expanded, WindowClass.of(840.dp))
        assertEquals(WindowClass.Expanded, WindowClass.of(1199.dp))
        assertEquals(WindowClass.Large, WindowClass.of(1200.dp))
        assertEquals(listOf(332.dp, 280.dp, 260.dp, 300.dp), WindowClass.entries.map { it.sidebarWidth })
        assertEquals(listOf(false, false, true, true), WindowClass.entries.map { it.docksSidebar })
    }

    @Test
    @Config(qualifiers = "w1280dp-h800dp")
    fun at1280dpTheSidebarDocks300dpBesideTheOpenScreen() = assertDocked(1280, 300)

    @Test
    @Config(qualifiers = "w1200dp-h800dp")
    fun at1200dpTheSidebarDocks300dpBesideTheOpenScreen() = assertDocked(1200, 300)

    @Test
    @Config(qualifiers = "w1199dp-h800dp")
    fun at1199dpTheSidebarDocks260dpBesideTheOpenScreen() = assertDocked(1199, 260)

    @Test
    @Config(qualifiers = "w900dp-h600dp")
    fun at900dpTheSidebarDocks260dpBesideTheOpenScreen() = assertDocked(900, 260)

    @Test
    @Config(qualifiers = "w840dp-h900dp")
    fun at840dpTheSidebarDocks260dpBesideTheOpenScreen() = assertDocked(840, 260)

    @Test
    @Config(qualifiers = "w839dp-h600dp")
    fun at839dpTheOpenScreenFillsTheWindowAndTheDrawerIs280dp() = assertDrawer(839, 280)

    @Test
    @Config(qualifiers = "w673dp-h841dp")
    fun at673dpTheOpenScreenFillsTheWindowAndTheDrawerIs280dp() = assertDrawer(673, 280)

    @Test
    @Config(qualifiers = "w600dp-h900dp")
    fun at600dpTheOpenScreenFillsTheWindowAndTheDrawerIs280dp() = assertDrawer(600, 280)

    @Test
    @Config(qualifiers = "w599dp-h900dp")
    fun at599dpTheOpenScreenFillsTheWindowAndTheDrawerIs332dp() = assertDrawer(599, 332)

    @Test
    @Config(qualifiers = "w411dp-h900dp")
    fun at411dpTheOpenScreenFillsTheWindowAndTheDrawerIs332dp() = assertDrawer(411, 332)

    @Test
    @Config(qualifiers = "w360dp-h740dp")
    fun at360dpTheDrawerLeaves56dpOfTheScreenShowing() = assertDrawer(360, 304)

    @Test
    @Config(qualifiers = "w320dp-h640dp")
    fun at320dpTheDrawerLeaves56dpOfTheScreenShowing() = assertDrawer(320, 264)

    @Test
    @Config(qualifiers = "w1280dp-h800dp")
    fun withNothingOpenTheNewSessionScreenShowsBesideTheDockedSidebar() {
        show()
        compose.onNodeWithTag(SIDEBAR_TAG).assertIsDisplayed().assertWidthIsEqualTo(300.dp)
        compose.onNode(hasText(HOME) and hasAnyAncestor(hasTestTag(CONTENT_TAG))).assertIsDisplayed()
        assertTrue("the docked sidebar's toggle is in its own header", compose.onAllNodesWithTag(CONTENT_TOGGLE).fetchSemanticsNodes().isEmpty())
    }

    @Test
    @Config(qualifiers = "w411dp-h900dp")
    fun withNothingOpenTheNewSessionScreenFillsAPhoneWithTheToggleInItsBar() {
        show()
        assertTrue(compose.onAllNodesWithTag(SIDEBAR_TAG).fetchSemanticsNodes().isEmpty())
        compose.onNodeWithText(HOME).assertIsDisplayed()
        compose.onNodeWithTag(CONTENT_TOGGLE).assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "w411dp-h900dp")
    fun theDrawerClosesOnTheScrimOnBackOnItsToggleAndOnATapThatOpensSomething() {
        show()
        openDrawer()
        compose.onRoot().performTouchInput { click(Offset(right - 10f, centerY)) }
        compose.waitForIdle()
        assertDrawerClosed("the scrim")

        openDrawer()
        back()
        assertDrawerClosed("Back")
        assertFalse("Back with the drawer closed and nothing open must leave the app", backIsHandled())

        openDrawer()
        compose.onNode(hasContentDescription("Toggle sidebar") and hasAnyAncestor(hasTestTag(SIDEBAR_TAG))).performClick()
        compose.waitForIdle()
        assertDrawerClosed("its toggle")

        openDrawer()
        compose.onNodeWithText("Open s2").performClick()
        compose.waitForIdle()
        assertDrawerClosed("a tap")
        compose.onNodeWithText("Session s2").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "w411dp-h900dp")
    fun swipingRightAcrossContentOpensTheDrawerFromInsideTheScreen() {
        show()
        assertDrawerClosed("initial")

        // Start well inside the content (outside the system Back gesture left edge).
        compose.onRoot().performTouchInput {
            swipeRight(startX = width * 0.35f, endX = width * 0.9f, durationMillis = 200)
        }
        compose.waitForIdle()
        assertTrue("swiping right must open the drawer", sidebar.drawerOpen)
        compose.onNodeWithTag(SIDEBAR_TAG).assertIsDisplayed().assertLeftPositionInRootIsEqualTo(0.dp)
    }

    @Test
    @Config(qualifiers = "w411dp-h900dp")
    fun aShortSlowSwipeRightSnapsBackClosed() {
        show()
        compose.onRoot().performTouchInput {
            val start = Offset(width * 0.3f, centerY)
            // Drag ~48dp slowly (< 50% of 332dp drawer width and well below fling velocity).
            val end = Offset(start.x + 48.dp.toPx(), centerY)
            swipe(start = start, end = end, durationMillis = 600)
        }
        compose.waitForIdle()
        assertDrawerClosed("a short slow swipe")
    }

    @Test
    @Config(qualifiers = "w411dp-h900dp")
    fun swipingLeftOnAClickableSidebarRowTracksMidDragClosesDrawerAndDoesNotClick() {
        show(realSidebar = true)
        openDrawer()
        assertEquals(null, router.top)

        compose.onNodeWithText("Fix the login race").performTouchInput {
            down(center)
            moveBy(Offset(-120.dp.toPx(), 0f))
        }
        compose.waitForIdle()
        val midLeft = compose.onNodeWithTag(SIDEBAR_TAG).fetchSemanticsNode().boundsInRoot.left
        assertTrue("swiping left on a sidebar row must track mid-drag (left=$midLeft)", midLeft < -20f)

        compose.onNodeWithText("Fix the login race").performTouchInput {
            moveBy(Offset(-180.dp.toPx(), 0f))
            up()
        }
        compose.waitForIdle()
        assertDrawerClosed("swiping left on a clickable sidebar row")
        assertEquals("swiping left on a sidebar row must not invoke its click", null, router.top)
        compose.onNodeWithText(HOME).assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "w411dp-h900dp")
    fun swipingLeftOnTheScrimTracksMidDragAndClosesSmoothlyWithoutScrimClick() {
        show()
        openDrawer()

        // Short slow drag left starting on the scrim tracks mid-drag and snaps back open (proving scrim onClick did not fire).
        compose.onRoot().performTouchInput {
            down(Offset(right - 10f, centerY))
            moveBy(Offset(-50.dp.toPx(), 0f), delayMillis = 250L)
        }
        compose.waitForIdle()
        val shortMidLeft = compose.onNodeWithTag(SIDEBAR_TAG).fetchSemanticsNode().boundsInRoot.left
        assertTrue("dragging left on the scrim must track mid-drag (left=$shortMidLeft)", shortMidLeft < -10f)
        compose.onRoot().performTouchInput { up() }
        compose.waitForIdle()
        assertTrue("short slow drag left on the scrim must snap back open, not click-dismiss", sidebar.drawerOpen)
        compose.onNodeWithTag(SIDEBAR_TAG).assertIsDisplayed().assertLeftPositionInRootIsEqualTo(0.dp)

        // Full swipe left starting on the scrim tracks mid-drag and closes the drawer.
        compose.onRoot().performTouchInput {
            down(Offset(right - 10f, centerY))
            moveBy(Offset(-120.dp.toPx(), 0f))
        }
        compose.waitForIdle()
        val fullMidLeft = compose.onNodeWithTag(SIDEBAR_TAG).fetchSemanticsNode().boundsInRoot.left
        assertTrue("full swipe left on the scrim must track mid-drag (left=$fullMidLeft)", fullMidLeft < -20f)
        compose.onRoot().performTouchInput {
            moveBy(Offset(-180.dp.toPx(), 0f))
            up()
        }
        compose.waitForIdle()
        assertDrawerClosed("swiping left on the scrim")
    }

    @Test
    @Config(qualifiers = "w411dp-h900dp")
    fun swipingRightStartingOnClickableContentOpensDrawerWithoutInvokingClick() {
        var clicks = 0
        show(
            home = {
                Box(Modifier.fillMaxSize().clickable { clicks++ }.testTag("clickable content")) {
                    ContentToggle()
                    BasicText(HOME)
                }
            },
        )
        compose.onNodeWithTag("clickable content").performTouchInput {
            swipeRight(startX = width * 0.25f, endX = width * 0.9f, durationMillis = 200)
        }
        compose.waitForIdle()
        assertTrue("swiping right from clickable content must open the drawer", sidebar.drawerOpen)
        compose.onNodeWithTag(SIDEBAR_TAG).assertIsDisplayed().assertLeftPositionInRootIsEqualTo(0.dp)
        assertEquals("drawer swipe must cancel the underlying clickable press", 0, clicks)
    }

    @Test
    @Config(qualifiers = "w411dp-h900dp")
    fun swipingRightOverAnOpenInScreenSheetDoesNotOpenTheDrawer() {
        var sheetVisible by mutableStateOf(true)
        var dismisses = 0
        show(
            home = {
                Box(Modifier.fillMaxSize()) {
                    FakeHome()
                    BottomSheet(visible = sheetVisible, onDismiss = { dismisses++; sheetVisible = false }) {
                        Box(Modifier.fillMaxWidth().height(160.dp).testTag("sheet body")) {
                            BasicText("In-screen sheet")
                        }
                    }
                }
            },
        )
        compose.onNodeWithText("In-screen sheet").assertIsDisplayed()

        // Swipe right over the sheet scrim.
        compose.onRoot().performTouchInput {
            swipe(start = Offset(width * 0.2f, height * 0.2f), end = Offset(width * 0.9f, height * 0.2f), durationMillis = 200)
        }
        compose.waitForIdle()
        assertDrawerClosed("swiping right over an open in-screen sheet scrim")
        assertEquals("swiping the sheet scrim must not dismiss the sheet", 0, dismisses)

        // Swipe right over the sheet body itself.
        compose.onNodeWithTag("sheet body", useUnmergedTree = true).performTouchInput {
            swipeRight(startX = width * 0.2f, endX = width * 0.9f, durationMillis = 200)
        }
        compose.waitForIdle()
        assertDrawerClosed("swiping right over an open in-screen sheet body")
        assertEquals("swiping the sheet body must not dismiss the sheet", 0, dismisses)

        // Tapping the scrim still dismisses the sheet, and drawer swipe works again afterward.
        compose.onRoot().performTouchInput { click(Offset(width * 0.5f, height * 0.2f)) }
        compose.waitForIdle()
        assertEquals(1, dismisses)
        assertFalse(sheetVisible)

        compose.onRoot().performTouchInput {
            swipeRight(startX = width * 0.25f, endX = width * 0.9f, durationMillis = 200)
        }
        compose.waitForIdle()
        assertTrue("drawer swipe must work once the in-screen sheet closes", sidebar.drawerOpen)
    }

    @Test
    @Config(qualifiers = "w411dp-h900dp")
    fun backDuringAMidFlightOpeningDragCancelsDrawerAndDoesNotPopTheUnderlyingScreen() {
        seed(Screen.Inbox)
        show()
        compose.onNodeWithText("Inbox screen").assertIsDisplayed()

        compose.onRoot().performTouchInput {
            down(Offset(width * 0.15f, centerY))
            moveBy(Offset(200.dp.toPx(), 0f))
        }
        compose.waitForIdle()
        val midLeft = compose.onNodeWithTag(SIDEBAR_TAG).fetchSemanticsNode().boundsInRoot.left
        assertTrue("drawer must be partially open mid-drag (left=$midLeft)", midLeft < 0f)
        assertFalse("drawer state is still closed mid-opening drag", sidebar.drawerOpen)

        back()
        assertDrawerClosed("Back during a mid-flight opening drag")
        assertEquals("Back must not pop the screen under a partially dragged drawer", Screen.Inbox, router.top)
        compose.onNodeWithText("Inbox screen").assertIsDisplayed()

        // Continuing and releasing the cancelled pointer must not reopen the drawer.
        compose.onRoot().performTouchInput {
            moveBy(Offset(80.dp.toPx(), 0f))
            up()
        }
        compose.waitForIdle()
        assertDrawerClosed("releasing the cancelled pointer after Back")
        assertEquals(Screen.Inbox, router.top)

        // Once closed, a subsequent Back pops the underlying screen normally.
        back()
        compose.onNodeWithText(HOME).assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "w411dp-h900dp")
    fun swipingRightDoesNotOpenTheDrawerWhileAnOverlayIsShown() {
        show(overlay = { BasicText("Sheet", Modifier.testTag("sheet")) }, overlayShown = true)
        compose.onRoot().performTouchInput {
            swipeRight(startX = width * 0.25f, endX = width * 0.9f, durationMillis = 200)
        }
        compose.waitForIdle()
        assertDrawerClosed("overlay shown")
    }

    @Test
    @Config(qualifiers = "w1280dp-h800dp")
    fun swipingRightDoesNotOpenADrawerWhenDockedSidebarIsCollapsed() {
        show()
        compose.onNode(hasContentDescription("Toggle sidebar") and hasAnyAncestor(hasTestTag(SIDEBAR_TAG))).performClick()
        compose.waitForIdle()
        assertTrue(sidebar.collapsed)
        assertTrue(compose.onAllNodesWithTag(SIDEBAR_TAG).fetchSemanticsNodes().isEmpty())

        compose.onRoot().performTouchInput {
            swipeRight(startX = width * 0.2f, endX = width * 0.7f, durationMillis = 200)
        }
        compose.waitForIdle()
        assertFalse("docked widths must not open the narrow drawer", sidebar.drawerOpen)
        assertTrue("collapsed docked sidebar stays collapsed on swipe", sidebar.collapsed)
        assertTrue(compose.onAllNodesWithTag(SIDEBAR_TAG).fetchSemanticsNodes().isEmpty())
    }

    @Test
    @Config(qualifiers = "w411dp-h900dp")
    fun aHorizontallyScrollableChildConsumesHorizontalDragWithoutOpeningTheDrawer() {
        val scrollState = ScrollState(initial = 300)
        show(
            home = {
                Column(Modifier.fillMaxSize()) {
                    ContentToggle()
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .height(120.dp)
                            .horizontalScroll(scrollState)
                            .testTag("hscroll"),
                    ) {
                        Box(Modifier.width(1200.dp).height(120.dp)) {
                            BasicText("Wide horizontal content")
                        }
                    }
                }
            },
        )
        assertEquals(300, scrollState.value)

        // Swiping right inside the horizontal scroll scrolls the child back toward 0 without opening the drawer.
        compose.onNodeWithTag("hscroll").performTouchInput {
            swipeRight(startX = width * 0.2f, endX = width * 0.85f, durationMillis = 200)
        }
        compose.waitForIdle()
        assertTrue("horizontal child should have scrolled toward 0 (was ${scrollState.value})", scrollState.value < 300)
        assertDrawerClosed("horizontal child drag while scrolled")

        // Even once at the left edge (scroll == 0), dragging on the horizontal scroll yields to the child.
        compose.onNodeWithTag("hscroll").performTouchInput {
            swipeRight(startX = width * 0.2f, endX = width * 0.85f, durationMillis = 200)
        }
        compose.waitForIdle()
        assertDrawerClosed("horizontal child drag at edge")
    }

    @Test
    @Config(qualifiers = "w411dp-h900dp")
    fun aShortSlowSwipeLeftOnAnOpenDrawerSnapsBackOpenAndVerticalSwipeDoesNotOpenClosedDrawer() {
        show()
        compose.onRoot().performTouchInput {
            swipe(
                start = Offset(width * 0.3f, height * 0.2f),
                end = Offset(width * 0.4f, height * 0.8f),
                durationMillis = 200,
            )
        }
        compose.waitForIdle()
        assertDrawerClosed("vertical swipe")

        openDrawer()
        compose.onNodeWithTag(SIDEBAR_TAG).performTouchInput {
            val start = Offset(right * 0.8f, centerY)
            val end = Offset(start.x - 48.dp.toPx(), centerY)
            swipe(start = start, end = end, durationMillis = 600)
        }
        compose.waitForIdle()
        assertTrue("a short slow swipe left must snap back open", sidebar.drawerOpen)
        compose.onNodeWithTag(SIDEBAR_TAG).assertIsDisplayed().assertLeftPositionInRootIsEqualTo(0.dp)
    }

    @Test
    fun aLiveResizeToDockedWhileDraggingResetsTheDrawerWithoutComposingTwoSidebars() {
        var widthDp by mutableStateOf(700)
        val density = compose.density.density
        val window = object : WindowInfo {
            override val isWindowFocused = true
            override val containerSize: IntSize get() = IntSize((widthDp * density).toInt(), (900 * density).toInt())
        }
        seed(Screen.Inbox)
        compose.setContent {
            CompositionLocalProvider(LocalWindowInfo provides window) {
                FactoryTheme { Nav(null, { FakeHome() }, {}, realSidebar = true) }
            }
        }
        compose.waitForIdle()

        // Start a right drag halfway open and leave the pointer down while widening past 840dp.
        compose.onRoot().performTouchInput {
            down(Offset(width * 0.2f, centerY))
            moveBy(Offset(140.dp.toPx(), 0f))
        }
        compose.waitForIdle()
        assertEquals(1, compose.onAllNodesWithTag(SIDEBAR_TAG).fetchSemanticsNodes().size)

        widthDp = 1000
        compose.waitForIdle()
        assertEquals(1, compose.onAllNodesWithTag(SIDEBAR_TAG).fetchSemanticsNodes().size)
        compose.onNodeWithTag(SIDEBAR_TAG).assertWidthIsEqualTo(260.dp)
        assertFalse(sidebar.drawerOpen)
    }

    @Test
    @Config(qualifiers = "w1280dp-h800dp")
    fun theDockedSidebarCollapsesAndTheContentsToggleBringsItBack() {
        seed(Screen.Inbox)
        show()
        compose.onNode(hasContentDescription("Toggle sidebar") and hasAnyAncestor(hasTestTag(SIDEBAR_TAG))).performClick()
        compose.waitForIdle()
        assertTrue("collapsed", compose.onAllNodesWithTag(SIDEBAR_TAG).fetchSemanticsNodes().isEmpty())
        compose.onNodeWithTag(CONTENT_TAG).assertLeftPositionInRootIsEqualTo(0.dp).assertWidthIsEqualTo(1280.dp)
        compose.onNodeWithText("Inbox screen").assertIsDisplayed()

        compose.onNodeWithTag(CONTENT_TOGGLE).performClick()
        compose.waitForIdle()
        compose.onNodeWithTag(SIDEBAR_TAG).assertIsDisplayed().assertWidthIsEqualTo(300.dp)
        assertTrue(compose.onAllNodesWithTag(CONTENT_TOGGLE).fetchSemanticsNodes().isEmpty())
    }

    @Test
    @Config(qualifiers = "w1280dp-h800dp")
    fun backBesideTheDockedSidebarClosesTheTopScreenThenLeavesTheApp() {
        seed(Screen.Inbox, Screen.Session(OPEN))
        show()
        compose.onNodeWithText("Session s1").assertIsDisplayed()
        back()
        compose.onNodeWithText("Inbox screen").assertIsDisplayed()
        compose.onNodeWithTag(SIDEBAR_TAG).assertIsDisplayed()
        back()
        compose.onNodeWithText(HOME).assertIsDisplayed()
        assertFalse("Back with nothing open must leave the app", backIsHandled())
    }

    @Test
    @Config(qualifiers = "w411dp-h900dp")
    fun backOnAPhoneClosesTheDrawerThenTheTopScreenThenLeavesTheApp() {
        seed(Screen.Inbox, Screen.Session(OPEN))
        show()
        openDrawer()
        back()
        assertDrawerClosed("Back")
        compose.onNodeWithText("Session s1").assertIsDisplayed()
        back()
        compose.onNodeWithText("Inbox screen").assertIsDisplayed()
        back()
        compose.onNodeWithText(HOME).assertIsDisplayed()
        assertFalse("Back with nothing open must leave the app", backIsHandled())
    }

    @Test
    @Config(qualifiers = "w1280dp-h800dp")
    fun aSidebarTapReplacesTheOpenScreenSoBackDoesNotReturnToIt() {
        seed(Screen.Inbox, Screen.Session(OPEN))
        show()
        compose.onNodeWithText("Open s2").performClick()
        compose.onNodeWithText("Session s2").assertIsDisplayed()
        back()
        compose.onNodeWithText(HOME).assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "w1280dp-h800dp")
    fun aSheetOverTheContentKeepsItsFormWhenASidebarTapReplacesTheScreenUnderIt() {
        seed(Screen.Missions)
        show(overlay = { BasicTextField(rememberTextFieldState(), Modifier.testTag("sheet field")) })
        compose.onNodeWithTag("sheet field").performTextInput("Checkout redesign")
        compose.onNodeWithText("Open s2").performClick()
        compose.onNodeWithText("Session s2").assertIsDisplayed()
        compose.onNodeWithTag("sheet field").assertTextEquals("Checkout redesign")
    }

    @Test
    @Config(qualifiers = "w1280dp-h800dp")
    fun besideTheDockedSidebarItsSheetsCoverOnlyTheContent() {
        show(overlay = { BasicText("Sheet", Modifier.testTag("sheet")) })
        compose.onNodeWithTag("sheet").assertLeftPositionInRootIsEqualTo(301.dp)
    }

    @Test
    @Config(qualifiers = "w411dp-h900dp")
    fun onAPhoneTheSidebarsSheetsCoverTheWholeWindow() {
        seed(Screen.Inbox)
        show(overlay = { BasicText("Sheet", Modifier.testTag("sheet")) })
        compose.onNodeWithTag("sheet").assertLeftPositionInRootIsEqualTo(0.dp)
    }

    @Test
    @Config(qualifiers = "w900dp-h600dp")
    fun largeTextStillFitsTheDockedSidebar() {
        show(realSidebar = true)
        for (scale in listOf(1.3f, 2.0f)) {
            fontScale = scale
            compose.waitForIdle()
            compose.onNodeWithTag(SIDEBAR_TAG).assertWidthIsEqualTo(260.dp)
            compose.onAllNodesWithText("New Session").assertAll(SemanticsMatcher("on screen") { it.boundsInRoot.width > 0 })
            compose.onNodeWithText(HOME).assertIsDisplayed()
            compose.onNodeWithText("Add the Changes tab").assertIsDisplayed()
        }
    }

    @Test
    @Config(qualifiers = "w320dp-h640dp")
    fun largeTextStillFitsTheDrawerAt320dp() {
        show(realSidebar = true)
        openDrawer()
        for (scale in listOf(1.3f, 2.0f)) {
            fontScale = scale
            compose.waitForIdle()
            compose.onNodeWithTag(SIDEBAR_TAG).assertWidthIsEqualTo(264.dp)
            compose.onNodeWithText("Add the Changes tab").assertIsDisplayed()
        }
    }

    @Test
    @Config(qualifiers = "w412dp-h915dp")
    fun theDrawerKeepsMoreAndACollapsedProjectWhenItClosesAndOpensAgain() {
        seed(Screen.Inbox)
        show(realSidebar = true)
        openDrawer()
        compose.onNodeWithText("More").performClick()
        compose.onNodeWithTag(projectTag(ProjectGroup(MachineId("box"), null, "/work/app", "app", emptyList()))).performClick()
        compose.onNodeWithText("Fix the login race").assertDoesNotExist()

        compose.runOnUiThread { sidebar.closeDrawer() }
        compose.waitForIdle()
        assertDrawerClosed("closeDrawer")
        openDrawer()
        compose.onNodeWithText("Mission Control").assertIsDisplayed()
        compose.onNodeWithText("Fix the login race").assertDoesNotExist()
    }

    @Test
    fun anOpenDrawerThatWidensPast840dpWithoutARecreationDocksTheSidebar() {
        var widthDp by mutableStateOf(700)
        val density = compose.density.density
        val window = object : WindowInfo {
            override val isWindowFocused = true
            override val containerSize: IntSize get() = IntSize((widthDp * density).toInt(), (900 * density).toInt())
        }
        seed(Screen.Inbox)
        sidebar.toggle(WindowClass.Medium)
        compose.setContent {
            CompositionLocalProvider(LocalWindowInfo provides window) {
                FactoryTheme { Nav(null, { FakeHome() }, {}, realSidebar = true) }
            }
        }
        compose.waitForIdle()
        compose.onNodeWithTag(SIDEBAR_TAG).assertWidthIsEqualTo(280.dp)

        widthDp = 1000
        compose.waitForIdle()
        compose.onNodeWithTag(SIDEBAR_TAG).assertWidthIsEqualTo(260.dp)
        compose.onNodeWithText("Add the Changes tab").assertIsDisplayed()
    }

    @Test
    fun anAccountSheetOpenedFromTheDrawerKeepsBackAfterTheWindowWidensAndNarrowsAgain() {
        var widthDp by mutableStateOf(700)
        val density = compose.density.density
        val window = object : WindowInfo {
            override val isWindowFocused = true
            override val containerSize: IntSize get() = IntSize((widthDp * density).toInt(), (900 * density).toInt())
        }
        val sheets = HomeSheets()
        seed(Screen.Inbox)
        sidebar.toggle(WindowClass.Medium)
        compose.setContent {
            CompositionLocalProvider(LocalWindowInfo provides window) {
                FactoryTheme {
                    Nav(
                        null,
                        { FakeHome() },
                        { Sheets(sheets, listOf(MACHINE)) },
                        realSidebar = true,
                        onAccount = { sheets.show(HomeSheet.Account) },
                        overlayShown = sheets.open != null,
                    )
                }
            }
        }
        compose.onNodeWithTag(ACCOUNT_FOOTER_TAG).performClick()
        compose.onNodeWithText("COMPUTERS").assertIsDisplayed()

        widthDp = 1000
        compose.waitForIdle()
        widthDp = 700
        compose.waitForIdle()
        compose.onNodeWithText("COMPUTERS").assertIsDisplayed()

        back()
        assertEquals("Back closes the sheet over the drawer", null, sheets.open)
        assertTrue("the drawer stays open under the sheet", sidebar.drawerOpen)
        back()
        assertDrawerClosed("Back after the sheet")
    }
    @Test
    @Config(qualifiers = "w1280dp-h800dp")
    fun theSidebarMarksTheOpenSessionAsSelected() {
        seed(Screen.Session(OpenSession(MachineId("box"), "s2", "")))
        show(realSidebar = true)
        compose.onNodeWithText("Fix the login race").assert(isSelected())
        compose.onNodeWithText("Add the Changes tab").assert(!isSelected())
    }

    @Test
    @Config(qualifiers = "w1280dp-h800dp")
    fun theSidebarReachesNewSessionMissionControlInboxAllSessionsAndSettings() {
        seed(Screen.Session(OPEN))
        show(realSidebar = true)
        compose.onNodeWithText("New Session").performClick()
        compose.onNodeWithText(HOME).assertIsDisplayed()

        compose.onNodeWithText("Automations").performClick()
        compose.onNodeWithText("Automations screen").assertIsDisplayed()

        compose.onNodeWithText("Search").performClick()
        compose.onNodeWithText("All sessions screen").assertIsDisplayed()

        compose.onNodeWithText("More").performClick()
        compose.onNodeWithText("Mission Control").performClick()
        assertEquals(NavStack(listOf(Screen.Missions)), router.stack)
        compose.onNodeWithText("Inbox").performClick()
        compose.onNodeWithText("Inbox screen").assertIsDisplayed()

        compose.onNodeWithContentDescriptionInSidebar("Filter sessions").performClick()
        compose.onNodeWithText("All sessions screen").assertIsDisplayed()
        compose.onNodeWithContentDescriptionInSidebar("Settings").performClick()
        assertEquals(NavStack(listOf(Screen.Settings)), router.stack)
        back()
        compose.onNodeWithText(HOME).assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "w1280dp-h800dp")
    fun crossingTo600dpKeepsTheSessionItsDraftAndItsScroll() {
        val chat = openChat()
        seed(Screen.Session(OpenSession(MachineId("box"), SESSION, "Thread")))
        val content = show(chat = chat)
        compose.onNodeWithTag(SIDEBAR_TAG).assertIsDisplayed()
        compose.onNode(hasSetTextAction()).performTextInput("half a thought")
        compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasText("Message 0"))
        compose.onNodeWithText("Message 0").assertIsDisplayed()

        cross("w600dp-h900dp", content)

        assertTrue("the drawer starts closed at 600dp", compose.onAllNodesWithTag(SIDEBAR_TAG).fetchSemanticsNodes().isEmpty())
        compose.onNodeWithText("half a thought").assertIsDisplayed()
        compose.onNodeWithText("Message 0").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "w600dp-h900dp")
    fun crossingTo1280dpKeepsTheSessionItsTabAndItsDraft() {
        val chat = openChat()
        seed(Screen.Session(OpenSession(MachineId("box"), SESSION, "Thread")))
        val content = show(chat = chat)
        compose.onNode(hasSetTextAction()).performTextInput("half a thought")
        compose.showPanel("Changes")
        compose.waitUntil(5_000) { compose.onAllNodesWithText("Branch", substring = true).fetchSemanticsNodes().isNotEmpty() }

        cross("w1280dp-h800dp", content)

        compose.onNodeWithTag(SIDEBAR_TAG).assertIsDisplayed()
        compose.waitUntil(5_000) { compose.onAllNodesWithText("Branch", substring = true).fetchSemanticsNodes().isNotEmpty() }
        compose.closePanel()
        compose.onNodeWithText("half a thought").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "w600dp-h900dp")
    fun aStackKeptInRememberSaveableComesBackAfterCrossingTo1280dp() {
        val content: @Composable () -> Unit = {
            FactoryTheme {
                val saved = rememberSaveable(saver = NavRouter.Saver) { NavRouter(NavStack(listOf(Screen.Inbox, Screen.Session(OPEN)))) }
                val state = rememberSaveable(saver = SidebarState.Saver) { SidebarState() }
                AdaptiveNav(
                    router = saved,
                    sidebarState = state,
                    sidebar = { BasicText("Sidebar list") },
                    home = { BasicText(HOME) },
                    screen = { screen -> BasicText(if (screen is Screen.Session) "Session ${screen.open.sessionId}" else "Inbox screen") },
                )
            }
        }
        compose.setContent(content)
        compose.waitForIdle()
        back()
        compose.onNodeWithText("Inbox screen").assertIsDisplayed()

        cross("w1280dp-h800dp", content)

        compose.onNodeWithTag(SIDEBAR_TAG).assertIsDisplayed()
        compose.onNodeWithText("Inbox screen").assertIsDisplayed()
        compose.onNodeWithText("Session s1").assertDoesNotExist()
        back()
        compose.onNodeWithText(HOME).assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "w1280dp-h800dp")
    fun aResizeAcross840dpWithoutRecreationKeepsTheSessionAndItsDraft() {
        val chat = openChat()
        seed(Screen.Session(OpenSession(MachineId("box"), SESSION, "Thread")))
        var width by mutableStateOf(1280)
        compose.setContent {
            val density = LocalDensity.current
            val window = object : WindowInfo {
                override val isWindowFocused = true
                override val containerSize get() = with(density) { IntSize(width.dp.roundToPx(), 800.dp.roundToPx()) }
            }
            CompositionLocalProvider(LocalWindowInfo provides window) {
                FactoryTheme { Nav(chat, { FakeHome() }, {}, realSidebar = false) }
            }
        }
        compose.waitForIdle()
        compose.onNodeWithTag(SIDEBAR_TAG).assertIsDisplayed()
        compose.onNode(hasSetTextAction()).performTextInput("half a thought")

        width = 600
        compose.waitForIdle()
        assertTrue("no docked sidebar at 600dp", compose.onAllNodesWithTag(SIDEBAR_TAG).fetchSemanticsNodes().isEmpty())
        compose.onNodeWithText("half a thought").assertIsDisplayed()

        width = 1280
        compose.waitForIdle()
        compose.onNodeWithTag(SIDEBAR_TAG).assertIsDisplayed()
        compose.onNodeWithText("half a thought").assertIsDisplayed()
        compose.onNodeWithText("Sidebar list").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "w1280dp-h800dp")
    fun backClosesTheSessionsChatAndASidebarTapClearsTheSearchItReplaced() {
        seed(Screen.AllSessions, Screen.Session(OPEN))
        show()
        val chat = chats.open("box", "s1")
        compose.runOnUiThread { search.search("login") }

        back()
        compose.onNodeWithText("All sessions screen").assertIsDisplayed()
        assertNotSame("Back must close the chat it left", chat, chats.open("box", "s1"))
        assertTrue(search.state.value is SearchState.Results)

        compose.onNodeWithText("Open s2").performClick()
        compose.onNodeWithText("Session s2").assertIsDisplayed()
        assertEquals(SearchState.Idle, search.state.value)
    }

    @Test
    @Config(qualifiers = "w411dp-h900dp")
    fun anUnloadedMachineSheetDoesNotBlockBackOnDrawerOrScreen() {
        val sheets = HomeSheets(HomeSheet.Machine(MachineId("box")))
        val machines = emptyList<MachineUi>()
        seed(Screen.Inbox)
        sidebar.toggle(WindowClass.Compact)
        compose.setContent {
            FactoryTheme {
                Nav(
                    chat = null,
                    home = { FakeHome() },
                    overlay = { Sheets(sheets, machines) },
                    realSidebar = true,
                    overlayShown = sheets.isShown { id -> machines.any { it.machine.id == id } },
                )
            }
        }
        compose.waitForIdle()
        compose.onNodeWithTag(SIDEBAR_TAG).assertIsDisplayed()

        back()
        assertDrawerClosed("Back with an unloaded machine sheet")
        compose.onNodeWithText("Inbox screen").assertIsDisplayed()

        back()
        compose.onNodeWithText(HOME).assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "w411dp-h900dp")
    fun anUnloadedMachineSheetDoesNotReappearAfterBackLeavesItsScreen() {
        val sheets = HomeSheets(HomeSheet.Machine(MachineId("box")))
        var machines by mutableStateOf(emptyList<MachineUi>())
        seed(Screen.Inbox)
        compose.setContent {
            SideEffect {
                router.bind(onNavigate = { sheets.clearUnloaded { id -> machines.any { it.machine.id == id } } })
            }
            FactoryTheme {
                Nav(
                    chat = null,
                    home = { FakeHome() },
                    overlay = { Sheets(sheets, machines) },
                    realSidebar = true,
                    overlayShown = sheets.isShown { id -> machines.any { it.machine.id == id } },
                )
            }
        }
        compose.waitForIdle()
        compose.onNodeWithText("Inbox screen").assertIsDisplayed()

        back()
        compose.onNodeWithText(HOME).assertIsDisplayed()

        machines = listOf(MACHINE)
        compose.waitForIdle()
        compose.onNodeWithText("CONNECTION").assertDoesNotExist()
        assertEquals(null, sheets.open)
    }

    @Test
    @Config(qualifiers = "w1280dp-h800dp")
    fun aMachineTapInTheAccountSheetShowsOnlyTheMachineSheet() {
        val sheets = HomeSheets()
        show(realSidebar = true, onAccount = { sheets.show(HomeSheet.Account) }, overlay = { Sheets(sheets, listOf(MACHINE)) })
        compose.onNodeWithTag(ACCOUNT_FOOTER_TAG).performClick()
        compose.onNodeWithText("COMPUTERS").assertIsDisplayed()

        compose.onNodeWithText("Workstation").performClick()

        compose.onNodeWithText("CONNECTION").assertIsDisplayed()
        compose.onNodeWithText("COMPUTERS").assertDoesNotExist()
        back()
        compose.onNodeWithText("CONNECTION").assertDoesNotExist()
        assertFalse("Back with no sheet and nothing open must leave the app", backIsHandled())
    }

    @Test
    @Config(qualifiers = "w1280dp-h800dp")
    fun aMachineOpenedAfterAnotherMachinesSheetSavesItsOwnAddress() {
        val sheets = HomeSheets()
        val machines = listOf(MACHINE, LAPTOP)
        val prefs = mapOf("box" to MachinePrefs(ConnectionMode.DIRECT, "ws://10.0.0.1:47125"), "lap" to MachinePrefs(ConnectionMode.DIRECT, "ws://10.0.0.2:47125"))
        val saved = mutableListOf<Pair<String, MachinePrefs>>()
        show(realSidebar = true, onAccount = { sheets.show(HomeSheet.Account) }, overlay = { Sheets(sheets, machines, prefs, onSave = { id, next -> saved += id to next }) })
        compose.onNodeWithTag(ACCOUNT_FOOTER_TAG).performClick()
        compose.onNodeWithText("Workstation").performClick()
        compose.onNodeWithText("ws://10.0.0.1:47125").assertIsDisplayed()

        // The docked footer stays tappable under the machine sheet, and the account sheet replaces it.
        compose.onNodeWithTag(ACCOUNT_FOOTER_TAG).performClick()
        compose.onNodeWithText("Laptop").performClick()
        compose.waitForIdle()
        val shownOwnAddress = compose.onAllNodesWithText("ws://10.0.0.2:47125").fetchSemanticsNodes().size
        compose.onNodeWithText("Auto").performClick()
        compose.onNodeWithText("Save").performClick()

        assertEquals(listOf("lap" to MachinePrefs(ConnectionMode.AUTO, "ws://10.0.0.2:47125")), saved)
        assertEquals(1, shownOwnAddress)
    }

    /** The account and machine sheets, as MainActivity draws them. */
    @Composable
    private fun Sheets(
        sheets: HomeSheets,
        machines: List<MachineUi>,
        prefs: Map<String, MachinePrefs> = emptyMap(),
        onSave: (String, MachinePrefs) -> Unit = { _, _ -> },
    ) {
        AccountSheet(
            visible = sheets.open == HomeSheet.Account,
            onDismiss = { sheets.close(HomeSheet.Account) },
            account = Account("parth@example.com"),
            connection = Connection.One("Workstation"),
            machines = machines,
            loaded = true,
            notice = null,
            onMachine = { sheets.show(HomeSheet.Machine(it)) },
            onWake = {},
            onRetry = {},
            exportState = ExportState.Idle,
            exportOpenUnhandled = false,
            onExport = {},
            onShareExport = {},
            onOpenExport = {},
            onDismissExport = {},
            onShareDiagnostics = {},
            onSettings = {},
            onLogOut = {},
        )
        val id = sheets.machineId
        MachineSheet(
            machine = machines.firstOrNull { it.machine.id == id },
            prefs = id?.let { prefs[it.value] } ?: MachinePrefs(),
            endpoint = null,
            onSave = { next -> id?.let { onSave(it.value, next) } },
            onDismiss = { id?.let { sheets.close(HomeSheet.Machine(it)) } },
        )
    }

    private fun assertDocked(width: Int, sidebarWidth: Int) {
        seed(Screen.Inbox)
        show()
        compose.onNodeWithTag(SIDEBAR_TAG).assertIsDisplayed().assertLeftPositionInRootIsEqualTo(0.dp).assertWidthIsEqualTo(sidebarWidth.dp)
        compose.onNodeWithText("Sidebar list").assertIsDisplayed()
        compose.onNodeWithTag(CONTENT_TAG).assertIsDisplayed()
            .assertLeftPositionInRootIsEqualTo((sidebarWidth + 1).dp)
            .assertWidthIsEqualTo((width - sidebarWidth - 1).dp)
        compose.onNodeWithText("Inbox screen").assertIsDisplayed()
    }

    private fun assertDrawer(width: Int, drawerWidth: Int) {
        seed(Screen.Inbox)
        show()
        assertTrue("the sidebar must not dock beside a screen", compose.onAllNodesWithTag(SIDEBAR_TAG).fetchSemanticsNodes().isEmpty())
        compose.onNodeWithTag(CONTENT_TAG).assertLeftPositionInRootIsEqualTo(0.dp).assertWidthIsEqualTo(width.dp)
        compose.onNodeWithText("Inbox screen").assertIsDisplayed()

        openDrawer()
        compose.onNodeWithTag(SIDEBAR_TAG).assertLeftPositionInRootIsEqualTo(0.dp).assertWidthIsEqualTo(drawerWidth.dp)
        compose.onNodeWithTag(CONTENT_TAG).assertLeftPositionInRootIsEqualTo(0.dp).assertWidthIsEqualTo(width.dp)
    }

    private fun openDrawer() {
        compose.onNodeWithTag(CONTENT_TOGGLE).performClick()
        compose.waitForIdle()
        compose.onNodeWithTag(SIDEBAR_TAG).assertIsDisplayed()
    }

    private fun assertDrawerClosed(by: String) {
        assertTrue("$by must close the drawer", compose.onAllNodesWithTag(SIDEBAR_TAG).fetchSemanticsNodes().isEmpty())
        assertFalse(sidebar.drawerOpen)
    }

    private fun androidx.compose.ui.test.junit4.ComposeTestRule.onNodeWithContentDescriptionInSidebar(label: String) =
        onNode(hasContentDescription(label) and hasAnyAncestor(hasTestTag(SIDEBAR_TAG)))

    private fun show(
        chat: ChatController? = null,
        home: @Composable () -> Unit = { FakeHome() },
        overlay: @Composable () -> Unit = {},
        realSidebar: Boolean = false,
        onAccount: () -> Unit = {},
        overlayShown: Boolean = false,
    ): @Composable () -> Unit {
        val content: @Composable () -> Unit = {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, fontScale)) {
                FactoryTheme { Nav(chat, home, overlay, realSidebar, onAccount, overlayShown) }
            }
        }
        compose.setContent(content)
        compose.waitForIdle()
        return content
    }

    /** MainActivity's wiring in small, with a session keyed on its id. */
    @Composable
    private fun Nav(
        chat: ChatController?,
        home: @Composable () -> Unit,
        overlay: @Composable () -> Unit,
        realSidebar: Boolean,
        onAccount: () -> Unit = {},
        overlayShown: Boolean = false,
    ) {
        (LocalActivity.current as? ComponentActivity)?.let { BindSessionDrafts(drafts, it.savedStateRegistry) }
        CompositionLocalProvider(LocalSessionDraftStore provides drafts) {
            AdaptiveNav(
                router = router,
                sidebarState = sidebar,
                sidebar = { toggle -> if (realSidebar) RealSidebar(toggle, onAccount) else FakeSidebar(toggle) },
                home = home,
                screen = { screen ->
                    when (screen) {
                        is Screen.Session -> key(screen.open.machineId, screen.open.sessionId) {
                            if (chat != null) {
                                ChatScreen(chat, screen.open.title, onBack = { router.requestBack() })
                            } else {
                                chats.open(screen.open.machineId.value, screen.open.sessionId)
                                Column {
                                    ContentToggle()
                                    BasicText("Session ${screen.open.sessionId}")
                                }
                            }
                        }
                        Screen.Inbox -> Column {
                            ContentToggle()
                            BasicText("Inbox screen")
                        }
                        Screen.Automations -> BasicText("Automations screen")
                        Screen.AllSessions -> BasicText("All sessions screen")
                        else -> BasicText("Other screen")
                    }
                },
                overlay = overlay,
                overlayShown = overlayShown,
            )
        }
    }

    @Composable
    private fun ContentToggle() {
        LocalSidebarToggle.current?.let { SidebarToggle(it, Modifier.testTag(CONTENT_TOGGLE)) }
    }

    @Composable
    private fun FakeHome() {
        Column {
            ContentToggle()
            BasicText(HOME)
        }
    }

    @Composable
    private fun FakeSidebar(toggle: () -> Unit) {
        Column {
            SidebarToggle(toggle)
            BasicText("Sidebar list")
            BasicText("Open s2", Modifier.clickable { tap(Screen.Session(OpenSession(MachineId("box"), "s2", ""))) })
        }
    }

    @Composable
    private fun RealSidebar(toggle: () -> Unit, onAccount: () -> Unit) {
        val now = System.currentTimeMillis() / 1000
        val sessions = listOf(
            SessionSummary("s2", MachineId("box"), "Fix the login race", SessionStatus.Working, "/work/app", now - 30),
            SessionSummary("s1", MachineId("box"), "Add the Changes tab", SessionStatus.Idle, "/work/app", now - 3_600),
        )
        Sidebar(
            sessions = SessionsState.Loaded(listOf(ProjectGroup(MachineId("box"), null, "/work/app", "app", sessions))),
            account = Account("parth@example.com"),
            connection = Connection.One("Workstation"),
            inboxCount = 0,
            onToggle = toggle,
            onNewSession = { tap(null) },
            onAutomations = { tap(Screen.Automations) },
            selectedAutomations = router.top == Screen.Automations,
            onSearch = { tap(Screen.AllSessions) },
            onMissions = { tap(Screen.Missions) },
            onInbox = { tap(Screen.Inbox) },
            onSession = { tap(Screen.Session(OpenSession(it.machineId, it.id, it.title))) },
            onAccount = onAccount,
            onSettings = { tap(Screen.Settings) },
            selected = { row -> router.session?.let { it.machineId == row.machineId && it.sessionId == row.id } == true },
        )
    }

    private fun openChat(): ChatController {
        val messages = (0 until 40).joinToString(",", "[", "]") { """{"id":"m$it","role":"user","content":[{"type":"text","text":"Message $it"}]}""" }
        val daemon = ScriptedDaemon(messages, gitDiff = """{"success":true,"data":{"diff":"","branch":"feature","baseBranch":"main"}}""")
        val connection = runBlocking { daemons.connect(daemon) }
        val chat = ChatController("box", SESSION, MutableStateFlow(mapOf(MachineId("box") to connection)), syntheticCredentials, broker, scope)
        cleanups += { chat.close() }
        runBlocking { chat.status.await { it == ChatStatus.Ready } }
        return chat
    }

    /** Resizes the window past 840dp the way Android does: a configuration change that recreates the activity. */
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

    private fun backIsHandled(): Boolean {
        var handled = false
        compose.runOnUiThread { handled = compose.activity.onBackPressedDispatcher.hasEnabledCallbacks() }
        return handled
    }

    private companion object {
        val OPEN = OpenSession(MachineId("box"), "s1", "")
        val MACHINE = MachineUi(Machine(MachineId("box"), "Workstation", Kind.BYOM, "", "", listOf("/work/app"), null, ConnectionMode.RELAY), MachineStatus.Online)
        val LAPTOP = MachineUi(Machine(MachineId("lap"), "Laptop", Kind.BYOM, "", "", emptyList(), null, ConnectionMode.DIRECT), MachineStatus.Online)
        const val HOME = "New session screen"
        const val CONTENT_TOGGLE = "content toggle"
    }
}
