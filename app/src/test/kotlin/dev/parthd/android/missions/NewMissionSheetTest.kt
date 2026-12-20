package dev.parthd.android.missions

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performScrollTo
import dev.parthd.android.MachineId
import dev.parthd.android.machines.ConnectionMode
import dev.parthd.android.machines.Kind
import dev.parthd.android.machines.Machine
import dev.parthd.android.machines.MachineStatus
import dev.parthd.android.machines.MachineUi
import dev.parthd.android.ui.theme.FactoryTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w411dp-h891dp")
class NewMissionSheetTest {
    @get:Rule val compose = createComposeRule()

    private var machines = listOf(machine("a", "Alpha", "/alpha"), machine("b", "Beta", "/beta"))
    private var visible by mutableStateOf(true)
    private var initialMachine by mutableStateOf<MachineId?>(null)
    private var initialFolder by mutableStateOf<String?>(null)
    private val started = mutableListOf<MissionDraft>()
    private var state by mutableStateOf<NewMissionState>(NewMissionState.Idle)
    private var missing by mutableStateOf(emptySet<String>())
    private val checked = mutableListOf<String>()

    private val restoration = StateRestorationTester(compose)

    private fun show() = restoration.setContent {
        FactoryTheme {
            NewMissionSheet(
                visible = visible,
                machines = machines,
                folders = { ui -> ui.machine.repoDirs.filter { it !in missing } },
                state = state,
                onStart = { started += it },
                onProceed = {},
                onBackToForm = {},
                onDismiss = { visible = false },
                initialMachineId = initialMachine,
                initialFolder = initialFolder,
                onCheckFolders = { checked += it.machine.id.value },
            )
        }
    }

    @Test
    fun aSuggestionFoundMissingIsDroppedAndTheFolderItFilledMovesToTheNext() {
        machines = listOf(machine("a", "Alpha", "/gone", "/alpha"), machine("b", "Beta", "/beta"))
        show()
        compose.onNodeWithText("/gone").assertIsDisplayed()
        compose.onNodeWithText("Beta").performScrollTo().performClick()
        compose.onNodeWithText("Alpha").performScrollTo().performClick()
        compose.waitForIdle()
        assertEquals(listOf("a", "b", "a"), checked)

        missing = setOf("/gone")
        compose.waitForIdle()
        assertEquals(0, compose.onAllNodesWithText("/gone").fetchSemanticsNodes().size)
        field(NAME).performTextInput("Name")
        field(GOAL).performTextInput("Goal")
        compose.onNodeWithText("Start mission").performScrollTo().performClick()
        assertEquals(listOf(MissionDraft(MachineId("a"), "/alpha", "Name", "Goal")), started)
    }

    @Test
    fun aFolderTheUserTypedStaysEvenWhenItsSuggestionIsFoundMissing() {
        machines = listOf(machine("a", "Alpha", "/gone", "/alpha"))
        show()
        field(FOLDER).performTextClearance()
        field(FOLDER).performTextInput("/gone")

        missing = setOf("/gone")
        compose.waitForIdle()
        field(NAME).performTextInput("Name")
        field(GOAL).performTextInput("Goal")
        compose.onNodeWithText("Start mission").performScrollTo().performClick()
        assertEquals(listOf(MissionDraft(MachineId("a"), "/gone", "Name", "Goal")), started)
    }

    @Test
    fun aMissingFolderAfterTheLastSuggestionLeavesTheFieldEmpty() {
        machines = listOf(machine("a", "Alpha", "/gone"))
        show()
        missing = setOf("/gone")
        compose.waitForIdle()
        assertEquals(0, compose.onAllNodesWithText("/gone").fetchSemanticsNodes().size)
        field(NAME).performTextInput("Name")
        field(GOAL).performTextInput("Goal")
        compose.onNodeWithText("Start mission").performScrollTo().assertIsNotEnabled()
    }

    @Test
    fun theOriginFolderStaysWhenItsMachineConnectsAfterTheSheetOpens() {
        startsWithOnlineAt(emptyList())
    }

