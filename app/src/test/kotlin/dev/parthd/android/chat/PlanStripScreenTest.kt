package dev.parthd.android.chat

import dev.parthd.android.MachineId

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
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
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The plan strip beside a spec approval on a short phone. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w360dp-h640dp")
class PlanStripScreenTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val broker = ApprovalsBroker()
    private val daemons = DaemonHarness(broker)

    @After
    fun tearDown() {
        scope.cancel()
        daemons.close()
    }

    private val plan = (1..6).joinToString(",") { n ->
        """{"content":"Step $n of the plan","status":"${if (n == 1) "in_progress" else "pending"}"}"""
    }

    private fun openWithPlan(): Pair<ScriptedDaemon, ChatController> {
        val daemon = ScriptedDaemon(
            """[{"id":"a1","role":"assistant","content":[{"type":"tool_use","id":"t0","name":"TodoWrite","input":{"todos":[$plan]}}]},
                {"id":"r1","role":"tool","content":[{"type":"tool_result","toolUseId":"t0","content":"TODO List Updated","isError":false}]}]""",
            loadExtra = ""","isAgentLoopInProgress":true,"workingState":"waiting_for_tool_confirmation"""",
        )
        val connection = runBlocking { daemons.connect(daemon) }
        val chat = ChatController("box", SESSION, MutableStateFlow(mapOf(MachineId("box") to connection)), syntheticCredentials, broker, scope)
        runBlocking { chat.state.await { it.settings != null && it.plan != null } }
        compose.setContent { FactoryTheme { ChatScreen(chat, "Title", onBack = {}) } }
        compose.onNodeWithText("Step 1 of the plan").assertIsDisplayed()
        return daemon to chat
    }

    private fun stepsShown() = compose.onAllNodesWithText("Step 1 of the plan").fetchSemanticsNodes().size

    @Test
    fun aSpecApprovalKeepsItsButtonsOnAShortScreenWithThePlanOpen() {
        val (daemon, chat) = openWithPlan()
        compose.onNodeWithText("Step 1 of the plan").performClick()
        compose.onNodeWithText("Step 6 of the plan").assertIsDisplayed()

        daemon.request(
            "req-1",
            "daemon.request_permission",
            """{"sessionId":"$SESSION","toolUses":[{"toolUse":{"id":"t1","name":"ExitSpecMode","input":{}},"confirmationType":"exit_spec_mode",
                "details":{"type":"exit_spec_mode","plan":"## Plan\n\n${(1..40).joinToString("\\n") { "- line $it" }}"}}],
                "options":[{"label":"","value":"proceed_once"},{"label":"","value":"proceed_auto_run_medium"},{"label":"","value":"cancel"}]}""",
        )
        runBlocking { chat.state.await { it.pendingPermissions.isNotEmpty() } }
        compose.waitForIdle()
        assertEquals(0, stepsShown())
        compose.onNodeWithText("Approve Spec").assertIsDisplayed()
        compose.onNodeWithText("Keep iterating").assertIsDisplayed()
        compose.onNodeWithContentDescription("Stop agent").assertIsDisplayed()
        compose.onNodeWithText("Approve Spec").performClick()
        compose.onNodeWithText("Confirm").assertIsDisplayed()
        chat.close()
    }

    @Test
    fun anAskUserQuestionHidesThePlan() {
        val (daemon, chat) = openWithPlan()
        daemon.request(
            "req-2",
            "daemon.ask_user",
            """{"sessionId":"$SESSION","toolCallId":"tool-1","questions":[{"index":1,"topic":"Stack","question":"Which languages?","options":["Kotlin","Rust"],"multiSelect":false}]}""",
        )
        runBlocking { chat.state.await { it.pendingQuestions.isNotEmpty() } }
        compose.waitForIdle()
        assertEquals(0, stepsShown())
        compose.onNodeWithText("Which languages?").assertIsDisplayed()
        chat.close()
    }
}
