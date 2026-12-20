package dev.parthd.android.chat

import dev.parthd.android.MachineId

import androidx.activity.OnBackPressedDispatcher
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.pressKey
import dev.parthd.android.ui.components.LocalSurfaceFocus
import dev.parthd.android.ui.components.SurfaceFocus
import dev.parthd.android.ui.theme.FactoryTheme
import dev.parthd.protocol.AskUserAnswer
import dev.parthd.protocol.AskUserQuestion
import dev.parthd.protocol.AskUserRequest
import dev.parthd.protocol.ConfirmationDetails
import dev.parthd.protocol.ReadyStretch
import dev.parthd.protocol.PermissionAnswer
import dev.parthd.protocol.PermissionOption
import dev.parthd.protocol.PermissionRequest
import dev.parthd.protocol.ToolConfirmation
import dev.parthd.protocol.NonBlankString
import dev.parthd.protocol.ToolUse
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.util.concurrent.TimeUnit

private val options = listOf(
    PermissionOption(NonBlankString("Yes, allow"), NonBlankString("proceed_once")),
    PermissionOption(NonBlankString("Yes, and always allow"), NonBlankString("proceed_always")),
    PermissionOption(NonBlankString("No, cancel"), NonBlankString("cancel")),
)

private val permission = PermissionRequest(
    "s1",
    "r1",
    toolUses = listOf(execute("t1", "./gradlew test", summary = "Run the tests", impact = "medium", reason = "Runs project code")),
    options = options,
)

private val shield = permission.copy(
    toolUses = listOf(
        ToolConfirmation(
            ToolUse("t2", "Execute", input("command" to "git push")),
            ToolConfirmation.DROID_SHIELD,
            ConfirmationDetails(ToolConfirmation.DROID_SHIELD, command = NonBlankString("git push"), reason = NonBlankString("A secret is staged in .env")),
        ),
    ),
)

private val stack = AskUserQuestion(1, "Stack", "Which languages?", listOf("Kotlin", "Rust", "Go"), multiSelect = true)
private val color = AskUserQuestion(2, "Color", "Pick a color", listOf("Red", "Blue"))
private val name = AskUserQuestion(3, "Name", "What should it be called?", listOf("anDroid", "Droidroid"))

@RunWith(RobolectricTestRunner::class)
class ApprovalPromptsTest {
    @get:Rule val compose = createComposeRule()

    private val permissionAnswers = mutableListOf<PermissionAnswer>()
    private val askAnswers = mutableListOf<AskUserAnswer>()

    private fun showPermission(request: PermissionRequest = permission, total: Int = 1, online: Boolean = true) =
        compose.setContent { FactoryTheme { CompositionLocalProvider(LocalSurfaceFocus provides SurfaceFocus(autoFocusApprovals = true)) { PermissionPrompt(request, 1, total, online) { permissionAnswers += it } } } }

    private var cancels = 0

    private fun showQuestions(vararg questions: AskUserQuestion, online: Boolean = true) = compose.setContent {
        FactoryTheme { AskUserPrompt(AskUserRequest("s1", "q1", "tool-1", questions.toList()), online, onCancel = { cancels++ }) { askAnswers += it } }
    }

    private fun tap(text: String) = compose.onNodeWithText(text).performClick()

