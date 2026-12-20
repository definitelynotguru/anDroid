package dev.parthd.android.chat

import dev.parthd.android.MachineId

import android.app.Activity
import android.app.Application
import android.os.Bundle
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.Composable
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ApplicationProvider
import dev.parthd.android.ui.theme.FactoryTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows

@RunWith(RobolectricTestRunner::class)
class ChatTabsTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val broker = ApprovalsBroker()
    private val daemons = DaemonHarness(broker)
    private val cleanups = mutableListOf<() -> Unit>()
    private var composeContentSet = false

    @After
    fun tearDown() {
        cleanups.asReversed().forEach { it() }
        scope.cancel()
        daemons.close()
    }

    @Test
    fun aTurnThatSettlesInTheBackgroundOnlyFetchesStatsAndComingBackLoadsTheHunks() {
        val (daemon, chat) = openChanges()
        compose.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
        settleATurn(daemon, chat)
        awaitDiffs(daemon, 3)
        assertEquals(listOf("true", null, "true"), statsOnly(daemon))

        compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        awaitDiffs(daemon, 4)
        assertEquals(listOf("true", null, "true", null), statsOnly(daemon))
    }

    @Test
    fun twoSettlesInTheBackgroundStayStatsOnlyAndComingBackLoadsExactlyOneFullDiff() {
        val (daemon, chat) = openChanges()
        compose.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
        settleATurn(daemon, chat)
        awaitDiffs(daemon, 3)
        settleATurn(daemon, chat)
        awaitDiffs(daemon, 4)
        assertEquals(listOf("true", null, "true", "true"), statsOnly(daemon))

        compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        awaitDiffs(daemon, 5)
        Thread.sleep(QUIET_MS)
        assertEquals(listOf("true", null, "true", "true", null), statsOnly(daemon))
    }

    @Test
    fun aPauseWithoutAStopKeepsLoadingTheHunks() {
        val (daemon, chat) = openChanges()
        compose.activityRule.scenario.moveToState(Lifecycle.State.STARTED)
        settleATurn(daemon, chat)
        awaitDiffs(daemon, 3)
        assertEquals(listOf("true", null, null), statsOnly(daemon))
    }

    @Test
    fun rotatingOnChangesSendsNoExtraFullDiff() {
        lateinit var content: @Composable () -> Unit
        val (daemon, chat) = openChanges { content = it }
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

        compose.activityRule.scenario.recreate()
        compose.waitForIdle()
        assertTrue("the Changes tab did not come back", compose.onAllNodesWithText("Branch", substring = true).fetchSemanticsNodes().isNotEmpty())
        Thread.sleep(QUIET_MS)
        assertEquals(listOf("true", null), statsOnly(daemon))

        settleATurn(daemon, chat)
        awaitDiffs(daemon, 3)
        assertEquals(listOf("true", null, null), statsOnly(daemon))
    }

    @Test
    fun aTurnThatSettlesOnTheChatTabOnlyFetchesStats() {
        val (daemon, chat) = openChat()
        settleATurn(daemon, chat)
        awaitDiffs(daemon, 2)
        Thread.sleep(QUIET_MS)
        assertEquals(listOf("true", "true"), statsOnly(daemon))
    }

    @Test
    fun tappingBackToChatThenSettlingOnlyFetchesStats() {
        val (daemon, chat) = openChanges()
        compose.closePanel()
        compose.waitForIdle()
        settleATurn(daemon, chat)
        awaitDiffs(daemon, 3)
        Thread.sleep(QUIET_MS)
        assertEquals(listOf("true", null, "true"), statsOnly(daemon))
    }

    @Test
    fun goingToTheBackgroundMidTurnStillSettlesStatsOnly() {
        val (daemon, chat) = openChanges()
        runBlocking {
            daemon.notify("""{"type":"droid_working_state_changed","newState":"thinking"}""")
            chat.state.await { it.working }
        }
        compose.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
        runBlocking {
            daemon.notify("""{"type":"droid_working_state_changed","newState":"idle"}""")
            chat.state.await { !it.working }
        }
        awaitDiffs(daemon, 3)
        assertEquals(listOf("true", null, "true"), statsOnly(daemon))
    }

    @Test
    fun tappingRefreshLooksUpThePrPastTheDaemonsCache() {
        val (daemon, _) = openChanges(diff = DIFF_WITH_PR)
        assertTrue(lookups(daemon).isEmpty())

        compose.onNodeWithContentDescription("More changes actions").performClick()
        compose.onNodeWithText("Refresh").performClick()
        awaitDiffs(daemon, 3)
        val deadline = System.nanoTime() + 5_000_000_000
        while (lookups(daemon).isEmpty()) {
            check(System.nanoTime() < deadline) { "tapping Refresh sent no PR lookup" }
            Thread.sleep(10)
        }
        assertEquals(
            """{"lookups":[{"subject":{"sessionId":"$SESSION","kind":"branch"},"invalidate":true,"reason":"manual_refresh"}]}""",
            lookups(daemon).single().toString(),
        )
    }

    /** A loaded session on the Changes tab, after its first stats-only refresh and the full diff the tab opened. */
    private fun openChanges(diff: String = DIFF, capture: (@Composable () -> Unit) -> Unit = {}): Pair<ScriptedDaemon, ChatController> {
        val opened = openChat(diff, capture)
        compose.showPanel("Changes")
        awaitDiffs(opened.first, 2)
        return opened
    }

    /** A loaded session on the Chat tab, after its first stats-only refresh. */
    private fun openChat(diff: String = DIFF, capture: (@Composable () -> Unit) -> Unit = {}): Pair<ScriptedDaemon, ChatController> {
        val daemon = ScriptedDaemon("[]", gitDiff = diff)
        val connection = runBlocking { daemons.connect(daemon) }
        val chat = ChatController("box", SESSION, MutableStateFlow(mapOf(MachineId("box") to connection)), syntheticCredentials, broker, scope)
        cleanups += { chat.close() }
        runBlocking { chat.status.await { it == ChatStatus.Ready } }
        awaitDiffs(daemon, 1)
        val content: @Composable () -> Unit = { FactoryTheme { ChatScreen(chat, "Title", onBack = {}) } }
        capture(content)
        composeContentSet = true
        compose.setContent(content)
        return daemon to chat
    }

    private fun settleATurn(daemon: ScriptedDaemon, chat: ChatController) = runBlocking {
        daemon.notify("""{"type":"droid_working_state_changed","newState":"thinking"}""")
        chat.state.await { it.working }
        daemon.notify("""{"type":"droid_working_state_changed","newState":"idle"}""")
        chat.state.await { !it.working }
    }

    private fun diffCalls(daemon: ScriptedDaemon) = daemon.calls.filter { it.first == "daemon.get_git_diff" }

    private fun lookups(daemon: ScriptedDaemon) = daemon.calls.filter { it.first == "daemon.resolve_pull_request_statuses" }.map { it.second }

    private fun statsOnly(daemon: ScriptedDaemon) = diffCalls(daemon).map { it.second["statsOnly"]?.jsonPrimitive?.content }

    /** Idles Compose when a resumed root exists, otherwise drains the main looper directly to avoid ComposeRootRegistry's 2 s wait. */
    private fun awaitDiffs(daemon: ScriptedDaemon, count: Int) {
        if (composeContentSet && runCatching { compose.activityRule.scenario.state }.getOrNull() == Lifecycle.State.RESUMED) {
            compose.waitForIdle()
        } else {
            Shadows.shadowOf(Looper.getMainLooper()).idle()
        }
        val deadline = System.nanoTime() + 5_000_000_000
        while (diffCalls(daemon).size < count) {
            check(System.nanoTime() < deadline) { "expected $count get_git_diff calls, got ${statsOnly(daemon)}" }
            Thread.sleep(10)
        }
    }

    private companion object {
        const val DIFF = """{"success":true,"data":{"diff":"","branch":"feature","baseBranch":"main"}}"""
        const val DIFF_WITH_PR = """{"success":true,"data":{"diff":"","branch":"feature","baseBranch":"main","remoteUrl":"git@github.com:owner/repo.git",""" +
            """"pullRequestStatus":{"state":"open","url":"https://github.com/owner/repo/pull/7"}}}"""
        const val QUIET_MS = 200L
    }
}
