package dev.parthd.android.missions

import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.performClick
import dev.parthd.android.ui.theme.FactoryTheme
import dev.parthd.protocol.MissionSettings
import dev.parthd.protocol.ModelInfo
import dev.parthd.protocol.NonBlankString
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class MissionSettingsSheetTest {
    @get:Rule val compose = createComposeRule()

    private val models = listOf(ModelInfo("m1", NonBlankString("Model One"), NonBlankString("One"), "anthropic", listOf("low", "medium", "high"), "high"))

    @Test
    fun eachRolesLevelIsOneSelectedSegmentInAGroup() {
        var change: MissionSettings? = null
        val settings = MissionSettings(workerModel = NonBlankString("m1"), workerReasoningEffort = "high", validationWorkerModel = NonBlankString("m1"), validationWorkerReasoningEffort = "low")
        compose.setContent {
            FactoryTheme { MissionSettingsSheet(true, MissionSettingsState(settings, fromSession = true), models, { change = it }, {}) }
        }
        val high = compose.onAllNodesWithText("High")
        val low = compose.onAllNodesWithText("Low")
        high[0].assertIsSelected()
        low[0].assertIsNotSelected()
        high[1].assertIsNotSelected()
        low[1].assertIsSelected()
        // The sheet's own click guard merges its descendants, so the groups show in the unmerged tree.
        compose.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.SelectableGroup), useUnmergedTree = true).assertCountEquals(2)
        low[0].performClick()
        assertEquals(MissionSettings(workerReasoningEffort = "low"), change)
    }

    @Test
    fun aDisabledSelectedSegmentStaysSelectedAndIgnoresTaps() {
        var tapped = false
        compose.setContent { FactoryTheme { FilterChip("High", selected = true, enabled = false) { tapped = true } } }
        val high = compose.onAllNodesWithText("High")[0]
        high.assertIsSelected()
        high.assertIsNotEnabled()
        high.performClick()
        assertEquals(false, tapped)
    }

    @Test
    fun theOpenModelListMarksTheCurrentModelInAGroup() {
        val two = models + ModelInfo("m2", NonBlankString("Model Two"), NonBlankString("Two"), "anthropic", listOf("low"), "low")
        val settings = MissionSettings(workerModel = NonBlankString("m1"), validationWorkerModel = NonBlankString("m2"))
        compose.setContent { FactoryTheme { MissionSettingsSheet(true, MissionSettingsState(settings, fromSession = true), two, {}, {}) } }
        compose.onAllNodesWithText("One")[0].performClick()
        compose.onAllNodesWithText("One")[1].assertIsSelected()
        compose.onAllNodesWithText("Two")[0].assertIsNotSelected()
        compose.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.SelectableGroup), useUnmergedTree = true).assertCountEquals(3)
    }
}
