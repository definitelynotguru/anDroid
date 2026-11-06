package dev.parthd.android.screens

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.width
import dev.parthd.android.AdaptiveNav
import dev.parthd.android.DETAIL_PANE_TAG
import dev.parthd.android.EmptyPane
import dev.parthd.android.NavStack
import dev.parthd.android.OpenSession
import dev.parthd.android.Screen
import dev.parthd.android.chat.ApprovalsBroker
import dev.parthd.android.chat.ChatController
import dev.parthd.android.chat.ChatScreen
import dev.parthd.android.chat.ChatStatus
import dev.parthd.android.chat.DaemonHarness
import dev.parthd.android.chat.MODE_NORMAL
import dev.parthd.android.chat.NewSessionSheet
import dev.parthd.android.chat.NewSessionState
import dev.parthd.android.chat.SESSION
import dev.parthd.android.chat.TRANSCRIPT_TAG
import dev.parthd.android.chat.ScriptedDaemon
import dev.parthd.android.chat.SessionDefaults
import dev.parthd.android.chat.await
import dev.parthd.android.chat.syntheticCredentials
import dev.parthd.android.debug.export.ExportState
import dev.parthd.android.home.AllSessionsScreen
import dev.parthd.android.home.HomeScreen
import dev.parthd.android.inbox.InboxScreen
import dev.parthd.android.machines.ConnectionMode
import dev.parthd.android.machines.Kind
import dev.parthd.android.machines.Machine
import dev.parthd.android.machines.MachineStatus
import dev.parthd.android.machines.MachineUi
import dev.parthd.android.missions.MissionContent
import dev.parthd.android.missions.MissionRow
import dev.parthd.android.missions.MissionTab
import dev.parthd.android.missions.MissionsScreen
import dev.parthd.android.missions.MissionsState
import dev.parthd.android.sessions.ProjectGroup
import dev.parthd.android.sessions.SearchState
import dev.parthd.android.sessions.SessionStatus
import dev.parthd.android.sessions.SessionSummary
import dev.parthd.android.sessions.SessionsState
import dev.parthd.android.settings.AppSettings
import dev.parthd.android.settings.SettingsScreen
import dev.parthd.android.ui.theme.Appearance
import dev.parthd.protocol.MissionFeature
import dev.parthd.protocol.MissionSnapshot
import dev.parthd.protocol.MissionState
import dev.parthd.protocol.ModelInfo
import dev.parthd.protocol.SessionSettings
import java.io.File
import kotlin.math.abs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Each screen the right pane shows, beside Home at 1280dp, in light and dark, written to build/screenshots/two-pane. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w1280dp-h800dp")
class TwoPaneScreenshotTest {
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

    private val now = System.currentTimeMillis() / 1000
    private val rows = listOf(
        SessionSummary("s2", "box", "Fix the login race", SessionStatus.Working, "/work/app", now - 30),
        SessionSummary(SESSION, "box", "Add the Changes tab", SessionStatus.Idle, "/work/app", now - 3_600),
        SessionSummary("s3", "box", "Tidy the settings store", SessionStatus.Idle, "/work/app", now - 86_400),
    )
    private val sessions = SessionsState.Loaded(listOf(ProjectGroup("box", "Workstation", "/work/app", "app", rows)))
    private val machine = MachineUi(Machine("box", "Workstation", Kind.BYOM, "", "", listOf("/work/app"), null, ConnectionMode.RELAY), MachineStatus.Online)

    private fun shot(name: String, dark: Boolean, top: Screen?, overlay: @Composable () -> Unit = {}, screen: @Composable () -> Unit = {}) =
        compose.screenshot("$name-${if (dark) "dark" else "light"}", dark = dark, appearance = Appearance(), dir = File("build/screenshots/two-pane"), width = 1280.dp) {
            Box(Modifier.size(1280.dp, 800.dp)) {
                AdaptiveNav(
                    stack = NavStack(listOfNotNull(top)),
                    onBack = {},
                    home = { Home(selected = (top as? Screen.Session)?.open?.sessionId) },
                    screen = { screen() },
                    empty = { EmptyPane(onNewSession = {}, canStart = true) },
                    overlay = overlay,
                )
            }
        }

    @Composable
    private fun Home(selected: String?) = HomeScreen(
        machines = listOf(machine),
        loaded = true,
        notice = null,
        onMachine = {},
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
        sessions = sessions,
        onSession = {},
        onNewSession = {},
        selected = { it.id == selected },
    )

    private fun chat(): ChatController {
        val messages = """[
            {"id":"m1","role":"user","content":[{"type":"text","text":"Add a Changes tab that lists the files this session touched."}]},
            {"id":"m2","role":"assistant","content":[{"type":"text","text":"Done. The tab lists each changed file with its added and removed lines, and a tap opens the diff."}]}
        ]"""
        val connection = runBlocking { daemons.connect(ScriptedDaemon(messages)) }
        val chat = ChatController("box", SESSION, MutableStateFlow(mapOf("box" to connection)), syntheticCredentials, ApprovalsBroker(), scope)
        cleanups += { chat.close() }
        runBlocking { chat.status.await { it == ChatStatus.Ready } }
        return chat
    }

