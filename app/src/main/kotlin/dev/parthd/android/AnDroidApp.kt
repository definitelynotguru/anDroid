package dev.parthd.android

import android.app.Application
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import dev.parthd.android.auth.AuthController
import dev.parthd.android.auth.AuthState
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
import dev.parthd.android.machines.MachinePrefsStore
import dev.parthd.android.machines.MachinesRepository
import dev.parthd.protocol.FactoryRest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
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

    override fun onCreate() {
        super.onCreate()
        // The journal comes first: everything after it can be recorded, including a crash in setup.
        val debugJournal = DebugJournal.app(this)
        debug = debugJournal
        journal = debugJournal
        CrashReporter(debugJournal).install()
        debug.record(Category.App, "process started")
        val client = OkHttpClient.Builder().eventListenerFactory(HttpEventListener(debug)).build()
        NetworkMonitor(this, debug).start()
        val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        auth = AuthController(
            vault = CredentialStore(this, KeystoreKeyProvider()),
            workOs = WorkOsAuth(client),
            validate = { FactoryRest(it.bearer, client).listComputers() },
            scope = appScope,
            debug = debug,
        )
        machines = MachinesRepository(
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Default.limitedParallelism(1)),
            client = client,
            credentials = auth,
            prefsStorage = MachinePrefsStore(this),
            debug = debug,
        )
        appScope.launch {
            auth.state.map { it is AuthState.SignedIn }.distinctUntilChanged().collect(machines::setSignedIn)
        }
        // P6's foreground service will keep sockets open in the background; until then they close.
        ProcessLifecycleOwner.get().lifecycle.addObserver(
            object : DefaultLifecycleObserver {
                override fun onStart(owner: LifecycleOwner) {
                    debug.record(Category.App, "foreground")
                    machines.setForeground(true)
                }

                override fun onStop(owner: LifecycleOwner) {
                    debug.record(Category.App, "background")
                    machines.setForeground(false)
                }
            },
        )
    }
}
