package dev.parthd.android.machines

import dev.parthd.android.auth.Credential
import dev.parthd.android.auth.CredentialSource
import dev.parthd.android.auth.toDaemonCredential
import dev.parthd.protocol.AskUserRequest
import dev.parthd.protocol.Computer
import dev.parthd.protocol.ConnectionState
import dev.parthd.protocol.DaemonConnection
import dev.parthd.protocol.Endpoint
import dev.parthd.protocol.FactoryRest
import dev.parthd.protocol.FactoryRestException
import dev.parthd.protocol.OfflineReason
import dev.parthd.protocol.PermissionRequest
import dev.parthd.protocol.ServerRequestHandlers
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
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import java.io.IOException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * The machine list and one [DaemonConnection] per machine, open while the app is in the
 * foreground and signed in. [scope] must run on a single thread: the plain mutable fields
 * ([jobs], [foreground], [signedIn], [session]) are confined to it. The StateFlows are
 * thread-safe, so any thread may read them, and [dismissNotice] may clear the notice from any
 * thread.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class MachinesRepository(
    private val scope: CoroutineScope,
    private val client: OkHttpClient,
    private val credentials: CredentialSource,
    private val prefsStorage: MachinePrefsStorage,
    private val restFor: (String) -> FactoryRest = { FactoryRest(it, client) },
    private val autoDirectTimeout: Duration = AUTO_DIRECT_TIMEOUT,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    private class Link(val endpoint: Endpoint, val connection: DaemonConnection, val scope: CoroutineScope)

    private val computers = MutableStateFlow<List<Computer>>(emptyList())
    private val prefs = MutableStateFlow(prefsStorage.load())
    private val links = MutableStateFlow<Map<String, Link>>(emptyMap())
    private val waking = MutableStateFlow<Set<String>>(emptySet())
    private val jobs = mutableMapOf<String, Job>()
    private var foreground = false
    private var signedIn = false

    /**
     * Exists exactly while [live]. Loads, connects, wakes, and token retries run in it, so ending
     * the session cancels them before a late answer can land in the next session.
     */
    private var session: CoroutineScope? = null

    private val _loaded = MutableStateFlow(false)

    /** True once the first `GET /api/v0/computers` since sign-in has answered. */
    val loaded: StateFlow<Boolean> = _loaded.asStateFlow()

    private val _notice = MutableStateFlow<String?>(null)

    /** The last load or wake failure, in words for the user. */
    val notice: StateFlow<String?> = _notice.asStateFlow()

    private val connectionStates: Flow<Map<String, ConnectionState>> = links.flatMapLatest { map ->
        if (map.isEmpty()) {
            flowOf(emptyMap())
        } else {
            combine(map.map { (id, link) -> link.connection.state.map { id to it } }) { it.toMap() }
        }
    }

    val machines: StateFlow<List<MachineUi>> = combine(computers, prefs, connectionStates, waking) { list, saved, states, wakingIds ->
        val restStatus = list.associate { it.id to it.status }
        mergeMachines(list, saved).map { machine ->
            MachineUi(machine, machineStatus(machine.kind, restStatus.getValue(machine.id), states[machine.id]), machine.id in wakingIds)
        }
    }.stateIn(scope, SharingStarted.Eagerly, emptyList())

    private val live get() = foreground && signedIn

    fun prefsFor(machineId: String): MachinePrefs = prefs.value[machineId] ?: MachinePrefs()

    /** The endpoint the machine's connection uses now, for the machine screen. */
    fun endpointOf(machineId: String): Endpoint? = links.value[machineId]?.endpoint

    fun setForeground(value: Boolean) {
        scope.launch {
            foreground = value
            sync()
        }
    }

    fun setSignedIn(value: Boolean) {
        scope.launch {
            signedIn = value
            if (!value) {
                computers.value = emptyList()
                _loaded.value = false
                _notice.value = null
            }
            sync()
        }
    }

    fun refresh() {
        scope.launch { session?.launch { load() } }
    }

    fun savePrefs(machineId: String, value: MachinePrefs) {
        scope.launch {
            prefsStorage.save(machineId, value)
            prefs.value = prefs.value + (machineId to value)
            if (live) currentMachine(machineId)?.let { open(it) }
        }
    }

    /** Restarts a paused Droid Computer, then reconnects until its daemon answers. */
    fun wake(machineId: String) {
        scope.launch {
            val session = session ?: return@launch
            if (machineId in waking.value) return@launch
            val machine = currentMachine(machineId) ?: return@launch
            dispose(machineId)
            waking.value += machineId
            jobs[machineId] = session.launch {
                try {
                    wakeAndConnect(machine)
                } finally {
                    waking.value -= machineId
                }
            }
        }
    }

    fun dismissNotice() {
        _notice.value = null
    }

    private fun sync() {
        if (live) {
            val current = session ?: CoroutineScope(scope.coroutineContext + SupervisorJob(scope.coroutineContext.job))
            session = current
            current.launch { load() }
        } else {
            session?.cancel()
            session = null
            closeAll()
        }
    }

    private suspend fun load() {
        val credential = credentials.freshCredential(forceRefresh = false) ?: return
        try {
            computers.value = restFor(credential.bearer).listComputers()
            _loaded.value = true
            _notice.value = null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            showNotice("Could not load machines. ${describe(e)}")
        }
        val current = mergeMachines(computers.value, prefs.value)
        val ids = current.map { it.id }.toSet()
        (jobs.keys + links.value.keys).filter { it !in ids }.forEach(::dispose)
        current.filter { links.value[it.id] == null && jobs[it.id]?.isActive != true }.forEach { open(it) }
    }

    private fun currentMachine(id: String): Machine? = mergeMachines(computers.value, prefs.value).firstOrNull { it.id == id }

    /*
     * Cancelling a session stops a call that would have succeeded, but a failure or a timeout that
     * was already on its way still reaches the caller, which may catch it and carry on. open,
     * attach, and showNotice are where such a caller acts, so each first checks that its session
     * is still running.
     */

    private suspend fun showNotice(text: String) {
        currentCoroutineContext().ensureActive()
        _notice.value = text
    }

    private suspend fun open(machine: Machine, afterRefresh: Boolean = false) {
        currentCoroutineContext().ensureActive()
        val session = session ?: return
        dispose(machine.id)
        jobs[machine.id] = session.launch { establish(machine, afterRefresh) }
    }

    /** Connects [machine], settling Auto on one endpoint, and returns the connection it kept. */
    private suspend fun establish(machine: Machine, afterRefresh: Boolean = false): DaemonConnection? {
        val credential = credentials.freshCredential(forceRefresh = false) ?: return null
        val endpoints = endpointsFor(machine, credential.bearer)
        var connection = attach(machine.id, endpoints.first(), credential)
        if (endpoints.size > 1) {
            val settled = withTimeoutOrNull(autoDirectTimeout) {
                connection.state.first { it is ConnectionState.Ready || it is ConnectionState.Backoff || it is ConnectionState.Offline }
            }
            if (settled !is ConnectionState.Ready) connection = attach(machine.id, endpoints[1], credential)
        }
        if (credential is Credential.WorkOs) retryRejectedToken(machine.id, connection, afterRefresh)
        return connection
    }

    private suspend fun attach(id: String, endpoint: Endpoint, credential: Credential): DaemonConnection {
        currentCoroutineContext().ensureActive()
        disposeLink(id)
        // The connection's reader loop lives as long as this scope, so it must be cancelled on dispose.
        val linkScope = CoroutineScope(SupervisorJob() + ioDispatcher)
        val connection = DaemonConnection(endpoint, credential.toDaemonCredential(), client, NoAnswerHandlers, linkScope)
        links.value = links.value + (id to Link(endpoint, connection, linkScope))
        connection.connect()
        return connection
    }

    /**
     * A rejected WorkOS token has usually just expired. Refresh it and reconnect, unless this
     * connection already came from a refresh and never got in.
     */
    private fun retryRejectedToken(id: String, connection: DaemonConnection, afterRefresh: Boolean) {
        val link = links.value[id]?.takeIf { it.connection === connection } ?: return
        val session = session ?: return
        link.scope.launch {
            var wasReady = false
            connection.state.first { state ->
                if (state is ConnectionState.Ready) wasReady = true
                state == ConnectionState.Offline(OfflineReason.AuthRejected)
            }
            if (afterRefresh && !wasReady) return@launch
            session.launch {
                if (links.value[id]?.connection !== connection) return@launch
                credentials.freshCredential(forceRefresh = true) ?: return@launch
                if (links.value[id]?.connection !== connection) return@launch
                currentMachine(id)?.let { open(it, afterRefresh = true) }
            }
        }
    }

    private suspend fun wakeAndConnect(machine: Machine) {
        val credential = credentials.freshCredential(forceRefresh = false) ?: return
        try {
            restFor(credential.bearer).restartComputer(machine.id)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            showNotice("Could not wake ${machine.name}. ${describe(e)}")
            establish(machine)
            return
        }
        // The relay keeps answering 4000 until the daemon inside has booted, so keep knocking.
        withTimeoutOrNull(WAKE_TIMEOUT) {
            while (true) {
                val connection = establish(machine) ?: return@withTimeoutOrNull
                val settled = connection.state.first { it is ConnectionState.Ready || it is ConnectionState.Offline }
                if (settled != ConnectionState.Offline(OfflineReason.ComputerOffline)) return@withTimeoutOrNull
                delay(WAKE_RETRY)
            }
        }
    }

    private fun closeAll() {
        (jobs.keys + links.value.keys).toList().forEach(::dispose)
    }

    private fun dispose(id: String) {
        jobs.remove(id)?.cancel()
        disposeLink(id)
    }

    private fun disposeLink(id: String) {
        val link = links.value[id] ?: return
        link.connection.close()
        link.scope.cancel()
        links.value = links.value - id
    }

    private fun describe(e: Exception): String = when (e) {
        is FactoryRestException -> "Factory returned HTTP ${e.status}."
        is IOException -> "Check your connection."
        else -> e.message ?: e.javaClass.simpleName
    }

    // There is no approval UI yet. An unanswered request stays pending for a client that can
    // answer it, where an error reply could count as a denial.
    private object NoAnswerHandlers : ServerRequestHandlers {
        override suspend fun onPermission(request: PermissionRequest) = awaitCancellation()

        override suspend fun onAskUser(request: AskUserRequest) = awaitCancellation()
    }

    companion object {
        /** Direct `daemon.authenticate` measured 0.41 to 0.47 s on the LAN, so 3 s leaves room for Tailscale. */
        val AUTO_DIRECT_TIMEOUT = 3.seconds

        /** A wake took 12.6 s from paused. */
        val WAKE_TIMEOUT = 90.seconds
        val WAKE_RETRY = 3.seconds
    }
}
