package dev.parthd.android.debug

import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.Assert.assertEquals
import org.junit.Test

class HttpEventListenerTest {
    @Test
    fun theCallUrlKeepsOnlyOriginAndPath() {
        val debug = RecordingDebugLog()
        val call = OkHttpClient().newCall(
            Request.Builder()
                .url("https://user:synthetic-pass-1@api.factory.ai/api/v0/computers?token=synthetic-query-1#frag")
                .header("Authorization", "Bearer synthetic-header-1")
                .build(),
        )

        HttpEventListener(debug).create(call).callStart(call)

        val entry = debug.entries.single()
        assertEquals("call start", entry.message)
        assertEquals(setOf("method", "url"), entry.data!!.keys)
        assertEquals("https://api.factory.ai/api/v0/computers", entry.data!!.getValue("url").jsonPrimitive.content)
    }
}
