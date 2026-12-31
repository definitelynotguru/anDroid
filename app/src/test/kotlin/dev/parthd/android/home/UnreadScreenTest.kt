package dev.parthd.android.home

import dev.parthd.android.SessionKey

import dev.parthd.android.MachineId

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasScrollToKeyAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.activity.OnBackPressedDispatcher
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import dev.parthd.android.ReportOnScreen
import dev.parthd.android.machines.ConnectionMode
import dev.parthd.android.machines.Kind
import dev.parthd.android.machines.Machine
import dev.parthd.android.machines.MachineStatus
import dev.parthd.android.machines.MachineUi
import dev.parthd.android.sessions.SearchState
import dev.parthd.android.sessions.SessionStatus
import dev.parthd.android.sessions.SessionSummary
import dev.parthd.android.sessions.SessionsState
import dev.parthd.android.sessions.UnreadSessions
import dev.parthd.android.sessions.groupProjects
import dev.parthd.android.sessions.key
import dev.parthd.android.sessions.summaries
import dev.parthd.android.ui.theme.FactoryTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Unread as a user meets it: a turn ends off screen, the row says so, and opening the session reads it. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w360dp-h800dp-xxhdpi")
class UnreadScreenTest {
    @get:Rule val compose = createComposeRule()

    private val thread = Dispatchers.Default.limitedParallelism(1)
    private val scope = CoroutineScope(SupervisorJob() + thread)

    @After
    fun tearDown() = scope.cancel()

    private val now = System.currentTimeMillis() / 1000

    private fun session(id: String, title: String, status: SessionStatus, updatedAt: Long = now) =
        SessionSummary(id, MachineId("box"), title, status, "/work/app", updatedAt)

    private fun loaded(vararg sessions: SessionSummary): SessionsState = SessionsState.Loaded(groupProjects(sessions.toList(), emptyMap()))

    private val fix = session("s1", "Fix the login bug", SessionStatus.Working)
    private val docs = session("s2", "Write the docs", SessionStatus.Idle, updatedAt = now - 600)
    private val question = session("s3", "Answer the question", SessionStatus.WaitingForYou, updatedAt = now - 1_200)

