package dev.parthd.android.debug.export

import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ProcessLifecycleOwner
import dev.parthd.android.auth.AuthController
import dev.parthd.android.auth.AuthState
import dev.parthd.android.auth.Credential
import dev.parthd.android.debug.SnapshotSection
import dev.parthd.android.machines.MachinesRepository
import dev.parthd.protocol.Endpoint
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * The snapshot sections, bound to live app state. Nothing here may carry a secret: names, ids,
 * kinds, modes, and token-free URLs only.
 */
object Snapshots {
    fun auth(auth: AuthController): SnapshotSection = SnapshotSection {
        buildJsonObject {
            when (val state = auth.state.value) {
                is AuthState.SignedIn -> {
                    put("state", "SignedIn")
                    when (val credential = state.credential) {
                        is Credential.ApiKey -> put("credential", "api_key")
                        is Credential.WorkOs -> {
                            put("credential", "workos")
                            put("workosExpiresAtMillis", credential.expiresAtMillis)
                        }
                    }
                }
                else -> put("state", state.javaClass.simpleName ?: "Unknown")
            }
        }
    }

    fun machines(repo: () -> MachinesRepository?): SnapshotSection = SnapshotSection {
        val current = repo() ?: return@SnapshotSection buildJsonArray {}
        buildJsonArray {
            current.machines.value.forEach { ui ->
                add(
                    buildJsonObject {
                        put("name", ui.machine.name)
                        put("id", ui.machine.id.value)
                        put("kind", ui.machine.kind.name)
                        put("mode", ui.machine.mode.name)
                        put("status", ui.status.name)
                        // The relay URL carries no token; the token rides in the authenticate frame.
                        when (val endpoint = current.endpointOf(ui.machine.id)) {
                            is Endpoint.Relay -> {
                                put("endpoint", endpoint.url)
                                put("endpointKind", "relay")
                            }
                            is Endpoint.Direct -> {
                                put("endpoint", endpoint.url)
                                put("endpointKind", "direct")
                            }
                            null -> {}
                        }
                    },
                )
            }
        }
    }

    fun prefs(repo: () -> MachinesRepository?): SnapshotSection = SnapshotSection {
        val current = repo() ?: return@SnapshotSection buildJsonArray {}
        buildJsonArray {
            current.machines.value.forEach { ui ->
                val prefs = current.prefsFor(ui.machine.id)
                add(
                    buildJsonObject {
                        put("id", ui.machine.id.value)
                        put("mode", prefs.mode.name)
                        put("hasDirectAddress", prefs.directUrl != null)
                    },
                )
            }
        }
    }

    fun app(repo: () -> MachinesRepository?): SnapshotSection = SnapshotSection {
        val current = repo()
        buildJsonObject {
            put("loaded", current?.loaded?.value ?: false)
            put("notice", current?.notice?.value)
            // The process lifecycle may not answer off the main thread; skip instead of failing.
            runCatching { ProcessLifecycleOwner.get().lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) }
                .onSuccess { put("foreground", it) }
        }
    }
}
