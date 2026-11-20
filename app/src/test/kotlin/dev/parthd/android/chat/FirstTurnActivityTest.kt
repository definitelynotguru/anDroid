package dev.parthd.android.chat

import android.app.Activity
import android.app.Application
import android.content.Context
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.test.core.app.ApplicationProvider
import dev.parthd.android.AdaptiveNav
import dev.parthd.android.NavStack
import dev.parthd.android.OpenSession
import dev.parthd.android.Screen
import dev.parthd.android.SidebarState
import dev.parthd.android.landNewSession
import dev.parthd.android.moveTo
import dev.parthd.android.machines.ConnectionMode
import dev.parthd.android.machines.Kind
import dev.parthd.android.machines.Machine
import dev.parthd.android.machines.MachineStatus
import dev.parthd.android.machines.MachineUi
import dev.parthd.android.ui.theme.FactoryTheme
import dev.parthd.protocol.DaemonConnection
import dev.parthd.protocol.ModelInfo
import dev.parthd.protocol.SessionSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import ru.noties.jlatexmath.JLatexMathAndroid
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger

/** Activity-level first-turn tests through AdaptiveNav, NavStack, real Back, recreation, and real SharedPreferences. */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w411dp-h891dp")
class FirstTurnActivityTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val broker = ApprovalsBroker()
    private val daemons = DaemonHarness(broker)
    private val connections = MutableStateFlow<Map<String, DaemonConnection>>(emptyMap())
    private val cleanups = mutableListOf<() -> Unit>()
    private val harbor = MachineUi(Machine("box", "Harbor", Kind.BYOM, "", "", listOf("/home/dev/app"), null, ConnectionMode.RELAY), MachineStatus.Online)
    private val defaults = SessionDefaults(
        SessionSettings("m1", "high", interactionMode = MODE_NORMAL, autonomyLevel = "low"),
        listOf(ModelInfo("m1", "Model One", supportedReasoningEfforts = listOf("low", "high"))),
    )

    private val appContext: Context get() = ApplicationProvider.getApplicationContext()

    @Before
    fun setUp() {
        appContext.getSharedPreferences("first_turns", Context.MODE_PRIVATE).edit().clear().commit()
        JLatexMathAndroid.init(appContext)
    }

    @After
    fun tearDown() {
        cleanups.asReversed().forEach { it() }
        scope.cancel()
        daemons.close()
        appContext.getSharedPreferences("first_turns", Context.MODE_PRIVATE).edit().clear().commit()
    }

    private fun process() = CoroutineScope(SupervisorJob(scope.coroutineContext.job) + Dispatchers.Default)

    private fun sessions(process: CoroutineScope = scope) =
        ChatSessions(process, connections, syntheticCredentials, broker, firstTurns = FirstTurnStore(appContext))

    private fun composer() = compose.onAllNodes(hasSetTextAction())[0].fetchSemanticsNode().config[SemanticsProperties.EditableText].text

    private fun back() {
        compose.runOnUiThread { compose.activity.onBackPressedDispatcher.onBackPressed() }
        compose.waitForIdle()
    }

    private fun recreate(content: @Composable () -> Unit) {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val callbacks = object : Application.ActivityLifecycleCallbacks {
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
        app.registerActivityLifecycleCallbacks(callbacks)
        cleanups += { app.unregisterActivityLifecycleCallbacks(callbacks) }
        compose.activityRule.scenario.recreate()
        compose.waitForIdle()
    }

    @Composable
    private fun Shell(chats: ChatSessions, openSession: MutableStateFlow<OpenSession?> = MutableStateFlow(null)) {
        var stack by rememberSaveable(stateSaver = NavStack.Saver) { mutableStateOf(NavStack()) }
        val sidebar = rememberSaveable(saver = SidebarState.Saver) { SidebarState() }
        val navigate = { next: NavStack -> stack = stack.moveTo(next, chats::close, {}) }
        val saved = rememberSaveableStateHolder()
        val turns by chats.turns.collectAsState()
        val started by chats.created.collectAsState()
        val requested by openSession.collectAsState()
        LaunchedEffect(started) {
            started?.let {
                chats.acknowledge(it)
                chats.landNewSession(stack.top == null, (stack.top as? Screen.Session)?.open, OpenSession(it.machineId, it.sessionId, ""), list = {}) { target ->
                    navigate(stack.showSession(target))
                }
            }
        }
        LaunchedEffect(requested) {
            requested?.let { target ->
                openSession.value = null
                navigate(stack.showSession(target))
            }
        }
        FactoryTheme {
            AdaptiveNav(
                stack = stack,
                sidebarState = sidebar,
                onBack = { navigate(stack.pop()) },
                sidebar = { BasicText("Sidebar") },
                home = {
                    saved.SaveableStateProvider("new session") {
                        NewSessionScreen(
                            machines = listOf(harbor),
                            folders = { it.machine.repoDirs },
                            defaults = { defaults },
                            onLoadDefaults = {},
                            turn = turns.onNewSession(),
                            onStart = chats::create,
                            turns = turns,
                            onDiscardTurn = chats::discardTurn,
                            onRecoverUnknown = chats::recoverUnknown,
                        )
                    }
                },
                screen = { screen ->
                    when (screen) {
                        is Screen.Session -> key(screen.open.machineId, screen.open.sessionId) {
                            ChatScreen(chats.open(screen.open.machineId, screen.open.sessionId), null, onBack = { navigate(stack.close(screen)) })
                        }
                        else -> BasicText("Other")
                    }
                },
            )
        }
    }

    @Test
    fun activityNavigationWithRealPreferencesRecoversRefusedRetryAndNeverSendsTwice() = runBlocking {
        val accepted = CopyOnWriteArrayList<Pair<String, String>>()
        val loadHold = CountDownLatch(1)
        val loads = AtomicInteger()
        val firstDaemon = ScriptedDaemon("[]")
        firstDaemon.deferUntil = { method, _ -> loadHold.takeIf { method == "daemon.load_session" && loads.getAndIncrement() == 0 } }
        connections.value = mapOf("box" to daemons.connect(firstDaemon))

        val firstProcess = process()
        var activeChats by mutableStateOf(sessions(firstProcess))
        val openRequest = MutableStateFlow<OpenSession?>(null)
        val content: @Composable () -> Unit = { Shell(activeChats, openRequest) }
        compose.setContent(content)
        compose.waitForIdle()

        compose.onAllNodes(hasSetTextAction())[0].performTextInput(PROMPT)
        compose.onNode(hasContentDescription("Send")).performClick()
        compose.waitForIdle()

        withTimeout(5_000) { while (firstDaemon.calls.none { it.first == "daemon.load_session" }) delay(10) }
        val sessionId = firstDaemon.calls.first { it.first == "daemon.initialize_session" }.second.getValue("sessionId").jsonPrimitive.content
        back()
        recreate(content)
        assertEquals("real SharedPreferences persists the in-flight first turn", 1, FirstTurnStore(appContext).load().size)
        firstProcess.cancel()

        val retryHold = CountDownLatch(1)
        val secondDaemon = ScriptedDaemon("[]")
        secondDaemon.deferUntil = { method, params ->
            if (method == "daemon.add_user_message") {
                accepted += (params["messageId"]?.jsonPrimitive?.content ?: "missing") to params.getValue("text").jsonPrimitive.content
                retryHold
            } else {
                null
            }
        }
        connections.value = mapOf("box" to daemons.connect(secondDaemon))

        val secondProcess = process()
        val secondChats = sessions(secondProcess)
        activeChats = secondChats
        secondChats.turns.await { turns -> turns.singleOrNull()?.phase is FirstTurnPhase.Refused }

        openRequest.value = OpenSession("box", sessionId, "")
        compose.waitUntil(5_000) { runCatching { composer() == PROMPT }.getOrDefault(false) }
        compose.waitUntil(5_000) { secondChats.open("box", sessionId).status.value == ChatStatus.Ready }
        compose.onNode(hasContentDescription("Send")).performClick()
        compose.waitForIdle()
        withTimeout(5_000) { while (secondDaemon.calls.none { it.first == "daemon.add_user_message" }) delay(10) }
        secondProcess.cancel()

        val transcript = accepted.joinToString(",", "[", "]") { (id, text) ->
            """{"id":"$id","role":"user","content":[{"type":"text","text":"$text"}]}"""
        }
        val thirdDaemon = ScriptedDaemon(transcript)
        connections.value = mapOf("box" to daemons.connect(thirdDaemon))
        val thirdChats = sessions()
        val cleared = withTimeoutOrNull(2_000) { thirdChats.turns.first { it.isEmpty() } }
        assertEquals("after accepted retry and process death, real preferences must reconcile and clear", emptyList<FirstTurn>(), cleared)
        assertEquals(emptyList<FirstTurn>(), FirstTurnStore(appContext).load())
        assertEquals(0, thirdDaemon.calls.count { it.first == "daemon.add_user_message" })
    }

    @Test
    fun recreatingActivityWithRefusedPromptInComposerShowsItExactlyOnce() = runBlocking {
        val daemon = ScriptedDaemon("[]")
        connections.value = mapOf("box" to daemons.connect(daemon))
        FirstTurnStore(appContext).save(listOf(FirstTurn("a1", PROMPT, "box", "/home/dev/app", phase = FirstTurnPhase.Refused("s1", "busy"))))

        val chats = sessions()
        val openRequest = MutableStateFlow<OpenSession?>(OpenSession("box", "s1", ""))
        val content: @Composable () -> Unit = { Shell(chats, openRequest) }
        compose.setContent(content)
        compose.waitUntil(5_000) { runCatching { composer() == PROMPT }.getOrDefault(false) }

        recreate(content)
        compose.waitForIdle()

        assertEquals("recreating Activity with refused prompt in composer must keep it once, not duplicate it", PROMPT, composer())
        assertEquals("prompt must appear once on screen after Activity recreation", 1, compose.onAllNodesWithText(PROMPT).fetchSemanticsNodes().size)
    }

    private companion object {
        const val PROMPT = "Ship the Activity navigation check"
    }
}
