package dev.parthd.android.live

import dev.parthd.protocol.BackoffPolicy
import dev.parthd.protocol.ConnectionReducer
import dev.parthd.protocol.DaemonError
import dev.parthd.protocol.FrameCodec
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * [LiveDaemon] against a local fake daemon that refuses the next [refusals] key checks the way droid
 * 0.244.0 does, or answers the next [unavailable] ones as if its authentication service were down.
 */
class LiveDaemonAuthRetryTest {
    private val server = MockWebServer()
    private val laneDir = Files.createTempDirectory("live-retry").toFile()
    private val authenticates = AtomicInteger()
    private val refusals = AtomicInteger()
    private val unavailable = AtomicInteger()

    @After
    fun tearDown() {
        server.close()
        laneDir.deleteRecursively()
    }

    private fun serve() {
        repeat(ConnectionReducer.REJECTIONS_TO_CONFIRM + 2) {
            server.enqueue(MockResponse.Builder().webSocketUpgrade(FakeDaemon()).build())
        }
        server.start()
    }

    private fun live(
        authRetryBackoff: List<Duration> = AUTH_RETRY_BACKOFF,
        configuredDaemonHome: File? = null,
    ) = LiveDaemon(
        url = "ws://127.0.0.1:${server.port}",
        key = "synthetic-key",
        laneDir = laneDir,
        authRetryBackoff = authRetryBackoff,
        configuredDaemonHome = configuredDaemonHome,
        backoff = BackoffPolicy(baseMillis = 10, capMillis = 20),
        rawAuthRetryDelay = 10.milliseconds,
    )

    private inner class FakeDaemon : WebSocketListener() {
        override fun onMessage(webSocket: WebSocket, text: String) {
            val frame = FrameCodec.json.parseToJsonElement(text).jsonObject
            val id = frame.getValue("id").jsonPrimitive.content
            val authenticate = frame["method"]?.jsonPrimitive?.content == "daemon.authenticate"
            if (authenticate) authenticates.incrementAndGet()
            val reply = if (authenticate && unavailable.getAndDecrement() > 0) {
                """"error":{"code":${DaemonError.AUTHENTICATION_ERROR},"message":"$UNAVAILABLE_MESSAGE","data":{"reason":"verification_unavailable"}}"""
            } else if (authenticate && refusals.getAndDecrement() > 0) {
                """"error":{"code":${DaemonError.AUTHENTICATION_ERROR},"message":"Internal error"}"""
            } else {
                """"result":{"userId":"user_1","orgId":"org_1"}"""
            }
            webSocket.send("""{"jsonrpc":"2.0","type":"response","id":"$id",$reply}""")
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            webSocket.close(code, null)
        }
    }

    @Test
    fun threeRefusedKeyChecksThenASuccessConnect() {
        refusals.set(3)
        serve()
        live().close()
        assertEquals(4, authenticates.get())
    }

    @Test
    fun aKeyRefusedFourTimesInARowFails() {
        refusals.set(Int.MAX_VALUE)
        serve()
        val failure = runCatching { live() }.exceptionOrNull()
        assertTrue("$failure", failure is AssertionError && failure.message.orEmpty().contains("refused the connection: Offline(reason=AuthRejected)"))
        assertEquals(4, authenticates.get())
    }

    @Test
    fun aRawCallRetriesThreeRefusedKeyChecks() {
        serve()
        live().use { live ->
            refusals.set(3)
            assertEquals("user_1", live.raw("daemon.list_models")["userId"]?.jsonPrimitive?.content)
        }
        assertEquals(5, authenticates.get())
    }

    @Test
    fun twoUnavailableKeyChecksAreRetriedOnFreshConnectionsThenConnect() {
        unavailable.set(2)
        serve()
        live(authRetryBackoff = listOf(10.milliseconds, 10.milliseconds)).close()
        assertEquals(3, authenticates.get())
    }

    @Test
    fun aThirdUnavailableKeyCheckFailsWithItsCause() {
        unavailable.set(Int.MAX_VALUE)
        serve()
        val failure = runCatching { live(authRetryBackoff = listOf(10.milliseconds, 10.milliseconds)) }.exceptionOrNull()
        assertTrue("$failure", failure is AssertionError)
        assertEquals("Could not connect to the daemon at ws://127.0.0.1:${server.port}: daemon could not check the key: $UNAVAILABLE_MESSAGE", failure?.message)
        assertEquals(3, authenticates.get())
    }

