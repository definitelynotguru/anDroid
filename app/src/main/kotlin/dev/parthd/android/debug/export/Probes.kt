package dev.parthd.android.debug.export

import dev.parthd.android.debug.ProbeTarget
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/** The TLS session a handshake negotiated, for the probe report. */
data class TlsInfo(val protocol: String, val cipherSuite: String)

/** One probed target. A step field is null when the step never ran because an earlier one failed. */
@Serializable
data class ProbeResult(
    val label: String,
    val url: String,
    val dns: List<String> = emptyList(),
    val dnsMs: Long? = null,
    val tcpOk: Boolean? = null,
    val tcpMs: Long? = null,
    val tlsOk: Boolean? = null,
    val tlsMs: Long? = null,
    val tlsProtocol: String? = null,
    val tlsCipher: String? = null,
    val error: String? = null,
)

private class ParsedTarget(val host: String, val port: Int, val tls: Boolean)

/**
 * DNS, TCP, and TLS reachability checks for the export. The network seams are constructor
 * lambdas so tests can fake them; the defaults hit the real network. Probe targets are
 * token-free by contract, so nothing here can leak a secret.
 */
class Probes(
    private val resolve: (String) -> List<String> = { host -> InetAddress.getAllByName(host).map { it.hostAddress } },
    private val tcpConnect: (host: String, port: Int, timeoutMs: Int) -> Unit = { host, port, timeoutMs ->
        Socket().use { it.connect(InetSocketAddress(host, port), timeoutMs) }
    },
    private val tlsHandshake: (host: String, port: Int, timeoutMs: Int) -> TlsInfo = { host, port, timeoutMs ->
        ((SSLSocketFactory.getDefault() as SSLSocketFactory).createSocket() as SSLSocket).use { socket ->
            socket.connect(InetSocketAddress(host, port), timeoutMs)
            socket.soTimeout = timeoutMs
            socket.startHandshake()
            TlsInfo(socket.session.protocol, socket.session.cipherSuite)
        }
    },
    private val stepTimeoutMs: Long = 5_000,
    private val totalTimeoutMs: Long = 10_000,
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val nanoTime: () -> Long = System::nanoTime,
) {
    /** Probes every target at once. The whole batch gives up after [totalTimeoutMs]. */
    suspend fun probeAll(targets: List<ProbeTarget>): List<ProbeResult> {
        // Blocking calls live outside the caller's scope so a timed-out DNS/TLS call does not block coroutineScope.
        val stepScope = CoroutineScope(SupervisorJob() + dispatcher)
        return try {
            coroutineScope {
                val jobs = targets.map { async { probeOne(it, stepScope) } }
                val done = withTimeoutOrNull(totalTimeoutMs) { jobs.awaitAll() }
                if (done == null) {
                    jobs.forEach { it.cancel() }
                    targets.map { ProbeResult(label = it.label, url = it.url, error = "Probing timed out") }
                } else {
                    done
                }
            }
        } finally {
            stepScope.cancel()
        }
    }

    private suspend fun probeOne(target: ProbeTarget, stepScope: CoroutineScope): ProbeResult {
        val parsed = parse(target.url)
            ?: return ProbeResult(label = target.label, url = target.url, error = "Could not parse the URL")
        val base = ProbeResult(label = target.label, url = target.url)

        val dnsStart = nanoTime()
        val dns = try {
            step(stepScope, "DNS lookup") { resolve(parsed.host) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return base.copy(dnsMs = msSince(dnsStart), error = describe(e))
        }
        val withDns = base.copy(dns = dns, dnsMs = msSince(dnsStart))

        val tcpStart = nanoTime()
        try {
            step(stepScope, "TCP connect") { tcpConnect(parsed.host, parsed.port, stepTimeoutMs.toInt()) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return withDns.copy(tcpOk = false, tcpMs = msSince(tcpStart), error = describe(e))
        }
        val withTcp = withDns.copy(tcpOk = true, tcpMs = msSince(tcpStart))
        if (!parsed.tls) return withTcp

        val tlsStart = nanoTime()
        val tls = try {
            step(stepScope, "TLS handshake") { tlsHandshake(parsed.host, parsed.port, stepTimeoutMs.toInt()) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return withTcp.copy(tlsOk = false, tlsMs = msSince(tlsStart), error = describe(e))
        }
        return withTcp.copy(tlsOk = true, tlsMs = msSince(tlsStart), tlsProtocol = tls.protocol, tlsCipher = tls.cipherSuite)
    }

    /** A blocking step that must not outlive [stepTimeoutMs]. */
    private suspend fun <T> step(stepScope: CoroutineScope, name: String, block: () -> T): T {
        val deferred = stepScope.async { block() }
        val result = withTimeoutOrNull(stepTimeoutMs) { deferred.await() }
        if (result == null) {
            deferred.cancel()
            throw IOException("$name timed out")
        }
        return result
    }

    private fun msSince(start: Long): Long = (nanoTime() - start) / 1_000_000

    private fun describe(e: Exception): String = e.message ?: e.javaClass.simpleName

    private fun parse(url: String): ParsedTarget? {
        val trimmed = url.trim()
        if (trimmed.isEmpty()) return null
        val scheme = trimmed.substringBefore("://", missingDelimiterValue = "").lowercase()
        val tls: Boolean
        val defaultPort: Int
        val authority: String
        if (scheme.length < trimmed.length) {
            when (scheme) {
                "https", "wss" -> tls = true
                "http", "ws" -> tls = false
                else -> return null
            }
            defaultPort = if (tls) 443 else 80
            authority = trimmed.substringAfter("://")
        } else {
            tls = false
            defaultPort = 80
            authority = trimmed
        }
        val hostPort = authority.substringBefore('/').substringBefore('?').substringBefore('#')
        val colon = hostPort.lastIndexOf(':')
        if (colon >= 0) {
            val host = hostPort.substring(0, colon)
            val port = hostPort.substring(colon + 1).toIntOrNull() ?: return null
            if (host.isBlank()) return null
            return ParsedTarget(host, port, tls)
        }
        if (hostPort.isBlank()) return null
        return ParsedTarget(hostPort, defaultPort, tls)
    }
}
