package dev.parthd.android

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
import dev.parthd.android.chat.SessionDraftStore
import dev.parthd.android.debug.Category
import dev.parthd.android.debug.DebugLog
import dev.parthd.android.machines.FolderChecks
import dev.parthd.android.machines.MachinePrefsStorage
import dev.parthd.android.machines.MachinesRepository
import dev.parthd.android.missions.MissionCreator
import dev.parthd.android.missions.MissionsRepository
import dev.parthd.android.notify.Notifier
import dev.parthd.android.sessions.RestHostedSearch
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
) {
    /** Durably removes records foreign to [accountId]; adopts untagged legacy records only on vault restore. */
    fun prepareForAccount(accountId: String, adoptLegacy: Boolean): Boolean =
        unread.prepare(accountId, adoptLegacy) && firstTurns.prepare(accountId, adoptLegacy)

    companion object {
        fun android(context: Context): AccountStorage = AccountStorage(
            firstTurns = FirstTurnStore(context),
            unread = UnreadStore(context),
        )

        fun memory(): AccountStorage = AccountStorage(
            firstTurns = FirstTurnStorage.Memory(),
            unread = UnreadStorage.Memory(),
        )
    }
}

private class SessionCredentials(
    private val upstream: CredentialSource,
    private val isOpen: () -> Boolean,
) : CredentialSource {
    override suspend fun freshCredential(forceRefresh: Boolean): Credential? {
        if (!isOpen()) return null
        val credential = upstream.freshCredential(forceRefresh) ?: return null
        return credential.takeIf { isOpen() }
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
    storage: AccountStorage,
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

    val credentials: CredentialSource = SessionCredentials(upstreamCredentials) { !closed }

    val approvals = ApprovalsBroker()

    @Volatile
    internal var drafts: SessionDraftStore = SessionDraftStore(accountId)
        private set

    internal fun adoptDrafts(retained: SessionDraftStore) {
        check(retained.accountId == accountId)
        drafts = retained
    }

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

    @Volatile
    private var chatsReady: ChatSessions? = null

    val sessions = SessionsRepository(
        scope = childScope(Dispatchers.Default.limitedParallelism(1)),
        connections = machines.readyConnections,
        machineNames = machineNames,
        debug = debug,
        onArchiveChanged = search::archived,
        beforeSnapshot = { chatsReady?.archiveRevision() ?: 0L },
        onActiveSessions = { machineId, activeIds, since ->
            chatsReady?.reconcileActive(machineId, activeIds, since)
        },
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
        onLeftWorking = unread::closedWhileWorking,
        onRenamed = { key, title ->
            sessions.markRenamed(key, title)
            search.renamed(key, title)
        },
        onArchived = { key, archivedAt ->
            drafts.clear(key)
            sessions.markArchived(key, archivedAt)
            search.archived(key, archivedAt)
            sessions.refresh()
        },
        onForked = { key, title, cwd ->
            sessions.markForked(key, title, cwd)
            sessions.refresh()
        },
        firstTurns = storage.firstTurns,
        accountId = accountId,
    ).also { chatsReady = it }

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

    /** Closes every repository and cancels [scope] synchronously; storage purge is best effort. */
    fun close(purgeStorage: Boolean, closeDrafts: Boolean = true) {
        synchronized(closeLock) {
            if (closed) return
            closed = true
            safely("notifier") { notifier.close() }
            if (closeDrafts) safely("drafts") { drafts.close() }
            safely("chats") { chats.close(purge = purgeStorage) }
            safely("workstreams") { workstreams.close() }
            safely("automations") { automations.close() }
            safely("session_defaults") { sessionDefaults.close() }
            safely("new_mission") { newMission.close() }
            safely("search") { search.close() }
            safely("folders") { folders.close() }
            safely("unread") { unread.close(purge = true) }
            safely("sessions") { sessions.close() }
            safely("missions") { missions.close() }
            safely("machines") { machines.close() }
            safely("approvals") { approvals.close() }
            scope.cancel()
        }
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

    private val draftsLock = Any()
    private var retainedDrafts: SessionDraftStore? = null

    override fun onSignedIn(
        credential: Credential,
        credentials: CredentialSource,
        restored: Boolean,
        commitAuth: () -> Unit,
    ): Boolean {
        val accountId = credential.accountId() ?: return false
        val previous = _current.value
        if (previous != null) {
            if (previous.accountId == accountId && !previous.isClosed) {
                commitAuth()
                return true
            }
            try {
                previous.close(purgeStorage = false)
            } finally {
                _current.value = null
            }
        }
        val prepared = try {
            storage.prepareForAccount(accountId, adoptLegacy = restored)
        } catch (e: Exception) {
            debug.record(Category.Auth, "account storage prepare failed", error = e)
            false
        }
        if (!prepared) return false
        commitAuth()
        val created = factory(accountId, credentials)
        takeRetainedDrafts(accountId)?.let(created::adoptDrafts)
        if (!restored) created.drafts.disallowSavedStateRestore()
        _current.value = created
        return true
    }

    override fun onSignOut() {
        clearRetainedDrafts()
        val active = _current.value
        if (active != null) {
            try {
                active.close(purgeStorage = true)
            } finally {
                _current.value = null
            }
            return
        }
        bestEffort("unread") { storage.unread.save(emptySet()) }
        bestEffort("first_turns") { storage.firstTurns.save(emptyList()) }
    }

    override fun onExpired() {
        val active = _current.value ?: return
        val stale = synchronized(draftsLock) {
            val previous = retainedDrafts
            retainedDrafts = active.drafts
            previous?.takeIf { it !== active.drafts }
        }
        stale?.close()
        try {
            active.close(purgeStorage = false, closeDrafts = false)
        } finally {
            _current.value = null
        }
    }

    override fun onRestoredSignedOut() {
        clearRetainedDrafts()
        bestEffort("unread") { storage.unread.save(emptySet()) }
        bestEffort("first_turns") { storage.firstTurns.purgeUntagged() }
    }

    private fun clearRetainedDrafts() {
        val previous = synchronized(draftsLock) {
            retainedDrafts.also { retainedDrafts = null }
        }
        previous?.close()
    }

    private fun takeRetainedDrafts(accountId: String): SessionDraftStore? {
        val previous = synchronized(draftsLock) {
            retainedDrafts.also { retainedDrafts = null }
        } ?: return null
        if (previous.accountId == accountId) return previous
        previous.close()
        return null
    }

    private inline fun bestEffort(store: String, block: () -> Boolean) {
        try {
            if (!block()) {
                debug.record(Category.Auth, "account storage cleanup commit failed", data = buildJsonObject { put("store", store) })
            }
        } catch (e: Exception) {
            debug.record(Category.Auth, "account storage cleanup failed", data = buildJsonObject { put("store", store) }, error = e)
        }
    }
}
