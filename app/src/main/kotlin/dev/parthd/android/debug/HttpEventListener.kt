package dev.parthd.android.debug

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.Call
import okhttp3.Connection
import okhttp3.EventListener
import okhttp3.Handshake
import okhttp3.HttpUrl
import okhttp3.Protocol
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy

/**
 * Journals the timing skeleton of every HTTP call: DNS, connect, TLS, response code, total
 * duration, failures. Headers and bodies are never logged; the URL is stripped to its origin
 * and path before it leaves the client.
 */
class HttpEventListener(private val debug: DebugLog) : EventListener.Factory {
    override fun create(call: Call): EventListener = Listener()

    private inner class Listener : EventListener() {
        private var callStartedAt = 0L
        private var dnsStartedAt = 0L
        private var connectStartedAt = 0L
        private var secureConnectStartedAt = 0L
        private var responseStartedAt = 0L

        override fun callStart(call: Call) {
            callStartedAt = System.nanoTime()
            record("call start") {
                put("method", call.request().method)
                put("url", redactUrl(call.request().url))
            }
        }

        override fun dnsStart(call: Call, domainName: String) {
            dnsStartedAt = System.nanoTime()
            record("dns start") { put("domain", domainName) }
        }

        override fun dnsEnd(call: Call, domainName: String, inetAddressList: List<InetAddress>) {
            record("dns end") {
                put("domain", domainName)
                put("addresses", inetAddressList.joinToString { it.hostAddress.orEmpty() })
                put("durationMs", elapsedMs(dnsStartedAt))
            }
        }

        override fun connectStart(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy) {
            connectStartedAt = System.nanoTime()
            record("connect start") { put("address", inetSocketAddress.address?.hostAddress ?: inetSocketAddress.hostString) }
        }

        override fun secureConnectStart(call: Call) {
            secureConnectStartedAt = System.nanoTime()
        }

        override fun secureConnectEnd(call: Call, handshake: Handshake?) {
            record("secure connect end") {
                put("tlsVersion", handshake?.tlsVersion?.javaName ?: "none")
                put("cipherSuite", handshake?.cipherSuite?.javaName ?: "none")
                put("durationMs", elapsedMs(secureConnectStartedAt))
            }
        }

        override fun connectEnd(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy, protocol: Protocol?) {
            record("connect end") {
                put("address", inetSocketAddress.address?.hostAddress ?: inetSocketAddress.hostString)
                put("protocol", protocol?.toString() ?: "none")
                put("durationMs", elapsedMs(connectStartedAt))
            }
        }

        override fun connectionAcquired(call: Call, connection: Connection) {
            // No connect start on this call means the pool handed us a live connection.
            record("connection acquired") { put("reused", connectStartedAt == 0L) }
        }

        override fun responseHeadersStart(call: Call) {
            responseStartedAt = System.nanoTime()
        }

        override fun responseHeadersEnd(call: Call, response: okhttp3.Response) {
            record("response headers") {
                put("code", response.code)
                put("protocol", response.protocol.toString())
                put("durationMs", elapsedMs(responseStartedAt))
            }
        }

        override fun callEnd(call: Call) {
            record("call end") { put("durationMs", elapsedMs(callStartedAt)) }
        }

        override fun callFailed(call: Call, ioe: IOException) {
            record("call failed") {
                put("error", "${ioe.javaClass.simpleName}: ${ioe.message}")
                put("durationMs", elapsedMs(callStartedAt))
            }
        }

        override fun canceled(call: Call) {
            record("call cancelled") { put("durationMs", elapsedMs(callStartedAt)) }
        }

        private fun elapsedMs(since: Long): Long = if (since == 0L) 0L else (System.nanoTime() - since) / 1_000_000

        private fun record(message: String, data: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit) {
            debug.record(Category.Http, message, data = buildJsonObject(data))
        }
    }

    private companion object {
        /** Origin and path only: userinfo, query, and fragment can carry credentials. */
        fun redactUrl(url: HttpUrl): String = url.newBuilder()
            .username("")
            .password("")
            .query(null)
            .fragment(null)
            .build()
            .toString()
    }
}
