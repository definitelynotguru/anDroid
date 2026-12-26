package dev.parthd.android.chat

import android.content.ClipboardManager
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.LocalSaveableStateRegistry
import androidx.compose.runtime.saveable.SaveableStateRegistry
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.Key
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.withKeyDown
import androidx.compose.ui.test.pressKey
import androidx.test.core.app.ApplicationProvider
import dev.parthd.android.auth.AuthState
import dev.parthd.android.auth.Credential
import dev.parthd.android.auth.accountId
import dev.parthd.android.machines.ConnectionMode
import dev.parthd.android.machines.Kind
import dev.parthd.android.machines.Machine
import dev.parthd.android.machines.MachineStatus
import dev.parthd.android.machines.MachineUi
import dev.parthd.android.MachineId
import dev.parthd.android.SessionKey
import dev.parthd.android.ui.theme.FactoryTheme
import dev.parthd.protocol.CallTimeoutException
import dev.parthd.protocol.ConnectionLostException
import dev.parthd.protocol.ConnectionState
import dev.parthd.protocol.ReadyStretch
import dev.parthd.protocol.DaemonMethods
import dev.parthd.protocol.ModelInfo
import dev.parthd.protocol.NoParams
import dev.parthd.protocol.NotConnectedException
import dev.parthd.protocol.NonBlankString
import dev.parthd.protocol.SessionSettings
import java.net.SocketException
import java.util.Base64
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import ru.noties.jlatexmath.JLatexMathAndroid
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.AbstractLongTimeSource
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.DurationUnit

/** A new session's first message, from Send until the daemon has it, across Back, refusals, failed starts, sign-out, and the process dying. */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w411dp-h891dp")
class FirstTurnTest {
    @get:Rule val compose = createComposeRule()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val broker = ApprovalsBroker()
    private val daemons = DaemonHarness(broker)
    private val connections = MutableStateFlow<Map<MachineId, ReadyStretch>>(emptyMap())
    private val box = MachineUi(Machine(MachineId("box"), "Box", Kind.BYOM, "", "", listOf("/repo"), null, ConnectionMode.RELAY), MachineStatus.Online)
    private val defaults = SessionDefaults(
        SessionSettings("m1", "high", interactionMode = MODE_NORMAL, autonomyLevel = "low"),
        listOf(ModelInfo("m1", NonBlankString("Model One"), supportedReasoningEfforts = listOf("low", "high"))),
    )

    @After
    fun tearDown() {
        scope.cancel()
        daemons.close()
    }

    /** One app process: its scope ends when the process dies. */
    private fun process() = CoroutineScope(SupervisorJob(scope.coroutineContext.job) + Dispatchers.Default)

    private val stored = FirstTurnStorage.Memory()

    private fun sessions(
        process: CoroutineScope = scope,
        wait: Duration = ChatSessions.FIRST_TURN_WAIT,
        reconcileRetry: Duration = ChatSessions.RECONCILE_RETRY,
    ) = ChatSessions(process, connections, syntheticCredentials, broker, firstTurns = stored, firstTurnWait = wait, reconcileRetry = reconcileRetry)

    private fun turn(attempt: String, phase: FirstTurnPhase, machineId: String = "box", cwd: String = "/repo") =
        FirstTurn(attempt, PROMPT, machineId, cwd, phase = phase)

    private fun ScriptedDaemon.count(method: String) = calls.count { it.first == method }

    private fun ScriptedDaemon.loadsOf(sessionId: String) =
        calls.count { (method, params) -> method == "daemon.load_session" && params["sessionId"]?.jsonPrimitive?.content == sessionId }

    private suspend fun ScriptedDaemon.awaitCalls(method: String, count: Int) = withTimeout(5_000) {
        while (count(method) < count) delay(10)
    }

    private suspend fun ReadyStretch.drainReplies() {
        call(DaemonMethods.GetDefaultSettings, NoParams)
    }

    private fun composer() = compose.onAllNodes(hasSetTextAction())[0].fetchSemanticsNode().config[SemanticsProperties.EditableText].text

    private suspend fun ChatController.takeNextRestored(timeoutMs: Long = 5_000): RestoredDraft? =
        withTimeoutOrNull(timeoutMs) {
            restoredDrafts.first { it.isNotEmpty() }
            takeRestoredDraft()
        }

    private fun assertComposer(expected: String, message: String) {
        runCatching { compose.waitUntil(5_000) { composer() == expected } }
        assertEquals(message, expected, composer())
    }

    private fun send(message: String) {
        compose.onAllNodes(hasSetTextAction())[0].performTextInput(message)
        compose.onNode(hasContentDescription("Send")).performClick()
        compose.waitForIdle()
    }

    private fun showChat(sessions: ChatSessions, sessionId: String) {
        // The library's init provider does not run under Robolectric.
        JLatexMathAndroid.init(ApplicationProvider.getApplicationContext())
        compose.setContent { FactoryTheme { ChatScreen(sessions.open("box", sessionId), null, onBack = {}) } }
    }

    @Test
    fun aFirstMessageTheProcessDiedBeforeSendingComesBackInItsSessionsComposerAndIsNotSentAgain() = runBlocking {
        val daemon = ScriptedDaemon("[]")
        val loads = AtomicInteger()
        daemon.deferUntil = { method, _ -> CountDownLatch(1).takeIf { method == "daemon.load_session" && loads.getAndIncrement() == 0 } }
        connections.value = mapOf(MachineId("box") to daemons.connect(daemon))
        val dying = process()
        val first = sessions(dying)
        first.create("box", "/a", firstMessage = PROMPT)
        val created = checkNotNull(first.created.await { it != null })
        daemon.awaitCalls("daemon.load_session", 1)
        dying.cancel()

        val next = sessions()
        showChat(next, created.sessionId)
        assertComposer(PROMPT, "the next launch gives the message back in its session")
        assertEquals("nothing is sent again by itself", 0, daemon.count("daemon.add_user_message"))
    }

    @Test
    fun aFirstMessageDeliveredAfterTheLastSnapshotDoesNotComeBackWhenTheProcessDies() = runBlocking {
        val answer = CountDownLatch(1)
        val daemon = ScriptedDaemon("[]")
        daemon.deferUntil = { method, _ -> answer.takeIf { method == "daemon.initialize_session" } }
        connections.value = mapOf(MachineId("box") to daemons.connect(daemon))
        val firstProcess = process()
        val first = sessions(firstProcess)
        var sessions by mutableStateOf(first)
        var shown by mutableStateOf(true)
        var snapshot: Map<String, List<Any?>>? = null
        var registry: SaveableStateRegistry? = null
        compose.setContent {
            if (shown) {
                val restored = remember { SaveableStateRegistry(snapshot) { true } }.also { registry = it }
                CompositionLocalProvider(LocalSaveableStateRegistry provides restored) {
                    val turns by sessions.turns.collectAsState()
                    FactoryTheme {
                        NewSessionScreen(
                            machines = listOf(box),
                            folders = { it.machine.repoDirs },
                            defaults = { defaults },
                            onLoadDefaults = {},
                            turn = turns.onNewSession(),
                            onStart = { m, cwd, s, msg, r -> sessions.create(m.value, cwd, s, msg, r) },
                        )
                    }
                }
            }
        }
        send(PROMPT)
        // The Activity's snapshot as the app goes to the background, where the screens stop.
        snapshot = checkNotNull(registry).performSave()
        shown = false
        compose.waitForIdle()
        answer.countDown()
        first.turns.await { it.isEmpty() }
        assertEquals(emptyList<FirstTurn>(), stored.load())
        firstProcess.cancel()

        sessions = sessions(process())
        shown = true
        compose.waitForIdle()
        assertEquals("a message the daemon took does not come back", "", composer())
        assertEquals(1, daemon.count("daemon.add_user_message"))
    }

    @Test
    fun aRetryThatFailsTheSameWayBeforeAFrameStillGivesTheMessageBack() {
        var state by mutableStateOf<FirstTurn?>(null)
        compose.setContent {
            FactoryTheme {
                NewSessionScreen(listOf(box), { it.machine.repoDirs }, { defaults }, {}, state, { _, _, _, _, _ -> true })
            }
        }
        send(PROMPT)
        state = turn("a1", FirstTurnPhase.Creating("s1"))
        compose.waitForIdle()
        state = turn("a1", FirstTurnPhase.Failed(NOT_CONNECTED))
        compose.waitForIdle()
        assertEquals(PROMPT, composer())

        compose.onNode(hasContentDescription("Send")).performClick()
        compose.runOnUiThread {
            state = turn("a2", FirstTurnPhase.Creating("s2"))
            state = turn("a2", FirstTurnPhase.Failed(NOT_CONNECTED))
        }
        compose.waitForIdle()
        assertEquals("the second failure gives the message back too", PROMPT, composer())
    }

    @Test
    fun aFirstMessageRefusedAfterBackWhileTheScreenWasStillUpWaitsInTheComposerWhenTheSessionOpensAgain() = runBlocking {
        val load = CountDownLatch(1)
        val daemon = ScriptedDaemon("[]", failing = setOf("daemon.add_user_message"))
        daemon.deferUntil = { method, _ -> load.takeIf { method == "daemon.load_session" } }
        connections.value = mapOf(MachineId("box") to daemons.connect(daemon))
        val sessions = sessions()
        sessions.create("box", "/a", firstMessage = PROMPT)
        val created = checkNotNull(sessions.created.await { it != null })
        var visit by mutableStateOf(0)
        var open by mutableStateOf(true)
        JLatexMathAndroid.init(ApplicationProvider.getApplicationContext())
        compose.setContent {
            FactoryTheme {
                if (open) key(visit) { ChatScreen(sessions.open("box", created.sessionId), null, onBack = {}) }
            }
        }
        compose.waitForIdle()

        // Back moves the stack, which closes the chat, a frame before its screen leaves.
        sessions.close("box", created.sessionId)
        load.countDown()
        daemon.awaitCalls("daemon.add_user_message", 1)
        delay(300)
        compose.waitForIdle()
        open = false
        compose.waitForIdle()

        visit++
        open = true
        assertComposer(PROMPT, "the reopened session holds the refused message")
    }

    @Test
    fun aFirstMessageWhoseSessionNeverLoadsComesBackToItsComposerUnsent() = runBlocking {
        val daemon = ScriptedDaemon("[]")
        daemon.deferUntil = { method, _ -> CountDownLatch(1).takeIf { method == "daemon.load_session" } }
        connections.value = mapOf(MachineId("box") to daemons.connect(daemon))
        val sessions = sessions(wait = 1.seconds)
        sessions.create("box", "/a", firstMessage = PROMPT)
        val created = checkNotNull(sessions.created.await { it != null })

        showChat(sessions, created.sessionId)
        assertComposer(PROMPT, "the wait for the session ends and the message waits in its composer")
        assertEquals(0, daemon.count("daemon.add_user_message"))
    }

    @Test
    fun aDeliveredFirstMessageClosesTheChatNoScreenOpened() = runBlocking {
        val daemon = ScriptedDaemon("[]")
        connections.value = mapOf(MachineId("box") to daemons.connect(daemon))
        val sessions = sessions()
        sessions.create("box", "/a", firstMessage = PROMPT)
        val created = checkNotNull(sessions.created.await { it != null })
        daemon.awaitCalls("daemon.add_user_message", 1)
        delay(300)

        sessions.open("box", created.sessionId)
        withTimeoutOrNull(2_000) { while (daemon.loadsOf(created.sessionId) < 2) delay(10) }
        assertEquals("a chat opened after delivery loads the session itself", 2, daemon.loadsOf(created.sessionId))
    }

    @Test
    fun aStartThatAnswersWhileSignOutClosesTheChatsLeavesNoChatOpen() = runBlocking {
        val answer = CountDownLatch(1)
        val daemon = ScriptedDaemon("[]")
        daemon.deferUntil = { method, _ -> answer.takeIf { method == "daemon.initialize_session" } }
        connections.value = mapOf(MachineId("box") to daemons.connect(daemon))
        val sessions = sessions()
        // A chat whose second attachment pick waits behind the first, so sign-out runs its release as it closes that chat.
        val other = sessions.open("box", "other")
        val reading = CountDownLatch(1)
        val unblock = CountDownLatch(1)
        other.attachLater {
            reading.countDown()
            unblock.await(10, TimeUnit.SECONDS)
            emptyList()
        }
        reading.await(5, TimeUnit.SECONDS)
        other.attachLater({ emptyList() }) {
            answer.countDown()
            Thread.sleep(500)
        }

        sessions.create("box", "/a", firstMessage = PROMPT)
        daemon.awaitCalls("daemon.initialize_session", 1)
        sessions.close(purge = true)
        delay(1_500)
        unblock.countDown()
        val started = daemon.calls.first { it.first == "daemon.initialize_session" }.second.getValue("sessionId").jsonPrimitive.content
        assertEquals("no chat loads the session after sign-out", 0, daemon.loadsOf(started))
    }

    @Test
    fun aMessageThatCameBackGoesNowhereButTheMachineItWasWrittenFor() {
        val harbor = MachineUi(Machine(MachineId("home"), "Harbor", Kind.BYOM, "", "", listOf("/home/dev"), null, ConnectionMode.RELAY), MachineStatus.Online)
        val lantern = MachineUi(Machine(MachineId("dc"), "Lantern", Kind.MANAGED, "", "", listOf("/home/builder"), null, ConnectionMode.RELAY), MachineStatus.Online)
        var online by mutableStateOf(listOf(harbor, lantern))
        var state by mutableStateOf<FirstTurn?>(null)
        val starts = mutableListOf<Pair<String, String>>()
        compose.setContent {
            FactoryTheme {
                NewSessionScreen(online, { it.machine.repoDirs }, { defaults }, {}, state, { machineId, cwd, _, _, _ ->
                    starts += machineId.value to cwd
                    true
                })
            }
        }
        compose.onNodeWithTag(NEW_SESSION_MACHINE_TAG).performClick()
        compose.onNodeWithText("Lantern").performClick()
        compose.waitForIdle()
        compose.onAllNodesWithText("builder").onLast().performClick()
        compose.waitForIdle()
        send(PROMPT)
        state = turn("a1", FirstTurnPhase.Creating("s1"), "dc", "/home/builder")
        online = listOf(harbor)
        compose.waitForIdle()
        state = turn("a1", FirstTurnPhase.Failed(NOT_CONNECTED), "dc", "/home/builder")
        compose.waitForIdle()
        assertEquals(PROMPT, composer())

        compose.onNode(hasContentDescription("Send")).performClick()
        compose.waitForIdle()
        assertEquals("the message goes nowhere but the machine it was written for", listOf("dc" to "/home/builder"), starts)
        compose.onNodeWithText("Computer offline").assertExists()

        online = listOf(harbor, lantern)
        compose.waitForIdle()
        compose.onNodeWithText("Lantern").assertExists()
        compose.onNodeWithText("builder").assertExists()
        compose.onNode(hasContentDescription("Send")).performClick()
        compose.waitForIdle()
        assertEquals("once its machine is back it goes there, in its folder", listOf("dc" to "/home/builder", "dc" to "/home/builder"), starts)
    }

    @Test
    fun aFirstMessageTheDaemonTookBeforeTheProcessDiedIsNotOfferedAgain() = runBlocking {
        val daemon = ScriptedDaemon("""[{"id":"a1","role":"user","content":[{"type":"text","text":"${PROMPT}"}]}]""")
        connections.value = mapOf(MachineId("box") to daemons.connect(daemon))
        stored.save(listOf(turn("a1", FirstTurnPhase.Delivering("s1"))))

        val next = sessions()
        assertEquals(emptyList<FirstTurn>(), next.turns.await { it.isEmpty() })
        assertEquals(emptyList<FirstTurn>(), stored.load())
        assertEquals("nothing is sent again by itself", 0, daemon.count("daemon.add_user_message"))
    }

    @Test
    fun aStartTheProcessDiedDuringWhoseSessionWasNeverMadeComesBackToNewSession() = runBlocking {
        val daemon = ScriptedDaemon("[]", errors = mapOf("daemon.load_session" to """{"code":-32004,"message":"Session not found"}"""))
        connections.value = mapOf(MachineId("box") to daemons.connect(daemon))
        stored.save(listOf(turn("a1", FirstTurnPhase.Creating("s1"))))

        val next = sessions()
        next.turns.await { turns -> turns.singleOrNull()?.phase is FirstTurnPhase.Failed }
        compose.setContent {
            val turns by next.turns.collectAsState()
            FactoryTheme { NewSessionScreen(listOf(box), { it.machine.repoDirs }, { defaults }, {}, turns.onNewSession(), { _, _, _, _, _ -> true }) }
        }
        assertComposer(PROMPT, "New session gives the message back")
        compose.onNodeWithText("Could not start the session. ${ChatSessions.NOT_STARTED}").assertExists()
        assertEquals(0, daemon.count("daemon.add_user_message"))
    }

    @Test
    fun signingOutForgetsTheFirstMessagesItKept() = runBlocking {
        val daemon = ScriptedDaemon("[]", failing = setOf("daemon.add_user_message"))
        connections.value = mapOf(MachineId("box") to daemons.connect(daemon))
        val sessions = sessions()
        sessions.create("box", "/a", firstMessage = PROMPT)
        sessions.turns.await { turns -> turns.singleOrNull()?.phase is FirstTurnPhase.Refused }

        sessions.close(purge = true)
        assertEquals(emptyList<FirstTurn>(), sessions.turns.value)
        assertEquals(emptyList<FirstTurn>(), stored.load())
    }

    @Test
    fun aNewSendDoesNotDeleteUnseenFailedStarts() = runBlocking {
        val daemon = ScriptedDaemon("[]", failing = setOf("daemon.initialize_session"))
        connections.value = mapOf(MachineId("box") to daemons.connect(daemon))
        val sessions = sessions()

        sessions.create("box", "/a", firstMessage = "First unseen prompt")
        sessions.turns.await { turns -> turns.any { it.text == "First unseen prompt" && it.phase is FirstTurnPhase.Failed } }

        daemon.failing = emptySet()
        sessions.create("box", "/b", firstMessage = "Second prompt")
        daemon.awaitCalls("daemon.add_user_message", 1)
        sessions.turns.await { turns -> turns.none { it.text == "Second prompt" } }

        assertEquals(
            "an unseen failed start must stay until shown and retried or discarded",
            listOf("First unseen prompt"),
            sessions.turns.value.filter { it.phase is FirstTurnPhase.Failed }.map { it.text },
        )
    }

    @Test
    fun aRetriedRecoveredPromptWhoseReplyIsLostBeforeKillIsNotOfferedAgain() = runBlocking {
        val accepted = CopyOnWriteArrayList<Pair<String, String>>()
        val holdReply = CountDownLatch(1)
        val daemon = ScriptedDaemon("[]")
        daemon.deferUntil = { method, params ->
            if (method == "daemon.add_user_message") {
                val id = params["messageId"]?.jsonPrimitive?.content ?: "generated"
                val text = params.getValue("text").jsonPrimitive.content
                accepted += id to text
                holdReply
            } else {
                null
            }
        }
        connections.value = mapOf(MachineId("box") to daemons.connect(daemon))
        stored.save(listOf(turn("a1", FirstTurnPhase.Refused("s1", "busy"))))

        val dying = process()
        val first = sessions(dying)
        showChat(first, "s1")
        assertComposer(PROMPT, "the refused first message seeds the composer")
        compose.waitUntil(5_000) { first.open("box", "s1").status.value == ChatStatus.Ready }
        compose.onNode(hasContentDescription("Send")).performClick()
        compose.waitForIdle()
        daemon.awaitCalls("daemon.add_user_message", 1)
        dying.cancel()

        val transcript = accepted.joinToString(",", "[", "]") { (id, text) ->
            """{"id":"$id","role":"user","content":[{"type":"text","text":"$text"}]}"""
        }
        val afterKillDaemon = ScriptedDaemon(transcript)
        connections.value = mapOf(MachineId("box") to daemons.connect(afterKillDaemon))

        val next = sessions()
        val remaining = withTimeoutOrNull(2_000) { next.turns.first { it.isEmpty() } }
        assertEquals("reconcile must recognize the accepted retry and clear the record", emptyList<FirstTurn>(), remaining)
        assertEquals("nothing is sent again by itself", 0, afterKillDaemon.count("daemon.add_user_message"))
    }

    @Test
    fun anUnrelatedSendInTheSameSessionDoesNotEraseAnUnseenRefusal() = runBlocking {
        val daemon = ScriptedDaemon("[]")
        connections.value = mapOf(MachineId("box") to daemons.connect(daemon))
        stored.save(listOf(turn("a1", FirstTurnPhase.Refused("s1", "busy"))))

        val sessions = sessions()
        val chat = sessions.open("box", "s1")
        chat.status.await { it == ChatStatus.Ready }
        assertTrue(chat.send("Unrelated message"))
        daemon.awaitCalls("daemon.add_user_message", 1)
        delay(200)

        assertEquals(
            "an unrelated send must not clear an unseen refusal in the same session",
            listOf("a1"),
            sessions.turns.value.map { it.attempt },
        )
    }

    @Test
    fun aFailedDiskCommitOnSendKeepsTheDraftAndStartsNoRpc() = runBlocking {
        val daemon = ScriptedDaemon("[]")
        connections.value = mapOf(MachineId("box") to daemons.connect(daemon))
        val failingStore = FirstTurnStore(commitControlledContext(AtomicBoolean(false)))
        val sessions = ChatSessions(scope, connections, syntheticCredentials, broker, firstTurns = failingStore)

        compose.setContent {
            val turns by sessions.turns.collectAsState()
            FactoryTheme {
                NewSessionScreen(
                    machines = listOf(box),
                    folders = { it.machine.repoDirs },
                    defaults = { defaults },
                    onLoadDefaults = {},
                    turn = turns.onNewSession(),
                    onStart = { m, cwd, s, msg, r -> sessions.create(m.value, cwd, s, msg, r) },
                )
            }
        }
        send(PROMPT)
        delay(200)
        assertEquals("a failed disk commit must keep the draft in the composer", PROMPT, composer())
        assertEquals("a failed disk commit must not start initialize_session", 0, daemon.count("daemon.initialize_session"))
    }

    @Test
    fun aFailedDiskCommitOnSignOutStillClosesInMemorySessionAndDropsTurns() = runBlocking {
        val allowCommit = AtomicBoolean(true)
        val prefsContext = dev.parthd.android.RealisticPrefsContext(ApplicationProvider.getApplicationContext(), allowCommit)
        val store = FirstTurnStore(prefsContext)
        store.save(listOf(turn("a1", FirstTurnPhase.Refused("s1", "busy"))))
        val sessions = ChatSessions(scope, connections, syntheticCredentials, broker, firstTurns = store)

        allowCommit.set(false)
        sessions.close(purge = true)

        assertEquals(
            "sign-out always closes the in-memory session even when disk purge fails",
            emptyList<FirstTurn>(),
            sessions.turns.value,
        )
        assertEquals(
            "disk still holds the unpurged turn until next open's prepare() purges it",
            1,
            FirstTurnStore(prefsContext.restart(AtomicBoolean(true))).load().size,
        )
    }

    @Test
    fun aStoredFirstTurnWithAnEmptyMachineIdIsSkippedOnLoad() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val valid = turn("a-valid", FirstTurnPhase.Refused("s1", "busy"), machineId = "box")
        val invalid = turn("a-empty", FirstTurnPhase.Refused("s2", "busy"), machineId = "")
        context.getSharedPreferences(FirstTurnStore.PREFS_NAME, android.content.Context.MODE_PRIVATE).edit()
            .clear()
            .putString(FirstTurnStore.TURNS, FirstTurnStore.json.encodeToString(FirstTurnStore.serializer, listOf(invalid, valid)))
            .commit()