    private fun session(dark: Boolean) {
        val chat = chat()
        shot("session", dark, Screen.Session(OpenSession("box", SESSION, "Add the Changes tab"))) { ChatScreen(chat, "Add the Changes tab", onBack = {}) }
    }

    private fun empty(dark: Boolean) = shot("empty", dark, null)

    private fun inbox(dark: Boolean) = shot("inbox", dark, Screen.Inbox) {
        InboxScreen(emptyList(), { null }, { null }, { true }, onBack = {}, onOpen = {}, onAnswerPermission = { _, _ -> }, onAnswerQuestion = { _, _ -> })
    }

    private fun allSessions(dark: Boolean) = shot("all-sessions", dark, Screen.AllSessions) {
        AllSessionsScreen(sessions, listOf(machine), SearchState.Idle, onSearch = { _, _ -> }, onRetry = {}, onBack = {}, onOpen = { _, _, _ -> })
    }

    private val missionRows = listOf(
        MissionRow("o1", "box", "Workstation", "Checkout redesign", MissionState.Running, "shop", 3, 7, now - 5_400, now - 60, null),
        MissionRow("o2", "box", "Workstation", "Search relevance", MissionState.Paused, "search", 2, 5, now - 86_400, now - 7_200, null),
    )

    private fun missions(dark: Boolean) = shot("missions", dark, Screen.Missions) {
        MissionsScreen(MissionsState.Loaded(missionRows), onBack = {}, onMission = {}, onNewMission = {}, canStart = true)
    }

    private fun mission(dark: Boolean) = shot("mission", dark, Screen.Mission(OpenSession("box", "o1", "Checkout redesign"))) {
        val snapshot = MissionSnapshot(
            state = MissionState.Running,
            title = "Checkout redesign",
            workingDirectory = "/work/shop",
            features = listOf(
                MissionFeature("cart-api", status = "completed", milestone = "core-api"),
                MissionFeature("checkout-form", status = "in_progress", milestone = "checkout-ui"),
                MissionFeature("payment-retry", status = "pending", milestone = "payments"),
            ),
        )
        MissionContent(
            orchestratorId = "o1",
            title = "Checkout redesign",
            mission = snapshot,
            listed = missionRows[0],
            status = ChatStatus.Ready,
            nowMs = System.currentTimeMillis(),
            tab = MissionTab.Features,
            onTab = {},
            waitOf = { null },
            onBack = {},
            onRetry = {},
            onPause = {},
            onResume = { true },
            onOpenWorker = {},
            chat = {},
        )
    }

    private fun settings(dark: Boolean) = shot("settings", dark, Screen.Settings) {
        SettingsScreen(AppSettings(Appearance()), dark = dark, onPickPreset = {}, onDisableDynamicLoadingStatuses = {}, onBack = {})
    }

    private fun newSession(dark: Boolean) = shot("new-session", dark, null, overlay = {
        val defaults = SessionDefaults(SessionSettings("m1", "high", interactionMode = MODE_NORMAL, autonomyLevel = "low"), listOf(ModelInfo("m1", "Model One")))
        NewSessionSheet(true, listOf(machine), { it.machine.repoDirs }, { defaults }, {}, NewSessionState.Idle, { _, _, _ -> }, {})
    })

    @Test
    fun inTwoPanesTheChatAndComposerKeepTheirReadingWidth() {
        session(dark = true)
        val pane = compose.onNodeWithTag(DETAIL_PANE_TAG).getBoundsInRoot()
        val transcript = compose.onNodeWithTag(TRANSCRIPT_TAG).getBoundsInRoot()
        val composer = compose.onNode(hasSetTextAction()).getBoundsInRoot()
        assertTrue("the transcript is ${transcript.width} wide", transcript.width <= 768.dp)
        assertTrue("the composer is ${composer.width} wide", composer.width <= 768.dp)
        val offCentre = (transcript.left + transcript.right) - (pane.left + pane.right)
        assertTrue("the transcript sits ${offCentre / 2} off the pane's centre", abs(offCentre.value) <= 2f)
    }

    @Test
    fun theEmptyPaneLeavesNewSessionToHome() {
        empty(dark = true)
        compose.onAllNodesWithText("New session").assertCountEquals(1)
    }

    @Test fun sessionDark() = session(dark = true)
    @Test fun sessionLight() = session(dark = false)
    @Test fun emptyDark() = empty(dark = true)
    @Test fun emptyLight() = empty(dark = false)
    @Test fun inboxDark() = inbox(dark = true)
    @Test fun inboxLight() = inbox(dark = false)
    @Test fun allSessionsDark() = allSessions(dark = true)
    @Test fun allSessionsLight() = allSessions(dark = false)
    @Test fun missionsDark() = missions(dark = true)
    @Test fun missionsLight() = missions(dark = false)
    @Test fun missionDark() = mission(dark = true)
    @Test fun missionLight() = mission(dark = false)
    @Test fun settingsDark() = settings(dark = true)
    @Test fun settingsLight() = settings(dark = false)
    @Test fun newSessionDark() = newSession(dark = true)
    @Test fun newSessionLight() = newSession(dark = false)
}
