package dev.parthd.android

import android.app.Application
import android.os.Build
import androidx.core.content.pm.PackageInfoCompat
import androidx.datastore.preferences.preferencesDataStoreFile
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import dev.parthd.android.auth.AuthController
import dev.parthd.android.auth.AuthState
import dev.parthd.android.auth.CredentialStore
import dev.parthd.android.auth.KeystoreKeyProvider
import dev.parthd.android.auth.WorkOsAuth
import dev.parthd.android.auth.accountId
import dev.parthd.android.automations.AutomationsRepository
import dev.parthd.android.chat.ApprovalsBroker
import dev.parthd.android.chat.ChatSessions
import dev.parthd.android.chat.FirstTurnStore
import dev.parthd.android.debug.Category
import dev.parthd.android.debug.CrashReporter
import dev.parthd.android.debug.DebugJournal
import dev.parthd.android.debug.DebugLog
import dev.parthd.android.debug.HttpEventListener
import dev.parthd.android.debug.JournalFiles
import dev.parthd.android.debug.NetworkMonitor
import dev.parthd.android.debug.export.HeaderFacts
import dev.parthd.android.debug.export.LogExporter
import dev.parthd.android.debug.export.MediaStoreDownloadSink
import dev.parthd.android.debug.export.Snapshots
import dev.parthd.android.machines.FolderChecks
import dev.parthd.android.machines.MachinePrefsStore
import dev.parthd.android.machines.MachinesRepository
import dev.parthd.android.missions.MissionCreator
import dev.parthd.android.missions.MissionsRepository
import dev.parthd.android.notify.Notifier
import dev.parthd.android.sessions.RestHostedSearch
import dev.parthd.android.sessions.SessionKey
import dev.parthd.android.sessions.SessionSearch
import dev.parthd.android.sessions.SessionsRepository
import dev.parthd.android.sessions.UnreadSessions
import dev.parthd.android.sessions.UnreadStore
import dev.parthd.android.settings.SessionDefaultsEditor
import dev.parthd.android.settings.SettingsStore
import dev.parthd.android.workstreams.WorkstreamsRepository
import dev.parthd.protocol.FactoryRest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient

/** Builds the app-scoped objects by hand. There are few enough that a DI framework would not pay for itself. */
class AnDroidApp : Application() {
    lateinit var debug: DebugLog
        private set
    lateinit var journal: JournalFiles
        private set
    lateinit var auth: AuthController
        private set
    lateinit var machines: MachinesRepository
        private set
    lateinit var sessions: SessionsRepository
        private set

    /** [sessions] with desktop's Unread, for the screens. */
    lateinit var unread: UnreadSessions
        private set
    lateinit var chats: ChatSessions
        private set
    lateinit var missions: MissionsRepository
        private set
    lateinit var newMission: MissionCreator
        private set
    lateinit var workstreams: WorkstreamsRepository
        private set
    lateinit var automations: AutomationsRepository
        private set
    lateinit var folders: FolderChecks
        private set
    lateinit var search: SessionSearch
        private set
    lateinit var approvals: ApprovalsBroker
        private set
    lateinit var notifier: Notifier
        private set
    lateinit var settings: SettingsStore
        private set

    /** Each computer's session defaults, for Settings' General. */
    lateinit var sessionDefaults: SessionDefaultsEditor
        private set

    private val foreground = MutableStateFlow(false)

    /** Lives here, not in the Activity, so an export survives rotation and Log out. */
    lateinit var exporter: LogExporter
        private set

    /** App and device facts for the export header and Share diagnostics. */
    lateinit var facts: HeaderFacts
        private set
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun exportLogs() {
        appScope.launch { exporter.export() }
    }

