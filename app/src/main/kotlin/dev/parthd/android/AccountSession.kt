package dev.parthd.android

import android.annotation.SuppressLint
import android.content.Context
import dev.parthd.android.auth.AccountLifecycle
import dev.parthd.android.auth.Credential
import dev.parthd.android.auth.CredentialSource
import dev.parthd.android.auth.accountId
import dev.parthd.android.automations.AutomationsRepository
import dev.parthd.android.chat.ApprovalsBroker
import dev.parthd.android.chat.ChatSessions
import dev.parthd.android.chat.FirstTurnStorage
import dev.parthd.android.chat.FirstTurnStore
import dev.parthd.android.debug.Category
import dev.parthd.android.debug.DebugLog
import dev.parthd.android.machines.FolderChecks
import dev.parthd.android.machines.MachinePrefsStorage
import dev.parthd.android.machines.MachinesRepository
import dev.parthd.android.missions.MissionCreator
import dev.parthd.android.missions.MissionsRepository
import dev.parthd.android.notify.Notifier
import dev.parthd.android.sessions.RestHostedSearch
import dev.parthd.android.sessions.SessionKey
import dev.parthd.android.sessions.SessionSearch
import dev.parthd.android.sessions.SessionsRepository
import dev.parthd.android.sessions.UnreadSessions
import dev.parthd.android.sessions.UnreadStorage
import dev.parthd.android.sessions.UnreadStore
import dev.parthd.android.settings.SessionDefaultsEditor
import dev.parthd.android.workstreams.WorkstreamsRepository
import dev.parthd.protocol.FactoryRest
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient

class AccountStorage(
    val firstTurns: FirstTurnStorage,
    val unread: UnreadStorage,
    private val clearAllTransaction: (() -> Boolean)? = null,
) {
    fun clearUnread(): Boolean = unread.save(emptySet())

    fun clearAll(): Boolean {
        clearAllTransaction?.let { return it() }
        val previous = firstTurns.load()
        if (!firstTurns.save(emptyList())) return false
        if (!unread.save(emptySet())) {
            if (previous.isNotEmpty()) firstTurns.save(previous)
            return false
        }
        return true
    }

    companion object {
        private const val PREFS_NAME = "account_storage"

        // KTX SharedPreferences.edit(commit = true) returns Unit and discards commit()'s boolean result.
        @SuppressLint("UseKtx")
        fun android(context: Context): AccountStorage {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            return AccountStorage(
                firstTurns = FirstTurnStore(prefs),
                unread = UnreadStore(prefs),
                clearAllTransaction = {
                    val editor = prefs.edit()
                    editor.remove(FirstTurnStore.TURNS)
                    editor.remove(UnreadStore.SESSIONS)
                    editor.remove(UnreadStore.ACCOUNT)
                    editor.commit()
                },
            )
        }

        fun memory(): AccountStorage {
            val firstTurns = FirstTurnStorage.Memory()
            val unread = UnreadStorage.Memory()
            return AccountStorage(
                firstTurns = firstTurns,
                unread = unread,
                clearAllTransaction = { firstTurns.save(emptyList()) && unread.save(emptySet()) },
            )
        }
    }
}

private class SessionCredentials(
    private val accountId: String,
    private val upstream: CredentialSource,
    private val isOpen: () -> Boolean,
) : CredentialSource {
    override suspend fun freshCredential(forceRefresh: Boolean): Credential? {
        if (!isOpen()) return null
        val credential = upstream.freshCredential(forceRefresh) ?: return null
        if (!isOpen()) return null
        return credential.takeIf { it.accountId() == accountId }
    }
}

/**
 * Every account-scoped repository, connection, and coroutine for one signed-in account.
 * Created on sign-in or signed-in restore, and torn down synchronously by [close] on sign-out,
 * credential expiry, or account switch.
 */
