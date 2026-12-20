package dev.parthd.android.screens

import dev.parthd.android.MachineId
import dev.parthd.android.RequestKey

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import dev.parthd.android.FoldPosture
import dev.parthd.android.LocalFoldPosture
import dev.parthd.android.chat.ApprovalsBroker
import dev.parthd.android.chat.ChatController
import dev.parthd.android.chat.ChatScreen
import dev.parthd.android.chat.ChatStatus
import dev.parthd.android.chat.DaemonHarness
import dev.parthd.android.chat.SESSION
import dev.parthd.android.chat.ScriptedDaemon
import dev.parthd.android.chat.TABLETOP_CHANGES_TAG
import dev.parthd.android.chat.TABLETOP_HINGE_TAG
import dev.parthd.android.chat.TABLETOP_PLAN_TAG
import dev.parthd.android.chat.TABLETOP_STOP_TAG
import dev.parthd.android.chat.TABLETOP_SWITCH_TAG
import dev.parthd.android.chat.await
import dev.parthd.android.chat.syntheticCredentials
import dev.parthd.protocol.ConfirmationDetails
import dev.parthd.protocol.PermissionAnswer
import dev.parthd.protocol.PermissionOption
import dev.parthd.protocol.PermissionRequest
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
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Parameterized LayoutGauntlet coverage for Fold Tabletop posture (Fold-C and Fold-D) across
 * landscape (841x673), portrait (673x841), 2x large font scale, and RTL.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w841dp-h841dp-xxhdpi")
class TabletopLayoutGauntletTest {
    @get:Rule val compose = createComposeRule()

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

    private val tabletopProfiles = listOf(
        LayoutProfile("fold-landscape-841x673", 841.dp, 673.dp, fontScale = 1.0f, layoutDirection = LayoutDirection.Ltr),
        LayoutProfile("fold-portrait-673x841", 673.dp, 841.dp, fontScale = 1.0f, layoutDirection = LayoutDirection.Ltr),
        LayoutProfile("fold-landscape-large-font-2x", 841.dp, 673.dp, fontScale = 2.0f, layoutDirection = LayoutDirection.Ltr),
        LayoutProfile("fold-portrait-large-font-2x", 673.dp, 841.dp, fontScale = 2.0f, layoutDirection = LayoutDirection.Ltr),
        LayoutProfile("fold-compact-412x841-large-font-2x", 412.dp, 841.dp, fontScale = 2.0f, layoutDirection = LayoutDirection.Ltr),
        LayoutProfile("fold-landscape-rtl", 841.dp, 673.dp, fontScale = 1.0f, layoutDirection = LayoutDirection.Rtl),
        LayoutProfile("fold-portrait-rtl", 673.dp, 841.dp, fontScale = 1.0f, layoutDirection = LayoutDirection.Rtl),
    )

