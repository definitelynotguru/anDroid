package dev.parthd.android.chat

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import dev.parthd.android.ui.theme.FactoryTheme
import dev.parthd.protocol.ConfirmationDetails
import dev.parthd.protocol.PermissionOption
import dev.parthd.protocol.PermissionRequest
import dev.parthd.protocol.ToolConfirmation
import dev.parthd.protocol.ToolUse
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

internal fun missionRequest(name: String, details: ConfirmationDetails, options: List<PermissionOption> = listOf(PermissionOption("Yes", "proceed_once"), PermissionOption("No", "cancel"))) =
    PermissionRequest("s1", "r1", listOf(ToolConfirmation(ToolUse("t1", name), details.type, details)), options)

internal val proposal = """
    ## Checkout redesign

    - **Milestone 1** Cart and pricing API
    - **Milestone 2** Checkout form
""".trimIndent()

@RunWith(RobolectricTestRunner::class)
class MissionApprovalsTest {
    @get:Rule val compose = createComposeRule()

    private fun show(request: PermissionRequest) = compose.setContent { FactoryTheme { PermissionPrompt(request, 1, 1, online = true) {} } }

    @Test
    fun aProposalIsTitledByItsTitleAndRendersItsMarkdown() {
        show(
            missionRequest(
                "ProposeMission",
                ConfirmationDetails("propose_mission", title = "Checkout redesign plan", proposal = proposal),
                options = listOf(PermissionOption("Approve", "proceed_once"), PermissionOption("Edit", "proceed_edit"), PermissionOption("No", "cancel")),
            ),
        )
        compose.onNodeWithText("Checkout redesign plan").assertIsDisplayed()
        // Markdown, not the raw source: the heading loses its hashes and the bold its stars.
        compose.onNodeWithText("Checkout redesign").assertIsDisplayed()
        assertEquals(0, compose.onAllNodesWithText("## Checkout redesign", substring = true).fetchSemanticsNodes().size)
        compose.onNodeWithText("Milestone 1", substring = true).assertIsDisplayed()
        assertEquals(0, compose.onAllNodesWithText("Edit").fetchSemanticsNodes().size)
    }

    @Test
    fun aSpecPlanStillRendersItsMarkdown() {
        show(missionRequest("ExitSpecMode", ConfirmationDetails("exit_spec_mode", plan = "## Spec plan\n\n- **Step one** wire the API")))
        compose.onNodeWithText("Spec plan").assertIsDisplayed()
        compose.onNodeWithText("Step one", substring = true).assertIsDisplayed()
        assertEquals(0, compose.onAllNodesWithText("## Spec plan", substring = true).fetchSemanticsNodes().size)
    }

    @Test
    fun aProposalWithoutATitleUsesDesktopsToolName() {
        show(missionRequest("ProposeMission", ConfirmationDetails("propose_mission", proposal = proposal)))
        compose.onNodeWithText("Propose Mission").assertIsDisplayed()
    }

    @Test
    fun startingARunCountsTheOtherRunningMissions() {
        show(missionRequest("StartMissionRun", ConfirmationDetails("start_mission_run", runningMissionCount = 2, runningMissionSessionIds = listOf("a", "b"))))
        compose.onNodeWithText("Start Mission Run").assertIsDisplayed()
        compose.onNodeWithText("2 other missions are running on this computer").assertIsDisplayed()
    }

    @Test
    fun oneOtherRunningMissionIsSingularAndNoneSaysNothing() {
        show(missionRequest("StartMissionRun", ConfirmationDetails("start_mission_run", runningMissionCount = 1)))
        compose.onNodeWithText("1 other mission is running on this computer").assertIsDisplayed()

        val none = missionRequest("StartMissionRun", ConfirmationDetails("start_mission_run", runningMissionCount = 0))
        assertEquals(null, otherRunningMissions(none.toolUses.single()))
    }

    @Test
    fun aRecommendationShowsItsReasonUnderTheTitle() {
        show(missionRequest("RecommendMission", ConfirmationDetails("recommend_mission", reason = "This spans six services and needs parallel workers.")))
        compose.onNodeWithText("Recommend Mission").assertIsDisplayed()
        compose.onNodeWithText("This spans six services and needs parallel workers.").assertIsDisplayed()
    }

    @Test
    fun aBlankReasonFallsBackToTheToolInputAndOtherApprovalsHaveNone() {
        val blank = ToolConfirmation(
            ToolUse("t1", "RecommendMission", JsonObject(mapOf("reason" to JsonPrimitive("fallback")))),
            "recommend_mission",
            ConfirmationDetails("recommend_mission", reason = " "),
        )
        assertEquals("fallback", recommendReason(blank))
        val start = missionRequest("StartMissionRun", ConfirmationDetails("start_mission_run", reason = "ignored")).toolUses.single()
        assertEquals(null, recommendReason(start))
    }
}
