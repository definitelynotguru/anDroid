package dev.parthd.android.chat

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import dev.parthd.android.machines.ConnectionMode
import dev.parthd.android.machines.Kind
import dev.parthd.android.machines.Machine
import dev.parthd.android.machines.MachineStatus
import dev.parthd.android.machines.MachineUi
import dev.parthd.android.ui.theme.FactoryTheme
import dev.parthd.protocol.ModelInfo
import dev.parthd.protocol.SessionSettings
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w411dp-h891dp")
class NewSessionSheetTest {
    @get:Rule val compose = createComposeRule()

    private var visible by mutableStateOf(true)
    private var dismissed = 0
    private val started = mutableListOf<SessionSettings?>()

    private val restoration = StateRestorationTester(compose)

    private fun show() {
        val machine = MachineUi(Machine("box", "Box", Kind.BYOM, "", "", listOf("/repo"), null, ConnectionMode.RELAY), MachineStatus.Online)
        val defaults = SessionDefaults(
            SessionSettings("m1", "high", interactionMode = MODE_NORMAL, autonomyLevel = "low"),
            listOf(ModelInfo("m1", "Model One", supportedReasoningEfforts = listOf("low", "high"))),
        )
        restoration.setContent {
            FactoryTheme {
                NewSessionSheet(
                    visible = visible,
                    machines = listOf(machine),
                    folders = { it.machine.repoDirs },
                    defaults = { defaults },
                    onLoadDefaults = {},
                    state = NewSessionState.Idle,
                    onStart = { _, _, settings -> started += settings },
                    onDismiss = { dismissed++ },
                )
            }
        }
    }

    @Test
    fun aSuggestionFoundMissingIsDroppedAndOnlyTheFolderItFilledMoves() {
        var missing by mutableStateOf(emptySet<String>())
        val checked = mutableListOf<String>()
        val folders = mutableListOf<String>()
        val machine = MachineUi(Machine("box", "Box", Kind.BYOM, "", "", listOf("/gone", "/repo"), null, ConnectionMode.RELAY), MachineStatus.Online)
        compose.setContent {
            FactoryTheme {
                NewSessionSheet(
                    visible = true,
                    machines = listOf(machine),
                    folders = { ui -> ui.machine.repoDirs.filter { it !in missing } },
                    defaults = { null },
                    onLoadDefaults = {},
                    state = NewSessionState.Idle,
                    onStart = { _, cwd, _ -> folders += cwd },
                    onDismiss = {},
                    onCheckFolders = { checked += it.machine.id },
                )
            }
        }
        assertEquals(listOf("box"), checked)

        missing = setOf("/gone")
        compose.waitForIdle()
        assertEquals(0, compose.onAllNodesWithText("/gone").fetchSemanticsNodes().size)
        compose.onNodeWithText(START).performClick()

        compose.onAllNodes(hasSetTextAction())[0].performTextClearance()
        compose.onAllNodes(hasSetTextAction())[0].performTextInput("/gone")
        missing = emptySet()
        compose.waitForIdle()
        missing = setOf("/gone")
        compose.waitForIdle()
        compose.onNodeWithText(START).performClick()
        assertEquals(listOf("/repo", "/gone"), folders)
    }

    @Test
    fun theFolderFollowsTheMachineWhenThePickedOneGoesOffline() {
        val home = MachineUi(Machine("home", "cachyos", Kind.BYOM, "", "", listOf("/home/parthd"), null, ConnectionMode.RELAY), MachineStatus.Online)
        val computer = MachineUi(Machine("dc", "aevum", Kind.MANAGED, "", "", listOf("/home/factory-user/repo", "/home/factory-user"), null, ConnectionMode.RELAY), MachineStatus.Online)
        var online by mutableStateOf(listOf(home, computer))
        val starts = mutableListOf<Pair<String, String>>()
        compose.setContent {
            FactoryTheme {
                NewSessionSheet(
                    visible = true,
                    machines = online,
                    folders = { it.machine.repoDirs },
                    defaults = { null },
                    onLoadDefaults = {},
                    state = NewSessionState.Idle,
                    onStart = { machineId, cwd, _ -> starts += machineId to cwd },
                    onDismiss = {},
                )
            }
        }
        compose.onNodeWithText("aevum").performClick()
        compose.onNodeWithText("/home/factory-user").performClick()
        compose.onNodeWithText(START).performClick()

        online = listOf(home)
        compose.waitForIdle()
        compose.onNodeWithText(START).performClick()
        assertEquals(listOf("dc" to "/home/factory-user", "home" to "/home/parthd"), starts)
    }