    @Test
    fun theRetryWaitsFiveThenFifteenSecondsAndLogsEachRetry() {
        val sleeps = mutableListOf<Duration>()
        var attempts = 0
        val printed = ByteArrayOutputStream()
        val out = System.out
        System.setOut(PrintStream(printed, true))
        val result = try {
            retryWhileAuthUnavailable(sleep = { sleeps += it }) {
                attempts++
                if (attempts < 3) throw AssertionError(UNAVAILABLE_FAILURE)
                "connected"
            }
        } finally {
            System.setOut(out)
        }
        assertEquals("connected", result)
        assertEquals(3, attempts)
        assertEquals(listOf(5.seconds, 15.seconds), sleeps)
        assertEquals(
            listOf("LIVE auth retry 1 in 5s: $UNAVAILABLE_FAILURE", "LIVE auth retry 2 in 15s: $UNAVAILABLE_FAILURE"),
            printed.toString().lines().filter { it.isNotEmpty() },
        )
    }

    @Test
    fun aThirdUnavailableFailureIsThrownAfterBothWaits() {
        val sleeps = mutableListOf<Duration>()
        var attempts = 0
        val failure = runCatching {
            retryWhileAuthUnavailable(sleep = { sleeps += it }) {
                attempts++
                throw AssertionError(UNAVAILABLE_FAILURE)
            }
        }.exceptionOrNull()
        assertEquals(UNAVAILABLE_FAILURE, failure?.message)
        assertEquals(3, attempts)
        assertEquals(listOf(5.seconds, 15.seconds), sleeps)
    }

    @Test
    fun anotherFailureIsThrownAtOnce() {
        val sleeps = mutableListOf<Duration>()
        var attempts = 0
        val failure = runCatching {
            retryWhileAuthUnavailable(sleep = { sleeps += it }) {
                attempts++
                throw AssertionError("The daemon at ws://127.0.0.1:1 refused the connection: Offline(reason=AuthRejected)")
            }
        }.exceptionOrNull()
        assertEquals("The daemon at ws://127.0.0.1:1 refused the connection: Offline(reason=AuthRejected)", failure?.message)
        assertEquals(1, attempts)
        assertEquals(emptyList<Duration>(), sleeps)
    }

    @Test
    fun daemonHomeFailsFastWhenUnisolatedInsteadOfFallingBackToHostHome() {
        serve()
        live().use { live ->
            val failure = runCatching { live.daemonHome }.exceptionOrNull()
            assertTrue("expected failure without LANE_DAEMON_HOME, got $failure", failure is IllegalStateException)
        }
    }

    @Test
    fun daemonHomeIgnoresStaleLaneDirectoryWhenNotExplicitlyConfigured() {
        File(laneDir, "home/.factory").mkdirs()
        serve()
        live().use { live ->
            val failure = runCatching { live.daemonHome }.exceptionOrNull()
            assertTrue("expected failure for unconfigured stale lane home, got $failure", failure is IllegalStateException)
        }
    }

    @Test
    fun daemonHomeReturnsExplicitIsolatedHomeWhenPresent() {
        val isolated = File(laneDir, "home").apply { File(this, ".factory").mkdirs() }
        serve()
        live(configuredDaemonHome = isolated).use { live ->
            assertEquals(isolated, live.daemonHome)
        }
    }

    @Test
    fun daemonHomeFailsFastWhenConfiguredHomeHasNoFactoryDir() {
        val emptyHome = File(laneDir, "empty-home").apply { mkdirs() }
        serve()
        live(configuredDaemonHome = emptyHome).use { live ->
            val failure = runCatching { live.daemonHome }.exceptionOrNull()
            assertTrue("expected failure when configured home lacks .factory, got $failure", failure is IllegalStateException)
        }
    }

    @Test
    fun daemonHomeRejectsSymlinkedOrHostHome() {
        val target = File(laneDir, "real-home").apply { File(this, ".factory").mkdirs() }
        val link = File(laneDir, "link-home")
        Files.createSymbolicLink(link.toPath(), target.toPath())
        val hostHome = File(System.getProperty("user.home"))
        serve()
        live(configuredDaemonHome = link).use { live ->
            val failure = runCatching { live.daemonHome }.exceptionOrNull()
            assertTrue("expected failure for symlinked daemon home, got $failure", failure is IllegalStateException)
        }
        if (File(hostHome, ".factory").isDirectory) {
            live(configuredDaemonHome = hostHome).use { live ->
                val failure = runCatching { live.daemonHome }.exceptionOrNull()
                assertTrue("expected failure for host HOME, got $failure", failure is IllegalStateException)
            }
        }
    }

    private companion object {
        const val UNAVAILABLE_MESSAGE = "Authentication service is temporarily unavailable. Please try again."
        const val UNAVAILABLE_FAILURE = "Could not connect to the daemon at ws://127.0.0.1:1: daemon could not check the key: $UNAVAILABLE_MESSAGE"
    }
}
