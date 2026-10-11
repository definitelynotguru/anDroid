package dev.parthd.android.chat

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import dev.parthd.android.ui.theme.FactoryTheme
import dev.parthd.protocol.SessionSettings
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class MissionModeTest {
    @get:Rule val compose = createComposeRule()

    private val opened = mutableListOf<ComposerPicker>()
    private val events = mutableListOf<String>()

    private fun chips(mode: String?) = compose.setContent {
        FactoryTheme {
            Row { SettingsChips(SessionSettings("claude-opus", "high", interactionMode = mode), emptyList(), { opened += it }, {}, {}) }
        }
    }

    private fun modeSheet(startMission: Boolean) = compose.setContent {
        FactoryTheme {
            Column {
                PickerContent(
                    picker = ComposerPicker.Mode,
                    settings = SessionSettings("claude-opus", "high", interactionMode = "auto"),
                    models = emptyList(),
                    skills = emptyList(),
                    mcpServers = emptyList(),
                    onModel = {},
                    onAutonomy = {},
                    onMode = { events += "mode $it" },
                    onStartMission = if (startMission) ({ events += "start mission" }) else null,
                )
            }
        }
    }

    @Test
    fun anOrchestratorReadsMissionModeAndTheChipDoesNotOpenThePicker() {
        chips("mission")
        compose.onNodeWithText("Mission Mode").assertIsDisplayed().assertHasNoClickAction()
        assertEquals(0, compose.onAllNodesWithText("Normal Mode").fetchSemanticsNodes().size)
        assertEquals(emptyList<ComposerPicker>(), opened)
    }

    @Test
    fun aNormalSessionKeepsItsChipThatOpensTheModeSheet() {
        chips("auto")
        compose.onNodeWithText("Normal Mode").assertHasClickAction().performClick()
        assertEquals(listOf(ComposerPicker.Mode), opened)
    }

    @Test
    fun theModeSheetOffersStartAMissionInsteadOfSwitchingTheSession() {
        modeSheet(startMission = true)
        compose.onNodeWithText("Plan and ship long-horizon projects with Droids working in parallel.").assertIsDisplayed()
        compose.onNodeWithText("Start a mission").performClick()
        compose.onNodeWithText("Spec Mode").performClick()
        assertEquals(listOf("start mission", "mode spec"), events)
    }

    @Test
    fun withoutAWayToStartOneTheSheetListsOnlyNormalAndSpec() {
        modeSheet(startMission = false)
        assertEquals(0, compose.onAllNodesWithText("Start a mission").fetchSemanticsNodes().size)
        compose.onNodeWithText("Normal Mode").assertIsDisplayed()
    }
}
