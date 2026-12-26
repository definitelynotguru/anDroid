package dev.parthd.android.live

import dev.parthd.android.MachineId
import android.app.Activity
import android.app.Application
import android.graphics.Bitmap
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.test.core.app.ApplicationProvider
import dev.parthd.android.AdaptiveNav
import dev.parthd.android.NavRouter
import dev.parthd.android.NavStack
import dev.parthd.android.OpenSession
import dev.parthd.android.SIDEBAR_TAG
import dev.parthd.android.Screen
import dev.parthd.android.SidebarState
import dev.parthd.android.chat.BindSessionDrafts
import dev.parthd.android.chat.ChatController
import dev.parthd.android.chat.ChatScreen
import dev.parthd.android.chat.ChatSessions
import dev.parthd.android.chat.ChatStatus
import dev.parthd.android.chat.LocalSessionDraftStore
import dev.parthd.android.chat.SessionDraftStore
import dev.parthd.android.chat.closePanel
import dev.parthd.android.chat.files.FILE_EDITOR_TAG
import dev.parthd.android.chat.showPanel
import dev.parthd.android.ui.theme.FactoryTheme
import dev.parthd.protocol.AddUserMessageParams
import dev.parthd.protocol.DaemonMethods
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import ru.noties.jlatexmath.JLatexMathAndroid
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList

