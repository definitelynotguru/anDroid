package dev.parthd.android.missions

import dev.parthd.android.Hold
import dev.parthd.android.MachineId
import dev.parthd.android.SessionKey
import dev.parthd.android.launchHeld
import dev.parthd.android.chat.MissionSettingsLoss
import dev.parthd.android.chat.describe
import dev.parthd.android.chat.missionSettingsLost
import dev.parthd.android.chat.missionSettingsSent
import dev.parthd.android.chat.missionSettingsTurn
import dev.parthd.android.chat.sessionGone
import dev.parthd.android.debug.Category
import dev.parthd.android.debug.DebugLog
import dev.parthd.protocol.DaemonMethods
import dev.parthd.protocol.KillWorkerSessionParams
import dev.parthd.protocol.MissionSettings
import dev.parthd.protocol.NoParams
import dev.parthd.protocol.ReadyStretch
import dev.parthd.protocol.SessionEvent
import dev.parthd.protocol.UpdateSessionSettingsParams
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.IOException
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

data class MissionSettingsState(
    /** The session's values plus every change not answered yet, in tap order. Null until known. */
    val settings: MissionSettings? = null,
    /** The daemon's reason for the last refused change, cleared by the next change. */
    val refused: String? = null,
    /**
     * False while [settings] are the user's defaults. A change waits for the session's own values,
     * since a model pick keeps or replaces the level it is shown.
     */
    val fromSession: Boolean = false,
    /** Why the load's put back never landed, while the session runs on the user's defaults. Cleared by the next change. */
    val notRestored: String? = null,
    /** Why the session cannot load, once its load found no such session on the machine. The sheet shows it in place of the settings. */
    val gone: String? = null,
)

/**
 * Stop worker and Mission settings for one orchestrator. load_session carries mission settings only
 * once the proposal is accepted, so [followSettings] reads them from the `settings_updated` echo of
 * an empty `missionSettings` update, showing the user's defaults until the echo lands.
 */
