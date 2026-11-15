package dev.parthd.android.debug

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Journals which network the app is on. One entry at startup describes the active network; after
 * that only availability changes and real capability changes (transport, validated, metered) are
 * recorded, since [onCapabilitiesChanged] fires for noise like bandwidth re-estimates too.
 * [onSwitched] runs when the default network becomes a different one than before.
 */
class NetworkMonitor(context: Context, private val debug: DebugLog, private val onSwitched: () -> Unit = {}) {
    private val manager = context.getSystemService(ConnectivityManager::class.java)

    /** The last reported (transport, validated, metered), so capability spam dedupes. */
    @Volatile
    private var lastShape: Triple<String, Boolean, Boolean>? = null

    @Volatile
    private var lastNetwork: Network? = null

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            record("network available", manager?.getNetworkCapabilities(network))
            val previous = lastNetwork
            lastNetwork = network
            // Registering reports the network the app is already on, which is no switch.
            if (previous != null && previous != network) onSwitched()
        }

        override fun onLost(network: Network) {
            lastShape = null
            debug.record(Category.Network, "network lost")
        }

        override fun onUnavailable() {
            lastShape = null
            debug.record(Category.Network, "network unavailable")
        }

        override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
            val shape = shapeOf(capabilities)
            if (shape == lastShape) return
            lastShape = shape
            record("network capabilities changed", capabilities)
        }
    }

    fun start() {
        val manager = manager ?: run {
            debug.record(Category.Network, "no connectivity manager")
            return
        }
        val active = manager.activeNetwork
        lastNetwork = active
        val capabilities = active?.let(manager::getNetworkCapabilities)
        lastShape = capabilities?.let(::shapeOf)
        record("network at startup", capabilities)
        manager.registerDefaultNetworkCallback(callback)
    }

    private fun record(message: String, capabilities: NetworkCapabilities?) {
        debug.record(Category.Network, message, data = describe(capabilities))
    }

    private fun describe(capabilities: NetworkCapabilities?): JsonObject = buildJsonObject {
        if (capabilities == null) {
            put("connected", false)
        } else {
            put("connected", true)
            put("transport", transportOf(capabilities))
            put("validated", capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED))
            put("metered", !capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED))
            put("downstreamKbps", capabilities.linkDownstreamBandwidthKbps)
        }
    }

    private fun shapeOf(capabilities: NetworkCapabilities) = Triple(
        transportOf(capabilities),
        capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED),
        !capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED),
    )

    private fun transportOf(capabilities: NetworkCapabilities): String = when {
        capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
        capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "cellular"
        else -> "other"
    }
}