    /** The sidebar at its drawer width on a 320dp phone, the narrowest it gets. */
    private fun sidebar(unread: UnreadSessions, fontScale: Float = 1f) = compose.setContent {
        val sessions by unread.state.collectAsState()
        CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, fontScale)) {
            FactoryTheme {
                Box(Modifier.width(264.dp).fillMaxHeight()) {
                    Sidebar(
                        sessions = sessions, account = Account("Parth"), connection = Connection.Offline, inboxCount = 0,
                        onToggle = {}, onNewSession = {}, onSearch = {}, onMissions = {}, onInbox = {},
                        onSession = { unread.view(it.key) }, onAccount = {}, onSettings = {},
                    )
                }
            }
        }
    }

    private var back: OnBackPressedDispatcher? = null

    private fun allSessions(unread: UnreadSessions) = compose.setContent {
        val sessions by unread.state.collectAsState()
        back = LocalOnBackPressedDispatcherOwner.current?.onBackPressedDispatcher
        FactoryTheme {
            AllSessionsScreen(
                sessions = sessions,
                machines = listOf(MachineUi(Machine(MachineId("box"), "cachyos", Kind.BYOM, "", "", emptyList(), null, ConnectionMode.RELAY), MachineStatus.Online)),
                search = SearchState.Idle,
                onSearch = { _, _ -> },
                onRetry = {},
                onBack = {},
                onOpen = { machineId, sessionId, _ -> unread.view(SessionKey(machineId, sessionId)) },
            )
        }
    }

    private fun count(text: String) = compose.onAllNodes(hasText(text), useUnmergedTree = true).fetchSemanticsNodes().size

    /** Sidebar rows read aloud with [status], the orange dot's only words. */
    private fun read(status: String) = compose.onAllNodes(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, status)).fetchSemanticsNodes().size

    private fun dots(session: SessionSummary) = compose.onAllNodesWithTag(statusDotTag(session), useUnmergedTree = true).fetchSemanticsNodes().size

    /** The session [list] holds once its turn has ended, seen by the tracker as a user leaving it would. */
    private fun endTurn(unread: UnreadSessions, list: MutableStateFlow<SessionsState>, vararg rest: SessionSummary) {
        compose.waitUntil(5_000) { unread.state.value.summaries().any { it.id == fix.id && it.status == SessionStatus.Working } }
        list.value = loaded(fix.copy(status = SessionStatus.Idle), *rest)
        // All sessions always shows an "Unread" chip, so the wait is on the tracker.
        compose.waitUntil(5_000) { unread.state.value.summaries().any { it.id == fix.id && it.status == SessionStatus.Unread } }
        compose.waitUntil(5_000) { dots(fix) > 0 }
    }

    @Test
    fun aTurnThatEndsOffScreenShowsUnreadWithTheOrangeDotAndOpeningTheSessionReadsIt() {
        val list = MutableStateFlow(loaded(fix, docs))
        val unread = UnreadSessions(scope, list, MutableStateFlow(true))
        sidebar(unread)
        endTurn(unread, list, docs)

        // The sidebar has no Resume row any more, so only the project's row carries the dot, and it says "Unread" aloud.
        assertEquals(1, read("Unread"))
        assertEquals(1, dots(fix))
        assertEquals(0, dots(docs))
        val dot = compose.onAllNodesWithTag(statusDotTag(fix), useUnmergedTree = true)[0].captureToImage().asAndroidBitmap()
        assertEquals("the dot is desktop's accent orange", Color(0xFFFF5A00).toArgb(), dot.getPixel(dot.width / 2, dot.height / 2))

        compose.onNodeWithText("Fix the login bug").performClick()
        compose.waitUntil(5_000) { read("Unread") == 0 }
        assertEquals(0, dots(fix))

        unread.view(null)
        compose.waitForIdle()
        Thread.sleep(200)
        compose.waitForIdle()
        assertEquals("closing a read session leaves it read", 0, read("Unread"))
    }

    @Test
    fun aProjectThatMovesToTheTopKeepsItsUnreadRowReachable() {
        val late = session("s9", "Late project task", SessionStatus.Working, updatedAt = now - 86_400).copy(cwd = "/work/late")
        val list = MutableStateFlow(loaded(*others.toTypedArray(), late))
        val unread = UnreadSessions(scope, list, MutableStateFlow(true))
        sidebar(unread)
        compose.waitUntil(5_000) { unread.state.value.summaries().any { it.id == late.id && it.status == SessionStatus.Working } }

        list.value = loaded(*others.toTypedArray(), late.copy(status = SessionStatus.Idle, updatedAt = now, activityAt = now))
        compose.waitUntil(5_000) { unread.state.value.summaries().any { it.id == late.id && it.status == SessionStatus.Unread } }
        compose.onNode(hasScrollToKeyAction()).performScrollToKey(sessionRowKey(MachineId("box"), late.id))
        compose.onNode(hasText("Late project task") and SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Unread")).assertIsDisplayed()
    }

    @Test
    fun aProjectThatMovesToTheTopShowsFirstWhileTheSidebarSitsAtItsTop() {
        val (list, unread, late) = projectsWithALateOne()
        compose.onNodeWithText("Project 1 task").assertIsDisplayed()

        moveToTheTop(list, unread, late)
        compose.onNodeWithText("Late project task").assertIsDisplayed()
    }

    @Test
    fun aProjectThatMovesToTheTopLeavesAScrolledSidebarWhereItWas() {
        val (list, unread, late) = projectsWithALateOne()
        compose.onNode(hasScrollToKeyAction()).performScrollToKey(sessionRowKey(MachineId("box"), "p6"))
        compose.waitForIdle()
        val top = { compose.onNodeWithText("Project 6 task").fetchSemanticsNode().boundsInRoot.top }
        val before = top()

        moveToTheTop(list, unread, late)
        assertEquals("the row the user scrolled to stays put", before, top())
        compose.onNodeWithText("Late project task").assertDoesNotExist()
    }

    @Test
    fun aProjectThatMovesToTheTopLeavesTheRowsUnderADragWhereTheyAre() {
        val (list, unread, late) = projectsWithALateOne()
        val top = { compose.onNodeWithText("Project 1 task").fetchSemanticsNode().boundsInRoot.top }
        val before = top()
        val rows = compose.onNode(hasScrollToKeyAction())
        rows.performTouchInput {
            down(center)
            moveBy(Offset(0f, -120f))
        }
        // Back to the top with the finger still on the list.
        repeat(200) { if (top() < before) rows.performTouchInput { moveBy(Offset(0f, 1f)) } }
        assertEquals("the drag is back at the top", before, top())

        moveToTheTop(list, unread, late)
        assertEquals("the rows under the finger stay put", before, top())
        rows.performTouchInput { up() }
    }

    /** Twelve projects above one whose only session is a day old, too many to fit the sidebar. */
    private fun projectsWithALateOne(): Triple<MutableStateFlow<SessionsState>, UnreadSessions, SessionSummary> {
        val late = session("s9", "Late project task", SessionStatus.Idle, updatedAt = now - 86_400).copy(cwd = "/work/late")
        val list = MutableStateFlow(loaded(*others.toTypedArray(), late))
        val unread = UnreadSessions(scope, list, MutableStateFlow(true))
        sidebar(unread)
        compose.waitUntil(5_000) { unread.state.value.summaries().any { it.id == late.id } }
        compose.waitForIdle()
        return Triple(list, unread, late)
    }

    private fun moveToTheTop(list: MutableStateFlow<SessionsState>, unread: UnreadSessions, late: SessionSummary) {
        list.value = loaded(*others.toTypedArray(), late.copy(updatedAt = now, activityAt = now))
        compose.waitUntil(5_000) { unread.state.value.summaries().any { it.id == late.id && it.updatedAt == now } }
        compose.waitForIdle()
    }

    private val others = (1..12).map { session("p$it", "Project $it task", SessionStatus.Idle, updatedAt = now - it * 60L).copy(cwd = "/work/p$it") }
    @Test
    fun allSessionsOffersUnreadBetweenWaitingAndIdleAndItListsOnlyUnreadSessions() {
        val list = MutableStateFlow(loaded(fix, docs, question))
        val unread = UnreadSessions(scope, list, MutableStateFlow(true))
        allSessions(unread)
        endTurn(unread, list, docs, question)

        // Status options live in the Session Filters bottom sheet under Status.
        compose.onNodeWithTag(SEARCH_FILTERS_BUTTON_TAG).performClick()
        compose.onNodeWithText("Status").performClick()
        compose.waitForIdle()
        val statusY = listOf("Working", "Waiting for you", "Unread", "Idle").map { label ->
            compose.onAllNodesWithText(label).fetchSemanticsNodes().last().positionInRoot.y
        }
        assertEquals("status options sit in desktop's order", statusY.sorted(), statusY)

        compose.onAllNodesWithText("Unread")[compose.onAllNodesWithText("Unread").fetchSemanticsNodes().lastIndex].performClick()
        compose.runOnUiThread { back?.onBackPressed() }
        compose.waitForIdle()
        assertEquals(1, count("Fix the login bug"))
        assertEquals(0, count("Write the docs"))
        assertEquals(0, count("Answer the question"))
        assertEquals(1, count("Unread"))
        assertEquals(1, dots(fix))

        compose.onNodeWithText("Fix the login bug").performClick()
        compose.waitUntil(5_000) { count("Fix the login bug") == 0 }
        compose.onNodeWithText("No sessions match these filters.").assertIsDisplayed()

        compose.onNodeWithTag(SEARCH_FILTERS_BUTTON_TAG).performClick()
        compose.onNodeWithText("Status").performClick()
        compose.onNodeWithText("Idle").performClick()
        compose.runOnUiThread { back?.onBackPressed() }
        compose.waitForIdle()
        assertEquals(1, count("Fix the login bug"))
        assertEquals(1, count("Write the docs"))
        assertEquals(0, count("Answer the question"))
    }

    @Test
    @Config(qualifiers = "w320dp-h640dp-xxhdpi")
    fun anUnreadRowKeepsItsTitleDotAndAgeAt320dpAtFontScale13() = narrowRow(1.3f)

    @Test
    @Config(qualifiers = "w320dp-h640dp-xxhdpi")
    fun anUnreadRowKeepsItsTitleDotAndAgeAt320dpAtFontScale2() = narrowRow(2f)

    private fun narrowRow(scale: Float) {
        val list = MutableStateFlow(loaded(fix))
        val unread = UnreadSessions(scope, list, MutableStateFlow(true))
        sidebar(unread, fontScale = scale)
        endTurn(unread, list)
        val row = compose.onAllNodesWithText("Fix the login bug")[0]
        row.assertIsDisplayed()
        compose.onAllNodesWithTag(statusDotTag(fix), useUnmergedTree = true)[0].assertIsDisplayed()
        compose.onAllNodesWithText("now")[0].assertIsDisplayed()
        val title = compose.onAllNodesWithText("Fix the login bug", useUnmergedTree = true)[0].fetchSemanticsNode().boundsInRoot
        val dot = compose.onAllNodesWithTag(statusDotTag(fix), useUnmergedTree = true)[0].fetchSemanticsNode().boundsInRoot
        val age = compose.onAllNodesWithText("now", useUnmergedTree = true)[0].fetchSemanticsNode().boundsInRoot
        assertTrue("at $scale the dot overlaps the title: $title $dot", dot.left >= title.right)
        assertTrue("at $scale the age overlaps the dot: $dot $age", age.left >= dot.right)
        assertTrue("at $scale the title has no room: $title", title.width > 0f)
    }

    /** Lets the tracker's single thread drain, so a status that should not change has had its chance to. */
    private fun settle() = runBlocking { repeat(20) { withContext(thread) { yield() } } }

    @Test
    fun aScreenTornDownWithItsSessionOpenStopsReadingItWhenTheAppReturns() {
        val list = MutableStateFlow(loaded(fix))
        val foreground = MutableStateFlow(true)
        val unread = UnreadSessions(scope, list, foreground)
        var alive by mutableStateOf(true)
        var onScreen by mutableStateOf<SessionKey?>(fix.key)
        compose.setContent { if (alive) ReportOnScreen(unread, onScreen) }
        compose.waitForIdle()
        settle()

        // The task is removed with the chat open, and the foreground service keeps the process.
        alive = false
        compose.waitForIdle()
        foreground.value = false
        list.value = loaded(fix.copy(status = SessionStatus.Idle))
        compose.waitUntil(5_000) { unread.state.value.summaries().single().status == SessionStatus.Unread }

        // A fresh Activity comes to the front before the New session screen reports that no session is open.
        foreground.value = true
        settle()
        assertEquals("the app came back without opening the session", SessionStatus.Unread, unread.state.value.summaries().single().status)
        onScreen = null
        alive = true
        compose.waitForIdle()
        settle()
        assertEquals(SessionStatus.Unread, unread.state.value.summaries().single().status)
    }
}
