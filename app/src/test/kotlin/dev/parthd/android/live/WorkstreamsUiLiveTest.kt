package dev.parthd.android.live

import dev.parthd.android.MachineId

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import dev.parthd.android.auth.Credential
import dev.parthd.android.auth.CredentialSource
import dev.parthd.android.chat.ApprovalsBroker
import dev.parthd.android.chat.ChatController
import dev.parthd.android.chat.ChatScreen
import dev.parthd.android.cloud.CloudState
import dev.parthd.android.home.Account
import dev.parthd.android.home.Connection
import dev.parthd.android.home.Sidebar
import dev.parthd.android.machines.MachineUi
import dev.parthd.android.machines.machineStatus
import dev.parthd.android.machines.mergeMachines
import dev.parthd.android.screens.saveShot
import dev.parthd.android.ui.theme.FactoryTheme
import dev.parthd.android.sessions.SessionsState
import dev.parthd.android.workstreams.Reach
import dev.parthd.android.workstreams.WORKSTREAMS_SECTION_TAG
import dev.parthd.android.workstreams.WorkstreamScreen
import dev.parthd.android.workstreams.WorkstreamsRepository
import dev.parthd.android.workstreams.agentCardTag
import dev.parthd.android.workstreams.collectShown
import dev.parthd.android.workstreams.reachOf
import dev.parthd.protocol.ConnectionState
import dev.parthd.protocol.DaemonConnection
import dev.parthd.protocol.DaemonCredential
import dev.parthd.protocol.Endpoint
import dev.parthd.protocol.FactoryRest
import dev.parthd.protocol.MissionSession
import dev.parthd.protocol.Workstream
import dev.parthd.protocol.workstreams
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds

