package dev.parthd.android.settings

import dev.parthd.android.auth.Credential
import dev.parthd.android.auth.CredentialVault
import dev.parthd.android.chat.ApprovalsBroker
import dev.parthd.protocol.DaemonConnection
import dev.parthd.protocol.DaemonCredential
import dev.parthd.protocol.DefaultSettings
import dev.parthd.protocol.Endpoint
import dev.parthd.protocol.ModelInfo
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import okhttp3.OkHttpClient

private val unopened by lazy { OkHttpClient() }

/** Defaults as read through a connection that never opens, for a screen shown without a daemon. */
internal fun shownDefaults(machineId: String, settings: DefaultSettings, models: List<ModelInfo>, live: Boolean = true) = MachineDefaults.Loaded(
    settings,
    models,
    Source(
        machineId,
        account = 0,
        DaemonConnection(Endpoint.Direct("ws://127.0.0.1:9"), DaemonCredential.ApiKey("synthetic-key"), unopened, ApprovalsBroker().handlersFor(machineId), CoroutineScope(SupervisorJob())),
    ),
    live,
)

internal class MemoryVault(var saved: Credential?) : CredentialVault {
    override fun save(credential: Credential) {
        saved = credential
    }

    override fun load() = saved

    override fun clear() {
        saved = null
    }
}
