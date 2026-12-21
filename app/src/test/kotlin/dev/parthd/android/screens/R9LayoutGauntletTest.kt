package dev.parthd.android.screens

import dev.parthd.android.MachineId

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isSelectable
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.dp
import dev.parthd.android.chat.ChatStatus
import dev.parthd.android.chat.Composer
import dev.parthd.android.chat.ComposerPrompt
import dev.parthd.android.chat.QueuedMessage
import dev.parthd.android.chat.QueuedStrip
import dev.parthd.android.chat.SendBlock
import dev.parthd.android.chat.StatusBanner
import dev.parthd.android.chat.StatusMode
import dev.parthd.android.chat.Transcript
import dev.parthd.android.chat.TranscriptItem
import dev.parthd.android.chat.UnreachableComputerCard
import dev.parthd.android.home.AllSessionsScreen
import dev.parthd.android.home.LookBackWindow
import dev.parthd.android.home.SEARCH_FILTERS_BUTTON_TAG
import dev.parthd.android.home.SessionFiltersSheet
import dev.parthd.android.home.SessionGroupBy
import dev.parthd.android.home.SessionSortBy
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
import dev.parthd.android.sessions.SearchMatch
import dev.parthd.android.sessions.SearchState
import dev.parthd.android.sessions.SessionStatus
import dev.parthd.android.sessions.SessionSummary
import dev.parthd.android.sessions.SessionsState
import dev.parthd.android.sessions.groupProjects
import dev.parthd.android.sessions.snippetOf
import dev.parthd.protocol.MissionFeature
import dev.parthd.protocol.MissionProgressEntry
import dev.parthd.protocol.MissionSettings
import dev.parthd.protocol.MissionSnapshot
import dev.parthd.protocol.MissionState
import dev.parthd.protocol.ModelInfo
import dev.parthd.protocol.NonBlankString
import dev.parthd.protocol.SessionSettings
import dev.parthd.android.ui.theme.FactoryTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * S12 LayoutGauntlet coverage for R9 screens and sheets (J, O, L, M, Y, Z) across every
 * [LayoutProfile.Standard] window profile (narrow, 2x large font, short landscape, RTL).
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w412dp-h915dp-xxhdpi")
class R9LayoutGauntletTest {
    @get:Rule val compose = createComposeRule()

    private val machines = listOf(
        MachineUi(Machine(MachineId("workstation"), "workstation", Kind.BYOM, "", "", emptyList(), null, ConnectionMode.RELAY), MachineStatus.Online),
        MachineUi(Machine(MachineId("macbook"), "macbook", Kind.BYOM, "", "", emptyList(), null, ConnectionMode.RELAY), MachineStatus.Online),
    )

    private val models = listOf(
        ModelInfo("opus-5-5", NonBlankString("Opus 5.5"), NonBlankString("Opus 5.5"), "anthropic", supportedReasoningEfforts = listOf("low", "medium", "high"), defaultReasoningEffort = "high"),
        ModelInfo("sonnet-5-5", NonBlankString("Sonnet 5.5"), NonBlankString("Sonnet 5.5"), "anthropic", supportedReasoningEfforts = listOf("low", "medium", "high"), defaultReasoningEffort = "medium"),
        ModelInfo("glm-5-3-flash", NonBlankString("GLM-5.3-Flash"), NonBlankString("GLM-5.3-Flash"), "factory", supportedReasoningEfforts = listOf("low", "medium", "high"), defaultReasoningEffort = "high"),
    )

