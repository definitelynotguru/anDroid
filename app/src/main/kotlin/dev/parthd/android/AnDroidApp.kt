package dev.parthd.android

import android.app.Application
import android.os.Build
import androidx.core.content.pm.PackageInfoCompat
import androidx.datastore.preferences.preferencesDataStoreFile
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import dev.parthd.android.auth.AuthController
import dev.parthd.android.auth.CredentialStore
import dev.parthd.android.auth.KeystoreKeyProvider
import dev.parthd.android.auth.WorkOsAuth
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
import dev.parthd.android.machines.MachinePrefsStore
import dev.parthd.android.notify.Notifier
import dev.parthd.android.settings.SettingsStore
import dev.parthd.protocol.FactoryRest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient

/** Builds the process-wide objects by hand; account-scoped state lives inside [AccountSession]. */
class AnDroidApp : Application() {
    lateinit var debug: DebugLog
        private set
    lateinit var journal: JournalFiles
        private set
    lateinit var auth: AuthController
        private set
    lateinit var settings: SettingsStore
        private set

    /** Lives here, not in the Activity, so an export survives rotation and Log out. */
    lateinit var exporter: LogExporter
        private set

    /** App and device facts for the export header and Share diagnostics. */
    lateinit var facts: HeaderFacts
        private set

    internal lateinit var sessions: AccountSessions
    private lateinit var serviceTracker: Notifier.ServiceTracker

    val session: StateFlow<AccountSession?>
        get() = sessions.current

    private val foreground = MutableStateFlow(false)
    private val serviceHeld = MutableStateFlow(false)
    @Suppress("DetachedCoroutineScope") // Process-lifetime Application scope.
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun signOut() = auth.signOut()

    fun setServiceHeld(held: Boolean) {
        serviceHeld.value = held
    }

    fun serviceEnded() {
        serviceTracker.serviceEnded()
    }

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
        settings = SettingsStore.open(appScope) { preferencesDataStoreFile("settings") }
        val client = OkHttpClient.Builder().eventListenerFactory(HttpEventListener(debug)).build()
        val prefsStorage = MachinePrefsStore(this)
        val storage = AccountStorage.android(this)
        serviceTracker = Notifier.ServiceTracker(Notifier.ServiceControl.Android(this), debug)
        sessions = AccountSessions(
            storage = storage,
            factory = { accountId, credentials ->
                AccountSession(
                    accountId = accountId,
                    context = this,
                    upstreamCredentials = credentials,
                    client = client,
                    storage = storage,
                    prefsStorage = prefsStorage,
                    foreground = foreground,
                    serviceHeld = serviceHeld,
                    serviceTracker = serviceTracker,
                    debug = debug,
                )
            },
            debug = debug,
        )
        auth = AuthController(
            vault = CredentialStore(this, KeystoreKeyProvider()),
            workOs = WorkOsAuth(client),
            validate = { FactoryRest(it.bearer, client).listComputers() },
            scope = appScope,
            debug = debug,
            lifecycle = sessions,
        )
        NetworkMonitor(this, debug, onSwitched = { sessions.current.value?.machines?.networkChanged() }).start()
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
        val currentMachines = { sessions.current.value?.machines }
        exporter = LogExporter(
            debug = debug,
            journal = journal,
            sections = listOf(
                "auth" to Snapshots.auth(auth),
                "machines" to Snapshots.machines(currentMachines),
                "prefs" to Snapshots.prefs(currentMachines),
                "app" to Snapshots.app(currentMachines),
            ),
            probeTargets = { currentMachines()?.probeTargets().orEmpty() },
            sink = MediaStoreDownloadSink.android(this),
            cacheDir = cacheDir,
            facts = facts,
        )
        // In the background the sockets close, unless SessionsService holds them for working or waiting sessions.
        ProcessLifecycleOwner.get().lifecycle.addObserver(
            object : DefaultLifecycleObserver {
                override fun onStart(owner: LifecycleOwner) {
                    debug.record(Category.App, "foreground")
                    foreground.value = true
                }

                override fun onStop(owner: LifecycleOwner) {
                    debug.record(Category.App, "background")
                    foreground.value = false
                }
            },
        )
    }
}
