package dev.parthd.android.chat

import dev.parthd.android.MachineId
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.unit.dp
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
import dev.parthd.android.machines.MachineProjectPicker
import dev.parthd.android.machines.MachineStatus
import dev.parthd.android.machines.MachineUi
import dev.parthd.android.ui.components.BottomSheet
import dev.parthd.android.ui.theme.FactoryTheme
import dev.parthd.protocol.ModelInfo
import dev.parthd.protocol.NonBlankString
import dev.parthd.protocol.SessionSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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

    private var turn by mutableStateOf<FirstTurn?>(null)
    private val started = mutableListOf<SessionSettings?>()
    private val messages = mutableListOf<String>()
    private val folders = mutableListOf<String>()

    private val restoration = StateRestorationTester(compose)

    private val box = MachineUi(Machine(MachineId("box"), "Box", Kind.BYOM, "", "", listOf("/repo"), null, ConnectionMode.RELAY), MachineStatus.Online)
    private val defaults = SessionDefaults(
        SessionSettings("m1", "high", interactionMode = MODE_NORMAL, autonomyLevel = "low"),
        listOf(ModelInfo("m1", NonBlankString("Model One"), supportedReasoningEfforts = listOf("low", "high"))),
    )

    private fun show(machines: List<MachineUi> = listOf(box)) {
        restoration.setContent {
            FactoryTheme {
                NewSessionScreen(
                    machines = machines,
                    folders = { it.machine.repoDirs },
                    defaults = { defaults },
                    onLoadDefaults = {},
                    turn = turn,
                    onStart = { _, cwd, settings, message, _ ->
                        started += settings
                        messages += message
                        folders += cwd
                        true
                    },
                )
            }
        }
    }

    private fun creating(cwd: String = "/repo") = FirstTurn("a1", "Fix the login race", "box", cwd, phase = FirstTurnPhase.Creating("s1"))

    private fun failed(machineId: String = "box", cwd: String = "/repo") =
        FirstTurn("a1", "Fix the login race", machineId, cwd, phase = FirstTurnPhase.Failed("The machine is not connected."))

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

    private fun addCustomFolder(path: String) {
        compose.onNodeWithText("Add new project").performScrollTo().performClick()
        compose.waitForIdle()
        compose.onAllNodes(hasSetTextAction()).onLast().performScrollTo().performTextInput(path)
        compose.onNodeWithText("Save").performScrollTo().performClick()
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
                    turn = turn,
                    onStart = { machineId, cwd, _, message, _ ->
                        starts += listOf(machineId.value, cwd, message)
                        true
                    },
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
        turn = creating()
        compose.onNodeWithText("Initializing Session").assertIsDisplayed()
        turn = failed()
        compose.waitForIdle()
        compose.onNodeWithText("Could not start the session. The machine is not connected.").assertIsDisplayed()
        compose.onNodeWithText("Fix the login race").assertIsDisplayed()

        openFolders()
        addCustomFolder("/elsewhere")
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
        val machine = MachineUi(Machine(MachineId("box"), "Box", Kind.BYOM, "", "", listOf("/gone", "/repo"), null, ConnectionMode.RELAY), MachineStatus.Online)
        compose.setContent {
            FactoryTheme {
                NewSessionScreen(
                    machines = listOf(machine),
                    folders = { ui -> ui.machine.repoDirs.filter { it !in missing } },
                    defaults = { null },
                    onLoadDefaults = {},
                    turn = null,
                    onStart = { _, cwd, _, _, _ ->
                        folders += cwd
                        true
                    },
                    onCheckFolders = { checked += it.machine.id.value },
                )
            }
        }
        assertEquals(listOf("box"), checked)

        missing = setOf("/gone")
        compose.waitForIdle()
        compose.onNodeWithText("repo").assertIsDisplayed()
        send()

        openFolders()
        addCustomFolder("/gone")
        missing = emptySet()
        compose.waitForIdle()
        missing = setOf("/gone")
        compose.waitForIdle()
        send()
        assertEquals(listOf("/repo", "/gone"), folders)
    }

    @Test
    fun theFolderFollowsTheMachineWhenThePickedOneGoesOffline() {
        val home = MachineUi(Machine(MachineId("home"), "cachyos", Kind.BYOM, "", "", listOf("/home/parthd"), null, ConnectionMode.RELAY), MachineStatus.Online)
        val computer = MachineUi(Machine(MachineId("dc"), "aevum", Kind.MANAGED, "", "", listOf("/home/factory-user/repo", "/home/factory-user"), null, ConnectionMode.RELAY), MachineStatus.Online)
        var online by mutableStateOf(listOf(home, computer))
        val starts = mutableListOf<Pair<String, String>>()
        compose.setContent {
            FactoryTheme {
                NewSessionScreen(
                    machines = online,
                    folders = { it.machine.repoDirs },
                    defaults = { null },
                    onLoadDefaults = {},
                    turn = null,
                    onStart = { machineId, cwd, _, _, _ ->
                        starts += machineId.value to cwd
                        true
                    },
                )
            }
        }
        openMachines()
        compose.onNodeWithText("aevum").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("factory-user").performClick()
        compose.waitForIdle()
        send()

        online = listOf(home)
        compose.waitForIdle()
        send()
        assertEquals(listOf("dc" to "/home/factory-user", "home" to "/home/parthd"), starts)
    }

    @Test
    fun aFolderTypedForAMachineComesBackWhenItDropsOutAndReturns() {
        val home = MachineUi(Machine(MachineId("home"), "cachyos", Kind.BYOM, "", "", listOf("/home/parthd"), null, ConnectionMode.RELAY), MachineStatus.Online)
        val computer = MachineUi(Machine(MachineId("dc"), "aevum", Kind.MANAGED, "", "", listOf("/home/factory-user"), null, ConnectionMode.RELAY), MachineStatus.Online)
        var online by mutableStateOf(listOf(home, computer))
        val starts = mutableListOf<Pair<String, String>>()
        compose.setContent {
            FactoryTheme {
                NewSessionScreen(
                    machines = online,
                    folders = { it.machine.repoDirs },
                    defaults = { null },
                    onLoadDefaults = {},
                    turn = null,
                    onStart = { machineId, cwd, _, _, _ ->
                        starts += machineId.value to cwd
                        true
                    },
                )
            }
        }
        openMachines()
        compose.onNodeWithText("aevum").performClick()
        compose.waitForIdle()
        addCustomFolder("/srv/typed")

        online = listOf(home)
        compose.waitForIdle()
        online = listOf(home, computer)
        compose.waitForIdle()
        send()
        assertEquals(listOf("dc" to "/srv/typed"), starts)
    }

    @Test
    fun aLongFolderListScrollsInsideItsSheet() {
        val folders = (1..16).map { "/srv/projects/repo-$it" }
        val machine = MachineUi(Machine(MachineId("box"), "Box", Kind.BYOM, "", "", folders, null, ConnectionMode.RELAY), MachineStatus.Online)
        val starts = mutableListOf<String>()
        compose.setContent {
            FactoryTheme {
                NewSessionScreen(
                    machines = listOf(machine),
                    folders = { it.machine.repoDirs },
                    defaults = { defaults },
                    onLoadDefaults = {},
                    turn = null,
                    onStart = { _, cwd, _, _, _ ->
                        starts += cwd
                        true
                    },
                )
            }
        }
        openFolders()
        // The sheet's catch-all click merges its content into one node, so scroll inside the sheet's own viewport.
        compose.onNodeWithText("repo-16", useUnmergedTree = true).performScrollTo().assertIsDisplayed().performClick()
        compose.waitForIdle()
        compose.onNodeWithText("repo-16").assertIsDisplayed()
        openFolders()
        compose.waitForIdle()
        compose.onNodeWithText("Search", useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithText("repo-1", useUnmergedTree = true).assertIsDisplayed()
        closeSheet()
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
        addCustomFolder("/srv/typed")
        compose.onAllNodes(hasSetTextAction())[0].performTextInput("half a thought")
        restoration.emulateSavedInstanceStateRestore()
        compose.onNodeWithText("half a thought").assertIsDisplayed()
        compose.onNode(hasContentDescription(SEND)).performClick()
        assertEquals(MODE_SPEC, started.last()?.interactionMode)
        assertEquals(listOf("half a thought"), messages)
        assertEquals(listOf("/srv/typed"), folders)
    }

    @Test
    fun perMachineFoldersSurviveRotationAcrossTwoMachines() {
        val secondBox = MachineUi(Machine(MachineId("box-2"), "Second box", Kind.BYOM, "", "", listOf("/work"), null, ConnectionMode.RELAY), MachineStatus.Online)
        show(listOf(box, secondBox))
        openFolders()
        addCustomFolder("/srv/typed")

        openMachines()
        compose.onNodeWithText("Second box").performClick()
        closeSheet()
        compose.onNodeWithText("work").assertIsDisplayed()

        restoration.emulateSavedInstanceStateRestore()
        compose.waitForIdle()
        compose.onNodeWithText("work").assertIsDisplayed()

        openMachines()
        compose.onNodeWithText("Box").performClick()
        closeSheet()
        compose.onNodeWithText("typed").assertIsDisplayed()

        send()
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

        turn = failed()
        compose.waitForIdle()
        compose.onNodeWithText("Fix the login race").assertIsDisplayed()
    }

    @Test
    fun aStartThatFailsAfterTheUserTypedAgainShowsTheMessageAsASeparateRowWithoutMerging() {
        show()
        send("Fix the login race")
        turn = creating()
        compose.waitForIdle()
        compose.onAllNodes(hasSetTextAction())[0].performTextInput("Also check the logout")
        turn = failed()
        compose.waitForIdle()
        val draft = compose.onAllNodes(hasSetTextAction())[0].fetchSemanticsNode().config[SemanticsProperties.EditableText].text
        assertEquals("Also check the logout", draft)
        compose.onNodeWithText("Fix the login race").assertIsDisplayed()
        compose.onNodeWithText("Retry").assertIsDisplayed()
        compose.onNodeWithText("Discard").assertIsDisplayed()
    }

    @Test
    fun aTryThatFailedBeforeTheScreenCameUpComesBackOnItsMachineAndFolder() {
        val second = MachineUi(Machine(MachineId("box2"), "Second box", Kind.BYOM, "", "", listOf("/repo2"), null, ConnectionMode.RELAY), MachineStatus.Online)
        turn = failed(machineId = "box2", cwd = "/srv/typed")
        val starts = mutableListOf<List<String>>()
        compose.setContent {
            FactoryTheme {
                NewSessionScreen(listOf(box, second), { it.machine.repoDirs }, { defaults }, {}, turn, { machineId, cwd, _, message, _ ->
                    starts += listOf(machineId.value, cwd, message)
                    true
                })
            }
        }
        compose.waitForIdle()
        compose.onNodeWithText("Fix the login race").assertIsDisplayed()
        compose.onNodeWithText("Second box").assertIsDisplayed()
        compose.onNodeWithText("typed").assertIsDisplayed()
        compose.onNode(hasContentDescription(SEND)).performClick()
        assertEquals(listOf(listOf("box2", "/srv/typed", "Fix the login race")), starts)
    }

    @Test
    fun aMessageGivenBackOnceAndClearedStaysOutOfTheComposerAcrossRotationAndWaitsAsItsOwnRow() {
        show()
        send("Fix the login race")
        turn = failed()
        compose.waitForIdle()
        compose.onNodeWithText("Fix the login race").assertIsDisplayed()
        compose.onAllNodes(hasSetTextAction())[0].performTextClearance()
        restoration.emulateSavedInstanceStateRestore()
        compose.waitForIdle()
        val draft = compose.onAllNodes(hasSetTextAction())[0].fetchSemanticsNode().config[SemanticsProperties.EditableText].text
        assertEquals("the composer is not filled a second time", "", draft)
        compose.onNodeWithText("Fix the login race").assertIsDisplayed()
        compose.onNodeWithText("Retry").assertIsDisplayed()
        assertEquals(listOf("Fix the login race"), messages)
    }

    @Test
    fun eachMachineKeepsItsOwnPicks() {
        val second = MachineUi(Machine(MachineId("box2"), "Second box", Kind.BYOM, "", "", listOf("/repo2"), null, ConnectionMode.RELAY), MachineStatus.Online)
        show(machines = listOf(box, second))
        pickSpecMode()
        openMachines()
        compose.onNodeWithText("Second box").performClick()
        closeSheet()
        compose.onNodeWithText(NORMAL).assertIsDisplayed()

        openMachines()
        compose.onNodeWithText("Box").performClick()
        closeSheet()
        compose.onNodeWithText(SPEC).assertIsDisplayed()
        send()
        assertEquals(MODE_SPEC, started.last()?.interactionMode)
    }

    @Test
    fun aFailureStillShowsWhenTheFolderMovedOnWhileTheStartRan() {
        var missing by mutableStateOf(emptySet<String>())
        val machine = MachineUi(Machine(MachineId("box"), "Box", Kind.BYOM, "", "", listOf("/gone", "/repo"), null, ConnectionMode.RELAY), MachineStatus.Online)
        compose.setContent {
            FactoryTheme {
                NewSessionScreen(
                    machines = listOf(machine),
                    folders = { ui -> ui.machine.repoDirs.filter { it !in missing } },
                    defaults = { defaults },
                    onLoadDefaults = {},
                    turn = turn,
                    onStart = { _, cwd, _, _, _ ->
                        folders += cwd
                        true
                    },
                )
            }
        }
        send()
        turn = creating(cwd = "/gone")
        missing = setOf("/gone")
        compose.waitForIdle()
        compose.onNodeWithText("repo").assertIsDisplayed()
        turn = failed(cwd = "/gone")
        compose.waitForIdle()
        assertEquals(listOf("/gone"), folders)
        compose.onNodeWithText("Could not start the session. The machine is not connected.").assertIsDisplayed()
        compose.onNodeWithText("Fix the login race").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "w320dp-h640dp")
    fun aLongMachineNameLeavesTheFolderChipRoomToOpen() {
        // Robolectric measures text at about 1px a character, so the name is long enough to overflow there too.
        val long = MachineUi(Machine(MachineId("box"), "Development workstation for the Android application ".repeat(8), Kind.BYOM, "", "", listOf("/repo"), null, ConnectionMode.RELAY), MachineStatus.Online)
        show(machines = listOf(long))
        val chip = compose.onNodeWithTag(NEW_SESSION_FOLDER_TAG).fetchSemanticsNode().boundsInRoot
        assertTrue("the folder chip has no width", chip.width > 0f)
        openFolders()
        assertTrue("the combined picker sheet did not open", compose.onAllNodesWithText("Add new project").fetchSemanticsNodes().isNotEmpty())
    }

    @Test
    fun theModelChipShowsItsNameAndOpensTheModelSheet() {
        show()
        compose.onNodeWithText("Model One").assertIsDisplayed().performClick()
        compose.onNodeWithText("Search Models").assertIsDisplayed()
    }

    @Test
    fun keepingALegacyModelPicksItForTheMachineAndTheNextPickAsksNoMore() {
        var kept by mutableStateOf(emptyList<String>())
        val keeps = mutableListOf<Pair<String, String>>()
        val opus55 = ModelInfo("claude-opus-5-5", NonBlankString("Opus 5.5"), NonBlankString("Opus 5.5"), "anthropic", tokenMultiplier = 1.6)
        val opus5 = ModelInfo("claude-opus-5", NonBlankString("Opus 5"), NonBlankString("Opus 5"), "anthropic", tokenMultiplier = 2.0)
        val legacy = SessionDefaults(SessionSettings(opus55.id, "high", interactionMode = MODE_NORMAL, autonomyLevel = "low"), listOf(opus55, opus5))
        compose.setContent {
            FactoryTheme {
                NewSessionScreen(
                    machines = listOf(box),
                    folders = { it.machine.repoDirs },
                    defaults = { legacy },
                    onLoadDefaults = {},
                    turn = null,
                    onStart = { _, _, settings, _, _ ->
                        started += settings
                        true
                    },
                    legacyOverrides = { if (it == MachineId("box")) kept else emptyList() },
                    onKeepLegacy = { machineId, model ->
                        keeps += machineId.value to model.id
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
    fun anUnpickedDefaultFollowsFreshDefaultsAfterAnotherFieldWasPicked() {
        var current by mutableStateOf(
            SessionDefaults(
                SessionSettings("m1", "high", interactionMode = MODE_NORMAL, autonomyLevel = "high"),
                listOf(ModelInfo("m1", NonBlankString("Model One"), supportedReasoningEfforts = listOf("low", "high"))),
            ),
        )
        restoration.setContent {
            FactoryTheme {
                NewSessionScreen(
                    machines = listOf(box),
                    folders = { it.machine.repoDirs },
                    defaults = { current },
                    onLoadDefaults = {},
                    turn = null,
                    onStart = { _, _, settings, _, _ ->
                        started += settings
                        true
                    },
                )
            }
        }

        compose.onNode(hasContentDescription("Reasoning Level: High")).performClick()
        compose.waitForIdle()
        compose.onNode(hasContentDescription("Reasoning Level: Low")).assertIsDisplayed()

        current = current.copy(settings = current.settings.copy(autonomyLevel = "off"))
        restoration.emulateSavedInstanceStateRestore()
        compose.waitForIdle()
        compose.onNode(hasContentDescription("Reasoning Level: Low")).assertIsDisplayed()
        compose.onNode(hasContentDescription("Autonomy: Off", substring = true)).assertIsDisplayed()
        send()

        val sent = started.last()
        assertEquals("", sent?.modelId)
        assertEquals("low", sent?.reasoningEffort)
        assertNull(sent?.autonomyLevel)
        assertNull(sent?.interactionMode)
    }

    @Test
    fun aReasoningChangeForcedByAModelPickCountsAsAPickWhileUntouchedFieldsFollowDefaults() {
        val m1 = ModelInfo("m1", NonBlankString("Model One"), supportedReasoningEfforts = listOf("low", "high"), defaultReasoningEffort = "high")
        val m2 = ModelInfo("m2", NonBlankString("Model Two"), supportedReasoningEfforts = listOf("low", "medium"), defaultReasoningEffort = "medium")
        var current by mutableStateOf(
            SessionDefaults(
                SessionSettings("m1", "high", interactionMode = MODE_NORMAL, autonomyLevel = "high"),
                listOf(m1, m2),
            ),
        )
        compose.setContent {
            FactoryTheme {
                NewSessionScreen(
                    machines = listOf(box),
                    folders = { it.machine.repoDirs },
                    defaults = { current },
                    onLoadDefaults = {},
                    turn = null,
                    onStart = { _, _, settings, _, _ ->
                        started += settings
                        true
                    },
                )
            }
        }

        compose.onNodeWithText("Model One").performClick()
        compose.onNodeWithText("Model Two").performClick()
        compose.waitForIdle()

        current = current.copy(settings = current.settings.copy(reasoningEffort = "low", autonomyLevel = "off"))
        compose.waitForIdle()
        compose.onNodeWithText("Model Two").assertIsDisplayed()
        compose.onNode(hasContentDescription("Reasoning Level: Medium")).assertIsDisplayed()
        compose.onNode(hasContentDescription("Autonomy: Off", substring = true)).assertIsDisplayed()
        send()

        val sent = started.last()
        assertEquals("m2", sent?.modelId)
        assertEquals("medium", sent?.reasoningEffort)
        assertNull(sent?.autonomyLevel)
        assertNull(sent?.interactionMode)
    }

    @Test
    fun restoredPicksStillGoWithStartBeforeDefaultsLoad() {
        var current by mutableStateOf<SessionDefaults?>(
            SessionDefaults(
                SessionSettings("m1", "high", interactionMode = MODE_NORMAL, autonomyLevel = "high"),
                listOf(ModelInfo("m1", NonBlankString("Model One"), supportedReasoningEfforts = listOf("low", "high"))),
            ),
        )
        restoration.setContent {
            FactoryTheme {
                NewSessionScreen(
                    machines = listOf(box),
                    folders = { it.machine.repoDirs },
                    defaults = { current },
                    onLoadDefaults = {},
                    turn = null,
                    onStart = { _, _, settings, _, _ ->
                        started += settings
                        true
                    },
                )
            }
        }

        pickSpecMode()
        current = null
        restoration.emulateSavedInstanceStateRestore()
        compose.waitForIdle()
        send()

        val sent = started.last()
        assertEquals(MODE_SPEC, sent?.interactionMode)
        assertEquals("", sent?.modelId)
        assertEquals("", sent?.reasoningEffort)
        assertNull(sent?.autonomyLevel)
    }

    @Test
    fun aPickedModelRemovedFromFreshDefaultsFallsBackToFreshDefaults() {
        val m1 = ModelInfo("m1", NonBlankString("Model One"), supportedReasoningEfforts = listOf("low", "high"), defaultReasoningEffort = "high")
        val m2 = ModelInfo("m2", NonBlankString("Model Two"), supportedReasoningEfforts = listOf("low", "medium"), defaultReasoningEffort = "medium")
        val m3 = ModelInfo("m3", NonBlankString("Model Three"), supportedReasoningEfforts = listOf("low", "high"), defaultReasoningEffort = "high")
        var current by mutableStateOf(
            SessionDefaults(
                SessionSettings("m1", "high", interactionMode = MODE_NORMAL, autonomyLevel = "high"),
                listOf(m1, m2),
            ),
        )
        compose.setContent {
            FactoryTheme {
                NewSessionScreen(
                    machines = listOf(box),
                    folders = { it.machine.repoDirs },
                    defaults = { current },
                    onLoadDefaults = {},
                    turn = null,
                    onStart = { _, _, settings, _, _ ->
                        started += settings
                        true
                    },
                )
            }
        }

        compose.onNodeWithText("Model One").performClick()
        compose.onNodeWithText("Model Two").performClick()
        compose.waitForIdle()

        current = SessionDefaults(
            SessionSettings("m3", "low", interactionMode = MODE_NORMAL, autonomyLevel = "off"),
            listOf(m1, m3),
        )
        compose.waitForIdle()
        compose.onNodeWithText("Model Three").assertIsDisplayed()
        compose.onNode(hasContentDescription("Reasoning Level: Low")).assertIsDisplayed()
        compose.onNode(hasContentDescription("Autonomy: Off", substring = true)).assertIsDisplayed()
        send()

        assertNull(started.last())
    }

    @Test
    fun anIncompatibleReasoningPickFallsBackToTheMachineDefaultForANewDefaultModel() {
        val m1 = ModelInfo("m1", NonBlankString("Model One"), supportedReasoningEfforts = listOf("low", "high"), defaultReasoningEffort = "high")
        val m2 = ModelInfo("m2", NonBlankString("Model Two"), supportedReasoningEfforts = listOf("medium", "xhigh"), defaultReasoningEffort = "medium")
        var current by mutableStateOf(
            SessionDefaults(
                SessionSettings("m1", "high", interactionMode = MODE_NORMAL, autonomyLevel = "high"),
                listOf(m1, m2),
            ),
        )
        compose.setContent {
            FactoryTheme {
                NewSessionScreen(
                    machines = listOf(box),
                    folders = { it.machine.repoDirs },
                    defaults = { current },
                    onLoadDefaults = {},
                    turn = null,
                    onStart = { _, _, settings, _, _ ->
                        started += settings
                        true
                    },
                )
            }
        }

        compose.onNode(hasContentDescription("Reasoning Level: High")).performClick()
        compose.waitForIdle()

        current = current.copy(settings = current.settings.copy(modelId = "m2", reasoningEffort = "xhigh"))
        compose.waitForIdle()
        compose.onNodeWithText("Model Two").assertIsDisplayed()
        compose.onNode(hasContentDescription("Reasoning Level: Extra High")).assertIsDisplayed()
        send()

        assertNull(started.last())
    }

    @Test
    fun anExplicitReasoningPickSurvivesWhenAPickedModelDisappearsAndTheFallbackSupportsIt() {
        val m1 = ModelInfo("m1", NonBlankString("Model One"), supportedReasoningEfforts = listOf("low", "high"), defaultReasoningEffort = "high")
        val m2 = ModelInfo("m2", NonBlankString("Model Two"), supportedReasoningEfforts = listOf("low", "medium"), defaultReasoningEffort = "medium")
        val m3 = ModelInfo("m3", NonBlankString("Model Three"), supportedReasoningEfforts = listOf("low", "high"), defaultReasoningEffort = "high")
        var current by mutableStateOf(
            SessionDefaults(
                SessionSettings("m1", "high", interactionMode = MODE_NORMAL, autonomyLevel = "high"),
                listOf(m1, m2),
            ),
        )
        compose.setContent {
            FactoryTheme {
                NewSessionScreen(
                    machines = listOf(box),
                    folders = { it.machine.repoDirs },
                    defaults = { current },
                    onLoadDefaults = {},
                    turn = null,
                    onStart = { _, _, settings, _, _ ->
                        started += settings
                        true
                    },
                )
            }
        }

        compose.onNodeWithText("Model One").performClick()
        compose.onNodeWithText("Model Two").performClick()
        compose.waitForIdle()
        compose.onNode(hasContentDescription("Reasoning Level: Medium")).performClick()
        compose.waitForIdle()
        compose.onNode(hasContentDescription("Reasoning Level: Low")).assertIsDisplayed()

        current = SessionDefaults(
            SessionSettings("m3", "high", interactionMode = MODE_NORMAL, autonomyLevel = "high"),
            listOf(m1, m3),
        )
        compose.waitForIdle()
        compose.onNodeWithText("Model Three").assertIsDisplayed()
        compose.onNode(hasContentDescription("Reasoning Level: Low")).assertIsDisplayed()
        send()

        val sent = started.last()
        assertEquals("", sent?.modelId)
        assertEquals("low", sent?.reasoningEffort)
        assertNull(sent?.autonomyLevel)
    }

    @Test
    fun anIncompatibleExplicitReasoningPickFallsBackToSavedDefaultWhenFallbackModelHasNoCatalogDefault() {
        val m1 = ModelInfo("m1", NonBlankString("Model One"), supportedReasoningEfforts = listOf("low", "high"), defaultReasoningEffort = "high")
        val m2 = ModelInfo("m2", NonBlankString("Model Two"), supportedReasoningEfforts = listOf("low", "medium"), defaultReasoningEffort = "medium")
        val m3 = ModelInfo("m3", NonBlankString("Model Three"), supportedReasoningEfforts = listOf("low", "high"), defaultReasoningEffort = null)
        var current by mutableStateOf(
            SessionDefaults(
                SessionSettings("m1", "high", interactionMode = MODE_NORMAL, autonomyLevel = "high"),
                listOf(m1, m2),
            ),
        )
        compose.setContent {
            FactoryTheme {
                NewSessionScreen(
                    machines = listOf(box),
                    folders = { it.machine.repoDirs },
                    defaults = { current },
                    onLoadDefaults = {},
                    turn = null,
                    onStart = { _, _, settings, _, _ ->
                        started += settings
                        true
                    },
                )
            }
        }

        compose.onNodeWithText("Model One").performClick()
        compose.onNodeWithText("Model Two").performClick()
        compose.waitForIdle()
        compose.onNode(hasContentDescription("Reasoning Level: Medium")).performClick()
        compose.waitForIdle()
        compose.onNode(hasContentDescription("Reasoning Level: Low")).performClick()
        compose.waitForIdle()
        compose.onNode(hasContentDescription("Reasoning Level: Medium")).assertIsDisplayed()

        current = SessionDefaults(
            SessionSettings("m3", "high", interactionMode = MODE_NORMAL, autonomyLevel = "high"),
            listOf(m1, m3),
        )
        compose.waitForIdle()
        compose.onNodeWithText("Model Three").assertIsDisplayed()
        compose.onNode(hasContentDescription("Reasoning Level: High")).assertIsDisplayed()
        send()

        assertNull(started.last())
    }

    @Test
    fun pickingAModelThatSupportsAnEarlierExplicitReasoningPickKeepsThatPick() {
        val m1 = ModelInfo("m1", NonBlankString("Model One"), supportedReasoningEfforts = listOf("low", "high"), defaultReasoningEffort = "high")
        val m2 = ModelInfo("m2", NonBlankString("Model Two"), supportedReasoningEfforts = listOf("medium", "xhigh"), defaultReasoningEffort = "medium")
        var current by mutableStateOf(
            SessionDefaults(
                SessionSettings("m1", "high", interactionMode = MODE_NORMAL, autonomyLevel = "high"),
                listOf(m1, m2),
            ),
        )
        compose.setContent {
            FactoryTheme {
                NewSessionScreen(
                    machines = listOf(box),
                    folders = { it.machine.repoDirs },
                    defaults = { current },
                    onLoadDefaults = {},
                    turn = null,
                    onStart = { _, _, settings, _, _ ->
                        started += settings
                        true
                    },
                )
            }
        }

        compose.onNode(hasContentDescription("Reasoning Level: High")).performClick()
        compose.waitForIdle()
        compose.onNode(hasContentDescription("Reasoning Level: Low")).assertIsDisplayed()

        current = current.copy(settings = current.settings.copy(modelId = "m2", reasoningEffort = "xhigh"))
        compose.waitForIdle()
        compose.onNodeWithText("Model Two").performClick()
        compose.onNodeWithText("Model One").performClick()
        compose.waitForIdle()
        send()

        val sent = started.last()
        assertEquals("m1", sent?.modelId)
        assertEquals("low", sent?.reasoningEffort)
        assertNull(sent?.autonomyLevel)
    }

    @Test
    fun anIncompatibleReasoningPickFallsBackToTheModelDefaultWhenTheFreshDefaultEffortIsUnsupported() {
        val m1 = ModelInfo("m1", NonBlankString("Model One"), supportedReasoningEfforts = listOf("low", "high"), defaultReasoningEffort = "high")
        val m2 = ModelInfo("m2", NonBlankString("Model Two"), supportedReasoningEfforts = listOf("medium", "xhigh"), defaultReasoningEffort = "medium")
        var current by mutableStateOf(
            SessionDefaults(
                SessionSettings("m1", "high", interactionMode = MODE_NORMAL, autonomyLevel = "high"),
                listOf(m1, m2),
            ),
        )
        compose.setContent {
            FactoryTheme {
                NewSessionScreen(
                    machines = listOf(box),
                    folders = { it.machine.repoDirs },
                    defaults = { current },
                    onLoadDefaults = {},
                    turn = null,
                    onStart = { _, _, settings, _, _ ->
                        started += settings
                        true
                    },
                )
            }
        }

        compose.onNode(hasContentDescription("Reasoning Level: High")).performClick()
        compose.waitForIdle()

        current = current.copy(settings = current.settings.copy(modelId = "m2", reasoningEffort = "low"))
        compose.waitForIdle()
        compose.onNodeWithText("Model Two").assertIsDisplayed()
        compose.onNode(hasContentDescription("Reasoning Level: Medium")).assertIsDisplayed()
        send()

        assertNull(started.last())
    }

    @Test
    fun aNoOpAutonomyTapDoesNotPinAutonomyAgainstFreshDefaults() {
        var current by mutableStateOf(
            SessionDefaults(
                SessionSettings(
                    "m1",
                    "high",
                    interactionMode = MODE_NORMAL,
                    autonomyLevel = "high",
                    availableAutonomyLevels = listOf("high"),
                ),
                listOf(ModelInfo("m1", NonBlankString("Model One"), supportedReasoningEfforts = listOf("low", "high"))),
            ),
        )
        restoration.setContent {
            FactoryTheme {
                NewSessionScreen(
                    machines = listOf(box),
                    folders = { it.machine.repoDirs },
                    defaults = { current },
                    onLoadDefaults = {},
                    turn = null,
                    onStart = { _, _, settings, _, _ ->
                        started += settings
                        true
                    },
                )
            }
        }

        compose.onNodeWithText("Autonomy").performClick()
        compose.onNodeWithText("High").performClick()
        compose.waitForIdle()
        compose.onNode(hasContentDescription("Autonomy: High", substring = true)).performClick()
        compose.waitForIdle()

        current = current.copy(
            settings = current.settings.copy(autonomyLevel = "off", availableAutonomyLevels = listOf("off", "high")),
        )
        restoration.emulateSavedInstanceStateRestore()
        compose.waitForIdle()
        compose.onNode(hasContentDescription("Autonomy: Off", substring = true)).assertIsDisplayed()
        send()

        assertNull(started.last())
    }

    @Test
    fun combinedPickerSearchesProjectsSwitchesMachinesAndAddsCustomProject() {
        val local = MachineUi(Machine(MachineId("m-local"), "Local", Kind.BYOM, "", "", listOf("/workspace/anDroid", "/workspace/forge"), null, ConnectionMode.RELAY), MachineStatus.Online)
        val cloud = MachineUi(Machine(MachineId("m-cloud"), "Cloud", Kind.MANAGED, "", "", listOf("/workspace/nebula", "/workspace/orbit"), null, ConnectionMode.RELAY), MachineStatus.Online)
        val starts = mutableListOf<Pair<String, String>>()
        compose.setContent {
            FactoryTheme {
                NewSessionScreen(
                    machines = listOf(local, cloud),
                    folders = { it.machine.repoDirs },
                    defaults = { defaults },
                    onLoadDefaults = {},
                    turn = null,
                    onStart = { machineId, cwd, _, _, _ ->
                        starts += machineId.value to cwd
                        true
                    },
                )
            }
        }
        openFolders()
        compose.onAllNodes(hasSetTextAction())[1].performTextInput("forge")
        compose.waitForIdle()
        compose.onAllNodesWithText("forge").onLast().performClick()
        compose.waitForIdle()
        compose.onNodeWithText("forge").assertIsDisplayed()

        openMachines()
        compose.onNodeWithText("Cloud").performClick()
        compose.waitForIdle()
        compose.onAllNodesWithText("nebula").onLast().assertIsDisplayed()
        // Blank custom path keeps Save disabled and leaves the sheet open.
        compose.onNodeWithText("Add new project").performScrollTo().performClick()
        compose.waitForIdle()
        compose.onAllNodes(hasSetTextAction()).onLast().performScrollTo().performTextInput("   ")
        compose.onNodeWithText("Save").performScrollTo().performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Save").assertIsDisplayed()

        compose.onAllNodes(hasSetTextAction()).onLast().performTextClearance()
        compose.onAllNodes(hasSetTextAction()).onLast().performTextInput("/workspace/custom-cloud")
        compose.onNodeWithText("Save").performScrollTo().performClick()
        compose.waitForIdle()
        compose.onNodeWithText("custom-cloud").assertIsDisplayed()

        // Switching to Local and back to Cloud preserves both machines' folders via rememberMachineFolder.
        openMachines()
        compose.onNodeWithText("Local").performClick()
        closeSheet()
        compose.onNodeWithText("forge").assertIsDisplayed()

        openMachines()
        compose.onNodeWithText("Cloud").performClick()
        closeSheet()
        compose.onNodeWithText("custom-cloud").assertIsDisplayed()

        send()
        assertEquals(listOf("m-cloud" to "/workspace/custom-cloud"), starts)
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

    private fun assertFullyVisibleInViewport(label: String, node: androidx.compose.ui.semantics.SemanticsNode, viewportBottomPx: Float) {
        val unclippedTop = node.positionInRoot.y
        val unclippedBottom = unclippedTop + node.size.height
        val clipped = node.boundsInRoot
        assertTrue(
            "$label must be non-empty and unclipped inside 0..$viewportBottomPx (unclipped=${unclippedTop}..${unclippedBottom}, clipped=${clipped.top}..${clipped.bottom}, size=${node.size.height})",
            node.size.height > 0 &&
                unclippedTop >= -1f &&
                unclippedBottom <= viewportBottomPx + 1f &&
                clipped.height >= node.size.height - 1f,
        )
    }

    @Test
    @Config(qualifiers = "w360dp-h640dp")
    fun smallPhoneWithKeyboardScrollsComposerAndFailureIntoView() {
        var visibleHeight by mutableStateOf(640.dp)
        var densityScale = 1f
        compose.setContent {
            densityScale = LocalDensity.current.density
            FactoryTheme {
                Box(Modifier.fillMaxWidth().height(visibleHeight)) {
                    NewSessionScreen(
                        machines = listOf(box),
                        folders = { it.machine.repoDirs },
                        defaults = { defaults },
                        onLoadDefaults = {},
                        turn = turn,
                        onStart = { _, cwd, settings, message, _ ->
                            started += settings
                            messages += message
                            folders += cwd
                            true
                        },
                    )
                }
            }
        }
        compose.waitForIdle()

        compose.onAllNodes(hasSetTextAction())[0].performClick()
        visibleHeight = 290.dp
        compose.waitForIdle()

        val viewportBottom = 290f * densityScale
        assertFullyVisibleInViewport("Send", compose.onNode(hasContentDescription(SEND)).fetchSemanticsNode(), viewportBottom)
        assertFullyVisibleInViewport("Folder chip", compose.onNodeWithTag(NEW_SESSION_FOLDER_TAG).fetchSemanticsNode(), viewportBottom)

        send("Fix the login race")
        turn = creating()
        compose.waitForIdle()
        turn = failed()
        compose.waitForIdle()

        assertFullyVisibleInViewport("Retry", compose.onNodeWithText("Retry").fetchSemanticsNode(), viewportBottom)
        assertFullyVisibleInViewport("Discard", compose.onNodeWithText("Discard").fetchSemanticsNode(), viewportBottom)
    }

    @Test
    @Config(qualifiers = "w640dp-h360dp")
    fun landscapeShowsComposerAndSendButton() {
        var visibleHeight by mutableStateOf(360.dp)
        var densityScale = 1f
        compose.setContent {
            densityScale = LocalDensity.current.density
            FactoryTheme {
                Box(Modifier.fillMaxWidth().height(visibleHeight)) {
                    NewSessionScreen(
                        machines = listOf(box),
                        folders = { it.machine.repoDirs },
                        defaults = { defaults },
                        onLoadDefaults = {},
                        turn = null,
                        onStart = { _, _, _, _, _ -> true },
                    )
                }
            }
        }
        compose.waitForIdle()

        val landscapeBottom = 360f * densityScale
        assertFullyVisibleInViewport("Landscape Send", compose.onNode(hasContentDescription(SEND)).fetchSemanticsNode(), landscapeBottom)

        compose.onAllNodes(hasSetTextAction())[0].performClick()
        visibleHeight = 190.dp
        compose.waitForIdle()

        val imeBottom = 190f * densityScale
        assertFullyVisibleInViewport("Landscape IME Input", compose.onAllNodes(hasSetTextAction())[0].fetchSemanticsNode(), imeBottom)
        assertFullyVisibleInViewport("Landscape IME Send", compose.onNode(hasContentDescription(SEND)).fetchSemanticsNode(), imeBottom)
    }

    @Test
    fun failedFirstPromptRestoresModelEffortAutonomyAndModeAcrossRebuildAndRetryUsesThem() {
        val m1 = ModelInfo("m1", NonBlankString("Model One"), supportedReasoningEfforts = listOf("low", "high"), defaultReasoningEffort = "high")
        val m2 = ModelInfo("m2", NonBlankString("Model Two"), supportedReasoningEfforts = listOf("low", "medium"), defaultReasoningEffort = "medium")
        val twoModelDefaults = SessionDefaults(
            SessionSettings("m1", "high", interactionMode = MODE_NORMAL, autonomyLevel = "low", availableAutonomyLevels = listOf("low", "high")),
            listOf(m1, m2),
        )
        val savedSettings = SessionSettings("m2", "medium", interactionMode = MODE_SPEC, autonomyLevel = "high")
        turn = FirstTurn(
            attempt = "a1",
            text = "Fix the login race",
            machineId = "box",
            cwd = "/repo",
            settings = savedSettings,
            phase = FirstTurnPhase.Failed("The machine is not connected."),
        )
        compose.setContent {
            FactoryTheme {
                NewSessionScreen(
                    machines = listOf(box),
                    folders = { it.machine.repoDirs },
                    defaults = { twoModelDefaults },
                    onLoadDefaults = {},
                    turn = turn,
                    onStart = { _, _, settings, _, _ ->
                        started += settings
                        true
                    },
                )
            }
        }
        compose.waitForIdle()

        compose.onNodeWithText("Model Two").assertIsDisplayed()
        compose.onNode(hasContentDescription("Reasoning Level: Medium")).assertIsDisplayed()
        compose.onNode(hasContentDescription("Autonomy: High", substring = true)).assertIsDisplayed()
        compose.onNodeWithText(SPEC).assertIsDisplayed()

        compose.onNodeWithText("Retry").performClick()
        compose.waitForIdle()
        assertEquals(savedSettings, started.last())
    }

    @Test
    fun nonEmptyDraftPinsAutoFilledFolderWhenItDropsFromSuggestions() {
        var suggestions by mutableStateOf(listOf("/proj-a", "/proj-b"))
        compose.setContent {
            FactoryTheme {
                NewSessionScreen(
                    machines = listOf(box),
                    folders = { suggestions },
                    defaults = { defaults },
                    onLoadDefaults = {},
                    turn = null,
                    onStart = { _, cwd, _, _, _ ->
                        folders += cwd
                        true
                    },
                )
            }
        }
        compose.waitForIdle()
        compose.onNodeWithText("proj-a").assertIsDisplayed()

        compose.onAllNodes(hasSetTextAction())[0].performTextInput("Refactor auth")
        compose.waitForIdle()

        suggestions = listOf("/proj-b")
        compose.waitForIdle()

        compose.onNodeWithText("proj-a").assertIsDisplayed()
        compose.onNode(hasContentDescription(SEND)).performClick()
        compose.waitForIdle()
        assertEquals(listOf("/proj-a"), folders)
        compose.onNodeWithText("proj-b").assertIsDisplayed()
    }

    @Test
    fun addNewProjectTransfersFocusFromSearchAndSitsReachableWithoutScrolling() {
        val many = (1..16).map { "/srv/projects/repo-$it" }
        val machine = MachineUi(Machine(MachineId("box"), "Box", Kind.BYOM, "", "", many, null, ConnectionMode.RELAY), MachineStatus.Online)
        show(machines = listOf(machine))

        openFolders()
        compose.waitForIdle()
        compose.onNodeWithText("Add new project").assertIsDisplayed()

        compose.onAllNodes(hasSetTextAction())[1].performClick()
        compose.waitForIdle()
        compose.onAllNodes(hasSetTextAction())[1].assertIsFocused()

        compose.onNodeWithText("Add new project").performClick()
        compose.waitForIdle()
        compose.onAllNodes(hasSetTextAction())[1].assertIsNotFocused()
        compose.onAllNodes(hasSetTextAction()).onLast().assertIsFocused()
    }

    @Test
    fun projectSearchShowsEmptyStateAndOffersDirectPathShortcut() {
        show()
        openFolders()
        compose.waitForIdle()

        compose.onAllNodes(hasSetTextAction())[1].performTextInput("no-such-repo")
        compose.waitForIdle()
        compose.onNodeWithText("No matching projects").assertIsDisplayed()

        compose.onAllNodes(hasSetTextAction())[1].performTextClearance()
        compose.onAllNodes(hasSetTextAction())[1].performTextInput("/srv/brand-new")
        compose.waitForIdle()
        compose.onNodeWithText("No matching projects").assertIsDisplayed()
        compose.onNodeWithText("Use /srv/brand-new").assertIsDisplayed().performClick()
        compose.waitForIdle()

        compose.onNodeWithText("brand-new").assertIsDisplayed()
        send("Ship it")
        assertEquals(listOf("/srv/brand-new"), folders)
    }

    @Test
    fun addNewProjectRejectsInvalidPathAndDiscardClearsMissingCustomFolder() {
        show()
        openFolders()
        compose.waitForIdle()

        compose.onNodeWithText("Add new project").performScrollTo().performClick()
        compose.waitForIdle()
        compose.onAllNodes(hasSetTextAction()).onLast().performTextInput("not-a-path")
        compose.waitForIdle()
        compose.onNodeWithText("Enter a full path, like /home/you/project").assertIsDisplayed()
        compose.onNodeWithText("Save").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Save").assertIsDisplayed()

        compose.onAllNodes(hasSetTextAction()).onLast().performTextClearance()
        compose.onAllNodes(hasSetTextAction()).onLast().performTextInput("/nonexistent")
        compose.onNodeWithText("Save").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("nonexistent").assertIsDisplayed()

        send("Fix the login race")
        turn = FirstTurn(
            attempt = "a1",
            text = "Fix the login race",
            machineId = "box",
            cwd = "/nonexistent",
            phase = FirstTurnPhase.Failed("/nonexistent is not on this machine. Choose another folder.", missingFolder = true),
        )
        compose.waitForIdle()

        compose.onNodeWithText("Discard").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("repo").assertIsDisplayed()

        send("Next task")
        assertEquals(listOf("/nonexistent", "/repo"), folders)
    }

    @Test
    fun userOverrideAfterRestoringFailedPromptTakesPrecedenceOnRetry() {
        val m1 = ModelInfo("m1", NonBlankString("Model One"), supportedReasoningEfforts = listOf("low", "high"), defaultReasoningEffort = "high")
        val m2 = ModelInfo("m2", NonBlankString("Model Two"), supportedReasoningEfforts = listOf("low", "medium"), defaultReasoningEffort = "medium")
        val twoModelDefaults = SessionDefaults(
            SessionSettings("m1", "high", interactionMode = MODE_NORMAL, autonomyLevel = "low", availableAutonomyLevels = listOf("low", "high")),
            listOf(m1, m2),
        )
        turn = FirstTurn(
            attempt = "a1",
            text = "Fix the login race",
            machineId = "box",
            cwd = "/repo",
            settings = SessionSettings("m2", "medium", interactionMode = MODE_SPEC, autonomyLevel = "high"),
            phase = FirstTurnPhase.Failed("The machine is not connected."),
        )
        compose.setContent {
            FactoryTheme {
                NewSessionScreen(
                    machines = listOf(box),
                    folders = { it.machine.repoDirs },
                    defaults = { twoModelDefaults },
                    onLoadDefaults = {},
                    turn = turn,
                    onStart = { _, _, settings, _, _ ->
                        started += settings
                        true
                    },
                )
            }
        }
        compose.waitForIdle()
        compose.onNodeWithText("Model Two").assertIsDisplayed().performClick()
        compose.onNodeWithText("Model One").performClick()
        compose.waitForIdle()

        compose.onNodeWithText("Retry").performClick()
        compose.waitForIdle()
        assertEquals("m1", started.last()?.modelId)
        assertEquals(MODE_SPEC, started.last()?.interactionMode)
        assertEquals("high", started.last()?.autonomyLevel)
    }

    @Test
    fun discardOnUnrelatedFailurePreservesValidCustomFolder() {
        show()
        openFolders()
        compose.waitForIdle()
        addCustomFolder("/srv/custom-app")
        compose.onNodeWithText("custom-app").assertIsDisplayed()

        send("Fix the login race")
        turn = FirstTurn(
            attempt = "a1",
            text = "Fix the login race",
            machineId = "box",
            cwd = "/srv/custom-app",
            phase = FirstTurnPhase.Failed("The machine is not connected."),
        )
        compose.waitForIdle()

        compose.onNodeWithText("Discard").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("custom-app").assertIsDisplayed()

        send("Next task")
        assertEquals(listOf("/srv/custom-app", "/srv/custom-app"), folders)
    }

    @Test
    fun separateFailureCardDiscardClearsMissingFolderAndPreservesValidCustomFolder() {
        var activeTurn by mutableStateOf<FirstTurn?>(null)
        val startedFolders = mutableListOf<String>()
        compose.setContent {
            FactoryTheme {
                NewSessionScreen(
                    machines = listOf(box),
                    folders = { it.machine.repoDirs },
                    defaults = { defaults },
                    onLoadDefaults = {},
                    turn = activeTurn,
                    onStart = { _, cwd, _, _, _ ->
                        startedFolders += cwd
                        true
                    },
                    onDiscardTurn = {
                        activeTurn = null
                        true
                    },
                )
            }
        }
        compose.waitForIdle()

        openFolders()
        compose.waitForIdle()
        addCustomFolder("/nonexistent")
        compose.onNodeWithText("nonexistent").assertIsDisplayed()

        send("First prompt")
        activeTurn = FirstTurn("a1", "First prompt", "box", "/nonexistent", phase = FirstTurnPhase.Creating("s1"))
        compose.waitForIdle()
        compose.onAllNodes(hasSetTextAction())[0].performTextInput("Second draft in composer")
        compose.waitForIdle()

        activeTurn = FirstTurn(
            attempt = "a1",
            text = "First prompt",
            machineId = "box",
            cwd = "/nonexistent",
            phase = FirstTurnPhase.Failed("/nonexistent is not on this machine. Choose another folder.", missingFolder = true),
        )
        compose.waitForIdle()
        compose.onNodeWithText("First prompt").assertIsDisplayed()

        compose.onNodeWithText("Discard").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("repo").assertIsDisplayed()
        assertEquals(
            "Second draft in composer",
            compose.onAllNodes(hasSetTextAction())[0].fetchSemanticsNode().config[SemanticsProperties.EditableText].text,
        )

        openFolders()
        compose.waitForIdle()
        addCustomFolder("/srv/valid-custom")
        compose.onNodeWithText("valid-custom").assertIsDisplayed()

        compose.onNode(hasContentDescription(SEND)).performClick()
        compose.waitForIdle()
        activeTurn = FirstTurn("a2", "Second draft in composer", "box", "/srv/valid-custom", phase = FirstTurnPhase.Creating("s2"))
        compose.waitForIdle()
        compose.onAllNodes(hasSetTextAction())[0].performTextInput("Third draft")
        compose.waitForIdle()

        activeTurn = FirstTurn(
            attempt = "a2",
            text = "Second draft in composer",
            machineId = "box",
            cwd = "/srv/valid-custom",
            phase = FirstTurnPhase.Failed("Authentication rejected."),
        )
        compose.waitForIdle()
        compose.onNodeWithText("Discard").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("valid-custom").assertIsDisplayed()
        assertEquals(listOf("/nonexistent", "/srv/valid-custom"), startedFolders)
    }

    @Test
    fun settingsEditedWhilePendingAreNotClobberedWhenStartFails() {
        val m1 = ModelInfo("m1", NonBlankString("Model One"), supportedReasoningEfforts = listOf("low", "high"), defaultReasoningEffort = "high")
        val m2 = ModelInfo("m2", NonBlankString("Model Two"), supportedReasoningEfforts = listOf("low", "medium"), defaultReasoningEffort = "medium")
        val twoModelDefaults = SessionDefaults(
            SessionSettings("m1", "high", interactionMode = MODE_NORMAL, autonomyLevel = "low", availableAutonomyLevels = listOf("low", "high")),
            listOf(m1, m2),
        )
        compose.setContent {
            FactoryTheme {
                NewSessionScreen(
                    machines = listOf(box),
                    folders = { it.machine.repoDirs },
                    defaults = { twoModelDefaults },
                    onLoadDefaults = {},
                    turn = turn,
                    onStart = { _, _, settings, _, _ ->
                        started += settings
                        true
                    },
                )
            }
        }
        compose.waitForIdle()

        send("Fix the login race")
        turn = FirstTurn("a1", "Fix the login race", "box", "/repo", settings = null, phase = FirstTurnPhase.Creating("s1"))
        compose.waitForIdle()

        compose.onNodeWithText("Model One").performClick()
        compose.onNodeWithText("Model Two").performClick()
        compose.onNodeWithText(NORMAL).performClick()
        compose.onNodeWithText(SPEC).performClick()
        compose.waitForIdle()

        turn = FirstTurn("a1", "Fix the login race", "box", "/repo", settings = null, phase = FirstTurnPhase.Failed("The machine is not connected."))
        compose.waitForIdle()

        compose.onNodeWithText("Model Two").assertIsDisplayed()
        compose.onNodeWithText(SPEC).assertIsDisplayed()

        compose.onNodeWithText("Retry").performClick()
        compose.waitForIdle()
        assertEquals("m2", started.last()?.modelId)
        assertEquals(MODE_SPEC, started.last()?.interactionMode)
    }

    @Test
    fun discardOnSpawnEnoentPreservesCustomFolder() {
        show()
        openFolders()
        compose.waitForIdle()
        addCustomFolder("/srv/custom-app")
        compose.onNodeWithText("custom-app").assertIsDisplayed()

        send("Fix the login race")
        turn = FirstTurn(
            attempt = "a1",
            text = "Fix the login race",
            machineId = "box",
            cwd = "/srv/custom-app",
            phase = FirstTurnPhase.Failed("spawn droid ENOENT", missingFolder = false),
        )
        compose.waitForIdle()

        compose.onNodeWithText("Discard").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("custom-app").assertIsDisplayed()

        send("Next task")
        assertEquals(listOf("/srv/custom-app", "/srv/custom-app"), folders)
    }

    @Test
    fun discardOnMissingFolderClearsTrailingSlashMismatch() {
        val trailingBox = MachineUi(
            Machine(MachineId("box"), "Box", Kind.BYOM, "", "", listOf("/gone/", "/repo"), null, ConnectionMode.RELAY),
            MachineStatus.Online,
        )
        var activeTurn by mutableStateOf<FirstTurn?>(null)
        val startedFolders = mutableListOf<String>()
        compose.setContent {
            FactoryTheme {
                NewSessionScreen(
                    machines = listOf(trailingBox),
                    folders = { it.machine.repoDirs },
                    defaults = { defaults },
                    onLoadDefaults = {},
                    turn = activeTurn,
                    onStart = { _, cwd, _, _, _ ->
                        startedFolders += cwd
                        true
                    },
                    onDiscardTurn = {
                        activeTurn = null
                        true
                    },
                )
            }
        }
        compose.waitForIdle()
        compose.onNodeWithText("gone").assertIsDisplayed()

        send("First prompt")
        activeTurn = FirstTurn("a1", "First prompt", "box", "/gone", phase = FirstTurnPhase.Creating("s1"))
        compose.waitForIdle()
        compose.onAllNodes(hasSetTextAction())[0].performTextInput("Second draft")
        compose.waitForIdle()

        activeTurn = FirstTurn(
            attempt = "a1",
            text = "First prompt",
            machineId = "box",
            cwd = "/gone",
            phase = FirstTurnPhase.Failed("/gone is not on this machine. Choose another folder.", missingFolder = true),
        )
        compose.waitForIdle()

        compose.onNodeWithText("Discard").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("repo").assertIsDisplayed()

        compose.onNode(hasContentDescription(SEND)).performClick()
        compose.waitForIdle()
        assertEquals(listOf("/gone/", "/repo"), startedFolders)
    }

    @Test
    fun restoredFailedTurnShowsAndReusesSavedSettingsOnRetryEvenWhenModelLeftCatalog() {
        val m1 = ModelInfo("m1", NonBlankString("Model One"), supportedReasoningEfforts = listOf("low", "high"), defaultReasoningEffort = "high")
        val refreshedDefaults = SessionDefaults(
            SessionSettings("m1", "high", interactionMode = MODE_NORMAL, autonomyLevel = "low", availableAutonomyLevels = listOf("low", "high")),
            listOf(m1),
        )
        val savedSettings = SessionSettings("retired-model", "medium", interactionMode = MODE_SPEC, autonomyLevel = "high")
        turn = FirstTurn(
            attempt = "a1",
            text = "Fix the login race",
            machineId = "box",
            cwd = "/repo",
            settings = savedSettings,
            phase = FirstTurnPhase.Failed("The machine is not connected."),
        )
        compose.setContent {
            FactoryTheme {
                NewSessionScreen(
                    machines = listOf(box),
                    folders = { it.machine.repoDirs },
                    defaults = { refreshedDefaults },
                    onLoadDefaults = {},
                    turn = turn,
                    onStart = { _, _, settings, _, _ ->
                        started += settings
                        true
                    },
                )
            }
        }
        compose.waitForIdle()

        compose.onNodeWithText("retired-model").assertIsDisplayed()
        compose.onNode(hasContentDescription("Reasoning Level: Medium")).assertIsDisplayed()
        compose.onNode(hasContentDescription("Autonomy: High", substring = true)).assertIsDisplayed()
        compose.onNodeWithText(SPEC).assertIsDisplayed()
        assertEquals(0, compose.onAllNodesWithText("Model One").fetchSemanticsNodes().size)

        compose.onNodeWithText("Retry").performClick()
        compose.waitForIdle()
        assertEquals(savedSettings, started.last())
    }

    @Test
    fun restoredRetiredModelChipLetsUserSwitchToAvailableModelBeforeRetry() {
        val m1 = ModelInfo("m1", NonBlankString("Model One"), supportedReasoningEfforts = listOf("low", "high"), defaultReasoningEffort = "high")
        val refreshedDefaults = SessionDefaults(
            SessionSettings("m1", "high", interactionMode = MODE_NORMAL, autonomyLevel = "low", availableAutonomyLevels = listOf("low", "high")),
            listOf(m1),
        )
        val savedSettings = SessionSettings("retired-model", "medium", interactionMode = MODE_SPEC, autonomyLevel = "high")
        turn = FirstTurn(
            attempt = "a1",
            text = "Fix the login race",
            machineId = "box",
            cwd = "/repo",
            settings = savedSettings,
            phase = FirstTurnPhase.Failed("The machine is not connected."),
        )
        compose.setContent {
            FactoryTheme {
                NewSessionScreen(
                    machines = listOf(box),
                    folders = { it.machine.repoDirs },
                    defaults = { refreshedDefaults },
                    onLoadDefaults = {},
                    turn = turn,
                    onStart = { _, _, settings, _, _ ->
                        started += settings
                        true
                    },
                )
            }
        }
        compose.waitForIdle()

        compose.onNodeWithText("retired-model").assertIsDisplayed().performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Model One").performClick()
        compose.waitForIdle()

        compose.onNodeWithText("Model One").assertIsDisplayed()
        compose.onNodeWithText("Retry").performClick()
        compose.waitForIdle()
        assertEquals("m1", started.last()?.modelId)
        assertEquals("high", started.last()?.reasoningEffort)
        assertEquals(MODE_SPEC, started.last()?.interactionMode)
        assertEquals("high", started.last()?.autonomyLevel)
    }

    @Test
    fun projectPickerNormalizesTrailingSlashesAndAcceptsUncPaths() {
        val picked = mutableListOf<String>()
        val devBox = MachineUi(
            Machine(MachineId("box"), "Box", Kind.BYOM, "", "", listOf("/home/dev/proj"), null, ConnectionMode.RELAY),
            MachineStatus.Online,
        )
        compose.setContent {
            FactoryTheme {
                BottomSheet(visible = true, onDismiss = {}) {
                    MachineProjectPicker(
                        machines = listOf(devBox),
                        selectedMachineId = devBox.machine.id,
                        projects = devBox.machine.repoDirs,
                        selectedProject = "/home/dev/proj",
                        onSelectMachine = {},
                        onSelectProject = { picked += it },
                    )
                }
            }
        }
        compose.waitForIdle()

        compose.onAllNodes(hasSetTextAction())[0].performTextInput("/home/dev/proj/")
        compose.waitForIdle()
        compose.onNodeWithText("proj").assertIsDisplayed()
        assertEquals(0, compose.onAllNodesWithText("Use /home/dev/proj", substring = true).fetchSemanticsNodes().size)

        compose.onAllNodes(hasSetTextAction())[0].performTextClearance()
        compose.onAllNodes(hasSetTextAction())[0].performTextInput("\\\\server\\share\\proj")
        compose.waitForIdle()
        compose.onNodeWithText("Use \\\\server\\share\\proj").assertIsDisplayed().performClick()
        compose.waitForIdle()
        assertEquals(listOf("\\\\server\\share\\proj"), picked)

        compose.onAllNodes(hasSetTextAction())[0].performTextClearance()
        compose.onNodeWithText("Add new project").performClick()
        compose.waitForIdle()
        compose.onAllNodes(hasSetTextAction()).onLast().performTextInput("\\\\server\\")
        compose.waitForIdle()
        compose.onNodeWithText("Enter a full path, like /home/you/project").assertIsDisplayed()

        compose.onAllNodes(hasSetTextAction()).onLast().performTextClearance()
        compose.onAllNodes(hasSetTextAction()).onLast().performTextInput("\\\\server\\share\\app\\")
        compose.onNodeWithText("Save").performClick()
        compose.waitForIdle()
        assertEquals(listOf("\\\\server\\share\\proj", "\\\\server\\share\\app"), picked)

        assertEquals("/", dev.parthd.android.machines.normalizeProjectPath("///"))
        assertEquals("C:\\", dev.parthd.android.machines.normalizeProjectPath("C:\\\\"))
        assertEquals("C:\\proj", dev.parthd.android.machines.normalizeProjectPath("C:\\proj\\"))
        assertEquals("\\\\server\\share\\proj", dev.parthd.android.machines.normalizeProjectPath("\\\\server\\share\\proj\\"))
        assertEquals("/srv/project\\", dev.parthd.android.machines.normalizeProjectPath("/srv/project\\"))
        assertEquals("/srv/project\\", dev.parthd.android.machines.normalizeProjectPath("/srv/project\\/"))
    }

    private companion object {
        const val NORMAL = "Normal Mode"
        const val SPEC = "Spec Mode"
        const val SEND = "Send"
    }
}
