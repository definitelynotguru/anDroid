package dev.parthd.android.chat

import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onNodeWithTag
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
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The New session screen, the start screen: its machine and folder chips, its pickers, and Send. */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w411dp-h891dp")
class NewSessionScreenTest {
    @get:Rule val compose = createComposeRule()

    private var state by mutableStateOf<NewSessionState>(NewSessionState.Idle)
    private val started = mutableListOf<SessionSettings?>()
    private val messages = mutableListOf<String>()
    private val folders = mutableListOf<String>()

    private val restoration = StateRestorationTester(compose)

    private val box = MachineUi(Machine("box", "Box", Kind.BYOM, "", "", listOf("/repo"), null, ConnectionMode.RELAY), MachineStatus.Online)
    private val defaults = SessionDefaults(
        SessionSettings("m1", "high", interactionMode = MODE_NORMAL, autonomyLevel = "low"),
        listOf(ModelInfo("m1", "Model One", supportedReasoningEfforts = listOf("low", "high"))),
    )

    private fun show(machines: List<MachineUi> = listOf(box)) {
        restoration.setContent {
            FactoryTheme {
                NewSessionScreen(
                    machines = machines,
                    folders = { it.machine.repoDirs },
                    defaults = { defaults },
                    onLoadDefaults = {},
                    state = state,
                    onStart = { _, cwd, settings, message ->
                        started += settings
                        messages += message
                        folders += cwd
                    },
                )
            }
        }
    }

    private fun send(message: String = "Fix the login race") {
        compose.onAllNodes(hasSetTextAction())[0].performTextInput(message)
        compose.onNode(hasContentDescription(SEND)).performClick()
        compose.waitForIdle()
    }

    private fun openFolders() = compose.onNodeWithTag(NEW_SESSION_FOLDER_TAG).performClick()

    private fun openMachines() = compose.onNodeWithTag(NEW_SESSION_MACHINE_TAG).performClick()

    private fun closeSheet() {
        compose.onRoot().performTouchInput { click(Offset(centerX, 10f)) }
        compose.waitForIdle()
    }

    @Test
    fun itShowsDesktopsHeroThePlaceholderAndTheMachineAndFolderChips() {
        show()
        compose.onNodeWithText("What should we work on?").assertIsDisplayed()
        compose.onNodeWithText("Describe a task or ask a question").assertIsDisplayed()
        compose.onNodeWithTag(NEW_SESSION_MACHINE_TAG).assertIsDisplayed()
        compose.onNodeWithText("Box").assertIsDisplayed()
        compose.onNodeWithText("repo").assertIsDisplayed()
    }

    @Test
    fun sendStartsOnTheMachineAndFolderWithTheMessageAndEmptiesTheComposer() {
        val starts = mutableListOf<List<String>>()
        compose.setContent {
            FactoryTheme {
                NewSessionScreen(
                    machines = listOf(box),
                    folders = { it.machine.repoDirs },
                    defaults = { defaults },
                    onLoadDefaults = {},
                    state = state,
                    onStart = { machineId, cwd, _, message -> starts += listOf(machineId, cwd, message) },
                )
            }
        }
        compose.onNode(hasContentDescription(SEND)).performClick()
        assertEquals("Send waits for a message", emptyList<List<String>>(), starts)

        send("Fix the login race")
        assertEquals(listOf(listOf("box", "/repo", "Fix the login race")), starts)
        compose.onNodeWithText("Describe a task or ask a question").assertIsDisplayed()
    }

    @Test
    fun aFailedStartGivesTheMessageBackAndSaysWhyUntilAnotherFolderIsChosen() {
        show()
        send("Fix the login race")
        state = NewSessionState.Creating
        compose.onNodeWithText("Initializing Session").assertIsDisplayed()
        state = NewSessionState.Failed("The machine is not connected.")
        compose.waitForIdle()
        compose.onNodeWithText("Could not start the session. The machine is not connected.").assertIsDisplayed()
        compose.onNodeWithText("Fix the login race").assertIsDisplayed()

        openFolders()
        compose.onAllNodes(hasSetTextAction())[1].performTextClearance()
        compose.onAllNodes(hasSetTextAction())[1].performTextInput("/elsewhere")
        closeSheet()
        compose.onNodeWithText("Could not start the session.", substring = true).assertDoesNotExist()
    }

    @Test
    fun withNoConnectedMachineItSaysToConnectOne() {
        show(machines = emptyList())
        compose.onNodeWithText("Connect a machine to start a session.").assertIsDisplayed()
        compose.onAllNodes(hasSetTextAction())[0].performTextInput("Hello")
        compose.onNode(hasContentDescription(SEND)).performClick()
        assertEquals(emptyList<String>(), messages)
    }

