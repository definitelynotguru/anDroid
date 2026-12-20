package dev.parthd.android.chat

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import dev.parthd.android.MachineId
import dev.parthd.android.missions.missionRows
import dev.parthd.android.sessions.mergeSessions
import dev.parthd.android.sessions.snippetOf
import dev.parthd.protocol.AvailableSession
import dev.parthd.protocol.FrameCodec
import dev.parthd.protocol.OpenedSession
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class CodepointPreviewTest {
    private fun assertNoBrokenSurrogates(label: String, text: String) {
        var i = 0
        while (i < text.length) {
            val c = text[i]
            if (c.isHighSurrogate()) {
                assertFalse("$label left an unpaired high surrogate at $i", i + 1 >= text.length || !text[i + 1].isLowSurrogate())
                i += 2
            } else {
                assertFalse("$label left an unpaired low surrogate at $i", c.isLowSurrogate())
                i++
            }
        }
    }

    @Test
    fun resultTextNeverSplitsASurrogatePairAtThePreviewCap() {
        val text = "a".repeat(RESULT_PREVIEW_CHARS - 1) + "\uD83D\uDE00 tail"
        val preview = resultText(JsonPrimitive(text))!!
        assertNoBrokenSurrogates("resultText", preview)
        assertEquals("a".repeat(RESULT_PREVIEW_CHARS - 1), preview)
    }

    @Test
    fun clipSafeTextNeverSplitsASurrogatePair() {
        val suffixLen = "\n\n...(truncated for clipboard)".length
        val max = suffixLen + 11
        val text = "a".repeat(10) + "\uD83D\uDE00" + "b".repeat(50)
        val clipped = clipSafeText(text, maxChars = max)
        assertNoBrokenSurrogates("clipSafeText", clipped)
        assertEquals("a".repeat(10) + "\n\n...(truncated for clipboard)", clipped)
    }

    @Test
    fun skippedFileNameShorteningNeverSplitsASurrogatePair() {
        val resources = ApplicationProvider.getApplicationContext<Context>().resources
        // High surrogate at index 13 (prefix cut at 14) and low surrogate at length - 9 (suffix cut at 9).
        val emojiFile = "a".repeat(13) + "\uD83D\uDE00" + "b".repeat(4) + "\uD83D\uDE00" + "12345678"
        val rendered = skippedText(resources, Skipped(emojiFile, SkipReason.TooLarge))
        assertNoBrokenSurrogates("skippedText", rendered)
    }

    @Test
    fun snippetLeadTrimNeverSplitsASurrogatePair() {
        // Without spaces, raw lead cut lands directly on the low surrogate of the emoji at index 1.
        val raw = "x\uD83D\uDE00" + "a".repeat(23) + "<mark>needle</mark>"
        val snippet = snippetOf(raw)
        assertNoBrokenSurrogates("snippetOf", snippet.text)
        val marked = snippet.marks.single()
        assertEquals("needle", snippet.text.substring(marked))
    }

    @Test
    fun blankLiveOrMissionTitlesFromWireDoNotShadowFallbackTitles() {
        val available = FrameCodec.json.decodeFromString(
            AvailableSession.serializer(),
            """{"sessionId":"s1","updatedAt":10,"title":"Stored Title","cwd":"/repo/app","mission":{"state":"running","title":"   ","workingDirectory":"  "},"decompSessionType":"orchestrator"}""",
        )
        val opened = FrameCodec.json.decodeFromString(
            OpenedSession.serializer(),
            """{"sessionId":"s1","updatedAt":20,"workingState":"idle","title":"   ","cwd":"  "}""",
        )
        val merged = mergeSessions(MachineId("box"), listOf(available), listOf(opened)).single()
        assertEquals("Stored Title", merged.title)
        assertEquals("/repo/app", merged.cwd)

        val mission = missionRows(MachineId("box"), "Box", listOf(available)).single()
        assertEquals("Stored Title", mission.title)
        assertEquals("/repo/app", mission.workingDirectory)
    }
}