        assertEquals(listOf(valid), FirstTurnStore(context).load())
    }

    @Test
    fun olderHistoryWithoutOurMessageIdDoesNotDeleteAnUnsentFirstTurn() = runBlocking {
        val daemon = ScriptedDaemon(
            transcript = """[{"id":"other-2","role":"user","content":[{"type":"text","text":"Desktop turn"}]}]""",
            loadExtra = ""","hasOlderMessages":true""",
            answers = mapOf(
                "daemon.get_session_messages" to """{"messages":[{"id":"other-1","role":"user","content":[{"type":"text","text":"Older desktop turn"}]}],"hasMore":false}""",
            ),
        )
        connections.value = mapOf(MachineId("box") to daemons.connect(daemon))
        stored.save(listOf(turn("a1", FirstTurnPhase.Delivering("s1"))))

        val next = sessions()
        val settled = withTimeoutOrNull(2_000) { next.turns.first { turns -> turns.singleOrNull()?.phase is FirstTurnPhase.Refused } }
        assertEquals("older history without our messageId must recover as Refused", listOf("a1"), settled?.map { it.attempt })
        assertTrue("reconcile must page older history before deciding", daemon.count("daemon.get_session_messages") >= 1)
    }

    @Test
    fun aFirstMessageWaitingInQueuedMessagesCountsAsDelivered() = runBlocking {
        val daemon = ScriptedDaemon(
            transcript = "[]",
            loadExtra = ""","queuedMessages":[{"id":"a1","text":"$PROMPT"}]""",
        )
        connections.value = mapOf(MachineId("box") to daemons.connect(daemon))
        stored.save(listOf(turn("a1", FirstTurnPhase.Delivering("s1"))))

        val next = sessions()
        val cleared = withTimeoutOrNull(2_000) { next.turns.first { it.isEmpty() } }
        assertEquals("a message in queuedMessages must count as delivered", emptyList<FirstTurn>(), cleared)
    }

    @Test
    fun aFirstMessageFoundOnAnOlderHistoryPageCountsAsDelivered() = runBlocking {
        val daemon = ScriptedDaemon(
            transcript = """[{"id":"other-2","role":"user","content":[{"type":"text","text":"Later turn"}]}]""",
            loadExtra = ""","hasOlderMessages":true""",
            answers = mapOf(
                "daemon.get_session_messages" to """{"messages":[{"id":"a1","role":"user","content":[{"type":"text","text":"$PROMPT"}]}],"hasMore":false}""",
            ),
        )
        connections.value = mapOf(MachineId("box") to daemons.connect(daemon))
        stored.save(listOf(turn("a1", FirstTurnPhase.Delivering("s1"))))

        val next = sessions()
        assertEquals(emptyList<FirstTurn>(), next.turns.await { it.isEmpty() })
        assertEquals("reconcile must inspect older pages rather than trusting hasOlderMessages", 1, daemon.count("daemon.get_session_messages"))
    }

    @Test
    fun uncheckableOlderHistoryBecomesAVisibleDraftInsteadOfBeingDeleted() = runBlocking {
        val daemon = ScriptedDaemon(
            transcript = """[{"id":"other-2","role":"user","content":[{"type":"text","text":"Later turn"}]}]""",
            loadExtra = ""","hasOlderMessages":true""",
            errors = mapOf("daemon.get_session_messages" to """{"code":-32601,"message":"Method not found"}"""),
        )
        connections.value = mapOf(MachineId("box") to daemons.connect(daemon))
        stored.save(listOf(turn("a1", FirstTurnPhase.Delivering("s1"))))

        val next = sessions()
        val settled = withTimeoutOrNull(2_000) { next.turns.first { turns -> turns.singleOrNull()?.phase is FirstTurnPhase.Refused } }
        assertEquals("uncheckable older history must leave a visible draft", listOf("a1"), settled?.map { it.attempt })
        assertEquals("nothing is sent again by itself", 0, daemon.count("daemon.add_user_message"))
    }

    @Test
    fun transientLookupErrorsKeepUnknownAndRetryUntilConfirmed() = runBlocking {
        val attempts = AtomicInteger()
        val daemon = ScriptedDaemon("""[{"id":"a1","role":"user","content":[{"type":"text","text":"$PROMPT"}]}]""")
        daemon.errors = mapOf("daemon.load_session" to """{"code":-32603,"message":"Internal error"}""")
        daemon.beforeAnswer = { method ->
            if (method == "daemon.load_session") {
                when (attempts.incrementAndGet()) {
                    1 -> daemon.errors = mapOf("daemon.load_session" to """{"code":-32603,"message":"Internal error"}""")
                    2 -> daemon.errors = mapOf("daemon.load_session" to """{"code":-32001,"message":"Auth error"}""")
                    else -> daemon.errors = emptyMap()
                }
            }
        }
        connections.value = mapOf(MachineId("box") to daemons.connect(daemon))
        stored.save(listOf(turn("a1", FirstTurnPhase.Creating("s1"))))

        val next = sessions(reconcileRetry = 100.milliseconds)
        daemon.awaitCalls("daemon.load_session", 1)
        assertTrue(
            "a transient -32603 error must keep the turn Unknown instead of marking it Failed",
            next.turns.value.singleOrNull()?.phase is FirstTurnPhase.Unknown,
        )
        assertEquals(
            "after transient -32603 and -32001 errors clear, reconcile retries and confirms delivery",
            emptyList<FirstTurn>(),
            withTimeoutOrNull(3_000) { next.turns.first { it.isEmpty() } },
        )
        assertTrue("reconcile retried across both transient errors", attempts.get() >= 3)
    }

    @Test
    fun undecodableInitializeSessionAnswerKeepsTurnUnknownAndReconcilesAskedSession(): Unit = runBlocking {
        val holdLoad = CountDownLatch(1)
        val daemon = ScriptedDaemon("[]", answers = mapOf("daemon.initialize_session" to "{}"))
        daemon.deferUntil = { method, _ -> holdLoad.takeIf { method == "daemon.load_session" } }
        connections.value = mapOf(MachineId("box") to daemons.connect(daemon))

        val live = sessions(reconcileRetry = 100.milliseconds)
        live.create("box", "/repo", firstMessage = PROMPT)
        val asked = withTimeout(5_000) {
            while (daemon.count("daemon.initialize_session") < 1) delay(10)
            daemon.calls.first { it.first == "daemon.initialize_session" }.second.getValue("sessionId").jsonPrimitive.content
        }
        val unknown = withTimeout(5_000) {
            live.turns.first { it.singleOrNull()?.phase is FirstTurnPhase.Unknown }.single().phase as FirstTurnPhase.Unknown
        }
        assertEquals(FirstTurnPhase.Unknown(asked, created = false, resume = true), unknown)

        holdLoad.countDown()
        val opened = checkNotNull(live.created.await { it != null })
        assertEquals(asked, opened.sessionId)
        assertEquals(1, daemon.count("daemon.initialize_session"))
    }

    @Test
    fun anUnknownFirstTurnIsVisibleOnNewSessionWhileOffline(): Unit = runBlocking {
        stored.save(listOf(turn("a1", FirstTurnPhase.Delivering("s1"))))
        val next = sessions()

        compose.setContent {
            val turns by next.turns.collectAsState()
            FactoryTheme {
                NewSessionScreen(listOf(box), { it.machine.repoDirs }, { defaults }, {}, turns.onNewSession(), { _, _, _, _, _ -> true })
            }
        }
        compose.waitForIdle()
        compose.onNodeWithText(PROMPT, substring = true).assertIsDisplayed()
    }

    @Test
    fun aDeletedCreatedSessionReturnsItsFirstMessageToNewSession() = runBlocking {
        val daemon = ScriptedDaemon("[]", errors = mapOf("daemon.load_session" to """{"code":-32004,"message":"Session not found"}"""))
        connections.value = mapOf(MachineId("box") to daemons.connect(daemon))
        stored.save(listOf(turn("a1", FirstTurnPhase.Delivering("s1"))))

        val next = sessions()
        val failed = withTimeoutOrNull(2_000) { next.turns.first { turns -> turns.singleOrNull()?.phase is FirstTurnPhase.Failed } }
        assertEquals("a missing created session must return the prompt to New session as Failed", listOf("a1"), failed?.map { it.attempt })
    }

    @Test
    fun credentialExpiryAndSameUserReSignInKeepsFirstTurns() = runBlocking {
        val alpha = checkNotNull(Credential.ApiKey("key-alpha").accountId())
        val daemon = ScriptedDaemon("[]", failing = setOf("daemon.add_user_message"))
        connections.value = mapOf(MachineId("box") to daemons.connect(daemon))
        val first = ChatSessions(scope, connections, syntheticCredentials, broker, firstTurns = stored, accountId = alpha)

        first.create("box", "/a", firstMessage = PROMPT)
        first.turns.await { turns -> turns.singleOrNull()?.phase is FirstTurnPhase.Refused }

        first.close(purge = false)
        val again = ChatSessions(scope, connections, syntheticCredentials, broker, firstTurns = stored, accountId = alpha)

        assertEquals("credential expiry and same-user re-sign-in must keep first turns", listOf(PROMPT), stored.load().map { it.text })
        assertEquals(listOf(PROMPT), again.turns.value.map { it.text })
    }

    @Test
    fun signingInAsADifferentAccountDropsThePreviousAccountsFirstTurns() = runBlocking {
        val alpha = checkNotNull(Credential.ApiKey("key-alpha").accountId())
        val beta = checkNotNull(Credential.ApiKey("key-beta").accountId())
        stored.save(listOf(turn("a1", FirstTurnPhase.Refused("s1", "busy")).copy(accountId = alpha)))
        val first = ChatSessions(scope, connections, syntheticCredentials, broker, firstTurns = stored, accountId = alpha)
        assertEquals(1, first.turns.value.size)

        first.close(purge = false)
        val second = ChatSessions(scope, connections, syntheticCredentials, broker, firstTurns = stored, accountId = beta)

        assertEquals("switching accounts must drop the previous account's first turns", emptyList<FirstTurn>(), second.turns.value)
        assertEquals(emptyList<FirstTurn>(), stored.load())
    }

    @Test
    fun aFailedStartOnOneMachineKeepsAnotherMachinesSavedFolder() {
        val harbor = MachineUi(Machine(MachineId("home"), "Harbor", Kind.BYOM, "", "", listOf("/home/dev", "/home/dev/custom"), null, ConnectionMode.RELAY), MachineStatus.Online)
        val lantern = MachineUi(Machine(MachineId("dc"), "Lantern", Kind.MANAGED, "", "", listOf("/home/builder/app"), null, ConnectionMode.RELAY), MachineStatus.Online)
        var state by mutableStateOf<FirstTurn?>(null)
        compose.setContent {
            FactoryTheme {
                NewSessionScreen(listOf(harbor, lantern), { it.machine.repoDirs }, { defaults }, {}, state, { _, _, _, _, _ -> true })
            }
        }
        compose.onNodeWithTag(NEW_SESSION_FOLDER_TAG).performClick()
        compose.onAllNodesWithText("custom").onLast().performClick()
        compose.waitForIdle()
        compose.onNodeWithText("custom").assertIsDisplayed()

        compose.onNodeWithTag(NEW_SESSION_MACHINE_TAG).performClick()
        compose.onNodeWithText("Lantern").performClick()
        compose.waitForIdle()
        compose.onAllNodesWithText("app").onLast().performClick()
        compose.waitForIdle()
        send(PROMPT)
        state = turn("a1", FirstTurnPhase.Creating("s1"), "dc", "/home/builder/app")
        compose.waitForIdle()
        state = turn("a1", FirstTurnPhase.Failed(NOT_CONNECTED), "dc", "/home/builder/app")
        compose.waitForIdle()

        compose.onNodeWithTag(NEW_SESSION_MACHINE_TAG).performClick()
        compose.onNodeWithText("Harbor").performClick()
        compose.waitForIdle()
        compose.onAllNodesWithText("custom").onLast().performClick()
        compose.waitForIdle()
        compose.onNodeWithText("custom").assertIsDisplayed()
    }

    @Test
    fun multipleUnseenFailuresSurfaceOldestFirstWithRemainingCountAndPerAttemptRetire(): Unit = runBlocking {
        val daemon = ScriptedDaemon("[]")
        connections.value = mapOf(MachineId("box") to daemons.connect(daemon))
        stored.save(
            listOf(
                FirstTurn("a1", "First failed prompt", "box", "/repo", phase = FirstTurnPhase.Failed(NOT_CONNECTED)),
                FirstTurn("a2", "Second failed prompt", "box", "/repo", phase = FirstTurnPhase.Failed(NOT_CONNECTED)),
            ),
        )
        val sessions = sessions()
        compose.setContent {
            val turns by sessions.turns.collectAsState()
            FactoryTheme {
                NewSessionScreen(
                    machines = listOf(box),
                    folders = { it.machine.repoDirs },
                    defaults = { defaults },
                    onLoadDefaults = {},
                    turn = turns.onNewSession(),
                    onStart = { m, cwd, s, msg, r -> sessions.create(m.value, cwd, s, msg, r) },
                    turns = turns,
                    onDiscardTurn = sessions::discardTurn,
                )
            }
        }
        compose.waitForIdle()
        assertEquals("First failed prompt", composer())
        compose.onNodeWithText("1 more unsent message waiting.").assertIsDisplayed()

        compose.onNode(hasContentDescription("Send")).performClick()
        compose.waitForIdle()
        daemon.awaitCalls("daemon.add_user_message", 1)
        sessions.turns.await { turns -> turns.map { it.attempt } == listOf("a2") }
        compose.waitUntil(5_000) { composer() == "Second failed prompt" }

        compose.onNodeWithText("Discard").performClick()
        compose.waitForIdle()
        assertEquals(emptyList<FirstTurn>(), sessions.turns.value)
        assertEquals("", composer())
    }

    @Test
    fun anUnknownTurnOffersOnlyDiscardAndNeverUseDraft(): Unit = runBlocking {
        stored.save(listOf(turn("a1", FirstTurnPhase.Delivering("s1"))))
        val next = sessions()

        compose.setContent {
            val turns by next.turns.collectAsState()
            FactoryTheme {
                NewSessionScreen(
                    machines = listOf(box),
                    folders = { it.machine.repoDirs },
                    defaults = { defaults },
                    onLoadDefaults = {},
                    turn = turns.onNewSession(),
                    onStart = { m, cwd, s, msg, r -> next.create(m.value, cwd, s, msg, r) },
                    turns = turns,
                    onDiscardTurn = next::discardTurn,
                )
            }
        }
        compose.waitForIdle()
        compose.onNodeWithText(PROMPT, substring = true).assertIsDisplayed()
        compose.onNodeWithText("Discard").assertIsDisplayed()
        compose.onAllNodesWithText("Use draft").assertCountEquals(0)
    }

    @Test
    fun failedSignOutCommitRollsForwardAndSealsOldSessionCredentials() = runBlocking {
        val server = mockwebserver3.MockWebServer()
        server.start()
        try {
            val baseUrl = server.url("/").toString().removeSuffix("/")
            val now = 1_790_000_000_000L
            val allowCommit = AtomicBoolean(true)
            val prefsContext = dev.parthd.android.RealisticPrefsContext(ApplicationProvider.getApplicationContext(), allowCommit)
            val store = FirstTurnStore(prefsContext)
            val token1 = Credential.WorkOs(fakeJwt("user-harbor", "jti-1"), "refresh-1", now + 30_000)
            store.save(listOf(turn("a1", FirstTurnPhase.Refused("s1", "busy"))))
            val storage = dev.parthd.android.AccountStorage(firstTurns = store, unread = dev.parthd.android.sessions.UnreadStorage.Memory())
            val vault = object : dev.parthd.android.auth.CredentialVault {
                var saved: Credential? = token1
                override fun save(credential: Credential) { saved = credential }
                override fun load(): Credential? = saved
                override fun clear() { saved = null }
            }
            val client = okhttp3.OkHttpClient()
            val tracker = dev.parthd.android.notify.Notifier.ServiceTracker(
                object : dev.parthd.android.notify.Notifier.ServiceControl {
                    override fun start() = Unit
                    override fun stop(): Boolean = false
                },
            )
            val accountSessions = dev.parthd.android.AccountSessions(
                storage = storage,
                factory = { accountId, credentials ->
                    dev.parthd.android.AccountSession(
                        accountId = accountId,
                        context = ApplicationProvider.getApplicationContext(),
                        upstreamCredentials = credentials,
                        client = client,
                        storage = storage,
                        prefsStorage = object : dev.parthd.android.machines.MachinePrefsStorage {
                            override fun load(): Map<MachineId, dev.parthd.android.machines.MachinePrefs> = emptyMap()
                            override fun save(machineId: MachineId, prefs: dev.parthd.android.machines.MachinePrefs) = Unit
                        },
                        foreground = MutableStateFlow(false),
                        serviceHeld = MutableStateFlow(false),
                        serviceTracker = tracker,
                        baseUrl = baseUrl,
                    )
                },
            )
            val auth = dev.parthd.android.auth.AuthController(
                vault = vault,
                workOs = dev.parthd.android.auth.WorkOsAuth(
                    client,
                    workOsBaseUrl = "$baseUrl/user_management",
                    factoryBaseUrl = baseUrl,
                    clock = { now },
                    sleep = {},
                ),
                validate = {},
                scope = scope,
                clock = { now },
                lifecycle = accountSessions,
            )
            val session = checkNotNull(accountSessions.current.value)
            session.chats.turns.await { it.size == 1 }

            allowCommit.set(false)
            dev.parthd.android.NavRouter(onLogOut = { auth.signOut() }).requestLogOut(dev.parthd.android.SidebarState())
            assertEquals(AuthState.SignedOut, auth.state.value)
            assertEquals(null, accountSessions.current.value)
            assertEquals(null, vault.load())
            assertTrue(session.isClosed)
            assertEquals(null, session.credentials.freshCredential(forceRefresh = true))
            assertEquals(emptyList<FirstTurn>(), session.chats.turns.value)
        } finally {
            server.close()
        }
    }

    @Test
    fun failedCommitAfterInitialSendStillSurfacesSettledFailureAndRetriesDiskCommit() = runBlocking {
        val allowCommit = AtomicBoolean(true)
        val store = FirstTurnStore(commitControlledContext(allowCommit))
        val daemon = ScriptedDaemon("[]", failing = setOf("daemon.initialize_session"))
        daemon.beforeAnswer = { method ->
            if (method == "daemon.initialize_session") allowCommit.set(false)
        }
        connections.value = mapOf(MachineId("box") to daemons.connect(daemon))
        val sessions = ChatSessions(scope, connections, syntheticCredentials, broker, firstTurns = store)

        assertTrue(sessions.create("box", "/a", firstMessage = PROMPT))
        val settled = withTimeoutOrNull(2_000) {
            sessions.turns.first { turns -> turns.singleOrNull()?.phase is FirstTurnPhase.Failed }
        }
        assertEquals("settled failure must surface in memory immediately even when disk commit fails", listOf("box"), settled?.map { it.machineId })

        allowCommit.set(true)
        withTimeout(5_000) {
            while (store.load().singleOrNull()?.phase !is FirstTurnPhase.Failed) delay(25)
        }
        assertEquals("disk commit retry must never repeat initialize_session", 1, daemon.count("daemon.initialize_session"))
    }

    @Test
    fun durableRetryDoesNotTreatOptimisticBubbleAsDelivery() = runBlocking {
        val holdFirst = CountDownLatch(1)
        val calls = AtomicInteger()
        val daemon = ScriptedDaemon("[]")
        daemon.deferUntil = { method, _ ->
            if (method == "daemon.add_user_message" && calls.incrementAndGet() == 1) holdFirst else null
        }
        connections.value = mapOf(MachineId("box") to daemons.connect(daemon))
        stored.save(listOf(turn("a1", FirstTurnPhase.Refused("s1", "busy"))))

        val sessions = sessions()
        val chat = sessions.open("box", "s1")
        chat.status.await { it == ChatStatus.Ready }

        // Put a pending optimistic bubble for attempt a1 into session state by cancelling an in-flight post.
        val pending = chat.postDurable(PROMPT, emptyList(), messageId = "a1", beforeSend = { true })
        assertTrue(pending != null)
        daemon.awaitCalls("daemon.add_user_message", 1)
        pending!!.cancel()
        assertTrue(
            "precondition: cancelled post leaves optimistic pending bubble for a1",
            chat.state.value.items.any { it is TranscriptItem.UserMessage && it.key == "a1" && it.pending },
        )

        val submitted = chat.submit(PROMPT, firstTurnAttempt = "a1")
        assertEquals(Submitted.Sent, submitted)
        val calledDaemon = withTimeoutOrNull(2_000) {
            while (daemon.count("daemon.add_user_message") < 2) delay(10)
            true
        }
        holdFirst.countDown()
        assertEquals("durable retry must call daemon.add_user_message instead of trusting optimistic bubble", true, calledDaemon)
    }

    @Test
    fun logOutClosesSendGateAtomicallyAndStopsInFlightSender() = runBlocking {
        val loadHold = CountDownLatch(1)
        val daemon = ScriptedDaemon("[]")
        daemon.deferUntil = { method, _ -> loadHold.takeIf { method == "daemon.load_session" } }
        connections.value = mapOf(MachineId("box") to daemons.connect(daemon))

        val sessions = sessions()
        assertTrue(sessions.create("box", "/a", firstMessage = PROMPT))
        daemon.awaitCalls("daemon.load_session", 1)

        sessions.close(purge = true)
        loadHold.countDown()
        delay(300)

        assertEquals("close(purge = true) must close the send gate before signOut completes", 0, daemon.count("daemon.add_user_message"))
    }

    @Test
    fun recoveredPromptOverNonEmptyNewSessionComposerShowsSeparateRowAndDiscardLeavesTypedDraft(): Unit = runBlocking {
        stored.save(listOf(FirstTurn("a1", "Earlier failed prompt", "box", "/repo", phase = FirstTurnPhase.Failed(NOT_CONNECTED))))
        var turnsFlow = MutableStateFlow<List<FirstTurn>>(emptyList())
        val sessions = sessions()
        compose.setContent {
            val turns by turnsFlow.collectAsState()
            FactoryTheme {
                NewSessionScreen(
                    machines = listOf(box),
                    folders = { it.machine.repoDirs },
                    defaults = { defaults },
                    onLoadDefaults = {},
                    turn = turns.onNewSession(),
                    onStart = { m, cwd, s, msg, r -> sessions.create(m.value, cwd, s, msg, r) },
                    turns = turns,
                    onDiscardTurn = { attempt ->
                        val ok = sessions.discardTurn(attempt)
                        if (ok) turnsFlow.value = sessions.turns.value
                        ok
                    },
                )
            }
        }
        compose.waitForIdle()
        compose.onAllNodes(hasSetTextAction())[0].performTextInput("Still typing this")
        compose.waitForIdle()

        turnsFlow.value = sessions.turns.value
        compose.waitForIdle()

        assertEquals("composer must not merge recovered text into non-empty draft", "Still typing this", composer())
        compose.onNodeWithText("Earlier failed prompt").assertIsDisplayed()
        compose.onNodeWithText("Retry").assertIsDisplayed()
        compose.onNodeWithText("Discard").performClick()
        compose.waitForIdle()

        assertEquals("Discard must leave the user's typed draft untouched", "Still typing this", composer())
        assertEquals(emptyList<FirstTurn>(), sessions.turns.value)
    }

    @Test
    fun recoveredPromptOverNonEmptyChatComposerShowsSeparateRowAndDiscardLeavesTypedDraft(): Unit = runBlocking {
        val lateDaemon = ScriptedDaemon("[]")
        val holdAdd = CountDownLatch(1)
        lateDaemon.beforeAnswer = { method ->
            if (method == "daemon.add_user_message") holdAdd.await(5, TimeUnit.SECONDS)
        }
        lateDaemon.failing = setOf("daemon.add_user_message")
        connections.value = mapOf(MachineId("box") to daemons.connect(lateDaemon))
        val live = sessions()
        live.create("box", "/repo", firstMessage = "Earlier refused prompt")
        val created = live.created.await { it != null }!!
        val screenChat = live.open(created.machineId.value, created.sessionId)
        compose.setContent { FactoryTheme { ChatScreen(screenChat, "Session", onBack = {}) } }
        screenChat.status.await { it == ChatStatus.Ready }
        compose.onAllNodes(hasSetTextAction())[0].performTextInput("Still typing in chat")
        compose.waitForIdle()

        holdAdd.countDown()
        live.turns.await { turns -> turns.singleOrNull()?.phase is FirstTurnPhase.Refused }
        // The chat hears of the refusal on its own scope after ChatSessions does, so idle alone can come first.
        compose.waitUntil(5_000) { compose.onAllNodesWithText("Retry").fetchSemanticsNodes().isNotEmpty() }

        assertEquals("chat composer must not merge refused text into non-empty draft", "Still typing in chat", composer())
        compose.onNodeWithText("Earlier refused prompt").assertIsDisplayed()
        compose.onNodeWithText("Retry").assertIsDisplayed()
        compose.onNodeWithText("Discard").performClick()
        compose.waitForIdle()

        assertEquals("Discard must leave chat draft untouched", "Still typing in chat", composer())
        assertEquals(emptyList<FirstTurn>(), live.turns.value)
    }

    @Test
    fun unansweredRetryWithAttachmentRestoresAttachmentWhenReconcileFindsNotFound() = runBlocking {
        val dropOnAdd = ScriptedDaemon("[]")
        val holdAdd = CountDownLatch(1)
        dropOnAdd.deferUntil = { method, _ -> holdAdd.takeIf { method == "daemon.add_user_message" } }
        val firstConn = daemons.connect(dropOnAdd)
        connections.value = mapOf(MachineId("box") to firstConn)
        stored.save(listOf(turn("a1", FirstTurnPhase.Refused("s1", "busy"))))

        val sessions = sessions(reconcileRetry = 100.milliseconds)
        val chat = sessions.open("box", "s1")
        chat.status.await { it == ChatStatus.Ready }
        chat.attachLater({ listOf(PickedFile("notes.txt", "text/plain", 5L) { "hello".toByteArray() }) })
        chat.draft.await { it.pending == 0 && it.items.size == 1 }

        assertEquals(Submitted.Sent, chat.submit(PROMPT, firstTurnAttempt = "a1"))
        dropOnAdd.awaitCalls("daemon.add_user_message", 1)

        // Drop the socket so add_user_message returns Unanswered, then reconnect to a daemon that lacks a1.
        firstConn.connection.close()
        holdAdd.countDown()
        val afterDrop = ScriptedDaemon("[]")
        connections.value = mapOf(MachineId("box") to daemons.connect(afterDrop))

        sessions.turns.await { turns -> turns.singleOrNull()?.phase is FirstTurnPhase.Refused }
        val restored = withTimeoutOrNull(2_000) { chat.draft.first { it.items.size == 1 } }
        assertEquals("attachment must return to composer when unanswered retry reconciles as NotFound", listOf("notes.txt"), restored?.items?.map { it.name })
    }

    @Test
    fun logOutStillSignsOutWhenFirstTurnCleanupCommitFails() {
        val allowCommit = AtomicBoolean(true)
        val prefsContext = dev.parthd.android.RealisticPrefsContext(ApplicationProvider.getApplicationContext(), allowCommit)
        val store = FirstTurnStore(prefsContext)
        store.save(listOf(turn("a1", FirstTurnPhase.Refused("s1", "busy"))))
        val sessions = ChatSessions(scope, connections, syntheticCredentials, broker, firstTurns = store)

        allowCommit.set(false)
        var signedOut = false
        dev.parthd.android.NavRouter(
            onLogOut = {
                sessions.close(purge = true)
                signedOut = true
            },
        ).requestLogOut(dev.parthd.android.SidebarState())
        assertTrue("signOut must still run when disk cleanup fails", signedOut)
        assertEquals("in-memory session turns are cleared on sign-out", emptyList<FirstTurn>(), sessions.turns.value)
        assertEquals("disk still holds the uncleaned turn until next open's prepare()", 1, FirstTurnStore(prefsContext.restart(AtomicBoolean(true))).load().size)
    }

    @Test
    fun aFailedPromptInTheComposerIsNeverAlsoARetryRowAfterAnOlderRecoveryIsDiscarded(): Unit = runBlocking {
        val boxDaemon = ScriptedDaemon("[]", failing = setOf("daemon.initialize_session"))
        connections.value = mapOf(MachineId("box") to daemons.connect(boxDaemon))
        stored.save(listOf(FirstTurn("a-old", OLDER, "far", "/far", phase = FirstTurnPhase.Delivering("s-old"))))
        val sessions = sessions()
        showNewSession(sessions)
        compose.onNodeWithText(OLDER).assertIsDisplayed()

        send(NEWER)
        assertComposer(NEWER, "a failed start fills the empty composer")
        val farDaemon = ScriptedDaemon("[]", errors = mapOf("daemon.load_session" to """{"code":-32004,"message":"Session not found"}"""))
        connections.value = connections.value + (MachineId("far") to daemons.connect(farDaemon))
        sessions.turns.await { turns -> turns.count { it.phase is FirstTurnPhase.Failed } == 2 }
        compose.waitForIdle()

        compose.onAllNodesWithText("Discard")[0].performClick()
        compose.waitForIdle()
        assertEquals(listOf(NEWER), sessions.turns.value.map { it.text })
        assertEquals("the newer prompt stays in the composer", NEWER, composer())

        boxDaemon.failing = emptySet()
        compose.onNode(hasContentDescription("Send")).performClick()
        compose.waitForIdle()
        val retries = compose.onAllNodesWithText("Retry").fetchSemanticsNodes().size
        if (retries > 0) compose.onAllNodesWithText("Retry")[0].performClick()
        boxDaemon.awaitCalls("daemon.add_user_message", 1)
        delay(500)
        assertEquals("the newer prompt goes out once", 1, boxDaemon.sentTexts().count { it == NEWER })
        assertEquals("no Retry row repeats the prompt the composer held", 0, retries)
        assertEquals(emptyList<FirstTurn>(), sessions.turns.value)
    }

    @Test
    fun aRetryActivatedTwiceBeforeTheScreenRedrawsStartsTheSavedPromptOnce(): Unit = runBlocking {
        val daemon = ScriptedDaemon("[]")
        connections.value = mapOf(MachineId("box") to daemons.connect(daemon))
        stored.save(listOf(FirstTurn("a1", "Earlier failed prompt", "box", "/repo", phase = FirstTurnPhase.Failed(NOT_CONNECTED))))
        val sessions = sessions()
        val turnsFlow = MutableStateFlow<List<FirstTurn>>(emptyList())
        showNewSession(sessions, turnsFlow)
        compose.onAllNodes(hasSetTextAction())[0].performTextInput("Still typing this")
        compose.waitForIdle()
        turnsFlow.value = sessions.turns.value
        compose.waitForIdle()

        val retry = checkNotNull(compose.onNodeWithText("Retry").fetchSemanticsNode().config[SemanticsActions.OnClick].action)
        compose.runOnUiThread {
            retry()
            retry()
        }
        daemon.awaitCalls("daemon.add_user_message", 1)
        delay(500)
        assertEquals("one Retry tap pair starts one session", 1, daemon.count("daemon.initialize_session"))
        assertEquals(1, daemon.sentTexts().count { it == "Earlier failed prompt" })
    }

    @Test
    fun aFileOnlyRetryLeftBeforeTheReplyKeepsItsFileWhenTheDaemonRefuses() = runBlocking {
        val holdAdd = CountDownLatch(1)
        val daemon = ScriptedDaemon("[]", failing = setOf("daemon.add_user_message"))
        daemon.deferUntil = { method, _ -> holdAdd.takeIf { method == "daemon.add_user_message" } }
        connections.value = mapOf(MachineId("box") to daemons.connect(daemon))
        stored.save(listOf(turn("a1", FirstTurnPhase.Refused("s1", "busy"))))

        val sessions = sessions()
        val chat = sessions.open("box", "s1")
        chat.status.await { it == ChatStatus.Ready }
        chat.attachLater({ listOf(PickedFile("notes.txt", "text/plain", 5L) { "hello".toByteArray() }) })
        chat.draft.await { it.pending == 0 && it.items.size == 1 }
        assertEquals(Submitted.Sent, chat.submit("", firstTurnAttempt = "a1"))
        daemon.awaitCalls("daemon.add_user_message", 1)

        sessions.close("box", "s1")
        holdAdd.countDown()
        sessions.turns.await { turns -> turns.singleOrNull()?.phase is FirstTurnPhase.Refused }
        delay(300)

        val reopened = sessions.open("box", "s1")
        val restored = withTimeoutOrNull(2_000) { reopened.draft.first { it.items.isNotEmpty() } }
        assertEquals("the refused retry's file waits for its chat", listOf("notes.txt"), restored?.items?.map { it.name })
    }

    @Test
    fun durableRetryDoesNotTreatALocalQueueEntryAsDelivery() = runBlocking {
        val holdFirst = CountDownLatch(1)
        val calls = AtomicInteger()
        val daemon = ScriptedDaemon("[]", loadExtra = ""","isAgentLoopInProgress":true""")
        daemon.deferUntil = { method, _ ->
            if (method == "daemon.add_user_message" && calls.incrementAndGet() == 1) holdFirst else null
        }
        connections.value = mapOf(MachineId("box") to daemons.connect(daemon))
        stored.save(listOf(turn("a1", FirstTurnPhase.Refused("s1", "busy"))))

        val sessions = sessions()
        val chat = sessions.open("box", "s1")
        chat.status.await { it == ChatStatus.Ready }
        chat.state.await { it.working }

        val pending = checkNotNull(chat.postDurable(PROMPT, emptyList(), messageId = "a1", beforeSend = { true }))
        daemon.awaitCalls("daemon.add_user_message", 1)
        pending.cancel()
        assertTrue("precondition: the cancelled post leaves a local queue entry for a1", chat.state.value.queued.any { it.id == "a1" })

        assertEquals(Submitted.Sent, chat.submit(PROMPT, firstTurnAttempt = "a1"))
        val calledDaemon = withTimeoutOrNull(2_000) {
            while (daemon.count("daemon.add_user_message") < 2) delay(10)
            true
        }
        holdFirst.countDown()
        assertEquals("a durable retry calls the daemon instead of trusting a local queue entry", true, calledDaemon)
    }

    @Test
    fun credentialExpiryHidesFirstTurnsUntilTheSameUserSignsInAgain() = runBlocking {
        val alpha = checkNotNull(Credential.ApiKey("key-alpha").accountId())
        stored.save(listOf(turn("a1", FirstTurnPhase.Refused("s1", "busy")).copy(accountId = alpha)))
        val first = ChatSessions(scope, connections, syntheticCredentials, broker, firstTurns = stored, accountId = alpha)
        first.turns.await { it.size == 1 }

        first.close(purge = false)
        assertEquals("an expired credential publishes no first turns", emptyList<FirstTurn>(), first.turns.value)
        assertEquals("the drafts stay on disk", listOf(PROMPT), stored.load().map { it.text })

        val again = ChatSessions(scope, connections, syntheticCredentials, broker, firstTurns = stored, accountId = alpha)
        assertEquals(listOf(PROMPT), again.turns.await { it.size == 1 }.map { it.text })
    }

    @Test
    fun anUnverifiedAndAFailedPromptCanBeCopiedInFull(): Unit = runBlocking {
        stored.save(
            listOf(
                FirstTurn("a1", LONG_UNKNOWN, "far", "/far", phase = FirstTurnPhase.Delivering("s1")),
                FirstTurn("a2", LONG_FAILED, "box", "/repo", phase = FirstTurnPhase.Failed(NOT_CONNECTED)),
            ),
        )
        val sessions = sessions()
        val turnsFlow = MutableStateFlow<List<FirstTurn>>(emptyList())
        showNewSession(sessions, turnsFlow)
        compose.onAllNodes(hasSetTextAction())[0].performTextInput("Still typing this")
        compose.waitForIdle()
        turnsFlow.value = sessions.turns.value
        compose.waitForIdle()

        assertEquals(LONG_UNKNOWN, copyAll(LONG_UNKNOWN))
        assertEquals(LONG_FAILED, copyAll(LONG_FAILED))
    }

    @Test
    fun aRetryRowStartsItsPromptWithItsOwnSettingsAndNotThePickedMachines() {
        val harbor = MachineUi(Machine(MachineId("home"), "Harbor", Kind.BYOM, "", "", listOf("/home/dev"), null, ConnectionMode.RELAY), MachineStatus.Online)
        var turns by mutableStateOf(emptyList<FirstTurn>())
        val started = mutableListOf<SessionSettings?>()
        compose.setContent {
            FactoryTheme {
                NewSessionScreen(
                    machines = listOf(harbor, box),
                    folders = { it.machine.repoDirs },
                    defaults = { defaults },
                    onLoadDefaults = {},
                    turn = turns.onNewSession(),
                    onStart = { _, _, settings, _, _ ->
                        started += settings
                        true
                    },
                    turns = turns,
                )
            }
        }
        compose.onAllNodes(hasSetTextAction())[0].performTextInput("Still typing this")
        compose.waitForIdle()
        turns = listOf(FirstTurn("a1", "Earlier failed prompt", "box", "/repo", settings = null, phase = FirstTurnPhase.Failed(NOT_CONNECTED)))
        compose.waitForIdle()

        compose.onNodeWithText("Retry").performClick()
        compose.waitForIdle()
        assertEquals("a retry keeps the failed start's own settings", listOf<SessionSettings?>(null), started)
    }

    @Test
    fun signOutErasesADeliveredFirstTurnWhoseRemovalHasNotReachedDiskYet() = runBlocking {
        val allowCommit = AtomicBoolean(true)
        val prefsContext = dev.parthd.android.RealisticPrefsContext(ApplicationProvider.getApplicationContext(), allowCommit)
        val store = FirstTurnStore(prefsContext)
        val daemon = ScriptedDaemon("[]")
        daemon.beforeAnswer = { method -> if (method == "daemon.add_user_message") allowCommit.set(false) }
        connections.value = mapOf(MachineId("box") to daemons.connect(daemon))
        val sessions = ChatSessions(scope, connections, syntheticCredentials, broker, firstTurns = store)

        assertTrue(sessions.create("box", "/a", firstMessage = PROMPT))
        daemon.awaitCalls("daemon.add_user_message", 1)
        sessions.turns.await { it.isEmpty() }
        assertEquals(
            "precondition: the delivered turn is still on disk",
            1,
            FirstTurnStore(prefsContext.restart(AtomicBoolean(true))).load().size,
        )

        allowCommit.set(true)
        sessions.close(purge = true)
        assertEquals(
            "sign-out leaves no first turn on disk",
            emptyList<FirstTurn>(),
            FirstTurnStore(prefsContext.restart(AtomicBoolean(true))).load(),
        )
    }

    @Test
    fun aRecoveredPromptClearedFromTheComposerIsNotRetiredByTheNextSend() = aRecoveredPromptOverwrittenInTheComposerIsNotRetiredByTheNextSend(::clearAndType)

    @Test
    fun aRecoveredPromptReplacedInOneEditIsNotRetiredByTheNextSend() = aRecoveredPromptOverwrittenInTheComposerIsNotRetiredByTheNextSend(::replaceInOneEdit)

    private fun aRecoveredPromptOverwrittenInTheComposerIsNotRetiredByTheNextSend(overwrite: (String) -> Unit): Unit = runBlocking {
        val boxDaemon = ScriptedDaemon("[]", failing = setOf("daemon.initialize_session"))
        connections.value = mapOf(MachineId("box") to daemons.connect(boxDaemon))
        stored.save(listOf(FirstTurn("a-old", OLDER, "far", "/far", phase = FirstTurnPhase.Delivering("s-old"))))
        val sessions = sessions()
        showNewSession(sessions)

        send(NEWER)
        assertComposer(NEWER, "a failed start fills the empty composer")
        overwrite(FRESH)
        compose.waitForIdle()
        val farDaemon = ScriptedDaemon("[]", errors = mapOf("daemon.load_session" to """{"code":-32004,"message":"Session not found"}"""))
        connections.value = connections.value + (MachineId("far") to daemons.connect(farDaemon))
        sessions.turns.await { turns -> turns.count { it.phase is FirstTurnPhase.Failed } == 2 }
        compose.waitForIdle()

        boxDaemon.failing = emptySet()
        compose.onNode(hasContentDescription("Send")).performClick()
        compose.waitForIdle()
        boxDaemon.awaitCalls("daemon.add_user_message", 1)
        sessions.turns.await { turns -> turns.none { it.text == FRESH } }
        assertEquals(listOf(FRESH), boxDaemon.sentTexts())
        assertEquals("both failed prompts wait for their own Retry or Discard", setOf(OLDER, NEWER), sessions.turns.value.map { it.text }.toSet())
    }

    @Test
    fun aRefusedPromptClearedFromTheChatComposerIsNotRetiredByTheNextSend() = aRefusedPromptOverwrittenInTheChatComposerIsNotRetiredByTheNextSend(::clearAndType)

    @Test
    fun aRefusedPromptReplacedInOneEditInTheChatComposerIsNotRetiredByTheNextSend() = aRefusedPromptOverwrittenInTheChatComposerIsNotRetiredByTheNextSend(::replaceInOneEdit)

    private fun aRefusedPromptOverwrittenInTheChatComposerIsNotRetiredByTheNextSend(overwrite: (String) -> Unit): Unit = runBlocking {
        val daemon = ScriptedDaemon("[]", failing = setOf("daemon.add_user_message"))
        connections.value = mapOf(MachineId("box") to daemons.connect(daemon))
        val live = sessions()
        live.create("box", "/repo", firstMessage = REFUSED)
        val created = checkNotNull(live.created.await { it != null })
        live.turns.await { turns -> turns.singleOrNull()?.phase is FirstTurnPhase.Refused }
        val screenChat = live.open(created.machineId.value, created.sessionId)
        compose.setContent { FactoryTheme { ChatScreen(screenChat, "Session", onBack = {}) } }
        screenChat.status.await { it == ChatStatus.Ready }
        assertComposer(REFUSED, "a refusal fills the empty chat composer")

        overwrite(FRESH)
        compose.waitForIdle()
        daemon.failing = emptySet()
        compose.onNode(hasContentDescription("Send")).performClick()
        compose.waitForIdle()
        daemon.awaitCalls("daemon.add_user_message", 2)
        delay(300)
        compose.waitForIdle()

        assertEquals(listOf(FRESH), daemon.sentTexts().drop(1))
        assertEquals("the refused prompt waits for its own Retry or Discard", listOf(REFUSED), live.turns.value.map { it.text })
        compose.onNodeWithText(REFUSED).assertIsDisplayed()
    }

    @Test
    fun aRecoveredFirstPromptSentAfterALostOrdinarySendEndsThatSendsRetry(): Unit = runBlocking {
        val dropping = ScriptedDaemon("[]")
        val held = CountDownLatch(1)
        dropping.deferUntil = { method, _ -> held.takeIf { method == "daemon.add_user_message" } }
        val firstConn = daemons.connect(dropping)
        connections.value = mapOf(MachineId("box") to firstConn)
        stored.save(listOf(turn("a1", FirstTurnPhase.Refused("s1", "busy"))))
        val sessions = sessions()
        val chat = sessions.open("box", "s1")
        chat.status.await { it == ChatStatus.Ready }

        assertTrue(chat.send(ORDINARY))
        dropping.awaitCalls("daemon.add_user_message", 1)
        firstConn.connection.close()
        held.countDown()
        assertEquals(ORDINARY, chat.takeNextRestored()?.text)
        val after = ScriptedDaemon("[]")
        connections.value = mapOf(MachineId("box") to daemons.connect(after))
        after.awaitCalls("daemon.load_session", 1)
        chat.status.await { it == ChatStatus.Ready }

        assertEquals(Submitted.Sent, chat.submit(PROMPT, firstTurnAttempt = "a1"))
        sessions.turns.await { it.isEmpty() }
        assertTrue(chat.send(ORDINARY))
        after.awaitCalls("daemon.add_user_message", 2)

        val lost = dropping.messageIds().single()
        val (durable, again) = after.messageIds()
        assertEquals("a1", durable)
        assertTrue("the same text after another send is a new message, not the lost one's retry", again != lost)
    }

    @Test
    fun aRecoveredFirstPromptSentWhileAnOrdinarySendIsInFlightEndsThatSendsRetry(): Unit = runBlocking {
        val dropping = ScriptedDaemon("[]")
        val held = CountDownLatch(1)
        dropping.deferUntil = { method, params ->
            held.takeIf { method == "daemon.add_user_message" && params["messageId"]?.jsonPrimitive?.content != "a1" }
        }
        val firstConn = daemons.connect(dropping)
        connections.value = mapOf(MachineId("box") to firstConn)
        stored.save(listOf(turn("a1", FirstTurnPhase.Refused("s1", "busy"))))
        val sessions = sessions()
        val chat = sessions.open("box", "s1")
        chat.status.await { it == ChatStatus.Ready }

        assertTrue(chat.send(ORDINARY))
        dropping.awaitCalls("daemon.add_user_message", 1)

        assertEquals(Submitted.Sent, chat.submit(PROMPT, firstTurnAttempt = "a1"))
        sessions.turns.await { it.isEmpty() }

        firstConn.connection.close()
        held.countDown()
        assertEquals(ORDINARY, chat.takeNextRestored()?.text)
        val after = ScriptedDaemon("[]")
        connections.value = mapOf(MachineId("box") to daemons.connect(after))
        after.awaitCalls("daemon.load_session", 1)
        chat.status.await { it == ChatStatus.Ready }

        assertTrue(chat.send(ORDINARY))
        after.awaitCalls("daemon.add_user_message", 1)

        val lost = dropping.messageIds().first { it != "a1" }
        val again = after.messageIds().single()
        assertTrue(
            "the same text after an intervening durable send is a new message, not the earlier in-flight send's retry (lost=$lost, again=$again)",
            again != lost,
        )
    }

    @Test
    fun aReplacementSendSupersededInFlightByFirstTurnRetryRestoresItsDraftAndUsesAFreshIdOnResend(): Unit = runBlocking {
        val dropping = ScriptedDaemon("[]")
        val held = CountDownLatch(1)
        dropping.deferUntil = { method, params ->
            held.takeIf { method == "daemon.add_user_message" && params["messageId"]?.jsonPrimitive?.content != "a1" }
        }
        val firstConn = daemons.connect(dropping)
        connections.value = mapOf(MachineId("box") to firstConn)
        stored.save(listOf(turn("a1", FirstTurnPhase.Refused("s1", "busy"))))
        val sessions = sessions(reconcileRetry = 100.milliseconds)
        val chat = sessions.open("box", "s1")
        chat.status.await { it == ChatStatus.Ready }
        chat.attachLater({ listOf(PickedFile("notes.txt", "text/plain", 5L) { "hello".toByteArray() }) })
        chat.draft.await { it.pending == 0 && it.items.size == 1 }

        assertEquals(Submitted.Sent, chat.submit(ORDINARY))
        dropping.awaitCalls("daemon.add_user_message", 1)

        assertEquals(Submitted.Sent, chat.submit(PROMPT, firstTurnAttempt = "a1"))
        sessions.turns.await { it.isEmpty() }

        connections.value = emptyMap()
        firstConn.connection.close()
        held.countDown()
        chat.status.await { it != ChatStatus.Ready }
        val after = ScriptedDaemon("[]")
        connections.value = mapOf(MachineId("box") to daemons.connect(after))
        chat.status.await { it == ChatStatus.Ready }

        assertEquals(ORDINARY, chat.takeNextRestored()?.text)
        val restored = withTimeoutOrNull(5_000) { chat.draft.first { it.items.size == 1 } }
        assertEquals(listOf("notes.txt"), restored?.items?.map { it.name })

        assertEquals(Submitted.Sent, chat.submit(ORDINARY))
        after.awaitCalls("daemon.add_user_message", 1)

        val lost = dropping.messageIds().first { it != "a1" }
        val again = after.messageIds().single()
        assertTrue("resending a superseded replacement must use a fresh messageId (lost=$lost, again=$again)", again != lost)
    }

    @Test
    fun anOverlappingReplacementSendSupersededInFlightRestoresItsDraftAndUsesAFreshIdOnResend(): Unit = runBlocking {
        val dropping = ScriptedDaemon("[]")
        val held = CountDownLatch(1)
        dropping.deferUntil = { method, params ->
            held.takeIf { method == "daemon.add_user_message" && params["text"]?.jsonPrimitive?.content == ORDINARY }
        }
        val firstConn = daemons.connect(dropping)
        connections.value = mapOf(MachineId("box") to firstConn)
        stored.save(listOf(turn("a1", FirstTurnPhase.Refused("s1", "busy"))))
        val sessions = sessions(reconcileRetry = 100.milliseconds)
        val chat = sessions.open("box", "s1")
        chat.status.await { it == ChatStatus.Ready }
        chat.attachLater({ listOf(PickedFile("notes.txt", "text/plain", 5L) { "hello".toByteArray() }) })
        chat.draft.await { it.pending == 0 && it.items.size == 1 }

        assertEquals(Submitted.Sent, chat.submit(ORDINARY))
        dropping.awaitCalls("daemon.add_user_message", 1)

        assertEquals(Submitted.Sent, chat.submit(FRESH))
        dropping.awaitCalls("daemon.add_user_message", 2)
        val freshId = dropping.calls
            .first { it.first == "daemon.add_user_message" && it.second["text"]?.jsonPrimitive?.content == FRESH }
            .second.getValue("messageId").jsonPrimitive.content

        firstConn.drainReplies()
        connections.value = emptyMap()
        firstConn.connection.close()
        held.countDown()
        chat.status.await { it != ChatStatus.Ready }
        val after = ScriptedDaemon("""[{"id":"$freshId","role":"user","content":[{"type":"text","text":"$FRESH"}]}]""")
        connections.value = mapOf(MachineId("box") to daemons.connect(after))
        chat.status.await { it == ChatStatus.Ready }

        assertEquals(ORDINARY, chat.takeNextRestored()?.text)
        val restored = withTimeoutOrNull(5_000) { chat.draft.first { it.items.size == 1 } }
        assertEquals(listOf("notes.txt"), restored?.items?.map { it.name })

        assertEquals(Submitted.Sent, chat.submit(ORDINARY))
        after.awaitCalls("daemon.add_user_message", 1)

        val lost = dropping.calls
            .first { it.first == "daemon.add_user_message" && it.second["text"]?.jsonPrimitive?.content == ORDINARY }
            .second.getValue("messageId").jsonPrimitive.content
        val again = after.messageIds().single()
        assertTrue("resending a superseded replacement must use a fresh messageId (lost=$lost, again=$again)", again != lost)
    }

    @Test
    fun resendingRestoredOrdinaryDraftAfterOverlappingOrdinarySendReusesOriginalId(): Unit = runBlocking {
        val held = CountDownLatch(1)
        val dropping = ScriptedDaemon("[]")
        dropping.deferUntil = { method, params ->
            held.takeIf { method == "daemon.add_user_message" && params["text"]?.jsonPrimitive?.content == ORDINARY }
        }
        val firstConn = daemons.connect(dropping)
        connections.value = mapOf(MachineId("box") to firstConn)
        val live = sessions(reconcileRetry = 100.milliseconds)
        val chat = live.open("box", "s1")
        JLatexMathAndroid.init(ApplicationProvider.getApplicationContext())
        compose.setContent { FactoryTheme { ChatScreen(chat, null, onBack = {}) } }
        chat.status.await { it == ChatStatus.Ready }
        compose.waitForIdle()

        send(ORDINARY)
        dropping.awaitCalls("daemon.add_user_message", 1)
        val lostId = dropping.calls
            .first { it.first == "daemon.add_user_message" && it.second["text"]?.jsonPrimitive?.content == ORDINARY }
            .second.getValue("messageId").jsonPrimitive.content

        send(FRESH)
        dropping.awaitCalls("daemon.add_user_message", 2)

        firstConn.drainReplies()
        connections.value = emptyMap()
        firstConn.connection.close()
        held.countDown()
        assertComposer(ORDINARY, "superseded ordinary send restores its draft to the composer")

        val after = ScriptedDaemon("[]")
        connections.value = mapOf(MachineId("box") to daemons.connect(after))
        chat.status.await { it == ChatStatus.Ready }
        compose.waitForIdle()

        compose.onNode(hasContentDescription("Send")).performClick()
        compose.waitForIdle()
        after.awaitCalls("daemon.add_user_message", 1)
        val retriedId = after.messageIds().single()
        assertEquals(
            "resending a restored draft whose delivery is uncertain must reuse its original messageId so the daemon dedups it",
            lostId,
            retriedId,
        )

        send(ORDINARY)
        after.awaitCalls("daemon.add_user_message", 2)
        val unrelatedId = after.messageIds()[1]
        assertNotEquals("a newly typed message with the same text must use a fresh messageId", lostId, unrelatedId)
    }

    @Test
    fun resendingRestoredOrdinaryDraftAlreadyReloadedAfterOverlappingOrdinarySendSendsNothing(): Unit = runBlocking {
        val held = CountDownLatch(1)
        val dropping = ScriptedDaemon("[]")
        dropping.deferUntil = { method, params ->
            held.takeIf { method == "daemon.add_user_message" && params["text"]?.jsonPrimitive?.content == ORDINARY }
        }
        val firstConn = daemons.connect(dropping)
        connections.value = mapOf(MachineId("box") to firstConn)
        val live = sessions(reconcileRetry = 100.milliseconds)
        val chat = live.open("box", "s1")
        JLatexMathAndroid.init(ApplicationProvider.getApplicationContext())
        compose.setContent { FactoryTheme { ChatScreen(chat, null, onBack = {}) } }
        chat.status.await { it == ChatStatus.Ready }
        compose.waitForIdle()

        send(ORDINARY)
        dropping.awaitCalls("daemon.add_user_message", 1)
        val lostId = dropping.calls
            .first { it.first == "daemon.add_user_message" && it.second["text"]?.jsonPrimitive?.content == ORDINARY }
            .second.getValue("messageId").jsonPrimitive.content

        send(FRESH)
        dropping.awaitCalls("daemon.add_user_message", 2)
        val freshId = dropping.calls
            .first { it.first == "daemon.add_user_message" && it.second["text"]?.jsonPrimitive?.content == FRESH }
            .second.getValue("messageId").jsonPrimitive.content

        firstConn.drainReplies()
        connections.value = emptyMap()
        firstConn.connection.close()
        held.countDown()
        assertComposer(ORDINARY, "superseded ordinary send restores its draft to the composer")

        val after = ScriptedDaemon(
            """[{"id":"$lostId","role":"user","content":[{"type":"text","text":"$ORDINARY"}]},{"id":"$freshId","role":"user","content":[{"type":"text","text":"$FRESH"}]}]""",
        )
        connections.value = mapOf(MachineId("box") to daemons.connect(after))
        chat.status.await { it == ChatStatus.Ready }
        compose.waitForIdle()

        compose.onNode(hasContentDescription("Send")).performClick()
        compose.waitForIdle()
        delay(300)
        assertEquals(
            "resending a restored draft whose original id is already in the loaded transcript must send no second message to the daemon",
            0,
            after.count("daemon.add_user_message"),
        )
    }

    @Test
    fun resendingRestoredOrdinaryDraftAfterOverlappingDurableFirstTurnReusesOriginalId(): Unit = runBlocking {
        val held = CountDownLatch(1)
        val dropping = ScriptedDaemon("[]")
        dropping.deferUntil = { method, params ->
            held.takeIf { method == "daemon.add_user_message" && params["messageId"]?.jsonPrimitive?.content != "a1" }
        }
        val firstConn = daemons.connect(dropping)
        connections.value = mapOf(MachineId("box") to firstConn)
        stored.save(listOf(turn("a1", FirstTurnPhase.Refused("s1", "busy"))))
        val live = sessions(reconcileRetry = 100.milliseconds)
        val chat = live.open("box", "s1")
        JLatexMathAndroid.init(ApplicationProvider.getApplicationContext())
        compose.setContent { FactoryTheme { ChatScreen(chat, null, onBack = {}) } }
        chat.status.await { it == ChatStatus.Ready }
        assertComposer(PROMPT, "refused first prompt starts in composer")
        compose.onAllNodes(hasSetTextAction())[0].performTextClearance()
        compose.waitForIdle()

        assertTrue(chat.send(ORDINARY))
        dropping.awaitCalls("daemon.add_user_message", 1)
        val lostId = dropping.messageIds().single()

        assertEquals(Submitted.Sent, chat.submit(PROMPT, firstTurnAttempt = "a1"))
        live.turns.await { it.isEmpty() }

        connections.value = emptyMap()
        firstConn.connection.close()
        held.countDown()
        assertComposer(ORDINARY, "ordinary send superseded by durable first turn restores its draft to the composer")

        val after = ScriptedDaemon("""[{"id":"a1","role":"user","content":[{"type":"text","text":"$PROMPT"}]}]""")
        connections.value = mapOf(MachineId("box") to daemons.connect(after))
        chat.status.await { it == ChatStatus.Ready }
        compose.waitForIdle()

        compose.onNode(hasContentDescription("Send")).performClick()
        compose.waitForIdle()
        after.awaitCalls("daemon.add_user_message", 1)
        val retriedId = after.messageIds().single()
        assertEquals(
            "resending a restored draft superseded by a durable first turn must reuse its original messageId",
            lostId,
            retriedId,
        )

        send(ORDINARY)
        after.awaitCalls("daemon.add_user_message", 2)
        val unrelatedId = after.messageIds()[1]
        assertNotEquals("a newly typed message with the same text must use a fresh messageId", lostId, unrelatedId)
    }

    @Test
    fun resendingRestoredUnverifiedReplacementDraftAfterOverlappingOrdinarySendReusesOriginalId(): Unit = runBlocking {
        val held = CountDownLatch(1)
        val dropping = ScriptedDaemon("[]")
        dropping.deferUntil = { method, params ->
            held.takeIf { method == "daemon.add_user_message" && params["text"]?.jsonPrimitive?.content == ORDINARY }
        }
        val firstConn = daemons.connect(dropping)
        connections.value = mapOf(MachineId("box") to firstConn)
        stored.save(listOf(turn("a1", FirstTurnPhase.Refused("s1", "busy"))))
        val live = sessions(reconcileRetry = 100.milliseconds)
        val chat = live.open("box", "s1")
        JLatexMathAndroid.init(ApplicationProvider.getApplicationContext())
        compose.setContent { FactoryTheme { ChatScreen(chat, null, onBack = {}) } }
        chat.status.await { it == ChatStatus.Ready }
        assertComposer(PROMPT, "refused first prompt starts in composer")

        chat.attachLater({ listOf(PickedFile("notes.txt", "text/plain", 5L) { "hello".toByteArray() }) })
        chat.draft.await { it.pending == 0 && it.items.size == 1 }
        clearAndType(ORDINARY)
        compose.onNode(hasContentDescription("Send")).performClick()
        compose.waitForIdle()
        dropping.awaitCalls("daemon.add_user_message", 1)
        val lostId = dropping.calls
            .first { it.first == "daemon.add_user_message" && it.second["text"]?.jsonPrimitive?.content == ORDINARY }
            .second.getValue("messageId").jsonPrimitive.content

        send(FRESH)
        dropping.awaitCalls("daemon.add_user_message", 2)
        val freshId = dropping.calls
            .first { it.first == "daemon.add_user_message" && it.second["text"]?.jsonPrimitive?.content == FRESH }
            .second.getValue("messageId").jsonPrimitive.content

        firstConn.drainReplies()
        connections.value = emptyMap()
        firstConn.connection.close()
        held.countDown()
        chat.status.await { it != ChatStatus.Ready }

        val after = ScriptedDaemon(
            """[{"id":"old-1","role":"user","content":[{"type":"text","text":"Earlier"}]},{"id":"$freshId","role":"user","content":[{"type":"text","text":"$FRESH"}]}]""",
            loadExtra = ""","hasOlderMessages":true""",
            errors = mapOf("daemon.get_session_messages" to """{"code":-32601,"message":"Method not found"}"""),
        )
        connections.value = mapOf(MachineId("box") to daemons.connect(after))
        after.awaitCalls("daemon.get_session_messages", 1)
        chat.status.await { it == ChatStatus.Ready }

        assertComposer(ORDINARY, "unverified superseded replacement restores its draft to the composer")
        val restoredFiles = withTimeoutOrNull(5_000) { chat.draft.first { it.items.size == 1 } }
        assertEquals(listOf("notes.txt"), restoredFiles?.items?.map { it.name })
        chat.state.await { state -> state.items.any { it is TranscriptItem.Error && it.message == ChatSessions.NOT_VERIFIED } }

        compose.onNode(hasContentDescription("Send")).performClick()
        compose.waitForIdle()
        after.awaitCalls("daemon.add_user_message", 1)
        val retriedId = after.messageIds().single()
        assertEquals(
            "resending a restored unverified replacement draft must reuse its original messageId so the daemon dedups it",
            lostId,
            retriedId,
        )

        send(ORDINARY)
        after.awaitCalls("daemon.add_user_message", 2)
        val unrelatedId = after.messageIds()[1]
        assertNotEquals("a newly typed message after resending must use a fresh messageId", lostId, unrelatedId)
    }

    @Test
    fun resendingRestoredUnverifiedReplacementDraftAfterOverlappingDurableFirstTurnReusesOriginalId(): Unit = runBlocking {
        val held = CountDownLatch(1)
        val dropping = ScriptedDaemon("[]")
        dropping.deferUntil = { method, params ->
            held.takeIf { method == "daemon.add_user_message" && params["messageId"]?.jsonPrimitive?.content != "a1" }
        }
        val firstConn = daemons.connect(dropping)
        connections.value = mapOf(MachineId("box") to firstConn)
        stored.save(listOf(turn("a1", FirstTurnPhase.Refused("s1", "busy"))))
        val live = sessions(reconcileRetry = 100.milliseconds)
        val chat = live.open("box", "s1")
        JLatexMathAndroid.init(ApplicationProvider.getApplicationContext())
        compose.setContent { FactoryTheme { ChatScreen(chat, null, onBack = {}) } }
        chat.status.await { it == ChatStatus.Ready }
        assertComposer(PROMPT, "refused first prompt starts in composer")

        chat.attachLater({ listOf(PickedFile("notes.txt", "text/plain", 5L) { "hello".toByteArray() }) })
        chat.draft.await { it.pending == 0 && it.items.size == 1 }
        clearAndType(ORDINARY)
        compose.onNode(hasContentDescription("Send")).performClick()
        compose.waitForIdle()
        dropping.awaitCalls("daemon.add_user_message", 1)
        val lostId = dropping.messageIds().single()

        assertEquals(Submitted.Sent, chat.submit(PROMPT, firstTurnAttempt = "a1"))
        live.turns.await { it.isEmpty() }

        connections.value = emptyMap()
        firstConn.connection.close()
        held.countDown()
        chat.status.await { it != ChatStatus.Ready }

        val after = ScriptedDaemon(
            """[{"id":"a1","role":"user","content":[{"type":"text","text":"$PROMPT"}]}]""",
            loadExtra = ""","hasOlderMessages":true""",
            errors = mapOf("daemon.get_session_messages" to """{"code":-32601,"message":"Method not found"}"""),
        )
        connections.value = mapOf(MachineId("box") to daemons.connect(after))
        after.awaitCalls("daemon.get_session_messages", 1)
        chat.status.await { it == ChatStatus.Ready }

        assertComposer(ORDINARY, "unverified replacement superseded by durable first turn restores its draft to the composer")
        val restoredFiles = withTimeoutOrNull(5_000) { chat.draft.first { it.items.size == 1 } }
        assertEquals(listOf("notes.txt"), restoredFiles?.items?.map { it.name })

        compose.onNode(hasContentDescription("Send")).performClick()
        compose.waitForIdle()
        after.awaitCalls("daemon.add_user_message", 1)
        val retriedId = after.messageIds().single()
        assertEquals(
            "resending a restored unverified replacement draft superseded by durable first turn must reuse its original messageId",
            lostId,
            retriedId,
        )

        send(ORDINARY)
        after.awaitCalls("daemon.add_user_message", 2)
        val unrelatedId = after.messageIds()[1]
        assertNotEquals("a newly typed message after resending must use a fresh messageId", lostId, unrelatedId)
    }

    @Test
    fun clearingARestoredDraftAndTypingTheSameTextGetsAFreshId(): Unit = runBlocking {
        val held = CountDownLatch(1)
        val dropping = ScriptedDaemon("[]")
        dropping.deferUntil = { method, _ -> held.takeIf { method == "daemon.add_user_message" } }
        val firstConn = daemons.connect(dropping)
        connections.value = mapOf(MachineId("box") to firstConn)
        val live = sessions(reconcileRetry = 100.milliseconds)
        val chat = live.open("box", "s1")
        JLatexMathAndroid.init(ApplicationProvider.getApplicationContext())
        compose.setContent { FactoryTheme { ChatScreen(chat, null, onBack = {}) } }
        chat.status.await { it == ChatStatus.Ready }
        compose.waitForIdle()

        send(ORDINARY)
        dropping.awaitCalls("daemon.add_user_message", 1)
        val lostId = dropping.messageIds().single()

        connections.value = emptyMap()
        firstConn.connection.close()
        held.countDown()
        assertComposer(ORDINARY, "lost ordinary send restores its draft to the composer")

        val after = ScriptedDaemon("[]")
        connections.value = mapOf(MachineId("box") to daemons.connect(after))
        chat.status.await { it == ChatStatus.Ready }
        compose.waitForIdle()

        clearAndType(ORDINARY)
        compose.onNode(hasContentDescription("Send")).performClick()
        compose.waitForIdle()
        after.awaitCalls("daemon.add_user_message", 1)
        val freshId = after.messageIds().single()
        assertNotEquals("clearing a restored draft and typing the same text must use a fresh messageId", lostId, freshId)
    }

    @Test
    fun removingAndReselectingRestoredAttachmentOnlyDraftUsesAFreshId(): Unit = runBlocking {
        val held = CountDownLatch(1)
        val dropping = ScriptedDaemon("[]")
        dropping.deferUntil = { method, params ->
            held.takeIf { method == "daemon.add_user_message" && params["text"]?.jsonPrimitive?.content.isNullOrEmpty() }
        }
        val firstConn = daemons.connect(dropping)
        connections.value = mapOf(MachineId("box") to firstConn)
        val live = sessions(reconcileRetry = 100.milliseconds)
        val chat = live.open("box", "s1")
        JLatexMathAndroid.init(ApplicationProvider.getApplicationContext())
        compose.setContent { FactoryTheme { ChatScreen(chat, null, onBack = {}) } }
        chat.status.await { it == ChatStatus.Ready }
        compose.waitForIdle()

        chat.attachLater({ listOf(PickedFile("notes.txt", "text/plain", 5L) { "hello".toByteArray() }) })
        chat.draft.await { it.pending == 0 && it.items.size == 1 }
        compose.onNode(hasContentDescription("Send")).performClick()
        compose.waitForIdle()
        dropping.awaitCalls("daemon.add_user_message", 1)
        val lostId = dropping.calls
            .first { it.first == "daemon.add_user_message" && it.second["text"]?.jsonPrimitive?.content.isNullOrEmpty() }
            .second.getValue("messageId").jsonPrimitive.content

        send(FRESH)
        dropping.awaitCalls("daemon.add_user_message", 2)
        val freshId = dropping.calls
            .first { it.first == "daemon.add_user_message" && it.second["text"]?.jsonPrimitive?.content == FRESH }
            .second.getValue("messageId").jsonPrimitive.content

        firstConn.drainReplies()
        connections.value = emptyMap()
        firstConn.connection.close()
        held.countDown()
        compose.waitUntil(5_000) { chat.draft.value.items.size == 1 }
        val restoredAttachment = chat.draft.value.items.single()
        compose.waitForIdle()

        val after = ScriptedDaemon(
            """[{"id":"$lostId","role":"user","content":[{"type":"document","source":{"type":"text","mediaType":"text/plain","data":"hello","name":"notes.txt"}}]},{"id":"$freshId","role":"user","content":[{"type":"text","text":"$FRESH"}]}]""",
        )
        connections.value = mapOf(MachineId("box") to daemons.connect(after))
        chat.status.await { it == ChatStatus.Ready }
        chat.state.await { state -> state.items.any { it.key == lostId } }
        compose.waitForIdle()

        chat.removeAttachment(restoredAttachment.id)
        chat.draft.await { it.items.isEmpty() }
        compose.waitForIdle()

        chat.attachLater({ listOf(PickedFile("notes.txt", "text/plain", 5L) { "hello".toByteArray() }) })
        chat.draft.await { it.pending == 0 && it.items.size == 1 }
        compose.waitForIdle()

        compose.onNode(hasContentDescription("Send")).performClick()
        compose.waitForIdle()
        delay(300)
        assertEquals(
            "removing a restored attachment and picking the file again must send a new message even when the original id was reloaded",
            1,
            after.count("daemon.add_user_message"),
        )
        val newId = after.messageIds().single()
        assertNotEquals("reselected attachment-only send must use a fresh messageId", lostId, newId)
    }

    @Test
    fun prefillingWhileComposerHoldsARestoredDraftQueuesItUntilCleared(): Unit = runBlocking {
        val held = CountDownLatch(1)
        val dropping = ScriptedDaemon("[]")
        dropping.deferUntil = { method, _ -> held.takeIf { method == "daemon.add_user_message" } }
        val firstConn = daemons.connect(dropping)
        connections.value = mapOf(MachineId("box") to firstConn)
        val live = sessions(reconcileRetry = 100.milliseconds)
        val chat = live.open("box", "s1")
        JLatexMathAndroid.init(ApplicationProvider.getApplicationContext())
        compose.setContent { FactoryTheme { ChatScreen(chat, null, onBack = {}) } }
        chat.status.await { it == ChatStatus.Ready }
        compose.waitForIdle()

        send(ORDINARY)
        dropping.awaitCalls("daemon.add_user_message", 1)
        val lostId = dropping.messageIds().single()

        connections.value = emptyMap()
        firstConn.connection.close()
        held.countDown()
        assertComposer(ORDINARY, "lost ordinary send restores its draft to the composer")

        val after = ScriptedDaemon("[]")
        connections.value = mapOf(MachineId("box") to daemons.connect(after))
        chat.status.await { it == ChatStatus.Ready }
        compose.waitForIdle()

        chat.prefill(FRESH)
        compose.waitForIdle()
        assertComposer(ORDINARY, "prefill waits in queue while the composer holds a restored draft")

        compose.onAllNodes(hasSetTextAction())[0].performTextClearance()
        assertComposer(FRESH, "clearing the shown draft reveals the next queued draft")

        clearAndType(ORDINARY)
        compose.onNode(hasContentDescription("Send")).performClick()
        compose.waitForIdle()
        after.awaitCalls("daemon.add_user_message", 1)
        val freshId = after.messageIds().single()
        assertNotEquals("clearing and retyping after a queued draft appears must use a fresh id", lostId, freshId)
    }

    @Test
    fun firstTurnArrivalOverRestoredAttachmentRetryClearsUnansweredSlot(): Unit = runBlocking {
        val held = CountDownLatch(1)
        val dropping = ScriptedDaemon("""[{"id":"old-1","role":"user","content":[{"type":"text","text":"Earlier"}]}]""", loadExtra = ""","hasOlderMessages":true""")
        dropping.deferUntil = { method, _ ->
            held.takeIf { method == "daemon.add_user_message" || method == "daemon.get_session_messages" }
        }
        val firstConn = daemons.connect(dropping)
        connections.value = mapOf(MachineId("box") to firstConn)
        stored.save(listOf(turn("a1", FirstTurnPhase.Unknown("s1", created = true, resume = false))))
        val live = sessions(reconcileRetry = 100.milliseconds)
        val chat = live.open("box", "s1")
        JLatexMathAndroid.init(ApplicationProvider.getApplicationContext())
        compose.setContent { FactoryTheme { ChatScreen(chat, null, onBack = {}) } }
        chat.status.await { it == ChatStatus.Ready }
        dropping.awaitCalls("daemon.get_session_messages", 1)
        compose.waitForIdle()

        chat.attachLater({ listOf(PickedFile("notes.txt", "text/plain", 5L) { "hello".toByteArray() }) })
        chat.draft.await { it.pending == 0 && it.items.size == 1 }
        compose.onNode(hasContentDescription("Send")).performClick()
        compose.waitForIdle()
        dropping.awaitCalls("daemon.add_user_message", 1)
        val lostId = dropping.messageIds().single()

        connections.value = emptyMap()
        firstConn.connection.close()
        held.countDown()
        compose.waitUntil(5_000) { chat.draft.value.items.size == 1 }
        compose.waitForIdle()

        val after = ScriptedDaemon("[]")
        connections.value = mapOf(MachineId("box") to daemons.connect(after))
        chat.status.await { it == ChatStatus.Ready }
        assertComposer(PROMPT, "refused first turn takes over blank text composer while attachment remains")

        chat.discardFirstTurn("a1")
        compose.onAllNodes(hasSetTextAction())[0].performTextClearance()
        compose.waitForIdle()

        compose.onNode(hasContentDescription("Send")).performClick()
        compose.waitForIdle()
        after.awaitCalls("daemon.add_user_message", 1)
        val freshId = after.messageIds().single()
        assertNotEquals("first-turn takeover of a composer retry must clear its unanswered slot", lostId, freshId)
    }

    @Test
    fun editingRestoredOrdinaryDraftWithoutClearingUsesAFreshId(): Unit = runBlocking {
        val held = CountDownLatch(1)
        val dropping = ScriptedDaemon("[]")
        dropping.deferUntil = { method, _ -> held.takeIf { method == "daemon.add_user_message" } }
        val firstConn = daemons.connect(dropping)
        connections.value = mapOf(MachineId("box") to firstConn)
        val live = sessions(reconcileRetry = 100.milliseconds)
        val chat = live.open("box", "s1")
        JLatexMathAndroid.init(ApplicationProvider.getApplicationContext())
        compose.setContent { FactoryTheme { ChatScreen(chat, null, onBack = {}) } }
        chat.status.await { it == ChatStatus.Ready }
        compose.waitForIdle()

        send(ORDINARY)
        dropping.awaitCalls("daemon.add_user_message", 1)
        val lostId = dropping.messageIds().single()

        connections.value = emptyMap()
        firstConn.connection.close()
        held.countDown()
        assertComposer(ORDINARY, "lost ordinary send restores its draft to the composer")

        val after = ScriptedDaemon("[]")
        connections.value = mapOf(MachineId("box") to daemons.connect(after))
        chat.status.await { it == ChatStatus.Ready }
        compose.waitForIdle()

        compose.onAllNodes(hasSetTextAction())[0].performTextInput(" updated")
        compose.onNode(hasContentDescription("Send")).performClick()
        compose.waitForIdle()
        after.awaitCalls("daemon.add_user_message", 1)
        val editedId = after.messageIds().single()
        assertNotEquals("editing a restored draft without clearing must use a fresh messageId", lostId, editedId)
    }

    @Test
    fun leavingChatAfterUnansweredSendAndTypingSameTextUsesAFreshId(): Unit = runBlocking {
        val held = CountDownLatch(1)
        val dropping = ScriptedDaemon("[]")
        dropping.deferUntil = { method, _ -> held.takeIf { method == "daemon.add_user_message" } }
        val firstConn = daemons.connect(dropping)
        connections.value = mapOf(MachineId("box") to firstConn)
        val live = sessions(reconcileRetry = 100.milliseconds)
        var screenController by mutableStateOf<ChatController?>(live.open("box", "s1"))
        var screenKey by mutableStateOf(0)
        JLatexMathAndroid.init(ApplicationProvider.getApplicationContext())
        compose.setContent {
            FactoryTheme {
                screenController?.let { active ->
                    key(screenKey) { ChatScreen(active, null, onBack = {}) }
                }
            }
        }
        val firstChat = checkNotNull(screenController)
        firstChat.status.await { it == ChatStatus.Ready }
        compose.waitForIdle()

        send(ORDINARY)
        dropping.awaitCalls("daemon.add_user_message", 1)
        val lostId = dropping.messageIds().single()

        connections.value = emptyMap()
        firstConn.connection.close()
        held.countDown()
        assertComposer(ORDINARY, "lost ordinary send restores its draft to the composer")

        screenController = null
        compose.waitForIdle()
        live.close("box", "s1")

        val after = ScriptedDaemon("""[{"id":"$lostId","role":"user","content":[{"type":"text","text":"$ORDINARY"}]}]""")
        connections.value = mapOf(MachineId("box") to daemons.connect(after))
        val reopened = live.open("box", "s1")
        screenKey++
        screenController = reopened
        reopened.status.await { it == ChatStatus.Ready }
        reopened.state.await { state -> state.items.any { it.key == lostId } }
        compose.waitForIdle()

        send(ORDINARY)
        delay(300)
        assertEquals(
            "typing the same text after leaving and reopening must send a new message instead of suppressing it",
            1,
            after.count("daemon.add_user_message"),
        )
        val freshId = after.messageIds().single()
        assertNotEquals("typing the same text after leaving and reopening must use a fresh messageId", lostId, freshId)
    }

    @Test
    fun resendingRestoredDraftAfterRejectedAttachmentPickPreservesRetryId(): Unit = runBlocking {
        val held = CountDownLatch(1)
        val dropping = ScriptedDaemon("[]")
        dropping.deferUntil = { method, _ -> held.takeIf { method == "daemon.add_user_message" } }
        val firstConn = daemons.connect(dropping)
        connections.value = mapOf(MachineId("box") to firstConn)
        val live = sessions(reconcileRetry = 100.milliseconds)
        val chat = live.open("box", "s1")
        JLatexMathAndroid.init(ApplicationProvider.getApplicationContext())
        compose.setContent { FactoryTheme { ChatScreen(chat, null, onBack = {}) } }
        chat.status.await { it == ChatStatus.Ready }
        compose.waitForIdle()

        send(ORDINARY)
        dropping.awaitCalls("daemon.add_user_message", 1)
        val lostId = dropping.messageIds().single()

        connections.value = emptyMap()
        firstConn.connection.close()
        held.countDown()
        assertComposer(ORDINARY, "lost ordinary send restores its draft to the composer")

        val after = ScriptedDaemon("[]")
        connections.value = mapOf(MachineId("box") to daemons.connect(after))
        chat.status.await { it == ChatStatus.Ready }
        compose.waitForIdle()

        chat.attachLater({ listOf(PickedFile("oversized.pdf", "application/pdf", MAX_ATTACHMENT_BYTES + 1) { ByteArray(0) }) })
        chat.draft.await { it.pending == 0 && it.skipped != null }
        assertTrue("rejected pick leaves attachment list empty", chat.draft.value.items.isEmpty())
        compose.waitForIdle()

        compose.onNode(hasContentDescription("Send")).performClick()
        compose.waitForIdle()
        after.awaitCalls("daemon.add_user_message", 1)
        assertEquals(
            "resending after a rejected attachment pick must preserve the original messageId",
            lostId,
            after.messageIds().single(),
        )
    }

    @Test
    fun editingAndRevertingRestoredDraftBeforeCollectorRunsUsesAFreshId(): Unit = runBlocking {
        val held = CountDownLatch(1)
        val dropping = ScriptedDaemon("[]")
        dropping.deferUntil = { method, _ -> held.takeIf { method == "daemon.add_user_message" } }
        val firstConn = daemons.connect(dropping)
        connections.value = mapOf(MachineId("box") to firstConn)
        val live = sessions(reconcileRetry = 100.milliseconds)
        val chat = live.open("box", "s1")
        JLatexMathAndroid.init(ApplicationProvider.getApplicationContext())
        compose.setContent { FactoryTheme { ChatScreen(chat, null, onBack = {}) } }
        chat.status.await { it == ChatStatus.Ready }
        compose.waitForIdle()

        send(ORDINARY)
        dropping.awaitCalls("daemon.add_user_message", 1)
        val lostId = dropping.messageIds().single()

        connections.value = emptyMap()
        firstConn.connection.close()
        held.countDown()
        assertComposer(ORDINARY, "lost ordinary send restores its draft to the composer")

        val after = ScriptedDaemon("[]")
        connections.value = mapOf(MachineId("box") to daemons.connect(after))
        chat.status.await { it == ChatStatus.Ready }
        compose.waitForIdle()

        // Edit and revert inside one Compose snapshot before snapshotFlow's apply observer can see the intermediate text.
        val inputNode = compose.onAllNodes(hasSetTextAction())[0].fetchSemanticsNode()
        val insert = checkNotNull(inputNode.config[SemanticsActions.InsertTextAtCursor].action)
        val setText = checkNotNull(inputNode.config[SemanticsActions.SetText].action)
        compose.runOnUiThread {
            Snapshot.withMutableSnapshot {
                assertTrue(insert(AnnotatedString("!")))
                assertTrue(setText(AnnotatedString(ORDINARY)))
            }
        }
        compose.waitForIdle()

        compose.onNode(hasContentDescription("Send")).performClick()
        compose.waitForIdle()
        after.awaitCalls("daemon.add_user_message", 1)
        val freshId = after.messageIds().single()
        assertNotEquals("editing and reverting a restored draft before async collectors run must use a fresh messageId", lostId, freshId)
    }

    @Test
    fun bothLostOverlappingSendsRestoreSeparatelyAndKeepOwnRetryIds(): Unit = runBlocking {
        var screenController by mutableStateOf<ChatController?>(null)
        var screenKey by mutableStateOf(0)
        JLatexMathAndroid.init(ApplicationProvider.getApplicationContext())
        compose.setContent {
            FactoryTheme {
                screenController?.let { active ->
                    key(screenKey) { ChatScreen(active, null, onBack = {}) }
                }
            }
        }

        suspend fun verifyBothLost(editFirst: Boolean, sessionId: String) {
            val held = CountDownLatch(1)
            val dropping = ScriptedDaemon("[]")
            dropping.deferUntil = { method, _ -> held.takeIf { method == "daemon.add_user_message" } }
            val firstConn = daemons.connect(dropping)
            connections.value = mapOf(MachineId("box") to firstConn)
            val live = sessions(reconcileRetry = 100.milliseconds)
            val chat = live.open("box", sessionId)
            screenKey++
            screenController = chat
            chat.status.await { it == ChatStatus.Ready }
            compose.waitForIdle()

            chat.attachLater({ listOf(PickedFile("a.txt", "text/plain", 5L) { "alpha".toByteArray() }) })
            chat.draft.await { it.pending == 0 && it.items.size == 1 }
            send(ORDINARY)
            dropping.awaitCalls("daemon.add_user_message", 1)

            chat.attachLater({ listOf(PickedFile("b.txt", "text/plain", 4L) { "beta".toByteArray() }) })
            chat.draft.await { it.pending == 0 && it.items.size == 1 }
            send(FRESH)
            dropping.awaitCalls("daemon.add_user_message", 2)

            val calls = dropping.calls.filter { it.first == "daemon.add_user_message" }
            val lostIdA = calls.first { it.second["text"]?.jsonPrimitive?.content == ORDINARY }.second.getValue("messageId").jsonPrimitive.content
            val lostIdB = calls.first { it.second["text"]?.jsonPrimitive?.content == FRESH }.second.getValue("messageId").jsonPrimitive.content

            connections.value = emptyMap()
            firstConn.connection.close()
            held.countDown()
            // Wait until both lost sends have settled so any merge bug would already have fired.
            chat.state.await { state -> state.items.any { it.key == "error/$lostIdA" } && state.items.any { it.key == "error/$lostIdB" } }
            compose.waitUntil(5_000) { composer().isNotEmpty() }
            compose.waitForIdle()

            val firstText = composer()
            assertTrue(
                "overlapping lost drafts must not merge into one composer text, got: $firstText",
                firstText == ORDINARY || firstText == FRESH,
            )
            val firstId = if (firstText == ORDINARY) lostIdA else lostIdB
            val firstFile = if (firstText == ORDINARY) "a.txt" else "b.txt"
            val secondText = if (firstText == ORDINARY) FRESH else ORDINARY
            val secondId = if (firstText == ORDINARY) lostIdB else lostIdA
            val secondFile = if (firstText == ORDINARY) "b.txt" else "a.txt"
            assertEquals("first restored draft keeps only its own attachment", listOf(firstFile), chat.draft.value.items.map { it.name })

            val after = ScriptedDaemon("[]")
            connections.value = mapOf(MachineId("box") to daemons.connect(after))
            chat.status.await { it == ChatStatus.Ready }
            compose.waitForIdle()

            if (editFirst) {
                compose.onAllNodes(hasSetTextAction())[0].performTextInput(" edited")
                compose.waitForIdle()
            }
            compose.onNode(hasContentDescription("Send")).performClick()
            compose.waitForIdle()
            after.awaitCalls("daemon.add_user_message", 1)
            val sentFirstId = after.messageIds()[0]
            if (editFirst) {
                assertNotEquals("editing the first restored draft must use a fresh messageId", firstId, sentFirstId)
                assertNotEquals("edited first draft must not use the second draft's messageId", secondId, sentFirstId)
            } else {
                assertEquals("resending the first restored draft must reuse its own messageId", firstId, sentFirstId)
            }

            assertComposer(secondText, "second restored draft appears after the first is sent")
            compose.waitUntil(5_000) { chat.draft.value.items.map { it.name } == listOf(secondFile) }
            compose.waitForIdle()

            compose.onNode(hasContentDescription("Send")).performClick()
            compose.waitForIdle()
            after.awaitCalls("daemon.add_user_message", 2)
            assertEquals(
                "resending the second restored draft must reuse its own messageId (editFirst=$editFirst)",
                secondId,
                after.messageIds()[1],
            )

            screenController = null
            compose.waitForIdle()
            live.close("box", sessionId)
        }

        verifyBothLost(editFirst = false, sessionId = "s-both-lost-resend")
        verifyBothLost(editFirst = true, sessionId = "s-both-lost-edit-first")
    }

    @Test
    fun unseenRestoredDraftsSurviveLeavingAndReopeningChat(): Unit = runBlocking {
        val held = CountDownLatch(1)
        val dropping = ScriptedDaemon("[]")
        dropping.deferUntil = { method, _ -> held.takeIf { method == "daemon.add_user_message" } }
        val firstConn = daemons.connect(dropping)
        connections.value = mapOf(MachineId("box") to firstConn)
        val live = sessions(reconcileRetry = 100.milliseconds)
        var screenController by mutableStateOf<ChatController?>(live.open("box", "s-back-restore"))
        var screenKey by mutableStateOf(0)
        JLatexMathAndroid.init(ApplicationProvider.getApplicationContext())
        compose.setContent {
            FactoryTheme {
                screenController?.let { active ->
                    key(screenKey) { ChatScreen(active, null, onBack = {}) }
                }
            }
        }
        val firstChat = checkNotNull(screenController)
        firstChat.status.await { it == ChatStatus.Ready }
        compose.waitForIdle()

        firstChat.attachLater({ listOf(PickedFile("a.txt", "text/plain", 5L) { "alpha".toByteArray() }) })
        firstChat.draft.await { it.pending == 0 && it.items.size == 1 }
        send(ORDINARY)
        dropping.awaitCalls("daemon.add_user_message", 1)

        firstChat.attachLater({ listOf(PickedFile("b.txt", "text/plain", 4L) { "beta".toByteArray() }) })
        firstChat.draft.await { it.pending == 0 && it.items.size == 1 }
        send(FRESH)
        dropping.awaitCalls("daemon.add_user_message", 2)

        val calls = dropping.calls.filter { it.first == "daemon.add_user_message" }
        val lostIdA = calls.first { it.second["text"]?.jsonPrimitive?.content == ORDINARY }.second.getValue("messageId").jsonPrimitive.content
        val lostIdB = calls.first { it.second["text"]?.jsonPrimitive?.content == FRESH }.second.getValue("messageId").jsonPrimitive.content

        connections.value = emptyMap()
        firstConn.connection.close()
        held.countDown()
        firstChat.state.await { state -> state.items.any { it.key == "error/$lostIdA" } && state.items.any { it.key == "error/$lostIdB" } }
        compose.waitUntil(5_000) { composer().isNotEmpty() }
        compose.waitForIdle()

        val firstText = composer()
        val secondText = if (firstText == ORDINARY) FRESH else ORDINARY
        val secondId = if (firstText == ORDINARY) lostIdB else lostIdA
        val secondFile = if (firstText == ORDINARY) "b.txt" else "a.txt"

        // Queue a third unseen draft (as Stop does when draining queued messages into an occupied composer).
        firstChat.restoreDraft(RestoredDraft("Review notes.txt", listOf(Attachment.Document("doc-1", "notes.txt", DocumentKind.Text, "notes".toByteArray()))))
        compose.waitForIdle()

        // Leave chat while the first draft is shown and the second and third drafts sit unseen in restoredDrafts.
        screenController = null
        compose.waitForIdle()
        live.close("box", "s-back-restore")

        val after = ScriptedDaemon("[]")
        connections.value = mapOf(MachineId("box") to daemons.connect(after))
        val reopened = live.open("box", "s-back-restore")
        screenKey++
        screenController = reopened
        reopened.status.await { it == ChatStatus.Ready }
        compose.waitForIdle()

        assertComposer(secondText, "unseen restored retry draft must survive leaving and reopening the chat")
        compose.waitUntil(5_000) { reopened.draft.value.items.map { it.name } == listOf(secondFile) }
        compose.waitForIdle()

        compose.onNode(hasContentDescription("Send")).performClick()
        compose.waitForIdle()
        after.awaitCalls("daemon.add_user_message", 1)
        assertEquals("unseen restored retry draft must keep its original messageId across reopen", secondId, after.messageIds().single())

        assertComposer("Review notes.txt", "queued Stop draft behind it must appear in order after reopen")
        compose.waitUntil(5_000) { reopened.draft.value.items.map { it.name } == listOf("notes.txt") }

        screenController = null
        compose.waitForIdle()
        live.close("box", "s-back-restore")
    }

    @Test
    fun selectingAlreadyPresentSuggestionKeepsRestoredRetryId(): Unit = runBlocking {
        val answers = mapOf(
            "daemon.list_commands" to """{"commands":[{"name":"greet","description":"Say hi"},{"name":"greet-all","description":"Say hi to everyone"}]}""",
            "daemon.search_files" to """{"files":["src/hello.kt","src/other.kt"]}""",
            "daemon.list_files" to """{"files":["src/hello.kt","src/other.kt"],"totalFiles":2,"truncated":false}""",
        )
        var screenController by mutableStateOf<ChatController?>(null)
        var screenKey by mutableStateOf(0)
        JLatexMathAndroid.init(ApplicationProvider.getApplicationContext())
        compose.setContent {
            FactoryTheme {
                screenController?.let { active ->
                    key(screenKey) { ChatScreen(active, null, onBack = {}) }
                }
            }
        }

        suspend fun runCase(sessionId: String, initialText: String, cursorAt: Int, pickLabel: String, expectReuse: Boolean) {
            val held = CountDownLatch(1)
            val dropping = ScriptedDaemon("[]", answers = answers)
            dropping.deferUntil = { method, _ -> held.takeIf { method == "daemon.add_user_message" } }
            val firstConn = daemons.connect(dropping)
            connections.value = mapOf(MachineId("box") to firstConn)
            val live = sessions(reconcileRetry = 100.milliseconds)
            val chat = live.open("box", sessionId)
            screenKey++
            screenController = chat
            chat.status.await { it == ChatStatus.Ready }
            compose.waitForIdle()

            send(initialText)
            dropping.awaitCalls("daemon.add_user_message", 1)
            val lostId = dropping.messageIds().single()

            connections.value = emptyMap()
            firstConn.connection.close()
            held.countDown()
            assertComposer(initialText, "lost send restores its draft")

            val after = ScriptedDaemon("[]", answers = answers)
            connections.value = mapOf(MachineId("box") to daemons.connect(after))
            chat.status.await { it == ChatStatus.Ready }
            chat.commands.await { !it.isNullOrEmpty() }
            compose.waitForIdle()

            val inputNode = compose.onAllNodes(hasSetTextAction())[0].fetchSemanticsNode()
            val setSelection = checkNotNull(inputNode.config[SemanticsActions.SetSelection].action)
            compose.runOnUiThread { assertTrue(setSelection(cursorAt, cursorAt, false)) }
            compose.waitUntil(5_000) { compose.onAllNodesWithText(pickLabel).fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText(pickLabel).performClick()
            compose.waitForIdle()

            compose.onNode(hasContentDescription("Send")).performClick()
            compose.waitForIdle()
            after.awaitCalls("daemon.add_user_message", 1)
            val sentId = after.messageIds().single()
            if (expectReuse) {
                assertEquals("picking unchanged suggestion '$pickLabel' must keep restored retry id", lostId, sentId)
            } else {
                assertNotEquals("picking changing suggestion '$pickLabel' must drop restored retry id", lostId, sentId)
            }

            screenController = null
            compose.waitForIdle()
            live.close("box", sessionId)
        }

        runCase("s-suggest-mention-same", "see @src/hello.kt now", cursorAt = 10, pickLabel = "src/hello.kt", expectReuse = true)
        runCase("s-suggest-slash-same", "/greet Bob", cursorAt = 3, pickLabel = "/greet", expectReuse = true)
        runCase("s-suggest-slash-diff", "/greet Bob", cursorAt = 3, pickLabel = "/greet-all", expectReuse = false)
    }

    @Test
    fun retryingRestoredDraftDoesNotDiscardAnotherAttemptsPendingLookup(): Unit = runBlocking {
        suspend fun verifyOutcome(unverified: Boolean, sessionId: String) {
            val sendGateA = CountDownLatch(1)
            val droppingA = ScriptedDaemon("[]")
            droppingA.deferUntil = { method, _ -> sendGateA.takeIf { method == "daemon.add_user_message" } }
            val connA = daemons.connect(droppingA)
            connections.value = mapOf(MachineId("box") to connA)
            stored.save(listOf(turn("a-$sessionId", FirstTurnPhase.Refused(sessionId, "busy"))))
            val live = sessions(reconcileRetry = 100.milliseconds)
            val chat = live.open("box", sessionId)
            chat.status.await { it == ChatStatus.Ready }

            assertEquals(Submitted.Sent, chat.submit(ORDINARY))
            droppingA.awaitCalls("daemon.add_user_message", 1)
            val lostIdA = droppingA.messageIds().single()
            connections.value = emptyMap()
            connA.connection.close()
            sendGateA.countDown()
            chat.status.await { it == ChatStatus.Connecting }

            val sendGateB = CountDownLatch(1)
            val droppingB = ScriptedDaemon(
                """[{"id":"old-1","role":"user","content":[{"type":"text","text":"Earlier"}]}]""",
                loadExtra = ""","hasOlderMessages":true""",
                errors = mapOf("daemon.get_session_messages" to """{"code":-32601,"message":"Method not found"}"""),
            )
            droppingB.deferUntil = { method, _ -> sendGateB.takeIf { method == "daemon.add_user_message" } }
            val connB = daemons.connect(droppingB)
            connections.value = mapOf(MachineId("box") to connB)
            val restoredA = checkNotNull(chat.takeNextRestored())
            assertEquals(ORDINARY, restoredA.text)
            assertEquals(lostIdA, restoredA.retry?.messageId)
            droppingB.awaitCalls("daemon.load_session", 1)
            chat.status.await { it == ChatStatus.Ready }

            chat.attachLater({ listOf(PickedFile("notes.txt", "text/plain", 5L) { "hello".toByteArray() }) })
            chat.draft.await { it.pending == 0 && it.items.size == 1 }
            assertEquals(Submitted.Sent, chat.submit(FRESH))
            droppingB.awaitCalls("daemon.add_user_message", 1)
            val lostIdB = droppingB.messageIds().single()
            connections.value = emptyMap()
            connB.connection.close()
            sendGateB.countDown()
            chat.state.await { state -> state.items.any { it.key == "error/$lostIdB" } }
            chat.status.await { it == ChatStatus.Connecting }

            val pollGate = CountDownLatch(1)
            val reconnected = ScriptedDaemon(
                """[{"id":"old-1","role":"user","content":[{"type":"text","text":"Earlier"}]}]""",
                loadExtra = ""","hasOlderMessages":true""",
                errors = if (unverified) mapOf("daemon.get_session_messages" to """{"code":-32601,"message":"Method not found"}""") else emptyMap(),
            )
            if (!unverified) {
                reconnected.answerFor = { method, _ ->
                    if (method == "daemon.get_session_messages") """{"messages":[],"hasMore":false}""" else null
                }
            }
            reconnected.deferUntil = { method, _ -> pollGate.takeIf { method == "daemon.get_session_messages" } }
            try {
                connections.value = mapOf(MachineId("box") to daemons.connect(reconnected))
                reconnected.awaitCalls("daemon.load_session", 1)
                chat.status.await { it == ChatStatus.Ready }
                reconnected.awaitCalls("daemon.get_session_messages", 1)

                assertEquals(Submitted.Sent, chat.submit(ORDINARY, retryAttempt = restoredA.retry))
                reconnected.awaitCalls("daemon.add_user_message", 1)
                assertEquals("retrying A must reuse A's messageId", lostIdA, reconnected.messageIds().single())
            } finally {
                pollGate.countDown()
            }

            val restoredB = chat.takeNextRestored(3_000)
            assertNotNull("retrying A must not discard B's pending lookup (unverified=$unverified)", restoredB)
            assertEquals(FRESH, restoredB?.text)
            assertEquals(listOf("notes.txt"), restoredB?.attachments?.map { it.name })
            if (unverified) {
                assertEquals(lostIdB, restoredB?.retry?.messageId)
            } else {
                assertNull(restoredB?.retry)
            }
            live.close("box", sessionId)
        }

        verifyOutcome(unverified = true, sessionId = "s-retry-a-unverified-b")
        verifyOutcome(unverified = false, sessionId = "s-retry-a-notfound-b")
    }

    @Test
    fun sendingWhileADefaultsRefreshIsPendingOmitsUnpickedFieldsFromInitialize() = runBlocking {
        val daemon = ScriptedDaemon("[]")
        connections.value = mapOf(MachineId("box") to daemons.connect(daemon))
        val sessions = ChatSessions(scope, connections, syntheticCredentials, broker)
        val sawRefresh = CountDownLatch(1)
        val releaseRefresh = CountDownLatch(1)
        val gateRefresh = AtomicBoolean(false)
        daemon.deferUntil = { method, _ ->
            if (method == "daemon.get_default_settings" && gateRefresh.get()) {
                sawRefresh.countDown()
                releaseRefresh
            } else {
                null
            }
        }
        var onNewSession by mutableStateOf(true)
        try {
            compose.setContent {
                val saved = rememberSaveableStateHolder()
                val loaded by sessions.defaults.collectAsState()
                val turns by sessions.turns.collectAsState()
                FactoryTheme {
                    if (onNewSession) {
                        saved.SaveableStateProvider("new session") {
                            NewSessionScreen(
                                machines = listOf(box),
                                folders = { it.machine.repoDirs },
                                defaults = { loaded[it] },
                                onLoadDefaults = sessions::loadDefaults,
                                turn = turns.onNewSession(),
                                onStart = { m, cwd, s, msg, r -> sessions.create(m.value, cwd, s, msg, r) },
                                turns = turns,
                                onDiscardTurn = sessions::discardTurn,
                            )
                        }
                    }
                }
            }
            compose.waitUntil(5_000) { sessions.defaults.value[MachineId("box")] != null }
            compose.waitForIdle()
            compose.onNode(hasContentDescription("Reasoning Level: High")).performClick()
            compose.waitForIdle()
            compose.onNode(hasContentDescription("Reasoning Level: Low")).assertIsDisplayed()

            onNewSession = false
            compose.waitForIdle()
            daemon.defaultSettings = daemon.defaultSettings.replace(""""autonomyLevel":"high"""", """"autonomyLevel":"off"""")
            gateRefresh.set(true)

            onNewSession = true
            compose.waitForIdle()
            assertTrue("returning to New session never started the defaults refresh", sawRefresh.await(5, TimeUnit.SECONDS))

            compose.onAllNodes(hasSetTextAction())[0].performTextInput(PROMPT)
            compose.onNode(hasContentDescription("Send")).performClick()
            compose.waitForIdle()
            daemon.awaitCalls("daemon.initialize_session", 1)

            val params = daemon.calls.first { it.first == "daemon.initialize_session" }.second
            assertEquals("low", params["reasoningEffort"]?.jsonPrimitive?.content)
            assertNull("unpicked autonomyLevel must be omitted while defaults refresh is pending", params["autonomyLevel"])
            assertNull("unpicked modelId must be omitted", params["modelId"])
            assertNull("unpicked interactionMode must be omitted", params["interactionMode"])
        } finally {
            releaseRefresh.countDown()
        }
    }

    @Test
    fun aRefusedFirstPromptReplacedWithOnlyAFileKeepsTheFileAfterBack(): Unit = runBlocking {
        val daemon = ScriptedDaemon("[]", failing = setOf("daemon.add_user_message"))
        connections.value = mapOf(MachineId("box") to daemons.connect(daemon))
        val runScope = process()
        val live = sessions(runScope)

        live.create("box", "/repo", firstMessage = REFUSED)
        val created = checkNotNull(live.created.await { it != null })
        live.turns.await { turns -> turns.singleOrNull()?.phase is FirstTurnPhase.Refused }
        val firstAttempt = live.turns.value.single().attempt

        var shown by mutableStateOf(true)
        var currentChat: ChatController? = null
        compose.setContent {
            FactoryTheme {
                if (shown) {
                    key(created.machineId, created.sessionId) {
                        val chat = remember(created.machineId, created.sessionId) { live.open(created.machineId.value, created.sessionId) }
                            .also { currentChat = it }
                        ChatScreen(
                            controller = chat,
                            fallbackTitle = "Session",
                            onBack = {
                                live.close(created.machineId.value, created.sessionId)
                                shown = false
                            },
                        )
                    }
                }
            }
        }
        compose.waitUntil(5_000) { currentChat?.status?.value == ChatStatus.Ready }
        assertComposer(REFUSED, "a refusal fills the empty chat composer")
        val firstChat = checkNotNull(currentChat)

        val holdAdd = CountDownLatch(1)
        daemon.deferUntil = { method, _ -> holdAdd.takeIf { method == "daemon.add_user_message" } }
        try {
            compose.onAllNodes(hasSetTextAction())[0].performTextClearance()
            compose.waitForIdle()
            firstChat.attachLater({ listOf(PickedFile("notes.txt", "text/plain", 5L) { "hello".toByteArray() }) })
            firstChat.draft.await { it.pending == 0 && it.items.size == 1 }
            compose.waitForIdle()

            compose.onNode(hasContentDescription("Send")).performClick()
            compose.waitForIdle()
            daemon.awaitCalls("daemon.add_user_message", 2)

            compose.onNode(hasContentDescription("Back")).performClick()
            compose.waitForIdle()
            assertTrue("Back closes the chat screen", !shown)
        } finally {
            holdAdd.countDown()
        }
        withTimeout(5_000) { firstChat.awaitClosed() }

        compose.runOnUiThread { shown = true }
        compose.waitForIdle()
        val reopened = checkNotNull(currentChat)
        assertNotSame("reopening creates a fresh controller after Back", firstChat, reopened)
        reopened.status.await { it == ChatStatus.Ready }
        compose.waitForIdle()
        assertEquals("the refused file replacement waits for its session", listOf("notes.txt"), reopened.draft.value.items.map { it.name })
        compose.onNode(hasContentDescription("Remove file notes.txt")).assertIsDisplayed()
        assertEquals("the original first prompt stays unretired", listOf(REFUSED), live.turns.value.map { it.text })
        assertComposer(REFUSED, "the original prompt returns to the composer")
        val sentIds = daemon.messageIds()
        assertEquals(2, sentIds.size)
        assertEquals(firstAttempt, sentIds[0])
        assertNotEquals("the replacement uses its own message id", firstAttempt, sentIds[1])
    }

    @Test
    fun anUnverifiedReplacementReusesItsMessageIdAfterBackAndEndsOnAnotherSend(): Unit = runBlocking {
        val held = CountDownLatch(1)
        val dropping = ScriptedDaemon("[]")
        dropping.deferUntil = { method, _ -> held.takeIf { method == "daemon.add_user_message" } }
        val firstConn = daemons.connect(dropping)
        connections.value = mapOf(MachineId("box") to firstConn)
        stored.save(listOf(turn("a1", FirstTurnPhase.Refused("s1", "busy"))))
        val live = sessions(reconcileRetry = 100.milliseconds)
        val firstChat = live.open("box", "s1")
        firstChat.status.await { it == ChatStatus.Ready }

        firstChat.attachLater({ listOf(PickedFile("notes.txt", "text/plain", 5L) { "hello".toByteArray() }) })
        firstChat.draft.await { it.pending == 0 && it.items.size == 1 }
        assertEquals(Submitted.Sent, firstChat.submit(FRESH))
        dropping.awaitCalls("daemon.add_user_message", 1)
        live.close("box", "s1")
        connections.value = emptyMap()
        firstConn.connection.close()
        held.countDown()
        withTimeout(5_000) { firstChat.awaitClosed() }

        val after = ScriptedDaemon(
            """[{"id":"old-1","role":"user","content":[{"type":"text","text":"Earlier"}]}]""",
            loadExtra = ""","hasOlderMessages":true""",
            errors = mapOf("daemon.get_session_messages" to """{"code":-32601,"message":"Method not found"}"""),
        )
        connections.value = mapOf(MachineId("box") to daemons.connect(after))
        after.awaitCalls("daemon.get_session_messages", 1)
        val reopened = live.open("box", "s1")
        val restored = checkNotNull(reopened.takeNextRestored())
        val restoredFiles = reopened.draft.await { it.items.isNotEmpty() }.items.map { it.name }
        assertEquals(FRESH, restored.text)
        assertEquals(listOf("notes.txt"), restoredFiles)
        reopened.status.await { it == ChatStatus.Ready }

        assertEquals(Submitted.Sent, reopened.submit(FRESH, retryAttempt = restored.retry))
        after.awaitCalls("daemon.add_user_message", 1)
        assertEquals(Submitted.Sent, reopened.submit(ORDINARY))
        after.awaitCalls("daemon.add_user_message", 2)
        assertEquals(Submitted.Sent, reopened.submit(FRESH))
        after.awaitCalls("daemon.add_user_message", 3)

        val lost = dropping.messageIds().single()
        val (retried, other, freshAgain) = after.messageIds()
        assertEquals("an unchanged retry of an unverified replacement reuses its message id", lost, retried)
        assertNotEquals("a different replacement ends the retry identity", lost, other)
        assertNotEquals("sending the same text after another send uses a new message id", lost, freshAgain)
    }

    @Test
    fun anUnansweredReplacementRestoresOnNotFoundAndSessionGoneButNotOnDelivered(): Unit = runBlocking {
        suspend fun runOutcome(after: ScriptedDaemon, sessionId: String): Pair<String?, List<String>> {
            val held = CountDownLatch(1)
            val dropping = ScriptedDaemon("[]")
            dropping.deferUntil = { method, _ -> held.takeIf { method == "daemon.add_user_message" } }
            val conn = daemons.connect(dropping)
            connections.value = mapOf(MachineId("box") to conn)
            stored.save(listOf(turn("a-$sessionId", FirstTurnPhase.Refused(sessionId, "busy"))))
            val live = sessions(reconcileRetry = 100.milliseconds)
            val chat = live.open("box", sessionId)
            chat.status.await { it == ChatStatus.Ready }

            chat.attachLater({ listOf(PickedFile("notes.txt", "text/plain", 5L) { "hello".toByteArray() }) })
            chat.draft.await { it.pending == 0 && it.items.size == 1 }
            assertEquals(Submitted.Sent, chat.submit(FRESH))
            dropping.awaitCalls("daemon.add_user_message", 1)
            live.close("box", sessionId)
            connections.value = emptyMap()
            conn.connection.close()
            held.countDown()
            withTimeout(5_000) { chat.awaitClosed() }

            connections.value = mapOf(MachineId("box") to daemons.connect(after))
            after.awaitCalls("daemon.load_session", 1)
            val reopened = live.open("box", sessionId)
            val text = reopened.takeNextRestored(1_500)?.text
            val files = withTimeoutOrNull(1_500) { reopened.draft.first { it.items.isNotEmpty() }.items.mapNotNull { it.name } }.orEmpty()
            live.close("box", sessionId)
            return text to files
        }

        val (notFoundText, notFoundFiles) = runOutcome(ScriptedDaemon("[]"), "s-not-found")
        assertEquals("NotFound restores replacement text", FRESH, notFoundText)
        assertEquals("NotFound restores replacement file", listOf("notes.txt"), notFoundFiles)

        val goneDaemon = ScriptedDaemon("[]", errors = mapOf("daemon.load_session" to """{"code":-32004,"message":"Session not found"}"""))
        val (goneText, goneFiles) = runOutcome(goneDaemon, "s-gone")
        assertEquals("SessionGone restores replacement text", FRESH, goneText)
        assertEquals("SessionGone restores replacement file", listOf("notes.txt"), goneFiles)

        val deliveredDaemon = ScriptedDaemon("[]")
        connections.value = mapOf(MachineId("box") to daemons.connect(deliveredDaemon))
        stored.save(listOf(turn("a-delivered", FirstTurnPhase.Refused("s-delivered", "busy"))))
        val live = sessions()
        val chat = live.open("box", "s-delivered")
        chat.status.await { it == ChatStatus.Ready }
        chat.attachLater({ listOf(PickedFile("notes.txt", "text/plain", 5L) { "hello".toByteArray() }) })
        chat.draft.await { it.pending == 0 && it.items.size == 1 }
        assertEquals(Submitted.Sent, chat.submit(FRESH))
        deliveredDaemon.awaitCalls("daemon.add_user_message", 1)
        live.close("box", "s-delivered")
        val reopened = live.open("box", "s-delivered")
        reopened.status.await { it == ChatStatus.Ready }
        assertNull("a delivered replacement restores no text on reopen", reopened.takeNextRestored(300)?.text)
        assertEquals("a delivered replacement restores no files on reopen", emptyList<String>(), reopened.draft.value.items.map { it.name })
    }

    @Test
    fun discardingTheOriginalFirstTurnKeepsAnUnverifiedReplacementDeduplicated(): Unit = runBlocking {
        val held = CountDownLatch(1)
        val dropping = ScriptedDaemon("[]")
        dropping.deferUntil = { method, _ -> held.takeIf { method == "daemon.add_user_message" } }
        val firstConn = daemons.connect(dropping)
        connections.value = mapOf(MachineId("box") to firstConn)
        stored.save(listOf(turn("a1", FirstTurnPhase.Refused("s1", "busy"))))
        val live = sessions(reconcileRetry = 100.milliseconds)
        val firstChat = live.open("box", "s1")
        firstChat.status.await { it == ChatStatus.Ready }

        firstChat.attachLater({ listOf(PickedFile("notes.txt", "text/plain", 5L) { "hello".toByteArray() }) })
        firstChat.draft.await { it.pending == 0 && it.items.size == 1 }
        assertEquals(Submitted.Sent, firstChat.submit(FRESH))
        dropping.awaitCalls("daemon.add_user_message", 1)
        live.close("box", "s1")
        connections.value = emptyMap()
        firstConn.connection.close()
        held.countDown()
        withTimeout(5_000) { firstChat.awaitClosed() }

        assertTrue(live.discardTurn("a1"))
        val after = ScriptedDaemon(
            """[{"id":"old-1","role":"user","content":[{"type":"text","text":"Earlier"}]}]""",
            loadExtra = ""","hasOlderMessages":true""",
            errors = mapOf("daemon.get_session_messages" to """{"code":-32601,"message":"Method not found"}"""),
        )
        connections.value = mapOf(MachineId("box") to daemons.connect(after))
        after.awaitCalls("daemon.get_session_messages", 1)
        val reopened = live.open("box", "s1")
        val restored = checkNotNull(reopened.takeNextRestored())
        assertEquals(FRESH, restored.text)
        assertEquals(listOf("notes.txt"), reopened.draft.await { it.items.isNotEmpty() }.items.mapNotNull { it.name })
        reopened.status.await { it == ChatStatus.Ready }

        assertEquals(Submitted.Sent, reopened.submit(FRESH, retryAttempt = restored.retry))
        after.awaitCalls("daemon.add_user_message", 1)
        val lost = dropping.messageIds().single()
        val retried = after.messageIds().single()
        assertEquals("discarding the old first prompt keeps the replacement's retry id on the ordinary path", lost, retried)
    }

    @Test
    fun anUnansweredReplacementFoundDeliveredByPollRestoresNothing(): Unit = runBlocking {
        val held = CountDownLatch(1)
        val dropping = ScriptedDaemon("[]")
        dropping.deferUntil = { method, _ -> held.takeIf { method == "daemon.add_user_message" } }
        val firstConn = daemons.connect(dropping)
        connections.value = mapOf(MachineId("box") to firstConn)
        stored.save(listOf(turn("a1", FirstTurnPhase.Refused("s1", "busy"))))
        val live = sessions(reconcileRetry = 100.milliseconds)
        val firstChat = live.open("box", "s1")
        firstChat.status.await { it == ChatStatus.Ready }

        firstChat.attachLater({ listOf(PickedFile("notes.txt", "text/plain", 5L) { "hello".toByteArray() }) })
        firstChat.draft.await { it.pending == 0 && it.items.size == 1 }
        assertEquals(Submitted.Sent, firstChat.submit(FRESH))
        dropping.awaitCalls("daemon.add_user_message", 1)
        val sentId = dropping.messageIds().single()
        live.close("box", "s1")
        connections.value = emptyMap()
        firstConn.connection.close()
        held.countDown()
        withTimeout(5_000) { firstChat.awaitClosed() }

        val deliveredOnPoll = ScriptedDaemon(
            """[{"id":"$sentId","role":"user","content":[{"type":"text","text":"$FRESH"}]}]""",
        )
        connections.value = mapOf(MachineId("box") to daemons.connect(deliveredOnPoll))
        deliveredOnPoll.awaitCalls("daemon.load_session", 1)

        val reopened = live.open("box", "s1")
        reopened.status.await { it == ChatStatus.Ready }
        assertNull("poll DeliveryCheck.Delivered restores no text", reopened.takeNextRestored(300)?.text)
        assertEquals("poll DeliveryCheck.Delivered restores no files", emptyList<String>(), reopened.draft.value.items.map { it.name })
    }

    @Test
    fun aNewSendWhileAnUnansweredReplacementLookupIsHeldGetsAFreshIdAndKeepsTheLookup(): Unit = runBlocking {
        val sendGate = CountDownLatch(1)
        val dropping = ScriptedDaemon("[]")
        dropping.deferUntil = { method, _ -> sendGate.takeIf { method == "daemon.add_user_message" } }
        val firstConn = daemons.connect(dropping)
        connections.value = mapOf(MachineId("box") to firstConn)
        stored.save(listOf(turn("a1", FirstTurnPhase.Refused("s1", "busy"))))
        val live = sessions(reconcileRetry = 100.milliseconds)
        val chat = live.open("box", "s1")
        chat.status.await { it == ChatStatus.Ready }

        chat.attachLater({ listOf(PickedFile("notes.txt", "text/plain", 5L) { "hello".toByteArray() }) })
        chat.draft.await { it.pending == 0 && it.items.size == 1 }
        assertEquals(Submitted.Sent, chat.submit(FRESH))
        dropping.awaitCalls("daemon.add_user_message", 1)
        val lostId = dropping.messageIds().single()

        connections.value = emptyMap()
        firstConn.connection.close()
        sendGate.countDown()
        chat.state.await { state -> state.items.any { it is TranscriptItem.Error } }

        val pollGate = CountDownLatch(1)
        val reconnected = ScriptedDaemon(
            """[{"id":"old-1","role":"user","content":[{"type":"text","text":"Earlier"}]}]""",
            loadExtra = ""","hasOlderMessages":true""",
            errors = mapOf("daemon.get_session_messages" to """{"code":-32601,"message":"Method not found"}"""),
        )
        reconnected.deferUntil = { method, _ -> pollGate.takeIf { method == "daemon.get_session_messages" } }
        try {
            connections.value = mapOf(MachineId("box") to daemons.connect(reconnected))
            chat.status.await { it == ChatStatus.Ready }
            reconnected.awaitCalls("daemon.get_session_messages", 1)

            chat.attachLater({ listOf(PickedFile("notes.txt", "text/plain", 5L) { "hello".toByteArray() }) })
            chat.draft.await { it.pending == 0 && it.items.size == 1 }
            assertEquals(Submitted.Sent, chat.submit(FRESH))
            reconnected.awaitCalls("daemon.add_user_message", 1)
            val freshId = reconnected.messageIds().single()
            assertNotEquals(
                "sending newly typed text and re-picked file while a lookup is held must use a fresh messageId",
                lostId,
                freshId,
            )
        } finally {
            pollGate.countDown()
        }

        val restored = chat.takeNextRestored(3_000)
        assertNotNull("held lookup must still restore its draft after another send", restored)
        assertEquals(lostId, restored?.retry?.messageId)
        chat.draft.await { it.pending == 0 && it.items.size == 1 }
        assertEquals(Submitted.Sent, chat.submit(FRESH, retryAttempt = restored?.retry))
        reconnected.awaitCalls("daemon.add_user_message", 2)
        assertEquals("resending the restored attempt reuses lostId", lostId, reconnected.messageIds()[1])
    }

    @Test
    fun aLateReplacementDeliveryCheckAfterADifferentSendDoesNotReinstateTheOldMessageId(): Unit = runBlocking {
        val sendGate = CountDownLatch(1)
        val dropping = ScriptedDaemon("[]")
        dropping.deferUntil = { method, _ -> sendGate.takeIf { method == "daemon.add_user_message" } }
        val firstConn = daemons.connect(dropping)
        connections.value = mapOf(MachineId("box") to firstConn)
        stored.save(listOf(turn("a1", FirstTurnPhase.Refused("s1", "busy"))))
        val live = sessions(reconcileRetry = 100.milliseconds)
        val chat = live.open("box", "s1")
        chat.status.await { it == ChatStatus.Ready }

        chat.attachLater({ listOf(PickedFile("notes.txt", "text/plain", 5L) { "hello".toByteArray() }) })
        chat.draft.await { it.pending == 0 && it.items.size == 1 }
        assertEquals(Submitted.Sent, chat.submit(FRESH))
        dropping.awaitCalls("daemon.add_user_message", 1)
        val lostId = dropping.messageIds().single()

        connections.value = emptyMap()
        firstConn.connection.close()
        sendGate.countDown()
        chat.state.await { state -> state.items.any { it is TranscriptItem.Error } }

        val pollGate = CountDownLatch(1)
        val reconnected = ScriptedDaemon(
            """[{"id":"old-1","role":"user","content":[{"type":"text","text":"Earlier"}]}]""",
            loadExtra = ""","hasOlderMessages":true""",
            errors = mapOf("daemon.get_session_messages" to """{"code":-32601,"message":"Method not found"}"""),
        )
        reconnected.deferUntil = { method, _ -> pollGate.takeIf { method == "daemon.get_session_messages" } }
        try {
            connections.value = mapOf(MachineId("box") to daemons.connect(reconnected))
            chat.status.await { it == ChatStatus.Ready }
            reconnected.awaitCalls("daemon.get_session_messages", 1)

            assertEquals(Submitted.Sent, chat.submit("Different follow-up"))
            reconnected.awaitCalls("daemon.add_user_message", 1)
        } finally {
            pollGate.countDown()
        }

        withTimeout(5_000) { live.awaitWorkIdle() }
        if (chat.draft.value.items.isEmpty()) {
            chat.attachLater({ listOf(PickedFile("notes.txt", "text/plain", 5L) { "hello".toByteArray() }) })
            chat.draft.await { it.pending == 0 && it.items.size == 1 }
        }
        assertEquals(Submitted.Sent, chat.submit(FRESH))
        reconnected.awaitCalls("daemon.add_user_message", 2)
        val laterId = reconnected.messageIds()[1]
        assertNotEquals(
            "a late delivery check after a different send must not reinstate the old message id",
            lostId,
            laterId,
        )
    }

    @Test
    fun aStartCutOffAfterCreatingTheSessionReconcilesOpensItAndDeliversOnce(): Unit = runBlocking {
        val holdInit = CountDownLatch(1)
        val dropping = ScriptedDaemon("[]")
        dropping.deferUntil = { method, _ -> holdInit.takeIf { method == "daemon.initialize_session" } }
        val firstConn = daemons.connect(dropping)
        connections.value = mapOf(MachineId("box") to firstConn)
        val live = sessions(reconcileRetry = 50.milliseconds)

        assertTrue(live.create("box", "/repo", firstMessage = PROMPT))
        dropping.awaitCalls("daemon.initialize_session", 1)
        val asked = dropping.calls.single { it.first == "daemon.initialize_session" }.second.getValue("sessionId").jsonPrimitive.content

        connections.value = emptyMap()
        firstConn.connection.close()
        holdInit.countDown()

        val reconnected = ScriptedDaemon("[]")
        connections.value = mapOf(MachineId("box") to daemons.connect(reconnected))

        val opened = withTimeoutOrNull(5_000) { live.created.first { it != null } }
        assertEquals("the existing session must open instead of failing", SessionKey(MachineId("box"), asked), opened)
        reconnected.awaitCalls("daemon.add_user_message", 1)
        assertEquals(emptyList<FirstTurn>(), live.turns.await { it.isEmpty() })
        assertEquals("no second session may be created", 0, reconnected.count("daemon.initialize_session"))
        val sent = reconnected.calls.single { it.first == "daemon.add_user_message" }.second
        assertEquals(asked, sent.getValue("sessionId").jsonPrimitive.content)
        assertEquals(PROMPT, sent.getValue("text").jsonPrimitive.content)
    }

    @Test
    fun aStartCutOffBeforeCreatingTheSessionReturnsPlainErrorWithRetryOnNewSession(): Unit = runBlocking {
        val holdInit = CountDownLatch(1)
        val dropping = ScriptedDaemon("[]")
        dropping.deferUntil = { method, _ -> holdInit.takeIf { method == "daemon.initialize_session" } }
        val firstConn = daemons.connect(dropping)
        connections.value = mapOf(MachineId("box") to firstConn)
        val live = sessions(reconcileRetry = 50.milliseconds)
        showNewSession(live)

        send(PROMPT)
        dropping.awaitCalls("daemon.initialize_session", 1)
        connections.value = emptyMap()
        firstConn.connection.close()
        holdInit.countDown()

        val reconnected = ScriptedDaemon("[]", errors = mapOf("daemon.load_session" to """{"code":-32004,"message":"Session not found"}"""))
        connections.value = mapOf(MachineId("box") to daemons.connect(reconnected))

        val failed = live.turns.await { turns -> turns.singleOrNull()?.phase is FirstTurnPhase.Failed }.single()
        val reason = (failed.phase as FirstTurnPhase.Failed).reason
        assertTrue("plain wording expected, got: $reason", "socket" !in reason.lowercase() && "abort" !in reason.lowercase())
        assertComposer(PROMPT, "prompt returns to composer when session was never created")
        compose.onNodeWithText("Retry").assertIsDisplayed()
        compose.onNodeWithText("Discard").assertIsDisplayed()

        reconnected.errors = emptyMap()
        compose.onNodeWithText("Retry").performClick()
        compose.waitForIdle()
        reconnected.awaitCalls("daemon.add_user_message", 1)
        assertEquals(1, reconnected.count("daemon.initialize_session"))
        assertEquals(emptyList<FirstTurn>(), live.turns.await { it.isEmpty() })
    }

    @Test
    fun transportErrorsUsePlainWordingAndLoadTimeoutFitsOneMinute() {
        listOf(
            ConnectionLostException("Software caused connection abort"),
            ConnectionLostException("socket closed: 4014 daemon closed client"),
            NotConnectedException(ConnectionState.Idle),
            CallTimeoutException("daemon.load_session", 60.seconds),
            SocketException("Software caused connection abort"),
        ).forEach { error ->
            val text = describe(error)
            assertTrue("raw text leaked: $text", "abort" !in text.lowercase())
            assertTrue("raw text leaked: $text", "4014" !in text)
            assertTrue("raw text leaked: $text", "daemon.load_session" !in text)
            assertTrue("raw text leaked: $text", "not connected:" !in text.lowercase())
        }
        assertTrue("LOAD_TIMEOUT should not exceed 60s, was ${ChatController.LOAD_TIMEOUT}", ChatController.LOAD_TIMEOUT <= 60.seconds)
    }

    @Test
    fun aReplacementSendCancelledBeforeItsWorkStartsReleasesItsHold(): Unit = runBlocking {
        val paused = AtomicBoolean(false)
        val queued = ConcurrentLinkedQueue<Runnable>()
        val dispatcher = object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) {
                if (paused.get()) queued += block else Dispatchers.Default.dispatch(context, block)
            }
        }
        val sessionScope = CoroutineScope(SupervisorJob() + dispatcher)
        val leftWorking = ConcurrentLinkedQueue<SessionKey>()
        val daemon = ScriptedDaemon("[]", loadExtra = ""","workingState":"thinking"""")
        connections.value = mapOf(MachineId("box") to daemons.connect(daemon))
        stored.save(listOf(turn("a1", FirstTurnPhase.Refused("s1", "busy"))))
        val live = ChatSessions(
            sessionScope,
            connections,
            syntheticCredentials,
            broker,
            onLeftWorking = { key -> leftWorking += key },
            firstTurns = stored,
        )
        val chat = live.open("box", "s1")
        chat.status.await { it == ChatStatus.Ready }
        chat.state.await { it.working }

        paused.set(true)
        assertEquals(Submitted.Sent, chat.submit(FRESH))
        live.close("box", "s1")
        sessionScope.cancel()
        paused.set(false)
        while (true) {
            (queued.poll() ?: break).run()
        }

        assertEquals("cancelling before the replacement coroutine starts must still release the hold", listOf(SessionKey(MachineId("box"), "s1")), leftWorking.toList())
    }

    @Test
    fun anUnverifiedReplacementShowsAnUnverifiedNoticeWhenReopened(): Unit = runBlocking {
        val held = CountDownLatch(1)
        val dropping = ScriptedDaemon("[]")
        dropping.deferUntil = { method, _ -> held.takeIf { method == "daemon.add_user_message" } }
        val firstConn = daemons.connect(dropping)
        connections.value = mapOf(MachineId("box") to firstConn)
        stored.save(listOf(turn("a1", FirstTurnPhase.Refused("s1", "busy"))))
        val live = sessions(reconcileRetry = 50.milliseconds)
        val firstChat = live.open("box", "s1")
        firstChat.status.await { it == ChatStatus.Ready }

        assertEquals(Submitted.Sent, firstChat.submit(FRESH))
        dropping.awaitCalls("daemon.add_user_message", 1)
        live.close("box", "s1")
        connections.value = emptyMap()
        firstConn.connection.close()
        held.countDown()

        val uncheckable = ScriptedDaemon(
            """[{"id":"old-1","role":"user","content":[{"type":"text","text":"Earlier"}]}]""",
            loadExtra = ""","hasOlderMessages":true""",
            errors = mapOf("daemon.get_session_messages" to """{"code":-32601,"message":"Method not found"}"""),
        )
        connections.value = mapOf(MachineId("box") to daemons.connect(uncheckable))
        uncheckable.awaitCalls("daemon.get_session_messages", 1)
        delay(200)

        val reopened = live.open("box", "s1")
        reopened.status.await { it == ChatStatus.Ready }
        assertEquals(FRESH, reopened.takeNextRestored(2_000)?.text)
        val errors = reopened.state.value.items.filterIsInstance<TranscriptItem.Error>().map { it.message }
        assertTrue("expected NOT_VERIFIED notice in reopened chat, got $errors", ChatSessions.NOT_VERIFIED in errors)
    }

    @Test
    fun anUnboundedReplacementDeliveryLookupTimesOutAndRestoresWithNotice(): Unit = runBlocking {
        val held = CountDownLatch(1)
        val dropping = ScriptedDaemon("[]")
        dropping.deferUntil = { method, _ -> held.takeIf { method == "daemon.add_user_message" } }
        val firstConn = daemons.connect(dropping)
        connections.value = mapOf(MachineId("box") to firstConn)
        stored.save(listOf(turn("a1", FirstTurnPhase.Refused("s1", "busy"))))
        val live = ChatSessions(
            scope,
            connections,
            syntheticCredentials,
            broker,
            firstTurns = stored,
            reconcileRetry = 50.milliseconds,
            replacementLookupTimeout = 200.milliseconds,
        )
        val firstChat = live.open("box", "s1")
        firstChat.status.await { it == ChatStatus.Ready }
        firstChat.attachLater({ listOf(PickedFile("notes.txt", "text/plain", 5L) { "hello".toByteArray() }) })
        firstChat.draft.await { it.pending == 0 && it.items.size == 1 }

        assertEquals(Submitted.Sent, firstChat.submit(FRESH))
        dropping.awaitCalls("daemon.add_user_message", 1)
        val lostId = dropping.messageIds().single()
        live.close("box", "s1")
        connections.value = emptyMap()
        firstConn.connection.close()
        held.countDown()

        delay(400)
        val reconnected = ScriptedDaemon("[]")
        connections.value = mapOf(MachineId("box") to daemons.connect(reconnected))
        val reopened = live.open("box", "s1")
        reopened.status.await { it == ChatStatus.Ready }
        val restored = reopened.takeNextRestored(2_000)
        assertEquals(FRESH, restored?.text)
        assertEquals(listOf("notes.txt"), reopened.draft.await { it.pending == 0 && it.items.size == 1 }.items.map { it.name })
        val errors = reopened.state.value.items.filterIsInstance<TranscriptItem.Error>().map { it.message }
        assertTrue("expected NOT_VERIFIED notice after timeout, got $errors", ChatSessions.NOT_VERIFIED in errors)

        assertEquals(Submitted.Sent, reopened.submit(FRESH, retryAttempt = restored?.retry))
        reconnected.awaitCalls("daemon.add_user_message", 1)
        assertEquals("resending unchanged after lookup timeout must reuse messageId", lostId, reconnected.messageIds().single())
    }

    @Test
    fun aReconnectDuringCredentialRefreshStillInitializesAndDeliversFirstPrompt(): Unit = runBlocking {
        val daemon = ScriptedDaemon("[]")
        val first = daemons.connect(daemon, sockets = 2)
        val followed = daemons.follow(scope, "box", first.connection)
        val inRefresh = CountDownLatch(1)
        val releaseRefresh = CountDownLatch(1)
        val firstRefresh = AtomicBoolean(true)
        val pausingCredentials = dev.parthd.android.auth.CredentialSource {
            if (firstRefresh.compareAndSet(true, false)) {
                inRefresh.countDown()
                kotlinx.coroutines.withContext(Dispatchers.IO) { assertTrue(releaseRefresh.await(10, TimeUnit.SECONDS)) }
            }
            Credential.ApiKey("synthetic-key")
        }
        val live = ChatSessions(
            scope,
            followed,
            pausingCredentials,
            broker,
            firstTurns = stored,
            reconcileRetry = 50.milliseconds,
        )

        live.create("box", "/repo", settings = null, firstMessage = PROMPT)
        assertTrue(inRefresh.await(5, TimeUnit.SECONDS))

        checkNotNull(daemon.socket).close(1001, "drop")
        val second = first.connection.readyStretch.await { it != null && it !== first }!!
        followed.await { it[MachineId("box")] === second }

        releaseRefresh.countDown()
        daemon.awaitCalls("daemon.initialize_session", 1)
        daemon.awaitCalls("daemon.add_user_message", 1)
        assertEquals(emptyList<FirstTurn>(), live.turns.await { it.isEmpty() })
    }

    @Test
    fun aReconnectDuringCredentialRefreshBeforeReadyMapUpdatesStillDeliversFirstPrompt(): Unit = runBlocking {
        val daemon = ScriptedDaemon("[]")
        val first = daemons.connect(daemon, sockets = 2)
        val manualConnections = MutableStateFlow(mapOf(MachineId("box") to first))
        val inRefresh = CountDownLatch(1)
        val releaseRefresh = CountDownLatch(1)
        val firstRefresh = AtomicBoolean(true)
        val pausingCredentials = dev.parthd.android.auth.CredentialSource {
            if (firstRefresh.compareAndSet(true, false)) {
                inRefresh.countDown()
                kotlinx.coroutines.withContext(Dispatchers.IO) { assertTrue(releaseRefresh.await(10, TimeUnit.SECONDS)) }
            }
            Credential.ApiKey("synthetic-key")
        }
        val live = ChatSessions(
            scope,
            manualConnections,
            pausingCredentials,
            broker,
            firstTurns = stored,
            reconcileRetry = 50.milliseconds,
        )

        live.create("box", "/repo", settings = null, firstMessage = PROMPT)
        assertTrue(inRefresh.await(5, TimeUnit.SECONDS))

        // Drop socket 1 and wait for the same DaemonConnection to reach Ready (second stretch),
        // deliberately NOT updating manualConnections yet (simulating repository map lag).
        checkNotNull(daemon.socket).close(1001, "drop")
        val second = first.connection.readyStretch.await { it != null && it !== first }!!
        assertEquals(first, manualConnections.value[MachineId("box")])

        releaseRefresh.countDown()
        daemon.awaitCalls("daemon.initialize_session", 1)

        // Now let the repository map catch up so the opened chat can load and deliver the first prompt.
        manualConnections.value = mapOf(MachineId("box") to second)
        daemon.awaitCalls("daemon.add_user_message", 1)
        assertEquals(emptyList<FirstTurn>(), live.turns.await { it.isEmpty() })
    }

    @Test
    fun aDropAndSameConnectionReconnectDuringPollRefreshDoesNotReuseOldStretchOnSecondSocket(): Unit = runBlocking {
        val initLost = CountDownLatch(1)
        val daemon = ScriptedDaemon("[]")
        daemon.deferUntil = { method, _ -> initLost.takeIf { method == "daemon.initialize_session" } }
        val first = daemons.connect(daemon, sockets = 3)
        val followed = daemons.follow(scope, "box", first.connection)

        val refreshCount = AtomicInteger()
        val pollRefreshEntered = CountDownLatch(1)
        val releasePollRefresh = CountDownLatch(1)
        val credentials = dev.parthd.android.auth.CredentialSource {
            when (val n = refreshCount.incrementAndGet()) {
                1 -> Credential.ApiKey("token-init")
                2 -> {
                    pollRefreshEntered.countDown()
                    // Non-cancellable blocking wait simulating synchronous HTTP body read across drop+reconnect.
                    kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) {
                        assertTrue(releasePollRefresh.await(10, TimeUnit.SECONDS))
                    }
                    Credential.ApiKey("token-stretch-1")
                }
                else -> Credential.ApiKey("token-stretch-$n")
            }
        }
        val live = ChatSessions(
            scope,
            followed,
            credentials,
            broker,
            firstTurns = stored,
            reconcileRetry = 50.milliseconds,
        )

        live.create("box", "/repo", settings = null, firstMessage = PROMPT)
        daemon.awaitCalls("daemon.initialize_session", 1)

        // Drop socket 1 to send the turn into Unknown(resume = true) reconciliation on socket 2.
        checkNotNull(daemon.socket).close(1001, "drop-init")
        val second = first.connection.readyStretch.await { it != null && it !== first }!!
        followed.await { it[MachineId("box")] === second }
        assertTrue("poll must enter freshCredential on stretch 2", pollRefreshEntered.await(5, TimeUnit.SECONDS))

        // Drop socket 2 and wait for socket 3 on the SAME DaemonConnection before releasing stretch 2's refresh.
        val socket2 = checkNotNull(daemon.socket)
        socket2.close(1001, "drop-mid-refresh")
        val third = first.connection.readyStretch.await { it != null && it !== second }!!
        followed.await { it[MachineId("box")] === third }

        // Release stretch 2's refresh ("token-stretch-1"): stretch 2 must NOT send load_session on socket 3.
        releasePollRefresh.countDown()
        daemon.awaitCalls("daemon.load_session", 1)
        delay(100)

        val loadTokens = daemon.calls
            .filter { it.first == "daemon.load_session" }
            .mapNotNull { it.second["token"]?.jsonPrimitive?.content }
        assertTrue("expected at least one load_session on stretch 3", loadTokens.isNotEmpty())
        assertTrue(
            "stale stretch-1 bearer must never be sent on socket 3 of the same reconnected DaemonConnection, saw $loadTokens",
            loadTokens.none { it == "token-stretch-1" },
        )
    }

    @Test
    fun aHungLoadSessionEndsWithTimeoutErrorAndRetry(): Unit = runBlocking {
        val holdLoad = CountDownLatch(1)
        val daemon = ScriptedDaemon("[]")
        daemon.deferUntil = { method, _ -> holdLoad.takeIf { method == "daemon.load_session" } }
        connections.value = mapOf(MachineId("box") to daemons.connect(daemon))
        val chat = ChatController(
            "box",
            "s-hung",
            connections,
            syntheticCredentials,
            broker,
            scope,
            loadTimeout = 150.milliseconds,
        )
        compose.setContent { FactoryTheme { ChatScreen(chat, "Hung session", onBack = {}) } }
        try {
            val failed = chat.status.await { it is ChatStatus.Failed } as ChatStatus.Failed
            assertEquals("The machine did not respond in time.", failed.message)
            compose.waitForIdle()
            compose.onNodeWithText("Could not load the session. The machine did not respond in time.").assertIsDisplayed()
            compose.onNodeWithText("Retry").assertIsDisplayed()

            daemon.deferUntil = { _, _ -> null }
            holdLoad.countDown()
            compose.onNodeWithText("Retry").performClick()
            assertEquals(ChatStatus.Ready, chat.status.await { it == ChatStatus.Ready })
        } finally {
            holdLoad.countDown()
            chat.close()
        }
    }

    @Test
    fun afterRestartClearsLiveResumeFlag() {
        val live = turn("a1", FirstTurnPhase.Unknown("s1", created = false, resume = true, error = ChatSessions.START_CHECK_TIMEOUT))
        assertEquals(
            FirstTurnPhase.Unknown("s1", created = false, resume = false, error = null),
            live.afterRestart().phase,
        )
        val plain = turn("a2", FirstTurnPhase.Unknown("s2", created = true, resume = false))
        assertEquals(plain, plain.afterRestart())
    }

    @Test
    fun aHungRecoveryLookupAfterStartCutoffTimesOutAndRetriesSameSessionId(): Unit = runBlocking {
        val holdInit = CountDownLatch(1)
        val dropping = ScriptedDaemon("[]")
        dropping.deferUntil = { method, _ -> holdInit.takeIf { method == "daemon.initialize_session" } }
        val firstConn = daemons.connect(dropping)
        connections.value = mapOf(MachineId("box") to firstConn)
        val live = ChatSessions(
            scope,
            connections,
            syntheticCredentials,
            broker,
            firstTurns = stored,
            reconcileRetry = 30.milliseconds,
            loadTimeout = 150.milliseconds,
        )
        showNewSession(live)

        send(PROMPT)
        dropping.awaitCalls("daemon.initialize_session", 1)
        val asked = dropping.calls.single { it.first == "daemon.initialize_session" }.second.getValue("sessionId").jsonPrimitive.content

        connections.value = emptyMap()
        firstConn.connection.close()
        holdInit.countDown()

        val holdLoad = CountDownLatch(1)
        val reconnected = ScriptedDaemon("[]")
        reconnected.deferUntil = { method, _ -> holdLoad.takeIf { method == "daemon.load_session" } }
        connections.value = mapOf(MachineId("box") to daemons.connect(reconnected))
        try {
            reconnected.awaitCalls("daemon.load_session", 1)
            compose.waitUntil(2_000) {
                compose.onAllNodesWithText("Retry").fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithText("Could not confirm whether the session started. ${ChatSessions.START_CHECK_TIMEOUT}").assertIsDisplayed()
            compose.onNodeWithText("Retry").assertIsDisplayed()
            compose.onNodeWithText("Discard").assertIsDisplayed()
            assertEquals("unverified timeout must not start a fresh session", 0, reconnected.count("daemon.initialize_session"))

            reconnected.deferUntil = { _, _ -> null }
            holdLoad.countDown()
            compose.onNodeWithText("Retry").performClick()
            compose.waitForIdle()

            val opened = withTimeoutOrNull(5_000) { live.created.first { it != null } }
            assertEquals("retry must open the same session id", SessionKey(MachineId("box"), asked), opened)
            reconnected.awaitCalls("daemon.add_user_message", 1)
            assertEquals("retry must not create a second session", 0, reconnected.count("daemon.initialize_session"))
            assertEquals(asked, reconnected.calls.single { it.first == "daemon.add_user_message" }.second.getValue("sessionId").jsonPrimitive.content)
            assertEquals(emptyList<FirstTurn>(), live.turns.await { it.isEmpty() })
        } finally {
            holdLoad.countDown()
        }
    }

    @Test
    fun aStartCutOffDeliversOnReconnectAfterStayingOfflinePastLoadTimeout(): Unit = runBlocking {
        val holdInit = CountDownLatch(1)
        val dropping = ScriptedDaemon("[]")
        dropping.deferUntil = { method, _ -> holdInit.takeIf { method == "daemon.initialize_session" } }
        val firstConn = daemons.connect(dropping)
        connections.value = mapOf(MachineId("box") to firstConn)
        val live = ChatSessions(
            scope,
            connections,
            syntheticCredentials,
            broker,
            firstTurns = stored,
            reconcileRetry = 30.milliseconds,
            loadTimeout = 200.milliseconds,
        )
        showNewSession(live)

        send(PROMPT)
        dropping.awaitCalls("daemon.initialize_session", 1)
        val asked = dropping.calls.single { it.first == "daemon.initialize_session" }.second.getValue("sessionId").jsonPrimitive.content

        connections.value = emptyMap()
        firstConn.connection.close()
        holdInit.countDown()

        val timedOutWhileOffline = withTimeoutOrNull(450) {
            live.turns.first { turns -> (turns.singleOrNull()?.phase as? FirstTurnPhase.Unknown)?.error != null }
        }
        compose.waitForIdle()
        val retryShownWhileOffline = compose.onAllNodesWithText("Retry").fetchSemanticsNodes().isNotEmpty()

        val reconnected = ScriptedDaemon("[]")
        connections.value = mapOf(MachineId("box") to daemons.connect(reconnected))

        val opened = withTimeoutOrNull(5_000) { live.created.first { it != null } }
        assertEquals("reconnecting after staying offline past loadTimeout must open the same session without tapping Retry", SessionKey(MachineId("box"), asked), opened)
        assertNull("staying offline past loadTimeout must not time out the start check", timedOutWhileOffline)
        assertEquals("no Retry button should be needed while offline", false, retryShownWhileOffline)
        reconnected.awaitCalls("daemon.add_user_message", 1)
        assertEquals("reconnecting must not create a second session", 0, reconnected.count("daemon.initialize_session"))
        val sent = reconnected.calls.single { it.first == "daemon.add_user_message" }.second
        assertEquals(asked, sent.getValue("sessionId").jsonPrimitive.content)
        assertEquals(PROMPT, sent.getValue("text").jsonPrimitive.content)
        assertEquals(emptyList<FirstTurn>(), live.turns.await { it.isEmpty() })
    }

    @Test
    fun aStartCutOffLookupThatDropsMidCheckDeliversOnNextReconnectPastLoadTimeout(): Unit = runBlocking {
        val holdInit = CountDownLatch(1)
        val dropping = ScriptedDaemon("[]")
        dropping.deferUntil = { method, _ -> holdInit.takeIf { method == "daemon.initialize_session" } }
        val firstConn = daemons.connect(dropping)
        connections.value = mapOf(MachineId("box") to firstConn)
        val live = ChatSessions(
            scope,
            connections,
            syntheticCredentials,
            broker,
            firstTurns = stored,
            reconcileRetry = 30.milliseconds,
            loadTimeout = 300.milliseconds,
        )

        assertTrue(live.create("box", "/repo", firstMessage = PROMPT))
        dropping.awaitCalls("daemon.initialize_session", 1)
        val asked = dropping.calls.single { it.first == "daemon.initialize_session" }.second.getValue("sessionId").jsonPrimitive.content

        connections.value = emptyMap()
        firstConn.connection.close()
        holdInit.countDown()

        val holdMidCheck = CountDownLatch(1)
        val flaky = ScriptedDaemon("[]")
        flaky.deferUntil = { method, _ -> holdMidCheck.takeIf { method == "daemon.load_session" } }
        val flakyConn = daemons.connect(flaky)
        connections.value = mapOf(MachineId("box") to flakyConn)
        try {
            flaky.awaitCalls("daemon.load_session", 1)
            connections.value = emptyMap()
            flakyConn.connection.close()
            holdMidCheck.countDown()

            val timedOutWhileOffline = withTimeoutOrNull(550) {
                live.turns.first { turns -> (turns.singleOrNull()?.phase as? FirstTurnPhase.Unknown)?.error != null }
            }

            val reconnected = ScriptedDaemon("[]")
            connections.value = mapOf(MachineId("box") to daemons.connect(reconnected))

            val opened = withTimeoutOrNull(5_000) { live.created.first { it != null } }
            assertEquals("a disconnect mid-lookup must pause the deadline and deliver on the next reconnect", SessionKey(MachineId("box"), asked), opened)
            assertNull("disconnecting mid-lookup and staying offline past loadTimeout must not time out", timedOutWhileOffline)
            reconnected.awaitCalls("daemon.add_user_message", 1)
            assertEquals("no second session may be created", 0, reconnected.count("daemon.initialize_session"))
            assertEquals(asked, reconnected.calls.single { it.first == "daemon.add_user_message" }.second.getValue("sessionId").jsonPrimitive.content)
            assertEquals(emptyList<FirstTurn>(), live.turns.await { it.isEmpty() })
        } finally {
            holdMidCheck.countDown()
        }
    }

    @Test
    fun aFlappingSilentDaemonExhaustsConnectedTimeoutAndShowsRetry(): Unit = runBlocking {
        val holdInit = CountDownLatch(1)
        val dropping = ScriptedDaemon("[]")
        dropping.deferUntil = { method, _ -> holdInit.takeIf { method == "daemon.initialize_session" } }
        val firstConn = daemons.connect(dropping)
        connections.value = mapOf(MachineId("box") to firstConn)
        val live = ChatSessions(
            scope,
            connections,
            syntheticCredentials,
            broker,
            firstTurns = stored,
            reconcileRetry = 30.milliseconds,
            loadTimeout = 250.milliseconds,
        )

        assertTrue(live.create("box", "/repo", firstMessage = PROMPT))
        dropping.awaitCalls("daemon.initialize_session", 1)
        val asked = dropping.calls.single { it.first == "daemon.initialize_session" }.second.getValue("sessionId").jsonPrimitive.content

        connections.value = emptyMap()
        firstConn.connection.close()
        holdInit.countDown()

        val holds = mutableListOf<CountDownLatch>()
        try {
            repeat(3) {
                if ((live.turns.value.singleOrNull()?.phase as? FirstTurnPhase.Unknown)?.error != null) return@repeat
                val holdLoad = CountDownLatch(1).also { holds += it }
                val silent = ScriptedDaemon("[]")
                silent.deferUntil = { method, _ -> holdLoad.takeIf { method == "daemon.load_session" } }
                val conn = daemons.connect(silent)
                connections.value = mapOf(MachineId("box") to conn)
                silent.awaitCalls("daemon.load_session", 1)
                withTimeoutOrNull(130) {
                    live.turns.first { turns -> (turns.singleOrNull()?.phase as? FirstTurnPhase.Unknown)?.error != null }
                }
                connections.value = emptyMap()
                conn.connection.close()
                holdLoad.countDown()
            }
            val timedOut = withTimeoutOrNull(500) {
                live.turns.first { turns -> (turns.singleOrNull()?.phase as? FirstTurnPhase.Unknown)?.error != null }
            }
            val phase = timedOut?.singleOrNull()?.phase as? FirstTurnPhase.Unknown
            assertEquals("cumulative connected silence across flapping stretches must settle with START_CHECK_TIMEOUT", ChatSessions.START_CHECK_TIMEOUT, phase?.error)

            val healthy = ScriptedDaemon("[]")
            connections.value = mapOf(MachineId("box") to daemons.connect(healthy))
            assertTrue(live.retryUnknown(timedOut!!.single().attempt))
            val opened = withTimeoutOrNull(5_000) { live.created.first { it != null } }
            assertEquals(SessionKey(MachineId("box"), asked), opened)
            healthy.awaitCalls("daemon.add_user_message", 1)
            assertEquals(0, healthy.count("daemon.initialize_session"))
        } finally {
            holds.forEach(CountDownLatch::countDown)
        }
    }

    @Test
    fun aSameConnectionReconnectMidCheckDeliversOnNextReadyStretch(): Unit = runBlocking {
        val holdInit = CountDownLatch(1)
        val dropping = ScriptedDaemon("[]")
        dropping.deferUntil = { method, _ -> holdInit.takeIf { method == "daemon.initialize_session" } }
        val firstConn = daemons.connect(dropping)
        connections.value = mapOf(MachineId("box") to firstConn)
        val live = ChatSessions(
            scope,
            connections,
            syntheticCredentials,
            broker,
            firstTurns = stored,
            reconcileRetry = 30.milliseconds,
            loadTimeout = 300.milliseconds,
        )

        assertTrue(live.create("box", "/repo", firstMessage = PROMPT))
        dropping.awaitCalls("daemon.initialize_session", 1)
        val asked = dropping.calls.single { it.first == "daemon.initialize_session" }.second.getValue("sessionId").jsonPrimitive.content

        connections.value = emptyMap()
        firstConn.connection.close()
        holdInit.countDown()

        val holdFirstLoad = CountDownLatch(1)
        val sameDaemon = ScriptedDaemon("[]")
        sameDaemon.deferUntil = { method, _ -> holdFirstLoad.takeIf { method == "daemon.load_session" } }
        val firstStretch = daemons.connect(sameDaemon, sockets = 2)
        connections.value = mapOf(MachineId("box") to firstStretch)
        try {
            sameDaemon.awaitCalls("daemon.load_session", 1)
            sameDaemon.deferUntil = { _, _ -> null }
            sameDaemon.socket?.close(1011, "drop")
            holdFirstLoad.countDown()
            val secondStretch = firstStretch.connection.readyStretch.await { it != null && it !== firstStretch }!!
            connections.value = mapOf(MachineId("box") to secondStretch)

            val opened = withTimeoutOrNull(5_000) { live.created.first { it != null } }
            assertEquals("same connection reconnecting to a new readyStretch must deliver without a tap", SessionKey(MachineId("box"), asked), opened)
            sameDaemon.awaitCalls("daemon.add_user_message", 1)
            assertEquals("no second session may be created", 0, sameDaemon.count("daemon.initialize_session"))
            assertEquals(asked, sameDaemon.calls.single { it.first == "daemon.add_user_message" }.second.getValue("sessionId").jsonPrimitive.content)
            assertEquals(emptyList<FirstTurn>(), live.turns.await { it.isEmpty() })
        } finally {
            holdFirstLoad.countDown()
        }
    }

    @Test
    fun discardingAnOfflineStartCutoffCancelsWaitingReconcile(): Unit = runBlocking {
        val holdInit = CountDownLatch(1)
        val dropping = ScriptedDaemon("[]")
        dropping.deferUntil = { method, _ -> holdInit.takeIf { method == "daemon.initialize_session" } }
        val firstConn = daemons.connect(dropping)
        connections.value = mapOf(MachineId("box") to firstConn)
        val sessionScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val live = ChatSessions(
                sessionScope,
                connections,
                syntheticCredentials,
                broker,
                firstTurns = stored,
                reconcileRetry = 30.milliseconds,
                loadTimeout = 300.milliseconds,
            )

            assertTrue(live.create("box", "/repo", firstMessage = PROMPT))
            dropping.awaitCalls("daemon.initialize_session", 1)
            connections.value = emptyMap()
            firstConn.connection.close()
            holdInit.countDown()

            val unknown = live.turns.await { turns -> turns.singleOrNull()?.phase is FirstTurnPhase.Unknown }.single()
            assertTrue(live.discardTurn(unknown.attempt))

            val stillWaiting = withTimeoutOrNull(1_000) {
                while (sessionScope.coroutineContext.job.children.flatMap { it.children }.any { it.isActive }) {
                    delay(10)
                }
                false
            } ?: true
            assertEquals("discarding an offline Unknown turn must cancel its waiting reconcile job", false, stillWaiting)
        } finally {
            sessionScope.cancel()
        }
    }

    @Test
    fun aDisconnectDuringRetryBackoffPausesConnectedBudgetAndDeliversOnReconnect(): Unit = runBlocking {
        val holdInit = CountDownLatch(1)
        val dropping = ScriptedDaemon("[]")
        dropping.deferUntil = { method, _ -> holdInit.takeIf { method == "daemon.initialize_session" } }
        val firstConn = daemons.connect(dropping)
        connections.value = mapOf(MachineId("box") to firstConn)
        val live = ChatSessions(
            scope,
            connections,
            syntheticCredentials,
            broker,
            firstTurns = stored,
            reconcileRetry = 500.milliseconds,
            loadTimeout = 250.milliseconds,
        )

        assertTrue(live.create("box", "/repo", firstMessage = PROMPT))
        dropping.awaitCalls("daemon.initialize_session", 1)
        val asked = dropping.calls.single { it.first == "daemon.initialize_session" }.second.getValue("sessionId").jsonPrimitive.content

        connections.value = emptyMap()
        firstConn.connection.close()
        holdInit.countDown()

        val failing = ScriptedDaemon("[]", errors = mapOf("daemon.load_session" to """{"code":-32603,"message":"Busy"}"""))
        val flakyConn = daemons.connect(failing)
        connections.value = mapOf(MachineId("box") to flakyConn)
        failing.awaitCalls("daemon.load_session", 1)
        delay(30)
        connections.value = emptyMap()
        flakyConn.connection.close()

        val timedOutWhileOffline = withTimeoutOrNull(450) {
            live.turns.first { turns -> (turns.singleOrNull()?.phase as? FirstTurnPhase.Unknown)?.error != null }
        }

        val reconnected = ScriptedDaemon("[]")
        connections.value = mapOf(MachineId("box") to daemons.connect(reconnected))

        val opened = withTimeoutOrNull(5_000) { live.created.first { it != null } }
        assertEquals("disconnecting during retry backoff must pause the budget and deliver on reconnect", SessionKey(MachineId("box"), asked), opened)
        assertNull("offline time after disconnecting during retry backoff must not exhaust the connected budget", timedOutWhileOffline)
        reconnected.awaitCalls("daemon.add_user_message", 1)
        assertEquals("no second session may be created", 0, reconnected.count("daemon.initialize_session"))
        assertEquals(asked, reconnected.calls.single { it.first == "daemon.add_user_message" }.second.getValue("sessionId").jsonPrimitive.content)
        assertEquals(emptyList<FirstTurn>(), live.turns.await { it.isEmpty() })
    }

    @Test
    fun aDropDuringUninterruptibleRefreshCleanupDoesNotSpendConnectedBudget(): Unit = runBlocking {
        val holdInit = CountDownLatch(1)
        val dropping = ScriptedDaemon("[]")
        dropping.deferUntil = { method, _ -> holdInit.takeIf { method == "daemon.initialize_session" } }
        val firstConn = daemons.connect(dropping)
        connections.value = mapOf(MachineId("box") to firstConn)

        val refreshCount = AtomicInteger()
        val pollRefreshEntered = CountDownLatch(1)
        val releasePollRefresh = CountDownLatch(1)
        val credentials = dev.parthd.android.auth.CredentialSource {
            when (refreshCount.incrementAndGet()) {
                1 -> Credential.ApiKey("token-init")
                2 -> {
                    kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) {
                        pollRefreshEntered.countDown()
                        assertTrue(releasePollRefresh.await(10, TimeUnit.SECONDS))
                    }
                    Credential.ApiKey("token-stretch-2")
                }
                else -> Credential.ApiKey("token-reconnected")
            }
        }
        val live = ChatSessions(
            scope,
            connections,
            credentials,
            broker,
            firstTurns = stored,
            reconcileRetry = 30.milliseconds,
            loadTimeout = 1.seconds,
        )

        try {
            assertTrue(live.create("box", "/repo", firstMessage = PROMPT))
            dropping.awaitCalls("daemon.initialize_session", 1)
            val asked = dropping.calls.single { it.first == "daemon.initialize_session" }.second.getValue("sessionId").jsonPrimitive.content

            connections.value = emptyMap()
            firstConn.connection.close()
            holdInit.countDown()

            val stretch2Time = object : AbstractLongTimeSource(DurationUnit.MILLISECONDS) {
                @Volatile var nowMs: Long = 0L
                override fun read(): Long = nowMs
            }
            val droppedDuringRefresh = ScriptedDaemon("[]")
            val secondConn = daemons.connect(droppedDuringRefresh, timeSource = stretch2Time)
            connections.value = mapOf(MachineId("box") to secondConn)
            assertTrue("poll must enter freshCredential on stretch 2", pollRefreshEntered.await(5, TimeUnit.SECONDS))

            connections.value = emptyMap()
            secondConn.connection.close()
            secondConn.connection.state.await { it == ConnectionState.Idle }
            stretch2Time.nowMs += 2_000L
            delay(1_150)
            releasePollRefresh.countDown()

            val timedOutWhileOffline = withTimeoutOrNull(250) {
                live.turns.first { turns -> (turns.singleOrNull()?.phase as? FirstTurnPhase.Unknown)?.error != null }
            }
            assertNull("offline time spent in refresh cancellation cleanup must not time out the start check", timedOutWhileOffline)

            val reconnected = ScriptedDaemon("[]")
            connections.value = mapOf(MachineId("box") to daemons.connect(reconnected))

            val opened = withTimeoutOrNull(5_000) { live.created.first { it != null } }
            assertEquals("reconnecting after refresh cleanup on a dropped stretch must open the original session without tapping Retry", SessionKey(MachineId("box"), asked), opened)
            reconnected.awaitCalls("daemon.add_user_message", 1)
            assertEquals("reconnecting must not create a second session", 0, reconnected.count("daemon.initialize_session"))
            val sent = reconnected.calls.single { it.first == "daemon.add_user_message" }.second
            assertEquals(asked, sent.getValue("sessionId").jsonPrimitive.content)
            assertEquals(PROMPT, sent.getValue("text").jsonPrimitive.content)
            assertEquals(emptyList<FirstTurn>(), live.turns.await { it.isEmpty() })
        } finally {
            holdInit.countDown()
            releasePollRefresh.countDown()
        }
    }

    @Test
    fun aPostAddUnknownTurnTimesOutUnderPersistentLoadErrorsAndRetriesInChatScreenWithoutDuplicating(): Unit = runBlocking {
        val holdAdd = CountDownLatch(1)
        val dropping = ScriptedDaemon("[]")
        dropping.deferUntil = { method, _ -> holdAdd.takeIf { method == "daemon.add_user_message" } }
        val firstConn = daemons.connect(dropping)
        connections.value = mapOf(MachineId("box") to firstConn)
        val live = ChatSessions(
            scope,
            connections,
            syntheticCredentials,
            broker,
            firstTurns = stored,
            reconcileRetry = 30.milliseconds,
            loadTimeout = 150.milliseconds,
        )
        try {
            assertTrue(live.create("box", "/repo", firstMessage = PROMPT))
            dropping.awaitCalls("daemon.add_user_message", 1)
            val addParams = dropping.calls.single { it.first == "daemon.add_user_message" }.second
            val sessionId = addParams.getValue("sessionId").jsonPrimitive.content
            val attempt = addParams.getValue("messageId").jsonPrimitive.content

            connections.value = emptyMap()
            firstConn.connection.close()
            holdAdd.countDown()

            val enteredUnknown = live.turns.await { turns ->
                val phase = turns.singleOrNull()?.phase as? FirstTurnPhase.Unknown
                phase != null && !phase.resume && phase.created && phase.error == null
            }.single()
            assertEquals(attempt, enteredUnknown.attempt)

            val failing = ScriptedDaemon("[]", errors = mapOf("daemon.load_session" to """{"code":-32603,"message":"Busy"}"""))
            val failingConn = daemons.connect(failing)
            connections.value = mapOf(MachineId("box") to failingConn)
            failing.awaitCalls("daemon.load_session", 1)

            val timedOut = withTimeoutOrNull(2_000) {
                live.turns.first { turns -> (turns.singleOrNull()?.phase as? FirstTurnPhase.Unknown)?.error != null }
            }
            val phase = timedOut?.singleOrNull()?.phase as? FirstTurnPhase.Unknown
            assertEquals(
                "post-add Unknown turn must time out after connected loadTimeout under persistent load_session errors",
                FirstTurnPhase.Unknown(sessionId, created = true, resume = false, error = ChatSessions.START_CHECK_TIMEOUT),
                phase,
            )
            assertEquals(0, failing.count("daemon.initialize_session"))
            assertEquals(0, failing.count("daemon.add_user_message"))

            val deliveredTranscript = """[{"id":"$attempt","role":"user","content":[{"type":"text","text":"$PROMPT"}]}]"""
            val recovered = ScriptedDaemon(deliveredTranscript)
            connections.value = mapOf(MachineId("box") to daemons.connect(recovered))
            val chat = live.open("box", sessionId)
            JLatexMathAndroid.init(ApplicationProvider.getApplicationContext())
            compose.setContent { FactoryTheme { ChatScreen(chat, null, onBack = {}) } }
            chat.status.await { it == ChatStatus.Ready }
            val expectedError = "Could not confirm whether your previous message was sent. ${ChatSessions.START_CHECK_TIMEOUT}"
            compose.waitUntil(2_000) {
                compose.onAllNodesWithText(expectedError).fetchSemanticsNodes().isNotEmpty() &&
                    compose.onAllNodesWithText("Retry").fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithText(expectedError).assertIsDisplayed()
            compose.onNodeWithText("Retry").assertIsDisplayed()
            compose.onNodeWithText("Discard").assertIsDisplayed()

            compose.onNodeWithText("Retry").performClick()
            compose.waitForIdle()

            assertEquals(emptyList<FirstTurn>(), live.turns.await { it.isEmpty() })
            assertEquals("retrying timed-out post-add Unknown must not create a new session", 0, recovered.count("daemon.initialize_session"))
            assertEquals("retrying timed-out post-add Unknown must not resend the message", 0, recovered.count("daemon.add_user_message"))
            live.close("box", sessionId)
        } finally {
            holdAdd.countDown()
        }
    }

    @Test
    fun aPostAddUnknownRetryOnNotFoundSettlesToRefusedWithoutAutoResending(): Unit = runBlocking {
        stored.save(listOf(turn("a1", FirstTurnPhase.Unknown("s1", created = true, resume = false))))
        val failing = ScriptedDaemon("[]", errors = mapOf("daemon.load_session" to """{"code":-32603,"message":"Busy"}"""))
        connections.value = mapOf(MachineId("box") to daemons.connect(failing))
        val live = ChatSessions(
            scope,
            connections,
            syntheticCredentials,
            broker,
            firstTurns = stored,
            reconcileRetry = 30.milliseconds,
            loadTimeout = 150.milliseconds,
        )
        showNewSession(live)
        failing.awaitCalls("daemon.load_session", 1)

        val timedOut = withTimeoutOrNull(2_000) {
            live.turns.first { turns -> (turns.singleOrNull()?.phase as? FirstTurnPhase.Unknown)?.error != null }
        }
        assertEquals(
            FirstTurnPhase.Unknown("s1", created = true, resume = false, error = ChatSessions.START_CHECK_TIMEOUT),
            timedOut?.singleOrNull()?.phase,
        )
        compose.waitUntil(2_000) {
            compose.onAllNodesWithText("Retry").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText("Could not confirm whether your previous message was sent. ${ChatSessions.START_CHECK_TIMEOUT}").assertIsDisplayed()
        compose.onNodeWithText("Retry").assertIsDisplayed()
        compose.onNodeWithText("Discard").assertIsDisplayed()

        val empty = ScriptedDaemon("[]")
        connections.value = mapOf(MachineId("box") to daemons.connect(empty))
        compose.onNodeWithText("Retry").performClick()
        compose.waitForIdle()

        val settled = live.turns.await { turns -> turns.singleOrNull()?.phase is FirstTurnPhase.Refused }.single()
        assertEquals(FirstTurnPhase.Refused("s1", ChatSessions.NOT_SENT), settled.phase)
        assertEquals(0, empty.count("daemon.initialize_session"))
        assertEquals(0, empty.count("daemon.add_user_message"))
    }

    @Test
    fun aPostAddUnknownOfflineTimeDoesNotSpendConnectedBudget(): Unit = runBlocking {
        stored.save(listOf(turn("a1", FirstTurnPhase.Unknown("s1", created = true, resume = false))))
        val failing = ScriptedDaemon("[]", errors = mapOf("daemon.load_session" to """{"code":-32603,"message":"Busy"}"""))
        val flakyConn = daemons.connect(failing)
        connections.value = mapOf(MachineId("box") to flakyConn)
        val live = ChatSessions(
            scope,
            connections,
            syntheticCredentials,
            broker,
            firstTurns = stored,
            reconcileRetry = 500.milliseconds,
            loadTimeout = 250.milliseconds,
        )
        failing.awaitCalls("daemon.load_session", 1)
        delay(30)
        connections.value = emptyMap()
        flakyConn.connection.close()

        val timedOutWhileOffline = withTimeoutOrNull(450) {
            live.turns.first { turns -> (turns.singleOrNull()?.phase as? FirstTurnPhase.Unknown)?.error != null }
        }
        assertNull("offline time must not spend the post-add check budget", timedOutWhileOffline)

        val deliveredTranscript = """[{"id":"a1","role":"user","content":[{"type":"text","text":"$PROMPT"}]}]"""
        val recovered = ScriptedDaemon(deliveredTranscript)
        connections.value = mapOf(MachineId("box") to daemons.connect(recovered))
        assertEquals(emptyList<FirstTurn>(), live.turns.await { it.isEmpty() })
        assertEquals(0, recovered.count("daemon.initialize_session"))
        assertEquals(0, recovered.count("daemon.add_user_message"))
    }

    @Test
    fun unansweredRetryWithAttachmentRestoresAttachmentAfterPostAddReconcileTimeout(): Unit = runBlocking {
        val dropOnAdd = ScriptedDaemon("[]")
        val holdAdd = CountDownLatch(1)
        dropOnAdd.deferUntil = { method, _ -> holdAdd.takeIf { method == "daemon.add_user_message" } }
        val firstConn = daemons.connect(dropOnAdd)
        connections.value = mapOf(MachineId("box") to firstConn)
        stored.save(listOf(turn("a1", FirstTurnPhase.Refused("s1", "busy"))))

        val live = ChatSessions(
            scope,
            connections,
            syntheticCredentials,
            broker,
            firstTurns = stored,
            reconcileRetry = 30.milliseconds,
            loadTimeout = 150.milliseconds,
        )
        val chat = live.open("box", "s1")
        chat.status.await { it == ChatStatus.Ready }
        chat.attachLater({ listOf(PickedFile("notes.txt", "text/plain", 5L) { "hello".toByteArray() }) })
        chat.draft.await { it.pending == 0 && it.items.size == 1 }

        assertEquals(Submitted.Sent, chat.submit(PROMPT, firstTurnAttempt = "a1"))
        dropOnAdd.awaitCalls("daemon.add_user_message", 1)

        // Drop the socket so add_user_message is unanswered, then let post-add reconciliation time out.
        firstConn.connection.close()
        holdAdd.countDown()
        val failingLoad = ScriptedDaemon("[]", errors = mapOf("daemon.load_session" to """{"code":-32603,"message":"Busy"}"""))
        val failingConn = daemons.connect(failingLoad)
        connections.value = mapOf(MachineId("box") to failingConn)

        val timedOut = live.turns.await { turns ->
            (turns.singleOrNull()?.phase as? FirstTurnPhase.Unknown)?.error != null
        }.single()
        assertEquals(
            FirstTurnPhase.Unknown("s1", created = true, resume = false, error = ChatSessions.START_CHECK_TIMEOUT),
            timedOut.phase,
        )
        assertTrue("attachment stays held until reconciliation confirms NotFound", chat.draft.value.items.isEmpty())

        val healthy = ScriptedDaemon("[]")
        connections.value = mapOf(MachineId("box") to daemons.connect(healthy))
        failingConn.connection.close()

        live.retryUnknown("a1")
        val settled = live.turns.await { turns -> turns.singleOrNull()?.phase is FirstTurnPhase.Refused }.single()
        assertEquals(FirstTurnPhase.Refused("s1", ChatSessions.NOT_SENT), settled.phase)
        val restored = withTimeoutOrNull(2_000) { chat.draft.first { it.items.size == 1 } }
        assertEquals(
            "attachment must return to composer after post-add timeout and Retry -> NotFound",
            listOf("notes.txt"),
            restored?.items?.map { it.name },
        )
        assertEquals(0, healthy.count("daemon.add_user_message"))
    }

    @Test
    fun aReconnectLoadOverlappingReplacementTimeoutPreservesUnverifiedNotice(): Unit = runBlocking {
        val heldSend = CountDownLatch(1)
        val dropping = ScriptedDaemon("[]")
        dropping.deferUntil = { method, _ -> heldSend.takeIf { method == "daemon.add_user_message" } }
        val firstConn = daemons.connect(dropping)
        connections.value = mapOf(MachineId("box") to firstConn)
        stored.save(listOf(turn("a1", FirstTurnPhase.Refused("s1", "busy"))))
        val live = ChatSessions(
            scope,
            connections,
            syntheticCredentials,
            broker,
            firstTurns = stored,
            reconcileRetry = 20.milliseconds,
            replacementLookupTimeout = 150.milliseconds,
        )
        val openChat = live.open("box", "s1")
        openChat.status.await { it == ChatStatus.Ready }

        assertEquals(Submitted.Sent, openChat.submit(FRESH))
        dropping.awaitCalls("daemon.add_user_message", 1)
        val lostId = dropping.messageIds().single()
        connections.value = emptyMap()
        firstConn.connection.close()
        heldSend.countDown()

        val holdReconnectLoad = CountDownLatch(1)
        val reconnected = ScriptedDaemon("[]")
        reconnected.deferUntil = { method, _ -> holdReconnectLoad.takeIf { method == "daemon.load_session" } }
        connections.value = mapOf(MachineId("box") to daemons.connect(reconnected))
        try {
            reconnected.awaitCalls("daemon.load_session", 1)
            assertEquals(FRESH, openChat.takeNextRestored(2_000)?.text)
            reconnected.deferUntil = { _, _ -> null }
            holdReconnectLoad.countDown()
            openChat.status.await { it == ChatStatus.Ready }
            val openErrors = openChat.state.await { state ->
                state.items.filterIsInstance<TranscriptItem.Error>().any { it.key == "error/$lostId" }
            }.items.filterIsInstance<TranscriptItem.Error>()
            assertEquals(listOf("error/$lostId" to ChatSessions.NOT_VERIFIED), openErrors.map { it.key to it.message })

            val history = (1..400).joinToString(",", prefix = "[", postfix = "]") { idx ->
                """{"id":"h-$idx","role":"user","content":[{"type":"text","text":"History $idx"}]}"""
            }
            repeat(15) { round ->
                val loadReached = CountDownLatch(1)
                val racing = ScriptedDaemon(history)
                racing.answerFor = { method, _ ->
                    if (method == "daemon.load_session") loadReached.countDown()
                    null
                }
                val written = ConcurrentLinkedQueue<String>()
                val writer = launch(Dispatchers.Default) {
                    loadReached.await(5, TimeUnit.SECONDS)
                    var seq = 0
                    while (openChat.status.value != ChatStatus.Ready && seq < 300) {
                        val id = "once-$round-${seq++}"
                        openChat.noteUnverified(id, ChatSessions.NOT_VERIFIED)
                        written += "error/$id"
                    }
                }
                connections.value = mapOf(MachineId("box") to daemons.connect(racing))
                openChat.status.await { it == ChatStatus.Loading }
                openChat.status.await { it == ChatStatus.Ready }
                writer.join()
                val after = withTimeoutOrNull(500) {
                    openChat.state.first { state ->
                        state.items.any { it.key == "h-400" } &&
                            written.all { key -> state.items.any { it.key == key } }
                    }
                } ?: openChat.state.value
                val present = after.items.filterIsInstance<TranscriptItem.Error>().mapTo(mutableSetOf()) { it.key }
                val missing = written.filter { it !in present }
                assertEquals("round $round: reconnect attach erased notices published during load", emptyList<String>(), missing)
            }
        } finally {
            holdReconnectLoad.countDown()
            live.close("box", "s1")
        }
    }

    @Test
    fun initializeSessionMarksMissingFolderOnlyForConfirmedDirectoryNotFound(): Unit = runBlocking {
        val spawnDaemon = ScriptedDaemon(
            "[]",
            errors = mapOf("daemon.initialize_session" to """{"code":-32603,"message":"spawn droid ENOENT"}"""),
        )
        connections.value = mapOf(MachineId("box") to daemons.connect(spawnDaemon))
        val live = sessions()

        assertTrue(live.create("box", "/srv/custom-app", firstMessage = PROMPT))
        val spawnFailed = live.turns.await { turns -> turns.singleOrNull()?.phase is FirstTurnPhase.Failed }.single()
        val spawnPhase = spawnFailed.phase as FirstTurnPhase.Failed
        assertEquals("spawn droid ENOENT", spawnPhase.reason)
        assertEquals(false, spawnPhase.missingFolder)
        assertTrue(live.discardTurn(spawnFailed.attempt))

        val invalidParamsSpawn = ScriptedDaemon(
            "[]",
            errors = mapOf("daemon.initialize_session" to """{"code":-32602,"message":"spawn droid ENOENT"}"""),
        )
        connections.value = mapOf(MachineId("box") to daemons.connect(invalidParamsSpawn))
        assertTrue(live.create("box", "/srv/custom-app", firstMessage = PROMPT))
        val invalidSpawnFailed = live.turns.await { turns -> turns.singleOrNull()?.phase is FirstTurnPhase.Failed }.single()
        assertEquals(false, (invalidSpawnFailed.phase as FirstTurnPhase.Failed).missingFolder)
        assertTrue(live.discardTurn(invalidSpawnFailed.attempt))

        val missingDirDaemon = ScriptedDaemon(
            "[]",
            errors = mapOf("daemon.initialize_session" to """{"code":-32602,"message":"Directory not found"}"""),
        )
        connections.value = mapOf(MachineId("box") to daemons.connect(missingDirDaemon))
        assertTrue(live.create("box", "/gone", firstMessage = PROMPT))
        val missingFailed = live.turns.await { turns -> turns.singleOrNull()?.phase is FirstTurnPhase.Failed }.single()
        val missingPhase = missingFailed.phase as FirstTurnPhase.Failed
        assertEquals("/gone is not on this machine. Choose another folder.", missingPhase.reason)
        assertEquals(true, missingPhase.missingFolder)

        val encoded = FirstTurnStore.json.encodeToString(FirstTurnStore.serializer, listOf(missingFailed))
        val decoded = FirstTurnStore.json.decodeFromString(FirstTurnStore.serializer, encoded).single()
        assertEquals(true, (decoded.phase as FirstTurnPhase.Failed).missingFolder)
    }

    private fun ScriptedDaemon.messageIds() =
        calls.filter { it.first == "daemon.add_user_message" }.map { it.second.getValue("messageId").jsonPrimitive.content }

    private fun clearAndType(text: String) {
        compose.onAllNodes(hasSetTextAction())[0].performTextClearance()
        compose.onAllNodes(hasSetTextAction())[0].performTextInput(text)
    }

    /** As a keyboard that publishes only the final text, so the composer is never seen empty. */
    private fun replaceInOneEdit(text: String) {
        compose.onAllNodes(hasSetTextAction())[0].performTextReplacement(text)
    }

    /** New session over [sessions]. A [held] list stands in for the app's, so a test decides when the screen sees each change; Discard still refreshes it. */
    private fun showNewSession(
        sessions: ChatSessions,
        held: MutableStateFlow<List<FirstTurn>>? = null,
    ) {
        compose.setContent {
            val turns by (held ?: sessions.turns).collectAsState()
            FactoryTheme {
                NewSessionScreen(
                    machines = listOf(box),
                    folders = { it.machine.repoDirs },
                    defaults = { defaults },
                    onLoadDefaults = {},
                    turn = turns.onNewSession(),
                    onStart = { m, cwd, s, msg, r -> sessions.create(m.value, cwd, s, msg, r) },
                    turns = turns,
                    onDiscardTurn = { attempt -> sessions.discardTurn(attempt).also { held?.value = sessions.turns.value } },
                    onRetryUnknown = { attempt -> sessions.retryUnknown(attempt).also { held?.value = sessions.turns.value } },
                )
            }
        }
    }

    /** Drags a mouse over the whole of [text], past its end, then presses Ctrl+C, and reads the clipboard. */
    private fun copyAll(text: String): String? {
        val node = compose.onNodeWithText(text)
        node.performMouseInput {
            moveTo(topLeft + Offset(1f, 1f))
            press()
            moveTo(bottomRight + Offset(40f, 40f))
            release()
        }
        node.performKeyInput { withKeyDown(Key.CtrlLeft) { pressKey(Key.C) } }
        compose.waitForIdle()
        val clipboard = ApplicationProvider.getApplicationContext<Context>().getSystemService(ClipboardManager::class.java)
        return clipboard.primaryClip?.getItemAt(0)?.text?.toString()
    }

    private fun ScriptedDaemon.sentTexts() =
        calls.filter { it.first == "daemon.add_user_message" }.map { it.second.getValue("text").jsonPrimitive.content }

    private fun fakeJwt(sub: String, jti: String): String {
        val enc = Base64.getUrlEncoder().withoutPadding()
        val header = enc.encodeToString("""{"alg":"none"}""".toByteArray())
        val payload = enc.encodeToString("""{"sub":"$sub","jti":"$jti"}""".toByteArray())
        return "$header.$payload."
    }

    private fun commitControlledContext(allowCommit: AtomicBoolean): Context =
        dev.parthd.android.RealisticPrefsContext(ApplicationProvider.getApplicationContext(), allowCommit)

    private companion object {
        const val PROMPT = "Fix the login race"
        const val NOT_CONNECTED = "The machine is not connected."
        const val OLDER = "Older prompt on a machine that was away"
        const val NEWER = "Newer prompt that failed to start"
        const val FRESH = "Summarize the harbor repository"
        const val REFUSED = "Earlier refused prompt"
        const val ORDINARY = "Run the harbor tests"
        val LONG_UNKNOWN = "Audit the harbor sync job. ".repeat(12).trim()
        val LONG_FAILED = "Rename the lantern build flags. ".repeat(12).trim()
    }
}
