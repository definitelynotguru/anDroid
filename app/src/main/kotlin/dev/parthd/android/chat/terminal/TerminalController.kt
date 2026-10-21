package dev.parthd.android.chat.terminal

import dev.parthd.android.chat.describe
import dev.parthd.android.debug.Category
import dev.parthd.android.debug.DebugLog
import dev.parthd.protocol.CreateTerminalParams
import dev.parthd.protocol.DaemonConnection
import dev.parthd.protocol.DaemonMethods
import dev.parthd.protocol.ResizeTerminalParams
import dev.parthd.protocol.SessionEvent
import dev.parthd.protocol.SessionIdParams
import dev.parthd.protocol.TerminalInfo
import dev.parthd.protocol.TerminalParams
import dev.parthd.protocol.WriteTerminalDataParams
import io.github.sagernet.libghostty.GhosttyTerminalSession
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CodingErrorAction
import java.util.UUID

/** One terminal tab. Its screen lives in the controller, so switching tabs keeps the scrollback. */
data class TerminalTab(
    val id: String,
    /** "Terminal 1", "Terminal 2", in the order this phone first saw them. */
    val number: Int,
    val exited: Boolean = false,
)

data class TerminalsState(
    val tabs: List<TerminalTab> = emptyList(),
    val selected: String? = null,
    /** True until the first `daemon.list_terminals` answer after the tab opened. */
    val loading: Boolean = false,
    val error: String? = null,
)

/** What a terminal's output draws into: libghostty's emulator on a phone. */
interface TerminalScreen {
    /** The emulator a view shows. Null where libghostty's native library does not load, as in unit tests. */
    val session: GhosttyTerminalSession?

    /** Output from the PTY. Any thread. */
    fun feed(data: ByteArray)

    /** The PTY ended. [exitCode] is -1 when unknown. */
    fun finish(exitCode: Int)

    /** Frees the emulator. It no longer calls its transport. */
    fun close()
}