    @Test
    fun theOriginFolderComesBackWhenItsMachineConnectsAfterAnotherShowedFirst() {
        startsWithOnlineAt(machines.take(1))
    }

    private fun startsWithOnlineAt(atOpening: List<MachineUi>) {
        var online by mutableStateOf(atOpening)
        compose.setContent {
            FactoryTheme {
                NewMissionSheet(
                    visible = true,
                    machines = online,
                    folders = { it.machine.repoDirs },
                    state = NewMissionState.Idle,
                    onStart = { started += it },
                    onProceed = {},
                    onBackToForm = {},
                    onDismiss = {},
                    initialMachineId = MachineId("b"),
                    initialFolder = "/origin",
                )
            }
        }
        compose.waitForIdle()
        online = machines
        compose.waitForIdle()
        field(NAME).performTextInput("Name")
        field(GOAL).performTextInput("Goal")
        compose.onNodeWithText("Start mission").performScrollTo().performClick()
        assertEquals(listOf(MissionDraft(MachineId("b"), "/origin", "Name", "Goal")), started)
    }

    @Test
    fun aKeptDraftsFolderFollowsTheMachineWhenThePickedOneGoesOffline() {
        var online by mutableStateOf(machines)
        compose.setContent {
            FactoryTheme {
                NewMissionSheet(
                    visible = true,
                    machines = online,
                    folders = { it.machine.repoDirs },
                    state = NewMissionState.Idle,
                    onStart = { started += it },
                    onProceed = {},
                    onBackToForm = {},
                    onDismiss = {},
                )
            }
        }
        compose.onNodeWithText("Beta").performScrollTo().performClick()
        field(NAME).performTextInput("Name")
        field(GOAL).performTextInput("Goal")
        field(FOLDER).performTextInput("/typed")

        online = machines.take(1)
        compose.waitForIdle()
        compose.onNodeWithText("Start mission").performScrollTo().performClick()
        assertEquals(listOf(MissionDraft(MachineId("a"), "/alpha", "Name", "Goal")), started)
    }

    @Test
    fun theFormOpens() {
        show()
        compose.onNodeWithText("New Mission").assertIsDisplayed()
        compose.onNodeWithText("Start mission").performScrollTo().assertIsDisplayed()
    }

    @Test
    fun aCancelledFormReopensFreshWithTheNewMachineAndFolder() {
        initialMachine = MachineId("a")
        initialFolder = "/from-a"
        show()
        field(NAME).performTextInput("First")
        field(GOAL).performTextInput("Goal one")

        compose.onNodeWithText("Cancel").performScrollTo().performClick()
        compose.waitForIdle()
        initialMachine = MachineId("b")
        initialFolder = "/from-b"
        visible = true
        compose.waitForIdle()

        field(NAME).performTextInput("Second")
        field(GOAL).performTextInput("Goal two")
        compose.onNodeWithText("Start mission").performScrollTo().performClick()
        assertEquals(listOf(MissionDraft(MachineId("b"), "/from-b", "Second", "Goal two")), started)
    }

    @Test
    fun aCancelledFormWithoutAnOriginPicksTheFirstMachineAndItsFolder() {
        show()
        compose.onNodeWithText("Beta").performScrollTo().performClick()
        field(FOLDER).performTextClearance()
        field(FOLDER).performTextInput("/typed")
        field(NAME).performTextInput("Old")

        compose.onNodeWithText("Cancel").performScrollTo().performClick()
        compose.waitForIdle()
        visible = true
        compose.waitForIdle()

        field(NAME).performTextInput("Fresh")
        field(GOAL).performTextInput("Goal")
        compose.onNodeWithText("Start mission").performScrollTo().performClick()
        assertEquals(listOf(MissionDraft(MachineId("a"), "/alpha", "Fresh", "Goal")), started)
    }

