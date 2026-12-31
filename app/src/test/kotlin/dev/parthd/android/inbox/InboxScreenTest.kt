package dev.parthd.android.inbox

import dev.parthd.android.MachineId

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import dev.parthd.android.LocalSidebarToggle
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.pressKey
import dev.parthd.android.chat.ApprovalsBroker
import dev.parthd.android.chat.PendingRequest
import dev.parthd.android.chat.execute
import dev.parthd.android.ui.components.LocalSurfaceFocus
import dev.parthd.android.ui.components.SurfaceFocus
import dev.parthd.android.ui.theme.FactoryTheme
import dev.parthd.protocol.AskUserAnswer
import dev.parthd.protocol.AskUserQuestion
import dev.parthd.protocol.AskUserRequest
import dev.parthd.protocol.ConfirmationDetails
import dev.parthd.protocol.PermissionAnswer
import dev.parthd.protocol.PermissionOption
import dev.parthd.protocol.PermissionRequest
import dev.parthd.protocol.SessionEvent
import dev.parthd.protocol.ToolConfirmation
import dev.parthd.protocol.NonBlankString
import dev.parthd.protocol.ToolUse
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
class InboxScreenTest {
    @get:Rule val compose = createComposeRule()

    private val permission = PendingRequest.Permission(
        MachineId("cachyos"),
        PermissionRequest(
            "s1",
            "r1",
            toolUses = listOf(execute("t1", "rm -rf build", summary = "Clean the build")),
            options = listOf(PermissionOption(NonBlankString("Yes, allow"), NonBlankString("proceed_once")), PermissionOption(NonBlankString("No, cancel"), NonBlankString("cancel"))),
        ),
    )
    private val question = PendingRequest.Question(
        MachineId("aevum"),
        AskUserRequest("s2", "q1", "tool-1", listOf(AskUserQuestion(1, "Color", "Pick a color", listOf("Red", "Blue")))),
    )

    private val permissionAnswers = mutableListOf<Pair<PendingRequest, PermissionAnswer>>()
    private val questionAnswers = mutableListOf<Pair<PendingRequest, AskUserAnswer>>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @After
    fun tearDown() = scope.cancel()
    private val opened = mutableListOf<String>()

    private var shown by mutableStateOf<List<PendingRequest>>(emptyList())
    private var reachable by mutableStateOf(setOf(MachineId("cachyos"), MachineId("aevum")))
    private var titles = mapOf("s1" to "Fix the flaky build", "s2" to "Pick a theme")
    private var names = mapOf(MachineId("cachyos") to "CachyOS desktop", MachineId("aevum") to "Aevum")

    private fun show(pending: List<PendingRequest>, online: Set<MachineId> = setOf(MachineId("cachyos"), MachineId("aevum"))) {
        shown = pending
        reachable = online
        compose.setContent {
            FactoryTheme {
                InboxScreen(
                    pending = shown,
                    titleOf = { titles[it.sessionId] },
                    machineNameOf = { names[it] },
                    online = { it in reachable },
                    onOpen = { opened += it.sessionId },
                    onAnswerPermission = { request, answer -> permissionAnswers += request to answer },
                    onAnswerQuestion = { request, answer -> questionAnswers += request to answer },
                )
            }
        }
    }

    @Test
    fun anOfflineQuestionCannotBeAnswered() {
        show(listOf(question), online = emptySet())
        compose.onNodeWithText("Blue").performClick()
        assertEquals(emptyList<Pair<PendingRequest, AskUserAnswer>>(), questionAnswers)
    }

    @Test
    fun aQuestionAnsweredElsewhereClosesItsExitSheetForGood() {
        show(listOf(question))
        compose.onNodeWithText("Cancel").performClick()
        compose.onNodeWithText("Abort Message").assertIsDisplayed()

        shown = emptyList()
        compose.waitForIdle()
        assertEquals(0, compose.onAllNodesWithText("Abort Message").fetchSemanticsNodes().size)

        // The same ids again must not reopen the sheet without a Cancel tap.
        shown = listOf(question)
        compose.waitForIdle()
        assertEquals(0, compose.onAllNodesWithText("Abort Message").fetchSemanticsNodes().size)
        assertEquals(emptyList<Pair<PendingRequest, AskUserAnswer>>(), questionAnswers)
    }

    @Test
    fun aMachineGoingOfflineClosesTheExitSheetAndSendsNothing() {
        show(listOf(question))
        compose.onNodeWithText("Cancel").performClick()
        reachable = emptySet()
        compose.waitForIdle()
        assertEquals(0, compose.onAllNodesWithText("Abort Message").fetchSemanticsNodes().size)
        reachable = setOf(MachineId("aevum"))
        compose.waitForIdle()
        assertEquals(0, compose.onAllNodesWithText("Abort Message").fetchSemanticsNodes().size)
        assertEquals(emptyList<Pair<PendingRequest, AskUserAnswer>>(), questionAnswers)
    }

