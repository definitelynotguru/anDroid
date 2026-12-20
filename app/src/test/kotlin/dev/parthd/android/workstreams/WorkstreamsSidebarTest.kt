package dev.parthd.android.workstreams

import dev.parthd.android.MachineId
import androidx.compose.runtime.Composable
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import dev.parthd.android.auth.AuthController
import dev.parthd.android.auth.Credential
import dev.parthd.android.auth.CredentialVault
import dev.parthd.android.auth.WorkOsAuth
import dev.parthd.android.cloud.CloudState
import dev.parthd.android.home.ACCOUNT_FOOTER_TAG
import dev.parthd.android.home.Account
import dev.parthd.android.home.Connection
import dev.parthd.android.home.Sidebar
import dev.parthd.android.sessions.ProjectGroup
import dev.parthd.android.sessions.SessionStatus
import dev.parthd.android.sessions.SessionSummary
import dev.parthd.android.sessions.SessionsState
import dev.parthd.android.ui.theme.FactoryTheme
import dev.parthd.protocol.SessionRef
import dev.parthd.protocol.Workstream
import dev.parthd.protocol.NonBlankString
import dev.parthd.protocol.WorkstreamSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.hours

private class Vault(var saved: Credential?) : CredentialVault {
    override fun save(credential: Credential) {
        saved = credential
    }

    override fun load() = saved

    override fun clear() {
        saved = null
    }
}

/** The sidebar's Workstreams section, through the real feed and the real sign-in state where the test says so. */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w412dp-h915dp")
class WorkstreamsSidebarTest {
    @get:Rule val compose = createComposeRule()

    private val server = MockWebServer()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val asks = AtomicInteger()