    @Test
    fun searchScreenJPassesGauntlet() {
        val now = 1_760_980_000L
        val sessions = listOf(
            SessionSummary("s1", MachineId("workstation"), "Fix OAuth token refresh on Android", SessionStatus.Working, "/home/dev/Projects/demo/pocket-ledger", now - 240),
            SessionSummary("s2", MachineId("macbook"), "Token budget compaction in chat", SessionStatus.Idle, "/home/dev/Projects/anDroid", now - 7_200),
        )
        val matches = listOf(
            SearchMatch(MachineId("workstation"), "s1", "Fix OAuth token refresh on Android", (now - 240) * 1000, snippetOf("The <mark>token</mark> refresh race occurs after wake"), matchCount = 3),
            SearchMatch(MachineId("macbook"), "s2", "Token budget compaction in chat", (now - 7_200) * 1000, snippetOf("Compact when <mark>token</mark> usage crosses 85%"), matchCount = 2),
        )
        compose.runLayoutGauntlet(content = {
            AllSessionsScreen(
                sessions = SessionsState.Loaded(groupProjects(sessions, emptyMap())),
                machines = machines,
                search = SearchState.Results("token", matches, asked = setOf(MachineId("workstation"), MachineId("macbook"))),
                onSearch = { _, _ -> },
                onRetry = {},
                onBack = {},
                onOpen = { _, _, _ -> },
                clock = { now * 1000 },
                onNavigateTarget = {},
            )
        }) {
            val topBar = listOf(
                control("Search field", compose.onNode(hasSetTextAction()), minWidth = 100.dp, minHeight = 36.dp),
                control("Cancel", compose.onNodeWithText("Cancel"), minWidth = 36.dp, minHeight = 36.dp),
            )
            assertNoRowOverlap(topBar)
            control("Filters button", compose.onNodeWithTag(SEARCH_FILTERS_BUTTON_TAG), minWidth = 32.dp, minHeight = 32.dp)
            val lookBack = listOf(
                control("Look back 7d", compose.onNodeWithText("7d"), minWidth = 24.dp, minHeight = 28.dp),
                control("Look back 30d", compose.onNodeWithText("30d"), minWidth = 24.dp, minHeight = 28.dp),
                control("Look back 90d", compose.onNodeWithText("90d"), minWidth = 24.dp, minHeight = 28.dp),
                control("Look back All", compose.onAllNodesWithText("All").onLast(), minWidth = 24.dp, minHeight = 28.dp),
            )
            assertNoRowOverlap(lookBack)
        }
    }

    @Test
    fun sessionFiltersSheetOPassesGauntlet() {
        compose.runLayoutGauntlet(content = {
            Box(Modifier.fillMaxSize()) {
                SessionFiltersSheet(
                    visible = true,
                    machines = machines,
                    projects = listOf("anDroid", "pocket-ledger"),
                    machineFilter = MachineId("workstation"),
                    projectFilter = null,
                    statusFilter = null,
                    activityFilter = emptySet(),
                    lookBack = LookBackWindow.ThirtyDays,
                    groupBy = SessionGroupBy.None,
                    sortBy = SessionSortBy.Recent,
                    onMachine = {},
                    onProject = {},
                    onStatus = {},
                    onActivity = {},
                    onLookBack = {},
                    onGroupBy = {},
                    onSortBy = {},
                    onClearAll = {},
                    onDismiss = {},
                )
            }
        }) {
            control("Filters heading", compose.onNodeWithText("FILTERS"), minWidth = 36.dp, minHeight = 14.dp, scrollTo = true)
            control("Last activity", compose.onNodeWithText("Last activity"), minWidth = 40.dp, minHeight = 16.dp, scrollTo = true)
            control("Computer", compose.onNodeWithText("Computer"), minWidth = 40.dp, minHeight = 16.dp, scrollTo = true)
            control("Status", compose.onNodeWithText("Status"), minWidth = 30.dp, minHeight = 16.dp, scrollTo = true)
            control("Group by", compose.onNodeWithText("Group by"), minWidth = 40.dp, minHeight = 16.dp, scrollTo = true)
            control("Sort by", compose.onNodeWithText("Sort by"), minWidth = 36.dp, minHeight = 16.dp, scrollTo = true)
        }
    }