    @Test
    fun anUnknownSessionReadsGeneratingTitleAndAnUnknownMachineShowsNoName() {
        titles = emptyMap()
        names = emptyMap()
        show(listOf(permission))
        compose.onNodeWithText("Generating title...").assertIsDisplayed()
        assertEquals(0, compose.onAllNodesWithText("CachyOS desktop").fetchSemanticsNodes().size)
        compose.onNodeWithText("Yes, allow").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = TALL)
    fun requestsKeepArrivalOrderAndTheSameIdOnTwoMachinesShowsTwice() {
        val onAevum = PendingRequest.Permission(MachineId("aevum"), permission.request.copy(sessionId = "s2"))
        show(listOf(permission, onAevum))
        val rows = compose.onAllNodesWithText("Open session").fetchSemanticsNodes()
        assertEquals(2, rows.size)
        compose.onAllNodesWithText("Open session")[1].performClick()
        assertEquals(listOf("s2"), opened)

        compose.onAllNodesWithText("Yes, allow")[1].performClick()
        assertEquals(listOf(onAevum to PermissionAnswer("proceed_once")), permissionAnswers)
        assertEquals(listOf(MachineId("aevum")), permissionAnswers.map { it.first.machineId })
    }

    @Test
    fun everyRequestShowsUnderItsSessionAndMachineAndAPermissionAnswersInPlace() {
        show(listOf(permission, question))
        compose.onNodeWithText("Fix the flaky build").assertIsDisplayed()
        compose.onNodeWithText("CachyOS desktop").assertIsDisplayed()
        compose.onNodeWithText("Pick a theme").assertIsDisplayed()
        compose.onNodeWithText("Aevum").assertIsDisplayed()

        compose.onNodeWithText("Yes, allow").performClick()
        assertEquals(listOf(permission to PermissionAnswer("proceed_once")), permissionAnswers)
    }

    @Test
    fun aQuestionAnswersInPlace() {
        show(listOf(question))
        compose.onNodeWithText("Blue").performClick()
        assertEquals(listOf(question to AskUserAnswer(listOf(AskUserAnswer.Answer(1, "Pick a color", "Blue")))), questionAnswers)
    }

    @Test
    fun openSessionOpensThatRequestsSession() {
        show(listOf(permission, question))
        compose.onAllNodesWithText("Open session")[1].performClick()
        assertEquals(listOf("s2"), opened)
    }

    @Test
    fun cancellingAQuestionAsksFirstAndAbortSendsTheCancelledAnswer() {
        show(listOf(question))
        compose.onNodeWithText("Cancel").performClick()
        assertEquals(emptyList<Pair<PendingRequest, AskUserAnswer>>(), questionAnswers)
        compose.onNodeWithText("Abort Message").performClick()
        assertEquals(listOf(question to AskUserAnswer(emptyList(), cancelled = true)), questionAnswers)
    }

    @Test
    fun stayClosesTheExitSheetAndKeepsTheQuestion() {
        show(listOf(question))
        compose.onNodeWithText("Cancel").performClick()
        compose.onNodeWithText("Cancel (Stay)").performClick()
        compose.waitForIdle()
        assertEquals(0, compose.onAllNodesWithText("Abort Message").fetchSemanticsNodes().size)
        compose.onNodeWithText("Pick a color").assertIsDisplayed()
        assertEquals(emptyList<Pair<PendingRequest, AskUserAnswer>>(), questionAnswers)

        compose.onNodeWithText("Blue").performClick()
        assertEquals(listOf(question to AskUserAnswer(listOf(AskUserAnswer.Answer(1, "Pick a color", "Blue")))), questionAnswers)
    }

    @Test
    fun aRequestOnAnOfflineMachineCannotBeAnswered() {
        show(listOf(permission), online = emptySet())
        compose.onNodeWithText("Yes, allow").performClick()
        assertEquals(emptyList<Pair<PendingRequest, PermissionAnswer>>(), permissionAnswers)
    }

