package dev.parthd.android.chat

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import dev.parthd.android.ui.theme.FactoryTheme
import dev.parthd.protocol.ModelInfo
import dev.parthd.protocol.SessionEvent
import dev.parthd.protocol.SessionSettings
import dev.parthd.protocol.SkillInfo
import androidx.compose.ui.test.getBoundsInRoot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.GraphicsMode

// Native graphics, so text has its real width.
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ComposerChipsTest {
    @get:Rule val compose = createComposeRule()

    private val models = listOf(ModelInfo("claude-opus-5-5", "Claude Opus 5.5", "Opus 5.5", "anthropic", listOf("low", "medium", "high"), "high"))
    private val settings = SessionSettings("claude-opus-5-5", "high", interactionMode = "spec", autonomyLevel = "medium")

    @Test
    fun everyChipStaysInViewOnANarrowPhone() {
        compose.setContent {
            FactoryTheme {
                Box(Modifier.width(320.dp)) {
                    Composer(
                        draft = rememberTextFieldState(),
                        prompt = ComposerPrompt.Message,
                        status = StatusMode.Idle,
                        queued = 0,
                        working = false,
                        block = SendBlock.Empty,
                        onSend = {},
                        onStop = {},
                        controls = {
                            SettingsChips(settings, models, {}, {}, {})
                            McpChip(listOf(SessionEvent.McpServer("linear", "connected"))) {}
                            SkillsChip(listOf(SkillInfo("review"), SkillInfo("commit"))) {}
                        },
                        rotatePhrases = false,
                    )
                }
            }
        }
        val ends = listOf("Opus 5.5", "Spec Mode", "MCP (1)", "Skills (2)").associateWith { compose.onNodeWithText(it).getBoundsInRoot().right }
        // A chip scrolled out of view is clipped to nothing, so it ends at 0.
        assertTrue("$ends", ends.values.all { it > 0.dp && it <= 320.dp })
    }

    @Test
    fun theSkillsChipShowsBeforeTheListAnswersButCannotOpenIt() {
        var skills by mutableStateOf<List<SkillInfo>?>(null)
        var opened = 0
        compose.setContent { FactoryTheme { Row { SkillsChip(skills) { opened++ } } } }
        compose.onNodeWithText("Skills").assertHasNoClickAction()
        skills = emptyList()
        compose.onNodeWithText("Skills").performClick()
        skills = listOf(SkillInfo("review"))
        compose.onNodeWithText("Skills (1)").performClick()
        assertEquals(2, opened)
    }

    @Test
    fun theAutonomyChipKeepsDesktopsLabelAndNamesTheLevelOnItsBars() {
        compose.setContent { FactoryTheme { Row { SettingsChips(settings.copy(autonomyLevel = "off"), models, {}, {}, {}) } } }
        compose.onNodeWithText("Autonomy").assertIsDisplayed()
        compose.onNodeWithContentDescription("Autonomy: Off (All actions require approval)").assertIsDisplayed()
    }

    private fun skillSheet(skills: List<SkillInfo>) = compose.setContent {
        FactoryTheme {
            Column { PickerContent(ComposerPicker.Skills, settings, models, skills, emptyList(), {}, {}, {}) }
        }
    }

    @Test
    fun tappingASkillOpensItsDetails() {
        skillSheet(listOf(SkillInfo("review", "Reviews a diff", location = "project", filePath = "/repo/.factory/skills/review/SKILL.md"), SkillInfo("commit")))
        assertEquals(0, compose.onAllNodesWithText("Project").fetchSemanticsNodes().size)
        compose.onNodeWithText("review").performClick()
        compose.onNodeWithText("Project").assertIsDisplayed()
        compose.onNodeWithText("/repo/.factory/skills/review/SKILL.md").assertIsDisplayed()
        compose.onNodeWithText("No detailed documentation available for this skill.").assertIsDisplayed()
        compose.onNodeWithText("review").performClick()
        assertEquals(0, compose.onAllNodesWithText("Project").fetchSemanticsNodes().size)
    }

    @Test
    fun aModelOnlySkillIsExplained() {
        skillSheet(listOf(SkillInfo("review", userInvocable = false)))
        compose.onNodeWithText("Model only").assertIsDisplayed()
        compose.onNodeWithText("Droid uses Model only skills on its own. You cannot run them as a command.").assertIsDisplayed()
    }
}
