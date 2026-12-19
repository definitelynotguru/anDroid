package dev.parthd.android.chat

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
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
    ): Pair<ScriptedDaemon, ChatController> {
        val answers = mapOf(
            "daemon.load_session" to """{"session":{"messages":$messagesJson,"title":"Fix queued discard on Stop"},"cwd":"/workspace/anDroid","settings":{"modelId":"glm-5-3-flash","reasoningEffort":"high","interactionMode":"auto","autonomyLevel":"high","availableAutonomyLevels":["off","low","medium","high"]},"workingState":"$workingState","isAgentLoopInProgress":${workingState != "idle"}}""",
            "daemon.list_terminals" to """{"terminals":[]}""",
            "daemon.create_terminal" to """{"success":true}""",
            "daemon.interrupt_session" to """{"success":true}""",
        ) + extraAnswers
        val daemon = ScriptedDaemon(messagesJson, gitDiff = gitDiff, answers = answers)
        val connection = runBlocking { daemons.connect(daemon) }
        val chat = ChatController("box", SESSION, MutableStateFlow(mapOf("box" to connection)), syntheticCredentials, broker, scope).also { opened += it }
        runBlocking {
            chat.status.await { it == ChatStatus.Ready }
            chat.state.await { it.settings != null }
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
            val router = NavRouter(NavStack(listOf(Screen.Session(OpenSession("box", SESSION, "Fix queued discard on Stop")))))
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
                PermissionOption("Yes, allow", "proceed_once"),
                PermissionOption("No, cancel", "cancel"),
            ),
        )
        var answered: PermissionAnswer? = null
        val t = Thread {
            answered = runBlocking { broker.handlersFor("box").onPermission(request) }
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
                NavRouter(NavStack(listOf(Screen.Session(OpenSession("box", SESSION, "Fix queued discard on Stop")))))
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
                NavRouter(NavStack(listOf(Screen.Session(OpenSession("box", SESSION, "Fix queued discard on Stop")))))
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
                PermissionOption("Yes, allow", "proceed_once"),
                PermissionOption("No, cancel", "cancel"),
            ),
        )
        val t = Thread { runBlocking { broker.handlersFor("box").onPermission(request) } }.apply { start() }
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
    fun tabletopSplitClampsMinimumHalfHeightAndRendersPhysicalHingeGap() {
        val (_, chat) = openChat()
        var postureMode by mutableStateOf("clamped")

        compose.setContent {
            val density = LocalDensity.current
            val posture = with(density) {
                if (postureMode == "clamped") {
                    val edgePx = 620.dp.roundToPx()
                    FoldPosture.Tabletop(hingeTopPx = edgePx, hingeBottomPx = edgePx)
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
        val clampedBottom = compose.onNodeWithTag(TABLETOP_BOTTOM_PANE_TAG).fetchSemanticsNode().boundsInRoot
        assertTrue(
            "Expected bottom pane >= 160dp when hinge is near bottom edge, got ${clampedBottom.height / density}dp",
            clampedBottom.height / density >= 159.5f,
        )

        postureMode = "physical"
        compose.waitForIdle()
        val topBounds = compose.onNodeWithTag(TABLETOP_TOP_PANE_TAG).fetchSemanticsNode().boundsInRoot
        val hingeBounds = compose.onNodeWithTag(TABLETOP_HINGE_TAG).fetchSemanticsNode().boundsInRoot
        val bottomBounds = compose.onNodeWithTag(TABLETOP_BOTTOM_PANE_TAG).fetchSemanticsNode().boundsInRoot
        assertEquals(40f, hingeBounds.height / density, 1f)
        assertTrue(topBounds.bottom <= hingeBounds.top + 1f)
        assertTrue(bottomBounds.top >= hingeBounds.bottom - 1f)
    }

    @Test
    fun tabletopSoftKeyboardKeepsPhysicalHingeLockedAndComposerVisibleAboveIme() {
        val (_, chat) = openChat(workingState = "executing_tool")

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
        assertEquals("Physical hinge top must stay at 316dp under IME", 316f, hingeBounds.top / density, 1f)
        assertEquals("Physical hinge bottom must stay at 356dp under IME", 356f, hingeBounds.bottom / density, 1f)

        val sendBounds = compose.onNodeWithContentDescription("Send").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val inputBounds = compose.onNode(hasSetTextAction()).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        assertTrue("Send button collapsed under IME: height=${sendBounds.height}", sendBounds.height > 0f)
        assertTrue("Composer input collapsed under IME: height=${inputBounds.height}", inputBounds.height > 0f)
        assertTrue(
            "Send button bottom (${sendBounds.bottom}) must sit above IME top (${viewportHeightPx - imeHeightPx})",
            sendBounds.bottom <= (viewportHeightPx - imeHeightPx) + 2f,
        )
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
            answered = runBlocking { broker.handlersFor("box").onAskUser(request) }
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
                broker.answer("box", "ask-fold-1", AskUserAnswer(emptyList()))
                t.join(2_000)
            }
        }
    }

    @Test
    fun tightTabletopDeckWithQueuedMessagesKeepsComposerAndApprovalUsable() {
        val queuedLoad = """{"session":{"messages":$MESSAGES,"title":"Fix queued discard on Stop"},"cwd":"/workspace/anDroid","settings":{"modelId":"glm-5-3-flash","reasoningEffort":"high","interactionMode":"auto","autonomyLevel":"high","availableAutonomyLevels":["off","low","medium","high"]},"workingState":"executing_tool","isAgentLoopInProgress":true,"queuedMessages":[{"id":"q1","text":"First queued follow-up message"},{"id":"q2","text":"Second queued follow-up message"},{"id":"q3","text":"Third queued follow-up message"},{"id":"q4","text":"Fourth queued follow-up message"}]}"""
        val (_, chat) = openChat(
            workingState = "executing_tool",
            extraAnswers = mapOf("daemon.load_session" to queuedLoad),
        )
        runBlocking { chat.state.await { it.queued.size == 4 } }

        compose.setContent {
            val hingePx = with(LocalDensity.current) { 513.dp.roundToPx() }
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
        assertEquals(160f, bottomPane.height / density, 2f)

        val inputNode = compose.onNode(hasSetTextAction()).assertIsDisplayed()
        inputNode.performTextInput("Queued follow-up")
        compose.waitForIdle()
        val inputBounds = inputNode.fetchSemanticsNode().boundsInRoot
        val sendBounds = compose.onNodeWithContentDescription("Send").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val stopBounds = compose.onNodeWithContentDescription("Stop agent").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        assertTrue("Composer input must remain usable on 160dp deck: ${inputBounds.height / density}dp", inputBounds.height / density >= 36f)
        assertTrue("Send button must remain clickable on 160dp deck: ${sendBounds.height / density}dp", sendBounds.height / density >= 36f)
        assertTrue("Stop button must remain clickable on 160dp deck: ${stopBounds.height / density}dp", stopBounds.height / density >= 36f)
        assertTrue("Send button must sit inside 160dp bottom pane", sendBounds.bottom <= bottomPane.bottom + 1f)

        // With an approval prompt arriving on the same tight 160dp deck + 4 queued messages, answer controls stay clickable.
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
                PermissionOption("Yes, allow", "proceed_once"),
                PermissionOption("No, cancel", "cancel"),
            ),
        )
        var answered: PermissionAnswer? = null
        val t = Thread {
            answered = runBlocking { broker.handlersFor("box").onPermission(request) }
        }.apply { start() }
        try {
            runBlocking { chat.state.await { it.pendingPermissions.isNotEmpty() } }
            compose.waitForIdle()
            val allowNode = compose.onNodeWithText("Yes, allow").performScrollTo()
            val allowBounds = allowNode.assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            assertTrue("Approval option must have clickable height on 160dp deck: ${allowBounds.height / density}dp", allowBounds.height / density >= 20f)
            allowNode.performClick()
            t.join(5_000)
            assertEquals("proceed_once", answered?.selectedOption)
        } finally {
            if (t.isAlive) {
                broker.answer("box", "perm-tight-deck", PermissionAnswer("cancel"))
                t.join(2_000)
            }
        }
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

    private companion object {
        val MESSAGES = (0 until 30).joinToString(",", "[", "]") { """{"id":"u$it","role":"user","content":[{"type":"text","text":"Message $it"}]}""" }
        const val DIFF = """{"success":true,"data":{"diff":"","branch":"fix-queued-discard","baseBranch":"main","unstagedFiles":[{"path":"app/ChatController.kt","additions":41,"deletions":9,"status":"modified"}],"unstagedTotalAdditions":41,"unstagedTotalDeletions":9}}"""
    }
}