    @Test
    fun aFolderTypedForAMachineComesBackWhenItDropsOutAndReturns() {
        val home = MachineUi(Machine("home", "cachyos", Kind.BYOM, "", "", listOf("/home/parthd"), null, ConnectionMode.RELAY), MachineStatus.Online)
        val computer = MachineUi(Machine("dc", "aevum", Kind.MANAGED, "", "", listOf("/home/factory-user"), null, ConnectionMode.RELAY), MachineStatus.Online)
        var online by mutableStateOf(listOf(home, computer))
        val starts = mutableListOf<Pair<String, String>>()
        compose.setContent {
            FactoryTheme {
                NewSessionSheet(
                    visible = true,
                    machines = online,
                    folders = { it.machine.repoDirs },
                    defaults = { null },
                    onLoadDefaults = {},
                    state = NewSessionState.Idle,
                    onStart = { machineId, cwd, _ -> starts += machineId to cwd },
                    onDismiss = {},
                )
            }
        }
        compose.onNodeWithText("aevum").performClick()
        compose.onAllNodes(hasSetTextAction())[0].performTextClearance()
        compose.onAllNodes(hasSetTextAction())[0].performTextInput("/srv/typed")

        online = listOf(home)
        compose.waitForIdle()
        online = listOf(home, computer)
        compose.waitForIdle()
        compose.onNodeWithText(START).performClick()
        assertEquals(listOf("dc" to "/srv/typed"), starts)
    }

    @Test
    fun startStaysOnScreenUnderManyRecentFoldersWhichScrollOnTheirOwn() {
        val folders = (1..8).map { "/home/parthd/Projects/repo-$it" }
        val machine = MachineUi(Machine("box", "Box", Kind.BYOM, "", "", folders, null, ConnectionMode.RELAY), MachineStatus.Online)
        val defaults = SessionDefaults(
            SessionSettings("m1", "high", interactionMode = MODE_NORMAL, autonomyLevel = "low"),
            listOf(ModelInfo("m1", "Model One", supportedReasoningEfforts = listOf("low", "high"))),
        )
        val starts = mutableListOf<String>()
        compose.setContent {
            FactoryTheme {
                NewSessionSheet(
                    visible = true,
                    machines = listOf(machine),
                    folders = { it.machine.repoDirs },
                    defaults = { defaults },
                    onLoadDefaults = {},
                    state = NewSessionState.Idle,
                    onStart = { _, cwd, _ -> starts += cwd },
                    onDismiss = {},
                )
            }
        }
        compose.onNodeWithText(START).assertIsDisplayed()
        compose.onNodeWithText("Cancel").assertIsDisplayed()

        // The sheet's catch-all click merges the form into one node, so scroll inside the form's own viewport.
        compose.onNodeWithText(folders.last(), useUnmergedTree = true).performScrollTo().assertIsDisplayed().performClick()
        compose.onNodeWithText(START).assertIsDisplayed().performClick()
        assertEquals(listOf(folders.last()), starts)
    }

    private fun pickSpecMode() {
        compose.onNodeWithText(NORMAL).performClick()
        compose.onNodeWithText(SPEC).performClick()
        compose.onNodeWithText(SPEC).assertIsDisplayed()
    }