/**
 * The Workstreams UI over the account's real mission list, with `scripts/live-lanes.sh run <port> '*WorkstreamsUiLiveTest*'`.
 * It prints counts and connection states only, never titles or ids.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w412dp-h915dp-xxhdpi")
class WorkstreamsUiLiveTest {
    @get:Rule val compose = createComposeRule()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val client = OkHttpClient()
    private val cleanups = mutableListOf<() -> Unit>()

    @After
    fun tearDown() {
        cleanups.asReversed().forEach { it() }
        scope.cancel()
    }

    private fun live(): LiveDaemon = LiveDaemon().also { cleanups += it::close }

    private fun key() = System.getenv("FACTORY_API_KEY")!!

    private fun rest() = FactoryRest(key(), client)

    /** The list straight from REST, every page, for the screens to match. */
    private fun restWorkstreams(): List<Workstream> = runBlocking {
        val sessions = mutableListOf<MissionSession>()
        var cursor: String? = null
        do {
            val page = rest().listMissionSessions(cursor)
            sessions += page.sessions
            cursor = page.nextCursor?.takeIf { page.hasMore }
        } while (cursor != null)
        workstreams(sessions)
    }

    /** The account's listed machines as the app lists them before any connection answers. */
    private fun machines(): List<MachineUi> = runBlocking {
        val computers = rest().listComputers()
        mergeMachines(computers, emptyMap()).map { machine ->
            MachineUi(machine, machineStatus(machine.kind, computers.first { it.id == machine.id.value }.status, null))
        }
    }

    private fun loadedState(): CloudState.Loaded<List<Workstream>> {
        val feed = WorkstreamsRepository(scope, CredentialSource { Credential.ApiKey(key()) }, client, interval = 1.hours)
        val hide = feed.show()
        cleanups += hide
        return runBlocking { withTimeoutOrNull(60.seconds) { feed.state.first { it !is CloudState.Loading } } } as CloudState.Loaded<List<Workstream>>
    }

    private fun tabs() = compose.onAllNodes(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Tab)).fetchSemanticsNodes().size

    @Test
    fun theSidebarListsTheAccountsWorkstreams() {
        val live = live()
        val expected = restWorkstreams()
        val feed = WorkstreamsRepository(scope, CredentialSource { Credential.ApiKey(key()) }, client, interval = 1.hours)
        live.screenshot(compose, "workstreams-sidebar", prepare = {
            waitUntil(60_000) { feed.value is CloudState.Loaded }
            waitForIdle()
        }) {
            Sidebar(
                sessions = SessionsState.NoMachine,
                account = Account("live"),
                connection = Connection.NoComputers,
                inboxCount = 0,
                onToggle = {},
                onNewSession = {},
                onSearch = {},
                onMissions = {},
                onInbox = {},
                onSession = {},
                onAccount = {},
                onSettings = {},
                workstreams = feed.collectShown(),
            )
        }
        val shown = (feed.value as CloudState.Loaded).value
        println("LIVE sidebar workstreams=${shown.size} rest=${expected.size} agents=${shown.map { it.agents.size }} restAgents=${expected.map { it.agents.size }}")
        compose.onNodeWithTag(WORKSTREAMS_SECTION_TAG).assertExists()
        assertEquals(expected.map { it.id to it.agents.size }, shown.map { it.id to it.agents.size })
        assertTrue("the account lists no workstreams", shown.isNotEmpty())
    }

    @Test
    fun eachWorkstreamOpensWithItsTabs() {
        val live = live()
        val state = loadedState()
        val machines = machines()
        var open by mutableStateOf(state.value.first())
        live.screenshot(compose, "workstream-0") {
            key(open.id) { WorkstreamScreen(state, open.id, "", { reachOf(it, machines) }, chatMachine = null, onBack = {}, onOpen = {}, orchestratorChat = {}) }
        }
        for ((index, workstream) in state.value.withIndex()) {
            open = workstream
            compose.waitForIdle()
            if (index > 0) compose.saveShot("workstream-$index", live.shots)
            val sessions = listOf(workstream.orchestrator) + workstream.agents
            println("LIVE workstream $index agents=${workstream.agents.size} tabs=${tabs()} reach=${sessions.map { reachOf(it, machines)::class.simpleName }} statuses=${sessions.map { it.droidStatus }}")
            assertEquals("Orchestrator plus one tab per agent", 1 + workstream.agents.size, tabs())
            sessions.forEach { compose.onNodeWithTag(agentCardTag(it.id)).assertExists() }
        }
    }

    /** Opens each cloud orchestrator over its computer's relay as the app would. Where none answers, the screen shows what REST says. */
    @Test
    fun aCloudOrchestratorOverItsRelay() {
        val live = live()
        val state = loadedState()
        val computers = runBlocking { rest().listComputers(includeUnlisted = true) }
        val onComputers = state.value.filter { it.orchestrator.computerId != null }
        assertTrue("no workstream runs on a computer", onComputers.isNotEmpty())
        var shown by mutableStateOf<(@Composable () -> Unit)?>(null)
        compose.setContent { FactoryTheme { shown?.invoke() } }
        for ((index, workstream) in onComputers.withIndex()) {
            val computerId = workstream.orchestrator.computerId!!
            val computer = computers.firstOrNull { it.id == computerId }
            val broker = ApprovalsBroker()
            val connection = computer?.let {
                DaemonConnection(Endpoint.Relay(it.relayUrl, key()), DaemonCredential.ApiKey(key()), client, broker.handlersFor(MachineId(computerId)), scope)
                    .also { connection -> cleanups += connection::close }
                    .apply { connect() }
            }
            val settled = connection?.let { runBlocking { withTimeoutOrNull(30.seconds) { it.state.first { s -> s is ConnectionState.Ready || s is ConnectionState.Offline } } } ?: it.state.value }
            println("LIVE relay $index computerFound=${computer != null} unlisted=${computer?.isListed == false} state=${settled?.let { it::class.simpleName }}")
            if (settled is ConnectionState.Ready) {
                val chat = ChatController(computerId, workstream.id, MutableStateFlow(mapOf(MachineId(computerId) to checkNotNull(connection.readyStretch.value))), CredentialSource { Credential.ApiKey(key()) }, broker, scope)
                cleanups += chat::close
                shown = {
                    WorkstreamScreen(state, workstream.id, "", { Reach.Ready(MachineId(computerId), "relay") }, chatMachine = MachineId(computerId), onBack = {}, onOpen = {}, orchestratorChat = {
                        ChatScreen(chat, null, onBack = {}, embedded = true)
                    })
                }
                compose.waitUntil(60_000) { chat.state.value.items.isNotEmpty() }
                compose.waitForIdle()
                println("LIVE relay $index transcript items=${chat.state.value.items.size}")
                compose.saveShot("relay-$index-chat", live.shots)
            } else {
                shown = { WorkstreamScreen(state, workstream.id, "", { Reach.NotListed }, chatMachine = null, onBack = {}, onOpen = {}, orchestratorChat = {}) }
                compose.waitForIdle()
                compose.saveShot("relay-$index-rest-only", live.shots)
                compose.onNodeWithTag(agentCardTag(workstream.id)).assertExists()
            }
        }
    }
}
