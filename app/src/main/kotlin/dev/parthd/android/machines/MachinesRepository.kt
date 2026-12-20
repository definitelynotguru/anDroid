package dev.parthd.android.machines

import dev.parthd.android.Hold
import dev.parthd.android.MachineId
import dev.parthd.android.launchHeld
import dev.parthd.android.auth.Credential
import dev.parthd.android.auth.CredentialSource
import dev.parthd.android.auth.toDaemonCredential
import dev.parthd.android.debug.Category
import dev.parthd.android.debug.DebugLog
import dev.parthd.android.debug.ProbeTarget
import dev.parthd.android.debug.frameShape
import dev.parthd.protocol.AskUserRequest
import dev.parthd.protocol.Computer
import dev.parthd.protocol.BackoffPolicy
import dev.parthd.protocol.ConnectionState
import dev.parthd.protocol.ConnectionTrace
import dev.parthd.protocol.DaemonConnection
import dev.parthd.protocol.Endpoint
import dev.parthd.protocol.FactoryRest
import dev.parthd.protocol.FactoryRestException
import dev.parthd.protocol.FrameDirection
import dev.parthd.protocol.OfflineReason
import dev.parthd.protocol.PermissionRequest
import dev.parthd.protocol.ReadyStretch
import dev.parthd.protocol.RpcOutcome
import dev.parthd.protocol.ServerRequestHandlers
import dev.parthd.protocol.causeOrNull
import dev.parthd.protocol.describeFailure
import dev.parthd.protocol.runRpcOutcome
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import java.io.IOException
import java.net.SocketTimeoutException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * Answers each machine's permission and AskUser requests. [follow] gets every new connection
 * before it connects, with the connection's scope, so it can subscribe before any event is sent.
 */
interface ServerRequestBroker {
    fun handlersFor(machineId: MachineId): ServerRequestHandlers

    fun follow(scope: CoroutineScope, machineId: MachineId, connection: DaemonConnection)
}