    @Test
    @Config(qualifiers = TALL)
    fun aFocusedPermissionInInboxIgnoresEnterOnceAnOverlayCoversIt() {
        var covering by mutableStateOf(false)
        compose.setContent {
            FactoryTheme {
                androidx.compose.runtime.CompositionLocalProvider(
                    dev.parthd.android.ui.components.LocalSurfaceFocus provides
                        dev.parthd.android.ui.components.SurfaceFocus(covered = covering, autoFocusApprovals = false),
                ) {
                    InboxScreen(
                        pending = listOf(permission),
                        titleOf = { titles[it.sessionId] },
                        machineNameOf = { names[it] },
                        online = { true },
                            onOpen = {},
                        onAnswerPermission = { request, answer -> permissionAnswers += request to answer },
                        onAnswerQuestion = { request, answer -> questionAnswers += request to answer },
                    )
                }
            }
        }
        val options = compose.onNode(
            androidx.compose.ui.test.isFocusable() and androidx.compose.ui.test.hasAnyDescendant(androidx.compose.ui.test.hasText("Yes, allow")),
        )
        options.performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.RequestFocus)
        options.assertIsFocused()

        covering = true
        compose.waitForIdle()
        options.performKeyInput { pressKey(Key.Enter) }
        compose.waitForIdle()
        val row = compose.onNode(androidx.compose.ui.test.hasText("Yes, allow"))
        row.performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.RequestFocus)
        row.performKeyInput { pressKey(Key.Enter) }
        compose.waitForIdle()
        assertEquals(emptyList<Pair<PendingRequest, PermissionAnswer>>(), permissionAnswers)

        covering = false
        compose.waitForIdle()
        options.assertIsFocused()
        options.performKeyInput { pressKey(Key.Enter) }
        compose.waitForIdle()
        assertEquals(listOf(permission to PermissionAnswer("proceed_once")), permissionAnswers)
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    @Config(qualifiers = TALL)
    fun aCoveredSpecApprovalIgnoresFocusEnterAndClicks() {
        val spec = PendingRequest.Permission(
            MachineId("box"),
            PermissionRequest(
                "s3",
                "r-spec",
                toolUses = listOf(
                    ToolConfirmation(
                        ToolUse("t-spec", "ExitSpecMode"),
                        "exit_spec_mode",
                        ConfirmationDetails("exit_spec_mode", plan = NonBlankString("## Plan")),
                    ),
                ),
                options = listOf(
                    PermissionOption(null, NonBlankString("proceed_once")),
                    PermissionOption(null, NonBlankString("proceed_auto_run_medium")),
                    PermissionOption(null, NonBlankString("cancel")),
                ),
            ),
        )
        var covering by mutableStateOf(false)
        compose.setContent {
            FactoryTheme {
                CompositionLocalProvider(
                    LocalSurfaceFocus provides SurfaceFocus(covered = covering, autoFocusApprovals = false),
                ) {
                    InboxScreen(
                        pending = listOf(question, spec),
                        titleOf = { titles[it.sessionId] },
                        machineNameOf = { names[it] },
                        online = { true },
                            onOpen = {},
                        onAnswerPermission = { request, answer -> permissionAnswers += request to answer },
                        onAnswerQuestion = { request, answer -> questionAnswers += request to answer },
                    )
                }
            }
        }
        compose.onNodeWithText("Cancel").performClick()
        compose.onNodeWithText("Exit AskUser?").assertIsDisplayed()

        val keepIterating = compose.onNodeWithText("Keep iterating")
        keepIterating.performSemanticsAction(SemanticsActions.RequestFocus)
        keepIterating.assertIsNotFocused()
        keepIterating.performKeyInput { pressKey(Key.Enter) }
        keepIterating.performSemanticsAction(SemanticsActions.OnClick)
        val approve = compose.onNodeWithText("Approve Spec")
        approve.performSemanticsAction(SemanticsActions.RequestFocus)
        approve.assertIsNotFocused()
        approve.performKeyInput { pressKey(Key.Enter) }
        approve.performSemanticsAction(SemanticsActions.OnClick)
        compose.waitForIdle()
        compose.onNodeWithText("Exit AskUser?").assertIsDisplayed()
        assertEquals(emptyList<Pair<PendingRequest, PermissionAnswer>>(), permissionAnswers)
        assertEquals(0, compose.onAllNodesWithText("Proceed with Spec").fetchSemanticsNodes().size)

        compose.onNodeWithText("Cancel (Stay)").performClick()
        compose.waitForIdle()
        approve.performClick()
        compose.onNodeWithText("Proceed with Spec").assertIsDisplayed()
        val confirm = compose.onNodeWithText("Confirm")
        confirm.performSemanticsAction(SemanticsActions.RequestFocus)
        confirm.assertIsFocused()

        covering = true
        compose.waitForIdle()
        confirm.performKeyInput { pressKey(Key.Enter) }
        confirm.performKeyInput { pressKey(Key.Spacebar) }
        confirm.performClick()
        compose.waitForIdle()
        assertEquals(emptyList<Pair<PendingRequest, PermissionAnswer>>(), permissionAnswers)

        covering = false
        compose.waitForIdle()
        confirm.performClick()
        assertEquals(listOf(spec to PermissionAnswer("proceed_auto_run_medium")), permissionAnswers)
    }

    @Test
    @Config(qualifiers = TALL)
    fun aPermissionArrivingWhileAnAnswerIsTypedLeavesTheKeyboardInTheField() {
        show(listOf(question))
        val field = compose.onNode(hasSetTextAction())
        field.performTextInput("Green")
        field.assertIsFocused()

        shown = listOf(question, permission)
        compose.waitForIdle()
        compose.onNodeWithText("Yes, allow").assertIsDisplayed()
        field.assertIsFocused()
        compose.onNode(isFocused()).performKeyInput { pressKey(Key.Enter) }
        assertEquals(emptyList<Pair<PendingRequest, PermissionAnswer>>(), permissionAnswers)
    }

    @Test
    @Config(qualifiers = TALL)
    fun anAnswerGoesToTheMachineThatAskedAndAWithdrawnRequestLeaves() {
        val broker = ApprovalsBroker()
        val first = MachineId("machine-1")
        val second = MachineId("machine-2")
        val onFirst = scope.async { runCatching { broker.handlersFor(first).onPermission(permission.request) } }
        compose.waitUntil(WAIT_MS) { broker.pending.value.size == 1 }
        val onSecond = scope.async { runCatching { broker.handlersFor(second).onPermission(permission.request) } }
        compose.waitUntil(WAIT_MS) { broker.pending.value.size == 2 }
        compose.setContent {
            FactoryTheme {
                val pending by broker.pending.collectAsState()
                InboxScreen(
                    pending = pending,
                    titleOf = { titles[it.sessionId] },
                    machineNameOf = { names[it] },
                    online = { true },
                    onOpen = {},
                    onAnswerPermission = { request, answer -> broker.answer(request.key, answer) },
                    onAnswerQuestion = { request, answer -> broker.answer(request.key, answer) },
                )
            }
        }
        compose.onAllNodesWithText("Yes, allow")[1].performClick()
        assertEquals(PermissionAnswer("proceed_once"), runBlocking { withTimeout(WAIT_MS) { onSecond.await() } }.getOrThrow())
        compose.waitUntil(WAIT_MS) { compose.onAllNodesWithText("Yes, allow").fetchSemanticsNodes().size == 1 }
        assertEquals(listOf(PendingRequest.Permission(first, permission.request)), broker.pending.value)

        broker.withdrawResolved(first, SessionEvent.PermissionResolved("s1", "r1", selectedOption = "cancel"))
        assertTrue(runBlocking { withTimeout(WAIT_MS) { onFirst.await() } }.isFailure)
        compose.onNodeWithText("Nothing needs you").assertIsDisplayed()
    }

    private companion object {
        const val WAIT_MS = 5_000L

        // Tall enough that a second card's options are on screen, where a tap can land.
        const val TALL = "w400dp-h1600dp"
    }

    @Test
    fun anEmptyInboxSaysNothingNeedsYou() {
        show(emptyList())
        compose.onNodeWithText("Nothing needs you").assertIsDisplayed()
    }

    @Test
    fun inboxScreenUsesSidebarToggleWhenProvidedAndOmitsItWhenDocked() {
        var toggled = 0
        var toggle: (() -> Unit)? by mutableStateOf({ toggled++ })
        compose.setContent {
            FactoryTheme {
                CompositionLocalProvider(LocalSidebarToggle provides toggle) {
                    InboxScreen(
                        pending = emptyList(),
                        titleOf = { null },
                        machineNameOf = { null },
                        online = { true },
                        onOpen = {},
                        onAnswerPermission = { _, _ -> },
                        onAnswerQuestion = { _, _ -> },
                    )
                }
            }
        }
        compose.onNodeWithText("Inbox").assertIsDisplayed()
        compose.onNodeWithContentDescription("Toggle sidebar").assertIsDisplayed().performClick()
        assertEquals(1, toggled)
        assertEquals(0, compose.onAllNodes(hasContentDescription("Back")).fetchSemanticsNodes().size)

        toggle = null
        compose.waitForIdle()
        compose.onNodeWithText("Inbox").assertIsDisplayed()
        assertEquals(0, compose.onAllNodes(hasContentDescription("Toggle sidebar")).fetchSemanticsNodes().size)
        assertEquals(0, compose.onAllNodes(hasContentDescription("Back")).fetchSemanticsNodes().size)
    }
}
