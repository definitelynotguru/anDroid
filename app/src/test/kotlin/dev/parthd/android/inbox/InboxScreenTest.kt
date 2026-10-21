package dev.parthd.android.inbox

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import dev.parthd.android.chat.PendingRequest
import dev.parthd.android.chat.execute
import dev.parthd.android.ui.theme.FactoryTheme
import dev.parthd.protocol.AskUserAnswer
import dev.parthd.protocol.AskUserQuestion
import dev.parthd.protocol.AskUserRequest
import dev.parthd.protocol.PermissionAnswer
import dev.parthd.protocol.PermissionOption
import dev.parthd.protocol.PermissionRequest
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class InboxScreenTest {
    @get:Rule val compose = createComposeRule()

    private val permission = PendingRequest.Permission(
        "cachyos",
        PermissionRequest(
            "s1",
            "r1",
            toolUses = listOf(execute("t1", "rm -rf build", summary = "Clean the build")),
            options = listOf(PermissionOption("Yes, allow", "proceed_once"), PermissionOption("No, cancel", "cancel")),
        ),
    )
    private val question = PendingRequest.Question(
        "aevum",
        AskUserRequest("s2", "q1", "tool-1", listOf(AskUserQuestion(1, "Color", "Pick a color", listOf("Red", "Blue")))),
    )

    private val permissionAnswers = mutableListOf<Pair<String, PermissionAnswer>>()
    private val questionAnswers = mutableListOf<Pair<String, AskUserAnswer>>()
    private val opened = mutableListOf<String>()

    private var shown by mutableStateOf<List<PendingRequest>>(emptyList())
    private var reachable by mutableStateOf(setOf("cachyos", "aevum"))
    private var titles = mapOf("s1" to "Fix the flaky build", "s2" to "Pick a theme")
    private var names = mapOf("cachyos" to "CachyOS desktop", "aevum" to "Aevum")

    private fun show(pending: List<PendingRequest>, online: Set<String> = setOf("cachyos", "aevum")) {
        shown = pending
        reachable = online
        compose.setContent {
            FactoryTheme {
                InboxScreen(
                    pending = shown,
                    titleOf = { titles[it.sessionId] },
                    machineNameOf = { names[it] },
                    online = { it in reachable },
                    onBack = {},
                    onOpen = { opened += it.sessionId },
                    onAnswerPermission = { request, answer -> permissionAnswers += request.requestId to answer },
                    onAnswerQuestion = { request, answer -> questionAnswers += request.requestId to answer },
                )
            }
        }
    }

    @Test
    fun anOfflineQuestionCannotBeAnswered() {
        show(listOf(question), online = emptySet())
        compose.onNodeWithText("Blue").performClick()
        assertEquals(emptyList<Pair<String, AskUserAnswer>>(), questionAnswers)
    }

    @Test
    fun aQuestionAnsweredElsewhereClosesItsExitSheetForGood() {
        show(listOf(question))
        compose.onNodeWithText("Cancel").performClick()
        compose.onNodeWithText("Abort Message").assertIsDisplayed()

        shown = emptyList()
        compose.waitForIdle()
        assertEquals(0, compose.onAllNodesWithText("Abort Message").fetchSemanticsNodes().size)

        // The same ids again must not reopen the sheet without a Cancel tap.
        shown = listOf(question)
        compose.waitForIdle()
        assertEquals(0, compose.onAllNodesWithText("Abort Message").fetchSemanticsNodes().size)
        assertEquals(emptyList<Pair<String, AskUserAnswer>>(), questionAnswers)
    }

    @Test
    fun aMachineGoingOfflineClosesTheExitSheetAndSendsNothing() {
        show(listOf(question))
        compose.onNodeWithText("Cancel").performClick()
        reachable = emptySet()
        compose.waitForIdle()
        assertEquals(0, compose.onAllNodesWithText("Abort Message").fetchSemanticsNodes().size)
        reachable = setOf("aevum")
        compose.waitForIdle()
        assertEquals(0, compose.onAllNodesWithText("Abort Message").fetchSemanticsNodes().size)
        assertEquals(emptyList<Pair<String, AskUserAnswer>>(), questionAnswers)
    }

    @Test
    fun anUnknownSessionReadsGeneratingTitleAndAnUnknownMachineShowsNoName() {
        titles = emptyMap()
        names = emptyMap()
        show(listOf(permission))
        compose.onNodeWithText("Generating title...").assertIsDisplayed()
        assertEquals(0, compose.onAllNodesWithText("CachyOS desktop").fetchSemanticsNodes().size)
        compose.onNodeWithText("Yes, allow").assertIsDisplayed()
    }

    @Test
    fun requestsKeepArrivalOrderAndTheSameIdOnTwoMachinesShowsTwice() {
        val onAevum = PendingRequest.Permission("aevum", permission.request.copy(sessionId = "s2"))
        show(listOf(permission, onAevum))
        val rows = compose.onAllNodesWithText("Open session").fetchSemanticsNodes()
        assertEquals(2, rows.size)
        compose.onAllNodesWithText("Open session")[1].performClick()
        assertEquals(listOf("s2"), opened)
    }

    @Test
    fun everyRequestShowsUnderItsSessionAndMachineAndAPermissionAnswersInPlace() {
        show(listOf(permission, question))
        compose.onNodeWithText("Fix the flaky build").assertIsDisplayed()
        compose.onNodeWithText("CachyOS desktop").assertIsDisplayed()
        compose.onNodeWithText("Pick a theme").assertIsDisplayed()
        compose.onNodeWithText("Aevum").assertIsDisplayed()

        compose.onNodeWithText("Yes, allow").performClick()
        assertEquals(listOf("r1" to PermissionAnswer("proceed_once")), permissionAnswers)
    }

    @Test
    fun aQuestionAnswersInPlace() {
        show(listOf(question))
        compose.onNodeWithText("Blue").performClick()
        assertEquals(listOf("q1" to AskUserAnswer(listOf(AskUserAnswer.Answer(1, "Pick a color", "Blue")))), questionAnswers)
    }

    @Test
    fun openSessionOpensThatRequestsSession() {
        show(listOf(permission, question))
        compose.onAllNodesWithText("Open session")[1].performClick()
        assertEquals(listOf("s2"), opened)
    }

    @Test
    fun cancellingAQuestionAsksFirstAndAbortSendsTheCancelledAnswer() {
        show(listOf(question))
        compose.onNodeWithText("Cancel").performClick()
        assertEquals(emptyList<Pair<String, AskUserAnswer>>(), questionAnswers)
        compose.onNodeWithText("Abort Message").performClick()
        assertEquals(listOf("q1" to AskUserAnswer(emptyList(), cancelled = true)), questionAnswers)
    }

    @Test
    fun aRequestOnAnOfflineMachineCannotBeAnswered() {
        show(listOf(permission), online = emptySet())
        compose.onNodeWithText("Yes, allow").performClick()
        assertEquals(emptyList<Pair<String, PermissionAnswer>>(), permissionAnswers)
    }

    @Test
    fun anEmptyInboxSaysNothingNeedsYou() {
        show(emptyList())
        compose.onNodeWithText("Nothing needs you").assertIsDisplayed()
    }
}