    @Test
    fun missionControlScreenLPassesGauntlet() {
        val now = 1_760_980_000L
        val rows = listOf(
            MissionRow("m1", MachineId("workstation"), "workstation", "Pocket Ledger Demo Build", MissionState.AwaitingInput, "pocket-ledger", 2, 5, now - 7_200, now - 300, 1_140_000L, workingDirectory = "/home/dev/Projects/demo/pocket-ledger"),
            MissionRow("m2", MachineId("workstation"), "workstation", "Auth Token Migration", MissionState.Running, "anDroid", 4, 6, now - 40_000, now - 1_200, 3_600_000L, workingDirectory = "/home/dev/Projects/anDroid"),
            MissionRow("m3", MachineId("macbook"), "macbook", "Billing Export Pipeline", MissionState.Completed, "billing", 6, 6, now - 120_000, now - 86_400, 4_200_000L, workingDirectory = "/Users/dev/work/billing"),
        )
        compose.runLayoutGauntlet(content = {
            MissionsScreen(
                state = MissionsState.Loaded(rows),
                onBack = {},
                onMission = {},
                onNewMission = {},
                canStart = true,
            )
        }) {
            val headerRow = listOf(
                control("Mission Control title", compose.onNodeWithText("Mission Control"), minWidth = 60.dp, minHeight = 20.dp),
                control("New Mission CTA", compose.onNodeWithText("New Mission"), minWidth = 60.dp, minHeight = 36.dp),
            )
            assertNoRowOverlap(headerRow)
            val pills = listOf(
                control("All pill", compose.onNode(isSelectable() and hasText("All")), minWidth = 28.dp, minHeight = 32.dp),
                control("Running pill", compose.onNode(isSelectable() and hasText("Running")), minWidth = 40.dp, minHeight = 32.dp),
                control("Paused pill", compose.onNode(isSelectable() and hasText("Paused")), minWidth = 36.dp, minHeight = 32.dp),
            )
            assertNoRowOverlap(pills)
            control("First mission row", compose.onNodeWithText("Pocket Ledger Demo Build"), minWidth = 60.dp, minHeight = 16.dp, scrollTo = true)
        }
    }

    @Test
    fun missionDetailScreenMPassesGauntlet() {
        val mission = MissionSnapshot(
            state = MissionState.AwaitingInput,
            title = NonBlankString("Pocket Ledger Demo Build"),
            workingDirectory = NonBlankString("/home/dev/Projects/demo/pocket-ledger"),
            features = listOf(
                MissionFeature("setup-database-schema", "Create local SQLite ledger tables", "completed", milestone = NonBlankString("core")),
                MissionFeature("build-transaction-list", "Filterable transaction list with balances", "completed", milestone = NonBlankString("core")),
                MissionFeature("add-csv-export", "Export monthly ledger to CSV", "in_progress", milestone = NonBlankString("export")),
                MissionFeature("add-reconcile-view", "Compare imported bank statements", "pending", milestone = NonBlankString("export")),
            ),
            progressLog = listOf(
                MissionProgressEntry.MissionRunStarted("2025-10-20T17:17:00Z", NonBlankString("Started core milestone")),
                MissionProgressEntry.WorkerCompleted("2025-10-20T17:29:00Z", "w1", "setup-database-schema", successState = "success", exitCode = 0),
                MissionProgressEntry.WorkerStarted("2025-10-20T17:34:00Z", "w2", "add-csv-export"),
            ),
            workerSessionIds = listOf("w1", "w2"),
        )
        val sessionSettings = SessionSettings(
            modelId = "opus-5-5",
            reasoningEffort = "high",
            missionSettings = MissionSettings(
                workerModel = NonBlankString("sonnet-5-5"),
                workerReasoningEffort = "medium",
                validationWorkerModel = NonBlankString("glm-5-3-flash"),
                validationWorkerReasoningEffort = "high",
            ),
        )
        compose.runLayoutGauntlet(content = {
            MissionContent(
                orchestratorId = "o1",
                title = "Pocket Ledger Demo Build",
                mission = mission,
                listed = MissionRow("o1", MachineId("workstation"), "workstation", "Pocket Ledger Demo Build", MissionState.AwaitingInput, "pocket-ledger", 2, 4, 0, 0, 1_140_000L, workingDirectory = "/home/dev/Projects/demo/pocket-ledger"),
                status = ChatStatus.Ready,
                nowMs = 1_760_980_000_000L,
                tab = MissionTab.Mission,
                onTab = {},
                waitOf = { null },
                onBack = {},
                onRetry = {},
                onPause = {},
                onResume = { true },
                onOpenWorker = {},
                chat = {},
                models = models,
                sessionSettings = sessionSettings,
                usagePercent = 14,
            )
        }) {
            val metrics = listOf(
                control("TIME label", compose.onNodeWithText("TIME"), minWidth = 24.dp, minHeight = 12.dp),
                control("PROGRESS label", compose.onNodeWithText("PROGRESS"), minWidth = 36.dp, minHeight = 12.dp),
                control("USAGE label", compose.onNodeWithText("USAGE"), minWidth = 24.dp, minHeight = 12.dp),
            )
            assertNoRowOverlap(metrics)
            control("Status strip", compose.onNodeWithText("AWAITING INPUT"), minWidth = 60.dp, minHeight = 14.dp)
            val tabs = listOf(
                control("Chat tab", compose.onNodeWithText("Chat"), minWidth = 24.dp, minHeight = 32.dp),
                control("Mission tab", compose.onNodeWithText("Mission"), minWidth = 36.dp, minHeight = 32.dp),
                control("Changes tab", compose.onNodeWithText("Changes"), minWidth = 36.dp, minHeight = 32.dp),
            )
            assertNoRowOverlap(tabs)
        }
    }

