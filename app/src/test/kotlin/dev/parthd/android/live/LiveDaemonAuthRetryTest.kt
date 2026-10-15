package dev.parthd.android.live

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

/** [LiveDaemon]'s connect against a local fake daemon whose authenticate rejects the key a set number of times. */
class LiveDaemonAuthRetryTest {
    private val server = MockWebServer()
    private val laneDir = Files.createTempDirectory("live-retry").toFile()
    private val authenticates = AtomicInteger()

    @After
    fun tearDown() {
        server.close()
        laneDir.deleteRecursively()
    }

    private fun serve(rejections: Int) {
        repeat(LiveDaemon.AUTH_ATTEMPTS) {
            server.enqueue(MockResponse.Builder().webSocketUpgrade(FakeDaemon(rejections)).build())
        }
        server.start()
    }

    private inner class FakeDaemon(private val rejections: Int) : WebSocketListener() {
        override fun onMessage(webSocket: WebSocket, text: String) {
            val frame = FrameCodec.json.parseToJsonElement(text).jsonObject
            val id = frame.getValue("id").jsonPrimitive.content
            val reply = if (frame["method"]?.jsonPrimitive?.content == "daemon.authenticate" && authenticates.incrementAndGet() <= rejections) {
                """"error":{"code":${DaemonError.AUTHENTICATION_ERROR},"message":"TimeoutError: The operation timed out."}"""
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
    fun twoRejectedAuthenticatesThenASuccessConnect() {
        serve(rejections = 2)
        LiveDaemon(url = "ws://127.0.0.1:${server.port}", key = "synthetic-key", laneDir = laneDir).close()
        assertEquals(3, authenticates.get())
    }

    @Test
    fun aKeyRejectedOnEveryAttemptFailsAfterThree() {
        serve(rejections = Int.MAX_VALUE)
        val failure = runCatching { LiveDaemon(url = "ws://127.0.0.1:${server.port}", key = "synthetic-key", laneDir = laneDir) }.exceptionOrNull()
        assertTrue("$failure", failure is AssertionError && failure.message.orEmpty().contains("refused the connection: Offline(reason=AuthRejected)"))
        assertEquals(3, authenticates.get())
    }
}
