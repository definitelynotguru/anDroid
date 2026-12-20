package dev.parthd.android.missions

import dev.parthd.android.MachineId

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import dev.parthd.android.chat.ApprovalsBroker
import dev.parthd.android.chat.DaemonHarness
import dev.parthd.android.chat.ScriptedDaemon
import dev.parthd.android.ui.components.PULL_INDICATOR_TAG
import dev.parthd.android.ui.theme.FactoryTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration.Companion.seconds

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class MissionControlStatesTest {
    @get:Rule val compose = createComposeRule()

    private val daemons = DaemonHarness(ApprovalsBroker())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default.limitedParallelism(1))

    private val missions = """{"sessions":[{"sessionId":"o1","updatedAt":1700000300,"mission":{"state":"running","title":"Checkout","workingDirectory":"/work/shop"}}]}"""

    @After
    fun tearDown() {
        scope.cancel()
        daemons.close()
    }

    private fun scripted() = ScriptedDaemon(
        "[]",
        answers = mapOf("daemon.list_available_sessions" to missions, "daemon.list_opened_sessions" to """{"sessions":[]}"""),
    )

    private fun repository(daemon: ScriptedDaemon) =
        MissionsRepository(scope, MutableStateFlow(mapOf(MachineId("box") to runBlocking { daemons.connect(daemon) })), flowOf(emptyMap()), interval = 60.seconds)

    private fun awaitText(text: String) = compose.waitUntil(5_000) { compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() }

    @Test
    fun aFirstPollThatFailsShowsTheFailureAndRetryLoadsTheMissions() {
        val daemon = scripted().apply { failing = setOf("daemon.list_available_sessions") }
        val repo = repository(daemon)
        repo.show()
        compose.setContent {
            FactoryTheme {
                Box(Modifier.size(400.dp, 800.dp)) {
                    val state by repo.state.collectAsState()
                    MissionsScreen(state, onBack = {}, onMission = {}, onNewMission = {}, canStart = true, onRefresh = repo::refresh)
                }
            }
        }
        awaitText("Failed to load missions")
        daemon.failing = emptySet()
        compose.onNodeWithText("Retry").performClick()
        awaitText("Checkout")
    }

    @Test
    fun aRefreshShowsInProgressUntilTheMachineAnswers() {
        val daemon = scripted()
        val hold = AtomicBoolean(false)
        val release = CountDownLatch(1)
        daemon.deferUntil = { method, _ -> release.takeIf { hold.get() && method == "daemon.list_available_sessions" } }
        val repo = repository(daemon)
        repo.show()
        compose.setContent {
            FactoryTheme {
                Box(Modifier.size(400.dp, 800.dp)) {
                    val state by repo.state.collectAsState()
                    val refreshing by repo.refreshing.collectAsState()
                    MissionsScreen(state, onBack = {}, onMission = {}, onNewMission = {}, canStart = true, refreshing = refreshing, onRefresh = repo::refresh)
                }
            }
        }
        awaitText("Checkout")
        compose.onAllNodesWithTag(PULL_INDICATOR_TAG).assertCountEquals(0)

        hold.set(true)
        repo.refresh()
        compose.waitUntil(5_000) { compose.onAllNodesWithTag(PULL_INDICATOR_TAG).fetchSemanticsNodes().isNotEmpty() }
        release.countDown()
        compose.waitUntil(5_000) { compose.onAllNodesWithTag(PULL_INDICATOR_TAG).fetchSemanticsNodes().isEmpty() }
    }
}