/** Real sessions beside the docked sidebar and under the drawer, run with `scripts/live-lanes.sh run <port> '*TwoPaneLiveTest*'`. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w1280dp-h800dp")
class TwoPaneLiveTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private var opened: LiveDaemon? = null
    private val cleanups = mutableListOf<() -> Unit>()
    private var router = NavRouter()
    private val sidebar = SidebarState()
    private val drafts = SessionDraftStore("acct-live")

    @After
    fun tearDown() {
        cleanups.asReversed().forEach { it() }
        opened?.close()
    }

    @Test
    fun aRealSessionKeepsItsTranscriptAndDraftAcross840dp() {
        val live = LiveDaemon().also { opened = it }
        val id = recorded(live, FIRST)
        val chats = mapOf(id to live.chat(id))
        router = NavRouter(NavStack(listOf(Screen.Session(OpenSession(MachineId(LIVE_MACHINE), id, "Live two panes")))))
        val content = show(chats, sidebarTaps = emptyMap())
        waitForText(FIRST)
        compose.onNodeWithTag(SIDEBAR_TAG).assertExists()
        compose.onNode(hasSetTextAction()).performTextInput(DRAFT)
        shot(live, "two-pane-session-1280")

        cross("w600dp-h900dp", content)
        waitForText(FIRST)
        assertTrue("the sidebar is a closed drawer at 600dp", compose.onAllNodesWithTag(SIDEBAR_TAG).fetchSemanticsNodes().isEmpty())
        compose.onNodeWithText(DRAFT).assertExists()
        shot(live, "two-pane-session-600")

        cross("w1280dp-h800dp", content)
        waitForText(FIRST)
        compose.onNodeWithTag(SIDEBAR_TAG).assertExists()
        compose.onNodeWithText(DRAFT).assertExists()
        shot(live, "two-pane-session-back-to-1280")
    }

    @Test
    fun aSidebarTapSwapsTheRealSessionAndBackLeavesNewSession() {
        val live = LiveDaemon().also { opened = it }
        val first = recorded(live, FIRST)
        val second = recorded(live, SECOND)
        val chats = mapOf(first to live.chat(first), second to live.chat(second))
        router = NavRouter(NavStack(listOf(Screen.Inbox, Screen.Session(OpenSession(MachineId(LIVE_MACHINE), first, "First")))))
        show(chats, sidebarTaps = mapOf("Open second" to second))
        waitForText(FIRST)
        shot(live, "two-pane-sidebar-tap-before")

        compose.onNodeWithText("Open second").performClick()
        waitForText(SECOND)
        assertTrue(router.screens.size == 1)
        shot(live, "two-pane-sidebar-tap-after")

        compose.runOnUiThread { compose.activity.onBackPressedDispatcher.onBackPressed() }
        waitForText(EMPTY)
        shot(live, "two-pane-sidebar-tap-back")
    }

    @Test
    fun logOutBesideARealSessionWithAnUnsavedEditAsksThenSaveWritesTheFileAndClosesTheChat() {
        val live = LiveDaemon().also { opened = it }
        val file = File(live.folder, NOTES).apply { writeText("val before = 1\n") }
        val id = live.newSession("anDroid live two panes log out").sessionId
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        cleanups += { scope.cancel() }
        val chats = ChatSessions(scope, live.connections, live.credentials, live.broker)
        cleanups += { chats.close(LIVE_MACHINE, id) }
        val events = CopyOnWriteArrayList<String>()
        router = NavRouter(
            initial = NavStack(listOf(Screen.Session(OpenSession(MachineId(LIVE_MACHINE), id, "Live log out")))),
            closeChat = { machineId, sessionId ->
                events += "closed $sessionId"
                chats.close(machineId.value, sessionId)
            },
            onLogOut = { events += SIGNED_OUT },
        )
        // The library's init provider does not run under Robolectric.
        JLatexMathAndroid.init(ApplicationProvider.getApplicationContext())
        compose.setContent {
            FactoryTheme {
                AdaptiveNav(
                    router = router,
                    sidebarState = sidebar,
                    sidebar = {
                        Column {
                            BasicText("Sidebar")
                            BasicText(LOG_OUT, Modifier.clickable { router.requestLogOut(sidebar) })
                        }
                    },
                    home = { BasicText(EMPTY) },
                    screen = { screen ->
                        if (screen is Screen.Session) key(screen.open.sessionId) {
                            ChatScreen(chats.open(LIVE_MACHINE, screen.open.sessionId), screen.open.title, onBack = { router.requestClose(screen) })
                        }
                    },
                )
            }
        }
        compose.waitUntil(LOAD_MS) { chats.open(LIVE_MACHINE, id).status.value == ChatStatus.Ready }
        compose.showPanel("Files")
        waitForText(NOTES)
        compose.onNodeWithText(NOTES).performClick()
        waitForText("val before = 1")
        compose.onNodeWithText("Edit").performClick()
        compose.onNodeWithTag(FILE_EDITOR_TAG).performTextReplacement("val after = 2\n")
        compose.closePanel()

        compose.onNodeWithText(LOG_OUT).performClick()
        waitForText("Save changes before leaving this session?")
        shot(live, "two-pane-log-out-prompt")
        assertEquals(emptyList<String>(), events.toList())
        assertEquals("val before = 1\n", file.readText())

        compose.onNodeWithText("Save").performClick()
        compose.waitUntil(LOAD_MS) { SIGNED_OUT in events }
        assertEquals(listOf(SIGNED_OUT, "closed $id"), events.toList())
        assertEquals("val after = 2\n", file.readText())
        waitForText(EMPTY)
        shot(live, "two-pane-log-out-after")
    }

    private fun recorded(live: LiveDaemon, text: String): String {
        val id = live.newSession("anDroid live two panes").sessionId
        runBlocking { live.connection.call(DaemonMethods.AddUserMessage, AddUserMessageParams(id, text, skipAgentLoop = true)) }
        return id
    }

    private fun show(chats: Map<String, ChatController>, sidebarTaps: Map<String, String>): @Composable () -> Unit {
        val content: @Composable () -> Unit = {
            FactoryTheme {
                (LocalActivity.current as? ComponentActivity)?.let { BindSessionDrafts(drafts, it.savedStateRegistry) }
                CompositionLocalProvider(LocalSessionDraftStore provides drafts) {
                    AdaptiveNav(
                        router = router,
                        sidebarState = sidebar,
                        sidebar = {
                            Column {
                                BasicText("Sidebar")
                                sidebarTaps.forEach { (label, id) ->
                                    BasicText(label, Modifier.clickable { router.requestFromHome(Screen.Session(OpenSession(MachineId(LIVE_MACHINE), id, "")), sidebar) })
                                }
                            }
                        },
                        home = { BasicText(EMPTY) },
                        screen = { screen ->
                            when (screen) {
                                is Screen.Session -> key(screen.open.sessionId) { ChatScreen(chats.getValue(screen.open.sessionId), screen.open.title, onBack = {}) }
                                else -> BasicText("Inbox")
                            }
                        },
                    )
                }
            }
        }
        compose.setContent(content)
        return content
    }

    private fun cross(qualifiers: String, content: @Composable () -> Unit) {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val recreated = object : Application.ActivityLifecycleCallbacks {
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {
                if (savedInstanceState != null) (activity as ComponentActivity).setContent(content = content)
            }

            override fun onActivityStarted(activity: Activity) {}
            override fun onActivityResumed(activity: Activity) {}
            override fun onActivityPaused(activity: Activity) {}
            override fun onActivityStopped(activity: Activity) {}
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
            override fun onActivityDestroyed(activity: Activity) {}
        }
        app.registerActivityLifecycleCallbacks(recreated)
        cleanups += { app.unregisterActivityLifecycleCallbacks(recreated) }
        RuntimeEnvironment.setQualifiers(qualifiers)
        compose.activityRule.scenario.recreate()
        compose.waitForIdle()
        app.unregisterActivityLifecycleCallbacks(recreated)
    }

    private fun waitForText(text: String) = compose.waitUntil(LOAD_MS) {
        compose.onAllNodes(hasText(text), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
    }

    private fun shot(live: LiveDaemon, name: String) {
        compose.waitForIdle()
        val bitmap = compose.onRoot().captureToImage().asAndroidBitmap()
        live.shots.mkdirs()
        val file = File(live.shots, "$name.png")
        file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        println("LIVE screenshot ${file.absolutePath}")
    }

    private companion object {
        const val FIRST = "Recorded for the two-pane lane, first session"
        const val SECOND = "Recorded for the two-pane lane, second session"
        const val DRAFT = "half a thought across widths"
        const val EMPTY = "New session screen"
        const val LOAD_MS = 20_000L
        const val NOTES = "notes.kt"
        const val LOG_OUT = "Log out"
        const val SIGNED_OUT = "signed out"
    }
}
