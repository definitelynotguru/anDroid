package dev.parthd.android.screens

import dev.parthd.android.MachineId

import android.app.Application
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.ResolveInfo
import android.speech.RecognizerIntent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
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
import dev.parthd.android.chat.TABLETOP_SWITCH_TAG
import dev.parthd.android.chat.await
import dev.parthd.android.chat.syntheticCredentials
import dev.parthd.android.ui.theme.FactoryTheme
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import ru.noties.jlatexmath.JLatexMathAndroid

private const val TERMINAL_SCREEN =
    "[dev@workstation anDroid]$ ./gradlew :app:testDebugUnitTest\\r\\n" +
        "> Task :app:compileDebugKotlin\\r\\n" +
        "> Task :app:testDebugUnitTest\\r\\n" +
        "ChatControllerTest > failedStopGivesBackDrain \\u001b[32mPASSED\\u001b[0m\\r\\n" +
        "ChatControllerTest > stopWhileQueued \\u001b[32mPASSED\\u001b[0m\\r\\n" +
        "\\u001b[90m1412 / 1699 tests · 38s\\u001b[0m\\r\\n" +
        "\\u001b[33m<==========---> 83% EXECUTING\\u001b[0m"

/** Captures 841x673 foldable tabletop screenshots (Fold-C, Fold-D, and Changes on top) in dark & light themes. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w841dp-h673dp-xxhdpi")
class TabletopScreenshotTest {
    @get:Rule val compose = createComposeRule()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val broker = ApprovalsBroker()
    private val daemons = DaemonHarness(broker)
    private val opened = mutableListOf<ChatController>()
    private val outDir = File("build/screenshots/r3")

    @Before
    fun setup() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        JLatexMathAndroid.init(app)
        val info = ResolveInfo().apply { activityInfo = ActivityInfo().apply { packageName = "com.example.voice"; name = "Recognizer"; applicationInfo = app.applicationInfo } }
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
        shadowOf(app.packageManager).addResolveInfoForIntent(intent, info)
    }

    @After
    fun tearDown() {
        opened.forEach { it.close() }
        daemons.close()
        scope.cancel()
    }

    private fun sampleTabletopChat(): Pair<ScriptedDaemon, ChatController> {
        val transcript = """[
            {"id":"a1","role":"assistant","content":[
                {"type":"tool_use","id":"todo-1","name":"TodoWrite","input":{"todos":"1. [completed] Reproduce failed Stop\n2. [completed] Move expiry to event queue\n3. [completed] Update state reducer\n4. [in_progress] Run the chat tests\n5. [pending] Verify release gate"}},
                {"type":"tool_use","id":"t1","name":"Edit","input":{"file_path":"ChatController.kt","old_str":"old","new_str":"new"}},
                {"type":"tool_use","id":"t2","name":"Execute","input":{"command":"gradlew :app:testDebugUnitTest"}}
            ]},
            {"id":"r1","role":"user","content":[
                {"type":"tool_result","tool_use_id":"todo-1","content":"ok"},
                {"type":"tool_result","tool_use_id":"t1","content":"ok"}
            ]},
            {"id":"a2","role":"assistant","content":[{"type":"text","text":"Found it. A failed Stop cleared the queue before the socket confirmed the drop, so the drain it held never came back. I moved the expiry into the attachment's event queue and I'm running the chat tests now."}]}
        ]"""
        val models = """{"models":[
            {"id":"glm-5-3-flash","displayName":"GLM-5.3-Flash","shortDisplayName":"GLM-5.3-Flash","modelProvider":"factory","supportedReasoningEfforts":["low","medium","high"],"defaultReasoningEffort":"high","tokenMultiplier":0.06}
        ]}"""
        val diffText = """--- a/app/ChatController.kt
+++ b/app/ChatController.kt
@@ -118,6 +118,9 @@
     private fun expireStop(attempt: String) {
-        queued.clear()
+        events.trySend(StopExpired(attempt))
     }"""
        val gitDiff = """{"success":true,"data":{"diff":${kotlinx.serialization.json.Json.encodeToString(kotlinx.serialization.serializer<String>(), diffText)},"unstagedDiff":${kotlinx.serialization.json.Json.encodeToString(kotlinx.serialization.serializer<String>(), diffText)},"branch":"fix-queued-discard","baseBranch":"main","unstagedFiles":[{"path":"app/ChatController.kt","additions":31,"deletions":6,"status":"modified"},{"path":"app/Composer.kt","additions":10,"deletions":3,"status":"modified"}],"unstagedTotalAdditions":41,"unstagedTotalDeletions":9,"stagedFiles":[],"untrackedFiles":[]}}"""
        val daemon = ScriptedDaemon(
            transcript,
            gitDiff = gitDiff,
            answers = mapOf(
                "daemon.load_session" to """{"session":{"messages":$transcript,"title":"Fix queued discard on Stop"},"cwd":"/workspace/anDroid","settings":{"modelId":"glm-5-3-flash","reasoningEffort":"high","interactionMode":"auto","autonomyLevel":"high","availableAutonomyLevels":["off","low","medium","high"]}}""",
                "daemon.list_models" to models,
                "daemon.list_terminals" to """{"terminals":[]}""",
                "daemon.create_terminal" to """{"success":true}""",
            ),
        )
        val connection = runBlocking { daemons.connect(daemon) }
        val chat = ChatController("box", SESSION, MutableStateFlow(mapOf(MachineId("box") to connection)), syntheticCredentials, broker, scope).also { opened += it }
        runBlocking {
            chat.status.await { it == ChatStatus.Ready }
            chat.models.await { it.isNotEmpty() }
            chat.state.await { it.settings != null && it.plan != null }
            chat.changes.state.await { it.diff != null }
        }
        daemon.notify("""{"type":"droid_working_state_changed","newState":"executing_tool"}""")
        runBlocking { chat.state.await { it.working } }
        return daemon to chat
    }

    private fun captureTabletop(
        name: String,
        dark: Boolean,
        prepare: (ScriptedDaemon, ChatController) -> Unit = { _, _ -> },
    ) {
        val (daemon, chat) = sampleTabletopChat()
        compose.setContent {
            val hingePx = with(LocalDensity.current) { 336.dp.roundToPx() }
            FactoryTheme(dark = dark) {
                CompositionLocalProvider(LocalFoldPosture provides FoldPosture.Tabletop(hingePx, hingePx)) {
                    Box(Modifier.size(841.dp, 673.dp).background(FactoryTheme.colors.page)) {
                        ChatScreen(chat, "Fix queued discard on Stop", onBack = {}, machineName = "workstation")
                    }
                }
            }
        }
        compose.waitForIdle()
        compose.waitUntil(5_000) { compose.onAllNodesWithTag(TABLETOP_CHANGES_TAG).fetchSemanticsNodes().isNotEmpty() }
        compose.waitForIdle()
        prepare(daemon, chat)
        compose.waitForIdle()
        compose.saveShot(name, outDir)
    }

    @Test
    fun captureFoldCChatDark() = captureTabletop("Fold-C-tabletop-chat-dark", dark = true)

    @Test
    fun captureFoldCChatLight() = captureTabletop("Fold-C-tabletop-chat-light", dark = false)

    @Test
    fun captureFoldDTerminalDark() = captureTabletop("Fold-D-tabletop-terminal-dark", dark = true, prepare = ::openTerminalWithOutput)

    @Test
    fun captureFoldDTerminalLight() = captureTabletop("Fold-D-tabletop-terminal-light", dark = false, prepare = ::openTerminalWithOutput)

    @Test
    fun captureFoldChangesDark() = captureTabletop("Fold-tabletop-changes-dark", dark = true, prepare = ::openChanges)

    @Test
    fun captureFoldChangesLight() = captureTabletop("Fold-tabletop-changes-light", dark = false, prepare = ::openChanges)

    private fun openChanges(daemon: ScriptedDaemon, chat: ChatController) {
        compose.onNode(hasText("Changes") and hasAnyAncestor(hasTestTag(TABLETOP_SWITCH_TAG))).performClick()
        settle { chat.changes.state.value.diff?.unstagedDiff?.isNotEmpty() == true }
    }

    private fun openTerminalWithOutput(daemon: ScriptedDaemon, chat: ChatController) {
        compose.onNode(hasText("Terminal") and hasAnyAncestor(hasTestTag(TABLETOP_SWITCH_TAG))).performClick()
        settle { compose.onAllNodesWithText("Create new terminal").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Create new terminal").performClick()
        settle { daemon.calls.any { it.first == "daemon.create_terminal" } }
        val id = chat.terminals.state.value.tabs.single().id
        daemon.notify("""{"type":"daemon.terminal_data","terminalId":"$id","data":"$TERMINAL_SCREEN"}""")
        settle { chat.terminals.state.value.tabs.single().session.emulator?.screen?.transcriptText?.contains("EXECUTING") == true }
    }

    private fun settle(done: () -> Boolean) {
        val deadline = System.nanoTime() + 5_000_000_000
        while (!done()) {
            check(System.nanoTime() < deadline) { "timed out waiting for tabletop state" }
            compose.waitForIdle()
            Thread.sleep(10)
        }
        compose.waitForIdle()
    }
}
