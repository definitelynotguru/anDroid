package dev.parthd.android.chat

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.pressKey
import dev.parthd.android.ui.theme.FactoryTheme
import dev.parthd.protocol.AskUserAnswer
import dev.parthd.protocol.AskUserQuestion
import dev.parthd.protocol.AskUserRequest
import dev.parthd.protocol.ConfirmationDetails
import dev.parthd.protocol.PermissionAnswer
import dev.parthd.protocol.PermissionOption
import dev.parthd.protocol.PermissionRequest
import dev.parthd.protocol.ToolConfirmation
import dev.parthd.protocol.ToolUse
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

private val options = listOf(
    PermissionOption("Yes, allow", "proceed_once"),
    PermissionOption("Yes, and always allow", "proceed_always"),
    PermissionOption("No, cancel", "cancel"),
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
            ConfirmationDetails(ToolConfirmation.DROID_SHIELD, command = "git push", reason = "A secret is staged in .env"),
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
        compose.setContent { FactoryTheme { PermissionPrompt(request, 1, total, online) { permissionAnswers += it } } }

    private fun showQuestions(vararg questions: AskUserQuestion, online: Boolean = true) =
        compose.setContent { FactoryTheme { AskUserPrompt(AskUserRequest("s1", "q1", "tool-1", questions.toList()), online) { askAnswers += it } } }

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
        compose.setContent { FactoryTheme { PermissionPrompt(request, 1, 2, online = true) { permissionAnswers += it } } }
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
        showPermission(permission.copy(options = listOf(PermissionOption("Edit plan", "proceed_edit"))))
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
    fun cancelSendsTheCancelledAnswer() {
        showQuestions(stack, color)
        tap("Cancel")
        assertEquals(listOf(AskUserAnswer(emptyList(), cancelled = true)), askAnswers)
        compose.onNodeWithText("Next question").assertIsNotEnabled()
    }
}
