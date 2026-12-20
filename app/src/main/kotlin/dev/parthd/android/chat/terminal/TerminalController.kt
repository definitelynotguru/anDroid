package dev.parthd.android.chat.terminal

import com.termux.terminal.RemoteIO
import com.termux.terminal.TerminalSession
import com.termux.terminal.TerminalSessionClient
import dev.parthd.android.CreateCloseGate
import dev.parthd.protocol.causeOrNull
import dev.parthd.protocol.describeFailure
import dev.parthd.android.debug.Category
import dev.parthd.android.debug.DebugLog
import dev.parthd.protocol.CreateTerminalParams
import dev.parthd.protocol.DaemonConnection
import dev.parthd.protocol.DaemonMethod
import dev.parthd.protocol.DaemonMethods
import dev.parthd.protocol.ReadyStretch
import dev.parthd.protocol.ResizeTerminalParams
import dev.parthd.protocol.RpcOutcome
import dev.parthd.protocol.callMarkedOutcome
import dev.parthd.protocol.runRpcOutcome
import dev.parthd.protocol.SessionEvent
import dev.parthd.protocol.SessionIdParams
import dev.parthd.protocol.TerminalInfo
import dev.parthd.protocol.TerminalParams
import dev.parthd.protocol.WriteTerminalDataParams
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onSubscription
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CodingErrorAction
import java.util.UUID

/** One terminal tab. [session] keeps the screen and scrollback while no view shows it. */
data class TerminalTab(
    val id: String,
    /** "Terminal 1", "Terminal 2", in the order this phone first saw them. */
    val number: Int,
    val session: TerminalSession,
    val exited: Boolean = false,
)

data class TerminalsState(
    val tabs: List<TerminalTab> = emptyList(),
    val selected: String? = null,
    /** True until the first `daemon.list_terminals` answer after the tab opened. */
    val loading: Boolean = false,
    val error: String? = null,
    /** The session loaded, then lost its connection. Keys typed now are not sent. */
    val offline: Boolean = false,
    val cwd: String? = null,
)