    @Test
    fun offlineReconnectingYPassesGauntlet() {
        val items = listOf(
            TranscriptItem.UserMessage("u1", "Can you verify the reconnect queue drain?"),
            TranscriptItem.AssistantText("a1", "m1", "Checked `DaemonConnection.kt`: queued sends drain after `load_session` finishes.", streaming = false),
            TranscriptItem.UserMessage("u2", "Great, also add a regression test for a drop mid-turn.", pending = true),
        )
        compose.runLayoutGauntlet(content = {
            val draft = rememberTextFieldState()
            Column(Modifier.fillMaxSize()) {
                StatusBanner(ChatStatus.Connecting, onRetry = {}, onReconnect = {})
                Box(Modifier.fillMaxWidth().weight(1f)) {
                    Transcript(items, showWorking = false, workingState = "idle")
                }
                Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp)) {
                    QueuedStrip(listOf(QueuedMessage("q1", "Run the full test suite once back online.")), offline = true)
                    Composer(
                        draft = draft,
                        prompt = ComposerPrompt.WaitingForSession,
                        status = StatusMode.Idle,
                        queued = 1,
                        working = false,
                        block = SendBlock.NotReady,
                        onSend = {},
                        onStop = {},
                        ready = false,
                        controls = {},
                    )
                }
            }
        }) {
            val bannerControls = listOf(
                control("Offline text", compose.onNodeWithText("Offline. Reconnecting…"), minWidth = 60.dp, minHeight = 16.dp),
                control("Retry now", compose.onNodeWithText("Retry now"), minWidth = 44.dp, minHeight = 32.dp),
            )
            assertNoRowOverlap(bannerControls)
            control("Waiting placeholder", compose.onNodeWithText("Waiting for session…"), minWidth = 60.dp, minHeight = 16.dp)
            assertEquals(1, compose.onAllNodesWithText("Sending…").fetchSemanticsNodes().size)
            assertEquals(1, compose.onAllNodesWithText("Queued. Sends when you're back online").fetchSemanticsNodes().size)
        }
    }

    @Test
    fun onlinePendingBubbleShowsSendingAndQueuedStripUsesNeutralQueuedCaption() {
        val items = listOf(
            TranscriptItem.UserMessage("u1", "Check lint status.", pending = true),
        )
        compose.setContent {
            FactoryTheme {
                Column(Modifier.fillMaxSize()) {
                    Box(Modifier.fillMaxWidth().weight(1f)) {
                        Transcript(items, showWorking = true, workingState = "streaming")
                    }
                    QueuedStrip(listOf(QueuedMessage("q1", "Then run tests.")), offline = false)
                }
            }
        }
        assertEquals(1, compose.onAllNodesWithText("Sending…").fetchSemanticsNodes().size)
        assertEquals(1, compose.onAllNodesWithText("Queued").fetchSemanticsNodes().size)
        assertEquals(0, compose.onAllNodesWithText("Queued. Sends when you're back online").fetchSemanticsNodes().size)
    }

    @Test
    fun unreachableComputerZPassesGauntlet() {
        compose.runLayoutGauntlet(content = {
            UnreachableComputerCard(
                machineName = "workstation",
                metadata = "Could not load the session. The machine did not respond in time.",
                lastSeenAge = "4m",
                onRetry = {},
                onConnectionSettings = {},
                onBrowseOffline = {},
            )
        }) {
            control("Headline", compose.onNodeWithText("Can't reach your computer"), minWidth = 80.dp, minHeight = 20.dp, scrollTo = true)
            control("Retry CTA", compose.onNodeWithText("Retry"), minWidth = 80.dp, minHeight = 40.dp, scrollTo = true)
            control("Connection settings", compose.onNodeWithText("Connection settings"), minWidth = 80.dp, minHeight = 40.dp, scrollTo = true)
            control("Browse offline", compose.onNodeWithText("Browse sessions offline"), minWidth = 80.dp, minHeight = 36.dp, scrollTo = true)
        }
    }
}
