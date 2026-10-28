package dev.parthd.android.live

import android.app.Activity
import android.app.Application
import android.graphics.Bitmap
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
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
import androidx.test.core.app.ApplicationProvider
import dev.parthd.android.AdaptiveNav
import dev.parthd.android.EmptyPane
import dev.parthd.android.HOME_PANE_TAG
import dev.parthd.android.NavStack
import dev.parthd.android.OpenSession
import dev.parthd.android.Screen
import dev.parthd.android.chat.ChatController
import dev.parthd.android.chat.ChatScreen
import dev.parthd.android.ui.theme.FactoryTheme
import dev.parthd.protocol.AddUserMessageParams
import dev.parthd.protocol.DaemonMethods
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/** Real sessions in the two-pane layout, run with `scripts/live-lanes.sh run <port> '*TwoPaneLiveTest*'`. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w1280dp-h800dp")
class TwoPaneLiveTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private var opened: LiveDaemon? = null
    private val cleanups = mutableListOf<() -> Unit>()
    private var stack by mutableStateOf(NavStack())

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
        stack = NavStack(listOf(Screen.Session(OpenSession(LIVE_MACHINE, id, "Live two panes"))))
        val content = show(chats, homeTaps = emptyMap())
        waitForText(FIRST)
        compose.onNodeWithTag(HOME_PANE_TAG).assertExists()
        compose.onNode(hasSetTextAction()).performTextInput(DRAFT)
        shot(live, "two-pane-session-1280")

        cross("w600dp-h900dp", content)
        waitForText(FIRST)
        assertTrue("one pane at 600dp", compose.onAllNodesWithTag(HOME_PANE_TAG).fetchSemanticsNodes().isEmpty())
        compose.onNodeWithText(DRAFT).assertExists()
        shot(live, "two-pane-session-600")

        cross("w1280dp-h800dp", content)
        waitForText(FIRST)
        compose.onNodeWithTag(HOME_PANE_TAG).assertExists()
        compose.onNodeWithText(DRAFT).assertExists()
        shot(live, "two-pane-session-back-to-1280")
    }

    @Test
    fun aHomeTapSwapsTheRealSessionInTheRightPaneAndBackLeavesTheEmptyPane() {
        val live = LiveDaemon().also { opened = it }
        val first = recorded(live, FIRST)
        val second = recorded(live, SECOND)
        val chats = mapOf(first to live.chat(first), second to live.chat(second))
        stack = NavStack(listOf(Screen.Inbox, Screen.Session(OpenSession(LIVE_MACHINE, first, "First"))))
        show(chats, homeTaps = mapOf("Open second" to second))
        waitForText(FIRST)
        shot(live, "two-pane-home-tap-before")

        compose.onNodeWithText("Open second").performClick()
        waitForText(SECOND)
        assertTrue(stack.screens.size == 1)
        shot(live, "two-pane-home-tap-after")

        compose.runOnUiThread { compose.activity.onBackPressedDispatcher.onBackPressed() }
        waitForText(EMPTY)
        shot(live, "two-pane-home-tap-back")
    }

    private fun recorded(live: LiveDaemon, text: String): String {
        val id = live.newSession("anDroid live two panes").sessionId
        runBlocking { live.connection.call(DaemonMethods.AddUserMessage, AddUserMessageParams(id, text, skipAgentLoop = true)) }
        return id
    }

    private fun show(chats: Map<String, ChatController>, homeTaps: Map<String, String>): @Composable () -> Unit {
        val content: @Composable () -> Unit = {
            FactoryTheme {
                AdaptiveNav(
                    stack = stack,
                    onBack = { stack = stack.pop() },
                    home = {
                        Column {
                            BasicText("Home")
                            homeTaps.forEach { (label, id) ->
                                BasicText(label, Modifier.clickable { stack = stack.fromHome(Screen.Session(OpenSession(LIVE_MACHINE, id, ""))) })
                            }
                        }
                    },
                    screen = { screen ->
                        when (screen) {
                            is Screen.Session -> key(screen.open.sessionId) { ChatScreen(chats.getValue(screen.open.sessionId), screen.open.title, onBack = {}) }
                            else -> BasicText("Inbox")
                        }
                    },
                    empty = { EmptyPane(onNewSession = {}, canStart = true) },
                )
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
        const val EMPTY = "Open a session from the list, or start a new one."
        const val LOAD_MS = 20_000L
    }
}
