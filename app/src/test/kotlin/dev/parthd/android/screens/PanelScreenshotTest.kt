package dev.parthd.android.screens

import dev.parthd.android.MachineId

import androidx.activity.ComponentActivity
import androidx.compose.runtime.remember
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import dev.parthd.android.AdaptiveNav
import dev.parthd.android.NavRouter
import dev.parthd.android.NavStack
import dev.parthd.android.OpenSession
import dev.parthd.android.Screen
import dev.parthd.android.SidebarState
import dev.parthd.android.chat.ApprovalsBroker
import dev.parthd.android.chat.ChatController
import dev.parthd.android.chat.ChatScreen
import dev.parthd.android.chat.ChatStatus
import dev.parthd.android.chat.DaemonHarness
import dev.parthd.android.chat.SESSION
import dev.parthd.android.chat.ScriptedDaemon
import dev.parthd.android.chat.await
import dev.parthd.android.chat.syntheticCredentials
import dev.parthd.android.sessions.ProjectGroup
import dev.parthd.android.sessions.SessionStatus
import dev.parthd.android.sessions.SessionSummary
import dev.parthd.android.sessions.SessionsState
import dev.parthd.android.ui.theme.FactoryTheme
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * The session panel open at the four window classes, written to build/screenshots/panels for comparison with the Paper
 * artboards C, R, S, T, U, Tablet D, and Fold A and B.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PanelScreenshotTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val broker = ApprovalsBroker()
    private val daemons = DaemonHarness(broker)
    private val chats = mutableListOf<ChatController>()
    private val now = System.currentTimeMillis() / 1000
    private val sessions = SessionsState.Loaded(
        listOf(
            ProjectGroup(
                MachineId("box"), null, "/work/anDroid", "anDroid",
                listOf(
                    SessionSummary(SESSION, MachineId("box"), TITLE, SessionStatus.Idle, "/work/anDroid", now - 60),
                    SessionSummary("s2", MachineId("box"), "Tidy the settings store", SessionStatus.Idle, "/work/anDroid", now - 86_400),
                ),
            ),
        ),
    )

    @After
    fun tearDown() {
        chats.forEach { it.close() }
        scope.cancel()
        daemons.close()
    }

    private fun shot(name: String, tab: String = "Changes", dark: Boolean = true, picking: Boolean = false) {
        val chat = openChat()
        compose.setContent {
            FactoryTheme(dark = dark) {
                AdaptiveNav(
                    router = remember { NavRouter(NavStack(listOf(Screen.Session(OpenSession(MachineId("box"), SESSION, TITLE))))) },
                    sidebarState = remember { SidebarState() },
                    sidebar = { toggle -> ShotSidebar(sessions, toggle, selected = SESSION) },
                    home = {},
                    screen = { ChatScreen(chat, TITLE, onBack = {}) },
                )
            }
        }
        awaitText("Review")
        compose.onNodeWithText("Review").performClick()
        awaitText("Uncommitted", substring = true)
        awaitText("Queue.kt", substring = true)
        if (tab != "Changes" || picking) compose.onNode(hasContentDescription("Add panel")).performClick()
        when (tab) {
            "Files" -> {
                compose.onNodeWithText("Browse the session's workspace").performClick()
                awaitText("README.md")
            }
            "Terminal" -> {
                compose.onNodeWithText("A shell on the session computer").performClick()
                awaitText("Create new terminal")
                compose.onNodeWithText("Create new terminal").performClick()
                awaitText("Terminal 1")
            }
        }
        compose.waitForIdle()
        compose.saveShot(name, File("build/screenshots/panels"))
    }

    @Test @Config(qualifiers = "w412dp-h915dp") fun compactChanges() = shot("w412-changes-dark")
    @Test @Config(qualifiers = "w412dp-h915dp") fun compactFiles() = shot("w412-files-dark", "Files")
    @Test @Config(qualifiers = "w412dp-h915dp") fun compactTerminal() = shot("w412-terminal-dark", "Terminal")
    @Test @Config(qualifiers = "w412dp-h915dp") fun compactOpenPanelSheet() = shot("w412-open-panel-dark", picking = true)
    @Test @Config(qualifiers = "w673dp-h841dp") fun mediumChanges() = shot("w673-changes-dark")
    @Test @Config(qualifiers = "w841dp-h673dp") fun expandedChanges() = shot("w841-changes-dark")
    @Test @Config(qualifiers = "w1280dp-h800dp") fun largeChanges() = shot("w1280-changes-dark")
    @Test @Config(qualifiers = "w1280dp-h800dp") fun largeChangesLight() = shot("w1280-changes-light", dark = false)

    private fun openChat(): ChatController {
        val daemon = ScriptedDaemon(
            TRANSCRIPT,
            gitDiff = DIFF,
            answers = mapOf(
                "daemon.list_files" to """{"files":["README.md","app/Queue.kt","app/Stop.kt","docs/SPEC.md"],"totalFiles":4,"truncated":false}""",
                "daemon.list_terminals" to """{"terminals":[]}""",
                "daemon.create_terminal" to """{"success":true}""",
            ),
        )
        val connection = runBlocking { daemons.connect(daemon) }
        val chat = ChatController("box", SESSION, MutableStateFlow(mapOf(MachineId("box") to connection)), syntheticCredentials, broker, scope)
        chats += chat
        runBlocking { chat.status.await { it == ChatStatus.Ready } }
        return chat
    }

    private fun awaitText(text: String, substring: Boolean = false) {
        val deadline = System.nanoTime() + 5_000_000_000
        while (compose.onAllNodesWithText(text, substring = substring).fetchSemanticsNodes().isEmpty()) {
            check(System.nanoTime() < deadline) { "timed out waiting for \"$text\"" }
            compose.waitForIdle()
            Thread.sleep(10)
        }
    }

    private companion object {
        const val TITLE = "Fix queued discard on Stop"
        const val TRANSCRIPT = """[{"id":"u1","role":"user","content":[{"type":"text","text":"A Stop that fails should still give back the queued drain. Can you find why it gets lost?"}]},""" +
            """{"id":"a1","role":"assistant","content":[{"type":"text","text":"Found it. A failed Stop cleared the queue before the socket confirmed the drop, so the drain it held never came back. I moved the expiry into the attachment's event queue."}]}]"""
        const val PATCH = "diff --git a/app/Queue.kt b/app/Queue.kt\n--- a/app/Queue.kt\n+++ b/app/Queue.kt\n@@ -212,6 +212,7 @@ fun stop()\n     val attempt = drain.take()\n-    queue.clear()\n-    socket.send(Stop)\n+    socket.send(Stop(attempt.id))\n+    events.onExpired(attempt) {\n+        drain.giveBack(attempt)\n+    }\n     return attempt\n"
        val DIFF = """{"success":true,"data":{"diff":"","unstagedDiff":"${PATCH.replace("\n", "\\n")}","branch":"fix-queued-discard","baseBranch":"main",""" +
            """"unstagedFiles":[{"path":"app/Queue.kt","additions":41,"deletions":9,"status":"modified"},{"path":"app/Stop.kt","additions":0,"deletions":0,"status":"added"}],""" +
            """"unstagedTotalAdditions":41,"unstagedTotalDeletions":9}}"""
    }
}