/**
 * One account's machine list and one [DaemonConnection] per machine, open while in the foreground
 * or held by the background service until [close]. [scope] must run on a single thread: the plain
 * mutable fields ([foreground], [held]) are confined to it; [closeLock] guards [closed], [jobs],
 * [links], and [session] so [close] tears down synchronously from any thread.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class MachinesRepository(
    scope: CoroutineScope,
    private val client: OkHttpClient,
    private val credentials: CredentialSource,
    private val prefsStorage: MachinePrefsStorage,
    private val restFor: (String) -> FactoryRest = { FactoryRest(it, client) },
    private val autoDirectTimeout: Duration = AUTO_DIRECT_TIMEOUT,
    private val recheckInterval: Duration = RECHECK_INTERVAL,
    private val wakeTimeout: Duration = WAKE_TIMEOUT,
    private val activityInterval: Duration = ACTIVITY_INTERVAL,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val debug: DebugLog = DebugLog.None,
    private val requests: ServerRequestBroker = NoAnswers,
    initialForeground: Boolean = false,
    initialHeld: Boolean = false,
    private val wakeRetry: Duration = WAKE_RETRY,
    private val backoff: BackoffPolicy = BackoffPolicy(),
) {
    private class Link(val endpoint: Endpoint, val connection: DaemonConnection, val scope: CoroutineScope) {
        private val lock = Any()
        private var disposed = false

        fun connectIfLive() = synchronized(lock) {
            if (!disposed) connection.connect()
        }

        fun dispose() {
            synchronized(lock) {
                if (disposed) return
                disposed = true
                connection.close()
            }
            scope.cancel()
        }
    }

    private val ownScope = CoroutineScope(scope.coroutineContext + SupervisorJob(scope.coroutineContext[Job]))
    private val closeLock = Any()
    private var closed = false
    private val computers = MutableStateFlow<List<Computer>>(emptyList())
    private val prefs = MutableStateFlow(prefsStorage.load())
    private val links = MutableStateFlow<Map<MachineId, Link>>(emptyMap())
    private val waking = MutableStateFlow<Set<MachineId>>(emptySet())
    private val jobs = mutableMapOf<MachineId, Job>()
    private var foreground = initialForeground
    private var held = initialHeld

    /**
     * Exists exactly while [live]. Loads, connects, wakes, and token retries run in it, so ending
     * the session cancels them before a late answer can land in the next session.
     */
    private var session: CoroutineScope? = null

    private val _loaded = MutableStateFlow(false)

    /** True once the first `GET /api/v0/computers` in this account session has answered. */
    val loaded: StateFlow<Boolean> = _loaded.asStateFlow()

    private val _notice = MutableStateFlow<String?>(null)

    /** The last load or wake failure, in words for the user. */
    val notice: StateFlow<String?> = _notice.asStateFlow()

    private val connectionStates: Flow<Map<MachineId, ConnectionState>> = links.flatMapLatest { map ->
        if (map.isEmpty()) {
            flowOf(emptyMap())
        } else {
            combine(map.map { (id, link) -> link.connection.state.map { id to it } }) { it.toMap() }
        }
    }

    private val _readyConnections = MutableStateFlow<Map<MachineId, ReadyStretch>>(emptyMap())

    /** Every active Ready stretch now, by machine id. Read-only: the links stay private. */
    val readyConnections: StateFlow<Map<MachineId, ReadyStretch>> = _readyConnections.asStateFlow()

    private val _machines = MutableStateFlow<List<MachineUi>>(emptyList())
    val machines: StateFlow<List<MachineUi>> = _machines.asStateFlow()

    init {
        ownScope.launch {
            links.flatMapLatest { map ->
                if (map.isEmpty()) {
                    flowOf(emptyMap())
                } else {
                    combine(map.map { (id, link) -> link.connection.readyStretch.map { stretch -> id to stretch } }) { pairs ->
                        pairs.mapNotNull { (id, stretch) -> stretch?.let { id to it } }.toMap()
                    }
                }
            }.collect { ready ->
                synchronized(closeLock) { if (!closed) _readyConnections.value = ready }
            }
        }
        ownScope.launch {
            combine(computers, prefs, connectionStates, waking) { list, saved, states, wakingIds ->
                val restStatus = list.associate { MachineId(it.id) to it.status }
                mergeMachines(list, saved).map { machine ->
                    val key = MachineId(machine.id)
                    MachineUi(machine, machineStatus(machine.kind, restStatus.getValue(key), states[key]), key in wakingIds)
                }
            }.collect { list ->
                synchronized(closeLock) { if (!closed) _machines.value = list }
            }
        }
        if (foreground || held) ownScope.launch { sync() }
    }

    /** Open while the app is in front, or while [setHeld] keeps them open in the background. */
    private val live get() = !closed && (foreground || held)

    fun prefsFor(machineId: String): MachinePrefs = prefs.value[MachineId(machineId)] ?: MachinePrefs()

    /** The endpoint the machine's connection uses now, for the machine screen. */
    fun endpointOf(machineId: String): Endpoint? = links.value[MachineId(machineId)]?.endpoint

    /** Every address the export probes: the Factory API, each machine's relay, each saved direct address. */
    fun probeTargets(): List<ProbeTarget> {
        val targets = mutableListOf(ProbeTarget("api", "https://api.factory.ai"))
        for (machine in mergeMachines(computers.value, prefs.value)) {
            targets += ProbeTarget("relay ${machine.name}", machine.relayClientUrl)
        }
        for ((id, saved) in prefs.value) {
            saved.directUrl?.let(::normalizeDirectUrl)?.let { targets += ProbeTarget("direct ${currentMachine(id)?.name ?: id.value}", it) }
        }
        return targets
    }

    fun setForeground(value: Boolean) {
        ownScope.launch {
            val returning = value && !foreground
            foreground = value
            sync()
            if (returning) retryBackedOff()
        }
    }

    /** The background service holds the connections open so approvals and finished turns still arrive. */
    fun setHeld(value: Boolean) {
        ownScope.launch {
            held = value
            sync()
        }
    }

    fun close() {
        val (oldSession, oldJobs, oldLinks) = synchronized(closeLock) {
            if (closed) return
            closed = true
            val s = session.also { session = null }
            val j = jobs.values.toList().also { jobs.clear() }
            val l = links.value.values.toList()
            links.value = emptyMap()
            computers.value = emptyList()
            waking.value = emptySet()
            _loaded.value = false
            _notice.value = null
            _readyConnections.value = emptyMap()
            _machines.value = emptyList()
            Triple(s, j, l)
        }
        if (oldLinks.isNotEmpty() || oldJobs.isNotEmpty()) {
            debug.record(Category.Machines, "all connections closed", data = buildJsonObject { put("count", maxOf(oldLinks.size, oldJobs.size)) })
        }
        oldJobs.forEach { it.cancel() }
        oldLinks.forEach(Link::dispose)
        oldSession?.cancel()
        ownScope.cancel()
    }

    /** Loads the list again and reopens every machine whose connection is offline or backing off. */
    fun refresh() {
        ownScope.launch { session?.launch { load(reopen = true) } }
    }

    /** Reconnects [machineId] now: kicks a backed-off connection, else reopens it, or reloads if unknown. */
    fun reconnect(machineId: String) {
        val id = MachineId(machineId)
        ownScope.launch {
            val current = synchronized(closeLock) { if (closed) null else session } ?: return@launch
            if (id in waking.value) return@launch
            val link = links.value[id]
            when {
                link != null && link.connection.state.value is ConnectionState.Backoff -> link.connectIfLive()
                link != null && link.connection.state.value is ConnectionState.Ready -> Unit
                else -> {
                    val machine = currentMachine(id)
                    if (machine != null) {
                        if (synchronized(closeLock) { jobs[id]?.isActive == true }) return@launch
                        current.launch { open(machine) }
                    } else {
                        current.launch { load(reopen = true) }
                    }
                }
            }
        }
    }

    /**
     * The phone's default network changed, so an Auto machine may now reach the endpoint it could not
     * before. Each one that is not on its first choice and Ready chooses again.
     */
    fun networkChanged() {
        ownScope.launch {
            val session = session ?: return@launch
            for ((id, link) in links.value) {
                val machine = currentMachine(id) ?: continue
                val direct = machine.direct ?: continue
                if (id in waking.value || machine.mode != ConnectionMode.AUTO) continue
                if (link.endpoint == Endpoint.Direct(direct.url) && link.connection.state.value is ConnectionState.Ready) continue
                debug.record(Category.Machines, "network changed, choosing again", machine = machine.name)
                // A Wake or a reopen queued ahead of this one owns the machine by the time it runs.
                session.launch { if (id !in waking.value && links.value[id] === link) open(machine) }
            }
        }
    }

    fun savePrefs(machineId: String, value: MachinePrefs) {
        val id = MachineId(machineId)
        ownScope.launch {
            prefsStorage.save(id, value)
            prefs.value = prefs.value + (id to value)
            debug.record(
                Category.Machines,
                "prefs saved",
                machine = currentMachine(id)?.name ?: id.value,
                data = buildJsonObject {
                    put("mode", value.mode.name)
                    put("hasDirectAddress", value.directUrl != null)
                },
            )
            if (live) currentMachine(id)?.let { open(it) }
        }
    }

    /** Restarts a paused Droid Computer, then reconnects until its daemon answers. */
    fun wake(machineId: String) {
        val id = MachineId(machineId)
        ownScope.launch {
            val current = synchronized(closeLock) { if (closed) null else session } ?: return@launch
            if (id in waking.value) return@launch
            val machine = currentMachine(id) ?: return@launch
            debug.record(Category.Machines, "wake started", machine = machine.name)
            dispose(id)
            waking.value += id
            val job = current.launchHeld(Hold.once { waking.update { it - id } }) { wakeAndConnect(machine) }
            val drop = synchronized(closeLock) {
                if (closed || session !== current) {
                    true
                } else {
                    jobs[id] = job
                    false
                }
            }
            if (drop) job.cancel()
        }
    }

    /**
     * Keeps a Droid Computer from pausing while a session on it is on screen: `POST
     * /api/v0/computers/{id}/activity` once its connection is ready, then every [activityInterval]
     * while it stays ready. A paused computer is not woken by this, and a BYOM machine has no idle
     * clock, so it gets nothing. Call the returned function when the screen goes.
     */
    fun keepAwake(machineId: String): () -> Unit {
        if (synchronized(closeLock) { closed }) return {}
        val id = MachineId(machineId)
        val job = ownScope.launch {
            val machine = machines.first { list -> list.any { it.machine.id == machineId } }.first { it.machine.id == machineId }.machine
            if (machine.kind != Kind.MANAGED) return@launch
            while (true) {
                readyConnections.first { id in it }
                recordActivity(machine)
                delay(activityInterval)
            }
        }
        return { job.cancel() }
    }

    private suspend fun recordActivity(machine: Machine) {
        val credential = credentials.freshCredential(forceRefresh = false) ?: return
        when (val outcome = runRpcOutcome { restFor(credential.bearer).recordActivity(machine.id) }) {
            is RpcOutcome.Ok -> debug.record(
                Category.Machines,
                "activity sent",
                machine = machine.name,
                data = buildJsonObject { put("lastActiveAt", outcome.value.lastActiveAt) },
            )
            is RpcOutcome.NotFound, is RpcOutcome.AuthRejected, is RpcOutcome.Refused, is RpcOutcome.Transient -> debug.record(
                Category.Machines,
                "activity failed",
                machine = machine.name,
                data = buildJsonObject { put("message", outcome.describeFailure()) },
                error = outcome.causeOrNull(),
            )
        }
    }

    fun dismissNotice() {
        _notice.value = null
    }

    private fun sync() {
        val started = synchronized(closeLock) {
            if (closed) return
            if (live) {
                val current = session ?: CoroutineScope(ownScope.coroutineContext + SupervisorJob(ownScope.coroutineContext.job)).also {
                    debug.record(Category.Machines, "session started", data = buildJsonObject {
                        put("foreground", foreground)
                    })
                }
                session = current
                current
            } else {
                null
            }
        }
        if (started != null) {
            started.launch { load() }
        } else {
            val ended = synchronized(closeLock) {
                if (closed) return
                session.also { session = null }
            }
            if (ended != null) {
                debug.record(Category.Machines, "session ended", data = buildJsonObject {
                    put("foreground", foreground)
                })
                ended.cancel()
            }
            closeAll()
        }
    }

    private suspend fun load(reopen: Boolean = false) {
        val credential = credentials.freshCredential(forceRefresh = false) ?: return
        debug.record(Category.Machines, "load started")
        try {
            val loaded = restFor(credential.bearer).listComputers().filter { it.id.isNotBlank() }
            synchronized(closeLock) {
                if (closed) return
                computers.value = loaded
                _loaded.value = true
                _notice.value = null
            }
            debug.record(Category.Machines, "load ok", data = buildJsonObject { put("machines", loaded.size) })
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            debug.record(Category.Machines, "load failed", data = buildJsonObject { put("message", describe(e)) }, error = e)
            showNotice("Could not load machines. ${describe(e)}")
        }
        val current = mergeMachines(computers.value, prefs.value)
        val ids = current.map { MachineId(it.id) }.toSet()
        val (staleIds, toOpen) = synchronized(closeLock) {
            if (closed) return
            val currentLinks = links.value
            val stale = (jobs.keys + currentLinks.keys).filter { it !in ids }
            val opening = current.filter { machine ->
                val key = MachineId(machine.id)
                val link = currentLinks[key]
                if (jobs[key]?.isActive == true) return@filter false
                link == null || reopen && link.connection.state.value.let { it is ConnectionState.Offline || it is ConnectionState.Backoff }
            }
            stale to opening
        }
        staleIds.forEach(::dispose)
        toOpen.forEach { open(it) }
    }

    /** Coming back to the front, a connection waiting out its backoff tries again at once. */
    private fun retryBackedOff() {
        for (link in links.value.values) {
            if (link.connection.state.value is ConnectionState.Backoff) link.connectIfLive()
        }
    }

    private fun currentMachine(id: MachineId): Machine? = mergeMachines(computers.value, prefs.value).firstOrNull { it.id == id.value }

    /*
     * Cancelling a session stops a call that would have succeeded, but a failure or a timeout that
     * was already on its way still reaches the caller, which may catch it and carry on. open,
     * attach, and showNotice are where such a caller acts, so each first checks that its session
     * is still running.
     */

    private suspend fun showNotice(text: String) {
        currentCoroutineContext().ensureActive()
        synchronized(closeLock) {
            if (!closed) _notice.value = text
        }
    }

    private suspend fun open(machine: Machine, afterRefresh: Boolean = false) {
        currentCoroutineContext().ensureActive()
        val current = synchronized(closeLock) { if (closed) null else session } ?: return
        val id = MachineId(machine.id)
        dispose(id)
        val job = current.launch { establish(machine, afterRefresh) }
        val drop = synchronized(closeLock) {
            if (closed || session !== current) {
                true
            } else {
                jobs[id] = job
                false
            }
        }
        if (drop) job.cancel()
    }

    /** Connects [machine], settling Auto on one endpoint, and returns the connection it kept. */
    private suspend fun establish(machine: Machine, afterRefresh: Boolean = false): DaemonConnection? {
        val credential = credentials.freshCredential(forceRefresh = false) ?: return null
        val id = MachineId(machine.id)
        val endpoints = endpointsFor(machine, credential.bearer)
        debug.record(Category.Machines, "open", machine = machine.name, data = buildJsonObject {
            put("mode", machine.mode.name)
            put("endpoint", describeEndpoint(endpoints.first()))
        })
        var endpoint = endpoints.first()
        var connection = attach(id, endpoint, credential)
        if (endpoints.size > 1) {
            val settled = withTimeoutOrNull(autoDirectTimeout) {
                connection.state.first { it is ConnectionState.Ready || it is ConnectionState.Backoff || it is ConnectionState.Offline }
            }
            if (settled !is ConnectionState.Ready) {
                debug.record(Category.Machines, "auto falling back to relay", machine = machine.name, data = buildJsonObject {
                    put("settled", settled?.let(::stateLabel) ?: "timeout")
                })
                endpoint = endpoints[1]
                connection = attach(id, endpoint, credential)
            }
        }
        debug.record(Category.Machines, "establish outcome", machine = machine.name, data = buildJsonObject {
            put("endpoint", describeEndpoint(endpoint))
            put("state", stateLabel(connection.state.value))
        })
        if (credential is Credential.WorkOs) retryRejectedToken(id, connection, afterRefresh)
        if (endpoints.size > 1) chooseAgainWhenItDrops(id, connection)
        return connection
    }

    /**
     * Auto picked [connection]'s endpoint on the network the phone was on. Once it has been Ready and
     * then drops into backoff, the phone may have moved, so Auto chooses again. A connection that was
     * never Ready keeps backing off, so two dead endpoints cannot make a loop of choices.
     */
    private fun chooseAgainWhenItDrops(id: MachineId, connection: DaemonConnection) {
        val link = links.value[id]?.takeIf { it.connection === connection } ?: return
        val session = session ?: return
        link.scope.launch {
            var wasReady = false
            connection.state.first { state ->
                if (state is ConnectionState.Ready) wasReady = true
                wasReady && state is ConnectionState.Backoff
            }
            session.launch {
                if (links.value[id]?.connection !== connection || id in waking.value) return@launch
                val machine = currentMachine(id) ?: return@launch
                debug.record(Category.Machines, "auto choosing again", machine = machine.name)
                open(machine)
            }
        }
    }

    private suspend fun attach(id: MachineId, endpoint: Endpoint, credential: Credential): DaemonConnection {
        currentCoroutineContext().ensureActive()
        disposeLink(id)
        val machine = currentMachine(id)?.name ?: id.value
        // The connection's reader loop lives as long as this scope, so it must be cancelled on dispose.
        val linkScope = CoroutineScope(SupervisorJob(ownScope.coroutineContext[Job]) + ioDispatcher)
        // The tracer may run under the connection lock; the journal only enqueues, never blocks.
        val connection = DaemonConnection(
            endpoint,
            credential.toDaemonCredential(),
            client,
            requests.handlersFor(id),
            linkScope,
            backoff = backoff,
            trace = { trace ->
                when (trace) {
                    is ConnectionTrace.Line -> debug.record(Category.Connection, trace.text, machine = machine)
                    is ConnectionTrace.Frame -> debug.record(
                        Category.Frame,
                        frameShape(trace.text),
                        machine = machine,
                        data = buildJsonObject { put("dir", if (trace.direction == FrameDirection.Up) "up" else "down") },
                    )
                }
            },
        )
        requests.follow(linkScope, id, connection)
        val link = Link(endpoint, connection, linkScope)
        val installed = synchronized(closeLock) {
            if (closed) {
                false
            } else {
                links.value = links.value + (id to link)
                true
            }
        }
        if (!installed) {
            link.dispose()
            throw CancellationException("account session closed")
        }
        link.connectIfLive()
        recheckWhileOffline(id, connection, linkScope)
        return connection
    }

    /**
     * A BYOM daemon can come up at any time and the relay does not say so, so a link that closed
     * with 4000 is reopened every [recheckInterval]. It lives in the link's scope, so a dispose or
     * the end of the session stops it, and it stands aside while a wake owns the machine. A paused
     * Droid Computer is left alone: each knock would hide its Wake button while it connects.
     */
    private fun recheckWhileOffline(id: MachineId, connection: DaemonConnection, linkScope: CoroutineScope) {
        val session = session ?: return
        if (currentMachine(id)?.kind != Kind.BYOM) return
        val offline = ConnectionState.Offline(OfflineReason.ComputerOffline)
        linkScope.launch {
            while (true) {
                connection.state.first { it == offline }
                delay(recheckInterval)
                session.launch {
                    if (links.value[id]?.connection !== connection || id in waking.value || connection.state.value != offline) return@launch
                    val machine = currentMachine(id) ?: return@launch
                    debug.record(Category.Machines, "recheck offline", machine = machine.name)
                    open(machine)
                }.join()
            }
        }
    }

    /**
     * A rejected WorkOS token has usually just expired. Refresh it and reconnect, unless this
     * connection already came from a refresh and never got in.
     */
    private fun retryRejectedToken(id: MachineId, connection: DaemonConnection, afterRefresh: Boolean) {
        val link = links.value[id]?.takeIf { it.connection === connection } ?: return
        val session = session ?: return
        link.scope.launch {
            var wasReady = false
            connection.state.first { state ->
                if (state is ConnectionState.Ready) wasReady = true
                state == ConnectionState.Offline(OfflineReason.AuthRejected)
            }
            if (afterRefresh && !wasReady) return@launch
            debug.record(Category.Machines, "token rejected, refreshing", machine = currentMachine(id)?.name ?: id.value)
            session.launch {
                if (links.value[id]?.connection !== connection) return@launch
                val fresh = credentials.freshCredential(forceRefresh = true)
                if (fresh == null || links.value[id]?.connection !== connection) {
                    debug.record(Category.Machines, "token retry abandoned", machine = currentMachine(id)?.name ?: id.value)
                    return@launch
                }
                debug.record(Category.Machines, "token retry reconnecting", machine = currentMachine(id)?.name ?: id.value)
                currentMachine(id)?.let { open(it, afterRefresh = true) }
            }
        }
    }

    private suspend fun wakeAndConnect(machine: Machine) {
        val credential = credentials.freshCredential(forceRefresh = false) ?: return
        var unanswered: SocketTimeoutException? = null
        try {
            restFor(credential.bearer).restartComputer(machine.id)
            debug.record(Category.Machines, "wake restart ok", machine = machine.name)
        } catch (e: CancellationException) {
            throw e
        } catch (e: SocketTimeoutException) {
            // Factory carries on with a restart the call stopped waiting for, so the computer may still be starting.
            debug.record(Category.Machines, "wake restart timed out, still starting", machine = machine.name, error = e)
            unanswered = e
        } catch (e: Exception) {
            debug.record(Category.Machines, "wake restart failed", machine = machine.name, data = buildJsonObject { put("message", describe(e)) }, error = e)
            failWake(machine, e)
            establish(machine)
            return
        }
        // The relay keeps answering 4000 until the daemon inside has booted, so keep knocking.
        withTimeoutOrNull(wakeTimeout) {
            while (true) {
                val connection = establish(machine) ?: return@withTimeoutOrNull
                val settled = connection.state.first { it is ConnectionState.Ready || it is ConnectionState.Offline }
                if (settled != ConnectionState.Offline(OfflineReason.ComputerOffline)) {
                    debug.record(Category.Machines, "wake connected", machine = machine.name, data = buildJsonObject {
                        put("state", stateLabel(settled))
                    })
                    return@withTimeoutOrNull
                }
                delay(wakeRetry)
            }
        }
        // A connect timeout looks like a slow restart, so only a computer that never connects tells them apart.
        if (unanswered != null && links.value[MachineId(machine.id)]?.connection?.state?.value !is ConnectionState.Ready) failWake(machine, unanswered)
    }

    /** Shows why [machine] did not wake until it is Connected, through this wake or any later one. */
    private suspend fun failWake(machine: Machine, e: Exception) {
        val notice = "Could not wake ${machine.name}. ${describe(e)}"
        val id = MachineId(machine.id)
        showNotice(notice)
        session?.launch {
            combine(_notice, readyConnections) { shown, ready -> shown != notice || id in ready }.first { it }
            _notice.compareAndSet(notice, null)
        }
    }

    private fun closeAll() {
        val ids = synchronized(closeLock) { (jobs.keys + links.value.keys).toList() }
        if (ids.isNotEmpty()) debug.record(Category.Machines, "all connections closed", data = buildJsonObject { put("count", ids.size) })
        ids.forEach(::dispose)
    }

    private fun dispose(id: MachineId) {
        val job = synchronized(closeLock) { jobs.remove(id) }
        job?.cancel()
        disposeLink(id)
    }

    private fun disposeLink(id: MachineId) {
        val link = synchronized(closeLock) {
            val existing = links.value[id] ?: return
            links.value = links.value - id
            existing
        }
        debug.record(Category.Machines, "connection disposed", machine = currentMachine(id)?.name ?: id.value)
        link.dispose()
    }

    private fun describe(e: Exception): String = when (e) {
        is FactoryRestException -> "Factory returned HTTP ${e.status}."
        is IOException -> "Check your connection."
        else -> e.message ?: e.javaClass.simpleName
    }

    /** A relay URL carries no token (it travels in `relay.authenticate`); a direct URL never has one. */
    private fun describeEndpoint(endpoint: Endpoint): String = when (endpoint) {
        is Endpoint.Relay -> {
            // HttpUrl only knows http(s), and a ws(s) URL is otherwise the same shape.
            val url = endpoint.url.replaceFirst(Regex("^ws", RegexOption.IGNORE_CASE), "http").toHttpUrlOrNull()
            if (url != null) "relay ${url.host}${url.encodedPath}" else "relay"
        }
        is Endpoint.Direct -> "direct ${endpoint.url}"
    }

    // An unanswered request stays pending for a client that can answer it, where an error reply
    // could count as a denial.
    private object NoAnswers : ServerRequestBroker, ServerRequestHandlers {
        override fun handlersFor(machineId: MachineId) = this

        override fun follow(scope: CoroutineScope, machineId: MachineId, connection: DaemonConnection) = Unit

        override suspend fun onPermission(request: PermissionRequest) = awaitCancellation()

        override suspend fun onAskUser(request: AskUserRequest) = awaitCancellation()
    }

    companion object {
        /** Direct `daemon.authenticate` measured 0.41 to 0.47 s on the LAN, so 3 s leaves room for Tailscale. */
        val AUTO_DIRECT_TIMEOUT = 3.seconds

        /** A wake took 12.6 s from paused. */
        val WAKE_TIMEOUT = 90.seconds
        val WAKE_RETRY = 3.seconds

        /** How often a machine the relay calls not connected is tried again. */
        val RECHECK_INTERVAL = 30.seconds

        /**
         * How often an open session tells Factory its Droid Computer is in use. The idle timeout is not
         * measured, so this stays well under any plausible one.
         */
        val ACTIVITY_INTERVAL = 5.minutes
    }
}