    @Test
    fun switchingToAMachineWithNoSuggestionDropsTheOldFolder() {
        machines = listOf(machine("a", "Alpha", "/alpha"), machine("b", "Beta", "/tmp/scratch"))
        show()
        compose.onNodeWithText("Beta").performScrollTo().performClick()
        field(NAME).performTextInput("Name")
        field(GOAL).performTextInput("Goal")
        compose.onNodeWithText("Start mission").performScrollTo().performClick()
        assertEquals(emptyList<MissionDraft>(), started.filter { it.cwd == "/alpha" })
    }

    @Test
    fun aFormClosedWithBackKeepsItsDraft() {
        initialMachine = MachineId("a")
        initialFolder = "/from-a"
        show()
        compose.onNodeWithText("Beta").performScrollTo().performClick()
        field(NAME).performTextInput("Draft")
        field(GOAL).performTextInput("Half written")

        visible = false
        compose.waitForIdle()
        initialMachine = MachineId("a")
        initialFolder = "/elsewhere"
        visible = true
        compose.waitForIdle()

        compose.onNodeWithText("Start mission").performScrollTo().performClick()
        assertEquals(listOf(MissionDraft(MachineId("b"), "/beta", "Draft", "Half written")), started)
    }

    @Test
    fun aStartedMissionClearsTheForm() {
        show()
        field(NAME).performTextInput("Done")
        field(GOAL).performTextInput("Goal")
        state = NewMissionState.Created(MachineId("a"), "s1")
        visible = false
        compose.waitForIdle()
        state = NewMissionState.Idle
        visible = true
        compose.waitForIdle()

        assertEquals(0, compose.onAllNodesWithText("Done").fetchSemanticsNodes().size)
        compose.onNodeWithText("Start mission").performScrollTo().assertIsNotEnabled()
    }

    @Test
    fun theChosenFolderIsNotListedAgainBelowTheField() {
        show()
        assertEquals(1, compose.onAllNodesWithText("/alpha").fetchSemanticsNodes().size)
    }

    @Test
    fun temporaryAndHiddenFoldersAreNotSuggested() {
        assertEquals(
            listOf("/home/p/proj", "/Users/p/work/.config-tool"),
            missionFolders(
                listOf(
                    "/tmp/x", "/private/tmp/q", "/var/folders/ab/T", "/home/p/.cache/y", "/Users/p/.factory/missions/z",
                    "/home/p/proj", "/home/p/proj/", "/Users/p/work/.config-tool", "/srv/app/.factory",
                ),
            ),
        )
    }

    @Test
    fun aMissingReportSaysWhereItComesFromAndLinksToTheDocs() {
        val draft = MissionDraft(MachineId("a"), "/alpha", "Name", "Goal")
        state = NewMissionState.NotReady(draft, "No report.", reportHint = true)
        show()
        compose.onNodeWithText("Repository not agent-ready").assertIsDisplayed()
        compose.onNodeWithText("Send /readiness-report in a Git project").assertIsDisplayed()
        compose.onNodeWithText("Read about agent readiness").assertIsDisplayed()

        state = NewMissionState.NotReady(draft, "No git.")
        compose.waitForIdle()
        assertEquals(0, compose.onAllNodesWithText("Send /readiness-report in a Git project").fetchSemanticsNodes().size)
        compose.onNodeWithText("Read about agent readiness").assertIsDisplayed()
    }

    @Test
    fun anOpenFormSurvivesRotation() {
        show()
        compose.onNodeWithText("Beta").performScrollTo().performClick()
        field(NAME).performTextInput("Kept")
        field(GOAL).performTextInput("Goal")
        restoration.emulateSavedInstanceStateRestore()
        compose.onNodeWithText("Start mission").performScrollTo().performClick()
        assertEquals(listOf(MissionDraft(MachineId("b"), "/beta", "Kept", "Goal")), started)
    }

    private fun field(index: Int) = compose.onAllNodes(hasSetTextAction())[index]

    private fun machine(id: String, name: String, vararg dirs: String) =
        MachineUi(Machine(MachineId(id), name, Kind.BYOM, "", "", dirs.toList(), null, ConnectionMode.RELAY), MachineStatus.Online)

    private companion object {
        const val NAME = 0
        const val GOAL = 1
        const val FOLDER = 2
    }
}
