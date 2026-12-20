package dev.parthd.android.chat.terminal

import dev.parthd.android.MachineId

import android.os.Looper
import com.termux.terminal.RemoteIO
import com.termux.terminal.TerminalEmulator
import com.termux.terminal.TerminalSession
import dev.parthd.android.chat.ApprovalsBroker
import dev.parthd.android.chat.ChatController
import dev.parthd.android.chat.DaemonHarness
import dev.parthd.android.chat.SESSION
import dev.parthd.android.chat.ScriptedDaemon
import dev.parthd.android.chat.syntheticCredentials
import dev.parthd.protocol.ConnectionState
import dev.parthd.protocol.ReadyStretch
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** The Terminal tab's controller against a scripted daemon, with Termux's emulator on the main looper. */
@RunWith(RobolectricTestRunner::class)
class TerminalControllerTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val daemons = DaemonHarness(ApprovalsBroker())

    @After
    fun tearDown() {
        scope.cancel()
        daemons.close()
    }

    @Test
    fun aNewTerminalStartsAtTheViewSizeAndShowsTheDaemonsOutput() {
        val daemon = ScriptedDaemon("[]", answers = mapOf(LIST to """{"terminals":[]}""", CREATE to """{"success":true}"""))
        val (terminals, _) = open(daemon)
        terminals.create()
        val tab = terminals.state.value.tabs.single()
        tab.session.updateSize(80, 24, 10, 20)

        val create = awaitCall(daemon, CREATE)
        assertEquals(tab.id, create.string("terminalId"))
        assertEquals("80", create.string("cols"))
        assertEquals("24", create.string("rows"))

        // The frames droid 0.235.0 sent for `echo hi` (live-session.jsonl).
        daemon.notify(data(tab.id, "echo hi\\r\\n"))
        daemon.notify(data(tab.id, "[parthd@cachyos repo]$ echo hi\\r\\nhi\\r\\n[parthd@cachyos repo]$ "))
        awaitScreen(tab.session.emulator) { it.startsWith("echo hi\n[parthd@cachyos repo]$ echo hi\nhi\n[parthd@cachyos repo]$") }
    }

    @Test
    fun keystrokesGoOutInOrderAndACharacterSplitAcrossWritesArrivesWhole() {
        val daemon = ScriptedDaemon("[]", answers = mapOf(LIST to """{"terminals":[]}""", CREATE to """{"success":true}""", WRITE to """{"success":true}"""))
        val (terminals, _) = open(daemon)
        terminals.create()
        val session = terminals.state.value.tabs.single().session
        session.updateSize(80, 24, 10, 20)
        awaitCall(daemon, CREATE)

        val e = "é".toByteArray(Charsets.UTF_8)
        session.write("ls\r")
        session.write(e, 0, 1)
        session.write(e, 1, 1)
        session.write("\u0003")
        // 3-byte characters past the writer's 4 KiB pieces, so a piece ends inside one.
        val paste = "€".repeat(5_000)
        session.write(paste)

        val deadline = System.nanoTime() + 5_000_000_000
        while (writes(daemon).joinToString("") != "ls\ré\u0003$paste") {
            check(System.nanoTime() < deadline) { "writes were ${writes(daemon)}" }
            Thread.sleep(10)
        }
        assertFalse(writes(daemon).any { '\uFFFD' in it })
    }

    @Test
    fun keysTypedWhileAWriteIsOutReachTheMachineTogetherInTheNextWrite() {
        val daemon = ScriptedDaemon("[]", answers = mapOf(LIST to """{"terminals":[]}""", CREATE to """{"success":true}""", WRITE to """{"success":true}"""))
        val answer = CountDownLatch(1)
        val first = AtomicBoolean(true)
        daemon.deferUntil = { method, _ -> answer.takeIf { method == WRITE && first.getAndSet(false) } }
        val (terminals, _) = open(daemon)
        terminals.create()
        val session = terminals.state.value.tabs.single().session
        session.updateSize(80, 24, 10, 20)
        awaitCall(daemon, CREATE)

        // Each key goes to the controller on its own, as the writer thread hands over keys typed apart.
        val remote = session.remote()
        remote.write("l")
        awaitCall(daemon, WRITE)
        "s -la\r".forEach { remote.write(it.toString()) }
        answer.countDown()

        val deadline = System.nanoTime() + 5_000_000_000
        while (writes(daemon).joinToString("") != "ls -la\r") {
            check(System.nanoTime() < deadline) { "writes were ${writes(daemon)}" }
            Thread.sleep(10)
        }
        assertEquals(listOf("l", "s -la\r"), writes(daemon))
    }

    @Test
    fun aPasteQueuedWhileAWriteIsOutGoesInBoundedPiecesInOrder() {
        val daemon = ScriptedDaemon("[]", answers = mapOf(LIST to """{"terminals":[]}""", CREATE to """{"success":true}""", WRITE to """{"success":true}"""))
        val answer = CountDownLatch(1)
        val first = AtomicBoolean(true)
        daemon.deferUntil = { method, _ -> answer.takeIf { method == WRITE && first.getAndSet(false) } }
        val (terminals, _) = open(daemon)
        terminals.create()
        val session = terminals.state.value.tabs.single().session
        session.updateSize(80, 24, 10, 20)
        awaitCall(daemon, CREATE)

        val remote = session.remote()
        remote.write("l")
        awaitCall(daemon, WRITE)
        // In the writer thread's 4 KiB pieces.
        val paste = (0 until 2_000).joinToString("") { "%05d".format(it) }
        paste.chunked(4096).forEach { remote.write(it) }
        answer.countDown()

        val deadline = System.nanoTime() + 5_000_000_000
        while (writes(daemon).joinToString("") != "l$paste") {
            check(System.nanoTime() < deadline) { "writes were ${writes(daemon).map { it.length }}" }
            Thread.sleep(10)
        }
        assertEquals(listOf(1, 4096, 4096, 1808), writes(daemon).map { it.length })
    }

    @Test
    fun aTerminalThatExitsShowsAsExited() {
        val daemon = ScriptedDaemon("[]", answers = mapOf(LIST to """{"terminals":[]}""", CREATE to """{"success":true}"""))
        val (terminals, _) = open(daemon)
        terminals.create()
        val tab = terminals.state.value.tabs.single()
        tab.session.updateSize(80, 24, 10, 20)
        awaitCall(daemon, CREATE)

        daemon.notify("""{"type":"daemon.terminal_exit","terminalId":"${tab.id}","exitCode":0}""")
        runBlocking { terminals.state.awaitValue { it.tabs.single().exited } }
        awaitScreen(tab.session.emulator) { "[Process completed]" in it }
        assertFalse(tab.session.isRunning)
    }

    @Test
    fun aTerminalThatExitsLeavesNoWorkRunning() {
        val owned = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val daemon = ScriptedDaemon("[]", answers = mapOf(LIST to """{"terminals":[]}""", CREATE to """{"success":true}"""))
            val connection = runBlocking { daemons.connect(daemon) }
            val current = MutableStateFlow<ReadyStretch?>(connection)
            val terminals = TerminalController(SESSION, current, current, owned)
            terminals.show()
            runBlocking { terminals.state.awaitValue { !it.loading } }
            val idle = owned.coroutineContext.job.children.count()
            terminals.create()
            val tab = terminals.state.value.tabs.single()
            tab.session.updateSize(80, 24, 10, 20)
            awaitCall(daemon, CREATE)

            daemon.notify("""{"type":"daemon.terminal_exit","terminalId":"${tab.id}","exitCode":0}""")
            runBlocking { terminals.state.awaitValue { it.tabs.single().exited } }
            val deadline = System.nanoTime() + 2_000_000_000
            while (owned.coroutineContext.job.children.count() != idle) {
                check(System.nanoTime() < deadline) { "${owned.coroutineContext.job.children.count() - idle} jobs still run after the exit" }
                Thread.sleep(10)
            }
        } finally {
            owned.cancel()
        }
    }

    @Test
    fun aRefusedCreateSaysWhyAndEnds() {
        val daemon = ScriptedDaemon("[]", answers = mapOf(LIST to """{"terminals":[]}""", CREATE to """{"success":false,"error":"No PTY left"}"""))
        val (terminals, _) = open(daemon)
        terminals.create()
        val tab = terminals.state.value.tabs.single()
        tab.session.updateSize(80, 24, 10, 20)

        runBlocking { terminals.state.awaitValue { it.tabs.single().exited } }
        awaitScreen(tab.session.emulator) { "[No PTY left]" in it }
    }

    @Test
    fun terminalsAlreadyRunningOpenAsTabsAndDrawTheDaemonsScreen() {
        val daemon = ScriptedDaemon("[]", answers = mapOf(LIST to listed("t-desk", "desktop prompt$ ")))
        val (terminals, _) = open(daemon)
        val tab = runBlocking { terminals.state.awaitValue { it.tabs.isNotEmpty() } }.tabs.single()
        assertEquals("t-desk", tab.id)
        assertEquals(1, tab.number)

        tab.session.updateSize(80, 24, 10, 20)
        awaitScreen(tab.session.emulator) { it == "desktop prompt$" }
        val resize = awaitCall(daemon, RESIZE)
        assertEquals("t-desk", resize.string("terminalId"))
    }

    @Test
    fun afterAReconnectARunningTerminalIsRedrawnAndAMissingOneEnds() {
        val first = ScriptedDaemon("[]", answers = mapOf(LIST to """{"terminals":[]}""", CREATE to """{"success":true}"""))
        val (terminals, ready) = open(first)
        terminals.create()
        terminals.create()
        val (kept, gone) = terminals.state.value.tabs
        kept.session.updateSize(80, 24, 10, 20)
        gone.session.updateSize(80, 24, 10, 20)
        val deadline = System.nanoTime() + 5_000_000_000
        while (first.calls.count { it.first == CREATE } < 2) {
            check(System.nanoTime() < deadline) { "both terminals were not created" }
            Thread.sleep(10)
        }
        first.notify(data(kept.id, "output from before the drop"))
        awaitScreen(kept.session.emulator) { "output from before the drop" in it }

        val second = ScriptedDaemon("[]", answers = mapOf(LIST to listed(kept.id, "the daemon's copy$ ")))
        ready.value = runBlocking { daemons.connect(second) }

        awaitScreen(kept.session.emulator) { it == "the daemon's copy$" }
        runBlocking { terminals.state.awaitValue { state -> state.tabs.first { it.id == gone.id }.exited } }
        assertFalse(terminals.state.value.tabs.first { it.id == kept.id }.exited)
    }

    @Test
    fun aClosedTerminalStaysClosedWhenItsOutputTrailsTheClose() {
        val daemon = ScriptedDaemon("[]", answers = mapOf(LIST to """{"terminals":[]}""", CREATE to """{"success":true}"""))
        val (terminals, _) = open(daemon)
        terminals.create()
        val tab = terminals.state.value.tabs.single()
        tab.session.updateSize(80, 24, 10, 20)
        awaitCall(daemon, CREATE)

        terminals.close(tab.id)
        assertEquals(tab.id, awaitCall(daemon, CLOSE).string("terminalId"))
        daemon.notify(data(tab.id, "exit\\r\\n"))
        daemon.notify("""{"type":"daemon.terminal_data","terminalId":"another","data":"x"}""")
        val withNew = runBlocking { terminals.state.awaitValue { it.tabs.isNotEmpty() } }
        assertEquals(listOf("another"), withNew.tabs.map { it.id })
    }

    @Test
    fun aTabClosedWhileItsCreateIsInFlightClosesThePtyOnceItExists() {
        val created = CountDownLatch(1)
        val daemon = ScriptedDaemon("[]", answers = mapOf(LIST to """{"terminals":[]}""", CREATE to """{"success":true}"""))
        daemon.deferUntil = { method, _ -> created.takeIf { method == CREATE } }
        val (terminals, _) = open(daemon)
        terminals.create()
        val tab = terminals.state.value.tabs.single()
        tab.session.updateSize(80, 24, 10, 20)
        awaitCall(daemon, CREATE)

        terminals.close(tab.id)
        Thread.sleep(200)
        assertTrue(daemon.calls.none { it.first == CLOSE })
        created.countDown()
        assertEquals(tab.id, awaitCall(daemon, CLOSE).string("terminalId"))
        Thread.sleep(200)
        assertEquals(1, daemon.calls.count { it.first == CLOSE })
        assertTrue(daemon.calls.none { it.first == RESIZE })
    }

    @Test
    fun aTabClosedBeforeReadinessCancelsImmediatelyWithoutCreatingAPty() {
        val owned = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val daemon = ScriptedDaemon("[]", answers = mapOf(LIST to """{"terminals":[]}""", CREATE to """{"success":true}"""))
            val connection = runBlocking { daemons.connect(daemon) }
            val ready = MutableStateFlow<ReadyStretch?>(null)
            val terminals = TerminalController(SESSION, MutableStateFlow(connection), ready, owned)
            terminals.show()
            val idle = owned.coroutineContext.job.children.count()

            terminals.create()
            val tab = terminals.state.value.tabs.single()
            tab.session.updateSize(80, 24, 10, 20)
            val startedDeadline = System.nanoTime() + 5_000_000_000
            while (owned.coroutineContext.job.children.count() <= idle) {
                check(System.nanoTime() < startedDeadline) { "tab start job never launched while waiting for readiness" }
                Thread.sleep(10)
            }

            terminals.close(tab.id)
            val cancelDeadline = System.nanoTime() + 5_000_000_000
            while (owned.coroutineContext.job.children.count() != idle) {
                check(System.nanoTime() < cancelDeadline) { "waiting tab job did not cancel immediately on close" }
                Thread.sleep(10)
            }

            ready.value = connection
            runBlocking { terminals.state.awaitValue { !it.loading } }
            assertTrue(daemon.calls.none { it.first == CREATE })
            assertTrue(daemon.calls.none { it.first == CLOSE })
        } finally {
            owned.cancel()
        }
    }

    @Test
    fun aTabClosedMidCreateStillClosesRemotePtyAfterLeavingChat() {
        val createdDirect = CountDownLatch(1)
        val daemonDirect = ScriptedDaemon(
            "[]",
            answers = mapOf(LIST to """{"terminals":[]}""", CREATE to """{"success":true}""", CLOSE to """{"success":true}"""),
        )
        daemonDirect.deferUntil = { method, _ -> createdDirect.takeIf { method == CREATE } }
        val owned = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val connection = runBlocking { daemons.connect(daemonDirect) }
            val current = MutableStateFlow<ReadyStretch?>(connection)
            val terminals = TerminalController(SESSION, current, current, owned)
            terminals.show()
            runBlocking { terminals.state.awaitValue { !it.loading } }
            terminals.create()
            val tab = terminals.state.value.tabs.single()
            tab.session.updateSize(80, 24, 10, 20)
            awaitCall(daemonDirect, CREATE)

            terminals.close(tab.id)
            owned.cancel()
            assertTrue(daemonDirect.calls.none { it.first == CLOSE })

            createdDirect.countDown()
            assertEquals(tab.id, awaitCall(daemonDirect, CLOSE).string("terminalId"))
            assertTrue(daemonDirect.calls.none { it.first == RESIZE })
        } finally {
            owned.cancel()
        }

        val createdChat = CountDownLatch(1)
        val daemonChat = ScriptedDaemon(
            "[]",
            answers = mapOf(LIST to """{"terminals":[]}""", CREATE to """{"success":true}""", CLOSE to """{"success":true}"""),
        )
        daemonChat.deferUntil = { method, _ -> createdChat.takeIf { method == CREATE } }
        val connectionChat = runBlocking { daemons.connect(daemonChat) }
        val chat = ChatController("box", SESSION, MutableStateFlow(mapOf(MachineId("box") to connectionChat)), syntheticCredentials, ApprovalsBroker(), scope)
        chat.terminals.show()
        runBlocking { chat.terminals.state.awaitValue { !it.loading } }
        chat.terminals.create()
        val chatTab = chat.terminals.state.value.tabs.single()
        chatTab.session.updateSize(80, 24, 10, 20)
        awaitCall(daemonChat, CREATE)

        chat.terminals.close(chatTab.id)
        chat.close()
        assertTrue(daemonChat.calls.none { it.first == CLOSE })

        createdChat.countDown()
        assertEquals(chatTab.id, awaitCall(daemonChat, CLOSE).string("terminalId"))
        assertTrue(daemonChat.calls.none { it.first == RESIZE })
    }

    @Test
    fun aRefusedListStopsTheSpinnerAndSaysWhy() {
        val daemon = ScriptedDaemon("[]", failing = setOf(LIST))
        val connection = runBlocking { daemons.connect(daemon) }
        val terminals = TerminalController(SESSION, MutableStateFlow(connection), MutableStateFlow(connection), scope)
        terminals.show()
        val state = runBlocking { terminals.state.awaitValue { !it.loading } }
        assertEquals("$LIST refused", state.error)
    }

    @Test
    fun anotherSessionsTerminalFramesReachNoTab() {
        val daemon = ScriptedDaemon("[]", answers = mapOf(LIST to """{"terminals":[]}""", CREATE to """{"success":true}"""))
        val (terminals, _) = open(daemon)
        terminals.create()
        val tab = terminals.state.value.tabs.single()
        tab.session.updateSize(80, 24, 10, 20)
        awaitCall(daemon, CREATE)

        fun foreign(notification: String) = checkNotNull(daemon.socket).send(
            """{"jsonrpc":"2.0","type":"notification","method":"daemon.session_notification","params":{"sessionId":"other","notification":$notification}}""",
        )
        foreign(data(tab.id, "from another session"))
        foreign(data("t-other", "x"))
        foreign("""{"type":"daemon.terminal_exit","terminalId":"${tab.id}","exitCode":0}""")
        daemon.notify(data(tab.id, "mine"))
        awaitScreen(tab.session.emulator) { "mine" in it }
        assertFalse("from another session" in tab.session.emulator!!.screen.transcriptText)
        assertEquals(listOf(tab.id), terminals.state.value.tabs.map { it.id })
        assertFalse(terminals.state.value.tabs.single().exited)
    }

    @Test
    fun closingAnExitedTabAsksTheDaemonNothing() {
        val daemon = ScriptedDaemon("[]", answers = mapOf(LIST to """{"terminals":[]}""", CREATE to """{"success":true}"""))
        val (terminals, _) = open(daemon)
        terminals.create()
        val tab = terminals.state.value.tabs.single()
        tab.session.updateSize(80, 24, 10, 20)
        awaitCall(daemon, CREATE)
        daemon.notify("""{"type":"daemon.terminal_exit","terminalId":"${tab.id}","exitCode":0}""")
        runBlocking { terminals.state.awaitValue { it.tabs.single().exited } }

        terminals.close(tab.id)
        assertEquals(emptyList<TerminalTab>(), terminals.state.value.tabs)
        Thread.sleep(200)
        assertTrue(daemon.calls.none { it.first == CLOSE })
    }

    @Test
    fun anExistingTerminalKeepsAResizeMadeWhileItsScreenLoads() {
        val fetch = CountDownLatch(1)
        val daemon = ScriptedDaemon("[]", answers = mapOf(LIST to listed("t-desk", "desktop prompt$ ")))
        val (terminals, _) = open(daemon)
        val tab = runBlocking { terminals.state.awaitValue { it.tabs.isNotEmpty() } }.tabs.single()
        daemon.deferUntil = { method, _ -> fetch.takeIf { method == LIST } }

        tab.session.updateSize(80, 24, 10, 20)
        Thread.sleep(200)
        tab.session.updateSize(40, 30, 10, 20)
        fetch.countDown()
        awaitScreen(tab.session.emulator) { it == "desktop prompt$" }
        Thread.sleep(300)
        val last = daemon.calls.last { it.first == RESIZE }.second
        assertEquals("40", last.string("cols"))
        assertEquals("30", last.string("rows"))
    }

    @Test
    fun anExistingTerminalWhoseScreenFailsToLoadStaysOpenAndLoadsItOnTheNextConnection() {
        val first = ScriptedDaemon("[]", answers = mapOf(LIST to listed("t-desk", "desktop prompt$ ")))
        val (terminals, ready) = open(first)
        val tab = runBlocking { terminals.state.awaitValue { it.tabs.isNotEmpty() } }.tabs.single()
        first.failing = setOf(LIST)

        tab.session.updateSize(80, 24, 10, 20)
        val deadline = System.nanoTime() + 5_000_000_000
        while (first.calls.count { it.first == LIST } < 2) {
            check(System.nanoTime() < deadline) { "the screen was not fetched" }
            Thread.sleep(10)
        }
        Thread.sleep(200)
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(terminals.state.value.tabs.single().exited)

        val second = ScriptedDaemon("[]", answers = mapOf(LIST to listed("t-desk", "the daemon's copy$ ")))
        ready.value = runBlocking { daemons.connect(second) }
        awaitScreen(tab.session.emulator) { it == "the daemon's copy$" }
        assertFalse(terminals.state.value.tabs.single().exited)
    }

    @Test
    fun outputSentAfterTheReconnectListShowsOnTopOfTheRedraw() {
        val first = ScriptedDaemon("[]", answers = mapOf(LIST to """{"terminals":[]}""", CREATE to """{"success":true}"""))
        val (terminals, connections, ready) = openApart(first)
        terminals.create()
        val tab = terminals.state.value.tabs.single()
        tab.session.updateSize(80, 24, 10, 20)
        awaitCall(first, CREATE)

        val second = ScriptedDaemon("[]", answers = mapOf(LIST to listed(tab.id, "snapshot$ ")))
        second.afterAnswer = { method -> if (method == LIST) repeat(40) { second.notify(data(tab.id, "\\r\\nafter $it")) } }
        reconnect(connections, ready, second)

        awaitScreen(tab.session.emulator) { "after 39" in it }
        val screen = tab.session.emulator!!.screen.transcriptText.trim()
        assertTrue(screen, screen.startsWith("snapshot$"))
        assertTrue(screen, (0 until 40).all { "after $it\n" in "$screen\n" })
    }

    @Test
    fun aTerminalClosedWhileOfflineIsClosedOnTheMachineAtTheReconnect() {
        val first = ScriptedDaemon("[]", answers = mapOf(LIST to """{"terminals":[]}""", CREATE to """{"success":true}"""))
        val (terminals, connections, ready) = openApart(first)
        terminals.create()
        val tab = terminals.state.value.tabs.single()
        tab.session.updateSize(80, 24, 10, 20)
        awaitCall(first, CREATE)

        ready.value = null
        runBlocking { terminals.state.awaitValue { it.offline } }
        // The socket is gone, so the close never reaches the machine.
        first.failing = setOf(CLOSE)
        terminals.close(tab.id)
        awaitCall(first, CLOSE)

        val second = ScriptedDaemon("[]", answers = mapOf(LIST to listed(tab.id, "$ ")))
        reconnect(connections, ready, second)
        assertEquals(tab.id, awaitCall(second, CLOSE).string("terminalId"))
        assertEquals(emptyList<TerminalTab>(), terminals.state.value.tabs)
    }

    @Test
    fun closingARunningTabEndsItsSessionOnThePhone() {
        val daemon = ScriptedDaemon("[]", answers = mapOf(LIST to """{"terminals":[]}""", CREATE to """{"success":true}"""))
        val (terminals, _) = open(daemon)
        terminals.create()
        val tab = terminals.state.value.tabs.single()
        tab.session.updateSize(80, 24, 10, 20)
        awaitCall(daemon, CREATE)

        terminals.close(tab.id)
        awaitCall(daemon, CLOSE)
        val deadline = System.nanoTime() + 5_000_000_000
        while (tab.session.isRunning) {
            check(System.nanoTime() < deadline) { "the closed tab's session still runs, and its writer thread with it" }
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
    }

    @Test
    fun anExistingTerminalWhoseScreenIsOver64KiBDrawsAllOfIt() {
        val screen = (1..3_000).joinToString("\\r\\n") { "line $it of a long scrollback" }
        val daemon = ScriptedDaemon("[]", answers = mapOf(LIST to listed("t-big", screen)))
        val (terminals, _) = open(daemon)
        val tab = runBlocking { terminals.state.awaitValue { it.tabs.isNotEmpty() } }.tabs.single()

        tab.session.updateSize(80, 24, 10, 20)
        awaitScreen(tab.session.emulator) { it.endsWith("line 3000 of a long scrollback") }
        daemon.notify(data(tab.id, "\\r\\nafter$ "))
        awaitScreen(tab.session.emulator) { it.endsWith("after$") }
    }

    @Test
    fun leavingTheChatEndsItsTerminalsOnThePhoneAndLeavesThemOnTheMachine() {
        val owned = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val daemon = ScriptedDaemon("[]", answers = mapOf(LIST to """{"terminals":[]}""", CREATE to """{"success":true}"""))
        val connection = runBlocking { daemons.connect(daemon) }
        val current = MutableStateFlow<ReadyStretch?>(connection)
        val terminals = TerminalController(SESSION, current, current, owned)
        terminals.show()
        runBlocking { terminals.state.awaitValue { !it.loading } }
        terminals.create()
        val tab = terminals.state.value.tabs.single()
        tab.session.updateSize(80, 24, 10, 20)
        awaitCall(daemon, CREATE)

        owned.cancel()
        val deadline = System.nanoTime() + 5_000_000_000
        while (tab.session.isRunning) {
            check(System.nanoTime() < deadline) { "the left chat's terminal session still runs, and its writer thread with it" }
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
        assertTrue(daemon.calls.none { it.first == CLOSE })
    }

    @Test
    fun stopDetachOrCancelledScopeBeforeStartStillClosesTheSinkWhenStartRuns() {
        fun awaitSessionStopped(session: TerminalSession, label: String) {
            val deadline = System.nanoTime() + 5_000_000_000
            while (session.isRunning) {
                check(System.nanoTime() < deadline) { "$label: session stayed running after start()" }
                shadowOf(Looper.getMainLooper()).idle()
                Thread.sleep(10)
            }
        }

        // Case 1: close() (stop()) runs before the view lays out and calls start(sink).
        val daemon1 = ScriptedDaemon("[]", answers = mapOf(LIST to """{"terminals":[]}""", CREATE to """{"success":true}"""))
        val (terminals1, _) = open(daemon1)
        terminals1.create()
        val closedTab = terminals1.state.value.tabs.single()
        terminals1.close(closedTab.id)
        closedTab.session.updateSize(80, 24, 10, 20)
        awaitSessionStopped(closedTab.session, "stop before start")
        assertTrue(daemon1.calls.none { it.first == CREATE })

        // Case 2: chat scope cancels (detach()) before the view lays out and calls start(sink).
        val owned = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val daemon2 = ScriptedDaemon("[]", answers = mapOf(LIST to """{"terminals":[]}""", CREATE to """{"success":true}"""))
        val conn2 = runBlocking { daemons.connect(daemon2) }
        val current2 = MutableStateFlow<ReadyStretch?>(conn2)
        val terminals2 = TerminalController(SESSION, current2, current2, owned)
        terminals2.show()
        runBlocking { terminals2.state.awaitValue { !it.loading } }
        terminals2.create()
        val detachedTab = terminals2.state.value.tabs.single()
        owned.cancel()
        detachedTab.session.updateSize(80, 24, 10, 20)
        awaitSessionStopped(detachedTab.session, "detach before start")
        assertTrue(daemon2.calls.none { it.first == CREATE })

        // Case 3: TerminalController is constructed on an already-cancelled scope.
        val cancelled = CoroutineScope(SupervisorJob() + Dispatchers.Default).apply { cancel() }
        val daemon3 = ScriptedDaemon("[]", answers = mapOf(LIST to """{"terminals":[]}""", CREATE to """{"success":true}"""))
        val conn3 = runBlocking { daemons.connect(daemon3) }
        val current3 = MutableStateFlow<ReadyStretch?>(conn3)
        val terminals3 = TerminalController(SESSION, current3, current3, cancelled)
        terminals3.create()
        val cancelledTab = terminals3.state.value.tabs.single()
        cancelledTab.session.updateSize(80, 24, 10, 20)
        awaitSessionStopped(cancelledTab.session, "already-cancelled scope before start")
        assertTrue(daemon3.calls.none { it.first == CREATE })
    }

    @Test
    fun theListWaitsUntilTheConnectionsEventsAreReadSoItsAnswerIsNotHeldBack() {
        val daemon = ScriptedDaemon("[]", answers = mapOf(LIST to """{"terminals":[]}"""))
        val connection = runBlocking { daemons.connect(daemon) }
        val connections = MutableStateFlow<ReadyStretch?>(null)
        val terminals = TerminalController(SESSION, connections, MutableStateFlow(connection), scope)
        terminals.show()
        Thread.sleep(300)

        connections.value = connection
        val started = System.nanoTime()
        runBlocking { terminals.state.awaitValue { !it.loading } }
        val ms = (System.nanoTime() - started) / 1_000_000
        assertTrue("the tab loaded ${ms}ms after the events were read", ms < 1_000)
    }

    @Test
    fun aChatsTerminalStartsInTheSessionsFolder() {
        val daemon = ScriptedDaemon(
            "[]",
            loadExtra = ""","cwd":"/work/repo"""",
            answers = mapOf(LIST to """{"terminals":[]}""", CREATE to """{"success":true}"""),
        )
        val connection = runBlocking { daemons.connect(daemon) }
        val chat = ChatController("box", SESSION, MutableStateFlow(mapOf(MachineId("box") to connection)), syntheticCredentials, ApprovalsBroker(), scope)
        val terminals = chat.terminals
        terminals.show()
        runBlocking { terminals.state.awaitValue { !it.loading } }
        terminals.create()
        terminals.state.value.tabs.single().session.updateSize(80, 24, 10, 20)

        assertEquals("/work/repo", awaitCall(daemon, CREATE).string("cwd"))
    }

    @Test
    fun createTerminalUsesAuthoritativeCwdSynchronouslyEvenWhenFolderFlowIsDelayed() {
        val daemon = ScriptedDaemon("[]", answers = mapOf(LIST to """{"terminals":[]}""", CREATE to """{"success":true}"""))
        val connection = runBlocking { daemons.connect(daemon) }
        val ready = MutableStateFlow<ReadyStretch?>(null)
        val currentCwd = AtomicReference<String?>(null)
        val folderGate = CompletableDeferred<Unit>()
        val delayedFolder = flow {
            folderGate.await()
            emit(currentCwd.get())
        }
        val terminals = TerminalController(
            SESSION,
            MutableStateFlow(connection),
            ready,
            scope,
            folder = delayedFolder,
            currentFolder = { currentCwd.get() },
        )
        terminals.show()
        terminals.create()
        val tab = terminals.state.value.tabs.single()
        tab.session.updateSize(80, 24, 10, 20)

        // Session loads its authoritative cwd and becomes ready while the reactive folder collector is still delayed.
        currentCwd.set("/work/authoritative-repo")
        ready.value = connection

        val create = awaitCall(daemon, CREATE)
        assertEquals("/work/authoritative-repo", create["cwd"]?.jsonPrimitive?.content)
        assertEquals("/work/authoritative-repo", terminals.state.value.cwd)

        // Later reactive emissions from folder still update the header live.
        currentCwd.set("/work/updated-repo")
        folderGate.complete(Unit)
        runBlocking { terminals.state.awaitValue { it.cwd == "/work/updated-repo" } }
    }

    @Test
    fun aTerminalCreatedWhileTheSessionLoadsStartsOnceItHasLoaded() {
        val daemon = ScriptedDaemon("[]", answers = mapOf(LIST to """{"terminals":[]}""", CREATE to """{"success":true}"""))
        val connection = runBlocking { daemons.connect(daemon) }
        val ready = MutableStateFlow<ReadyStretch?>(null)
        val terminals = TerminalController(SESSION, MutableStateFlow(connection), ready, scope)
        terminals.show()
        terminals.create()
        val tab = terminals.state.value.tabs.single()
        tab.session.updateSize(80, 24, 10, 20)
        Thread.sleep(300)
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(terminals.state.value.tabs.single().exited)
        assertTrue(daemon.calls.none { it.first == CREATE })

        ready.value = connection
        assertEquals(tab.id, awaitCall(daemon, CREATE).string("terminalId"))
        daemon.notify(data(tab.id, "prompt$ "))
        awaitScreen(tab.session.emulator) { it == "prompt$" }
        assertFalse(terminals.state.value.tabs.single().exited)
    }

    @Test
    fun aTerminalCreatedWhileTheListIsOutIsNotTakenForGone() {
        val listAnswered = CountDownLatch(1)
        val daemon = ScriptedDaemon("[]", answers = mapOf(LIST to """{"terminals":[]}""", CREATE to """{"success":true}"""))
        daemon.deferUntil = { method, _ -> listAnswered.takeIf { method == LIST } }
        val connection = runBlocking { daemons.connect(daemon) }
        val ready = MutableStateFlow<ReadyStretch?>(null)
        val terminals = TerminalController(SESSION, MutableStateFlow(connection), ready, scope)
        terminals.show()
        terminals.create()
        val tab = terminals.state.value.tabs.single()
        tab.session.updateSize(80, 24, 10, 20)

        ready.value = connection
        awaitCall(daemon, CREATE)
        Thread.sleep(200)
        listAnswered.countDown()
        runBlocking { terminals.state.awaitValue { !it.loading } }
        Thread.sleep(200)
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(terminals.state.value.tabs.single().exited)
    }

    @Test
    fun nothingIsAskedOfTheDaemonUntilTheTabOpens() {
        val daemon = ScriptedDaemon("[]", answers = mapOf(LIST to """{"terminals":[]}"""))
        val connection = runBlocking { daemons.connect(daemon) }
        val terminals = TerminalController(SESSION, MutableStateFlow(connection), MutableStateFlow(connection), scope)
        Thread.sleep(300)
        assertTrue(daemon.calls.none { it.first.contains("terminal") })

        terminals.show()
        awaitCall(daemon, LIST)
    }

    @Test
    fun aSocketThatDropsAndComesBackRedrawsARunningTerminalFromTheDaemonsCopy() {
        val daemon = ScriptedDaemon("[]", answers = mapOf(LIST to """{"terminals":[]}""", CREATE to """{"success":true}"""))
        val stretch = runBlocking { daemons.connect(daemon, sockets = 2) }
        // As in MachinesRepository, each ready stretch enters the map and leaves while its socket is down.
        val connections = daemons.follow(scope, "box", stretch.connection)
        val terminals = ChatController("box", SESSION, connections, syntheticCredentials, ApprovalsBroker(), scope).terminals
        terminals.show()
        runBlocking { terminals.state.awaitValue { !it.loading } }
        terminals.create()
        val tab = terminals.state.value.tabs.single()
        tab.session.updateSize(80, 24, 10, 20)
        awaitCall(daemon, CREATE)
        daemon.notify(data(tab.id, "before the drop$ "))
        awaitScreen(tab.session.emulator) { it == "before the drop$" }

        daemon.answers = mapOf(LIST to listed(tab.id, "the daemon's copy$ "))
        checkNotNull(daemon.socket).close(1001, null)
        runBlocking { terminals.state.awaitValue { it.offline } }

        awaitScreen(tab.session.emulator) { it == "the daemon's copy$" }
        assertFalse(terminals.state.value.offline)
        assertFalse(terminals.state.value.tabs.single().exited)
    }

    @Test
    fun aReconnectTheConnectionListNeverShowedMissingStillRedrawsARunningTerminal() {
        val daemon = ScriptedDaemon("[]", answers = mapOf(LIST to """{"terminals":[]}""", CREATE to """{"success":true}"""))
        val first = runBlocking { daemons.connect(daemon, sockets = 2) }
        val connections = MutableStateFlow(mapOf(MachineId("box") to first))
        val terminals = ChatController("box", SESSION, connections, syntheticCredentials, ApprovalsBroker(), scope).terminals
        terminals.show()
        runBlocking { terminals.state.awaitValue { !it.loading } }
        terminals.create()
        val tab = terminals.state.value.tabs.single()
        tab.session.updateSize(80, 24, 10, 20)
        awaitCall(daemon, CREATE)
        daemon.notify(data(tab.id, "before the drop$ "))
        awaitScreen(tab.session.emulator) { it == "before the drop$" }

        daemon.answers = mapOf(LIST to listed(tab.id, "the daemon's copy$ "))
        checkNotNull(daemon.socket).close(1001, null)
        // A collector that stalls through the whole drop never sees emptyMap(), only the new ReadyStretch.
        val second = runBlocking { first.connection.readyStretch.awaitValue { it != null && it !== first } }!!
        connections.value = mapOf(MachineId("box") to second)

        awaitScreen(tab.session.emulator) { it == "the daemon's copy$" }
        assertFalse(terminals.state.value.tabs.single().exited)
    }

    @Test
    fun anExistingTerminalWhoseScreenFailsToLoadLoadsItWhenTheSameConnectionComesBack() {
        val daemon = ScriptedDaemon("[]", answers = mapOf(LIST to listed("t-desk", "desktop prompt$ ")))
        val (terminals, ready) = open(daemon)
        val connection = ready.value
        val tab = runBlocking { terminals.state.awaitValue { it.tabs.isNotEmpty() } }.tabs.single()
        daemon.failing = setOf(LIST)
        tab.session.updateSize(80, 24, 10, 20)
        val deadline = System.nanoTime() + 5_000_000_000
        while (daemon.calls.count { it.first == LIST } < 2) {
            check(System.nanoTime() < deadline) { "the screen was not fetched" }
            Thread.sleep(10)
        }

        ready.value = null
        runBlocking { terminals.state.awaitValue { it.offline } }
        daemon.failing = emptySet()
        daemon.answers = mapOf(LIST to listed("t-desk", "the daemon's copy$ "), WRITE to """{"success":true}""")
        ready.value = connection

        awaitScreen(tab.session.emulator) { it == "the daemon's copy$" }
        assertFalse(terminals.state.value.tabs.single().exited)
        // Keys go out only once the terminal's own start has its screen.
        tab.session.write("x")
        assertEquals("x", awaitCall(daemon, WRITE).string("data"))
    }

    @Test
    fun aTerminalCreatedWhileOfflineStartsOnceTheSessionIsBack() {
        val daemon = ScriptedDaemon("[]", answers = mapOf(LIST to """{"terminals":[]}""", CREATE to """{"success":true}"""))
        val (terminals, ready) = open(daemon)
        val connection = ready.value
        ready.value = null
        runBlocking { terminals.state.awaitValue { it.offline } }

        terminals.create()
        val tab = terminals.state.value.tabs.single()
        tab.session.updateSize(80, 24, 10, 20)
        Thread.sleep(300)
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(terminals.state.value.tabs.single().exited)
        assertTrue(daemon.calls.none { it.first == CREATE })

        ready.value = connection
        assertEquals(tab.id, awaitCall(daemon, CREATE).string("terminalId"))
        Thread.sleep(200)
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(terminals.state.value.tabs.single().exited)
    }

    @Test
    fun aResizeMadeWhileOfflineReachesTheMachineOnceTheSessionIsBack() {
        val daemon = ScriptedDaemon("[]", answers = mapOf(LIST to """{"terminals":[]}""", CREATE to """{"success":true}"""))
        val (terminals, ready) = open(daemon)
        val connection = ready.value
        terminals.create()
        val tab = terminals.state.value.tabs.single()
        tab.session.updateSize(80, 24, 10, 20)
        awaitCall(daemon, CREATE)

        ready.value = null
        runBlocking { terminals.state.awaitValue { it.offline } }
        // The socket is gone, so the resize never reaches the machine.
        daemon.failing = setOf(RESIZE)
        tab.session.updateSize(100, 30, 10, 20)
        Thread.sleep(300)

        daemon.failing = emptySet()
        daemon.answers = daemon.answers + (LIST to listed(tab.id, "$ "))
        val whileOffline = daemon.calls.size
        ready.value = connection
        val deadline = System.nanoTime() + 5_000_000_000
        while (true) {
            val resize = daemon.calls.drop(whileOffline).lastOrNull { it.first == RESIZE }?.second
            if (resize != null) {
                assertEquals("100", resize.string("cols"))
                assertEquals("30", resize.string("rows"))
                break
            }
            check(System.nanoTime() < deadline) { "the size was not sent once back; calls were ${daemon.calls.map { it.first }}" }
            Thread.sleep(10)
        }
    }

    @Test
    fun aSessionLoadRetriedOnTheSameSocketKeepsTheScreen() {
        val daemon = ScriptedDaemon("[]", answers = mapOf(LIST to """{"terminals":[]}""", CREATE to """{"success":true}"""))
        val (terminals, _, ready) = openApart(daemon)
        val connection = ready.value
        terminals.create()
        val tab = terminals.state.value.tabs.single()
        tab.session.updateSize(80, 24, 10, 20)
        awaitCall(daemon, CREATE)
        daemon.notify(data(tab.id, "before the retry$ "))
        awaitScreen(tab.session.emulator) { it == "before the retry$" }

        // A load that failed, then Retry: the chat leaves Ready and comes back on a socket that never dropped.
        ready.value = null
        runBlocking { terminals.state.awaitValue { it.offline } }
        daemon.answers = daemon.answers + (LIST to listed(tab.id, "the daemon's copy$ "))
        val lists = daemon.calls.count { it.first == LIST }
        ready.value = connection
        val deadline = System.nanoTime() + 5_000_000_000
        while (daemon.calls.count { it.first == LIST } == lists) {
            check(System.nanoTime() < deadline) { "the terminals were not listed again" }
            Thread.sleep(10)
        }
        Thread.sleep(300)
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals("before the retry$", tab.session.emulator?.screen?.transcriptText?.trim())
        assertFalse(terminals.state.value.offline)
    }

    @Test
    fun aSocketThatDropsWhileTheSessionLoadIsRetriedRedrawsOnItsReturn() {
        val daemon = ScriptedDaemon("[]", answers = mapOf(LIST to """{"terminals":[]}""", CREATE to """{"success":true}"""))
        val (terminals, connections, ready) = openApart(daemon)
        val connection = ready.value
        terminals.create()
        val tab = terminals.state.value.tabs.single()
        tab.session.updateSize(80, 24, 10, 20)
        awaitCall(daemon, CREATE)
        daemon.notify(data(tab.id, "before the load failed$ "))
        awaitScreen(tab.session.emulator) { it == "before the load failed$" }

        // The load fails, so the chat leaves Ready on a socket that is still up. Then the socket drops too.
        ready.value = null
        runBlocking { terminals.state.awaitValue { it.offline } }
        connections.value = null
        Thread.sleep(200)
        daemon.answers = daemon.answers + (LIST to listed(tab.id, "the daemon's copy$ "))
        connections.value = connection
        ready.value = connection

        awaitScreen(tab.session.emulator) { it == "the daemon's copy$" }
        assertFalse(terminals.state.value.offline)
    }

    @Test
    fun aSecondReconnectBeforeTheFirstListAnswersLeavesNoStaleError() {
        val daemon = ScriptedDaemon("[]", answers = mapOf(LIST to """{"terminals":[]}"""))
        val (terminals, ready) = open(daemon)
        val connection = ready.value
        val held = CountDownLatch(1)
        val holdNext = AtomicBoolean(true)
        val failNext = AtomicBoolean(false)
        daemon.deferUntil = { method, _ -> held.takeIf { method == LIST && holdNext.getAndSet(false) } }
        // Only the held list fails, as the first return's list would once its socket dropped again.
        daemon.beforeAnswer = { method -> if (method == LIST) daemon.failing = if (failNext.getAndSet(false)) setOf(LIST) else emptySet() }

        ready.value = null
        runBlocking { terminals.state.awaitValue { it.offline } }
        val lists = daemon.calls.count { it.first == LIST }
        ready.value = connection
        val deadline = System.nanoTime() + 5_000_000_000
        while (daemon.calls.count { it.first == LIST } == lists) {
            check(System.nanoTime() < deadline) { "the first return did not list the terminals" }
            Thread.sleep(10)
        }
        ready.value = null
        runBlocking { terminals.state.awaitValue { it.offline } }
        ready.value = connection
        Thread.sleep(200)
        failNext.set(true)
        held.countDown()

        val settled = runBlocking { terminals.state.awaitValue { !it.loading && daemon.calls.count { call -> call.first == LIST } >= lists + 2 } }
        Thread.sleep(300)
        assertNull(terminals.state.value.error)
        assertFalse(settled.offline)
    }

    @Test
    fun restoreSelectionDropsUnknownIdAfterSyncAndSurvivesInFlightSync() {
        val daemon1 = ScriptedDaemon("[]", answers = mapOf(LIST to listed("t1", "one$ ")))
        val conn1 = runBlocking { daemons.connect(daemon1) }
        val flow1 = MutableStateFlow<ReadyStretch?>(conn1)
        val c1 = TerminalController(SESSION, flow1, flow1, scope)
        c1.restoreSelection("ghost")
        c1.show()
        runBlocking { c1.state.awaitValue { !it.loading && it.tabs.size == 1 } }
        assertEquals("t1", c1.state.value.selected)
        daemon1.notify(data("ghost", "late$ "))
        runBlocking { c1.state.awaitValue { it.tabs.size == 2 } }
        assertEquals("stale restored id must not hijack selection after sync", "t1", c1.state.value.selected)

        val release = CountDownLatch(1)
        val daemon2 = ScriptedDaemon("[]", answers = mapOf(LIST to listed("t1", "one$ ")))
        daemon2.deferUntil = { method, _ -> release.takeIf { method == LIST } }
        val conn2 = runBlocking { daemons.connect(daemon2) }
        val flow2 = MutableStateFlow<ReadyStretch?>(conn2)
        val c2 = TerminalController(SESSION, flow2, flow2, scope)
        c2.show()
        awaitCall(daemon2, LIST)
        c2.restoreSelection("t2")
        release.countDown()
        runBlocking { c2.state.awaitValue { !it.loading && it.tabs.size == 1 } }
        daemon2.notify(data("t2", "two$ "))
        runBlocking { c2.state.awaitValue { it.tabs.size == 2 } }
        assertEquals("selection restored during in-flight sync must survive until discovered", "t2", c2.state.value.selected)

        val daemon3 = ScriptedDaemon("[]", answers = mapOf(LIST to """{"terminals":[]}"""))
        val (c3, _) = open(daemon3)
        c3.restoreSelection("t2")
        c3.select("t1")
        daemon3.notify(data("t2", "two$ "))
        runBlocking { c3.state.awaitValue { it.tabs.size == 1 } }
        assertEquals("explicit select clears pending restore", "t1", c3.state.value.selected)

        val daemon4 = ScriptedDaemon("[]", answers = mapOf(LIST to """{"terminals":[]}""", CLOSE to """{"success":true}"""))
        val (c4, _) = open(daemon4)
        c4.restoreSelection("t2")
        daemon4.notify(data("t0", "zero$ "))
        daemon4.notify(data("t1", "one$ "))
        runBlocking { c4.state.awaitValue { it.tabs.size == 2 } }
        assertEquals("t0", c4.state.value.selected)
        c4.close("t1")
        runBlocking { c4.state.awaitValue { it.tabs.size == 1 } }
        daemon4.notify(data("t2", "two$ "))
        runBlocking { c4.state.awaitValue { it.tabs.size == 2 } }
        assertEquals("closing unrelated tab keeps pending restore", "t2", c4.state.value.selected)
    }

    private fun open(daemon: ScriptedDaemon): Pair<TerminalController, MutableStateFlow<ReadyStretch?>> {
        val connection = runBlocking { daemons.connect(daemon) }
        val current = MutableStateFlow<ReadyStretch?>(connection)
        val terminals = TerminalController(SESSION, current, current, scope)
        terminals.show()
        runBlocking { terminals.state.awaitValue { !it.loading } }
        return terminals to current
    }

    /** Like [open], with the connection's events and its readiness apart, as a chat has them. */
    private fun openApart(daemon: ScriptedDaemon): Triple<TerminalController, MutableStateFlow<ReadyStretch?>, MutableStateFlow<ReadyStretch?>> {
        val connection = runBlocking { daemons.connect(daemon) }
        val connections = MutableStateFlow<ReadyStretch?>(connection)
        val ready = MutableStateFlow<ReadyStretch?>(connection)
        val terminals = TerminalController(SESSION, connections, ready, scope)
        terminals.show()
        runBlocking { terminals.state.awaitValue { !it.loading } }
        return Triple(terminals, connections, ready)
    }

    /** A new connection, then its session load, as a chat sees a reconnect. */
    private fun reconnect(connections: MutableStateFlow<ReadyStretch?>, ready: MutableStateFlow<ReadyStretch?>, daemon: ScriptedDaemon) {
        val connection = runBlocking { daemons.connect(daemon) }
        connections.value = connection
        Thread.sleep(200)
        ready.value = connection
    }

    private fun awaitCall(daemon: ScriptedDaemon, method: String): JsonObject {
        val deadline = System.nanoTime() + 5_000_000_000
        while (true) {
            shadowOf(Looper.getMainLooper()).idle()
            daemon.calls.lastOrNull { it.first == method }?.let { return it.second }
            check(System.nanoTime() < deadline) { "no $method; calls were ${daemon.calls.map { it.first }}" }
            Thread.sleep(10)
        }
    }

    /** Runs the main looper, where the emulator takes output, until the screen's text matches. */
    private fun awaitScreen(emulator: () -> TerminalEmulator?, matches: (String) -> Boolean) {
        val deadline = System.nanoTime() + 5_000_000_000
        var text = ""
        while (true) {
            shadowOf(Looper.getMainLooper()).idle()
            text = emulator()?.screen?.transcriptText?.trim().orEmpty()
            if (matches(text)) return
            check(System.nanoTime() < deadline) { "screen was <$text>" }
            Thread.sleep(10)
        }
    }

    private fun awaitScreen(emulator: TerminalEmulator?, matches: (String) -> Boolean) = awaitScreen({ emulator }, matches)

    /** The controller's side of the session, past the writer thread, so a test decides how keys are split. */
    private fun TerminalSession.remote(): RemoteIO = TerminalSession::class.java.getDeclaredField("mRemote").apply { isAccessible = true }.get(this) as RemoteIO

    private fun RemoteIO.write(text: String) = text.toByteArray(Charsets.UTF_8).let { write(it, 0, it.size) }

    private fun writes(daemon: ScriptedDaemon) = daemon.calls.filter { it.first == WRITE }.map { it.second.string("data") }

    private fun JsonObject.string(key: String) = getValue(key).jsonPrimitive.content

    private suspend fun <T> StateFlow<T>.awaitValue(predicate: (T) -> Boolean): T {
        val deadline = System.nanoTime() + 5_000_000_000
        while (true) {
            shadowOf(Looper.getMainLooper()).idle()
            value.takeIf(predicate)?.let { return it }
            check(System.nanoTime() < deadline) { "state was $value" }
            Thread.sleep(10)
        }
    }

    private companion object {
        const val LIST = "daemon.list_terminals"
        const val CREATE = "daemon.create_terminal"
        const val WRITE = "daemon.write_terminal_data"
        const val RESIZE = "daemon.resize_terminal"
        const val CLOSE = "daemon.close_terminal"

        fun data(id: String, text: String) = """{"type":"daemon.terminal_data","terminalId":"$id","data":"$text"}"""

        fun listed(id: String, screen: String) =
            """{"terminals":[{"id":"$id","cols":80,"rows":24,"state":{"serialized":"$screen","plainText":"$screen","cols":80,"rows":24}}]}"""
    }
}
