package dev.parthd.android.workstreams

import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import dev.parthd.android.OpenSession
import dev.parthd.android.cloud.CloudState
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
    "Lighthouse",
    droidStatus = "idle",
    computerId = "box",
    privacyLevel = "private",
    createdAt = NOW - 6 * 24 * HOUR,
    updatedAt = NOW - 2 * HOUR,
    factoryCredits = 300.0,
)
internal val lanternAgent = SessionRef("a1", "Lantern agent", droidStatus = "running", computerId = "box", updatedAt = NOW - 3 * 60_000, factoryCredits = 600.0)
internal val beaconAgent = SessionRef("a2", "Beacon agent", droidStatus = "idle", computerId = "cloud-9", updatedAt = NOW - 5 * HOUR, factoryCredits = 100.0)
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
        onOpen: (OpenSession) -> Unit = {},
        chat: @Composable (String) -> Unit = {},
    ) = compose.setContent {
        FactoryTheme {
            WorkstreamScreen(state, "o1", "Lighthouse", reach, chatMachine = "box", onBack = {}, onOpen = onOpen, orchestratorChat = chat, clock = { NOW })
        }
    }

    private fun tabs() = compose.onAllNodes(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Tab))
        .fetchSemanticsNodes().map { node -> node.config[SemanticsProperties.Text].joinToString("") }

    @Test
    fun theTabsAreTheOrchestratorThenEachAgentInListOrder() {
        show()
        assertEquals(listOf("Orchestrator", "Lantern agent", "Beacon agent"), tabs())
    }

    @Test
    fun openOnAReachableAgentOpensItsSession() {
        var opened: OpenSession? = null
        show(reach = { if (it.id == "a1") Reach.Ready("box", "Harbor") else Reach.NotListed }, onOpen = { opened = it })
        compose.onNodeWithTag(workstreamTabTag("a1")).performClick()
        compose.onNodeWithText("Open").performClick()
        assertEquals(OpenSession("box", "a1", "Lantern agent"), opened)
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
        show(reach = { Reach.Ready("box", "Harbor") }, chat = { machineId -> BasicText("chat on $machineId") })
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
        val bare = Workstream(SessionRef("o1", "Lighthouse"), listOf(SessionRef("a1", "Lantern agent")), WorkstreamSettings())
        show(state = CloudState.Loaded(listOf(bare)))
        compose.onNodeWithContentDescription("This workstream").performClick()
        compose.waitForIdle()
        assertEquals(0, compose.onAllNodesWithText("Orchestrator machine").fetchSemanticsNodes().size)
        assertEquals(0, compose.onAllNodesWithText("Agent machines").fetchSemanticsNodes().size)
        assertEquals(0, compose.onAllNodesWithText("Who can view").fetchSemanticsNodes().size)
        assertEquals(0, compose.onAllNodesWithText("Usage share", substring = true).fetchSemanticsNodes().size)
    }

    private val harbor = Machine("box", "Harbor", Kind.BYOM, "", "", emptyList(), null, ConnectionMode.RELAY, hostId = "host-1")

    @Test
    fun aSessionReachesTheMachineItsComputerNames() {
        assertEquals(Reach.Ready("box", "Harbor"), reachOf(lanternAgent, listOf(MachineUi(harbor, MachineStatus.Online))))
        assertEquals(Reach.Connecting("Harbor"), reachOf(lanternAgent, listOf(MachineUi(harbor, MachineStatus.Connecting))))
        assertEquals(Reach.Connecting("Harbor"), reachOf(lanternAgent, listOf(MachineUi(harbor, MachineStatus.Paused, waking = true))))
        assertEquals(Reach.Down("Harbor"), reachOf(lanternAgent, listOf(MachineUi(harbor, MachineStatus.Paused))))
        assertEquals(Reach.Down("Harbor"), reachOf(lanternAgent, listOf(MachineUi(harbor, MachineStatus.Offline))))
        assertEquals(Reach.NotListed, reachOf(lanternAgent, emptyList()))
    }

    @Test
    fun aTuiSessionReachesTheMachineOnItsHost() {
        val tui = SessionRef("a3", "Pier agent", hostId = "host-1", machineConnectionType = "tui")
        assertEquals(Reach.Ready("box", "Harbor"), reachOf(tui, listOf(MachineUi(harbor, MachineStatus.Online))))
    }

    @Test
    fun aComputerSessionNotListedDoesNotFallBackToItsHost() {
        val mission = SessionRef("a4", "Mission agent", computerId = "cloud-9", hostId = "host-1")
        assertEquals(Reach.NotListed, reachOf(mission, listOf(MachineUi(harbor, MachineStatus.Online))))
    }
}