    @Before
    fun setUp() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                asks.incrementAndGet()
                return json(page(orchestrator("o1", "Harbor"), agent("a1", "o1"), orchestrator("o2", "Lantern")))
            }
        }
        server.start()
    }

    @After
    fun tearDown() {
        scope.cancel()
        server.close()
    }

    private fun auth(credential: Credential?, lifecycle: dev.parthd.android.auth.AccountLifecycle = dev.parthd.android.auth.AccountLifecycle.None) =
        AuthController(vault = Vault(credential), workOs = WorkOsAuth(OkHttpClient()), validate = {}, scope = scope, lifecycle = lifecycle)

    private fun feed(credentials: dev.parthd.android.auth.CredentialSource) =
        WorkstreamsRepository(scope, credentials, OkHttpClient(), server.url("/").toString().removeSuffix("/"), interval = 1.hours)

    @Composable
    private fun SidebarWith(
        workstreams: CloudState<List<Workstream>>?,
        sessions: SessionsState = SessionsState.NoMachine,
        onWorkstream: (Workstream) -> Unit = {},
    ) = FactoryTheme {
        Sidebar(
            sessions = sessions,
            account = Account("dev@example.com"),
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
            workstreams = workstreams,
            onWorkstream = onWorkstream,
        )
    }

    private fun shows(text: String) = compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()

    @Test
    fun aSignOutWhileTheSectionCollectsLeavesNoWorkstreamRows() {
        var active: WorkstreamsRepository? = null
        val auth = auth(
            Credential.ApiKey("harbor-key"),
            lifecycle = object : dev.parthd.android.auth.AccountLifecycle {
                override fun onSignedIn(credential: Credential, credentials: dev.parthd.android.auth.CredentialSource, restored: Boolean, commitAuth: () -> Unit): Boolean {
                    commitAuth()
                    active = feed(credentials)
                    return true
                }

                override fun onSignOut() {
                    active?.close()
                    active = null
                }
            },
        )
        val feed = checkNotNull(active)
        compose.setContent { SidebarWith(feed.collectShown()) }
        compose.waitUntil(5_000) { shows("Harbor") && shows("Lantern") }

        auth.signOut()
        compose.waitForIdle()

        assertEquals(false, shows("Harbor"))
        assertEquals(false, shows("Lantern"))
    }

    @Test
    fun theSectionShowsOnlyWhileSignedIn() {
        val active = androidx.compose.runtime.mutableStateOf<WorkstreamsRepository?>(null)
        val auth = auth(
            null,
            lifecycle = object : dev.parthd.android.auth.AccountLifecycle {
                override fun onSignedIn(credential: Credential, credentials: dev.parthd.android.auth.CredentialSource, restored: Boolean, commitAuth: () -> Unit): Boolean {
                    commitAuth()
                    active.value = feed(credentials)
                    return true
                }

                override fun onSignOut() {
                    active.value?.close()
                    active.value = null
                }
            },
        )
        compose.setContent { SidebarWith(sidebarWorkstreams(active.value)) }
        compose.waitForIdle()
        compose.onNodeWithTag(WORKSTREAMS_SECTION_TAG).assertDoesNotExist()
        assertEquals(0, asks.get())

        auth.signInWithApiKey("harbor-key")
        compose.waitUntil(5_000) { shows("Harbor") }
        compose.onNodeWithTag(WORKSTREAMS_SECTION_TAG).assertExists()

        auth.signOut()
        compose.waitForIdle()
        compose.onNodeWithTag(WORKSTREAMS_SECTION_TAG).assertDoesNotExist()
        assertEquals(false, shows("Harbor"))
    }

    @Test
    fun theSectionIsMarkedBeta() {
        compose.setContent { SidebarWith(CloudState.Loaded(listOf(lighthouse()))) }
        compose.onNodeWithTag(WORKSTREAMS_SECTION_TAG).assertExists()
        compose.onNodeWithText("Beta").assertExists()
    }

    @Test
    fun anAccountWithNoWorkstreamsSaysSo() {
        compose.setContent { SidebarWith(CloudState.Loaded(emptyList())) }
        compose.onNodeWithText("No workstreams yet").assertExists()
    }

    @Test
    fun aRowNamesItsAgentsAndOpensItsWorkstream() {
        var opened: Workstream? = null
        val lighthouse = lighthouse()
        compose.setContent { SidebarWith(CloudState.Loaded(listOf(lighthouse))) { opened = it } }
        compose.onNodeWithText("2 agents").assertExists()
        compose.onNodeWithText("Lighthouse").performClick()
        assertEquals(lighthouse, opened)
    }

    @Test
    @Config(qualifiers = "w640dp-h360dp")
    fun aShortWindowKeepsProjectsAndTheAccountInViewUnderManyWorkstreams() = shortWindowReachesEveryList(openMore = false)

    @Test
    @Config(qualifiers = "w640dp-h360dp")
    fun aShortWindowWithMoreOpenStillReachesAWorkstreamAndAProject() = shortWindowReachesEveryList(openMore = true)

    @Test
    @Config(qualifiers = "w640dp-h400dp")
    fun aLandscapeWindowWithMoreOpenStillReachesAWorkstreamAndAProject() = shortWindowReachesEveryList(openMore = true)

    /** The last workstream and a project's session can each be scrolled into view, with the account footer in view throughout. */
    private fun shortWindowReachesEveryList(openMore: Boolean) {
        val names = listOf("Harbor", "Lantern", "Lighthouse", "Beacon", "Pier", "Buoy")
        val harbor = ProjectGroup(MachineId("box"), null, "/work/harbor", "harbor", listOf(SessionSummary("s1", MachineId("box"), "Fix the login race", SessionStatus.Idle, "/work/harbor", 0)))
        compose.setContent {
            SidebarWith(
                CloudState.Loaded(names.mapIndexed { i, name -> Workstream(SessionRef("o$i", NonBlankString.of(name)), emptyList(), WorkstreamSettings()) }),
                sessions = SessionsState.Loaded(listOf(harbor)),
            )
        }
        if (openMore) compose.onNodeWithText("More").performClick()
        compose.onNodeWithTag(ACCOUNT_FOOTER_TAG).assertIsDisplayed()
        compose.onNodeWithText("Buoy").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag(ACCOUNT_FOOTER_TAG).assertIsDisplayed()
        compose.onNodeWithText("Fix the login race").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag(ACCOUNT_FOOTER_TAG).assertIsDisplayed()
    }

    private fun lighthouse() = Workstream(
        SessionRef("o9", NonBlankString("Lighthouse"), droidStatus = "idle"),
        listOf(SessionRef("a8", NonBlankString("Lantern agent")), SessionRef("a9", NonBlankString("Beacon agent"))),
        WorkstreamSettings(symbol = "terminal"),
    )
}
