package dev.parthd.android.chat

import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import dev.parthd.android.ui.theme.FactoryTheme
import dev.parthd.protocol.ConfirmationDetails
import dev.parthd.protocol.PermissionAnswer
import dev.parthd.protocol.PermissionOption
import dev.parthd.protocol.PermissionRequest
import dev.parthd.protocol.ScriptCall
import dev.parthd.protocol.ToolConfirmation
import dev.parthd.protocol.ToolUse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Desktop's spec review bar, from Factory Desktop 0.191.0's `spec-review-approval-bar`. */
@RunWith(RobolectricTestRunner::class)
class SpecApprovalTest {
    @get:Rule val compose = createComposeRule()

    private val answers = mutableListOf<PermissionAnswer>()

    private fun spec(vararg values: String) =
        missionRequest("ExitSpecMode", ConfirmationDetails("exit_spec_mode", plan = "## Plan"), options = values.map { PermissionOption("", it) })

    private fun show(request: PermissionRequest) = compose.setContent { FactoryTheme { PermissionPrompt(request, 1, 1, online = true) { answers += it } } }

    private fun tap(text: String) = compose.onNodeWithText(text).performClick()

    @Test
    fun choicesFollowWhatTheDaemonOffersInDesktopsOrder() {
        val all = spec("cancel", "proceed_auto_run_high", "proceed_once", "proceed_edit", "proceed_auto_run_low", "proceed_auto_run_medium")
        assertEquals(SpecAutonomy.entries, specChoices(all))
        // Without Medium offered, desktop falls back to the first level, Off, not the highest left.
        val capped = specChoices(spec("proceed_once", "proceed_auto_run_low", "cancel"))
        assertEquals(listOf(SpecAutonomy.Off, SpecAutonomy.Low), capped)
        assertEquals(SpecAutonomy.Off, defaultSpecChoice(capped!!))
        assertEquals(SpecAutonomy.Medium, defaultSpecChoice(SpecAutonomy.entries))
    }

    @Test
    fun otherRequestsAndSpecsWithoutAnApproveValueKeepTheNumberedList() {
        assertNull(specChoices(missionRequest("ProposeMission", ConfirmationDetails("propose_mission"))))
        assertNull(specChoices(spec("proceed_edit", "cancel")))
    }

    @Test
    fun aSpecInsideAScriptStillGetsTheBar() {
        val script = ToolConfirmation(
            ToolUse("t1", "Script"),
            ToolConfirmation.SCRIPT,
            ConfirmationDetails(
                ToolConfirmation.SCRIPT,
                calls = listOf(ScriptCall("ExitSpecMode", input("plan" to "## Plan"), ConfirmationDetails("exit_spec_mode", plan = "## Plan"))),
            ),
        )
        val request = PermissionRequest("s1", "r1", listOf(script), listOf(PermissionOption("", "proceed_once"), PermissionOption("", "cancel")))
        assertEquals(listOf(SpecAutonomy.Off), specChoices(request))
    }

    @Test
    fun approvingConfirmsAtMediumByDefault() {
        show(spec("proceed_once", "proceed_auto_run_low", "proceed_auto_run_medium", "proceed_auto_run_high", "cancel"))
        tap("Approve Spec")
        compose.onNodeWithText("Proceed with Spec").assertExists()
        compose.onNodeWithText("Auto (Medium)").assertIsSelected()
        tap("Confirm")
        assertEquals(listOf(PermissionAnswer("proceed_auto_run_medium")), answers)
    }

    @Test
    fun pickingAutoOffApprovesForOneStepAtATime() {
        show(spec("proceed_once", "proceed_auto_run_medium", "cancel"))
        tap("Approve Spec")
        tap("Auto (Off)")
        tap("Confirm")
        assertEquals(listOf(PermissionAnswer("proceed_once")), answers)
    }

    @Test
    fun keepIteratingSendsCancel() {
        show(spec("proceed_once", "proceed_auto_run_medium", "cancel"))
        tap("Keep iterating")
        assertEquals(listOf(PermissionAnswer("cancel")), answers)
    }

    @Test
    fun cancelGoesBackToTheBarWithoutAnswering() {
        show(spec("proceed_once", "proceed_auto_run_medium", "cancel"))
        tap("Approve Spec")
        tap("Cancel")
        compose.onNodeWithText("Keep iterating").assertExists()
        assertEquals(emptyList<PermissionAnswer>(), answers)
        assertEquals(0, compose.onAllNodesWithText("Confirm").fetchSemanticsNodes().size)
    }

    @Test
    fun aSecondConfirmTapDoesNotAnswerTwice() {
        show(spec("proceed_once", "cancel"))
        tap("Approve Spec")
        tap("Confirm")
        tap("Confirm")
        assertEquals(listOf(PermissionAnswer("proceed_once")), answers)
    }
}