/**
 * The session's terminals. Each is a PTY on the machine, created with `daemon.create_terminal` and
 * shown by Termux's emulator through a [RemoteIO]. Output arrives as `daemon.terminal_data` on the
 * session's connection. Nothing is asked of the daemon until [show] first opens the tab, so a chat
 * that never opens it costs no calls.
 *
 * After a reconnect each running terminal is redrawn from `daemon.list_terminals`' serialized
 * screen, since output sent while the phone was away is gone. A terminal missing from that list
 * ended while the phone was away and shows as exited.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TerminalController(
    private val sessionId: String,
    connections: Flow<ReadyStretch?>,
    /** The session's ready stretch once its load finished, null while there is none. */
    ready: Flow<ReadyStretch?>,
    private val scope: CoroutineScope,
    private val debug: DebugLog = DebugLog.None,
    /** The session's folder once loaded. The daemon starts a PTY without one in its own folder. */
    private val folder: Flow<String?> = emptyFlow(),
    /** Synchronous authoritative folder read when readiness arrives before [folder] collects. */
    private val currentFolder: (() -> String?)? = null,
    /** Surviving parent scope for remote close calls after [scope] cancels (e.g. leaving the chat). */
    private val closeScope: CoroutineScope = scope,
) {
    private val _state = MutableStateFlow(TerminalsState(cwd = resolveCwd(fallback = null)))
    val state: StateFlow<TerminalsState> = _state.asStateFlow()

    private fun resolveCwd(fallback: String? = _state.value.cwd): String? = when {
        currentFolder != null -> currentFolder.invoke()?.takeIf(String::isNotBlank)
        folder is StateFlow<String?> -> folder.value?.takeIf(String::isNotBlank)
        else -> fallback
    }

    /** Routes session callbacks to the view showing the selected terminal, if any. */
    val client = TerminalClient()

    private val remotes = mutableMapOf<String, DaemonTerminal>()
    private val lock = Any()
    private val opened = MutableStateFlow(false)

    /** Where the session's connection stands since the tab opened. Only the collector in `init` moves it. */
    private sealed interface Link {
        /** The session has not loaded since the tab opened. */
        data object Unloaded : Link

        /** One stretch of the session being loaded. Each [ReadyStretch] is a new object per reconnect. */
        class Online(val stretch: ReadyStretch) : Link

        /**
         * The session loaded, then left Ready. Calls still go to [last]. [dropped] once its socket went
         * down too, since only then can output be missing. A failed load retried on a socket that
         * stayed up kept every byte, and a redraw would only wipe the scrollback.
         */
        class Offline(val last: ReadyStretch, val dropped: Boolean) : Link
    }

    private val link = MutableStateFlow<Link>(Link.Unloaded)

    /** One `sync` at a time, in the order the session came back. */
    private val syncs = Mutex()
    private var counter = 0

    /** Closed here. Their output and list entries can trail the close, and must not bring the tab back. */
    private val dismissed = mutableSetOf<String>()

    /** Remote terminal id saved before process death, applied once discovery finds it. Guarded by [lock]. */
    private var pendingSelected: String? = null

    /** The session's events and the list answers, read in one place so a redraw keeps its place among the output. */
    private val inbox = Channel<Any>(Channel.UNLIMITED)

    /** One `daemon.list_terminals` at a time, so each holds the output alone while it waits for its mark. */
    private val listing = Mutex()

    /** The connection whose events reach [inbox], once they do. */
    private val reading = MutableStateFlow<DaemonConnection?>(null)

    init {
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            folder.map { it?.takeIf(String::isNotBlank) }.distinctUntilChanged().collect { dir ->
                _state.update { it.copy(cwd = dir) }
            }
        }
        scope.launch {
            connections.map { it?.connection }.distinctUntilChanged()
                .flatMapLatest { connection ->
                    if (connection == null) {
                        reading.value = null
                        emptyFlow()
                    } else {
                        connection.events.onSubscription { reading.value = connection }
                    }
                }
                .collect { if (it.sessionId == sessionId) inbox.send(it) }
        }
        scope.launch { readInbox() }
        scope.launch {
            combine(connections, ready.distinctUntilChanged(), opened, ::Triple).collect { (socket, stretch, open) ->
                val previous = link.value
                when {
                    stretch == null -> when {
                        previous is Link.Online -> {
                            link.value = Link.Offline(previous.stretch, dropped = socket !== previous.stretch)
                            _state.update { it.copy(offline = true) }
                        }
                        previous is Link.Offline && socket !== previous.last && !previous.dropped -> link.value = Link.Offline(previous.last, dropped = true)
                    }
                    // The socket can move before the readiness built on it does, which starts no new stretch.
                    previous is Link.Online && previous.stretch === stretch -> Unit
                    open -> {
                        val reconnected = when (previous) {
                            Link.Unloaded -> false
                            is Link.Online -> true
                            is Link.Offline -> previous.dropped || previous.last !== stretch
                        }
                        // Taken before the link lets a waiting PTY start. One created after may be missing from the list, so only these can be gone.
                        val before = synchronized(lock) { remotes.values.filter { it.isCreated } }
                        link.value = Link.Online(stretch)
                        _state.update { it.copy(offline = false, cwd = resolveCwd()) }
                        // Undispatched, so each sync takes its place at the lock before the next link is read.
                        launch(start = CoroutineStart.UNDISPATCHED) { syncs.withLock { sync(stretch, reconnected, before) } }
                    }
                }
            }
        }
        // Leaving the chat keeps its PTYs on the machine for the next visit, but each session's writer
        // thread and transcript live on the phone and would otherwise outlive the chat.
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                awaitCancellation()
            } finally {
                synchronized(lock) { remotes.values.toList() }.forEach { it.detach() }
            }
        }
    }

    /** The Terminal tab is on screen. The first call lists the terminals already running. */
    fun show() {
        if (!opened.value) _state.update { it.copy(loading = true) }
        opened.value = true
    }

    fun select(id: String) {
        synchronized(lock) { pendingSelected = null }
        _state.update { it.copy(selected = id) }
    }

    /** The selected remote terminal id, or the one waiting for discovery after process death. */
    fun savedSelection(): String? = _state.value.selected ?: synchronized(lock) { pendingSelected }

    /** Selects [id] once discovery finds it, when this controller has no selection yet. */
    fun restoreSelection(id: String) = synchronized(lock) {
        if (_state.value.selected != null) return@synchronized
        if (_state.value.tabs.any { it.id == id }) {
            _state.update { it.copy(selected = id) }
        } else {
            pendingSelected = id
        }
    }

    /** "Create new terminal": a PTY in the session's folder, sized when its view first lays out. */
    fun create() {
        synchronized(lock) { pendingSelected = null }
        val id = UUID.randomUUID().toString()
        add(id, existing = false)
        _state.update { it.copy(selected = id, error = null) }
    }

    /** Stops the PTY and drops the tab. An exited terminal just goes. */
    fun close(id: String) {
        val tab = _state.value.tabs.firstOrNull { it.id == id } ?: return
        val remote = synchronized(lock) {
            if (pendingSelected == id) pendingSelected = null
            dismissed += id
            remotes.remove(id)
        }
        if (!tab.exited) remote?.stop()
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
        val tab = TerminalTab(id, ++counter, TerminalSession(remote, TRANSCRIPT_ROWS, client))
        val restored = if (pendingSelected == id) {
            pendingSelected = null
            id
        } else {
            null
        }
        _state.update { it.copy(tabs = it.tabs + tab, selected = restored ?: it.selected ?: id) }
        remote
    }

    private fun markExited(id: String) = _state.update { state ->
        state.copy(tabs = state.tabs.map { if (it.id == id) it.copy(exited = true) else it })
    }

    private suspend fun sync(stretch: ReadyStretch, reconnected: Boolean, before: List<DaemonTerminal>) {
        val targetBeforeSync = synchronized(lock) { pendingSelected }
        val outcome = listInOrder(stretch) { listed ->
            val byId = listed.associateBy { it.id }
            for (info in listed) discover(info.id)
            val (known, leftover) = synchronized(lock) {
                if (pendingSelected == targetBeforeSync) pendingSelected = null
                remotes.values.toList() to listed.map { it.id }.filter { it in dismissed }
            }
            // Closed here while the machine could not hear it. One whose close is still on its way gets a second, whose failure is dropped.
            for (id in leftover) closeScope.launch(start = CoroutineStart.UNDISPATCHED) {
                withContext(NonCancellable) { closeTerminal(id) { stretch } }
            }
            for (remote in known) {
                val info = byId[remote.id]
                when {
                    info != null -> if (reconnected) remote.redraw(info)
                    remote in before -> remote.closed(-1)
                }
            }
        }
        when (outcome) {
            is RpcOutcome.Ok -> _state.update { it.copy(loading = false, error = null) }
            is RpcOutcome.NotFound, is RpcOutcome.AuthRejected, is RpcOutcome.Refused, is RpcOutcome.Transient -> {
                recordFailure("list_terminals", outcome)
                _state.update { it.copy(loading = false, error = outcome.describeFailure()) }
            }
        }
    }

    private suspend fun <P, R> callOutcome(stretch: () -> ReadyStretch, method: DaemonMethod<P, R>, params: P): RpcOutcome<R> =
        runRpcOutcome { stretch().call(method, params) }

    private suspend fun closeTerminal(id: String, stretch: () -> ReadyStretch) {
        when (val outcome = callOutcome(stretch, DaemonMethods.CloseTerminal, TerminalParams(sessionId, id))) {
            is RpcOutcome.Ok -> Unit
            is RpcOutcome.NotFound, is RpcOutcome.AuthRejected, is RpcOutcome.Refused, is RpcOutcome.Transient ->
                recordFailure("close_terminal", outcome)
        }
    }

    private fun recordFailure(what: String, outcome: RpcOutcome<Nothing>) {
        debug.record(
            Category.Sessions,
            "$what failed",
            data = buildJsonObject { put("message", outcome.describeFailure()) },
            error = outcome.causeOrNull(),
        )
    }

    private fun deliver(event: SessionEvent) {
        when (event) {
            // One started elsewhere after the last list: its start fetches the screen so far.
            is SessionEvent.TerminalData -> remote(event.terminalId)?.output(event.data) ?: run { if (opened.value) discover(event.terminalId) }
            is SessionEvent.TerminalExit -> remote(event.terminalId)?.closed(event.exitCode)
            else -> Unit
        }
    }

    /**
     * Lists the terminals and runs [draw] with the answer where it arrived among the events. Output
     * read before the answer is already in its screens, and output read after it lands on top.
     */
    private suspend fun listInOrder(stretch: ReadyStretch, draw: (List<TerminalInfo>) -> Unit): RpcOutcome<Unit> = listing.withLock {
        // A mark published before its connection's events are read is lost, so the list waits for the reading.
        withTimeoutOrNull(MARK_WAIT_MS) { reading.first { it === stretch.connection } }
        val list = Listing(draw)
        inbox.send(Listing.Begin(list))
        try {
            val marked = when (val outcome = stretch.callMarkedOutcome(DaemonMethods.ListTerminals, SessionIdParams(sessionId), sessionId)) {
                is RpcOutcome.Ok -> outcome.value
                is RpcOutcome.NotFound, is RpcOutcome.AuthRejected, is RpcOutcome.Refused, is RpcOutcome.Transient -> {
                    inbox.trySend(Listing.End(list))
                    return@withLock outcome
                }
            }
            inbox.send(Listing.Answer(list, marked.requestId, marked.result.terminals))
            // The mark comes on the events of the connection the list went out on, which may no longer be read.
            if (withTimeoutOrNull(MARK_WAIT_MS) { list.done.await() } == null) {
                inbox.send(Listing.End(list))
                list.done.await()
            }
            RpcOutcome.Ok(Unit)
        } catch (e: Throwable) {
            inbox.trySend(Listing.End(list))
            throw e
        }
    }

    /** Delivers the events, holding them while a list is out until its mark shows where its answer goes. */
    private suspend fun readInbox() {
        var open: Listing? = null
        var answer: Listing.Answer? = null
        val held = ArrayDeque<SessionEvent>()
        fun finish(drawn: Listing.Answer?, after: List<SessionEvent>) {
            drawn?.let { it.list.draw(it.terminals) }
            after.forEach(::deliver)
            open?.let { it.done.complete(Unit) }
            open = null
            answer = null
            held.clear()
        }
        for (item in inbox) {
            when (item) {
                is Listing.Begin -> open = item.list
                is Listing.Answer -> if (item.list === open) {
                    val mark = held.indexOfFirst { it is SessionEvent.ResponseMark && it.requestId == item.requestId }
                    if (mark < 0) {
                        answer = item
                    } else {
                        held.take(mark).forEach(::deliver)
                        finish(item, held.drop(mark + 1))
                    }
                }
                is Listing.End -> if (item.list === open) finish(answer, held.toList())
                is SessionEvent -> when {
                    open == null -> deliver(item)
                    item is SessionEvent.ResponseMark && item.requestId == answer?.requestId -> {
                        held.forEach(::deliver)
                        finish(answer, emptyList())
                    }
                    else -> held += item
                }
            }
        }
    }

    private class Listing(val draw: (List<TerminalInfo>) -> Unit) {
        val done = CompletableDeferred<Unit>()

        class Begin(val list: Listing)

        class Answer(val list: Listing, val requestId: String, val terminals: List<TerminalInfo>)

        /** The list failed, or its mark is late. What it has is drawn and the held events go through. */
        class End(val list: Listing)
    }

    /** One daemon PTY as Termux's emulator sees it. */
    private inner class DaemonTerminal(val id: String, private val existing: Boolean) : RemoteIO {
        private val sinkLock = Any()
        @Volatile private var sink: RemoteIO.Sink? = null
        private var closedCode: Int? = null

        private val gate = CreateCloseGate(alreadyCreated = existing) { closeRemote() }

        /** The PTY's writer and resize loop, cancelled when the tab closes. */
        @Volatile private var job: Job? = null

        val isCreated: Boolean get() = gate.isCreated

        private val writes = Channel<String>(Channel.UNLIMITED)
        private val sizes = MutableStateFlow<Pair<Int, Int>?>(null)
        private val decoder = Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPLACE)
            .onUnmappableCharacter(CodingErrorAction.REPLACE)
        private val chars = CharBuffer.allocate(4096)

        /** The start of a character the last piece ended inside, kept for the next one. */
        private var carry = ByteArray(0)

        override fun start(columns: Int, rows: Int, sink: RemoteIO.Sink) {
            val closedWith = synchronized(sinkLock) {
                val code = closedCode ?: if (gate.isClosed || !scope.isActive) -1 else null
                if (code != null) {
                    closedCode = code
                    code
                } else {
                    this.sink = sink
                    null
                }
            }
            if (closedWith != null) {
                sink.onClosed(closedWith)
                return
            }
            val launched = scope.launch {
                // A tab can lay out before the session loads, and its PTY then waits for the load.
                link.first { it is Link.Online }
                if (existing) {
                    // Desktop or an earlier visit made it, so its screen so far comes from the daemon.
                    val info = listed()
                    if (info == null) {
                        closed(-1)
                        return@launch
                    }
                    // A resize during the fetch is newer than the size the start was called with.
                    sizes.compareAndSet(null, columns to rows)
                } else {
                    if (!gate.beginCreate()) return@launch
                    val keepOpen = withContext(NonCancellable) {
                        val result = when (
                            val outcome = callOutcome(
                                ::stretch,
                                DaemonMethods.CreateTerminal,
                                CreateTerminalParams(sessionId, id, cols = columns, rows = rows, cwd = resolveCwd()),
                            )
                        ) {
                            is RpcOutcome.Ok -> outcome.value
                            is RpcOutcome.NotFound, is RpcOutcome.AuthRejected, is RpcOutcome.Refused, is RpcOutcome.Transient -> {
                                recordFailure("create_terminal", outcome)
                                null
                            }
                        }
                        if (result?.success != true) {
                            gate.onCreateFailed()
                            val reason = result?.error ?: "The terminal did not start."
                            output("\r\n[$reason]\r\n")
                            closed(-1)
                            false
                        } else {
                            gate.onCreated()
                        }
                    }
                    if (!keepOpen) return@launch
                }
                launch {
                    // Keys typed while a write is out go together in the next one, so typing waits one round trip, not one per key.
                    for (first in writes) {
                        val text = buildString {
                            append(first)
                            while (length < MAX_WRITE) append(writes.tryReceive().getOrNull() ?: break)
                        }
                        when (val outcome = callOutcome(::stretch, DaemonMethods.WriteTerminalData, WriteTerminalDataParams(sessionId, id, text))) {
                            is RpcOutcome.Ok -> Unit
                            is RpcOutcome.NotFound, is RpcOutcome.AuthRejected, is RpcOutcome.Refused, is RpcOutcome.Transient ->
                                recordFailure("write_terminal_data", outcome)
                        }
                    }
                }
                // A resize that failed while offline is not sent again by itself, so each return sends the size.
                combine(sizes.filterNotNull(), link.filterIsInstance<Link.Online>()) { size, _ -> size }.collect { (cols, rows) ->
                    when (val outcome = callOutcome(::stretch, DaemonMethods.ResizeTerminal, ResizeTerminalParams(sessionId, id, cols, rows))) {
                        is RpcOutcome.Ok -> Unit
                        is RpcOutcome.NotFound, is RpcOutcome.AuthRejected, is RpcOutcome.Refused, is RpcOutcome.Transient ->
                            recordFailure("resize_terminal", outcome)
                    }
                }
            }
            job = launched
            if (gate.isClosed) launched.cancel()
        }

        // The writer thread hands over UTF-8 in 4 KiB pieces, which can split a character. The
        // decoder leaves a split character's first bytes unread, so they wait here for the next piece.
        override fun write(data: ByteArray, offset: Int, count: Int) {
            val text = synchronized(decoder) {
                val input = if (carry.isEmpty()) ByteBuffer.wrap(data, offset, count) else ByteBuffer.wrap(carry + data.copyOfRange(offset, offset + count))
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
            // Not kept for later. It would land on whatever screen the reconnect brings back.
            if (text.isNotEmpty() && !_state.value.offline) writes.trySend(text)
        }

        override fun resize(columns: Int, rows: Int) {
            sizes.value = columns to rows
        }

        override fun close() = stop()

        fun stop() {
            writes.close()
            // Ends the session on the phone too, which stops its writer thread and lets the transcript go.
            terminateSink(-1)
            if (gate.close()) job?.cancel()
        }

        fun detach() {
            writes.close()
            terminateSink(-1)
        }

        private fun terminateSink(exitCode: Int) {
            val active = synchronized(sinkLock) {
                if (closedCode == null) closedCode = exitCode
                sink.also { sink = null }
            }
            active?.onClosed(exitCode)
        }

        private fun closeRemote() {
            closeScope.launch(start = CoroutineStart.UNDISPATCHED) {
                withContext(NonCancellable) { closeTerminal(id, ::stretch) }
            }
        }

        fun output(text: String) {
            val bytes = text.toByteArray(Charsets.UTF_8)
            sink?.onOutput(bytes, 0, bytes.size)
        }

        /** Replaces the screen with the daemon's copy: reset, clear the scrollback and screen, then draw. */
        fun redraw(info: TerminalInfo) {
            val screen = info.state?.serialized ?: return
            output(RESET + screen)
        }

        fun closed(exitCode: Int) {
            writes.close()
            job?.cancel()
            terminateSink(exitCode)
            markExited(id)
        }

        /** Draws the daemon's screen and returns this PTY's entry, null once it is not listed. A failed fetch waits for the next connection. */
        private suspend fun listed(): TerminalInfo? {
            while (true) {
                val online = link.filterIsInstance<Link.Online>().first()
                var info: TerminalInfo? = null
                when (val outcome = listInOrder(online.stretch) { terminals -> info = terminals.firstOrNull { it.id == id }?.also(::redraw) }) {
                    is RpcOutcome.Ok -> return info
                    is RpcOutcome.NotFound, is RpcOutcome.AuthRejected, is RpcOutcome.Refused, is RpcOutcome.Transient -> {
                        recordFailure("list_terminals", outcome)
                        link.first { it is Link.Online && it !== online }
                    }
                }
            }
        }

        private fun stretch(): ReadyStretch = when (val now = link.value) {
            Link.Unloaded -> throw IOException("The machine is not connected.")
            is Link.Online -> now.stretch
            is Link.Offline -> now.last
        }
    }

    private companion object {
        /** Desktop's xterm scrollback. */
        const val TRANSCRIPT_ROWS = 50_000
        const val RESET = "\u001bc\u001b[3J\u001b[H\u001b[2J"
        const val MARK_WAIT_MS = 2_000L

        /** Joining stops past the writer thread's piece size, so a paste still goes out in pieces near the size it always did. */
        const val MAX_WRITE = 4096
    }
}

/** Forwards a session's callbacks to the [TerminalView][com.termux.view.TerminalView] showing it. */
class TerminalClient : TerminalSessionClient {
    /** Set by the screen while a view shows a session; called on the main thread. */
    var onChanged: ((TerminalSession) -> Unit)? = null
    var onFinished: ((TerminalSession) -> Unit)? = null
    var onCopy: ((String) -> Unit)? = null
    var onPaste: (() -> Unit)? = null

    override fun onTextChanged(changedSession: TerminalSession) {
        onChanged?.invoke(changedSession)
    }

    override fun onTitleChanged(changedSession: TerminalSession) = Unit

    override fun onSessionFinished(finishedSession: TerminalSession) {
        onFinished?.invoke(finishedSession)
    }

    override fun onCopyTextToClipboard(session: TerminalSession, text: String?) {
        if (!text.isNullOrEmpty()) onCopy?.invoke(text)
    }

    override fun onPasteTextFromClipboard(session: TerminalSession?) {
        onPaste?.invoke()
    }

    override fun onBell(session: TerminalSession) = Unit

    override fun onColorsChanged(session: TerminalSession) = Unit

    override fun onTerminalCursorStateChange(state: Boolean) = Unit
}
