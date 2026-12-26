package dev.parthd.android.chat

import dev.parthd.android.MachineId
import dev.parthd.android.RequestKey

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.util.concurrent.atomic.AtomicLong
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.unit.dp
import dev.parthd.android.AdaptiveNav
import dev.parthd.android.FoldPosture
import dev.parthd.android.LocalFoldPosture
import dev.parthd.android.NavRouter
import dev.parthd.android.NavStack
import dev.parthd.android.OpenSession
import dev.parthd.android.SIDEBAR_TAG
import dev.parthd.android.Screen
import dev.parthd.android.SidebarState
import dev.parthd.android.ui.theme.FactoryTheme
import dev.parthd.protocol.AskUserAnswer
import dev.parthd.protocol.AskUserQuestion
import dev.parthd.protocol.AskUserRequest
import dev.parthd.protocol.PermissionAnswer
import dev.parthd.protocol.PermissionOption
import dev.parthd.protocol.PermissionRequest
import dev.parthd.protocol.ConfirmationDetails
import dev.parthd.protocol.ToolConfirmation
import dev.parthd.protocol.NonBlankString
import dev.parthd.protocol.ToolUse
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w841dp-h673dp-xxhdpi")
class TabletopChatTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val broker = ApprovalsBroker()
    private val daemons = DaemonHarness(broker)
    private val opened = mutableListOf<ChatController>()

    @After
    fun tearDown() {
        opened.forEach { it.close() }
        daemons.close()
        scope.cancel()
    }

    private fun openChat(
        messagesJson: String = MESSAGES,
        workingState: String = "idle",
        gitDiff: String = DIFF,
        extraAnswers: Map<String, String> = emptyMap(),
        firstTurns: MutableStateFlow<List<FirstTurn>> = MutableStateFlow(emptyList()),
        onRetryFirstTurn: (attempt: String, text: String, attachments: List<Attachment>) -> RetryStart = { _, _, _ -> RetryStart.NotReady },
        onDiscardFirstTurn: (attempt: String) -> Boolean = { true },
    ): Pair<ScriptedDaemon, ChatController> {
        val answers = mapOf(
            "daemon.load_session" to """{"session":{"messages":$messagesJson,"title":"Fix queued discard on Stop"},"cwd":"/workspace/anDroid","settings":{"modelId":"glm-5-3-flash","reasoningEffort":"high","interactionMode":"auto","autonomyLevel":"high","availableAutonomyLevels":["off","low","medium","high"]},"workingState":"$workingState","isAgentLoopInProgress":${workingState != "idle"}}""",
            "daemon.list_terminals" to """{"terminals":[]}""",
            "daemon.create_terminal" to """{"success":true}""",
            "daemon.interrupt_session" to """{"success":true}""",
        ) + extraAnswers
        val daemon = ScriptedDaemon(messagesJson, gitDiff = gitDiff, answers = answers)
        val connection = runBlocking { daemons.connect(daemon) }
        val chat = ChatController(
            "box",
            SESSION,
            MutableStateFlow(mapOf(MachineId("box") to connection)),
            syntheticCredentials,
            broker,
            scope,
            firstTurns = firstTurns,
            onRetryFirstTurn = onRetryFirstTurn,
            onDiscardFirstTurn = onDiscardFirstTurn,
        ).also { opened += it }
        runBlocking {
            chat.status.await { it == ChatStatus.Ready }
            chat.state.await { it.settings != null }
            if (!chat.state.value.working) {
                chat.changes.state.await { it.diff != null || it.unavailableReason != null }
            }
        }
        return daemon to chat
    }

    @Test
    fun flatToTabletopToFlatPreservesDraftScrollActiveSwitchAndTerminalSession() {
        val (daemon, chat) = openChat()
        var posture by mutableStateOf<FoldPosture>(FoldPosture.Flat)

        compose.setContent {
            val hingePx = with(LocalDensity.current) { 336.dp.roundToPx() }
            val resolved = if (posture is FoldPosture.Tabletop) FoldPosture.Tabletop(hingePx, hingePx) else FoldPosture.Flat
            FactoryTheme(dark = true) {
                CompositionLocalProvider(LocalFoldPosture provides resolved) {
                    Box(Modifier.size(841.dp, 673.dp)) {
                        ChatScreen(chat, "Fix queued discard on Stop", onBack = {}, machineName = "workstation")
                    }
                }
            }
        }
        compose.waitForIdle()

        // Enter a draft and scroll transcript up to an older message while Flat.
        compose.onNode(hasSetTextAction()).performTextInput("Keep this draft across fold")
        compose.onNode(hasScrollToIndexAction() and hasTestTag(TRANSCRIPT_TAG)).performScrollToNode(hasText("Message 5"))
        compose.onNodeWithText("Message 5").assertIsDisplayed()

        // Fold into Tabletop posture.
        posture = FoldPosture.Tabletop(1, 1)
        compose.waitForIdle()

        compose.onNodeWithTag(TABLETOP_TOP_PANE_TAG).assertIsDisplayed()
        compose.onNodeWithTag(TABLETOP_HINGE_TAG).assertIsDisplayed()
        compose.onNodeWithTag(TABLETOP_BOTTOM_PANE_TAG).assertIsDisplayed()
        // Draft and scrolled transcript position survive Flat -> Tabletop.
        compose.onNodeWithText("Keep this draft across fold").assertIsDisplayed()
        compose.onNodeWithText("Message 5").assertIsDisplayed()

        // Switch top surface to Terminal and create a terminal session.
        compose.onNode(hasText("Terminal") and hasAnyAncestor(hasTestTag(TABLETOP_SWITCH_TAG))).performClick()
        compose.waitForIdle()
        compose.onNode(hasText("Terminal") and hasAnyAncestor(hasTestTag(TABLETOP_SWITCH_TAG))).assertIsSelected()
        compose.waitUntil(5_000) { compose.onAllNodesWithText("Create new terminal").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Create new terminal").performClick()
        compose.waitUntil(5_000) { daemon.calls.count { it.first == "daemon.create_terminal" } == 1 }
        val terminalId = chat.terminals.state.value.tabs.single().id

        // Unfold back to Flat: Terminal panel stays open with the same session, and draft stays intact.
        posture = FoldPosture.Flat
        compose.waitForIdle()
        compose.onNodeWithTag(PANEL_TAG).assertIsDisplayed()
        compose.onNodeWithText("Keep this draft across fold").assertIsDisplayed()
        assertEquals(listOf(terminalId), chat.terminals.state.value.tabs.map { it.id })
        assertEquals(1, daemon.calls.count { it.first == "daemon.create_terminal" })
        // Transcript scroll also survives the round trip.
        compose.onNodeWithText("Message 5").assertIsDisplayed()
    }

    @Test
    fun embeddedChatStaysFlatInTabletopPosture() {
        val (_, chat) = openChat()
        compose.setContent {
            val hingePx = with(LocalDensity.current) { 336.dp.roundToPx() }
            FactoryTheme(dark = true) {
                CompositionLocalProvider(LocalFoldPosture provides FoldPosture.Tabletop(hingePx, hingePx)) {
                    Box(Modifier.size(841.dp, 673.dp)) {
                        ChatScreen(chat, "Fix queued discard on Stop", onBack = {}, embedded = true)
                    }
                }
            }
        }
        compose.waitForIdle()
        assertEquals(0, compose.onAllNodesWithTag(TABLETOP_TOP_PANE_TAG).fetchSemanticsNodes().size)
        assertEquals(0, compose.onAllNodesWithTag(TABLETOP_SWITCH_TAG).fetchSemanticsNodes().size)
    }

    @Test
    fun tabletopBackReturnsToChatFromPanelThenLeavesSession() {
        val (_, chat) = openChat()
        var leftSession = 0

        compose.setContent {
            val hingePx = with(LocalDensity.current) { 336.dp.roundToPx() }
            val router = NavRouter(NavStack(listOf(Screen.Session(OpenSession(MachineId("box"), SESSION, "Fix queued discard on Stop")))))
            router.bind(
                closeChat = { _, _ -> leftSession++ },
                clearSearch = {},
                onLogOut = {},
                onRefreshSessions = {},
            )
            FactoryTheme(dark = true) {
                CompositionLocalProvider(LocalFoldPosture provides FoldPosture.Tabletop(hingePx, hingePx)) {
                    Box(Modifier.size(841.dp, 673.dp)) {
                        AdaptiveNav(
                            router = router,
                            sidebarState = SidebarState(),
                            sidebar = { BasicText("Sidebar") },
                            home = { BasicText("Home") },
                            screen = { ChatScreen(chat, "Fix queued discard on Stop", onBack = { router.requestClose(it) }) },
                        )
                    }
                }
            }
        }
        compose.waitForIdle()

        // Docked sidebar steps aside during Tabletop session.
        assertEquals(0, compose.onAllNodesWithTag(SIDEBAR_TAG).fetchSemanticsNodes().size)

        // Open Changes via quick-action chip, then press Back -> returns to Chat instead of leaving.
        compose.waitUntil(5_000) { compose.onAllNodesWithTag(TABLETOP_CHANGES_TAG).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag(TABLETOP_CHANGES_TAG).performClick()
        compose.waitForIdle()
        compose.onNode(hasText("Changes") and hasAnyAncestor(hasTestTag(TABLETOP_SWITCH_TAG))).assertIsSelected()

        compose.runOnUiThread { compose.activity.onBackPressedDispatcher.onBackPressed() }
        compose.waitForIdle()
        compose.onNode(hasText("Chat") and hasAnyAncestor(hasTestTag(TABLETOP_SWITCH_TAG))).assertIsSelected()
        assertEquals(0, leftSession)

        // Press Back again from Chat -> leaves the session.
        compose.runOnUiThread { compose.activity.onBackPressedDispatcher.onBackPressed() }
        compose.waitForIdle()
        assertEquals(1, leftSession)
    }

    @Test
    fun tabletopQuickActionsStopPlanSheetAndAccessibilityHiding() {
        val messagesWithPlan = """[
            {"id":"u1","role":"user","content":[{"type":"text","text":"Fix queued discard"}]},
            {"id":"a1","role":"assistant","content":[{"type":"tool_use","id":"todo-1","name":"TodoWrite","input":{"todos":"1. [completed] Trace stop flow\n2. [in_progress] Run the chat tests\n3. [pending] Update SPEC"}}]},
            {"id":"r1","role":"user","content":[{"type":"tool_result","tool_use_id":"todo-1","content":"ok"}]}
        ]"""
        val (daemon, chat) = openChat(messagesJson = messagesWithPlan, workingState = "executing_tool")

        compose.setContent {
            val hingePx = with(LocalDensity.current) { 336.dp.roundToPx() }
            FactoryTheme(dark = true) {
                CompositionLocalProvider(LocalFoldPosture provides FoldPosture.Tabletop(hingePx, hingePx)) {
                    Box(Modifier.size(841.dp, 673.dp)) {
                        ChatScreen(chat, "Fix queued discard on Stop", onBack = {})
                    }
                }
            }
        }
        compose.waitForIdle()

        // Stop button interrupts the running session.
        compose.onNodeWithTag(TABLETOP_STOP_TAG).assertIsDisplayed().performClick()
        compose.waitUntil(5_000) { daemon.calls.any { it.first == "daemon.interrupt_session" } }

        // Plan chip opens Plan bottom sheet and hides tabletop background from accessibility.
        compose.onNodeWithTag(TABLETOP_PLAN_TAG).assertIsDisplayed().performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Trace stop flow").assertIsDisplayed()
        compose.onNodeWithText("Update SPEC").assertIsDisplayed()
        // Tabletop root is marked HideFromAccessibility while the sheet covers it.
        assertEquals(0, compose.onAllNodesWithTag(TABLETOP_TOP_PANE_TAG).fetchSemanticsNodes().size)
        assertTrue(compose.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.HideFromAccessibility)).fetchSemanticsNodes().isNotEmpty())

        // Back dismisses the Plan sheet and clears HideFromAccessibility.
        compose.runOnUiThread { compose.activity.onBackPressedDispatcher.onBackPressed() }
        compose.waitForIdle()
        compose.onNodeWithTag(TABLETOP_TOP_PANE_TAG).assertIsDisplayed()
        assertTrue(compose.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.HideFromAccessibility)).fetchSemanticsNodes().isEmpty())

        // Reopen Plan sheet, complete all steps and end the turn -> activeSheet clears so a later turn does not reopen the sheet.
        compose.onNodeWithTag(TABLETOP_PLAN_TAG).performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Trace stop flow").assertIsDisplayed()
        daemon.notify("""{"type":"create_message","message":{"id":"a2","role":"assistant","content":[{"type":"tool_use","id":"todo-2","name":"TodoWrite","input":{"todos":"1. [completed] Trace stop flow\n2. [completed] Run the chat tests\n3. [completed] Update SPEC"}}]}}""")
        daemon.notify("""{"type":"droid_working_state_changed","newState":"idle"}""")
        runBlocking { chat.state.await { !it.working && it.plan?.all { s -> s.done } == true } }
        compose.waitForIdle()
        assertEquals(0, compose.onAllNodesWithText("Trace stop flow").fetchSemanticsNodes().size)

        daemon.notify("""{"type":"droid_working_state_changed","newState":"executing_tool"}""")
        runBlocking { chat.state.await { it.working } }
        compose.waitForIdle()
        assertEquals(0, compose.onAllNodesWithText("Trace stop flow").fetchSemanticsNodes().size)
        compose.onNodeWithTag(TABLETOP_TOP_PANE_TAG).assertIsDisplayed()
    }

    @Test
    fun tabletopRendersAndAnswersPermissionApprovalInBottomHalf() {
        val (_, chat) = openChat()
        val request = PermissionRequest(
            SESSION,
            "perm-tabletop-1",
            listOf(
                ToolConfirmation(
                    ToolUse("t1", "Execute", JsonObject(mapOf("summary" to JsonPrimitive("Run tests"), "command" to JsonPrimitive("./gradlew test")))),
                    "execute",
                    ConfirmationDetails("execute", impactLevel = "medium"),
                ),
            ),
            listOf(
                PermissionOption(NonBlankString("Yes, allow"), NonBlankString("proceed_once")),
                PermissionOption(NonBlankString("No, cancel"), NonBlankString("cancel")),
            ),
        )
        var answered: PermissionAnswer? = null
        val t = Thread {
            answered = runBlocking { broker.handlersFor(MachineId("box")).onPermission(request) }
        }.apply { start() }
        runBlocking { chat.state.await { it.pendingPermissions.isNotEmpty() } }

        compose.setContent {
            val hingePx = with(LocalDensity.current) { 336.dp.roundToPx() }
            FactoryTheme(dark = true) {
                CompositionLocalProvider(LocalFoldPosture provides FoldPosture.Tabletop(hingePx, hingePx)) {
                    Box(Modifier.size(841.dp, 673.dp)) {
                        ChatScreen(chat, "Fix queued discard on Stop", onBack = {})
                    }
                }
            }
        }
        compose.waitForIdle()

        compose.onNodeWithText("Waiting for your approval").assertIsDisplayed()
        compose.onNodeWithText("Yes, allow").assertIsDisplayed().performClick()
        t.join(5_000)
        assertEquals("proceed_once", answered?.selectedOption)
    }

    @Test
    fun adaptiveNavRestoresDockedSidebarWhenReturningToFlat() {
        val (_, chat) = openChat()
        var posture by mutableStateOf<FoldPosture>(FoldPosture.Flat)

        compose.setContent {
            val hingePx = with(LocalDensity.current) { 336.dp.roundToPx() }
            val resolved = if (posture is FoldPosture.Tabletop) FoldPosture.Tabletop(hingePx, hingePx) else FoldPosture.Flat
            val router = androidx.compose.runtime.remember {
                NavRouter(NavStack(listOf(Screen.Session(OpenSession(MachineId("box"), SESSION, "Fix queued discard on Stop")))))
            }
            val sidebarState = androidx.compose.runtime.remember { SidebarState() }
            FactoryTheme(dark = true) {
                CompositionLocalProvider(LocalFoldPosture provides resolved) {
                    Box(Modifier.size(841.dp, 673.dp)) {
                        AdaptiveNav(
                            router = router,
                            sidebarState = sidebarState,
                            sidebar = { BasicText("Docked Sidebar") },
                            home = { BasicText("Home") },
                            screen = { ChatScreen(chat, "Fix queued discard on Stop", onBack = {}) },
                        )
                    }
                }
            }
        }
        compose.waitForIdle()
        compose.onNodeWithTag(SIDEBAR_TAG).assertIsDisplayed()

        posture = FoldPosture.Tabletop(1, 1)
        compose.waitForIdle()
        assertEquals(0, compose.onAllNodesWithTag(SIDEBAR_TAG).fetchSemanticsNodes().size)

        posture = FoldPosture.Flat
        compose.waitForIdle()
        compose.onNodeWithTag(SIDEBAR_TAG).assertIsDisplayed()
    }

    @Test
    fun foldingWithFilesShownKeepsEditorReachablePreservesUnsavedDraftAndBackClosesEditorThenPanel() {
        val (_, chat) = openChat(
            extraAnswers = mapOf(
                "daemon.list_files" to """{"files":["README.md"],"totalFiles":1,"truncated":false}""",
                "daemon.get_workspace_file_content" to """{"content":"hello\n","byteLength":6,"encoding":"utf8","fingerprint":"fp-1","isBinary":false}""",
            ),
        )
        var posture by mutableStateOf<FoldPosture>(FoldPosture.Flat)
        var leftSession = 0

        compose.setContent {
            val hingePx = with(LocalDensity.current) { 336.dp.roundToPx() }
            val resolved = if (posture is FoldPosture.Tabletop) FoldPosture.Tabletop(hingePx, hingePx) else FoldPosture.Flat
            FactoryTheme(dark = true) {
                CompositionLocalProvider(LocalFoldPosture provides resolved) {
                    Box(Modifier.size(841.dp, 673.dp)) {
                        ChatScreen(chat, "Fix queued discard on Stop", onBack = { leftSession++ }, machineName = "workstation")
                    }
                }
            }
        }
        compose.waitForIdle()

        // Open Files panel, open README.md, enter Edit mode, and type unsaved text.
        compose.onNodeWithContentDescription("Show panel").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Files").performClick()
        compose.waitUntil(5_000) { compose.onAllNodesWithText("README.md").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("README.md").performClick()
        compose.waitUntil(5_000) { compose.onAllNodesWithText("Edit").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Edit").performClick()
        compose.waitForIdle()
        compose.onNode(hasSetTextAction() and hasAnyAncestor(hasTestTag(PANEL_TAG))).performTextInput("unsaved ")
        compose.waitForIdle()

        // Fold to Tabletop: Files tab is active in the switcher and the editor stays reachable with unsaved text & enabled Save.
        posture = FoldPosture.Tabletop(1, 1)
        compose.waitForIdle()
        assertEquals(TabletopView.Files, tabletopViewFor(PanelTab.Files))
        compose.onNode(hasText("Files") and hasAnyAncestor(hasTestTag(TABLETOP_SWITCH_TAG))).assertIsSelected()
        compose.onNode(hasText("unsaved ", substring = true) and hasAnyAncestor(hasTestTag(TABLETOP_TOP_PANE_TAG))).assertIsDisplayed()
        compose.onNode(hasText("Save") and hasAnyAncestor(hasTestTag(TABLETOP_TOP_PANE_TAG))).assertIsDisplayed().assertIsEnabled()

        // Switch to Chat then back to Files in 1 tap: unsaved editor draft and enabled Save return immediately.
        compose.onNode(hasText("Chat") and hasAnyAncestor(hasTestTag(TABLETOP_SWITCH_TAG))).performClick()
        compose.waitForIdle()
        compose.onNode(hasText("Chat") and hasAnyAncestor(hasTestTag(TABLETOP_SWITCH_TAG))).assertIsSelected()
        compose.onNode(hasText("Files") and hasAnyAncestor(hasTestTag(TABLETOP_SWITCH_TAG))).performClick()
        compose.waitForIdle()
        compose.onNode(hasText("Files") and hasAnyAncestor(hasTestTag(TABLETOP_SWITCH_TAG))).assertIsSelected()
        compose.onNode(hasText("unsaved ", substring = true) and hasAnyAncestor(hasTestTag(TABLETOP_TOP_PANE_TAG))).assertIsDisplayed()
        compose.onNode(hasText("Save") and hasAnyAncestor(hasTestTag(TABLETOP_TOP_PANE_TAG))).assertIsDisplayed().assertIsEnabled()

        // Unfold back to Flat: PANEL_TAG and the Files editor draft stay intact with Save enabled.
        posture = FoldPosture.Flat
        compose.waitForIdle()
        compose.onNodeWithTag(PANEL_TAG).assertIsDisplayed()
        compose.onNode(hasText("unsaved ", substring = true) and hasAnyAncestor(hasTestTag(PANEL_TAG))).assertIsDisplayed()
        compose.onNode(hasText("Save") and hasAnyAncestor(hasTestTag(PANEL_TAG))).assertIsDisplayed().assertIsEnabled()

        // Fold again: Back prompts to save/discard editor changes; Discard closes the editor, then Back closes the file viewer and panel without leaving the session.
        posture = FoldPosture.Tabletop(1, 1)
        compose.waitForIdle()
        compose.runOnUiThread { compose.activity.onBackPressedDispatcher.onBackPressed() }
        compose.waitForIdle()
        compose.onNodeWithText("Discard").performClick()
        compose.waitForIdle()
        assertEquals(0, leftSession)

        // Back in file viewer returns to the Files tree, then Back closes the Files panel to Chat.
        compose.runOnUiThread { compose.activity.onBackPressedDispatcher.onBackPressed() }
        compose.waitForIdle()
        assertEquals(0, leftSession)
        compose.runOnUiThread { compose.activity.onBackPressedDispatcher.onBackPressed() }
        compose.waitForIdle()
        assertEquals(0, leftSession)
        compose.onNode(hasText("Chat") and hasAnyAncestor(hasTestTag(TABLETOP_SWITCH_TAG))).assertIsSelected()

        // Unfolding now confirms the panel was closed rather than stranded open.
        posture = FoldPosture.Flat
        compose.waitForIdle()
        assertEquals(0, compose.onAllNodesWithTag(PANEL_TAG).fetchSemanticsNodes().size)
    }

    @Test
    fun foldingWithChangesShownPreservesScopeErrorAndDoesNotRefetchFullGitDiff() {
        val diffWithCommitted = """{"success":true,"data":{"diff":"","branch":"fix-queued-discard","baseBranch":"main","unstagedFiles":[{"path":"app/ChatController.kt","additions":41,"deletions":9,"status":"modified"}],"unstagedTotalAdditions":41,"unstagedTotalDeletions":9,"committedFiles":[{"path":"app/FoldPosture.kt","additions":12,"deletions":0,"status":"added"}],"committedTotalAdditions":12,"committedTotalDeletions":0}}"""
        val (daemon, chat) = openChat(gitDiff = diffWithCommitted)
        var posture by mutableStateOf<FoldPosture>(FoldPosture.Flat)

        compose.setContent {
            val hingePx = with(LocalDensity.current) { 336.dp.roundToPx() }
            val resolved = if (posture is FoldPosture.Tabletop) FoldPosture.Tabletop(hingePx, hingePx) else FoldPosture.Flat
            FactoryTheme(dark = true) {
                CompositionLocalProvider(LocalFoldPosture provides resolved) {
                    Box(Modifier.size(841.dp, 673.dp)) {
                        ChatScreen(chat, "Fix queued discard on Stop", onBack = {}, machineName = "workstation")
                    }
                }
            }
        }
        compose.waitForIdle()

        // Open Changes in Flat posture and wait for the single full (non-statsOnly) get_git_diff fetch.
        compose.onNodeWithContentDescription("Show panel").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Changes").performClick()
        compose.waitForIdle()
        fun fullDiffCalls() = daemon.calls.count { (method, params) ->
            method == "daemon.get_git_diff" && params["statsOnly"]?.toString() != "true"
        }
        compose.waitUntil(5_000) { fullDiffCalls() == 1 }
        compose.waitUntil(5_000) { compose.onAllNodesWithText("1 Uncommitted Change").fetchSemanticsNodes().isNotEmpty() }

        // Pick Committed scope and trigger a failing refresh so an error banner with Retry shows.
        compose.onNodeWithText("1 Uncommitted Change").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Committed", substring = true).performClick()
        compose.waitForIdle()
        compose.onNodeWithText("1 Committed Change").assertIsDisplayed()

        daemon.failing = setOf("daemon.get_git_diff")
        chat.changes.refresh(manual = true)
        compose.waitUntil(5_000) { chat.changes.state.value.error != null }
        compose.waitForIdle()
        val callsBeforeFold = fullDiffCalls()
        compose.onNodeWithText("Retry").assertIsDisplayed()

        // Fold to Tabletop and unfold back to Flat: scope, error banner, and fetch count all stay intact.
        posture = FoldPosture.Tabletop(1, 1)
        compose.waitForIdle()
        compose.onNode(hasText("Changes") and hasAnyAncestor(hasTestTag(TABLETOP_SWITCH_TAG))).assertIsSelected()
        compose.onNodeWithText("1 Committed Change").assertIsDisplayed()
        compose.onNodeWithText("Retry").assertIsDisplayed()
        assertEquals(callsBeforeFold, fullDiffCalls())

        posture = FoldPosture.Flat
        compose.waitForIdle()
        compose.onNodeWithTag(PANEL_TAG).assertIsDisplayed()
        compose.onNodeWithText("1 Committed Change").assertIsDisplayed()
        compose.onNodeWithText("Retry").assertIsDisplayed()
        assertEquals(callsBeforeFold, fullDiffCalls())
    }

    @Test
    @Config(qualifiers = "w673dp-h841dp-xxhdpi")
    fun mediumTabletopKeepsSidebarDrawerToggleReachable() {
        val (_, chat) = openChat()
        compose.setContent {
            val hingePx = with(LocalDensity.current) { 420.dp.roundToPx() }
            val router = androidx.compose.runtime.remember {
                NavRouter(NavStack(listOf(Screen.Session(OpenSession(MachineId("box"), SESSION, "Fix queued discard on Stop")))))
            }
            val sidebarState = androidx.compose.runtime.remember { SidebarState() }
            FactoryTheme(dark = true) {
                CompositionLocalProvider(LocalFoldPosture provides FoldPosture.Tabletop(hingePx, hingePx)) {
                    Box(Modifier.size(673.dp, 841.dp)) {
                        AdaptiveNav(
                            router = router,
                            sidebarState = sidebarState,
                            sidebar = { BasicText("Drawer Sidebar") },
                            home = { BasicText("Home") },
                            screen = { ChatScreen(chat, "Fix queued discard on Stop", onBack = {}) },
                        )
                    }
                }
            }
        }
        compose.waitForIdle()

        // On Medium (non-docked) tabletop, the sidebar toggle stays visible and opens the drawer.
        compose.onNodeWithContentDescription("Toggle sidebar").assertIsDisplayed().performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Drawer Sidebar").assertIsDisplayed()
    }

    @Test
    fun tabletopShowsExactlyOneStopAcrossShowStopStates() {
        val (_, chat) = openChat(workingState = "executing_tool")

        compose.setContent {
            val hingePx = with(LocalDensity.current) { 336.dp.roundToPx() }
            FactoryTheme(dark = true) {
                CompositionLocalProvider(LocalFoldPosture provides FoldPosture.Tabletop(hingePx, hingePx)) {
                    Box(Modifier.size(841.dp, 673.dp)) {
                        ChatScreen(chat, "Fix queued discard on Stop", onBack = {})
                    }
                }
            }
        }
        compose.waitForIdle()

        // Working without a pending prompt: quick-actions Stop + composer Send, no duplicate Stop in composer.
        compose.onNodeWithTag(TABLETOP_STOP_TAG).assertIsDisplayed()
        compose.onNodeWithContentDescription("Send").assertIsDisplayed()
        assertEquals(0, compose.onAllNodesWithContentDescription("Stop agent").fetchSemanticsNodes().size)

        // When a permission prompt arrives: quick-actions strip hides and composer shows the single Stop button.
        val request = PermissionRequest(
            SESSION,
            "perm-tabletop-stop",
            listOf(
                ToolConfirmation(
                    ToolUse("t1", "Execute", JsonObject(mapOf("summary" to JsonPrimitive("Run tests"), "command" to JsonPrimitive("./gradlew test")))),
                    "execute",
                    ConfirmationDetails("execute", impactLevel = "medium"),
                ),
            ),
            listOf(
                PermissionOption(NonBlankString("Yes, allow"), NonBlankString("proceed_once")),
                PermissionOption(NonBlankString("No, cancel"), NonBlankString("cancel")),
            ),
        )
        val t = Thread { runBlocking { broker.handlersFor(MachineId("box")).onPermission(request) } }.apply { start() }
        try {
            runBlocking { chat.state.await { it.pendingPermissions.isNotEmpty() } }
            compose.waitForIdle()

            assertEquals(0, compose.onAllNodesWithTag(TABLETOP_ACTIONS_TAG).fetchSemanticsNodes().size)
            assertEquals(0, compose.onAllNodesWithTag(TABLETOP_STOP_TAG).fetchSemanticsNodes().size)
            assertEquals(1, compose.onAllNodesWithContentDescription("Stop agent").fetchSemanticsNodes().size)
            compose.onNodeWithContentDescription("Stop agent").assertIsDisplayed()
        } finally {
            compose.onNodeWithText("No, cancel").performClick()
            t.join(5_000)
        }
    }

    @Test
    fun tabletopSplitPreservesExactReportedHingeBoundsWithoutRelocation() {
        val (_, chat) = openChat()
        var postureMode by mutableStateOf("asymmetric")

        compose.setContent {
            val density = LocalDensity.current
            val posture = with(density) {
                if (postureMode == "asymmetric") {
                    FoldPosture.Tabletop(hingeTopPx = 433.dp.roundToPx(), hingeBottomPx = 453.dp.roundToPx())
                } else {
                    FoldPosture.Tabletop(hingeTopPx = 316.dp.roundToPx(), hingeBottomPx = 356.dp.roundToPx())
                }
            }
            FactoryTheme(dark = true) {
                CompositionLocalProvider(LocalFoldPosture provides posture) {
                    Box(Modifier.size(841.dp, 673.dp)) {
                        ChatScreen(chat, "Fix queued discard on Stop", onBack = {})
                    }
                }
            }
        }
        compose.waitForIdle()

        val density = compose.density.density
        val asymHinge = compose.onNodeWithTag(TABLETOP_HINGE_TAG).fetchSemanticsNode().boundsInRoot
        val asymTop = compose.onNodeWithTag(TABLETOP_TOP_PANE_TAG).fetchSemanticsNode().boundsInRoot
        val asymBottom = compose.onNodeWithTag(TABLETOP_BOTTOM_PANE_TAG).fetchSemanticsNode().boundsInRoot
        assertEquals("Asymmetric physical hinge top must not be relocated", 433f, asymHinge.top / density, 1f)
        assertEquals("Asymmetric physical hinge bottom must not be relocated", 453f, asymHinge.bottom / density, 1f)
        assertEquals(433f, asymTop.height / density, 1f)
        assertEquals(220f, asymBottom.height / density, 1f)

        postureMode = "physical"
        compose.waitForIdle()
        val topBounds = compose.onNodeWithTag(TABLETOP_TOP_PANE_TAG).fetchSemanticsNode().boundsInRoot
        val hingeBounds = compose.onNodeWithTag(TABLETOP_HINGE_TAG).fetchSemanticsNode().boundsInRoot
        val bottomBounds = compose.onNodeWithTag(TABLETOP_BOTTOM_PANE_TAG).fetchSemanticsNode().boundsInRoot
        assertEquals(316f, hingeBounds.top / density, 1f)
        assertEquals(356f, hingeBounds.bottom / density, 1f)
        assertEquals(40f, hingeBounds.height / density, 1f)
        assertTrue(topBounds.bottom <= hingeBounds.top + 1f)
        assertTrue(bottomBounds.top >= hingeBounds.bottom - 1f)
    }

    @Test
    fun tabletopSoftKeyboardKeepsPhysicalHingeLockedAndFloatingDeckWhollyAboveHinge() {
        val (daemon, chat) = openChat(
            workingState = "executing_tool",
            extraAnswers = mapOf("daemon.add_user_message" to """{"success":true}"""),
        )

        compose.setContent {
            val density = LocalDensity.current
            val posture = with(density) {
                FoldPosture.Tabletop(hingeTopPx = 316.dp.roundToPx(), hingeBottomPx = 356.dp.roundToPx())
            }
            FactoryTheme(dark = true) {
                CompositionLocalProvider(LocalFoldPosture provides posture) {
                    Box(Modifier.size(841.dp, 673.dp)) {
                        ChatScreen(chat, "Fix queued discard on Stop", onBack = {})
                    }
                }
            }
        }
        compose.waitForIdle()

        val imeHeightPx = with(compose.density) { 300.dp.roundToPx() }
        val viewportHeightPx = with(compose.density) { 673.dp.roundToPx() }
        compose.runOnUiThread {
            val insets = androidx.core.view.WindowInsetsCompat.Builder()
                .setInsets(
                    androidx.core.view.WindowInsetsCompat.Type.ime(),
                    androidx.core.graphics.Insets.of(0, 0, 0, imeHeightPx),
                )
                .setVisible(androidx.core.view.WindowInsetsCompat.Type.ime(), true)
                .build()
            val content = compose.activity.findViewById<android.view.View>(android.R.id.content)
            androidx.core.view.ViewCompat.dispatchApplyWindowInsets(content, insets)
        }
        compose.waitForIdle()

        val density = compose.density.density
        val hingeBounds = compose.onNodeWithTag(TABLETOP_HINGE_TAG).fetchSemanticsNode().boundsInRoot
        val deckBounds = compose.onNodeWithTag(TABLETOP_BOTTOM_PANE_TAG).fetchSemanticsNode().boundsInRoot
        assertEquals("Physical hinge top must stay at 316dp under IME", 316f, hingeBounds.top / density, 1f)
        assertEquals("Physical hinge bottom must stay at 356dp under IME", 356f, hingeBounds.bottom / density, 1f)
        assertTrue(
            "Floating deck bottom (${deckBounds.bottom / density}dp) must sit wholly above hinge top (${hingeBounds.top / density}dp)",
            deckBounds.bottom <= hingeBounds.top + 1f,
        )
        assertTrue(
            "Floating deck bottom (${deckBounds.bottom}) must sit above IME top (${viewportHeightPx - imeHeightPx})",
            deckBounds.bottom <= (viewportHeightPx - imeHeightPx) + 1f,
        )

        val inputNode = compose.onNode(hasSetTextAction()).assertIsDisplayed()
        inputNode.performTextInput("Follow-up under IME")
        compose.waitForIdle()
        val sendNode = compose.onNodeWithContentDescription("Send").assertIsDisplayed()
        val sendBounds = sendNode.fetchSemanticsNode().boundsInRoot
        val inputBounds = inputNode.fetchSemanticsNode().boundsInRoot
        assertTrue("Send button collapsed under IME: height=${sendBounds.height}", sendBounds.height / density >= 36f)
        assertTrue("Composer input collapsed under IME: height=${inputBounds.height}", inputBounds.height / density >= 36f)
        assertTrue("Send button must stay above physical hinge", sendBounds.bottom <= hingeBounds.top + 1f)
        sendNode.performClick()
        compose.waitUntil(5_000) { daemon.calls.any { it.first == "daemon.add_user_message" } }
    }

    @Test
    fun askUserPromptPreservesSelectionsTypedAnswerAndStepAcrossFlatAndTabletop() {
        val (_, chat) = openChat()
        val request = AskUserRequest(
            SESSION,
            "ask-fold-1",
            "tool-ask-fold",
            listOf(
                AskUserQuestion(
                    1,
                    "Platforms",
                    "Which platforms should the first release support?",
                    listOf("Android phones", "Android tablets"),
                    multiSelect = true,
                ),
                AskUserQuestion(
                    2,
                    "Sign-in",
                    "How should people sign in?",
                    listOf("Factory account", "API key"),
                ),
            ),
        )
        var answered: AskUserAnswer? = null
        val t = Thread {
            answered = runBlocking { broker.handlersFor(MachineId("box")).onAskUser(request) }
        }.apply { start() }
        runBlocking { chat.state.await { it.pendingQuestions.isNotEmpty() } }

        var posture by mutableStateOf<FoldPosture>(FoldPosture.Flat)
        try {
            compose.setContent {
                val hingePx = with(LocalDensity.current) { 336.dp.roundToPx() }
                val resolved = if (posture is FoldPosture.Tabletop) FoldPosture.Tabletop(hingePx, hingePx) else FoldPosture.Flat
                FactoryTheme(dark = true) {
                    CompositionLocalProvider(LocalFoldPosture provides resolved) {
                        Box(Modifier.size(841.dp, 673.dp)) {
                            ChatScreen(chat, "Fix queued discard on Stop", onBack = {})
                        }
                    }
                }
            }
            compose.waitForIdle()

            // Select an option and type custom text on Q1, then switch to step 2 and type custom text in Flat posture.
            compose.onNodeWithText("Android phones").performClick()
            compose.onNode(hasSetTextAction()).performTextInput("Foldables too")
            compose.onNodeWithText("Sign-in").performClick()
            compose.waitForIdle()
            compose.onNodeWithText("How should people sign in?").assertIsDisplayed()
            compose.onNode(hasSetTextAction()).performTextInput("SSO login")
            compose.waitForIdle()

            // Fold to Tabletop: step index (Sign-in) and typed custom answer survive intact.
            posture = FoldPosture.Tabletop(1, 1)
            compose.waitForIdle()
            compose.onNodeWithText("How should people sign in?").assertIsDisplayed()
            compose.onNodeWithText("SSO login").assertIsDisplayed()

            // Switch back to Platforms tab in Tabletop and verify Q1 selection + custom text survived too.
            compose.onNodeWithText("Platforms").performClick()
            compose.waitForIdle()
            compose.onNodeWithText("Foldables too").performScrollTo().assertIsDisplayed()

            // Unfold back to Flat: both Q1 and Q2 drafts stay intact and can be submitted.
            posture = FoldPosture.Flat
            compose.waitForIdle()
            compose.onNodeWithText("Foldables too").performScrollTo().assertIsDisplayed()
            compose.onNodeWithText("Next question").performClick()
            compose.waitForIdle()
            compose.onNodeWithText("How should people sign in?").assertIsDisplayed()
            compose.onNodeWithText("SSO login").assertIsDisplayed()
            compose.onNodeWithText("Submit").performClick()
            t.join(5_000)
            assertEquals(
                listOf("Android phones, Foldables too", "SSO login"),
                answered?.answers?.map { it.answer },
            )
        } finally {
            if (t.isAlive) {
                broker.answer(RequestKey(MachineId("box"), "ask-fold-1"), AskUserAnswer(emptyList()))
                t.join(2_000)
            }
        }
    }

    @Test
    fun minimumTabletopDeckKeepsPlanQueuedMessagesComposerAndApprovalsUsable() {
        val planMessages = """[
            {"id":"a1","role":"assistant","content":[{"type":"tool_use","id":"todo-1","name":"TodoWrite","input":{"todos":"1. [completed] Reproduce Stop drop\n2. [in_progress] Run the chat tests"}}]},
            {"id":"r1","role":"user","content":[{"type":"tool_result","tool_use_id":"todo-1","content":"ok"}]}
        ]"""
        val queuedLoad = """{"session":{"messages":$planMessages,"title":"Fix queued discard on Stop"},"cwd":"/workspace/anDroid","settings":{"modelId":"glm-5-3-flash","reasoningEffort":"high","interactionMode":"auto","autonomyLevel":"high","availableAutonomyLevels":["off","low","medium","high"]},"workingState":"executing_tool","isAgentLoopInProgress":true,"queuedMessages":[{"id":"q1","text":"First queued follow-up message"},{"id":"q2","text":"Second queued follow-up message"},{"id":"q3","text":"Third queued follow-up message"},{"id":"q4","text":"Fourth queued follow-up message"}]}"""
        val (_, chat) = openChat(
            messagesJson = planMessages,
            workingState = "executing_tool",
            extraAnswers = mapOf("daemon.load_session" to queuedLoad),
        )
        runBlocking { chat.state.await { it.queued.size == 4 && it.plan != null } }

        compose.setContent {
            val hingePx = with(LocalDensity.current) { 452.dp.roundToPx() }
            FactoryTheme(dark = true) {
                CompositionLocalProvider(LocalFoldPosture provides FoldPosture.Tabletop(hingePx, hingePx)) {
                    Box(Modifier.size(841.dp, 673.dp)) {
                        ChatScreen(chat, "Fix queued discard on Stop", onBack = {})
                    }
                }
            }
        }
        compose.waitForIdle()

        val density = compose.density.density
        val bottomPane = compose.onNodeWithTag(TABLETOP_BOTTOM_PANE_TAG).fetchSemanticsNode().boundsInRoot
        assertEquals(220f, bottomPane.height / density, 2f)

        // (a) Plan chip, Stop chip, QueuedStrip (all 4 messages scrollable), input, and Send stay visible/reachable.
        compose.onNodeWithTag(TABLETOP_PLAN_TAG).assertIsDisplayed()
        compose.onNodeWithTag(TABLETOP_STOP_TAG).assertIsDisplayed()
        compose.onNodeWithText("First queued follow-up message").assertIsDisplayed()
        compose.onNodeWithText("Fourth queued follow-up message").performScrollTo().assertIsDisplayed()

        val inputNode = compose.onNode(hasSetTextAction()).assertIsDisplayed()
        inputNode.performTextInput("Queued follow-up")
        compose.waitForIdle()
        val inputBounds = inputNode.fetchSemanticsNode().boundsInRoot
        val sendBounds = compose.onNodeWithContentDescription("Send").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        assertTrue("Composer input must remain usable on 220dp deck: ${inputBounds.height / density}dp", inputBounds.height / density >= 36f)
        assertTrue("Send button must remain clickable on 220dp deck: ${sendBounds.height / density}dp", sendBounds.height / density >= 36f)
        assertTrue("Send button must sit inside 220dp bottom pane", sendBounds.bottom <= bottomPane.bottom + 1f)

        // (b1) PermissionPrompt on the same 220dp deck + 4 queued messages keeps approval option clickable.
        val request = PermissionRequest(
            SESSION,
            "perm-tight-deck",
            listOf(
                ToolConfirmation(
                    ToolUse("t1", "Execute", JsonObject(mapOf("summary" to JsonPrimitive("Run tests"), "command" to JsonPrimitive("./gradlew test")))),
                    "execute",
                    ConfirmationDetails("execute", impactLevel = "medium"),
                ),
            ),
            listOf(
                PermissionOption(NonBlankString("Yes, allow"), NonBlankString("proceed_once")),
                PermissionOption(NonBlankString("No, cancel"), NonBlankString("cancel")),
            ),
        )
        var answered: PermissionAnswer? = null
        val t = Thread {
            answered = runBlocking { broker.handlersFor(MachineId("box")).onPermission(request) }
        }.apply { start() }
        try {
            runBlocking { chat.state.await { it.pendingPermissions.isNotEmpty() } }
            compose.waitForIdle()
            val allowNode = compose.onNodeWithText("Yes, allow").performScrollTo()
            val allowBounds = allowNode.assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            assertTrue("Approval option must have clickable height on 220dp deck: ${allowBounds.height / density}dp", allowBounds.height / density >= 20f)
            allowNode.performClick()
            t.join(5_000)
            assertEquals("proceed_once", answered?.selectedOption)
        } finally {
            if (t.isAlive) {
                broker.answer(RequestKey(MachineId("box"), "perm-tight-deck"), PermissionAnswer("cancel"))
                t.join(2_000)
            }
        }

        // (b2) SpecApproval on the 220dp deck keeps Approve Spec -> Confirm visible and clickable.
        val specRequest = PermissionRequest(
            SESSION,
            "spec-tight-deck",
            listOf(
                ToolConfirmation(
                    ToolUse("t-spec", "ExitSpecMode", JsonObject(emptyMap())),
                    "exit_spec_mode",
                    ConfirmationDetails(
                        "exit_spec_mode",
                        plan = NonBlankString("## Rollout plan\n\n- Step 1\n- Step 2\n- Step 3"),
                    ),
                ),
            ),
            listOf(
                PermissionOption(null, NonBlankString("proceed_once")),
                PermissionOption(null, NonBlankString("proceed_auto_run_medium")),
                PermissionOption(null, NonBlankString("cancel")),
            ),
        )
        var specAnswered: PermissionAnswer? = null
        val specThread = Thread {
            specAnswered = runBlocking { broker.handlersFor(MachineId("box")).onPermission(specRequest) }
        }.apply { start() }
        try {
            runBlocking { chat.state.await { it.pendingPermissions.any { p -> p.requestId == "spec-tight-deck" } } }
            compose.waitForIdle()
            compose.onNodeWithText("Approve Spec").performScrollTo().assertIsDisplayed().performClick()
            compose.waitForIdle()
            val confirmNode = compose.onNodeWithText("Confirm").performScrollTo().assertIsDisplayed()
            val confirmBounds = confirmNode.fetchSemanticsNode().boundsInRoot
            assertTrue("Spec Confirm button must remain clickable on 220dp deck: ${confirmBounds.height / density}dp", confirmBounds.height / density >= 36f)
            assertTrue("Spec Confirm button must sit inside 220dp bottom pane", confirmBounds.bottom <= bottomPane.bottom + 1f)
            confirmNode.performClick()
            specThread.join(5_000)
            assertEquals("proceed_auto_run_medium", specAnswered?.selectedOption)
        } finally {
            if (specThread.isAlive) {
                broker.answer(RequestKey(MachineId("box"), "spec-tight-deck"), PermissionAnswer("cancel"))
                specThread.join(2_000)
            }
        }
    }

    @Test
    fun minimumTabletopDeckKeepsRefusedFirstTurnRetryAndDiscardReachable() {
        val turns = MutableStateFlow<List<FirstTurn>>(emptyList())
        var retriedAttempt: String? = null
        var discardedAttempt: String? = null
        val (_, chat) = openChat(
            messagesJson = "[]",
            firstTurns = turns,
            onRetryFirstTurn = { attempt, _, _ ->
                retriedAttempt = attempt
                RetryStart.Started
            },
            onDiscardFirstTurn = { attempt ->
                discardedAttempt = attempt
                turns.value = emptyList()
                true
            },
        )

        compose.setContent {
            val hingePx = with(LocalDensity.current) { 452.dp.roundToPx() }
            FactoryTheme(dark = true) {
                CompositionLocalProvider(LocalFoldPosture provides FoldPosture.Tabletop(hingePx, hingePx)) {
                    Box(Modifier.size(841.dp, 673.dp)) {
                        ChatScreen(chat, "New session", onBack = {})
                    }
                }
            }
        }
        compose.waitForIdle()

        // Put text in the composer first so the refused first turn renders as the separate Retry/Discard recovery banner.
        compose.onNode(hasSetTextAction()).performTextInput("Current draft text")
        compose.waitForIdle()
        turns.value = listOf(
            FirstTurn(
                attempt = "attempt-1",
                text = "Original refused first-turn prompt",
                machineId = "box",
                cwd = "/workspace/anDroid",
                phase = FirstTurnPhase.Refused(SESSION, "Daemon temporarily busy"),
            ),
        )
        runBlocking { chat.firstTurn.await { it?.attempt == "attempt-1" } }
        compose.waitForIdle()

        val density = compose.density.density
        val bottomPane = compose.onNodeWithTag(TABLETOP_BOTTOM_PANE_TAG).fetchSemanticsNode().boundsInRoot
        assertEquals(220f, bottomPane.height / density, 2f)

        val retryNode = compose.onNodeWithText("Retry").performScrollTo().assertIsDisplayed()
        val retryBounds = retryNode.fetchSemanticsNode().boundsInRoot
        assertTrue("Retry button must be clickable on 220dp deck: ${retryBounds.height / density}dp", retryBounds.height / density >= 36f)
        retryNode.performClick()
        compose.waitForIdle()
        assertEquals("attempt-1", retriedAttempt)

        val discardNode = compose.onNodeWithText("Discard").performScrollTo().assertIsDisplayed()
        val discardBounds = discardNode.fetchSemanticsNode().boundsInRoot
        assertTrue("Discard button must be clickable on 220dp deck: ${discardBounds.height / density}dp", discardBounds.height / density >= 36f)
        discardNode.performClick()
        compose.waitForIdle()
        assertEquals("attempt-1", discardedAttempt)
    }

    @Test
    fun tabletopMoreButtonOpensSessionActionMenu() {
        val (_, chat) = openChat()

        compose.setContent {
            val hingePx = with(LocalDensity.current) { 336.dp.roundToPx() }
            FactoryTheme(dark = true) {
                CompositionLocalProvider(LocalFoldPosture provides FoldPosture.Tabletop(hingePx, hingePx)) {
                    Box(Modifier.size(841.dp, 673.dp)) {
                        ChatScreen(chat, "Fix queued discard on Stop", onBack = {})
                    }
                }
            }
        }
        compose.waitForIdle()

        val density = compose.density.density
        val menuButton = compose.onNodeWithContentDescription("Session menu").assertIsDisplayed()
        val menuBounds = menuButton.fetchSemanticsNode().boundsInRoot
        assertTrue("More button must be >= 44dp wide", menuBounds.width / density >= 43.5f)
        assertTrue("More button must be >= 44dp tall", menuBounds.height / density >= 43.5f)

        menuButton.performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Fork").assertIsDisplayed()
        compose.onNodeWithText("Archive").assertIsDisplayed()
        compose.onNodeWithText("Copy as Markdown").assertIsDisplayed()
    }

    @Test
    fun foldingMidTurnPreservesWorkingDuration() {
        val (_, chat) = openChat(workingState = "executing_tool")
        var posture by mutableStateOf<FoldPosture>(FoldPosture.Flat)
        var nowMs = 10_000L

        compose.setContent {
            val hingePx = with(LocalDensity.current) { 336.dp.roundToPx() }
            val resolved = if (posture is FoldPosture.Tabletop) FoldPosture.Tabletop(hingePx, hingePx) else FoldPosture.Flat
            FactoryTheme(dark = true) {
                CompositionLocalProvider(
                    LocalFoldPosture provides resolved,
                    LocalTabletopClock provides { nowMs },
                ) {
                    Box(Modifier.size(841.dp, 673.dp)) {
                        ChatScreen(chat, "Fix queued discard on Stop", onBack = {})
                    }
                }
            }
        }
        compose.waitForIdle()

        // Advance 15 seconds while working in Flat, then fold to Tabletop: elapsed time does not reset to 0s.
        nowMs = 25_000L
        posture = FoldPosture.Tabletop(1, 1)
        compose.waitForIdle()
        compose.onNodeWithText("Working · 15s").assertIsDisplayed()

        // Unfold to Flat, advance to 32s elapsed, then fold again: elapsed time continues uninterrupted.
        posture = FoldPosture.Flat
        compose.waitForIdle()
        nowMs = 42_000L
        posture = FoldPosture.Tabletop(1, 1)
        compose.waitForIdle()
        compose.onNodeWithText("Working · 32s").assertIsDisplayed()
    }

    @Test
    fun tabletopWorkingDurationPreservesStartTimeAcrossApprovalPause() {
        val (_, chat) = openChat(workingState = "executing_tool")
        val nowMs = AtomicLong(10_000L)

        compose.setContent {
            val hingePx = with(LocalDensity.current) { 336.dp.roundToPx() }
            FactoryTheme(dark = true) {
                CompositionLocalProvider(
                    LocalFoldPosture provides FoldPosture.Tabletop(hingePx, hingePx),
                    LocalTabletopClock provides { nowMs.get() },
                ) {
                    Box(Modifier.size(841.dp, 673.dp)) {
                        ChatScreen(chat, "Fix queued discard on Stop", onBack = {})
                    }
                }
            }
        }
        compose.waitForIdle()

        // Pause for a permission prompt at 15s, approve at 25s: elapsed continues from 10_000L (25s), not reset to 0s.
        nowMs.set(25_000L)
        val request = PermissionRequest(
            SESSION,
            "perm-duration-pause",
            listOf(
                ToolConfirmation(
                    ToolUse("t1", "Execute", JsonObject(mapOf("summary" to JsonPrimitive("Run tests"), "command" to JsonPrimitive("./gradlew test")))),
                    "execute",
                    ConfirmationDetails("execute", impactLevel = "medium"),
                ),
            ),
            listOf(
                PermissionOption(NonBlankString("Yes, allow"), NonBlankString("proceed_once")),
                PermissionOption(NonBlankString("No, cancel"), NonBlankString("cancel")),
            ),
        )
        val t = Thread { runBlocking { broker.handlersFor(MachineId("box")).onPermission(request) } }.apply { start() }
        try {
            runBlocking { chat.state.await { it.pendingPermissions.isNotEmpty() } }
            compose.waitForIdle()
            compose.onNodeWithText("Waiting for you").assertIsDisplayed()

            nowMs.set(35_000L)
            compose.onNodeWithText("Yes, allow").performScrollTo().performClick()
            t.join(5_000)
            runBlocking { chat.state.await { it.pendingPermissions.isEmpty() } }
            compose.waitForIdle()
            compose.onNodeWithText("Working · 25s").assertIsDisplayed()
        } finally {
            if (t.isAlive) {
                broker.answer(RequestKey(MachineId("box"), "perm-duration-pause"), PermissionAnswer("cancel"))
                t.join(2_000)
            }
        }
    }

    @Test
    fun tabletopLongDraftKeepsSendButtonVisibleAndUnclipped() {
        val (_, chat) = openChat(workingState = "executing_tool")

        compose.setContent {
            val hingePx = with(LocalDensity.current) { 336.dp.roundToPx() }
            FactoryTheme(dark = true) {
                CompositionLocalProvider(LocalFoldPosture provides FoldPosture.Tabletop(hingePx, hingePx)) {
                    Box(Modifier.size(841.dp, 673.dp)) {
                        ChatScreen(chat, "Fix queued discard on Stop", onBack = {})
                    }
                }
            }
        }
        compose.waitForIdle()

        val longDraft = (1..16).joinToString("\n") { "Line $it of a long tabletop follow-up draft" }
        compose.onNode(hasSetTextAction()).performTextInput(longDraft)
        compose.waitForIdle()

        val density = compose.density.density
        val bottomPane = compose.onNodeWithTag(TABLETOP_BOTTOM_PANE_TAG).fetchSemanticsNode().boundsInRoot
        val sendBounds = compose.onNodeWithContentDescription("Send").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        assertTrue(
            "Expected Send button >= 36dp tall under long draft, got ${sendBounds.height / density}dp",
            sendBounds.height / density >= 36f,
        )
        assertTrue(
            "Expected Send button bottom (${sendBounds.bottom}) inside bottom pane (${bottomPane.bottom})",
            sendBounds.bottom <= bottomPane.bottom + 1f,
        )
    }

    @Test
    fun tabletopGitActionClosesChangesAndShowsTranscriptRow() {
        val (daemon, chat) = openChat(
            messagesJson = """[{"id":"u1","role":"user","content":[{"type":"text","text":"Ready to commit"}]}]""",
            extraAnswers = mapOf(
                "daemon.add_user_message" to """{"success":true}""",
            ),
        )

        compose.setContent {
            val hingePx = with(LocalDensity.current) { 336.dp.roundToPx() }
            FactoryTheme(dark = true) {
                CompositionLocalProvider(LocalFoldPosture provides FoldPosture.Tabletop(hingePx, hingePx)) {
                    Box(Modifier.size(841.dp, 673.dp)) {
                        ChatScreen(chat, "Fix queued discard on Stop", onBack = {})
                    }
                }
            }
        }
        compose.waitForIdle()

        compose.waitUntil(5_000) { compose.onAllNodesWithTag(TABLETOP_CHANGES_TAG).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag(TABLETOP_CHANGES_TAG).performClick()
        compose.waitForIdle()
        compose.onNode(hasText("Changes") and hasAnyAncestor(hasTestTag(TABLETOP_SWITCH_TAG))).assertIsSelected()

        // Run the lead git action from the Changes header -> panel closes back to Chat showing the action row.
        compose.waitUntil(5_000) { compose.onAllNodesWithText("Commit and push").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Commit and push").performClick()
        compose.waitUntil(5_000) { daemon.calls.any { it.first == "daemon.add_user_message" } }
        val markerCall = daemon.calls.first { it.first == "daemon.add_user_message" }.second
        val markerText = markerCall["text"]?.toString() ?: ""
        daemon.notify("""{"type":"create_message","message":{"id":"git-1","role":"user","visibility":"user_only","content":[{"type":"text","text":$markerText}]}}""")
        compose.waitUntil(5_000) { compose.onAllNodesWithText("Committing and pushing changes", substring = true).fetchSemanticsNodes().isNotEmpty() }
        compose.waitForIdle()

        compose.onNode(hasText("Chat") and hasAnyAncestor(hasTestTag(TABLETOP_SWITCH_TAG))).assertIsSelected()
        assertEquals(0, compose.onAllNodesWithTag(PANEL_TAG).fetchSemanticsNodes().size)
        compose.onNodeWithText("Committing and pushing changes", substring = true).assertIsDisplayed()
    }

    @Test
    fun tabletopAttachmentWithSlashMenuKeepsComposerInputAndSendUsable() {
        val commands = (1..8).joinToString(",", "[", "]") {
            """{"name":"cmd-$it","description":"Custom command $it"}"""
        }
        val (_, chat) = openChat(
            extraAnswers = mapOf(
                "daemon.list_commands" to """{"commands":$commands}""",
            ),
        )
        val jpeg = java.io.ByteArrayOutputStream().apply {
            android.graphics.Bitmap.createBitmap(16, 16, android.graphics.Bitmap.Config.ARGB_8888)
                .compress(android.graphics.Bitmap.CompressFormat.JPEG, 90, this)
        }.toByteArray()
        chat.attach(listOf(PickedFile("shot.jpg", "image/jpeg", jpeg.size.toLong()) { jpeg }))
        runBlocking {
            chat.draft.await { it.items.size == 1 && it.pending == 0 }
            chat.commands.await { !it.isNullOrEmpty() }
        }

        compose.setContent {
            val density = LocalDensity.current
            val posture = with(density) {
                FoldPosture.Tabletop(hingeTopPx = 316.dp.roundToPx(), hingeBottomPx = 357.dp.roundToPx())
            }
            FactoryTheme(dark = true) {
                CompositionLocalProvider(LocalFoldPosture provides posture) {
                    Box(Modifier.size(841.dp, 673.dp)) {
                        ChatScreen(chat, "Fix queued discard on Stop", onBack = {})
                    }
                }
            }
        }
        compose.waitForIdle()

        val inputNode = compose.onNode(hasSetTextAction()).assertIsDisplayed()
        inputNode.performTextInput("/")
        compose.waitUntil(5_000) { compose.onAllNodesWithText("/compress").fetchSemanticsNodes().isNotEmpty() }
        compose.waitForIdle()

        val density = compose.density.density
        val bottomPane = compose.onNodeWithTag(TABLETOP_BOTTOM_PANE_TAG).fetchSemanticsNode().boundsInRoot
        val inputBounds = inputNode.assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val sendBounds = compose.onNodeWithContentDescription("Send").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        compose.onNodeWithText("1 attached").assertIsDisplayed()
        assertTrue(
            "Composer input must not be squeezed out by attachment + slash menu: ${inputBounds.height / density}dp",
            inputBounds.height / density >= 36f,
        )
        assertTrue(
            "Send button must remain usable with attachment + slash menu: ${sendBounds.height / density}dp",
            sendBounds.height / density >= 36f,
        )
        assertTrue(
            "Send button must remain inside bottom pane (${sendBounds.bottom} <= ${bottomPane.bottom})",
            sendBounds.bottom <= bottomPane.bottom + 1f,
        )
    }


    @Test
    fun tabletopInsetDeckWithWorkingQueuedAndAttachmentsKeepsQueuedAndInputReachable() {
        val queuedLoad = """{"session":{"messages":$MESSAGES,"title":"Fix queued discard on Stop"},"cwd":"/workspace/anDroid","settings":{"modelId":"glm-5-3-flash","reasoningEffort":"high","interactionMode":"auto","autonomyLevel":"high","availableAutonomyLevels":["off","low","medium","high"]},"workingState":"executing_tool","isAgentLoopInProgress":true,"queuedMessages":[{"id":"q1","text":"Queued message alpha"},{"id":"q2","text":"Queued message beta"}]}"""
        val (_, chat) = openChat(
            workingState = "executing_tool",
            extraAnswers = mapOf("daemon.load_session" to queuedLoad),
        )
        val jpeg = java.io.ByteArrayOutputStream().apply {
            android.graphics.Bitmap.createBitmap(16, 16, android.graphics.Bitmap.Config.ARGB_8888)
                .compress(android.graphics.Bitmap.CompressFormat.JPEG, 90, this)
        }.toByteArray()
        chat.attach(listOf(PickedFile("shot.jpg", "image/jpeg", jpeg.size.toLong()) { jpeg }))
        runBlocking {
            chat.state.await { it.working && it.queued.size == 2 }
            chat.draft.await { it.items.size == 1 && it.pending == 0 }
        }

        compose.setContent {
            val density = LocalDensity.current
            val posture = with(density) {
                FoldPosture.Tabletop(hingeTopPx = 316.dp.roundToPx(), hingeBottomPx = 357.dp.roundToPx())
            }
            FactoryTheme(dark = true) {
                CompositionLocalProvider(LocalFoldPosture provides posture) {
                    Box(Modifier.size(841.dp, 673.dp)) {
                        ChatScreen(chat, "Fix queued discard on Stop", onBack = {})
                    }
                }
            }
        }
        compose.waitForIdle()

        val navInsetPx = with(compose.density) { 48.dp.roundToPx() }
        compose.runOnUiThread {
            val insets = androidx.core.view.WindowInsetsCompat.Builder()
                .setInsets(
                    androidx.core.view.WindowInsetsCompat.Type.navigationBars(),
                    androidx.core.graphics.Insets.of(0, 0, 0, navInsetPx),
                )
                .setVisible(androidx.core.view.WindowInsetsCompat.Type.navigationBars(), true)
                .build()
            val content = compose.activity.findViewById<android.view.View>(android.R.id.content)
            androidx.core.view.ViewCompat.dispatchApplyWindowInsets(content, insets)
        }
        compose.waitForIdle()

        val density = compose.density.density
        compose.onNodeWithTag(TABLETOP_STOP_TAG).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Queued message alpha").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Queued message beta").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("1 attached").performScrollTo().assertIsDisplayed()

        val inputNode = compose.onNode(hasSetTextAction()).performScrollTo().assertIsDisplayed()
        val inputBounds = inputNode.fetchSemanticsNode().boundsInRoot
        assertTrue(
            "Composer input must stay >= 44dp on 316dp inset deck with working + queued + attachments: ${inputBounds.height / density}dp",
            inputBounds.height / density >= 43.5f,
        )
        inputNode.performTextInput("Follow-up on inset deck")
        compose.waitForIdle()
        compose.onNodeWithText("Follow-up on inset deck").performScrollTo().assertIsDisplayed()

        val sendNode = compose.onNodeWithContentDescription("Send").performScrollTo().assertIsDisplayed()
        val sendBounds = sendNode.fetchSemanticsNode().boundsInRoot
        assertTrue(
            "Send button must stay usable on 316dp inset deck: ${sendBounds.height / density}dp",
            sendBounds.height / density >= 36f,
        )
    }

    @Test
    fun tabletopMixedAttachmentsWarningsQueuedAndSlashMenuKeepInputUsableAndBannersReachable() {
        val commands = (1..8).joinToString(",", "[", "]") {
            """{"name":"cmd-$it","description":"Custom command $it"}"""
        }
        val models = """{"models":[{"id":"glm-5.3","displayName":"GLM-5.3","shortDisplayName":"GLM-5.3","modelProvider":"factory","supportedReasoningEfforts":["low","high"],"defaultReasoningEffort":"high","noImageSupport":true,"supportsPDFs":false}]}"""
        val queuedLoad = """{"session":{"messages":$MESSAGES,"title":"Fix queued discard on Stop"},"cwd":"/workspace/anDroid","settings":{"modelId":"glm-5.3","reasoningEffort":"high","interactionMode":"auto","autonomyLevel":"high","availableAutonomyLevels":["off","low","medium","high"]},"workingState":"executing_tool","isAgentLoopInProgress":true,"queuedMessages":[{"id":"q1","text":"Queued message with warnings"},{"id":"q2","text":"Second queued warning message"}]}"""
        val (_, chat) = openChat(
            workingState = "executing_tool",
            extraAnswers = mapOf(
                "daemon.load_session" to queuedLoad,
                "daemon.list_commands" to """{"commands":$commands}""",
                "daemon.list_models" to models,
            ),
        )
        val jpeg = java.io.ByteArrayOutputStream().apply {
            android.graphics.Bitmap.createBitmap(16, 16, android.graphics.Bitmap.Config.ARGB_8888)
                .compress(android.graphics.Bitmap.CompressFormat.JPEG, 90, this)
        }.toByteArray()
        val pdf = "%PDF-1.4\n%%EOF".toByteArray()
        chat.attach(
            listOf(
                PickedFile("shot.jpg", "image/jpeg", jpeg.size.toLong()) { jpeg },
                PickedFile("spec.pdf", "application/pdf", pdf.size.toLong()) { pdf },
                PickedFile("huge.bin", "application/octet-stream", MAX_ATTACHMENT_BYTES + 1) { byteArrayOf() },
            ),
        )
        runBlocking {
            chat.state.await { it.working && it.queued.size == 2 }
            chat.models.await { it.any { m -> m.id == "glm-5.3" && m.noImageSupport && !m.supportsPDFs } }
            chat.commands.await { !it.isNullOrEmpty() }
            chat.draft.await { it.items.size == 2 && it.skipped != null && !it.skipped.none && it.pending == 0 }
        }

        compose.setContent {
            val density = LocalDensity.current
            val posture = with(density) {
                FoldPosture.Tabletop(hingeTopPx = 316.dp.roundToPx(), hingeBottomPx = 357.dp.roundToPx())
            }
            FactoryTheme(dark = true) {
                CompositionLocalProvider(LocalFoldPosture provides posture) {
                    Box(Modifier.size(841.dp, 673.dp)) {
                        ChatScreen(chat, "Fix queued discard on Stop", onBack = {})
                    }
                }
            }
        }
        compose.waitForIdle()

        val inputNode = compose.onNode(hasSetTextAction()).performScrollTo().assertIsDisplayed()
        inputNode.performTextInput("/")
        compose.waitUntil(5_000) { compose.onAllNodesWithText("/compress").fetchSemanticsNodes().isNotEmpty() }
        compose.waitForIdle()

        val density = compose.density.density
        compose.onNodeWithText("Queued message with warnings").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("/compress").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("2 attached").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Skipped huge.bin", substring = true).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("can't read images", substring = true).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("can't read PDFs", substring = true).performScrollTo().assertIsDisplayed()

        val inputAfterSlash = compose.onNode(hasSetTextAction()).performScrollTo().assertIsDisplayed()
        val inputBounds = inputAfterSlash.fetchSemanticsNode().boundsInRoot
        assertTrue(
            "Composer input must stay >= 44dp with accepted + skipped + model warnings + queued + slash menu: ${inputBounds.height / density}dp",
            inputBounds.height / density >= 43.5f,
        )
    }

    @Test
    fun tabletopSuggestionsAppearImmediatelyAboveSeveralQueuedMessagesWhileQueuedStaysScrollable() {
        val commands = (1..6).joinToString(",", "[", "]") {
            """{"name":"cmd-$it","description":"Custom command $it"}"""
        }
        val queuedItems = (1..5).joinToString(",", "[", "]") {
            """{"id":"q$it","text":"Queued follow-up number $it"}"""
        }
        val queuedLoad = """{"session":{"messages":$MESSAGES,"title":"Fix queued discard on Stop"},"cwd":"/workspace/anDroid","settings":{"modelId":"glm-5-3-flash","reasoningEffort":"high","interactionMode":"auto","autonomyLevel":"high","availableAutonomyLevels":["off","low","medium","high"]},"workingState":"executing_tool","isAgentLoopInProgress":true,"queuedMessages":$queuedItems}"""
        val (_, chat) = openChat(
            workingState = "executing_tool",
            extraAnswers = mapOf(
                "daemon.load_session" to queuedLoad,
                "daemon.list_commands" to """{"commands":$commands}""",
            ),
        )
        runBlocking {
            chat.state.await { it.working && it.queued.size == 5 }
            chat.commands.await { !it.isNullOrEmpty() }
        }

        compose.setContent {
            val density = LocalDensity.current
            val posture = with(density) {
                FoldPosture.Tabletop(hingeTopPx = 316.dp.roundToPx(), hingeBottomPx = 357.dp.roundToPx())
            }
            FactoryTheme(dark = true) {
                CompositionLocalProvider(LocalFoldPosture provides posture) {
                    Box(Modifier.size(841.dp, 673.dp)) {
                        ChatScreen(chat, "Fix queued discard on Stop", onBack = {})
                    }
                }
            }
        }
        compose.waitForIdle()

        // Scroll down through queued messages first, then open slash suggestions.
        compose.onNodeWithText("Queued follow-up number 5").performScrollTo().assertIsDisplayed()
        compose.onNode(hasSetTextAction()).performTextInput("/")
        compose.waitUntil(5_000) { compose.onAllNodesWithText("/compress").fetchSemanticsNodes().isNotEmpty() }
        compose.waitForIdle()

        // Slash suggestions must be immediately visible without scrolling past queued messages.
        compose.onNodeWithText("/compress").assertIsDisplayed()
        // Queued messages remain scrollable and reachable below the suggestions.
        compose.onNodeWithText("Queued follow-up number 5").performScrollTo().assertIsDisplayed()
    }

    private companion object {
        val MESSAGES = (0 until 30).joinToString(",", "[", "]") { """{"id":"u$it","role":"user","content":[{"type":"text","text":"Message $it"}]}""" }
        const val DIFF = """{"success":true,"data":{"diff":"","branch":"fix-queued-discard","baseBranch":"main","unstagedFiles":[{"path":"app/ChatController.kt","additions":41,"deletions":9,"status":"modified"}],"unstagedTotalAdditions":41,"unstagedTotalDeletions":9}}"""
    }
}
