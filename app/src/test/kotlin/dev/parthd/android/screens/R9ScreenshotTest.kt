package dev.parthd.android.screens

import dev.parthd.android.MachineId

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performTextInput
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
import dev.parthd.android.ui.theme.FactoryTheme
import dev.parthd.protocol.MissionFeature
import dev.parthd.protocol.MissionProgressEntry
import dev.parthd.protocol.MissionSettings
import dev.parthd.protocol.MissionSnapshot
import dev.parthd.protocol.MissionState
import dev.parthd.protocol.ModelInfo
import dev.parthd.protocol.NonBlankString
import dev.parthd.protocol.SessionSettings
import java.io.File
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Captures 412x915 dark and light phone screenshots for R9 visual review (J, O, L, M, Y, Z). */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w412dp-h915dp-xxhdpi")
class R9ScreenshotTest {
    @get:Rule val compose = createComposeRule()

    private val outDir = File("build/screenshots/r9")
    private val now = 1_760_980_000L

    private val machines = listOf(
        MachineUi(Machine(MachineId("workstation"), "workstation", Kind.BYOM, "", "", emptyList(), null, ConnectionMode.RELAY), MachineStatus.Online),
        MachineUi(Machine(MachineId("macbook"), "macbook", Kind.BYOM, "", "", emptyList(), null, ConnectionMode.RELAY), MachineStatus.Online),
    )

    private val models = listOf(
        ModelInfo("opus-5-5", NonBlankString("Opus 5.5"), NonBlankString("Opus 5.5"), "anthropic", supportedReasoningEfforts = listOf("low", "medium", "high"), defaultReasoningEffort = "high"),
        ModelInfo("sonnet-5-5", NonBlankString("Sonnet 5.5"), NonBlankString("Sonnet 5.5"), "anthropic", supportedReasoningEfforts = listOf("low", "medium", "high"), defaultReasoningEffort = "medium"),
        ModelInfo("glm-5-3-flash", NonBlankString("GLM-5.3-Flash"), NonBlankString("GLM-5.3-Flash"), "factory", supportedReasoningEfforts = listOf("low", "medium", "high"), defaultReasoningEffort = "high"),
    )

    private fun capture(name: String, dark: Boolean, prepare: () -> Unit = {}, content: @androidx.compose.runtime.Composable () -> Unit) {
        compose.setContent {
            FactoryTheme(dark = dark) {
                Box(Modifier.size(412.dp, 915.dp).background(FactoryTheme.colors.page)) {
                    content()
                }
            }
        }
        compose.waitForIdle()
        prepare()
        compose.waitForIdle()
        outDir.mkdirs()
        val file = File(outDir, "$name-${if (dark) "dark" else "light"}.png")
        val bitmap = compose.onRoot().captureToImage().asAndroidBitmap()
        file.outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
    }

    private fun searchScreen(dark: Boolean) = capture("J-search", dark, prepare = { compose.onNode(hasSetTextAction()).performTextInput("token") }) {
        val sessions = listOf(
            SessionSummary("s1", MachineId("workstation"), "Fix OAuth token refresh on Android", SessionStatus.Working, "/home/dev/Projects/demo/pocket-ledger", now - 240),
            SessionSummary("s2", MachineId("macbook"), "Token budget compaction in chat", SessionStatus.Idle, "/home/dev/Projects/anDroid", now - 7_200),
            SessionSummary("s3", MachineId("workstation"), "Migrate session token store", SessionStatus.Idle, "/home/dev/Projects/anDroid", now - 259_200),
        )
        val matches = listOf(
            SearchMatch(MachineId("workstation"), "s1", "Fix OAuth token refresh on Android", (now - 240) * 1000, snippetOf("The <mark>token</mark> refresh race occurs when the device wakes from Doze and fires two parallel calls."), matchCount = 3),
            SearchMatch(MachineId("macbook"), "s2", "Token budget compaction in chat", (now - 7_200) * 1000, snippetOf("Trigger automatic compaction once <mark>token</mark> usage crosses 85% of the active window."), matchCount = 2),
            SearchMatch(MachineId("workstation"), "s3", "Migrate session token store", (now - 259_200) * 1000, snippetOf("Move the encrypted refresh <mark>token</mark> into Android Keystore before v2 ships."), matchCount = 1),
        )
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
    }