    @Test
    fun aSuggestionFoundMissingIsDroppedAndOnlyTheFolderItFilledMoves() {
        var missing by mutableStateOf(emptySet<String>())
        val checked = mutableListOf<String>()
        val folders = mutableListOf<String>()
        val machine = MachineUi(Machine("box", "Box", Kind.BYOM, "", "", listOf("/gone", "/repo"), null, ConnectionMode.RELAY), MachineStatus.Online)
        compose.setContent {
            FactoryTheme {
                NewSessionScreen(
                    machines = listOf(machine),
                    folders = { ui -> ui.machine.repoDirs.filter { it !in missing } },
                    defaults = { null },
                    onLoadDefaults = {},
                    state = NewSessionState.Idle,
                    onStart = { _, cwd, _, _ -> folders += cwd },
                    onCheckFolders = { checked += it.machine.id },
                )
            }
        }
        assertEquals(listOf("box"), checked)

        missing = setOf("/gone")
        compose.waitForIdle()
        compose.onNodeWithText("repo").assertIsDisplayed()
        send()

        openFolders()
        compose.onAllNodes(hasSetTextAction())[1].performTextClearance()
        compose.onAllNodes(hasSetTextAction())[1].performTextInput("/gone")
        closeSheet()
        missing = emptySet()
        compose.waitForIdle()
        missing = setOf("/gone")
        compose.waitForIdle()
        send()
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
                NewSessionScreen(
                    machines = online,
                    folders = { it.machine.repoDirs },
                    defaults = { null },
                    onLoadDefaults = {},
                    state = NewSessionState.Idle,
                    onStart = { machineId, cwd, _, _ -> starts += machineId to cwd },
                )
            }
        }
        openMachines()
        compose.onNodeWithText("aevum").performClick()
        compose.waitForIdle()
        openFolders()
        compose.onNodeWithText("/home/factory-user").performClick()
        compose.waitForIdle()
        send()

        online = listOf(home)
        compose.waitForIdle()
        send()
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
                NewSessionScreen(
                    machines = online,
                    folders = { it.machine.repoDirs },
                    defaults = { null },
                    onLoadDefaults = {},
                    state = NewSessionState.Idle,
                    onStart = { machineId, cwd, _, _ -> starts += machineId to cwd },
                )
            }
        }
        openMachines()
        compose.onNodeWithText("aevum").performClick()
        compose.waitForIdle()
        openFolders()
        compose.onAllNodes(hasSetTextAction())[1].performTextClearance()
        compose.onAllNodes(hasSetTextAction())[1].performTextInput("/srv/typed")
        closeSheet()

        online = listOf(home)
        compose.waitForIdle()
        online = listOf(home, computer)
        compose.waitForIdle()
        send()
        assertEquals(listOf("dc" to "/srv/typed"), starts)
    }

    @Test
    fun aLongFolderListScrollsInsideItsSheet() {
        val folders = (1..8).map { "/home/parthd/Projects/repo-$it" }
        val machine = MachineUi(Machine("box", "Box", Kind.BYOM, "", "", folders, null, ConnectionMode.RELAY), MachineStatus.Online)
        val starts = mutableListOf<String>()
        compose.setContent {
            FactoryTheme {
                NewSessionScreen(
                    machines = listOf(machine),
                    folders = { it.machine.repoDirs },
                    defaults = { defaults },
                    onLoadDefaults = {},
                    state = NewSessionState.Idle,
                    onStart = { _, cwd, _, _ -> starts += cwd },
                )
            }
        }
        openFolders()
        // The sheet's catch-all click merges its content into one node, so scroll inside the sheet's own viewport.
        compose.onNodeWithText(folders.last(), useUnmergedTree = true).performScrollTo().assertIsDisplayed().performClick()
        compose.waitForIdle()
        compose.onNodeWithText("repo-8").assertIsDisplayed()
        send()
        assertEquals(listOf(folders.last()), starts)
    }

    private fun pickSpecMode() {
        compose.onNodeWithText(NORMAL).performClick()
        compose.onNodeWithText(SPEC).performClick()
        compose.waitForIdle()
        compose.onNodeWithText(SPEC).assertIsDisplayed()
    }

    @Test
    fun aPickedModeGoesWithTheStart() {
        show()
        pickSpecMode()
        send()
        assertEquals(MODE_SPEC, started.last()?.interactionMode)
        assertEquals(listOf("Fix the login race"), messages)
    }

    @Test
    fun aPickATypedFolderAndADraftSurviveRotation() {
        show()
        pickSpecMode()
        openFolders()
        compose.onAllNodes(hasSetTextAction())[1].performTextClearance()
        compose.onAllNodes(hasSetTextAction())[1].performTextInput("/srv/typed")
        closeSheet()
        compose.onAllNodes(hasSetTextAction())[0].performTextInput("half a thought")
        restoration.emulateSavedInstanceStateRestore()
        compose.onNodeWithText("half a thought").assertIsDisplayed()
        compose.onNode(hasContentDescription(SEND)).performClick()
        assertEquals(MODE_SPEC, started.last()?.interactionMode)
        assertEquals(listOf("half a thought"), messages)
        assertEquals(listOf("/srv/typed"), folders)
    }

    @Test
    fun twoSendTapsBeforeTheScreenRedrawsStartOnceAndAFailureGivesTheMessageBack() {
        show()
        compose.onAllNodes(hasSetTextAction())[0].performTextInput("Fix the login race")
        val send = compose.onNode(hasContentDescription(SEND)).fetchSemanticsNode()
        compose.runOnUiThread { repeat(2) { send.config[SemanticsActions.OnClick].action?.invoke() } }
        compose.waitForIdle()
        assertEquals(listOf("Fix the login race"), messages)

        state = NewSessionState.Failed("The machine is not connected.")
        compose.waitForIdle()
        compose.onNodeWithText("Fix the login race").assertIsDisplayed()
    }

    @Test
    fun aStartThatFailsAfterTheUserTypedAgainPutsTheMessageBackAboveTheNewDraft() {
        show()
        send("Fix the login race")
        state = NewSessionState.Creating
        compose.waitForIdle()
        compose.onAllNodes(hasSetTextAction())[0].performTextInput("Also check the logout")
        state = NewSessionState.Failed("The machine is not connected.")
        compose.waitForIdle()
        val draft = compose.onAllNodes(hasSetTextAction())[0].fetchSemanticsNode().config[SemanticsProperties.EditableText].text
        assertEquals("Fix the login race\n\nAlso check the logout", draft)
    }
    private var restoredState: NewSessionState = NewSessionState.Idle
    private var launch = "first launch"

    /** As [show], but the state and the app launch are read only as the screen composes, the way a restored process meets them. */
    private fun showRestorable() {
        restoration.setContent {
            FactoryTheme {
                NewSessionScreen(
                    machines = listOf(box),
                    folders = { it.machine.repoDirs },
                    defaults = { defaults },
                    onLoadDefaults = {},
                    state = restoredState,
                    onStart = { _, _, _, message -> messages += message },
                    appLaunch = launch,
                )
            }
        }
    }

    @Test
    fun aStartTheAppWasKilledDuringComesBackToTheComposerUnsent() {
        showRestorable()
        send("Fix the login race")
        launch = "second launch"
        restoration.emulateSavedInstanceStateRestore()
        compose.onNodeWithText("Fix the login race").assertIsDisplayed()
        assertEquals("nothing is sent again by itself", listOf("Fix the login race"), messages)
    }

    @Test
    fun aStartThatEndedWhileTheScreenWasAwayDoesNotComeBack() {
        showRestorable()
        send("Fix the login race")
        restoration.emulateSavedInstanceStateRestore()
        compose.onNodeWithText("Fix the login race").assertDoesNotExist()
    }
    @Test
    fun aStartThatSucceededWhileAnotherScreenCoveredItDoesNotComeBackAfterTheProcessDies() {
        var covered by mutableStateOf(false)
        var created by mutableStateOf<NewSessionState>(NewSessionState.Idle)
        restoration.setContent {
            val pendingStart = rememberSaveable(saver = PendingStart.Saver) { PendingStart() }
            // As MainActivity settles a start the New session screen did not see end.
            LaunchedEffect(created) { if (created is NewSessionState.Created) pendingStart.clear() }
            val saved = rememberSaveableStateHolder()
            FactoryTheme {
                if (covered) {
                    BasicText("Settings")
                } else {
                    saved.SaveableStateProvider("new session") {
                        NewSessionScreen(
                            machines = listOf(box),
                            folders = { it.machine.repoDirs },
                            defaults = { defaults },
                            onLoadDefaults = {},
                            state = created,
                            onStart = { _, _, _, message -> messages += message },
                            appLaunch = launch,
                            pendingStart = pendingStart,
                        )
                    }
                }
            }
        }
        send("Fix the login race")
        created = NewSessionState.Creating
        compose.waitForIdle()
        covered = true
        compose.waitForIdle()
        created = NewSessionState.Created("box", "s1")
        compose.waitForIdle()
        created = NewSessionState.Idle
        compose.waitForIdle()

        launch = "second launch"
        restoration.emulateSavedInstanceStateRestore()
        covered = false
        compose.waitForIdle()
        compose.onNodeWithText("Fix the login race").assertDoesNotExist()
        assertEquals(listOf("Fix the login race"), messages)
    }
    @Test
    fun eachMachineKeepsItsOwnPicks() {
        val second = MachineUi(Machine("box2", "Second box", Kind.BYOM, "", "", listOf("/repo2"), null, ConnectionMode.RELAY), MachineStatus.Online)
        show(machines = listOf(box, second))
        pickSpecMode()
        openMachines()
        compose.onNodeWithText("Second box").performClick()
        compose.waitForIdle()
        compose.onNodeWithText(NORMAL).assertIsDisplayed()

        openMachines()
        compose.onNodeWithText("Box").performClick()
        compose.waitForIdle()
        compose.onNodeWithText(SPEC).assertIsDisplayed()
        send()
        assertEquals(MODE_SPEC, started.last()?.interactionMode)
    }

    @Test
    fun aFailureStillShowsWhenTheFolderMovedOnWhileTheStartRan() {
        var missing by mutableStateOf(emptySet<String>())
        val machine = MachineUi(Machine("box", "Box", Kind.BYOM, "", "", listOf("/gone", "/repo"), null, ConnectionMode.RELAY), MachineStatus.Online)
        compose.setContent {
            FactoryTheme {
                NewSessionScreen(
                    machines = listOf(machine),
                    folders = { ui -> ui.machine.repoDirs.filter { it !in missing } },
                    defaults = { defaults },
                    onLoadDefaults = {},
                    state = state,
                    onStart = { _, cwd, _, _ -> folders += cwd },
                )
            }
        }
        send()
        state = NewSessionState.Creating
        missing = setOf("/gone")
        compose.waitForIdle()
        compose.onNodeWithText("repo").assertIsDisplayed()
        state = NewSessionState.Failed("The machine is not connected.")
        compose.waitForIdle()
        assertEquals(listOf("/gone"), folders)
        compose.onNodeWithText("Could not start the session. The machine is not connected.").assertIsDisplayed()
        compose.onNodeWithText("Fix the login race").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "w320dp-h640dp")
    fun aLongMachineNameLeavesTheFolderChipRoomToOpen() {
        // Robolectric measures text at about 1px a character, so the name is long enough to overflow there too.
        val long = MachineUi(Machine("box", "Development workstation for the Android application ".repeat(8), Kind.BYOM, "", "", listOf("/repo"), null, ConnectionMode.RELAY), MachineStatus.Online)
        show(machines = listOf(long))
        val chip = compose.onNodeWithTag(NEW_SESSION_FOLDER_TAG).fetchSemanticsNode().boundsInRoot
        assertTrue("the folder chip has no width", chip.width > 0f)
        openFolders()
        assertTrue("the folder sheet did not open", compose.onAllNodesWithText("/repo").fetchSemanticsNodes().isNotEmpty())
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
        val opus55 = ModelInfo("claude-opus-5-5", "Opus 5.5", "Opus 5.5", "anthropic", tokenMultiplier = 1.6)
        val opus5 = ModelInfo("claude-opus-5", "Opus 5", "Opus 5", "anthropic", tokenMultiplier = 2.0)
        val legacy = SessionDefaults(SessionSettings(opus55.id, "high", interactionMode = MODE_NORMAL, autonomyLevel = "low"), listOf(opus55, opus5))
        compose.setContent {
            FactoryTheme {
                NewSessionScreen(
                    machines = listOf(box),
                    folders = { it.machine.repoDirs },
                    defaults = { legacy },
                    onLoadDefaults = {},
                    state = NewSessionState.Idle,
                    onStart = { _, _, settings, _ -> started += settings },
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
        compose.waitForIdle()
        assertEquals(listOf("box" to opus5.id), keeps)
        send()
        assertEquals(opus5.id, started.last()?.modelId)

        compose.onNodeWithText("Opus 5").performClick()
        compose.onNodeWithText("Opus 5.5").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Opus 5.5").performClick()
        compose.onNodeWithText("Show legacy models (1)").performClick()
        compose.onNodeWithText("Opus 5").performClick()
        compose.waitForIdle()
        assertEquals(0, compose.onAllNodesWithText("Keep using legacy").fetchSemanticsNodes().size)
        send()
        assertEquals(opus5.id, started.last()?.modelId)
        assertEquals(1, keeps.size)
    }

    @Test
    fun theBackdropOverAPickerClosesItWithoutStarting() {
        show()
        compose.onNodeWithText(NORMAL).performClick()
        compose.onAllNodesWithText(SPEC).onLast().assertIsDisplayed()

        closeSheet()
        compose.onNodeWithText(SPEC).assertDoesNotExist()
        compose.onNodeWithText("What should we work on?").assertIsDisplayed()
        assertEquals(emptyList<SessionSettings?>(), started)
    }

    private companion object {
        const val NORMAL = "Normal Mode"
        const val SPEC = "Spec Mode"
        const val SEND = "Send"
    }
}
