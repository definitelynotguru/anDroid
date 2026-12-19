package dev.parthd.android.chat

import dev.parthd.android.MachineId

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import dev.parthd.android.ui.theme.FactoryTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class OfflineComposerTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val broker = ApprovalsBroker()
    private val daemons = DaemonHarness(broker)

    @After
    fun tearDown() {
        scope.cancel()
        daemons.close()
    }

    @Test
    fun aLostConnectionDisablesTheChipsTheMeterAndStop() {
        val daemon = ScriptedDaemon("[]", loadExtra = ""","isAgentLoopInProgress":true,"workingState":"thinking"""")
        val connections = MutableStateFlow(mapOf(MachineId("box") to runBlocking { daemons.connect(daemon) }))
        val chat = ChatController("box", SESSION, connections, syntheticCredentials, broker, scope)
        runBlocking {
            chat.status.await { it == ChatStatus.Ready }
            chat.state.await { it.settings != null && it.working }
            chat.models.await { it.isNotEmpty() }
        }
        compose.setContent { FactoryTheme { ChatScreen(chat, "Title", onBack = {}) } }
        compose.waitForIdle()

        connections.value = emptyMap()
        runBlocking { chat.status.await { it == ChatStatus.Connecting } }
        compose.waitForIdle()

        compose.onNodeWithContentDescription("Stop agent").assertIsNotEnabled()
        compose.onNodeWithContentDescription("Model: Model One").assertIsNotEnabled()
        compose.onNodeWithContentDescription("Reasoning Level: High").assertIsNotEnabled()
        compose.onNodeWithContentDescription("Session settings:", substring = true).assertIsNotEnabled()
        chat.close()
    }

    @Test
    fun aModelSheetOpenWhenTheConnectionDropsCloses() {
        val daemon = ScriptedDaemon("[]")
        val connections = MutableStateFlow(mapOf(MachineId("box") to runBlocking { daemons.connect(daemon) }))
        val chat = ChatController("box", SESSION, connections, syntheticCredentials, broker, scope)
        runBlocking {
            chat.status.await { it == ChatStatus.Ready }
            chat.state.await { it.settings != null }
            chat.models.await { it.isNotEmpty() }
        }
        compose.setContent { FactoryTheme { ChatScreen(chat, "Title", onBack = {}) } }
        compose.waitForIdle()
        compose.onNodeWithContentDescription("Model: Model One").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Model Three").assertExists()

        connections.value = emptyMap()
        runBlocking { chat.status.await { it == ChatStatus.Connecting } }
        compose.waitForIdle()

        compose.onNodeWithText("Model Three").assertDoesNotExist()
        chat.close()
    }
}
