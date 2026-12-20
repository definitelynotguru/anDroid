package dev.parthd.android.chat

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.unit.dp
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import dev.parthd.android.ui.theme.FactoryTheme
import dev.parthd.protocol.ConfirmationDetails
import dev.parthd.protocol.PermissionAnswer
import dev.parthd.protocol.PermissionOption
import dev.parthd.protocol.PermissionRequest
import dev.parthd.protocol.ScriptCall
import dev.parthd.protocol.ToolConfirmation
import dev.parthd.protocol.NonBlankString
import dev.parthd.protocol.ToolUse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Desktop's spec review bar, from Factory Desktop 0.202.0's `spec-review-approval-bar`. */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w411dp-h891dp")
class SpecApprovalTest {
    @get:Rule val compose = createComposeRule()

    private val answers = mutableListOf<PermissionAnswer>()

    /** The options droid 0.245.0 builds for a spec review at High autonomy, in its order. */
    private val droid0245 = arrayOf(
        "proceed_once", "proceed_auto_run_low", "proceed_auto_run_medium", "proceed_auto_run_high",
        "proceed_new_session", "proceed_new_session_low", "proceed_new_session_medium", "proceed_new_session_high", "cancel",
    )

    private fun spec(vararg values: String, handoff: Boolean = false, savings: Double? = null) = missionRequest(
        "ExitSpecMode",
        ConfirmationDetails("exit_spec_mode", plan = NonBlankString("## Plan"), supportsClientStartedHandoff = handoff.takeIf { it }, contextSavingsPercent = savings),
        options = values.map { PermissionOption(null, NonBlankString(it)) },
    )

    private fun show(request: PermissionRequest, newChat: Boolean = false) =
        compose.setContent { FactoryTheme { PermissionPrompt(request, 1, 1, online = true, newChatAllowed = newChat) { answers += it } } }

    /** The choices scroll inside the bar, so a row can sit below its visible part, as on a short phone. */
    private fun tap(text: String) {
        val node = compose.onNodeWithText(text)
        // Buttons outside the scrolling choices have no scroll parent to move.
        runCatching { node.performScrollTo() }
        node.performClick()
    }

    @Test
    fun choicesFollowWhatTheDaemonOffersInDesktopsOrder() {
        val all = specOffer(spec("cancel", "proceed_auto_run_high", "proceed_once", "proceed_edit", "proceed_auto_run_low", "proceed_auto_run_medium"), newChatAllowed = true)!!
        assertEquals(SpecAutonomy.entries, all.thisChat)
        assertEquals(emptyList<SpecAutonomy>(), all.newChat)
        // Without Medium offered, desktop falls back to the first level, Off, not the highest left.
        val capped = specOffer(spec("proceed_once", "proceed_auto_run_low", "cancel"), newChatAllowed = false)!!.thisChat
        assertEquals(listOf(SpecAutonomy.Off, SpecAutonomy.Low), capped)
        assertEquals(SpecAutonomy.Off, defaultSpecChoice(capped))
        assertEquals(SpecAutonomy.Medium, defaultSpecChoice(SpecAutonomy.entries))
    }

    @Test
    fun aNewChatNeedsTheDaemonsHandoffFlagAndAScreenThatCanOpenIt() {
        assertEquals(SpecAutonomy.entries, specOffer(spec(*droid0245, handoff = true), newChatAllowed = true)!!.newChat)
        assertEquals(emptyList<SpecAutonomy>(), specOffer(spec(*droid0245, handoff = false), newChatAllowed = true)!!.newChat)
        assertEquals(emptyList<SpecAutonomy>(), specOffer(spec(*droid0245, handoff = true), newChatAllowed = false)!!.newChat)
        assertEquals(37, specOffer(spec(*droid0245, handoff = true, savings = 36.6), newChatAllowed = true)!!.contextSavingsPercent)
    }

    @Test
    fun otherRequestsAndSpecsWithoutAnApproveValueKeepTheNumberedList() {
        assertNull(specOffer(missionRequest("ProposeMission", ConfirmationDetails("propose_mission")), newChatAllowed = true))
        assertNull(specOffer(spec("proceed_edit", "cancel"), newChatAllowed = true))
    }

    @Test
    fun aSpecInsideAScriptStillGetsTheBar() {
        val script = ToolConfirmation(
            ToolUse("t1", "Script"),
            ToolConfirmation.SCRIPT,
            ConfirmationDetails(
                ToolConfirmation.SCRIPT,
                calls = listOf(ScriptCall(NonBlankString("ExitSpecMode"), input("plan" to "## Plan"), ConfirmationDetails("exit_spec_mode", plan = NonBlankString("## Plan")))),
            ),
        )
        val request = PermissionRequest("s1", "r1", listOf(script), listOf(PermissionOption(null, NonBlankString("proceed_once")), PermissionOption(null, NonBlankString("cancel"))))
        assertEquals(listOf(SpecAutonomy.Off), specOffer(request, newChatAllowed = false)?.thisChat)
    }

