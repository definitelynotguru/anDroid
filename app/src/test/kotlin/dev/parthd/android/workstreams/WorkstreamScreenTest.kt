package dev.parthd.android.workstreams

import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import dev.parthd.android.MachineId
import dev.parthd.android.NavRouter
import dev.parthd.android.NavStack
import dev.parthd.android.OpenSession
import dev.parthd.android.Screen
import dev.parthd.android.SessionKey
import dev.parthd.android.chat.ApprovalsBroker
import dev.parthd.android.chat.ChatScreen
import dev.parthd.android.chat.ChatSessions
import dev.parthd.android.chat.ChatStatus
import dev.parthd.android.chat.DaemonHarness
import dev.parthd.android.chat.LocalSessionDraftStore
import dev.parthd.android.chat.ScriptedDaemon
import dev.parthd.android.chat.SessionDraftStore
import dev.parthd.android.chat.await
import dev.parthd.android.chat.syntheticCredentials
import dev.parthd.android.cloud.CloudState
import dev.parthd.protocol.ReadyStretch
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import dev.parthd.android.machines.ConnectionMode
import dev.parthd.android.machines.Kind
import dev.parthd.android.machines.Machine
import dev.parthd.android.machines.MachineStatus
import dev.parthd.android.machines.MachineUi
import dev.parthd.android.ui.theme.FactoryTheme
import dev.parthd.protocol.MachineTarget
import dev.parthd.protocol.SessionRef
import dev.parthd.protocol.Workstream
import dev.parthd.protocol.WorkstreamMachine
import dev.parthd.protocol.NonBlankString
import dev.parthd.protocol.WorkstreamSettings
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

private const val NOW = 1_800_000_000_000L
private const val HOUR = 3_600_000L

internal val lighthouseOrchestrator = SessionRef(
    "o1",
    NonBlankString("Lighthouse"),
    droidStatus = "idle",
    computerId = "box",
    privacyLevel = "private",
    createdAt = NOW - 6 * 24 * HOUR,
    updatedAt = NOW - 2 * HOUR,
    factoryCredits = 300.0,
)
internal val lanternAgent = SessionRef("a1", NonBlankString("Lantern agent"), droidStatus = "running", computerId = "box", updatedAt = NOW - 3 * 60_000, factoryCredits = 600.0)
internal val beaconAgent = SessionRef("a2", NonBlankString("Beacon agent"), droidStatus = "idle", computerId = "cloud-9", updatedAt = NOW - 5 * HOUR, factoryCredits = 100.0)
internal val lighthouse = Workstream(
    lighthouseOrchestrator,
    listOf(lanternAgent, beaconAgent),
    WorkstreamSettings(
        symbol = "terminal",
        cloudSync = "on",
        agentModel = "Auto Model",
        agentReasoningEffort = "none",
        defaultMachineLabel = "dock-environment",
        machines = listOf(WorkstreamMachine("dock-environment", MachineTarget.Template("t1")), WorkstreamMachine("pier-box", MachineTarget.Local)),
    ),
)

@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w412dp-h915dp")
class WorkstreamScreenTest {
    @get:Rule val compose = createComposeRule()

    private fun show(
        state: CloudState<List<Workstream>> = CloudState.Loaded(listOf(lighthouse)),
        reach: (SessionRef) -> Reach = { Reach.NotListed },
        onBack: () -> Unit = {},
        onOpen: (OpenSession) -> Unit = {},
        chat: @Composable (MachineId) -> Unit = {},
        onRetry: (() -> Unit)? = null,
    ) = compose.setContent {
        FactoryTheme {
            WorkstreamScreen(state, "o1", "Lighthouse", reach, chatMachine = MachineId("box"), onBack = onBack, onOpen = onOpen, orchestratorChat = chat, clock = { NOW }, onRetry = onRetry)
        }
    }