    @Test
    fun tappingAnOptionAnswersWithItsValueOnce() {
        showPermission()
        tap("Yes, and always allow")
        compose.onNodeWithText("No, cancel").assertIsNotEnabled()
        tap("No, cancel")
        assertEquals(listOf(PermissionAnswer("proceed_always")), permissionAnswers)
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun aHardwareKeyboardMovesTheHighlightAndEnterPicks() {
        showPermission()
        compose.onNode(isFocused()).performKeyInput {
            pressKey(Key.DirectionDown)
            pressKey(Key.DirectionDown)
            pressKey(Key.DirectionUp)
            pressKey(Key.Enter)
        }
        assertEquals(listOf(PermissionAnswer("proceed_always")), permissionAnswers)
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun enterOnAFocusedOptionRowSelectsThatOptionInsteadOfTheFirst() {
        showPermission()
        val cancel = compose.onNodeWithText("No, cancel")
        cancel.performSemanticsAction(SemanticsActions.RequestFocus)
        cancel.assertIsFocused()
        cancel.performKeyInput { pressKey(Key.Enter) }
        assertEquals(listOf(PermissionAnswer("cancel")), permissionAnswers)
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun aQuickSecondEnterDoesNotAnswerTwice() {
        showPermission()
        compose.onNode(isFocused()).performKeyInput {
            pressKey(Key.Enter)
            pressKey(Key.Enter)
        }
        assertEquals(listOf(PermissionAnswer("proceed_once")), permissionAnswers)
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun theNextRequestStartsAtTheFirstOptionEvenWithTheSameOptions() {
        var request by mutableStateOf(permission)
        compose.setContent { FactoryTheme { CompositionLocalProvider(LocalSurfaceFocus provides SurfaceFocus(autoFocusApprovals = true)) { PermissionPrompt(request, 1, 2, online = true) { permissionAnswers += it } } } }
        compose.onNode(isFocused()).performKeyInput {
            pressKey(Key.DirectionDown)
            pressKey(Key.DirectionDown)
            pressKey(Key.Enter)
        }
        request = permission.copy(requestId = "r2")
        compose.waitForIdle()
        compose.onNode(isFocused()).performKeyInput { pressKey(Key.Enter) }
        assertEquals(listOf(PermissionAnswer("cancel"), PermissionAnswer("proceed_once")), permissionAnswers)
    }

    @Test
    fun aLoneEditOptionStillExplainsWhyOnlyCancelIsLeft() {
        showPermission(permission.copy(options = listOf(PermissionOption(NonBlankString("Edit plan"), NonBlankString("proceed_edit")))))
        compose.onNodeWithText("Cancel").assertIsDisplayed()
        compose.onNodeWithText("Editing the plan is only available on desktop.").assertIsDisplayed()
    }

    @Test
    fun theRowShowsTheSummaryRiskAndCommandAndExpandsToTheReason() {
        showPermission()
        compose.onNodeWithText("Run the tests").assertIsDisplayed()
        compose.onNodeWithText("Medium Risk • ./gradlew", substring = true).assertIsDisplayed()
        compose.onNodeWithText("Runs project code").assertDoesNotExist()
        tap("Run the tests")
        compose.onNodeWithText("Runs project code").assertIsDisplayed()
    }

    @Test
    fun theQueueCounterShowsOnlyWithTwoOrMoreRequests() {
        showPermission(total = 1)
        compose.onNodeWithText("Approval", substring = true).assertDoesNotExist()
    }

    @Test
    fun theQueueCounterNamesThePositionAndTotal() {
        showPermission(total = 2)
        compose.onNodeWithText("Approval 1 of 2").assertIsDisplayed()
    }

    @Test
    fun droidShieldShowsItsTitleAndTogglesTheReason() {
        showPermission(shield)
        compose.onNodeWithText("Droid-Shield approval required").assertIsDisplayed()
        compose.onNodeWithText("A secret is staged in .env").assertDoesNotExist()
        tap("Show Droid-Shield details")
        compose.onNodeWithText("A secret is staged in .env").assertIsDisplayed()
        tap("Hide Droid-Shield details")
        compose.onNodeWithText("A secret is staged in .env").assertDoesNotExist()
    }

    @Test
    fun offlineDisablesThePermissionRows() {
        showPermission(online = false)
        compose.onNodeWithText("Offline. Reconnect to answer.").assertIsDisplayed()
        compose.onNodeWithText("Yes, allow").assertIsNotEnabled()
        tap("Yes, allow")
        assertEquals(emptyList<PermissionAnswer>(), permissionAnswers)
    }

    @Test
    fun offlineDisablesTheQuestionRows() {
        showQuestions(color, online = false)
        compose.onNodeWithText("Offline. Reconnect to answer.").assertIsDisplayed()
        compose.onNodeWithText("Red").assertIsNotEnabled()
        compose.onNodeWithText("Cancel").assertIsNotEnabled()
    }

    @Test
    fun aSinglePickAdvancesThenTheLastOneSubmits() {
        showQuestions(color, name)
        compose.onNodeWithText("Next question").assertIsNotEnabled()
        tap("Red")
        compose.onNodeWithText("What should it be called?").assertIsDisplayed()
        compose.onNodeWithText("Submit").assertIsNotEnabled()
        assertEquals(emptyList<AskUserAnswer>(), askAnswers)
        tap("Droidroid")
        assertEquals(
            listOf(AskUserAnswer(listOf(AskUserAnswer.Answer(2, "Pick a color", "Red"), AskUserAnswer.Answer(3, "What should it be called?", "Droidroid")))),
            askAnswers,
        )
    }

    @Test
    fun multiSelectSaysNextQuestionThenSubmitAndJoinsTheParts() {
        showQuestions(stack, color)
        compose.onNodeWithText("Select all that apply").assertIsDisplayed()
        compose.onNodeWithText("Next question").assertIsNotEnabled()
        tap("Color")
        tap("Red")
        compose.onNodeWithText("Which languages?").assertIsDisplayed()
        compose.onNodeWithText("Submit").assertIsNotEnabled()
        tap("Go")
        tap("Kotlin")
        compose.onNode(hasSetTextAction()).performTextInput("  Zig ")
        tap("Submit")
        assertEquals(
            listOf(AskUserAnswer(listOf(AskUserAnswer.Answer(1, "Which languages?", "Kotlin, Go, Zig"), AskUserAnswer.Answer(2, "Pick a color", "Red")))),
            askAnswers,
        )
    }

    @Test
    fun switchingTabsKeepsEachQuestionsDraft() {
        showQuestions(stack, color)
        tap("Rust")
        tap("Color")
        compose.onNodeWithText("Pick a color").assertIsDisplayed()
        compose.onNode(hasSetTextAction()).performTextInput("Teal")
        tap("Stack")
        compose.onNodeWithText("Next question").assertIsEnabled()
        tap("Color")
        compose.onNodeWithText("Teal").assertIsDisplayed()
        tap("Next question")
        compose.onNodeWithText("Which languages?").assertIsDisplayed()
        tap("Submit")
        assertEquals(
            listOf(AskUserAnswer(listOf(AskUserAnswer.Answer(1, "Which languages?", "Rust"), AskUserAnswer.Answer(2, "Pick a color", "Teal")))),
            askAnswers,
        )
    }

    @Test
    fun theSameRequestComesBackWithItsPicksButANewOneStartsFresh() {
        val first = AskUserRequest("s1", "q1", "tool-1", listOf(color, name))
        var request by mutableStateOf(first)
        var shown by mutableStateOf(true)
        compose.setContent {
            FactoryTheme {
                val holder = rememberSaveableStateHolder()
                if (shown) {
                    holder.SaveableStateProvider("chat") { AskUserPrompt(request, online = true, onCancel = {}) { askAnswers += it } }
                }
            }
        }
        tap("Red")
        compose.onNodeWithText("What should it be called?").assertIsDisplayed()
        shown = false
        compose.waitForIdle()
        shown = true
        compose.waitForIdle()
        compose.onNodeWithText("What should it be called?").assertIsDisplayed()
        shown = false
        compose.waitForIdle()
        request = first.copy(requestId = "q2", toolCallId = "tool-2")
        shown = true
        compose.waitForIdle()
        compose.onNodeWithText("Pick a color").assertIsDisplayed()
        tap("Blue")
        tap("anDroid")
        assertEquals(
            listOf(AskUserAnswer(listOf(AskUserAnswer.Answer(2, "Pick a color", "Blue"), AskUserAnswer.Answer(3, "What should it be called?", "anDroid")))),
            askAnswers,
        )
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun aCoveredAskUserPromptIgnoresFocusEnterAndClicks() {
        var covering by mutableStateOf(false)
        compose.setContent {
            FactoryTheme {
                CompositionLocalProvider(LocalSurfaceFocus provides SurfaceFocus(covered = covering, autoFocusApprovals = false)) {
                    AskUserPrompt(AskUserRequest("s1", "q1", "tool-1", listOf(stack)), online = true, onCancel = { cancels++ }) { askAnswers += it }
                }
            }
        }
        tap("Kotlin")
        val submit = compose.onNodeWithText("Submit")
        submit.performSemanticsAction(SemanticsActions.RequestFocus)
        submit.assertIsFocused()

        covering = true
        compose.waitForIdle()
        submit.performKeyInput { pressKey(Key.Enter) }
        submit.performKeyInput { pressKey(Key.Spacebar) }
        submit.performClick()
        val cancel = compose.onNodeWithText("Cancel")
        cancel.performSemanticsAction(SemanticsActions.RequestFocus)
        cancel.assertIsNotFocused()
        cancel.performClick()
        val rust = compose.onNodeWithText("Rust")
        rust.performSemanticsAction(SemanticsActions.RequestFocus)
        rust.assertIsNotFocused()
        rust.performClick()
        compose.waitForIdle()
        assertEquals(0, cancels)
        assertEquals(emptyList<AskUserAnswer>(), askAnswers)

        covering = false
        compose.waitForIdle()
        submit.performClick()
        assertEquals(listOf(AskUserAnswer(listOf(AskUserAnswer.Answer(1, "Which languages?", "Kotlin")))), askAnswers)
    }

    @Test
    fun cancelAsksInsteadOfSending() {
        showQuestions(stack, color)
        tap("Cancel")
        assertEquals(1, cancels)
        assertEquals(emptyList<AskUserAnswer>(), askAnswers)
        compose.onNodeWithText("Which languages?").assertIsDisplayed()
    }

    @Test
    fun cancelOpensTheExitDialogAndSendsNothing() = inChat { daemon, _ ->
        tap("Cancel")
        compose.onNodeWithText("Exit AskUser?").assertIsDisplayed()
        compose.onNodeWithText("What would you like to do?").assertIsDisplayed()
        compose.onNodeWithText("Cancel (Stay)").assertIsDisplayed()
        compose.onNodeWithText("Abort Message").assertIsDisplayed()
        assertNull(daemon.responses.poll(QUIET_MS, TimeUnit.MILLISECONDS))
    }

    @Test
    fun stayKeepsTheQuestionAndItsPicks() = inChat { daemon, _ ->
        tap("Rust")
        tap("Cancel")
        tap("Cancel (Stay)")
        compose.onNodeWithText("Exit AskUser?").assertDoesNotExist()
        compose.onNodeWithText("Which languages?").assertIsDisplayed()
        assertNull(daemon.responses.poll(QUIET_MS, TimeUnit.MILLISECONDS))
        tap("Submit")
        val result = answerTo(daemon)
        assertEquals("false", result.getValue("cancelled").jsonPrimitive.content)
        assertEquals("Rust", result.getValue("answers").jsonArray.single().jsonObject.getValue("answer").jsonPrimitive.content)
    }

    @Test
    fun abortSendsTheCancelledAnswer() = inChat { daemon, controller ->
        tap("Cancel")
        tap("Abort Message")
        val result = answerTo(daemon)
        assertEquals("true", result.getValue("cancelled").jsonPrimitive.content)
        assertEquals(0, result.getValue("answers").jsonArray.size)
        compose.waitUntil(WAIT_MS) { controller.state.value.pendingQuestions.isEmpty() }
        compose.onNodeWithText("Exit AskUser?").assertDoesNotExist()
        assertNull(daemon.responses.poll(QUIET_MS, TimeUnit.MILLISECONDS))
    }

    @Test
    fun backClosesOnlyTheDialog() = inChat { daemon, _ ->
        tap("Cancel")
        compose.onNodeWithText("Exit AskUser?").assertIsDisplayed()
        compose.runOnUiThread { back!!.onBackPressed() }
        compose.onNodeWithText("Exit AskUser?").assertDoesNotExist()
        compose.onNodeWithText("Which languages?").assertIsDisplayed()
        assertNull(daemon.responses.poll(QUIET_MS, TimeUnit.MILLISECONDS))
    }

    @Test
    fun goingOfflineClosesTheDialogAndReconnectingLeavesItClosed() = inChat { daemon, controller ->
        tap("Cancel")
        val connection = connections.value.getValue(MachineId("box"))
        connections.value = emptyMap()
        compose.waitUntil(WAIT_MS) { controller.status.value != ChatStatus.Ready }
        compose.onNodeWithText("Exit AskUser?").assertDoesNotExist()
        compose.onNodeWithText("Offline. Reconnect to answer.").assertIsDisplayed()
        connections.value = mapOf(MachineId("box") to connection)
        compose.waitUntil(WAIT_MS) { controller.status.value == ChatStatus.Ready }
        compose.onNodeWithText("Exit AskUser?").assertDoesNotExist()
        compose.onNodeWithText("Cancel").assertIsEnabled()
        assertNull(daemon.responses.poll(QUIET_MS, TimeUnit.MILLISECONDS))
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val connections = MutableStateFlow<Map<MachineId, ReadyStretch>>(emptyMap())
    private var back: OnBackPressedDispatcher? = null

    @After
    fun tearDown() = scope.cancel()

    /** The real chat screen with one multi-select question pending from its own session. */
    private fun inChat(block: (ScriptedDaemon, ChatController) -> Unit) {
        val broker = ApprovalsBroker()
        DaemonHarness(broker).use { daemons ->
            val daemon = ScriptedDaemon("[]")
            connections.value = mapOf(MachineId("box") to runBlocking { daemons.connect(daemon) })
            val controller = ChatController("box", SESSION, connections, syntheticCredentials, broker, scope)
            runBlocking { controller.status.await { it == ChatStatus.Ready } }
            compose.setContent {
                back = LocalOnBackPressedDispatcherOwner.current?.onBackPressedDispatcher
                FactoryTheme { ChatScreen(controller, "Title", onBack = {}) }
            }
            daemon.request(
                "ask-1",
                "daemon.ask_user",
                """{"sessionId":"$SESSION","toolCallId":"tool-1","questions":[{"index":1,"topic":"Stack","question":"Which languages?","options":["Kotlin","Rust","Go"],"multiSelect":true}]}""",
            )
            compose.waitUntil(WAIT_MS) { controller.state.value.pendingQuestions.isNotEmpty() }
            block(daemon, controller)
            controller.close()
        }
    }

    private fun answerTo(daemon: ScriptedDaemon): JsonObject {
        val response = daemon.responses.poll(WAIT_MS, TimeUnit.MILLISECONDS) ?: error("the daemon got no answer")
        assertEquals("ask-1", response.getValue("id").jsonPrimitive.content)
        return response.getValue("result").jsonObject
    }

    private companion object {
        const val WAIT_MS = 5_000L
        const val QUIET_MS = 300L
    }
}
