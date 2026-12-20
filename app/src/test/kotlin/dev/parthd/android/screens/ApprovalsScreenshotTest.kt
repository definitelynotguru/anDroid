package dev.parthd.android.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.ComposeContentTestRule
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import dev.parthd.android.chat.AskUserPrompt
import dev.parthd.android.chat.Composer
import dev.parthd.android.chat.ComposerPrompt
import dev.parthd.android.chat.PermissionPrompt
import dev.parthd.android.chat.ModelChip
import dev.parthd.android.chat.SessionSettingsChip
import dev.parthd.android.chat.StatusMode
import dev.parthd.protocol.AskUserQuestion
import dev.parthd.protocol.AskUserRequest
import dev.parthd.protocol.ConfirmationDetails
import dev.parthd.protocol.ModelInfo
import dev.parthd.protocol.PermissionOption
import dev.parthd.protocol.PermissionRequest
import dev.parthd.protocol.SessionSettings
import dev.parthd.protocol.ToolConfirmation
import dev.parthd.protocol.NonBlankString
import dev.parthd.protocol.ToolUse
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

private val models = listOf(ModelInfo("claude-opus-5-5", NonBlankString("Claude Opus 5.5"), NonBlankString("Opus 5.5"), "anthropic", listOf("low", "medium", "high"), "high"))
private val settings = SessionSettings("claude-opus-5-5", "high", interactionMode = "auto", autonomyLevel = "low")

private fun input(vararg pairs: Pair<String, String>) = JsonObject(pairs.associate { (key, value) -> key to JsonPrimitive(value) })

private val options = listOf(
    PermissionOption(NonBlankString("Yes, allow"), NonBlankString("proceed_once")),
    PermissionOption(NonBlankString("Yes, and always allow low impact commands (file edits and read-only commands)"), NonBlankString("proceed_always")),
    PermissionOption(NonBlankString("No, cancel"), NonBlankString("cancel")),
)

private val execute = PermissionRequest(
    "s1",
    "r1",
    toolUses = listOf(
        ToolConfirmation(
            ToolUse(
                "t1",
                "Execute",
                input(
                    "command" to "./gradlew :protocol:test :app:testDebugUnitTest --no-build-cache && git push origin p11-approvals",
                    "summary" to "Run the unit tests, then push the branch",
                    "riskLevel" to "medium",
                ),
            ),
            "exec",
            ConfirmationDetails("exec", impactLevel = "medium", riskLevelReason = NonBlankString("Pushes to a remote")),
        ),
        ToolConfirmation(ToolUse("t2", "Edit", input("file_path" to "app/src/main/res/values/strings.xml")), "edit", ConfirmationDetails("edit", impactLevel = "low")),
    ),
    options = options,
)

private val shield = PermissionRequest(
    "s1",
    "r2",
    toolUses = listOf(
        ToolConfirmation(
            ToolUse("t3", "Execute", input("command" to "git commit -am 'Add the API client'")),
            ToolConfirmation.DROID_SHIELD,
            ConfirmationDetails(ToolConfirmation.DROID_SHIELD, command = NonBlankString("git commit"), reason = NonBlankString("The staged diff adds what looks like an API key to local.properties.")),
        ),
    ),
    options = listOf(PermissionOption(NonBlankString("Yes, commit anyway"), NonBlankString("proceed_once")), PermissionOption(NonBlankString("Report a false positive"), NonBlankString("proceed_report_false_positive")), PermissionOption(NonBlankString("No, cancel"), NonBlankString("cancel"))),
)

private val questions = AskUserRequest(
    "s1",
    "q1",
    "tool-1",
    listOf(
        AskUserQuestion(1, "Platforms", "Which platforms should the first release support?", listOf("Android phones", "Android tablets", "Chromebooks", "Wear OS"), multiSelect = true),
        AskUserQuestion(2, "Sign-in", "How should people sign in?", listOf("Factory account", "API key")),
        AskUserQuestion(3, "Release", "Where should builds go?", listOf("Play Store internal track", "GitHub releases")),
    ),
)

private val missionProposal = PermissionRequest(
    "o1",
    "r3",
    toolUses = listOf(
        ToolConfirmation(
            ToolUse("t4", "ProposeMission"),
            "propose_mission",
            ConfirmationDetails(
                "propose_mission",
                title = NonBlankString("Checkout redesign"),
                proposal = NonBlankString("""
                    Rebuild checkout as a single page with saved addresses and retryable payments.

                    ### Milestone 1 · Core API
                    - **Cart API** with server-side totals
                    - **Price rules** for coupons and tax

                    ### Milestone 2 · Checkout UI
                    - **Checkout form** with inline validation
                    - **Address autofill** from saved addresses

                    Each milestone ends with a scrutiny validator run.
                """.trimIndent()),
            ),
        ),
    ),
    options = listOf(PermissionOption(NonBlankString("Yes, approve the mission"), NonBlankString("proceed_once")), PermissionOption(NonBlankString("Edit plan"), NonBlankString("proceed_edit")), PermissionOption(NonBlankString("No, keep planning"), NonBlankString("cancel"))),
)

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w400dp-h1400dp-xxhdpi")
class ApprovalsScreenshotTest {
    @get:Rule val compose = createComposeRule()

    private val showShield: ComposeContentTestRule.() -> Unit = {
        onNodeWithText("Show Droid-Shield details").performClick()
    }

    private val checkSome: ComposeContentTestRule.() -> Unit = {
        onNodeWithText("Android phones").performClick()
        onNodeWithText("Chromebooks").performClick()
    }

    @Test
    fun approvalsDark() = compose.screenshot("approvals-dark", prepare = showShield) { Approvals() }

    @Test
    fun approvalsLight() = compose.screenshot("approvals-light", dark = false, prepare = showShield) { Approvals() }

    @Test
    fun missionApprovalDark() = compose.screenshot("mission-approval-dark") { MissionApproval() }

    @Test
    fun missionApprovalLight() = compose.screenshot("mission-approval-light", dark = false) { MissionApproval() }

    @Test
    fun askUserDark() = compose.screenshot("askuser-dark", prepare = checkSome) { AskUser() }

    @Test
    fun askUserLight() = compose.screenshot("askuser-light", dark = false, prepare = checkSome) { AskUser() }
}

@Composable
private fun Waiting(chips: SessionSettings = settings, answer: @Composable () -> Unit) = Composer(
    draft = rememberTextFieldState(),
    prompt = ComposerPrompt.SelectOption,
    status = StatusMode.Waiting,
    queued = 0,
    working = true,
    block = null,
    onSend = {},
    onStop = {},
    controls = {
        ModelChip(chips, models, {}, {}, Modifier.weight(1f, fill = false))
        SessionSettingsChip(chips) {}
    },
    rotatePhrases = false,
    answer = answer,
)

@Composable
private fun Approvals() {
    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        Waiting { PermissionPrompt(execute, 1, 2, online = true) {} }
        Waiting { PermissionPrompt(shield, 1, 1, online = true) {} }
    }
}

@Composable
private fun MissionApproval() {
    Column(Modifier.padding(12.dp)) {
        Waiting(settings.copy(interactionMode = "mission", autonomyLevel = "high")) { PermissionPrompt(missionProposal, 1, 1, online = true) {} }
    }
}

@Composable
private fun AskUser() {
    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        Waiting { AskUserPrompt(questions, online = true, onCancel = {}) {} }
        Waiting { AskUserPrompt(questions.copy(requestId = "q2", questions = questions.questions.drop(1)), online = false, onCancel = {}) {} }
    }
}