    private fun openWorkingChat(): ChatController {
        val transcript = """[
            {"id":"u1","role":"user","content":[{"type":"text","text":"Find why queued drain is lost on Stop."}]},
            {"id":"a1","role":"assistant","content":[
                {"type":"tool_use","id":"todo-1","name":"TodoWrite","input":{"todos":"1. [completed] Reproduce Stop drop\n2. [completed] Move expiry to queue\n3. [completed] Update reducer\n4. [in_progress] Run the chat tests\n5. [pending] Verify release lint"}},
                {"type":"text","text":"Found it. A failed Stop cleared the queue before the socket confirmed the drop."}
            ]},
            {"id":"r1","role":"user","content":[{"type":"tool_result","tool_use_id":"todo-1","content":"ok"}]}
        ]"""
        val gitDiff = """{"success":true,"data":{"diff":"--- a/ChatController.kt\n+++ b/ChatController.kt\n@@ -1,2 +1,3 @@\n line1\n+line2\n","unstagedDiff":"--- a/ChatController.kt\n+++ b/ChatController.kt\n@@ -1,2 +1,3 @@\n line1\n+line2\n","branch":"fix-queued-discard","baseBranch":"main","unstagedFiles":[{"path":"ChatController.kt","additions":41,"deletions":9,"status":"modified"}],"unstagedTotalAdditions":41,"unstagedTotalDeletions":9}}"""
        val daemon = ScriptedDaemon(
            transcript,
            gitDiff = gitDiff,
            answers = mapOf(
                "daemon.load_session" to """{"session":{"messages":$transcript,"title":"Fix queued discard on Stop"},"cwd":"/workspace/anDroid","settings":{"modelId":"glm-5-3-flash","reasoningEffort":"high","interactionMode":"auto","autonomyLevel":"high","availableAutonomyLevels":["off","low","medium","high"]}}""",
                "daemon.list_terminals" to """{"terminals":[]}""",
            ),
        )
        val connection = runBlocking { daemons.connect(daemon) }
        val chat = ChatController("box", SESSION, MutableStateFlow(mapOf(MachineId("box") to connection)), syntheticCredentials, broker, scope).also { opened += it }
        runBlocking {
            chat.status.await { it == ChatStatus.Ready }
            chat.state.await { it.settings != null && it.plan != null }
            chat.models.await { it.isNotEmpty() }
            chat.changes.state.await { it.diff != null }
        }
        daemon.notify("""{"type":"droid_working_state_changed","newState":"executing_tool"}""")
        runBlocking { chat.state.await { it.working } }
        return chat
    }

    @Test
    fun tabletopHeaderSwitchQuickActionsAndComposerPassGauntlet() {
        val chat = openWorkingChat()
        compose.runLayoutGauntlet(
            profiles = tabletopProfiles,
            content = { profile ->
                val hingePx = with(LocalDensity.current) { (profile.height / 2).roundToPx() }
                CompositionLocalProvider(LocalFoldPosture provides FoldPosture.Tabletop(hingePx, hingePx)) {
                    ChatScreen(chat, "Fix queued discard on Stop", onBack = {}, machineName = "workstation")
                }
            },
        ) {
            compose.waitUntil(5_000) { compose.onAllNodesWithTag(TABLETOP_CHANGES_TAG).fetchSemanticsNodes().isNotEmpty() }
            val hingeTop = with(compose.density) { compose.onNodeWithTag(TABLETOP_HINGE_TAG).fetchSemanticsNode().boundsInRoot.top.toDp() }
            val compactLargeFont = profile.width < 600.dp && profile.fontScale > 1.5f
            val title = control("Tabletop title", compose.onNodeWithText("Fix queued discard on Stop"), minWidth = 40.dp, minHeight = 16.dp)
            val status = control("Working status", compose.onNodeWithText("Working", substring = true), minWidth = 40.dp, minHeight = 14.dp)
            val menuButton = control("Session menu", compose.onNode(hasContentDescription("Session menu")), minWidth = 44.dp, minHeight = 44.dp)
            val chatTab = control("Chat tab", compose.onNode(hasText("Chat") and hasAnyAncestor(hasTestTag(TABLETOP_SWITCH_TAG))), minWidth = 44.dp, minHeight = 44.dp, scrollTo = compactLargeFont)
            val changesTab = control("Changes tab", compose.onNode(hasText("Changes") and hasAnyAncestor(hasTestTag(TABLETOP_SWITCH_TAG))), minWidth = 44.dp, minHeight = 44.dp, scrollTo = compactLargeFont)
            val filesTab = control("Files tab", compose.onNode(hasText("Files") and hasAnyAncestor(hasTestTag(TABLETOP_SWITCH_TAG))), minWidth = 44.dp, minHeight = 44.dp, scrollTo = compactLargeFont)
            val terminalTab = control("Terminal tab", compose.onNode(hasText("Terminal") and hasAnyAncestor(hasTestTag(TABLETOP_SWITCH_TAG))), minWidth = 44.dp, minHeight = 44.dp, scrollTo = compactLargeFont)
            assertNoRowOverlap(title, chatTab, changesTab, filesTab, terminalTab, status, menuButton)
            listOf(title, chatTab, changesTab, filesTab, terminalTab, status, menuButton).forEach { headerControl ->
                check(headerControl.bounds.bottom <= hingeTop + 1.dp) {
                    "${headerControl.label} crosses below hinge in ${profile.name}"
                }
            }
            if (profile.name == "fold-portrait-large-font-2x" || compactLargeFont) {
                check(chatTab.bounds.top >= title.bounds.bottom - 1.dp) {
                    "Expected wrapped switch below title row in ${profile.name}: title=${title.bounds}, chatTab=${chatTab.bounds}, status=${status.bounds}"
                }
            }

            val stopChip = control("Stop chip", compose.onNodeWithTag(TABLETOP_STOP_TAG), minWidth = 44.dp, minHeight = 44.dp, scrollTo = true)
            val planChip = control("Plan chip", compose.onNodeWithTag(TABLETOP_PLAN_TAG), minWidth = 44.dp, minHeight = 44.dp, scrollTo = true)
            val changesChip = control("Changes chip", compose.onNodeWithTag(TABLETOP_CHANGES_TAG), minWidth = 44.dp, minHeight = 44.dp, scrollTo = true)
            assertNoRowOverlap(stopChip, planChip, changesChip)
            check(kotlin.math.abs((stopChip.bounds.top - planChip.bounds.top).value) <= 2f && kotlin.math.abs((stopChip.bounds.top - changesChip.bounds.top).value) <= 2f) {
                "Quick actions must stay on a single row in ${profile.name}: stop=${stopChip.bounds}, plan=${planChip.bounds}, changes=${changesChip.bounds}"
            }
            assertNoRowOverlap(title, chatTab, status, menuButton, stopChip, planChip, changesChip)

            val attach = control("Attach button", compose.onNode(hasContentDescription("Attach file")), minWidth = 36.dp, minHeight = 36.dp)
            val send = control("Send button", compose.onNode(hasContentDescription("Send")), minWidth = 36.dp, minHeight = 36.dp)
            assertNoRowOverlap(attach, send)
            assertNoRowOverlap(stopChip, planChip, changesChip, attach, send)
        }
    }

