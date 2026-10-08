package dev.parthd.android.machines

import dev.parthd.protocol.Computer
import dev.parthd.protocol.ConnectionState
import dev.parthd.protocol.Endpoint
import dev.parthd.protocol.OfflineReason
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

enum class Kind { BYOM, MANAGED }

enum class ConnectionMode { RELAY, DIRECT, AUTO }

data class DirectEndpoint(val url: String)

data class Machine(
    val id: String,
    val name: String,
    val kind: Kind,
    val relayClientUrl: String,
    val remoteUser: String,
    val repoDirs: List<String>,
    /** Set only in Direct and Auto modes, and only when an address is saved. */
    val direct: DirectEndpoint?,
    val mode: ConnectionMode,
)

/** Saved per machine id. Not secret. */
data class MachinePrefs(val mode: ConnectionMode = ConnectionMode.RELAY, val directUrl: String? = null)

/** Your own machines first, then Droid Computers, as desktop's machine picker lists them. Each group by name. */
private val machineOrder = compareBy<Machine>({ it.kind.ordinal }, { it.name.lowercase() }, { it.id })

fun mergeMachines(computers: List<Computer>, prefs: Map<String, MachinePrefs>): List<Machine> = computers.map { computer ->
    val pref = prefs[computer.id] ?: MachinePrefs()
    Machine(
        id = computer.id,
        name = computer.name,
        kind = if (computer.providerType == "byom") Kind.BYOM else Kind.MANAGED,
        relayClientUrl = computer.relayUrl,
        remoteUser = computer.remoteUser.orEmpty(),
        repoDirs = computer.clonedRepoDirectories,
        direct = pref.directUrl?.takeIf { pref.mode != ConnectionMode.RELAY }?.let(::normalizeDirectUrl)?.let(::DirectEndpoint),
        mode = pref.mode,
    )
}.sortedWith(machineOrder)

/**
 * Accepts `host:port`, `ws://host:port`, or `wss://host:port`, and returns the address with a
 * scheme. Null when it has no host, or carries a user, path, query, or fragment: the credential
 * goes to this address, so `ws://trusted.local@evil.example` must not pass for trusted.local.
 */
fun normalizeDirectUrl(input: String): String? {
    val trimmed = input.trim().trimEnd('/')
    if (trimmed.isEmpty()) return null
    val scheme = if ("://" in trimmed) trimmed.substringBefore("://").lowercase() else "ws"
    val rest = trimmed.substringAfter("://")
    val httpScheme = when (scheme) {
        "ws" -> "http"
        "wss" -> "https"
        else -> return null
    }
    val url = "$httpScheme://$rest".toHttpUrlOrNull() ?: return null
    val extra = url.username.isNotEmpty() || url.password.isNotEmpty() || url.encodedPath != "/" || url.query != null || url.fragment != null
    if (extra) return null
    return "$scheme://$rest"
}

/**
 * The endpoints to try in order. Auto tries the direct address first. Direct or Auto without an
 * address falls back to the relay.
 */
fun endpointsFor(machine: Machine, token: String): List<Endpoint> {
    val relay = Endpoint.Relay(machine.relayClientUrl, token)
    val direct = machine.direct?.let { Endpoint.Direct(it.url) } ?: return listOf(relay)
    return when (machine.mode) {
        ConnectionMode.RELAY -> listOf(relay)
        ConnectionMode.DIRECT -> listOf(direct)
        ConnectionMode.AUTO -> listOf(direct, relay)
    }
}

enum class MachineStatus { Online, Connecting, Offline, Paused, AuthRejected }

/**
 * The one place a row's status comes from. REST `status` is `provisioning`, `active`, or `error`
 * and never says paused, so a paused Droid Computer shows up as the relay's close code 4000.
 */
fun machineStatus(kind: Kind, restStatus: String?, connection: ConnectionState?): MachineStatus = when {
    connection is ConnectionState.Ready -> MachineStatus.Online
    connection is ConnectionState.Offline && connection.reason == OfflineReason.AuthRejected -> MachineStatus.AuthRejected
    connection is ConnectionState.Offline -> if (kind == Kind.MANAGED) MachineStatus.Paused else MachineStatus.Offline
    restStatus == "error" -> MachineStatus.Offline
    connection is ConnectionState.Backoff -> MachineStatus.Offline
    else -> MachineStatus.Connecting
}

data class MachineUi(
    val machine: Machine,
    val status: MachineStatus,
    /** A wake is in flight: restart sent, waiting for the daemon to answer. */
    val waking: Boolean = false,
) {
    val canWake: Boolean get() = machine.kind == Kind.MANAGED && status == MachineStatus.Paused && !waking
}
