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
    lateinit var auth: AuthController
        private set
    lateinit var machines: MachinesRepository
        private set

    override fun onCreate() {
        super.onCreate()
        val client = OkHttpClient()
        val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        auth = AuthController(
            vault = CredentialStore(this, KeystoreKeyProvider()),
            workOs = WorkOsAuth(client),
            validate = { FactoryRest(it.bearer, client).listComputers() },
            scope = appScope,
        )
        machines = MachinesRepository(
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Default.limitedParallelism(1)),
            client = client,
            credentials = auth,
            prefsStorage = MachinePrefsStore(this),
        )
        appScope.launch {
            auth.state.map { it is AuthState.SignedIn }.distinctUntilChanged().collect(machines::setSignedIn)
        }
        // P6's foreground service will keep sockets open in the background; until then they close.
        ProcessLifecycleOwner.get().lifecycle.addObserver(
            object : DefaultLifecycleObserver {
                override fun onStart(owner: LifecycleOwner) = machines.setForeground(true)

                override fun onStop(owner: LifecycleOwner) = machines.setForeground(false)
            },
        )
    }
}