    @Test
    fun tabletopWithApprovalPromptPassesGauntlet() {
        val chat = openWorkingChat()
        val request = PermissionRequest(
            SESSION,
            "perm-gauntlet-tabletop",
            listOf(
                ToolConfirmation(
                    ToolUse("t1", "Execute", JsonObject(mapOf("summary" to JsonPrimitive("Run unit tests"), "command" to JsonPrimitive("./gradlew :app:testDebugUnitTest")))),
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
        runBlocking { chat.state.await { it.pendingPermissions.isNotEmpty() } }

        try {
            compose.runLayoutGauntlet(
                profiles = tabletopProfiles,
                content = { profile ->
                    val hingePx = with(LocalDensity.current) { (profile.height / 2).roundToPx() }
                    CompositionLocalProvider(LocalFoldPosture provides FoldPosture.Tabletop(hingePx, hingePx)) {
                        ChatScreen(chat, "Fix queued discard on Stop", onBack = {}, machineName = "workstation")
                    }
                },
            ) {
                control("Approval header", compose.onNodeWithText("Waiting for your approval"), minWidth = 40.dp, minHeight = 16.dp)
                control("Allow option", compose.onNodeWithText("Yes, allow"), minWidth = 40.dp, minHeight = 20.dp, scrollTo = true)
                control("Cancel option", compose.onNodeWithText("No, cancel"), minWidth = 40.dp, minHeight = 20.dp, scrollTo = true)
            }
        } finally {
            broker.answer(RequestKey(MachineId("box"), "perm-gauntlet-tabletop"), PermissionAnswer("cancel"))
            t.join(2_000)
        }
    }
}