/**
 * The session's terminals. Each is a PTY on the machine, created with `daemon.create_terminal` and
 * drawn by libghostty through a [GhosttyTerminalSession.Transport]. Output arrives as
 * `daemon.terminal_data` on the session's connection. Nothing is asked of the daemon until [show]
 * first opens the tab, so a chat that never opens it costs no calls.
 *
 * A tab's screen is made the first time a view shows it ([attach]), and its PTY starts at that
 * view's size. A terminal that started elsewhere draws the daemon's serialized screen then, so
 * output before the first showing is not kept.
 *
 * After a reconnect each running terminal is redrawn from `daemon.list_terminals`' serialized
 * screen, since output sent while the phone was away is gone. A terminal missing from that list
 * ended while the phone was away and shows as exited.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TerminalController(
    private val sessionId: String,
    connections: Flow<DaemonConnection?>,
    /** The session's connection once its load finished, null while there is none. */
    ready: Flow<DaemonConnection?>,
    private val scope: CoroutineScope,
    private val debug: DebugLog = DebugLog.None,
) {
    private val _state = MutableStateFlow(TerminalsState())
    val state: StateFlow<TerminalsState> = _state.asStateFlow()

    private val remotes = mutableMapOf<String, DaemonTerminal>()
    private val lock = Any()
    private val opened = MutableStateFlow(false)
    private var current: DaemonConnection? = null
    private var counter = 0

    /** Closed here. Their output and list entries can trail the close, and must not bring the tab back. */
    private val dismissed = mutableSetOf<String>()

    init {
        scope.launch {
            connections.flatMapLatest { it?.events ?: emptyFlow() }.collect { event ->
                when (event) {
                    is SessionEvent.TerminalData -> if (event.sessionId == sessionId) {
                        // One started elsewhere after the last list: its start fetches the screen so far.
                        remote(event.terminalId)?.output(event.data) ?: run { if (opened.value) discover(event.terminalId) }
                    }
                    is SessionEvent.TerminalExit -> if (event.sessionId == sessionId) remote(event.terminalId)?.closed(event.exitCode)
                    else -> Unit
                }
            }
        }
        scope.launch {
            combine(ready.distinctUntilChanged(), opened) { connection, open -> connection.takeIf { open } }
                .filterNotNull()
                .collect { connection -> sync(connection) }
        }
        // The emulators hold native memory, which only close() frees.
        scope.coroutineContext[Job]?.invokeOnCompletion {
            synchronized(lock) { remotes.values.toList() }.forEach { it.release() }
        }
    }

    /** The Terminal tab is on screen. The first call lists the terminals already running. */
    fun show() {
        if (!opened.value) _state.update { it.copy(loading = true) }
        opened.value = true
    }

    fun select(id: String) = _state.update { it.copy(selected = id) }

    /** "Create new terminal": a PTY in the session's folder, sized when its view first lays out. */
    fun create() {
        val id = UUID.randomUUID().toString()
        add(id, existing = false)
        _state.update { it.copy(selected = id, error = null) }
    }

    /**
     * The screen for tab [id], made with [open] the first time a view shows it. [open] gets the
     * transport the emulator talks to; its first resize starts the PTY. Main thread.
     */
    fun attach(id: String, open: (GhosttyTerminalSession.Transport) -> TerminalScreen): TerminalScreen? = remote(id)?.attach(open)

    /** Stops the PTY and drops the tab. An exited terminal just goes. */
    fun close(id: String) {
        val tab = _state.value.tabs.firstOrNull { it.id == id } ?: return
        val remote = synchronized(lock) {
            dismissed += id
            remotes.remove(id)
        }
        if (!tab.exited) remote?.stop()
        remote?.release()
        _state.update { state ->
            val tabs = state.tabs.filterNot { it.id == id }
            val selected = if (state.selected == id) tabs.lastOrNull()?.id else state.selected
            state.copy(tabs = tabs, selected = selected)
        }
    }

    private fun remote(id: String): DaemonTerminal? = synchronized(lock) { remotes[id] }

    /** A terminal this phone did not start, unless it closed it. */
    private fun discover(id: String) {
        synchronized(lock) { if (id in dismissed || id in remotes) return }
        add(id, existing = true)
    }

    private fun add(id: String, existing: Boolean): DaemonTerminal = synchronized(lock) {
        remotes[id]?.let { return it }
        val remote = DaemonTerminal(id, existing)
        remotes[id] = remote
        val tab = TerminalTab(id, ++counter)
        _state.update { it.copy(tabs = it.tabs + tab, selected = it.selected ?: id) }
        remote
    }

    private fun markExited(id: String) = _state.update { state ->
        state.copy(tabs = state.tabs.map { if (it.id == id) it.copy(exited = true) else it })
    }

    private suspend fun sync(connection: DaemonConnection) {
        val reconnected = synchronized(lock) { (current != null && current !== connection).also { current = connection } }
        val listed = try {
            connection.call(DaemonMethods.ListTerminals, SessionIdParams(sessionId)).terminals
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            debug.record(Category.Sessions, "list_terminals failed", data = buildJsonObject { put("message", describe(e)) }, error = e)
            _state.update { it.copy(loading = false, error = describe(e)) }
            return
        }
        val byId = listed.associateBy { it.id }
        for (info in listed) discover(info.id)
        val known = synchronized(lock) { remotes.values.toList() }
        for (remote in known) {
            val info = byId[remote.id]
            when {
                info != null -> if (reconnected) remote.redraw(info)
                remote.isCreated -> remote.closed(-1)
            }
        }
        _state.update { it.copy(loading = false, error = null) }
    }

    /** One daemon PTY as libghostty's emulator sees it. */
    private inner class DaemonTerminal(val id: String, private val existing: Boolean) : GhosttyTerminalSession.Transport {
        @Volatile private var screen: TerminalScreen? = null

        /** True once the daemon has the PTY: created here, or listed by the daemon. Guarded by `this`. */
        private var created = existing

        /** The tab closed. A create still in flight then closes the PTY it made. Guarded by `this`. */
        private var stopped = false

        /** The PTY's writer and resize loop, cancelled when the tab closes. */
        @Volatile private var job: Job? = null

        val isCreated: Boolean get() = synchronized(this) { created }

        /** Set once the PTY ended, so a screen made afterwards shows it as ended. */
        @Volatile private var exitCode: Int? = null

        private var started = false
        private val writes = Channel<String>(Channel.UNLIMITED)
        private val sizes = MutableStateFlow<Pair<Int, Int>?>(null)
        private val decoder = Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPLACE)
            .onUnmappableCharacter(CodingErrorAction.REPLACE)
        private val chars = CharBuffer.allocate(4096)

        /** The start of a character the last piece ended inside, kept for the next one. */
        private var carry = ByteArray(0)

        fun attach(open: (GhosttyTerminalSession.Transport) -> TerminalScreen): TerminalScreen {
            screen?.let { return it }
            return open(this).also { made ->
                screen = made
                exitCode?.let(made::finish)
            }
        }

        /** The emulator's size on each layout. The first one starts the PTY. */
        override fun sendResize(columns: Int, rows: Int, widthPixels: Int, heightPixels: Int) {
            if (started) {
                sizes.value = columns to rows
                return
            }
            started = true
            if (exitCode != null) return
            job = scope.launch {
                if (existing) {
                    // Desktop or an earlier visit made it, so its screen so far comes from the daemon.
                    val info = call("list_terminals") { connection().call(DaemonMethods.ListTerminals, SessionIdParams(sessionId)) }
                        ?.terminals?.firstOrNull { it.id == id }
                    if (info == null) closed(-1) else redraw(info)
                    // A resize during the fetch is newer than the size the first layout had.
                    sizes.compareAndSet(null, columns to rows)
                } else {
                    val result = call("create_terminal") {
                        connection().call(DaemonMethods.CreateTerminal, CreateTerminalParams(sessionId, id, cols = columns, rows = rows))
                    }
                    if (result?.success != true) {
                        val reason = result?.error ?: "The terminal did not start."
                        output("\r\n[$reason]\r\n")
                        closed(-1)
                        return@launch
                    }
                    val orphaned = synchronized(this@DaemonTerminal) {
                        created = true
                        stopped
                    }
                    if (orphaned) {
                        closeRemote()
                        return@launch
                    }
                }
                launch { for (text in writes) call("write_terminal_data") { connection().call(DaemonMethods.WriteTerminalData, WriteTerminalDataParams(sessionId, id, text)) } }
                sizes.filterNotNull().collect { (cols, rows) ->
                    call("resize_terminal") { connection().call(DaemonMethods.ResizeTerminal, ResizeTerminalParams(sessionId, id, cols, rows)) }
                }
            }
        }

        // Keys come from the main thread and terminal replies from the output thread, both already
        // UTF-8. A piece can end inside a character, so its first bytes wait for the next piece.
        override fun sendInput(data: ByteArray) {
            val text = synchronized(decoder) {
                val input = ByteBuffer.wrap(if (carry.isEmpty()) data else carry + data)
                val out = StringBuilder()
                do {
                    val result = decoder.decode(input, chars, false)
                    chars.flip()
                    out.append(chars)
                    chars.clear()
                } while (result.isOverflow)
                carry = ByteArray(input.remaining()).also { input.get(it) }
                out.toString()
            }
            if (text.isNotEmpty()) writes.trySend(text)
        }

        override fun close() = stop()

        fun stop() {
            writes.close()
            val made = synchronized(this) {
                stopped = true
                created
            }
            // Before the create answers, the start closes the PTY itself once it exists.
            if (!made) return
            job?.cancel()
            closeRemote()
        }

        private fun closeRemote() {
            scope.launch { call("close_terminal") { connection().call(DaemonMethods.CloseTerminal, TerminalParams(sessionId, id)) } }
        }

        /** Frees the emulator. Output or an exit that arrives later has no screen to reach. */
        fun release() {
            screen?.close()
            screen = null
        }

        fun output(text: String) {
            screen?.feed(text.toByteArray(Charsets.UTF_8))
        }

        /** Replaces the screen with the daemon's copy: reset, clear the scrollback and screen, then draw. */
        fun redraw(info: TerminalInfo) {
            val serialized = info.state?.serialized ?: return
            output(RESET + serialized)
        }

        fun closed(exitCode: Int) {
            this.exitCode = exitCode
            writes.close()
            screen?.finish(exitCode)
            markExited(id)
        }

        private fun connection(): DaemonConnection = synchronized(lock) { current } ?: throw java.io.IOException("The machine is not connected.")

        private suspend fun <T> call(what: String, block: suspend () -> T): T? = try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            debug.record(Category.Sessions, "$what failed", data = buildJsonObject { put("message", describe(e)) }, error = e)
            null
        }
    }

    private companion object {
        const val RESET = "\u001bc\u001b[3J\u001b[H\u001b[2J"
    }
}