    private fun tabs() = compose.onAllNodes(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Tab))
        .fetchSemanticsNodes().map { node -> node.config[SemanticsProperties.Text].joinToString("") }

    @Test
    fun openingTheWorkstreamSheetMarksTheEmbeddedChatCovered() {
        show(
            reach = { Reach.Ready(MachineId("box"), "Harbor") },
            chat = {
                val covered = dev.parthd.android.ui.components.LocalSurfaceFocus.current.covered
                BasicText("covered=$covered")
            },
        )
        compose.onNodeWithText("covered=false").assertExists()
        compose.onNodeWithContentDescription("This workstream").performClick()
        compose.onNodeWithText("covered=true").assertExists()
    }

    @Test
    fun theTabsAreTheOrchestratorThenEachAgentInListOrder() {
        show()
        assertEquals(listOf("Orchestrator", "Lantern agent", "Beacon agent"), tabs())
    }

    @Test
    fun openOnAReachableAgentOpensItsSession() {
        var opened: OpenSession? = null
        show(reach = { if (it.id == "a1") Reach.Ready(MachineId("box"), "Harbor") else Reach.NotListed }, onOpen = { opened = it })
        compose.onNodeWithTag(workstreamTabTag("a1")).performClick()
        compose.onNodeWithText("Open").performClick()
        assertEquals(OpenSession(MachineId("box"), "a1", "Lantern agent"), opened)
    }

    @Test
    fun anUnreachableAgentSaysWhyAndOffersNoOpen() {
        show(reach = { if (it.id == "a1") Reach.Down("Harbor") else Reach.NotListed })
        compose.onNodeWithTag(workstreamTabTag("a1")).performClick()
        compose.onNodeWithText("Can't reach Harbor. It is asleep or offline.").assertExists()
        compose.onNodeWithText("Open").assertDoesNotExist()

        compose.onNodeWithTag(workstreamTabTag("a2")).performClick()
        compose.onNodeWithText("Can't reach the computer this runs on. It is not one of your machines.").assertExists()
        compose.onNodeWithText("Open").assertDoesNotExist()
    }

    @Test
    fun theOrchestratorTabShowsItsLiveChatWhenReachable() {
        show(reach = { Reach.Ready(MachineId("box"), "Harbor") }, chat = { machineId -> BasicText("chat on ${machineId.value}") })
        compose.onNodeWithText("chat on box").assertExists()
    }

    @Test
    fun anUnreachableOrchestratorShowsWhatTheListSaysAndTheAgentCards() {
        show(reach = { if (it.id == "o1") Reach.Down("Harbor") else Reach.NotListed })
        compose.onNodeWithText("Can't reach Harbor. It is asleep or offline.").assertExists()
        compose.onNodeWithTag(agentCardTag("a1")).assertExists()
        compose.onNodeWithTag(agentCardTag("a2")).assertExists()
    }

    @Test
    fun aWorkstreamNoLongerListedSaysSo() {
        show(state = CloudState.Loaded(emptyList()))
        compose.onNodeWithText("This workstream is no longer listed.").assertExists()
    }

    @Test
    fun theSheetShowsEveryRowTheListHasDataFor() {
        show(reach = { if (it.id == "o1") Reach.Down("Harbor") else Reach.NotListed })
        compose.onNodeWithContentDescription("This workstream").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Orchestrator machine").assertExists()
        compose.onNodeWithText("Agent machines").assertExists()
        compose.onNodeWithText("dock-environment, pier-box").assertExists()
        compose.onNodeWithText("Auto Model · none").assertExists()
        compose.onNodeWithText("Only you").assertExists()
        compose.onNodeWithText("On").assertExists()
        compose.onNodeWithText("Usage share · 2 agents, 3 sessions").assertExists()
        compose.onNodeWithText("60%").assertExists()
        compose.onNodeWithText("30%").assertExists()
        compose.onNodeWithText("10%").assertExists()
        compose.onNodeWithText("PR auto-fix").assertDoesNotExist()
    }

    @Test
    fun theSheetLeavesOutWhatTheListDoesNotSay() {
        val bare = Workstream(SessionRef("o1", NonBlankString("Lighthouse")), listOf(SessionRef("a1", NonBlankString("Lantern agent"))), WorkstreamSettings())
        show(state = CloudState.Loaded(listOf(bare)))
        compose.onNodeWithContentDescription("This workstream").performClick()
        compose.waitForIdle()
        assertEquals(0, compose.onAllNodesWithText("Orchestrator machine").fetchSemanticsNodes().size)
        assertEquals(0, compose.onAllNodesWithText("Agent machines").fetchSemanticsNodes().size)
        assertEquals(0, compose.onAllNodesWithText("Who can view").fetchSemanticsNodes().size)
        assertEquals(0, compose.onAllNodesWithText("Usage share", substring = true).fetchSemanticsNodes().size)
    }

    private val composer: @Composable (MachineId) -> Unit = { BasicTextField(rememberTextFieldState(), Modifier.testTag("composer")) }

    @Test
    fun anAgentTabKeepsTheOrchestratorsDraft() {
        show(reach = { Reach.Ready(MachineId("box"), "Harbor") }, chat = composer)
        compose.onNodeWithTag("composer").performTextInput("half a thought")
        compose.onNodeWithTag(workstreamTabTag("a1")).performClick()
        compose.onNodeWithTag(workstreamTabTag("o1")).performClick()
        compose.onNodeWithTag("composer").assertTextEquals("half a thought")
    }

    @Test
    fun theOrchestratorsDraftComesBackWithTheScreenFromItsSavedState() {
        var shown by mutableStateOf(true)
        compose.setContent {
            val saved = rememberSaveableStateHolder()
            FactoryTheme {
                if (shown) {
                    saved.SaveableStateProvider("workstream o1") {
                        WorkstreamScreen(CloudState.Loaded(listOf(lighthouse)), "o1", "", { Reach.Ready(MachineId("box"), "Harbor") }, chatMachine = MachineId("box"), onBack = {}, onOpen = {}, orchestratorChat = composer, clock = { NOW })
                    }
                }
            }
        }
        compose.onNodeWithTag("composer").performTextInput("before the agent")
        shown = false
        compose.waitForIdle()
        shown = true
        compose.waitForIdle()
        compose.onNodeWithTag("composer").assertTextEquals("before the agent")
    }

    @Test
    fun theAgentTabAndTheDraftComeBackAfterRecreation() {
        val restore = StateRestorationTester(compose)
        restore.setContent {
            FactoryTheme {
                WorkstreamScreen(CloudState.Loaded(listOf(lighthouse)), "o1", "", { Reach.Ready(MachineId("box"), "Harbor") }, chatMachine = MachineId("box"), onBack = {}, onOpen = {}, orchestratorChat = composer, clock = { NOW })
            }
        }
        compose.onNodeWithTag("composer").performTextInput("kept across recreation")
        compose.onNodeWithTag(workstreamTabTag("a1")).performClick()

        restore.emulateSavedInstanceStateRestore()

        compose.onNodeWithTag(workstreamTabTag("a1")).assertIsSelected()
        compose.onNodeWithTag(workstreamTabTag("o1")).performClick()
        compose.onNodeWithTag("composer").assertTextEquals("kept across recreation")
    }

    @Test
    fun anotherWorkstreamOpensWithItsOwnComposerAndTheSheetClosed() {
        val beacon = Workstream(SessionRef("o2", NonBlankString("Beacon"), computerId = "box"), emptyList(), WorkstreamSettings())
        var id by mutableStateOf("o1")
        compose.setContent {
            FactoryTheme {
                WorkstreamScreen(CloudState.Loaded(listOf(lighthouse, beacon)), id, "", { Reach.Ready(MachineId("box"), "Harbor") }, chatMachine = MachineId("box"), onBack = {}, onOpen = {}, orchestratorChat = composer, clock = { NOW })
            }
        }
        compose.onNodeWithTag("composer").performTextInput("for Lighthouse")
        compose.onNodeWithContentDescription("This workstream").performClick()
        compose.waitForIdle()
        assertEquals(1, compose.onAllNodesWithText("This workstream").fetchSemanticsNodes().size)

        id = "o2"
        compose.waitForIdle()

        compose.onNodeWithTag("composer").assertTextEquals("")
        assertEquals(0, compose.onAllNodesWithText("This workstream").fetchSemanticsNodes().size)
    }

    @Test
    fun theUsageShareLeavesOutASessionTheListReportsNoUsageFor() {
        show(state = CloudState.Loaded(listOf(lighthouse.copy(agents = listOf(lanternAgent, beaconAgent.copy(factoryCredits = null))))))
        val beaconNames = compose.onAllNodesWithText("Beacon agent").fetchSemanticsNodes().size
        compose.onNodeWithContentDescription("This workstream").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("67%").assertExists()
        compose.onNodeWithText("33%").assertExists()
        compose.onNodeWithText("0%").assertDoesNotExist()
        assertEquals("the sheet names Beacon agent nowhere", beaconNames, compose.onAllNodesWithText("Beacon agent").fetchSemanticsNodes().size)
    }

    private val harbor = Machine(MachineId("box"), "Harbor", Kind.BYOM, "", "", emptyList(), null, ConnectionMode.RELAY, hostId = "host-1")

    @Test
    fun aSessionReachesTheMachineItsComputerNames() {
        assertEquals(Reach.Ready(MachineId("box"), "Harbor"), reachOf(lanternAgent, listOf(MachineUi(harbor, MachineStatus.Online))))
        assertEquals(Reach.Connecting("Harbor"), reachOf(lanternAgent, listOf(MachineUi(harbor, MachineStatus.Connecting))))
        assertEquals(Reach.Connecting("Harbor"), reachOf(lanternAgent, listOf(MachineUi(harbor, MachineStatus.Paused, waking = true))))
        assertEquals(Reach.Down("Harbor"), reachOf(lanternAgent, listOf(MachineUi(harbor, MachineStatus.Paused))))
        assertEquals(Reach.Down("Harbor"), reachOf(lanternAgent, listOf(MachineUi(harbor, MachineStatus.Offline))))
        assertEquals(Reach.NotListed, reachOf(lanternAgent, emptyList()))
    }

    @Test
    fun aTuiSessionReachesTheMachineOnItsHost() {
        val tui = SessionRef("a3", NonBlankString("Pier agent"), hostId = "host-1", machineConnectionType = "tui")
        assertEquals(Reach.Ready(MachineId("box"), "Harbor"), reachOf(tui, listOf(MachineUi(harbor, MachineStatus.Online))))
    }

    @Test
    fun aComputerSessionNotListedDoesNotFallBackToItsHost() {
        val mission = SessionRef("a4", NonBlankString("Mission agent"), computerId = "cloud-9", hostId = "host-1")
        assertEquals(Reach.NotListed, reachOf(mission, listOf(MachineUi(harbor, MachineStatus.Online))))
    }

    @Test
    fun failedWorkstreamShowsCloudFailureCardWithRetryAndBackActions() {
        var backed = 0
        var retried = 0
        show(state = CloudState.Failed, onBack = { backed++ }, onRetry = { retried++ })
        compose.onNodeWithText("Couldn't load this workstream").assertExists()
        assertEquals(0, compose.onAllNodesWithText("Can't reach your computer").fetchSemanticsNodes().size)
        compose.onNodeWithText("Retry").performClick()
        assertEquals(1, retried)
        compose.onNodeWithText("Back").performClick()
        assertEquals(1, backed)
    }

    @Test
    fun archivingTheOrchestratorClosesTheWorkstreamAndEmbeddedComposer() = runBlocking {
        val chatScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val broker = ApprovalsBroker()
        val daemons = DaemonHarness(broker)
        val daemon = ScriptedDaemon("[]", answers = mapOf("daemon.archive_session" to """{"success":true,"archivedAt":"2026-10-21T06:00:00Z"}"""))
        val connections = MutableStateFlow<Map<MachineId, ReadyStretch>>(mapOf(MachineId("box") to daemons.connect(daemon)))
        val drafts = SessionDraftStore("acct-ws")
        val chats = ChatSessions(
            scope = chatScope,
            connections = connections,
            credentials = syntheticCredentials,
            broker = broker,
            onArchived = { key, _ -> drafts.clear(key) },
        )
        val closedChats = mutableListOf<String>()
        val router = NavRouter(
            initial = NavStack(listOf(Screen.Workstream("o1", "Lighthouse", MachineId("box")))),
            closeChat = { machine, session ->
                closedChats += "${machine.value}:$session"
                chats.close(machine.value, session)
            },
        )
        try {
            compose.setContent {
                val archiveEvents by chats.archiveEvents.collectAsState()
                LaunchedEffect(archiveEvents, router, chats.archiveStreamEpoch) {
                    router.reconcileArchiveEvents(chats.archiveStreamEpoch, archiveEvents)
                }
                FactoryTheme {
                    CompositionLocalProvider(LocalSessionDraftStore provides drafts) {
                        when (val screen = router.top) {
                            is Screen.Workstream -> WorkstreamScreen(
                                state = CloudState.Loaded(listOf(lighthouse)),
                                id = screen.id,
                                fallbackTitle = screen.title,
                                reachOf = { Reach.Ready(MachineId("box"), "Harbor") },
                                chatMachine = screen.machineId,
                                onBack = { router.requestClose(screen) },
                                onOpen = {},
                                orchestratorChat = { machineId ->
                                    ChatScreen(
                                        controller = chats.open(machineId.value, screen.id),
                                        fallbackTitle = screen.title,
                                        onBack = { router.requestClose(screen) },
                                        embedded = true,
                                    )
                                },
                                clock = { NOW },
                            )
                            else -> BasicText("Home")
                        }
                    }
                }
            }
            val controller = chats.open("box", "o1")
            controller.status.await { it == ChatStatus.Ready }
            compose.onNodeWithText("Lighthouse").assertExists()

            val key = SessionKey(MachineId("box"), "o1")
            chats.archiveSession(key)
            withTimeout(5_000) { chats.archiveEvents.first { events -> events.any { it.key == key } } }
            compose.waitUntil(5_000) { router.top == null }
            compose.onNodeWithText("Home").assertExists()
            assertEquals(listOf("box:o1"), closedChats)
            assertEquals(true, drafts.get(key).isEmpty)
        } finally {
            chats.close(purge = false)
            chatScope.cancel()
            daemons.close()
        }
    }
}
