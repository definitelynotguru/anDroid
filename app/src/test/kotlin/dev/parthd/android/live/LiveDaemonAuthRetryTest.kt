package dev.parthd.android.live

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
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger

/** [LiveDaemon] against a local fake daemon that refuses the next [refusals] key checks the way droid 0.244.0 does. */
class LiveDaemonAuthRetryTest {
    private val server = MockWebServer()
    private val laneDir = Files.createTempDirectory("live-retry").toFile()
    private val authenticates = AtomicInteger()
    private val refusals = AtomicInteger()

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

    private fun live() = LiveDaemon(url = "ws://127.0.0.1:${server.port}", key = "synthetic-key", laneDir = laneDir)

    private inner class FakeDaemon : WebSocketListener() {
        override fun onMessage(webSocket: WebSocket, text: String) {
            val frame = FrameCodec.json.parseToJsonElement(text).jsonObject
            val id = frame.getValue("id").jsonPrimitive.content
            val authenticate = frame["method"]?.jsonPrimitive?.content == "daemon.authenticate"
            if (authenticate) authenticates.incrementAndGet()
            val reply = if (authenticate && refusals.getAndDecrement() > 0) {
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
}
