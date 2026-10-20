package dev.parthd.android.missions

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.unit.dp
import dev.parthd.android.chat.ApprovalsBroker
import dev.parthd.android.chat.ChatController
import dev.parthd.android.chat.ChatStatus
import dev.parthd.android.chat.DaemonHarness
import dev.parthd.android.chat.SESSION
import dev.parthd.android.chat.ScriptedDaemon
import dev.parthd.android.chat.await
import dev.parthd.android.chat.syntheticCredentials
import dev.parthd.android.ui.theme.FactoryTheme
import dev.parthd.protocol.MissionState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Mission Control's scroll on return and a new mission's header. */
@RunWith(RobolectricTestRunner::class)
class MissionControlPolishTest {
    @get:Rule val compose = createComposeRule()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val daemons = DaemonHarness(ApprovalsBroker())

    @After
    fun tearDown() {
        scope.cancel()
        daemons.close()
    }

    private fun row(n: Int, title: String = "Mission %02d".format(n)) =
        MissionRow("o$n", "box", "Workstation", title, MissionState.Running, "shop", 0, 0, 1_000L - n, 0, null)

    @Test
    fun comingBackToMissionControlStartsAtTheNewestMission() {
        val state = MissionsState.Loaded((1..30).map { row(it) })
        var shown by mutableStateOf(true)
        compose.setContent {
            val saved = rememberSaveableStateHolder()
            FactoryTheme {
                Box(Modifier.size(400.dp, 800.dp)) {
                    if (shown) {
                        saved.SaveableStateProvider("missions") {
                            MissionsScreen(state, onBack = {}, onMission = {}, onNewMission = {}, canStart = true)
                        }
                    }
                }
            }
        }
        compose.onNode(hasScrollToIndexAction()).performScrollToIndex(29)
        assertEquals(0, compose.onAllNodesWithText("Mission 01").fetchSemanticsNodes().size)
        shown = false
        compose.waitForIdle()
        shown = true
        compose.waitForIdle()
        compose.onNodeWithText("Mission 01").assertIsDisplayed()
    }

    @Test
    fun aListedPlaceholderDoesNotHideTheSessionsTitle() {
        val connections = MutableStateFlow(mapOf("box" to runBlocking { daemons.connect(ScriptedDaemon("[]")) }))
        val chat = ChatController("box", SESSION, connections, syntheticCredentials, ApprovalsBroker(), scope)
        val controls = MissionControls("box", SESSION, connections, scope)
        runBlocking { chat.state.await { it.title != null } }
        val listed = row(1, title = "Mission").copy(sessionId = SESSION)
        compose.setContent {
            FactoryTheme {
                Box(Modifier.size(400.dp, 800.dp)) { MissionScreen(chat, listed, null, { null }, {}, {}, controls) }
            }
        }
        compose.onNodeWithText("Fix the build").assertIsDisplayed()
        chat.close()
    }
}
