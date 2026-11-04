package dev.parthd.android.chat

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.performTextInput
import dev.parthd.android.ui.theme.FactoryTheme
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

@RunWith(RobolectricTestRunner::class)
class DraftRestoreTest {
    @get:Rule val compose = createComposeRule()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val broker = ApprovalsBroker()
    private val daemons = DaemonHarness(broker)

    @After
    fun tearDown() {
        scope.cancel()
        daemons.close()
    }

    @Test
    fun aComposerDraftComesBackWhenANewProcessRestoresTheChat() {
        val connections = MutableStateFlow(mapOf("box" to runBlocking { daemons.connect(ScriptedDaemon("[]")) }))
        var chat by mutableStateOf(ChatController("box", SESSION, connections, syntheticCredentials, broker, scope))
        val restoration = StateRestorationTester(compose)
        restoration.setContent { FactoryTheme { ChatScreen(chat, "Draft", onBack = {}) } }
        compose.waitUntil(5_000) { chat.status.value == ChatStatus.Ready }
        compose.onAllNodes(hasSetTextAction())[0].performTextInput("Half a thought")

        // A new process builds a new controller, so only the saved state can bring the draft back.
        chat = ChatController("box", SESSION, connections, syntheticCredentials, broker, scope)
        restoration.emulateSavedInstanceStateRestore()
        compose.waitUntil(5_000) { chat.status.value == ChatStatus.Ready }

        assertEquals(1, compose.onAllNodes(hasSetTextAction() and hasText("Half a thought")).fetchSemanticsNodes().size)
    }
}