class MissionControls(
    val machineId: MachineId,
    private val orchestratorId: String,
    private val connections: StateFlow<Map<MachineId, ReadyStretch>>,
    private val scope: CoroutineScope,
    private val debug: DebugLog = DebugLog.None,
    private val stopSettle: Duration = STOP_SETTLE,
    private val readRetry: Duration = READ_RETRY,
) {
    private val key = SessionKey(machineId, orchestratorId)
    private val _settings = MutableStateFlow(MissionSettingsState())
    val settings: StateFlow<MissionSettingsState> = _settings.asStateFlow()

    private val _stopping = MutableStateFlow<Set<SessionKey>>(emptySet())

    /**
     * Workers with a stop in flight, or accepted within the last [stopSettle]. The failed entry
     * normally lands well inside it; a worker still running after it can be stopped again.
     */
    val stopping: StateFlow<Set<SessionKey>> = _stopping.asStateFlow()

    private val _stopFailures = MutableStateFlow<Map<SessionKey, String>>(emptyMap())

    /** Why the last stop of each worker failed. */
    val stopFailures: StateFlow<Map<SessionKey, String>> = _stopFailures.asStateFlow()

    private val lock = Any()
    private var confirmed: MissionSettings? = null
    private var fromSession = false
    private var defaults: MissionSettings? = null

    // Defaults from an earlier attachment may have changed while the machine was away.
    private var defaultsCurrent = false
    private var lossSeen: MissionSettingsLoss? = null
    private var lossAwaitsDefaults = false
    private var notRestored: String? = null
    private var gone: String? = null
    private val pending = ArrayDeque<MissionSettings>()
    private val sender = Mutex()

    /** True while a settings change has not been answered yet or a stop is in [stopping]. */
    val busy: Boolean get() = synchronized(lock) { pending.isNotEmpty() } || _stopping.value.isNotEmpty()

    private fun stretch(): ReadyStretch = connections.value[machineId] ?: throw IOException("The machine is not connected.")

    fun stopWorker(workerSessionId: String) {
        val workerKey = SessionKey(machineId, workerSessionId)
        val first = _stopping.getAndUpdateSet(workerKey)
        if (!first) return
        _stopFailures.update { it - workerKey }
        val failure = AtomicReference<String?>(null)
        scope.launchHeld(
            Hold.once {
                _stopping.update { it - workerKey }
                failure.get()?.let { message -> _stopFailures.update { it + (workerKey to message) } }
            },
        ) {
            try {
                stretch().call(DaemonMethods.KillWorkerSession, KillWorkerSessionParams(orchestratorId, workerSessionId))
                delay(stopSettle)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                debug.record(Category.Sessions, "kill_worker_session failed", data = buildJsonObject { put("message", describe(e)) }, error = e)
                failure.set(describe(e))
            }
        }
    }

    /** Follows the session's mission settings on each ready stretch until cancelled, as while the sheet shows. */
    suspend fun followSettings() {
        connections.map { it[machineId] }.distinctUntilChanged().collectLatest { stretch ->
            if (stretch == null) return@collectLatest
            val connection = stretch.connection
            synchronized(lock) { defaultsCurrent = false }
            stretch.whileActive {
                val echoed = CompletableDeferred<Unit>()
                launch(start = CoroutineStart.UNDISPATCHED) { missionSettingsLost(connection, key).collect(::lost) }
                launch(start = CoroutineStart.UNDISPATCHED) {
                    connection.events.collect { event ->
                        if (event is SessionEvent.SettingsUpdated && event.sessionId == orchestratorId) {
                            event.settings.missionSettings?.let {
                                confirm(it, session = true)
                                echoed.complete(Unit)
                            }
                        }
                    }
                }
                launch {
                    optional("get_default_settings") { stretch.call(DaemonMethods.GetDefaultSettings, NoParams) }
                        ?.missionSettings?.let { confirm(it, session = false) }
                }
                // The echo reaches only connections that loaded the session, so a read sent before this
                // stretch's load_session is refused or answers {} unseen, and is sent again. A gone session
                // is refused the same way, so only the load's own answer ends the reads.
                sessionGone(connection, key).collectLatest { reason ->
                    synchronized(lock) {
                        gone = reason
                        show(refused = _settings.value.refused)
                    }
                    while (reason == null && !echoed.isCompleted) {
                        optional("mission settings read") {
                            stretch.call(DaemonMethods.UpdateSessionSettings, UpdateSessionSettingsParams(orchestratorId, missionSettings = MissionSettings()))
                        }
                        withTimeoutOrNull(readRetry) { echoed.await() }
                    }
                }
            }
        }
    }

    /** Shown at once and sent in tap order; a refusal drops only its own change. False until the session's values are known. */
    fun change(patch: MissionSettings): Boolean {
        val seen = synchronized(lock) {
            if (confirmed == null || !fromSession) return false
            pending.addLast(patch)
            show(refused = null)
            lossSeen
        }
        // Undispatched, so each change queues on the mutex in tap order before this returns.
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            sender.withLock {
                val refusal = try {
                    val connection = stretch().connection
                    missionSettingsTurn(connections, key).withLock {
                        // Before the send, so a give up the sheet has not seen yet cannot land after this change's echo.
                        lost(missionSettingsLost(connection, key).value)
                        connection.call(DaemonMethods.UpdateSessionSettings, UpdateSessionSettingsParams(orchestratorId, missionSettings = patch))
                        missionSettingsSent(connections, key, patch)
                    }
                    null
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    debug.record(Category.Sessions, "mission settings change failed", data = buildJsonObject { put("message", describe(e)) }, error = e)
                    describe(e)
                }
                synchronized(lock) {
                    pending.removeFirst()
                    if (refusal == null) {
                        confirmed = confirmed?.overlaid(patch)
                        // A give up this change first saw in its turn left the other fields on defaults the user never chose.
                        if (lossSeen === seen) notRestored = null
                    }
                    show(refused = refusal ?: _settings.value.refused)
                }
            }
        }
        return true
    }

    /** The defaults stand in only until the session's own values arrive. */
    private fun confirm(values: MissionSettings, session: Boolean) = synchronized(lock) {
        if (!session) {
            defaults = values
            defaultsCurrent = true
        }
        if (!session && fromSession && !lossAwaitsDefaults) return@synchronized
        fromSession = fromSession || session || lossAwaitsDefaults
        lossAwaitsDefaults = false
        confirmed = values
        show(refused = _settings.value.refused)
    }

    /** A load's drop sends no echo, so a put back given up leaves the session on the user's defaults. */
    private fun lost(loss: MissionSettingsLoss?) = synchronized(lock) {
        if (loss == null) {
            notRestored = null
        } else if (loss !== lossSeen) {
            lossSeen = loss
            notRestored = loss.reason
            val fallback = defaults
            lossAwaitsDefaults = !defaultsCurrent
            if (fallback != null) {
                confirmed = fallback
                fromSession = true
            }
        }
        show(refused = _settings.value.refused)
    }

    /** Call with [lock] held. */
    private fun show(refused: String?) {
        val shown = confirmed?.let { pending.fold(it) { settings, patch -> settings.overlaid(patch) } }
        _settings.value = MissionSettingsState(shown, refused, fromSession, notRestored, gone)
    }

    private suspend fun <T> optional(what: String, block: suspend () -> T): T? = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        debug.record(Category.Sessions, "$what failed", data = buildJsonObject { put("message", describe(e)) }, error = e)
        null
    }
}

private val READ_RETRY = 2.seconds
private val STOP_SETTLE = 10.seconds

/** Adds [item], true when it was not there yet. */
private fun <T> MutableStateFlow<Set<T>>.getAndUpdateSet(item: T): Boolean {
    while (true) {
        val current = value
        if (item in current) return false
        if (compareAndSet(current, current + item)) return true
    }
}
