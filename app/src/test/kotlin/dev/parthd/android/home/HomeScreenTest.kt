package dev.parthd.android.home

import dev.parthd.android.MachineId

import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import dev.parthd.android.OpenSession
import dev.parthd.android.SessionKey
import dev.parthd.android.chat.ApprovalsBroker
import dev.parthd.android.chat.ChatScreen
import dev.parthd.android.chat.ChatSessions
import dev.parthd.android.chat.ChatStatus
import dev.parthd.android.chat.DaemonHarness
import dev.parthd.android.chat.PendingRequest
import dev.parthd.android.chat.ScriptedDaemon
import dev.parthd.android.chat.SessionActionError
import dev.parthd.android.chat.syntheticCredentials
import dev.parthd.android.debug.export.ExportState
import dev.parthd.android.machines.ConnectionMode
import dev.parthd.android.machines.Kind
import dev.parthd.android.machines.Machine
import dev.parthd.android.machines.MachineStatus
import dev.parthd.android.machines.MachineUi
import dev.parthd.android.sessions.ProjectGroup
import dev.parthd.android.sessions.SessionStatus
import dev.parthd.android.sessions.SessionSummary
import dev.parthd.android.sessions.SessionsRepository
import dev.parthd.android.sessions.SessionsState
import dev.parthd.android.ui.components.PULL_INDICATOR_TAG
import dev.parthd.android.ui.components.PullToRefresh
import dev.parthd.android.ui.theme.FactoryTheme
import dev.parthd.protocol.PermissionOption
import dev.parthd.protocol.PermissionRequest
import dev.parthd.protocol.NonBlankString
import dev.parthd.protocol.ReadyStretch
import dev.parthd.protocol.SessionEvent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import kotlin.time.Duration.Companion.seconds
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** What Home held, now in the sidebar (sessions, Inbox) and the account sheet (machines, export, Log out). */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w412dp-h915dp")
class HomeScreenTest {
    @get:Rule val compose = createComposeRule()

    private var exportState by mutableStateOf<ExportState>(ExportState.Idle)
    private var accountShown by mutableStateOf(true)
    private var logOuts = 0
    private var refreshes = 0
    private val opened = mutableListOf<String>()
    private var inboxOpens = 0
    private var accountOpens = 0
    private var settingsOpens = 0

    private fun session(id: String, title: String, updatedAt: Long, cwd: String = "/work/app") =
        SessionSummary(id, MachineId("box"), title, SessionStatus.Idle, cwd, updatedAt)

    private fun showSidebar(
        sessions: SessionsState = SessionsState.Loading,
        inboxCount: Int = 0,
        inbox: StateFlow<List<PendingRequest>>? = null,
        connection: Connection = Connection.One("desktop daemon"),
    ) = compose.setContent {
        FactoryTheme {
            Box(Modifier.size(332.dp, 800.dp)) {
                Sidebar(
                    sessions = sessions,
                    account = Account("Parth"),
                    connection = connection,
                    inboxCount = inbox?.collectAsState()?.value?.size ?: inboxCount,
                    onToggle = {},
                    onNewSession = {},
                    onSearch = {},
                    onMissions = {},
                    onInbox = { inboxOpens++ },
                    onSession = { opened += it.id },
                    onAccount = { accountOpens++ },
                    onSettings = { settingsOpens++ },
                    onRefresh = { refreshes++ },
                )
            }
        }
    }

    private fun showAccount(updatedAt: Long? = null, machines: List<MachineUi> = emptyList(), onMachine: (MachineId) -> Unit = {}) = compose.setContent {
        FactoryTheme {
            Box(Modifier.size(412.dp, 900.dp)) {
                AccountSheet(
                    visible = accountShown,
                    onDismiss = {},
                    account = Account("Parth"),
                    connection = Connection.Many(2),
                    machines = machines,
                    loaded = true,
                    notice = null,
                    onMachine = onMachine,
                    onWake = {},
                    onRetry = {},
                    exportState = exportState,
                    exportOpenUnhandled = false,
                    onExport = {},
                    onShareExport = {},
                    onOpenExport = {},
                    onDismissExport = { exportState = ExportState.Idle },
                    onShareDiagnostics = {},
                    onSettings = { settingsOpens++ },
                    onLogOut = { logOuts++ },
                    updatedAt = updatedAt,
                )
            }
        }
    }

