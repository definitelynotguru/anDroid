package dev.parthd.android.settings

import dev.parthd.android.MachineId
import dev.parthd.android.auth.Credential
import dev.parthd.android.auth.CredentialVault
import dev.parthd.protocol.DefaultSettings
import dev.parthd.protocol.ModelInfo

/** Defaults as read without an open daemon, for a screen shown from fixtures. */
internal fun shownDefaults(machineId: String, settings: DefaultSettings, models: List<ModelInfo>, live: Boolean = true) = MachineDefaults.Loaded(
    settings,
    models,
    Source.preview(MachineId(machineId)),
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