class AccountSession(
    val accountId: String,
    context: Context,
    upstreamCredentials: CredentialSource,
    client: OkHttpClient,
    private val storage: AccountStorage,
    prefsStorage: MachinePrefsStorage,
    foreground: StateFlow<Boolean>,
    serviceHeld: StateFlow<Boolean>,
    serviceTracker: Notifier.ServiceTracker,
    private val debug: DebugLog = DebugLog.None,
    baseUrl: String = "https://api.factory.ai",
    restFor: (String) -> FactoryRest = { FactoryRest(it, client, baseUrl) },
) {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private val closeLock = Any()

    @Volatile
    private var closed = false

    val isClosed: Boolean get() = closed

    val credentials: CredentialSource = SessionCredentials(accountId, upstreamCredentials) { !closed }

    val approvals = ApprovalsBroker()

    val machines = MachinesRepository(
        scope = childScope(Dispatchers.Default.limitedParallelism(1)),
        client = client,
        credentials = credentials,
        prefsStorage = prefsStorage,
        restFor = restFor,
        debug = debug,
        requests = approvals,
        initialForeground = foreground.value,
        initialHeld = serviceHeld.value,
    )

    private val machineNames = machines.machines.map { list -> list.associate { it.machine.id to it.machine.name } }

    val search = SessionSearch(
        scope = childScope(Dispatchers.Default),
        connections = machines.readyConnections,
        debug = debug,
        machines = machines.machines.map { list -> list.map { it.machine } }.stateIn(scope, SharingStarted.Eagerly, emptyList()),
        hosted = RestHostedSearch(credentials, client, baseUrl),
    )

    val sessions = SessionsRepository(
        scope = childScope(Dispatchers.Default.limitedParallelism(1)),
        connections = machines.readyConnections,
        machineNames = machineNames,
        debug = debug,
        onArchiveChanged = search::archived,
    )

    val unread = UnreadSessions(
        scope = childScope(Dispatchers.Default.limitedParallelism(1)),
        sessions = sessions.state,
        foreground = foreground,
        storage = storage.unread,
        accountId = accountId,
    )

    val missions = MissionsRepository(
        scope = childScope(Dispatchers.Default.limitedParallelism(1)),
        connections = machines.readyConnections,
        machineNames = machineNames,
        debug = debug,
    )

    val newMission = MissionCreator(
        scope = childScope(Dispatchers.Default),
        connections = machines.readyConnections,
        credentials = credentials,
        debug = debug,
        onTurnStarted = { notifier.turnStarted() },
    )

    val folders = FolderChecks(
        scope = childScope(Dispatchers.Default),
        connections = machines.readyConnections,
        debug = debug,
    )

    val chats = ChatSessions(
        scope = childScope(Dispatchers.Default),
        connections = machines.readyConnections,
        credentials = credentials,
        broker = approvals,
        debug = debug,
        onTurnStarted = { notifier.turnStarted() },
        onLeftWorking = { machineId, sessionId -> unread.closedWhileWorking(SessionKey(machineId, sessionId)) },
        onRenamed = { machineId, sessionId, title ->
            sessions.markRenamed(machineId, sessionId, title)
            search.renamed(machineId, sessionId, title)
        },
        onArchived = { machineId, sessionId, archivedAt ->
            sessions.markArchived(machineId, sessionId, archivedAt)
            search.archived(machineId, sessionId, archivedAt)
        },
        onForked = { machineId, sessionId, title, cwd ->
            sessions.markForked(machineId, sessionId, title, cwd)
            sessions.refresh()
        },
        firstTurns = storage.firstTurns,
        accountId = accountId,
    )

    val sessionDefaults = SessionDefaultsEditor(
        scope = childScope(Dispatchers.Default),
        connections = machines.readyConnections,
        debug = debug,
    )

    val workstreams = WorkstreamsRepository(
        scope = childScope(Dispatchers.IO),
        credentials = credentials,
        client = client,
        baseUrl = baseUrl,
        debug = debug,
    )

    val automations = AutomationsRepository(
        scope = childScope(Dispatchers.IO),
        credentials = credentials,
        client = client,
        baseUrl = baseUrl,
        debug = debug,
    )

    val notifier: Notifier = Notifier(
        context = context,
        scope = childScope(Dispatchers.Main.immediate),
        sessions = sessions.state,
        broker = approvals,
        foreground = foreground,
        loadSession = { machineId, sessionId -> chats.openInBackground(machineId, sessionId) },
        releaseSession = chats::release,
        debug = debug,
        tracker = serviceTracker,
    )

    init {
        scope.launch { foreground.collect(machines::setForeground) }
        scope.launch { serviceHeld.collect(machines::setHeld) }
    }

    /**
     * Closes every repository and cancels [scope] synchronously.
     * When [purgeStorage] is true (explicit sign-out), erasing persisted account storage must commit
     * atomically before any state is modified; returns false without closing anything on failure.
     */
    fun close(purgeStorage: Boolean): Boolean = synchronized(closeLock) {
        if (closed) return true
        if (purgeStorage) {
            if (!chats.close(purge = true, commitPurge = { unread.close(purge = true, commitPurge = storage::clearAll) })) return false
        } else {
            chats.close(purge = false)
        }
        closed = true
        safely("workstreams") { workstreams.close() }
        safely("automations") { automations.close() }
        safely("session_defaults") { sessionDefaults.close() }
        safely("new_mission") { newMission.close() }
        safely("search") { search.close() }
        safely("folders") { folders.close() }
        if (!purgeStorage) {
            safely("unread") {
                if (!unread.close(purge = true, failClosed = false)) {
                    debug.record(Category.Auth, "unread close purge failed")
                }
            }
        }
        safely("sessions") { sessions.close() }
        safely("missions") { missions.close() }
        safely("machines") { machines.close() }
        safely("approvals") { approvals.close() }
        safely("notifier") { notifier.close() }
        scope.cancel()
        true
    }

    private fun childScope(dispatcher: CoroutineDispatcher) =
        CoroutineScope(SupervisorJob(scope.coroutineContext.job) + dispatcher)

    private inline fun safely(component: String, block: () -> Unit) {
        try {
            block()
        } catch (e: Exception) {
            debug.record(Category.Auth, "account session close failed", data = buildJsonObject { put("component", component) }, error = e)
        }
    }
}

/** Sole owner of the active [AccountSession], driven synchronously by [AuthController]. */
class AccountSessions(
    private val storage: AccountStorage,
    private val factory: (accountId: String, credentials: CredentialSource) -> AccountSession,
    private val debug: DebugLog = DebugLog.None,
) : AccountLifecycle {
    private val _current = MutableStateFlow<AccountSession?>(null)
    val current: StateFlow<AccountSession?> = _current.asStateFlow()

    override fun onSignedIn(credential: Credential, credentials: CredentialSource) {
        val accountId = credential.accountId()
        val previous = _current.value
        if (previous != null) {
            if (previous.accountId == accountId && !previous.isClosed) return
            previous.close(purgeStorage = false)
        }
        _current.value = factory(accountId, credentials)
    }

    override fun onSignOut(): Boolean {
        val active = _current.value
        if (active != null) {
            try {
                if (!active.close(purgeStorage = true)) return false
                _current.value = null
                return true
            } catch (e: Exception) {
                if (active.isClosed) _current.value = null
                throw e
            }
        }
        if (!storage.clearAll()) {
            debug.record(Category.Auth, "account storage sign-out commit failed")
            return false
        }
        return true
    }

    override fun onExpired() {
        val active = _current.value ?: return
        active.close(purgeStorage = false)
        _current.value = null
    }

    override fun onRestoredSignedOut() {
        storage.clearUnread()
    }
}