    @Test
    fun theInboxRowUnderMoreCountsWaitingRequestsAndOpensTheInbox() {
        showSidebar(inboxCount = 2)
        compose.onNodeWithText("2 waiting").assertDoesNotExist()
        compose.onNodeWithText("More").performClick()
        compose.onNodeWithText("2 waiting").assertIsDisplayed()
        compose.onNodeWithText("Inbox").performClick()
        assertEquals(1, inboxOpens)
    }

    @Test
    fun theInboxCountFollowsWhatTheBrokerHolds() {
        val broker = ApprovalsBroker()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val request = PermissionRequest("s1", "r1", options = listOf(PermissionOption(NonBlankString("Yes, allow"), NonBlankString("proceed_once"))))
            val firstMachine = MachineId("machine-1")
            val secondMachine = MachineId("machine-2")
            scope.async { broker.handlersFor(firstMachine).onPermission(request) }
            val onSecond = scope.async { broker.handlersFor(secondMachine).onPermission(request) }
            showSidebar(inbox = broker.pending)
            compose.onNodeWithText("More").performClick()
            compose.waitUntil(5_000) { compose.onAllNodesWithText("2 waiting").fetchSemanticsNodes().isNotEmpty() }

            broker.withdrawResolved(firstMachine, SessionEvent.PermissionResolved("s1", "r1", selectedOption = "cancel"))
            compose.waitUntil(5_000) { compose.onAllNodesWithText("1 waiting").fetchSemanticsNodes().isNotEmpty() }

            onSecond.cancel()
            compose.waitUntil(5_000) { compose.onAllNodesWithText("waiting", substring = true).fetchSemanticsNodes().isEmpty() }
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun anEmptyInboxShowsNoCount() {
        showSidebar()
        compose.onNodeWithText("More").performClick()
        compose.onNodeWithText("Inbox").assertIsDisplayed()
        assertEquals(0, compose.onAllNodesWithText("waiting", substring = true).fetchSemanticsNodes().size)
    }

    @Test
    fun theFooterShowsTheAccountAndItsConnectionAndOpensTheSheetOrSettings() {
        showSidebar()
        compose.onNodeWithText("P").assertIsDisplayed()
        compose.onNodeWithText("Parth").assertIsDisplayed()
        compose.onNodeWithText("Connected · desktop daemon").assertIsDisplayed()
        compose.onNodeWithTag(ACCOUNT_FOOTER_TAG).performClick()
        assertEquals(1, accountOpens)
        compose.onNode(hasContentDescription("Settings")).performClick()
        assertEquals(1, settingsOpens)
    }

    @Test
    fun theConnectionLineNamesOneMachineCountsSeveralAndElseSaysHowFarAnyGot() {
        fun ui(id: String, status: MachineStatus, waking: Boolean = false) =
            MachineUi(Machine(MachineId(id), "machine $id", Kind.BYOM, "", "", emptyList(), null, ConnectionMode.RELAY), status, waking)
        assertEquals(Connection.One("machine a"), connectionOf(listOf(ui("a", MachineStatus.Online), ui("b", MachineStatus.Offline)), loaded = true))
        assertEquals(Connection.Many(2), connectionOf(listOf(ui("a", MachineStatus.Online), ui("b", MachineStatus.Online)), loaded = true))
        assertEquals(Connection.Connecting, connectionOf(listOf(ui("a", MachineStatus.Connecting), ui("b", MachineStatus.Offline)), loaded = true))
        assertEquals(Connection.Connecting, connectionOf(listOf(ui("a", MachineStatus.Paused, waking = true)), loaded = true))
        assertEquals(Connection.Offline, connectionOf(listOf(ui("a", MachineStatus.Paused), ui("b", MachineStatus.AuthRejected)), loaded = true))
        assertEquals(Connection.Connecting, connectionOf(emptyList(), loaded = false))
        assertEquals(Connection.NoComputers, connectionOf(emptyList(), loaded = true))
        assertEquals("?", Account("").initial)
        assertEquals("P", Account("parth@example.com").initial)
    }

    @Test
    fun logOutAsksInTheAccountSheetBeforeSigningOut() {
        showAccount()
        compose.onNodeWithText("Log out").performClick()
        assertEquals(0, logOuts)
        compose.onNodeWithText("Log out?").assertIsDisplayed()
        compose.onNodeWithText("Settings").assertDoesNotExist()

        compose.onNodeWithText("Cancel").performClick()
        compose.waitForIdle()
        assertEquals(0, logOuts)
        compose.onNodeWithText("Settings").assertIsDisplayed()

        compose.onNodeWithText("Log out").performClick()
        compose.onNodeWithText("Log out").performClick()
        assertEquals(1, logOuts)
    }

    @Test
    fun theAccountSheetOpensSettingsAndEachMachinesSheet() {
        val tapped = mutableListOf<MachineId>()
        val machine = MachineUi(Machine(MachineId("box"), "Workstation", Kind.BYOM, "", "", emptyList(), null, ConnectionMode.RELAY), MachineStatus.Online)
        showAccount(machines = listOf(machine), onMachine = { tapped += it })
        compose.onNodeWithText("Connected · 2 computers").assertIsDisplayed()
        compose.onNodeWithText("Workstation").performClick()
        assertEquals(listOf(MachineId("box")), tapped)
        compose.onNodeWithText("Settings").performClick()
        assertEquals(1, settingsOpens)
    }

    @Test
    fun theExportBannerDismissesItselfAfterFiveSeconds() {
        exportState = ExportState.Done("anDroid-logs.zip", Uri.parse("content://downloads/1"))
        compose.mainClock.autoAdvance = false
        showAccount()
        // Past the sheet's slide in, so the banner is on screen.
        compose.mainClock.advanceTimeBy(500)
        compose.onNodeWithText("Saved to Download/anDroid/anDroid-logs.zip").assertIsDisplayed()
        compose.mainClock.advanceTimeBy(4_000)
        compose.onNodeWithText("Saved to Download/anDroid/anDroid-logs.zip").assertIsDisplayed()
        compose.mainClock.advanceTimeBy(1_000)
        compose.onNodeWithText("Saved to Download/anDroid/anDroid-logs.zip").assertDoesNotExist()
    }

    @Test
    fun anExportThatEndsWhileTheSheetIsClosedShowsItsBannerOnceTheSheetOpens() {
        accountShown = false
        compose.mainClock.autoAdvance = false
        showAccount()
        exportState = ExportState.Done("anDroid-logs.zip", Uri.parse("content://downloads/1"))
        compose.waitForIdle()
        compose.mainClock.advanceTimeBy(10_000)
        accountShown = true
        compose.waitForIdle()
        compose.mainClock.advanceTimeBy(500)
        compose.onNodeWithText("Saved to Download/anDroid/anDroid-logs.zip").assertIsDisplayed()
        compose.mainClock.advanceTimeBy(5_000)
        compose.onNodeWithText("Saved to Download/anDroid/anDroid-logs.zip").assertDoesNotExist()
    }

    @Test
    fun anOfflineRowInTheSidebarReadsOfflineAndStillOpensItsSession() {
        val kept = session("s3", "Kept work", System.currentTimeMillis() / 1000).copy(status = SessionStatus.Offline)
        showSidebar(SessionsState.Loaded(listOf(ProjectGroup(MachineId("box"), null, "/work/app", "app", listOf(kept)))))
        compose.onAllNodesWithText("Offline")[0].assertIsDisplayed()
        compose.onNodeWithText("Kept work").performClick()
        assertEquals(listOf("s3"), opened)
    }

    @Test
    fun eachProjectCollapsesToItsCountAndOpensAgain() {
        val now = System.currentTimeMillis() / 1000
        val app = ProjectGroup(MachineId("box"), null, "/work/app", "app", listOf(session("s2", "Newest work", now), session("s1", "Older work", now - 600)))
        val ref = ProjectGroup(MachineId("box"), null, "/work/ref", "ref", listOf(session("s3", "Reference work", now - 900, "/work/ref")))
        showSidebar(SessionsState.Loaded(listOf(app, ref)))
        compose.onNodeWithText("Newest work").assertIsDisplayed()
        compose.onNodeWithText("now").assertIsDisplayed()
        compose.onNodeWithText("10m").assertIsDisplayed()

        compose.onNodeWithTag(projectTag(app)).performClick()
        compose.onNodeWithText("Newest work").assertDoesNotExist()
        compose.onNodeWithText("2").assertIsDisplayed()
        compose.onNodeWithText("Reference work").assertIsDisplayed()

        compose.onNodeWithTag(projectTag(app)).performClick()
        compose.onNodeWithText("Older work").performClick()
        assertEquals(listOf("s1"), opened)
    }

    @Test
    fun aProjectShowsFiveRowsBeforeShowMore() {
        val now = System.currentTimeMillis() / 1000
        val rows = (1..7).map { session("s$it", "Task $it", now - it * 60) }
        showSidebar(SessionsState.Loaded(listOf(ProjectGroup(MachineId("box"), null, "/work/app", "app", rows))))
        compose.onNodeWithText("Task 5").assertIsDisplayed()
        compose.onNodeWithText("Task 6").assertDoesNotExist()
        compose.onNodeWithText("Show more").performClick()
        compose.onNodeWithText("Task 7").assertIsDisplayed()
    }

    @Test
    fun pullingTheListDownRefreshes() {
        val now = System.currentTimeMillis() / 1000
        val app = ProjectGroup(MachineId("box"), null, "/work/app", "app", listOf(session("s1", "Work", now)))
        showSidebar(SessionsState.Loaded(listOf(app)))
        compose.onNodeWithTag(projectTag(app)).performTouchInput { swipeDown(startY = top, endY = top + 400f) }
        compose.waitForIdle()
        assertEquals(1, refreshes)
    }

    @Test
    fun anEmptyListSaysWhereSessionsWillShow() {
        showSidebar(SessionsState.Loaded(emptyList()))
        compose.onNodeWithText("Start a session and it will show up here.").assertIsDisplayed()
    }

    @Test
    fun theUpdatedHintWaitsForAFirstAnswer() {
        var updatedAt by mutableStateOf<Long?>(null)
        val now = System.currentTimeMillis()
        compose.setContent {
            FactoryTheme {
                Box(Modifier.size(412.dp, 900.dp)) {
                    AccountSheet(
                        visible = true, onDismiss = {}, account = Account("Parth"), connection = Connection.NoComputers,
                        machines = emptyList(), loaded = true, notice = null, onMachine = {}, onWake = {}, onRetry = {},
                        exportState = ExportState.Idle, exportOpenUnhandled = false, onExport = {}, onShareExport = {},
                        onOpenExport = {}, onDismissExport = {}, onShareDiagnostics = {}, onSettings = {}, onLogOut = {},
                        updatedAt = updatedAt,
                    )
                }
            }
        }
        compose.onNodeWithText("Updated", substring = true).assertDoesNotExist()
        updatedAt = now - 120_000
        compose.onNodeWithText("Updated 2m ago").assertIsDisplayed()
        updatedAt = now
        compose.onNodeWithText("Updated just now").assertIsDisplayed()
    }

    @Test
    fun aShortPullDoesNotRefreshAndTheIndicatorCollapses() {
        compose.setContent {
            FactoryTheme {
                Box(Modifier.size(400.dp, 800.dp)) {
                    PullToRefresh(refreshing = false, onRefresh = { refreshes++ }, Modifier.testTag("pull")) {
                        LazyColumn(Modifier.weight(1f).fillMaxWidth()) { items(3) { BasicText("Row $it", Modifier.height(48.dp)) } }
                    }
                }
            }
        }
        compose.onNodeWithTag("pull").performTouchInput {
            down(Offset(centerX, 100f))
            moveBy(Offset(0f, 40f))
            moveBy(Offset(0f, 40f))
        }
        compose.onNodeWithTag(PULL_INDICATOR_TAG).assertExists()
        compose.onNodeWithTag("pull").performTouchInput { up() }
        compose.waitForIdle()
        compose.onNodeWithTag(PULL_INDICATOR_TAG).assertDoesNotExist()
        assertEquals(0, refreshes)
    }

    @Test
    @Config(qualifiers = "w360dp-h800dp-xxhdpi")
    fun accountSheetMachineRowKeepsNameReadableAndWakeTappableAtTwiceTheText() {
        val woken = mutableListOf<MachineId>()
        val tapped = mutableListOf<MachineId>()
        val machine = MachineUi(
            Machine(MachineId("m1"), "factory-aevum", Kind.MANAGED, "", "", emptyList(), null, ConnectionMode.RELAY),
            MachineStatus.Paused,
        )
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, 2f)) {
                FactoryTheme {
                    Box(Modifier.size(360.dp, 800.dp)) {
                        AccountSheet(
                            visible = true,
                            onDismiss = {},
                            account = Account("Parth"),
                            connection = Connection.Offline,
                            machines = listOf(machine),
                            loaded = true,
                            notice = null,
                            onMachine = { tapped += it },
                            onWake = { woken += it },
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
                            updatedAt = null,
                        )
                    }
                }
            }
        }
        val width = compose.onRoot().getUnclippedBoundsInRoot().right
        val nameText = compose.onNodeWithText("factory-aevum", useUnmergedTree = true).assertIsDisplayed()
        val nameLayouts = mutableListOf<TextLayoutResult>()
        nameText.fetchSemanticsNode().config[SemanticsActions.GetTextLayoutResult].action?.invoke(nameLayouts)
        val nameLayout = nameLayouts.single()
        assertEquals("Machine name must stay on one line", 1, nameLayout.lineCount)
        assertTrue("Machine name must not truncate to ellipsis at 2.0x", !nameLayout.isLineEllipsized(0))
        val nameBounds = nameText.getUnclippedBoundsInRoot()
        assertTrue("Machine name clipped past root width", nameBounds.right <= width)

        val badgeText = compose.onNodeWithText("Droid Computer", useUnmergedTree = true).assertIsDisplayed()
        val badgeLayouts = mutableListOf<TextLayoutResult>()
        badgeText.fetchSemanticsNode().config[SemanticsActions.GetTextLayoutResult].action?.invoke(badgeLayouts)
        assertEquals("Kind badge must stay on one line", 1, badgeLayouts.single().lineCount)
        assertTrue("Kind badge clipped past root width", badgeText.getUnclippedBoundsInRoot().right <= width)

        val wake = compose.onNodeWithText("Wake").assertIsDisplayed()
        val wakeBounds = wake.getUnclippedBoundsInRoot()
        assertTrue("Wake button clipped past root width", wakeBounds.right <= width)
        assertTrue("Wake touch target shorter than 48dp: ${wakeBounds.bottom - wakeBounds.top}", (wakeBounds.bottom - wakeBounds.top).value >= 48f)

        wake.performClick()
        assertEquals(listOf(MachineId("m1")), woken)
        compose.onNodeWithText("factory-aevum").performClick()
        assertEquals(listOf(MachineId("m1")), tapped)
    }

    @Test
    fun longPressingASidebarSessionOpensActionsWhileSingleTapStillOpensIt() {
        val now = System.currentTimeMillis() / 1000
        val row = session("s1", "Tidy old logs", now - 300)
        val group = ProjectGroup(MachineId("box"), null, "/work/app", "app", listOf(row))
        val opened = mutableListOf<String>()
        var target by mutableStateOf<OpenSession?>(null)
        val renamed = mutableListOf<Triple<MachineId, String, String>>()
        val archived = mutableListOf<Pair<MachineId, String>>()
        compose.setContent {
            FactoryTheme {
                Box(Modifier.size(360.dp, 800.dp)) {
                    Sidebar(
                        sessions = SessionsState.Loaded(listOf(group)),
                        account = Account("Parth"),
                        connection = Connection.One("desktop daemon"),
                        inboxCount = 0,
                        onToggle = {},
                        onNewSession = {},
                        onSearch = {},
                        onMissions = {},
                        onInbox = {},
                        onSession = { opened += it.id },
                        onAccount = {},
                        onSettings = {},
                        onSessionLongPress = { target = OpenSession(it.machineId, it.id, it.title) },
                    )
                    SessionRowActionSheet(
                        session = target,
                        online = true,
                        onRename = { m, s, title -> renamed += Triple(m, s, title) },
                        onArchive = { m, s -> archived += m to s },
                        onDismiss = { target = null },
                    )
                }
            }
        }

        compose.onNodeWithText("Tidy old logs").performClick()
        assertEquals(listOf("s1"), opened)
        assertNull(target)

        compose.onNodeWithText("Tidy old logs").performTouchInput { longClick() }
        compose.onNodeWithText("Rename").assertIsDisplayed().assertIsEnabled()
        compose.onNodeWithText("Archive").assertIsDisplayed().assertIsEnabled()
        compose.onNodeWithText("Copy Session ID").assertIsDisplayed().assertIsEnabled()

        compose.onNodeWithText("Rename").performClick()
        compose.onNode(hasSetTextAction() and hasText("Tidy old logs")).performTextReplacement("Cleaned logs")
        compose.onNodeWithText("Save").performClick()
        assertEquals(listOf(Triple(MachineId("box"), "s1", "Cleaned logs")), renamed)
        assertNull(target)

        compose.onNodeWithText("Tidy old logs").performTouchInput { longClick() }
        compose.onNodeWithText("Archive").performClick()
        compose.onNodeWithText("Archive this session?").assertIsDisplayed()
        compose.onNodeWithText("It leaves the sidebar and Search. Only desktop can unarchive it.").assertIsDisplayed()
        assertEquals(0, compose.onAllNodesWithText("Home", substring = true).fetchSemanticsNodes().size)
        compose.onNodeWithText("Cancel").performClick()
        assertTrue(archived.isEmpty())

        compose.onNodeWithText("Tidy old logs").performTouchInput { longClick() }
        compose.onNodeWithText("Archive").performClick()
        compose.onNodeWithText("Archive").performClick()
        assertEquals(listOf(MachineId("box") to "s1"), archived)
    }

    @Test
    fun offlineSessionRowActionsDisableRenameAndArchiveWhileCopySessionIdStillCopies() {
        var target by mutableStateOf<OpenSession?>(OpenSession(MachineId("box"), "session-abc-123", "Offline work"))
        compose.setContent {
            FactoryTheme {
                Box(Modifier.size(360.dp, 800.dp)) {
                    SessionRowActionSheet(
                        session = target,
                        online = false,
                        onRename = { _, _, _ -> },
                        onArchive = { _, _ -> },
                        onDismiss = { target = null },
                    )
                }
            }
        }
        compose.onNodeWithText("Rename").assertIsNotEnabled()
        compose.onNodeWithText("Archive").assertIsNotEnabled()
        assertEquals(2, compose.onAllNodesWithText("Available when the computer is online").fetchSemanticsNodes().size)
        compose.onNodeWithText("Copy Session ID").assertIsEnabled().performClick()

        val clipboard = ApplicationProvider.getApplicationContext<Context>().getSystemService(ClipboardManager::class.java)
        compose.waitUntil(5_000) { clipboard.primaryClip?.getItemAt(0)?.text?.toString() == "session-abc-123" }
        assertNull(target)
    }

    @Test
    fun rowRenameAndArchiveCallDaemonWithoutLoadingSessionAndPatchRepository() = runBlocking {
        val repoScope = CoroutineScope(SupervisorJob() + Dispatchers.Default.limitedParallelism(1))
        val chatScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val broker = ApprovalsBroker()
        val daemons = DaemonHarness(broker)
        try {
            val daemon = ScriptedDaemon(
                "[]",
                answers = mapOf(
                    "daemon.list_opened_sessions" to """{"sessions":[]}""",
                    "daemon.list_available_sessions" to """{"sessions":[{"sessionId":"s-1","updatedAt":1700000100,"title":"Old title","cwd":"/repo"}],"hasMore":false}""",
                    "daemon.rename_session" to """{"success":true}""",
                    "daemon.archive_session" to """{"success":true,"archivedAt":"2026-10-21T06:00:00Z"}""",
                ),
            )
            val machineId = MachineId("box")
            val connections = MutableStateFlow<Map<MachineId, ReadyStretch>>(mapOf(machineId to daemons.connect(daemon)))
            val repo = SessionsRepository(repoScope, connections, MutableStateFlow(emptyMap()), openedInterval = 1_000.seconds, availableInterval = 1_000.seconds)
            val chats = ChatSessions(
                scope = chatScope,
                connections = connections,
                credentials = syntheticCredentials,
                broker = broker,
                onRenamed = repo::markRenamed,
                onArchived = repo::markArchived,
            )
            val key = SessionKey(machineId, "s-1")
            withTimeout(5_000) {
                repo.state.first { (it as? SessionsState.Loaded)?.groups?.flatMap { g -> g.sessions }?.map { s -> s.title } == listOf("Old title") }
            }

            chats.renameSession(key, "New title")
            withTimeout(5_000) {
                repo.state.first { (it as? SessionsState.Loaded)?.groups?.flatMap { g -> g.sessions }?.map { s -> s.title } == listOf("New title") }
            }
            assertEquals("New title", daemon.calls.single { it.first == "daemon.rename_session" }.second.getValue("title").jsonPrimitive.content)

            chats.archiveSession(key)
            withTimeout(5_000) { chats.archiveEvents.first { events -> events.any { it.key == key } } }
            withTimeout(5_000) {
                repo.state.first { (it as? SessionsState.Loaded)?.groups?.isEmpty() == true }
            }
            val archiveParams = daemon.calls.single { it.first == "daemon.archive_session" }.second
            assertEquals("s-1", archiveParams.getValue("sessionId").jsonPrimitive.content)
            assertNull(archiveParams["force"])
            assertTrue("row actions must not load the session", daemon.calls.none { it.first == "daemon.load_session" })

            connections.value = emptyMap()
            chats.renameSession(key, "Nope")
            val renameErr = withTimeout(5_000) { chats.actionErrors.first { it.isNotEmpty() }.first() }
            assertTrue(renameErr is SessionActionError.Offline)
            assertTrue(chats.acknowledgeActionError(renameErr.id))

            chats.archiveSession(key)
            val archiveErr = withTimeout(5_000) { chats.actionErrors.first { it.isNotEmpty() }.first() }
            assertTrue(archiveErr is SessionActionError.Offline)
            assertTrue(archiveErr.id > renameErr.id)
            assertTrue(chats.acknowledgeActionError(archiveErr.id))
        } finally {
            chatScope.cancel()
            repoScope.cancel()
            daemons.close()
        }
    }

    @Test
    fun renamingAnOpenSessionFromSidebarUpdatesChatHeaderAndRenameDialog(): Unit = runBlocking {
        val chatScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val broker = ApprovalsBroker()
        val daemons = DaemonHarness(broker)
        try {
            val daemon = ScriptedDaemon(
                "[]",
                answers = mapOf(
                    "daemon.rename_session" to """{"success":true}""",
                ),
            )
            val machineId = MachineId("box")
            val connections = MutableStateFlow<Map<MachineId, ReadyStretch>>(mapOf(machineId to daemons.connect(daemon)))
            val chats = ChatSessions(chatScope, connections, syntheticCredentials, broker)
            val chat = chats.open("box", "s-1")
            withTimeout(5_000) { chat.status.first { it == ChatStatus.Ready } }
            val key = SessionKey(machineId, "s-1")

            compose.setContent {
                FactoryTheme {
                    ChatScreen(controller = chat, fallbackTitle = "Original title", onBack = {})
                }
            }
            compose.waitForIdle()
            chats.renameSession(key, "Renamed from sidebar")
            compose.waitUntil(5_000) {
                chat.state.value.title == "Renamed from sidebar" &&
                    compose.onAllNodesWithText("Renamed from sidebar").fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithText("Renamed from sidebar").assertIsDisplayed()

            compose.onNode(hasContentDescription("Session menu")).performClick()
            compose.onNodeWithText("Rename").performClick()
            compose.onNode(hasSetTextAction() and hasText("Renamed from sidebar")).assertIsDisplayed()
        } finally {
            chatScope.cancel()
            daemons.close()
        }
    }

    @Test
    fun switchingSessionRowActionSheetTargetFromArchiveConfirmResetsToMenuStep() {
        var target by mutableStateOf<OpenSession?>(OpenSession(MachineId("box"), "s-a", "Session A"))
        compose.setContent {
            FactoryTheme {
                Box(Modifier.size(360.dp, 800.dp)) {
                    SessionRowActionSheet(
                        session = target,
                        online = true,
                        onRename = { _, _, _ -> },
                        onArchive = { _, _ -> },
                        onDismiss = { target = null },
                    )
                }
            }
        }

        compose.onNodeWithText("Archive").performClick()
        compose.onNodeWithText("Archive this session?").assertIsDisplayed()

        target = OpenSession(MachineId("box"), "s-b", "Session B")
        compose.waitForIdle()

        compose.onNodeWithText("Archive this session?").assertDoesNotExist()
        compose.onNodeWithText("Session B").assertIsDisplayed()
        compose.onNodeWithText("Rename").assertIsDisplayed()
        compose.onNodeWithText("Archive").assertIsDisplayed()
    }
}