    @Test
    fun aPickSurvivesThePickerButAReopenedSheetStartsFromTheDefaults() {
        show()
        pickSpecMode()
        compose.onNodeWithText(START).performClick()
        assertEquals(MODE_SPEC, started.last()?.interactionMode)

        visible = false
        compose.waitForIdle()
        visible = true
        compose.waitForIdle()
        compose.onNodeWithText(NORMAL).assertIsDisplayed()
        compose.onNodeWithText(START).performClick()
        assertEquals(MODE_NORMAL, started.last()?.interactionMode)
    }

    @Test
    fun aPickSurvivesRotation() {
        show()
        pickSpecMode()
        restoration.emulateSavedInstanceStateRestore()
        compose.onNodeWithText(START).performClick()
        assertEquals(MODE_SPEC, started.last()?.interactionMode)
    }

    @Test
    fun theModelChipShowsItsNameAndOpensTheModelSheet() {
        show()
        compose.onNodeWithText("Model One").assertIsDisplayed().performClick()
        compose.onNodeWithText("MODEL").assertIsDisplayed()
    }

    @Test
    fun keepingALegacyModelPicksItForTheMachineAndTheNextPickAsksNoMore() {
        var kept by mutableStateOf(emptyList<String>())
        val keeps = mutableListOf<Pair<String, String>>()
        val machine = MachineUi(Machine("box", "Box", Kind.BYOM, "", "", listOf("/repo"), null, ConnectionMode.RELAY), MachineStatus.Online)
        val opus55 = ModelInfo("claude-opus-5-5", "Opus 5.5", "Opus 5.5", "anthropic", tokenMultiplier = 1.6)
        val opus5 = ModelInfo("claude-opus-5", "Opus 5", "Opus 5", "anthropic", tokenMultiplier = 2.0)
        val defaults = SessionDefaults(SessionSettings(opus55.id, "high", interactionMode = MODE_NORMAL, autonomyLevel = "low"), listOf(opus55, opus5))
        compose.setContent {
            FactoryTheme {
                NewSessionSheet(
                    visible = true,
                    machines = listOf(machine),
                    folders = { it.machine.repoDirs },
                    defaults = { defaults },
                    onLoadDefaults = {},
                    state = NewSessionState.Idle,
                    onStart = { _, _, settings -> started += settings },
                    onDismiss = {},
                    legacyOverrides = { if (it == "box") kept else emptyList() },
                    onKeepLegacy = { machineId, model ->
                        keeps += machineId to model.id
                        kept = kept + model.id
                    },
                )
            }
        }

        compose.onNodeWithText("Opus 5.5").performClick()
        compose.onNodeWithText("Show legacy models (1)").performClick()
        compose.onNodeWithText("Opus 5").performClick()
        compose.onNodeWithText("Keep using legacy").performClick()
        assertEquals(listOf("box" to opus5.id), keeps)
        compose.onNodeWithText(START).performClick()
        assertEquals(opus5.id, started.last()?.modelId)

        compose.onNodeWithText("Opus 5").performClick()
        compose.onNodeWithText("Opus 5.5").performClick()
        compose.onNodeWithText("Opus 5.5").performClick()
        compose.onNodeWithText("Show legacy models (1)").performClick()
        compose.onNodeWithText("Opus 5").performClick()
        assertEquals(0, compose.onAllNodesWithText("Keep using legacy").fetchSemanticsNodes().size)
        compose.onNodeWithText(START).performClick()
        assertEquals(opus5.id, started.last()?.modelId)
        assertEquals(1, keeps.size)
    }

    @Test
    fun theBackdropOverAPickerReturnsToTheForm() {
        show()
        compose.onNodeWithText(NORMAL).performClick()
        compose.onNodeWithText(SPEC).assertIsDisplayed()

        compose.onRoot().performTouchInput { click(Offset(centerX, 10f)) }
        compose.onNodeWithText(START).assertIsDisplayed()
        assertEquals(0, dismissed)
    }

    private companion object {
        const val NORMAL = "Normal Mode"
        const val SPEC = "Spec Mode"
        const val START = "Start session"
    }
}
