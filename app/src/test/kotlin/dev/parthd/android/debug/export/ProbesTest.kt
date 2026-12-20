package dev.parthd.android.debug.export

import dev.parthd.android.debug.ProbeTarget
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.ConnectException
import java.net.UnknownHostException
import javax.net.ssl.SSLHandshakeException

class ProbesTest {
    @Test
    fun successReportsAddressesTimingsAndTlsSession() = runBlocking {
        val tcpCalls = mutableListOf<Pair<String, Int>>()
        val probes = Probes(
            resolve = { listOf("203.0.113.7", "203.0.113.8") },
            tcpConnect = { host, port, _ -> tcpCalls += host to port },
            tlsHandshake = { _, _, _ -> TlsInfo("TLSv1.3", "TLS_AES_128_GCM_SHA256") },
        )
        val result = probes.probeAll(listOf(ProbeTarget("relay", "wss://relay.example/socket"))).single()
        assertEquals("relay", result.label)
        assertEquals("wss://relay.example/socket", result.url)
        assertEquals(listOf("203.0.113.7", "203.0.113.8"), result.dns)
        assertNotNull(result.dnsMs)
        assertEquals(true, result.tcpOk)
        assertNotNull(result.tcpMs)
        assertEquals(true, result.tlsOk)
        assertNotNull(result.tlsMs)
        assertEquals("TLSv1.3", result.tlsProtocol)
        assertEquals("TLS_AES_128_GCM_SHA256", result.tlsCipher)
        assertNull(result.error)
        assertEquals(listOf("relay.example" to 443), tcpCalls)
    }

    @Test
    fun plainWsUsesTheGivenPortAndSkipsTls() = runBlocking {
        val tcpCalls = mutableListOf<Pair<String, Int>>()
        var tlsCalled = false
        val probes = Probes(
            resolve = { listOf("192.168.1.20") },
            tcpConnect = { host, port, _ -> tcpCalls += host to port },
            tlsHandshake = { _, _, _ -> tlsCalled = true; TlsInfo("", "") },
        )
        val result = probes.probeAll(listOf(ProbeTarget("direct", "ws://192.168.1.20:47125"))).single()
        assertEquals(listOf("192.168.1.20" to 47125), tcpCalls)
        assertFalse(tlsCalled)
        assertEquals(true, result.tcpOk)
        assertNull(result.tlsOk)
        assertNull(result.error)
    }

    @Test
    fun httpDefaultsToPort80() = runBlocking {
        val tcpCalls = mutableListOf<Pair<String, Int>>()
        val probes = Probes(
            resolve = { listOf("93.184.216.34") },
            tcpConnect = { host, port, _ -> tcpCalls += host to port },
        )
        probes.probeAll(listOf(ProbeTarget("web", "http://example.com"))).single()
        assertEquals(listOf("example.com" to 80), tcpCalls)
    }

    @Test
    fun dnsFailureIsCapturedWithoutThrowing() = runBlocking {
        var tcpCalled = false
        val probes = Probes(
            resolve = { throw UnknownHostException("no such host") },
            tcpConnect = { _, _, _ -> tcpCalled = true },
        )
        val result = probes.probeAll(listOf(ProbeTarget("relay", "wss://missing.example"))).single()
        assertEquals("no such host", result.error)
        assertTrue(result.dns.isEmpty())
        assertNotNull(result.dnsMs)
        assertNull(result.tcpOk)
        assertNull(result.tlsOk)
        assertFalse(tcpCalled)
    }

    @Test
    fun tcpFailureSkipsTls() = runBlocking {
        var tlsCalled = false
        val probes = Probes(
            resolve = { listOf("10.0.0.1") },
            tcpConnect = { _, _, _ -> throw ConnectException("connection refused") },
            tlsHandshake = { _, _, _ -> tlsCalled = true; TlsInfo("", "") },
        )
        val result = probes.probeAll(listOf(ProbeTarget("web", "https://h.example"))).single()
        assertEquals(listOf("10.0.0.1"), result.dns)
        assertEquals(false, result.tcpOk)
        assertEquals("connection refused", result.error)
        assertNull(result.tlsOk)
        assertFalse(tlsCalled)
    }

