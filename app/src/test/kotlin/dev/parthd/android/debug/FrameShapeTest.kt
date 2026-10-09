package dev.parthd.android.debug

import org.junit.Assert.assertEquals
import org.junit.Test

class FrameShapeTest {
    @Test
    fun aHistoryResponseKeepsItsIdAndSizeButNoMessageText() {
        val frame = """{"jsonrpc":"2.0","type":"response","id":"r7","result":{"messages":[{"id":"m1","role":"user","content":[{"type":"text","text":"my private plan, key synthetic-unregistered-credential"}]}],"hasMore":false}}"""

        assertEquals("""{"type":"response","id":"r7","bytes":${frame.length}}""", frameShape(frame))
    }

    @Test
    fun aNotificationKeepsItsMethodSessionAndNotificationType() {
        val frame = """{"type":"notification","jsonrpc":"2.0","method":"daemon.session_notification","params":{"sessionId":"s1","notification":{"type":"assistant_text_delta","textDelta":"secret words"}}}"""

        assertEquals(
            """{"type":"notification","method":"daemon.session_notification","sessionId":"s1","notification":"assistant_text_delta","bytes":${frame.length}}""",
            frameShape(frame),
        )
    }

    @Test
    fun aRequestDropsItsParamsAndAnErrorKeepsItsCodeAndMessage() {
        val request = """{"jsonrpc":"2.0","type":"request","id":"q1","method":"daemon.add_user_message","params":{"sessionId":"s1","text":"hello there"}}"""
        val error = """{"jsonrpc":"2.0","type":"response","id":"q1","error":{"code":-32602,"message":"Invalid request params","data":{"echo":"hello there"}}}"""

        assertEquals("""{"type":"request","id":"q1","method":"daemon.add_user_message","sessionId":"s1","bytes":${request.length}}""", frameShape(request))
        assertEquals("""{"type":"response","id":"q1","error":{"code":-32602,"message":"Invalid request params"},"bytes":${error.length}}""", frameShape(error))
    }

    @Test
    fun textThatIsNotJsonIsReducedToItsSize() {
        assertEquals("""{"unparsed":true,"bytes":11}""", frameShape("not a frame"))
    }
}
