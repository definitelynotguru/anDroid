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
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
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
            "daemon.load_session" to """{"session":{"messages":$messagesJson,"title":"Fix queued discard on Stop","cwd":"/workspace/anDroid"},"settings":{"modelId":"glm-5-3-flash","reasoningEffort":"high","interactionMode":"auto","autonomyLevel":"high","availableAutonomyLevels":["off","low","medium","high"]},"workingState":"$workingState","isAgentLoopInProgress":${workingState != "idle"}}""",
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
        // Tabletop controls underneath are hidden from TalkBack while the sheet covers them.
        assertEquals(0, compose.onAllNodesWithTag(TABLETOP_TOP_PANE_TAG).fetchSemanticsNodes().size)

        // Back dismisses the Plan sheet and restores tabletop semantics.
        compose.runOnUiThread { compose.activity.onBackPressedDispatcher.onBackPressed() }
        compose.waitForIdle()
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

    private companion object {
        val MESSAGES = (0 until 30).joinToString(",", "[", "]") { """{"id":"u$it","role":"user","content":[{"type":"text","text":"Message $it"}]}""" }
        const val DIFF = """{"success":true,"data":{"diff":"","branch":"fix-queued-discard","baseBranch":"main","unstagedFiles":[{"path":"app/ChatController.kt","additions":41,"deletions":9,"status":"modified"}],"unstagedTotalAdditions":41,"unstagedTotalDeletions":9}}"""
    }
}