    @Test
    fun tlsFailureKeepsTheTcpResult() = runBlocking {
        val probes = Probes(
            resolve = { listOf("10.0.0.2") },
            tcpConnect = { _, _, _ -> },
            tlsHandshake = { _, _, _ -> throw SSLHandshakeException("bad certificate") },
        )
        val result = probes.probeAll(listOf(ProbeTarget("relay", "wss://relay.example"))).single()
        assertEquals(true, result.tcpOk)
        assertEquals(false, result.tlsOk)
        assertEquals("bad certificate", result.error)
    }

    @Test
    fun unparseableUrlIsAnErrorResult() = runBlocking {
        val probes = Probes(resolve = { throw AssertionError("must not resolve") })
        val results = probes.probeAll(listOf(ProbeTarget("bad", "ftp://x"), ProbeTarget("empty", "ws://")))
        assertEquals(listOf("Could not parse the URL", "Could not parse the URL"), results.map { it.error })
    }

    @Test
    fun aSlowStepIsAbandonedAtTheStepTimeout() = runBlocking {
        val probes = Probes(
            resolve = { Thread.sleep(60_000); listOf("203.0.113.7") },
            tcpConnect = { _, _, _ -> },
            stepTimeoutMs = 50,
        )
        val result = probes.probeAll(listOf(ProbeTarget("relay", "wss://relay.example"))).single()
        assertEquals("DNS lookup timed out", result.error)
        assertTrue(result.dns.isEmpty())
    }

    @Test
    fun theBatchGivesUpAtTheTotalTimeout() = runBlocking {
        val probes = Probes(
            resolve = { listOf("203.0.113.7") },
            tcpConnect = { _, _, _ -> Thread.sleep(60_000) },
            stepTimeoutMs = 60_000,
            totalTimeoutMs = 100,
        )
        val results = probes.probeAll(listOf(ProbeTarget("a", "wss://a.example"), ProbeTarget("b", "wss://b.example")))
        assertEquals(listOf("Probing timed out", "Probing timed out"), results.map { it.error })
    }

    @Test
    fun repeatedAndConcurrentProbeAllCallsUseIndependentStepScopes() = runBlocking {
        val slowEntered = CountDownLatch(1)
        val releaseSlow = CountDownLatch(1)
        val probes = Probes(
            resolve = { host ->
                if (host == "slow.example") {
                    slowEntered.countDown()
                    assertTrue(releaseSlow.await(5, TimeUnit.SECONDS))
                    listOf("198.51.100.1")
                } else {
                    listOf("203.0.113.7")
                }
            },
            tcpConnect = { _, _, _ -> },
            tlsHandshake = { _, _, _ -> TlsInfo("TLSv1.3", "TLS_AES_128_GCM_SHA256") },
        )

        val first = probes.probeAll(listOf(ProbeTarget("fast-1", "wss://fast.example"))).single()
        val second = probes.probeAll(listOf(ProbeTarget("fast-2", "wss://fast.example"))).single()
        assertNull(first.error)
        assertNull(second.error)
        assertEquals(listOf("203.0.113.7"), first.dns)
        assertEquals(listOf("203.0.113.7"), second.dns)

        val slowCall = async(Dispatchers.Default) { probes.probeAll(listOf(ProbeTarget("slow", "wss://slow.example"))).single() }
        assertTrue(slowEntered.await(5, TimeUnit.SECONDS))

        val concurrentFast = probes.probeAll(listOf(ProbeTarget("fast-3", "wss://fast.example"))).single()
        assertNull(concurrentFast.error)
        assertEquals(listOf("203.0.113.7"), concurrentFast.dns)

        releaseSlow.countDown()
        val slowResult = slowCall.await()
        assertNull(slowResult.error)
        assertEquals(listOf("198.51.100.1"), slowResult.dns)
        assertEquals(true, slowResult.tcpOk)
        assertEquals(true, slowResult.tlsOk)
    }
}