    @Test
    fun approvingConfirmsAtMediumByDefault() {
        show(spec("proceed_once", "proceed_auto_run_low", "proceed_auto_run_medium", "proceed_auto_run_high", "cancel"))
        tap("Approve Spec")
        compose.onNodeWithText("Proceed with Spec").assertExists()
        compose.onNodeWithText("Auto (Medium)").assertIsSelected()
        assertEquals(0, compose.onAllNodesWithText("Continue in").fetchSemanticsNodes().size)
        tap("Confirm")
        assertEquals(listOf(PermissionAnswer("proceed_auto_run_medium")), answers)
    }

    @Test
    fun aNewChatSendsItsOwnValueAndAsksToStartTheSessionItself() {
        show(spec(*droid0245, handoff = true, savings = 42.0), newChat = true)
        tap("Approve Spec")
        compose.onNodeWithText("This chat").assertIsSelected()
        compose.onNodeWithText("Start fresh with only the approved spec (42% context savings)").assertExists()
        tap("New chat")
        compose.onNodeWithText("Proceed with Spec in a new chat").assertExists()
        compose.onNodeWithText("Auto (Medium)").assertIsSelected()
        tap("Auto (High)")
        tap("Confirm")
        assertEquals(listOf(PermissionAnswer("proceed_new_session_high", clientStartsHandoffSession = true)), answers)
    }

    @Test
    fun aLevelTheNewChatLacksFallsBackAndComesBackWithThisChat() {
        show(spec("proceed_once", "proceed_auto_run_low", "proceed_auto_run_high", "proceed_new_session", "cancel", handoff = true), newChat = true)
        tap("Approve Spec")
        tap("Auto (High)")
        tap("New chat")
        compose.onNodeWithText("Auto (Off)").assertIsSelected()
        assertEquals(0, compose.onAllNodesWithText("Auto (High)").fetchSemanticsNodes().size)
        tap("This chat")
        compose.onNodeWithText("Auto (High)").assertIsSelected()
        tap("Confirm")
        assertEquals(listOf(PermissionAnswer("proceed_auto_run_high")), answers)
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

    @Test
    fun offlineTheBarSendsNothing() {
        compose.setContent { FactoryTheme { PermissionPrompt(spec("proceed_once", "cancel"), 1, 1, online = false) { answers += it } } }
        tap("Approve Spec")
        tap("Keep iterating")
        assertEquals(0, compose.onAllNodesWithText("Proceed with Spec").fetchSemanticsNodes().size)
        assertEquals(emptyList<PermissionAnswer>(), answers)
    }

    @Test
    fun anOpenApprovalKeepsItsPlaceAndLevelAcrossRecreation() {
        val restoration = StateRestorationTester(compose)
        restoration.setContent {
            FactoryTheme { PermissionPrompt(spec(*droid0245, handoff = true), 1, 1, online = true, newChatAllowed = true) { answers += it } }
        }
        tap("Approve Spec")
        tap("New chat")
        tap("Auto (High)")

        restoration.emulateSavedInstanceStateRestore()

        compose.onNodeWithText("Proceed with Spec in a new chat").assertExists()
        compose.onNodeWithText("Auto (High)").assertIsSelected()
        tap("Confirm")
        assertEquals(listOf(PermissionAnswer("proceed_new_session_high", clientStartsHandoffSession = true)), answers)
    }

    @Test
    fun aSpecWithoutApproveValuesShowsTheNumberedListAndAnswersOnce() {
        show(spec("proceed_edit", "proceed_always", "cancel"))
        assertEquals(0, compose.onAllNodesWithText("Approve Spec").fetchSemanticsNodes().size)
        tap("Proceed always")
        tap("Cancel")
        assertEquals(listOf(PermissionAnswer("proceed_always")), answers)
    }

    @Test
    fun approvingTargetAndAutonomySurviveTogglingHeightAcrossPinnedThreshold() {
        val request = spec(*droid0245, handoff = true)
        var maxHeight by mutableStateOf(320.dp)
        compose.setContent {
            FactoryTheme {
                Box(Modifier.height(maxHeight)) {
                    PermissionPrompt(request, 1, 1, online = true, newChatAllowed = true) { answers += it }
                }
            }
        }
        tap("Approve Spec")
        tap("New chat")
        tap("Auto (High)")
        compose.onNodeWithText("Proceed with Spec in a new chat").assertExists()
        compose.onNodeWithText("Auto (High)").assertIsSelected()

        // Drop below SPEC_PINNED_MIN_HEIGHT (220dp): unified scroll branch keeps step, target, and autonomy level.
        maxHeight = 180.dp
        compose.waitForIdle()
        compose.onNodeWithText("Proceed with Spec in a new chat").assertExists()
        compose.onNodeWithText("Auto (High)").assertIsSelected()

        // Grow back above 220dp: pinned branch still preserves the exact selection and confirms it.
        maxHeight = 320.dp
        compose.waitForIdle()
        compose.onNodeWithText("Proceed with Spec in a new chat").assertExists()
        compose.onNodeWithText("Auto (High)").assertIsSelected()
        tap("Confirm")
        assertEquals(listOf(PermissionAnswer("proceed_new_session_high", clientStartsHandoffSession = true)), answers)
    }
}