    private fun filtersSheet(dark: Boolean) = capture("O-session-filters", dark) {
        val sessions = listOf(
            SessionSummary("s1", MachineId("workstation"), "Fix OAuth token refresh on Android", SessionStatus.Working, "/home/dev/Projects/demo/pocket-ledger", now - 240),
            SessionSummary("s2", MachineId("macbook"), "Token budget compaction in chat", SessionStatus.Idle, "/home/dev/Projects/anDroid", now - 7_200),
        )
        Box(Modifier.fillMaxSize()) {
            AllSessionsScreen(
                sessions = SessionsState.Loaded(groupProjects(sessions, emptyMap())),
                machines = machines,
                search = SearchState.Idle,
                onSearch = { _, _ -> },
                onRetry = {},
                onBack = {},
                onOpen = { _, _, _ -> },
                clock = { now * 1000 },
            )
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
    }

    private fun missionControl(dark: Boolean) = capture("L-mission-control", dark) {
        val rows = listOf(
            MissionRow("m1", MachineId("workstation"), "workstation", "Pocket Ledger Demo Build", MissionState.AwaitingInput, "pocket-ledger", 2, 5, now - 7_200, now - 300, 1_140_000L, workingDirectory = "/home/dev/Projects/demo/pocket-ledger"),
            MissionRow("m2", MachineId("workstation"), "workstation", "Auth Token Migration", MissionState.Running, "anDroid", 4, 6, now - 40_000, now - 1_200, 3_600_000L, workingDirectory = "/home/dev/Projects/anDroid"),
            MissionRow("m3", MachineId("macbook"), "macbook", "Billing Export Pipeline", MissionState.Completed, "billing", 6, 6, now - 120_000, now - 86_400, 4_200_000L, workingDirectory = "/Users/dev/work/billing"),
            MissionRow("m4", MachineId("workstation"), "workstation", "Onboarding Emails", MissionState.Planning, "growth", 0, 0, now - 1_800, now - 600, null, workingDirectory = "/home/dev/Projects/growth"),
        )
        MissionsScreen(MissionsState.Loaded(rows), onBack = {}, onMission = {}, onNewMission = {}, canStart = true)
    }

    private fun missionDetail(dark: Boolean) = capture("M-mission-detail", dark) {
        val mission = MissionSnapshot(
            state = MissionState.AwaitingInput,
            title = NonBlankString("Pocket Ledger Demo Build"),
            workingDirectory = NonBlankString("/home/dev/Projects/demo/pocket-ledger"),
            features = listOf(
                MissionFeature("setup-database-schema", "Create local SQLite ledger tables", "completed", milestone = NonBlankString("core")),
                MissionFeature("build-transaction-list", "Filterable transaction list with balances", "completed", milestone = NonBlankString("core")),
                MissionFeature("add-csv-export", "Export monthly ledger to CSV", "in_progress", milestone = NonBlankString("export")),
                MissionFeature("add-reconcile-view", "Compare imported bank statements", "pending", milestone = NonBlankString("export")),
                MissionFeature("polish-empty-states", "Empty and error states across ledger views", "pending", milestone = NonBlankString("polish")),
            ),
            progressLog = listOf(
                MissionProgressEntry.MissionRunStarted("2025-10-20T17:17:00Z", NonBlankString("Started core milestone")),
                MissionProgressEntry.WorkerCompleted("2025-10-20T17:29:00Z", "w1", "setup-database-schema", successState = "success", exitCode = 0),
                MissionProgressEntry.WorkerCompleted("2025-10-20T17:32:00Z", "w2", "build-transaction-list", successState = "success", exitCode = 0),
                MissionProgressEntry.WorkerStarted("2025-10-20T17:34:00Z", "w3", "add-csv-export"),
            ),
            workerSessionIds = listOf("w1", "w2", "w3"),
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
        MissionContent(
            orchestratorId = "o1",
            title = "Pocket Ledger Demo Build",
            mission = mission,
            listed = MissionRow("o1", MachineId("workstation"), "workstation", "Pocket Ledger Demo Build", MissionState.AwaitingInput, "pocket-ledger", 2, 5, 0, 0, 1_140_000L, workingDirectory = "/home/dev/Projects/demo/pocket-ledger"),
            status = ChatStatus.Ready,
            nowMs = now * 1000,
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
    }

    private fun offlineReconnecting(dark: Boolean) = capture("Y-offline-reconnecting", dark) {
        val items = listOf(
            TranscriptItem.UserMessage("u1", "Can you verify the reconnect queue drain?"),
            TranscriptItem.AssistantText("a1", "m1", "Checked `DaemonConnection.kt`: queued sends drain after `load_session` finishes so no turn is dropped across a socket flap.", streaming = false),
            TranscriptItem.UserMessage("u2", "Great, also add a regression test for a drop mid-turn.", pending = true),
        )
        val draft = rememberTextFieldState()
        Column(Modifier.fillMaxSize()) {
            StatusBanner(ChatStatus.Connecting, onRetry = {}, onReconnect = {})
            Box(Modifier.fillMaxWidth().weight(1f)) {
                Transcript(items, showWorking = false, workingState = "idle")
            }
            Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp)) {
                QueuedStrip(listOf(QueuedMessage("q1", "Run the full test suite once back online.")), offline = true)
                Spacer(Modifier.height(8.dp))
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
    }

    private fun cantReachComputer(dark: Boolean) = capture("Z-cant-reach-computer", dark) {
        UnreachableComputerCard(
            machineName = "workstation",
            metadata = "Could not load the session. The machine did not respond in time.",
            lastSeenAge = "4m",
            onRetry = {},
            onConnectionSettings = {},
            onBrowseOffline = {},
        )
    }

    @Test fun jSearchDark() = searchScreen(dark = true)
    @Test fun jSearchLight() = searchScreen(dark = false)
    @Test fun oFiltersDark() = filtersSheet(dark = true)
    @Test fun oFiltersLight() = filtersSheet(dark = false)
    @Test fun lMissionControlDark() = missionControl(dark = true)
    @Test fun lMissionControlLight() = missionControl(dark = false)
    @Test fun mMissionDetailDark() = missionDetail(dark = true)
    @Test fun mMissionDetailLight() = missionDetail(dark = false)
    @Test fun yOfflineDark() = offlineReconnecting(dark = true)
    @Test fun yOfflineLight() = offlineReconnecting(dark = false)
    @Test fun zCantReachDark() = cantReachComputer(dark = true)
    @Test fun zCantReachLight() = cantReachComputer(dark = false)
}
