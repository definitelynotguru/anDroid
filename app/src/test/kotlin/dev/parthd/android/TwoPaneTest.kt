package dev.parthd.android

import android.app.Activity
import android.app.Application
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.WindowInfo
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertAll
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertLeftPositionInRootIsEqualTo
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.assertWidthIsEqualTo
import androidx.compose.ui.test.hasAnyAncestor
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
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import dev.parthd.android.chat.ApprovalsBroker
import dev.parthd.android.chat.ChatController
import dev.parthd.android.chat.ChatScreen
import dev.parthd.android.chat.ChatSessions
import dev.parthd.android.chat.NewSessionSheet
import dev.parthd.android.chat.NewSessionState
import dev.parthd.android.chat.ChatStatus
import dev.parthd.android.chat.DaemonHarness
import dev.parthd.android.chat.SESSION
import dev.parthd.android.chat.ScriptedDaemon
import dev.parthd.android.chat.await
import dev.parthd.android.chat.syntheticCredentials
import dev.parthd.android.debug.export.ExportState
import dev.parthd.android.home.HomeScreen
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
import dev.parthd.android.ui.theme.FactoryTheme
import dev.parthd.protocol.DaemonConnection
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

@RunWith(RobolectricTestRunner::class)
class TwoPaneTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val broker = ApprovalsBroker()
    private val daemons = DaemonHarness(broker)
    private val cleanups = mutableListOf<() -> Unit>()
    private var stack by mutableStateOf(NavStack())
    private var fontScale by mutableStateOf(1f)
    private val connections = MutableStateFlow<Map<String, DaemonConnection>>(emptyMap())
    private val chats = ChatSessions(scope, connections, syntheticCredentials, broker)
    private val search = SessionSearch(scope, connections)

    /** As MainActivity moves, so a screen that leaves ends its chat or search. */
    private fun move(next: NavStack) {
        stack = stack.moveTo(next, chats::close, search::clear)
    }

    @After
    fun tearDown() {
        cleanups.asReversed().forEach { it() }
        scope.cancel()
        daemons.close()
    }

    @Test
    @Config(qualifiers = "w1280dp-h800dp")
    fun at1280dpHomeIsA320dpPaneBesideTheOpenScreen() = assertTwoPanes(1280)

    @Test
    @Config(qualifiers = "w900dp-h600dp")
    fun at900dpHomeIsA320dpPaneBesideTheOpenScreen() = assertTwoPanes(900)

    @Test
    @Config(qualifiers = "w840dp-h900dp")
    fun at840dpHomeIsA320dpPaneBesideTheOpenScreen() = assertTwoPanes(840)

    @Test
    @Config(qualifiers = "w839dp-h600dp")
    fun at839dpTheOpenScreenFillsTheWindow() = assertOnePane(839)

    @Test
    @Config(qualifiers = "w411dp-h900dp")
    fun at411dpTheOpenScreenFillsTheWindow() = assertOnePane(411)

    @Test
    @Config(qualifiers = "w360dp-h740dp")
    fun at360dpTheOpenScreenFillsTheWindow() = assertOnePane(360)

    @Test
    @Config(qualifiers = "w320dp-h640dp")
    fun at320dpTheOpenScreenFillsTheWindow() = assertOnePane(320)

    @Test
    @Config(qualifiers = "w1280dp-h800dp")
    fun twoPanesWithNothingOpenShowTheEmptyPaneBesideHome() {
        show()
        compose.onNodeWithTag(HOME_PANE_TAG).assertIsDisplayed().assertWidthIsEqualTo(320.dp)
        compose.onNodeWithText(EMPTY).assertIsDisplayed()
        compose.onNodeWithText("New session").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "w839dp-h600dp")
    fun onePaneWithNothingOpenShowsHomeAlone() {
        show()
        compose.onNodeWithTag(HOME_PANE_TAG).assertWidthIsEqualTo(839.dp)
        assertTrue(compose.onAllNodesWithText(EMPTY).fetchSemanticsNodes().isEmpty())
    }

    @Test
    @Config(qualifiers = "w1280dp-h800dp")
    fun backInTwoPanesClosesTheTopScreenThenLeavesTheApp() {
        stack = NavStack(listOf(Screen.Inbox, Screen.Session(OPEN)))
        show()
        compose.onNodeWithText("Session s1").assertIsDisplayed()
        back()
        compose.onNodeWithText("Inbox screen").assertIsDisplayed()
        compose.onNodeWithTag(HOME_PANE_TAG).assertIsDisplayed()
        back()
        compose.onNodeWithText(EMPTY).assertIsDisplayed()
        assertFalse("Back with nothing open must leave the app", backIsHandled())
    }

    @Test
    @Config(qualifiers = "w411dp-h900dp")
    fun backInOnePaneClosesTheTopScreenThenLeavesTheApp() {
        stack = NavStack(listOf(Screen.Inbox, Screen.Session(OPEN)))
        show()
        compose.onNodeWithText("Session s1").assertIsDisplayed()
        back()
        compose.onNodeWithText("Inbox screen").assertIsDisplayed()
        back()
        compose.onNodeWithText("Home list").assertIsDisplayed()
        assertFalse("Back with nothing open must leave the app", backIsHandled())
    }

    @Test
    @Config(qualifiers = "w1280dp-h800dp")
    fun aHomeTapInTwoPanesReplacesTheRightPaneSoBackDoesNotReturnToIt() {
        stack = NavStack(listOf(Screen.Inbox, Screen.Session(OPEN)))
        show()
        compose.onNodeWithText("Open s2").performClick()
        compose.onNodeWithText("Session s2").assertIsDisplayed()
        back()
        compose.onNodeWithText(EMPTY).assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "w1280dp-h800dp")
    fun aSheetOverTheRightPaneKeepsItsFormWhenAHomeTapReplacesTheScreenUnderIt() {
        stack = NavStack(listOf(Screen.Missions))
        show(overlay = { BasicTextField(rememberTextFieldState(), Modifier.testTag("sheet field")) })
        compose.onNodeWithTag("sheet field").performTextInput("Checkout redesign")
        compose.onNodeWithText("Open s2").performClick()
        compose.onNodeWithText("Session s2").assertIsDisplayed()
        compose.onNodeWithTag("sheet field").assertTextEquals("Checkout redesign")
    }

    @Test
    @Config(qualifiers = "w1280dp-h800dp")
    fun inTwoPanesHomesSheetsCoverOnlyTheRightPane() {
        show(overlay = { BasicText("Sheet", Modifier.testTag("sheet")) })
        compose.onNodeWithTag("sheet").assertLeftPositionInRootIsEqualTo(321.dp)
    }

    @Test
    @Config(qualifiers = "w411dp-h900dp")
    fun inOnePaneHomesSheetsCoverTheWholeWindow() {
        stack = NavStack(listOf(Screen.Inbox))
        show(overlay = { BasicText("Sheet", Modifier.testTag("sheet")) })
        compose.onNodeWithTag("sheet").assertLeftPositionInRootIsEqualTo(0.dp)
    }

    @Test
    @Config(qualifiers = "w900dp-h600dp")
    fun largeTextStillFitsBothPanes() {
        show(home = { RealHome() })
        for (scale in listOf(1.3f, 2.0f)) {
            fontScale = scale
            compose.waitForIdle()
            compose.onNodeWithTag(HOME_PANE_TAG).assertWidthIsEqualTo(320.dp)
            compose.onAllNodesWithText("New session").assertAll(SemanticsMatcher("on screen") { it.boundsInRoot.width > 0 })
            compose.onNodeWithText(EMPTY).assertIsDisplayed()
            compose.onNodeWithText("Add the Changes tab").assertIsDisplayed()
        }
    }

    @Test
    @Config(qualifiers = "w320dp-h640dp")
    fun largeTextStillFitsOnePaneAt320dp() {
        show(home = { RealHome() })
        for (scale in listOf(1.3f, 2.0f)) {
            fontScale = scale
            compose.waitForIdle()
            compose.onNodeWithTag(HOME_PANE_TAG).assertWidthIsEqualTo(320.dp)
            compose.onNodeWithText("Add the Changes tab").assertIsDisplayed()
        }
    }

    @Test
    @Config(qualifiers = "w1280dp-h800dp")
    fun homeMarksTheSessionInTheRightPaneAsSelected() {
        show(home = { RealHome(selected = { it.id == "s2" }) })
        // s2 is the newest, so it shows under Resume and under its project.
        compose.onAllNodesWithText("Fix the login race").assertAll(isSelected())
        assertEquals(2, compose.onAllNodesWithText("Fix the login race").fetchSemanticsNodes().size)
        compose.onNodeWithText("Add the Changes tab").assert(!isSelected())
    }

    @Test
    @Config(qualifiers = "w1280dp-h800dp")
    fun crossingTo600dpKeepsTheSessionItsDraftAndItsScroll() {
        val chat = openChat()
        stack = NavStack(listOf(Screen.Session(OpenSession("box", SESSION, "Thread"))))
        val content = show(chat = chat)
        compose.onNodeWithTag(HOME_PANE_TAG).assertIsDisplayed()
        compose.onNode(hasSetTextAction()).performTextInput("half a thought")
        compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasText("Message 0"))
        compose.onNodeWithText("Message 0").assertIsDisplayed()

        cross("w600dp-h900dp", content)

        assertTrue("one pane at 600dp", compose.onAllNodesWithTag(HOME_PANE_TAG).fetchSemanticsNodes().isEmpty())
        compose.onNodeWithText("half a thought").assertIsDisplayed()
        compose.onNodeWithText("Message 0").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "w600dp-h900dp")
    fun crossingTo1280dpKeepsTheSessionItsTabAndItsDraft() {
        val chat = openChat()
        stack = NavStack(listOf(Screen.Session(OpenSession("box", SESSION, "Thread"))))
        val content = show(chat = chat)
        compose.onNode(hasSetTextAction()).performTextInput("half a thought")
        compose.onNodeWithText("Changes").performClick()
        compose.waitUntil(5_000) { compose.onAllNodesWithText("Uncommitted").fetchSemanticsNodes().isNotEmpty() }

        cross("w1280dp-h800dp", content)

        compose.onNodeWithTag(HOME_PANE_TAG).assertIsDisplayed()
        compose.waitUntil(5_000) { compose.onAllNodesWithText("Uncommitted").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Chat").performClick()
        compose.onNodeWithText("half a thought").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "w600dp-h900dp")
    fun aStackKeptInRememberSaveableComesBackAfterCrossingTo1280dp() {
        val content: @Composable () -> Unit = {
            FactoryTheme {
                var saved by rememberSaveable(stateSaver = NavStack.Saver) { mutableStateOf(NavStack(listOf(Screen.Inbox, Screen.Session(OPEN)))) }
                AdaptiveNav(
                    stack = saved,
                    onBack = { saved = saved.pop() },
                    home = { BasicText("Home list") },
                    screen = { screen -> BasicText(if (screen is Screen.Session) "Session ${screen.open.sessionId}" else "Inbox screen") },
                    empty = { EmptyPane(onNewSession = {}, canStart = true) },
                )
            }
        }
        compose.setContent(content)
        compose.waitForIdle()
        back()
        compose.onNodeWithText("Inbox screen").assertIsDisplayed()

        cross("w1280dp-h800dp", content)

        compose.onNodeWithTag(HOME_PANE_TAG).assertIsDisplayed()
        compose.onNodeWithText("Inbox screen").assertIsDisplayed()
        compose.onNodeWithText("Session s1").assertDoesNotExist()
        back()
        compose.onNodeWithText(EMPTY).assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "w1280dp-h800dp")
    fun aResizeAcross840dpWithoutRecreationKeepsTheSessionAndItsDraft() {
        val chat = openChat()
        stack = NavStack(listOf(Screen.Session(OpenSession("box", SESSION, "Thread"))))
        var width by mutableStateOf(1280)
        compose.setContent {
            val density = LocalDensity.current
            val window = object : WindowInfo {
                override val isWindowFocused = true
                override val containerSize get() = with(density) { IntSize(width.dp.roundToPx(), 800.dp.roundToPx()) }
            }
            CompositionLocalProvider(LocalWindowInfo provides window) {
                FactoryTheme { Nav(chat, { FakeHome() }, {}) }
            }
        }
        compose.waitForIdle()
        compose.onNodeWithTag(HOME_PANE_TAG).assertIsDisplayed()
        compose.onNode(hasSetTextAction()).performTextInput("half a thought")

        width = 600
        compose.waitForIdle()
        assertTrue("one pane at 600dp", compose.onAllNodesWithTag(HOME_PANE_TAG).fetchSemanticsNodes().isEmpty())
        compose.onNodeWithText("half a thought").assertIsDisplayed()

        width = 1280
        compose.waitForIdle()
        compose.onNodeWithTag(HOME_PANE_TAG).assertIsDisplayed()
        compose.onNodeWithText("half a thought").assertIsDisplayed()
        compose.onNodeWithText("Home list").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "w1280dp-h800dp")
    fun backClosesTheSessionsChatAndAHomeTapClearsTheSearchItReplaced() {
        stack = NavStack(listOf(Screen.AllSessions, Screen.Session(OPEN)))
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
    @Config(qualifiers = "w1280dp-h800dp")
    fun aMachineTapBesideAnOpenNewSessionSheetShowsOnlyTheMachineSheet() {
        val sheets = HomeSheets()
        show(
            home = { RealHome(machines = listOf(MACHINE), onMachine = { sheets.show(HomeSheet.Machine(it)) }, onNewSession = { sheets.show(HomeSheet.NewSession) }) },
            overlay = { Sheets(sheets) },
        )
        compose.onNode(hasText("New session") and hasAnyAncestor(hasTestTag(HOME_PANE_TAG))).performClick()
        compose.onNodeWithText("Start session").assertIsDisplayed()

        compose.onNode(hasText("Workstation") and hasAnyAncestor(hasTestTag(HOME_PANE_TAG))).performClick()

        compose.onNodeWithText("CONNECTION").assertIsDisplayed()
        compose.onNodeWithText("Start session").assertDoesNotExist()
        back()
        compose.onNodeWithText("CONNECTION").assertDoesNotExist()
        assertFalse("Back with no sheet and nothing open must leave the app", backIsHandled())
    }

    @Test
    @Config(qualifiers = "w1280dp-h800dp")
    fun aMachineTapBesideAnotherMachinesSheetSavesTheTappedMachinesOwnAddress() {
        val sheets = HomeSheets()
        val machines = listOf(MACHINE, LAPTOP)
        val prefs = mapOf("box" to MachinePrefs(ConnectionMode.DIRECT, "ws://10.0.0.1:47125"), "lap" to MachinePrefs(ConnectionMode.DIRECT, "ws://10.0.0.2:47125"))
        val saved = mutableListOf<Pair<String, MachinePrefs>>()
        show(
            home = { RealHome(machines = machines, onMachine = { sheets.show(HomeSheet.Machine(it)) }) },
            overlay = {
                val id = sheets.machineId
                MachineSheet(
                    machine = machines.firstOrNull { it.machine.id == id },
                    prefs = id?.let(prefs::getValue) ?: MachinePrefs(),
                    endpoint = null,
                    onSave = { next -> id?.let { saved += it to next } },
                    onDismiss = { id?.let { sheets.close(HomeSheet.Machine(it)) } },
                )
            },
        )
        compose.onNode(hasText("Workstation") and hasAnyAncestor(hasTestTag(HOME_PANE_TAG))).performClick()
        compose.onNodeWithText("ws://10.0.0.1:47125").assertIsDisplayed()

        compose.onNode(hasText("Laptop") and hasAnyAncestor(hasTestTag(HOME_PANE_TAG))).performClick()
        compose.waitForIdle()
        val shownOwnAddress = compose.onAllNodesWithText("ws://10.0.0.2:47125").fetchSemanticsNodes().size
        compose.onNodeWithText("Auto").performClick()
        compose.onNodeWithText("Save").performClick()

        assertEquals(listOf("lap" to MachinePrefs(ConnectionMode.AUTO, "ws://10.0.0.2:47125")), saved)
        assertEquals(1, shownOwnAddress)
    }

    /** Home's machine and New session sheets, as MainActivity draws them. */
    @Composable
    private fun Sheets(sheets: HomeSheets) {
        val machineId = sheets.machineId
        MachineSheet(
            machine = listOf(MACHINE).firstOrNull { it.machine.id == machineId },
            prefs = MachinePrefs(),
            endpoint = null,
            onSave = {},
            onDismiss = { machineId?.let { sheets.close(HomeSheet.Machine(it)) } },
        )
        NewSessionSheet(
            visible = sheets.open == HomeSheet.NewSession,
            machines = listOf(MACHINE),
            folders = { emptyList() },
            defaults = { null },
            onLoadDefaults = {},
            state = NewSessionState.Idle,
            onStart = { _, _, _ -> },
            onDismiss = { sheets.close(HomeSheet.NewSession) },
        )
    }

    private fun assertTwoPanes(width: Int) {
        stack = NavStack(listOf(Screen.Inbox))
        show()
        compose.onNodeWithTag(HOME_PANE_TAG).assertIsDisplayed().assertWidthIsEqualTo(320.dp)
        compose.onNodeWithText("Home list").assertIsDisplayed()
        compose.onNodeWithTag(DETAIL_PANE_TAG).assertIsDisplayed()
            .assertLeftPositionInRootIsEqualTo(321.dp)
            .assertWidthIsEqualTo((width - 321).dp)
        compose.onNodeWithText("Inbox screen").assertIsDisplayed()
    }

    private fun assertOnePane(width: Int) {
        stack = NavStack(listOf(Screen.Inbox))
        show()
        assertTrue("Home must not show beside a screen", compose.onAllNodesWithTag(HOME_PANE_TAG).fetchSemanticsNodes().isEmpty())
        compose.onNodeWithTag(DETAIL_PANE_TAG).assertLeftPositionInRootIsEqualTo(0.dp).assertWidthIsEqualTo(width.dp)
        compose.onNodeWithText("Inbox screen").assertIsDisplayed()
    }

    private fun show(
        chat: ChatController? = null,
        home: @Composable () -> Unit = { FakeHome() },
        overlay: @Composable () -> Unit = {},
    ): @Composable () -> Unit {
        val content: @Composable () -> Unit = {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, fontScale)) {
                FactoryTheme { Nav(chat, home, overlay) }
            }
        }
        compose.setContent(content)
        compose.waitForIdle()
        return content
    }

    /** MainActivity's wiring in small, with a session keyed on its id. */
    @Composable
    private fun Nav(chat: ChatController?, home: @Composable () -> Unit, overlay: @Composable () -> Unit) {
        AdaptiveNav(
            stack = stack,
            onBack = { move(stack.pop()) },
            home = home,
            screen = { screen ->
                when (screen) {
                    is Screen.Session -> key(screen.open.machineId, screen.open.sessionId) {
                        if (chat != null) {
                            ChatScreen(chat, screen.open.title, onBack = { move(stack.pop()) })
                        } else {
                            chats.open(screen.open.machineId, screen.open.sessionId)
                            BasicText("Session ${screen.open.sessionId}")
                        }
                    }
                    Screen.Inbox -> BasicText("Inbox screen")
                    Screen.AllSessions -> BasicText("All sessions screen")
                    else -> BasicText("Other screen")
                }
            },
            empty = { EmptyPane(onNewSession = {}, canStart = true) },
            overlay = overlay,
        )
    }

    @Composable
    private fun FakeHome() {
        Column {
            BasicText("Home list")
            BasicText("Open s2", Modifier.clickable { move(stack.fromHome(Screen.Session(OpenSession("box", "s2", "")))) })
        }
    }

    @Composable
    private fun RealHome(
        selected: (SessionSummary) -> Boolean = { false },
        machines: List<MachineUi> = emptyList(),
        onMachine: (String) -> Unit = {},
        onNewSession: () -> Unit = {},
    ) {
        val now = System.currentTimeMillis() / 1000
        val sessions = listOf(
            SessionSummary("s2", "box", "Fix the login race", SessionStatus.Working, "/work/app", now - 30),
            SessionSummary("s1", "box", "Add the Changes tab", SessionStatus.Idle, "/work/app", now - 3_600),
        )
        HomeScreen(
            machines = machines,
            loaded = true,
            notice = null,
            onMachine = onMachine,
            onWake = {},
            onRetry = {},
            exportState = ExportState.Idle,
            exportOpenUnhandled = false,
            onExport = {},
            onShareExport = {},
            onOpenExport = {},
            onDismissExport = {},
            onShareDiagnostics = {},
            onLogOut = {},
            sessions = SessionsState.Loaded(listOf(ProjectGroup("box", null, "/work/app", "app", sessions))),
            onSession = {},
            onNewSession = onNewSession,
            selected = selected,
        )
    }

    private fun openChat(): ChatController {
        val messages = (0 until 40).joinToString(",", "[", "]") { """{"id":"m$it","role":"user","content":[{"type":"text","text":"Message $it"}]}""" }
        val daemon = ScriptedDaemon(messages, gitDiff = """{"success":true,"data":{"diff":"","branch":"feature","baseBranch":"main"}}""")
        val connection = runBlocking { daemons.connect(daemon) }
        val chat = ChatController("box", SESSION, MutableStateFlow(mapOf("box" to connection)), syntheticCredentials, broker, scope)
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
        val OPEN = OpenSession("box", "s1", "")
        val MACHINE = MachineUi(Machine("box", "Workstation", Kind.BYOM, "", "", listOf("/work/app"), null, ConnectionMode.RELAY), MachineStatus.Online)
        val LAPTOP = MachineUi(Machine("lap", "Laptop", Kind.BYOM, "", "", emptyList(), null, ConnectionMode.DIRECT), MachineStatus.Online)
        const val EMPTY = "Open a session from the list, or start a new one."
    }
}