    override fun onCreate() {
        super.onCreate()
        // The journal comes first: everything after it can be recorded, including a crash in setup.
        val debugJournal = DebugJournal.app(this)
        debug = debugJournal
        journal = debugJournal
        CrashReporter(debugJournal).install()
        debug.record(Category.App, "process started")
        settings = SettingsStore.open(CoroutineScope(SupervisorJob() + Dispatchers.IO)) { preferencesDataStoreFile("settings") }
        val client = OkHttpClient.Builder().eventListenerFactory(HttpEventListener(debug)).build()
        auth = AuthController(
            vault = CredentialStore(this, KeystoreKeyProvider()),
            workOs = WorkOsAuth(client),
            validate = { FactoryRest(it.bearer, client).listComputers() },
            scope = appScope,
            debug = debug,
        )
        approvals = ApprovalsBroker()
        machines = MachinesRepository(
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Default.limitedParallelism(1)),
            client = client,
            credentials = auth,
            prefsStorage = MachinePrefsStore(this),
            debug = debug,
            requests = approvals,
        )
        NetworkMonitor(this, debug, onSwitched = machines::networkChanged).start()
        val machineNames = machines.machines.map { list -> list.associate { it.machine.id to it.machine.name } }
        search = SessionSearch(
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
            connections = machines.readyConnections,
            debug = debug,
            machines = machines.machines.map { list -> list.map { it.machine } }.stateIn(appScope, SharingStarted.Eagerly, emptyList()),
            hosted = RestHostedSearch(auth, client),
        )
        CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate).launch {
            search.clearWhenSignedOut(auth.state.map { it is AuthState.SignedIn })
        }
        sessions = SessionsRepository(
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Default.limitedParallelism(1)),
            connections = machines.readyConnections,
            machineNames = machineNames,
            debug = debug,
            onArchiveChanged = search::archived,
        )
        unread = UnreadSessions(
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Default.limitedParallelism(1)),
            sessions = sessions.state,
            foreground = foreground,
            storage = UnreadStore(this),
        )
        appScope.launch { unread.clearWhenSignedOut(auth.state.map { it is AuthState.SignedIn }) }
        missions = MissionsRepository(
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Default.limitedParallelism(1)),
            connections = machines.readyConnections,
            machineNames = machineNames,
            debug = debug,
        )
        newMission = MissionCreator(
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
            connections = machines.readyConnections,
            credentials = auth,
            debug = debug,
            onTurnStarted = { notifier.turnStarted() },
        )
        folders = FolderChecks(
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
            connections = machines.readyConnections,
            debug = debug,
        )
        chats = ChatSessions(
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
            connections = machines.readyConnections,
            credentials = auth,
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
            onForked = { sessions.refresh() },
            firstTurns = FirstTurnStore(this),
            initialAccount = (auth.state.value as? AuthState.SignedIn)?.credential?.accountId(),
            accountScoped = true,
        )
        appScope.launch {
            auth.state.map { it is AuthState.SignedIn }.distinctUntilChanged().collect(machines::setSignedIn)
        }
        appScope.launch { chats.observeAuth(auth.state, auth.signOuts) }
        appScope.launch { newMission.clearWhenSignedOut(auth.state.map { it is AuthState.SignedIn }.distinctUntilChanged()) }
        sessionDefaults = SessionDefaultsEditor(CoroutineScope(SupervisorJob() + Dispatchers.Default), machines.readyConnections, debug)
        appScope.launch { sessionDefaults.clearWhenSignedOut(auth.state.map { it is AuthState.SignedIn }) }
        workstreams = WorkstreamsRepository(appScope, auth, client, debug = debug)
        automations = AutomationsRepository(appScope, auth, client, debug = debug)
        @Suppress("DEPRECATION")
        val packageInfo = packageManager.getPackageInfo(packageName, 0)
        facts = HeaderFacts(
            packageName = packageName,
            versionName = packageInfo.versionName ?: "unknown",
            versionCode = PackageInfoCompat.getLongVersionCode(packageInfo),
            manufacturer = Build.MANUFACTURER,
            model = Build.MODEL,
            sdkInt = Build.VERSION.SDK_INT,
            release = Build.VERSION.RELEASE,
        )
        exporter = LogExporter(
            debug = debug,
            journal = journal,
            sections = listOf(
                "auth" to Snapshots.auth(auth),
                "machines" to Snapshots.machines(machines),
                "prefs" to Snapshots.prefs(machines),
                "app" to Snapshots.app(machines),
            ),
            probeTargets = machines::probeTargets,
            sink = MediaStoreDownloadSink.android(this),
            cacheDir = cacheDir,
            facts = facts,
        )
        notifier = Notifier(
            context = this,
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
            sessions = sessions.state,
            broker = approvals,
            foreground = foreground,
            signedIn = auth.state.map { it is AuthState.SignedIn }.distinctUntilChanged(),
            loadSession = { machineId, sessionId -> chats.openInBackground(machineId, sessionId) },
            releaseSession = chats::release,
            debug = debug,
        )
        // In the background the sockets close, unless SessionsService holds them for working or waiting sessions.
        ProcessLifecycleOwner.get().lifecycle.addObserver(
            object : DefaultLifecycleObserver {
                override fun onStart(owner: LifecycleOwner) {
                    debug.record(Category.App, "foreground")
                    foreground.value = true
                    machines.setForeground(true)
                }

                override fun onStop(owner: LifecycleOwner) {
                    debug.record(Category.App, "background")
                    foreground.value = false
                    machines.setForeground(false)
                }
            },
        )
    }
}
