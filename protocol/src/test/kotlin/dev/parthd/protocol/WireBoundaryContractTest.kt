package dev.parthd.protocol

import kotlinx.serialization.SerializationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class WireBoundaryContractTest {
    private val json = FrameCodec.json

    @Test
    fun blankExternalDisplayStringsNormalizeToNullAtTheProtocolBoundary() {
        val model = json.decodeFromString(
            ModelInfo.serializer(),
            """{"id":"m1","displayName":"   ","shortDisplayName":"","disabledReason":" ","variantBadge":"   ","promoLabel":"\t"}""",
        )
        assertNull(model.displayName)
        assertNull(model.shortDisplayName)
        assertNull(model.disabledReason)
        assertNull(model.variantBadge)
        assertNull(model.promoLabel)

        val available = json.decodeFromString(
            AvailableSession.serializer(),
            """{"sessionId":"s1","updatedAt":10,"title":"   ","cwd":"","repoRoot":"  ","mission":{"state":"running","title":" ","workingDirectory":""}}""",
        )
        assertNull(available.title)
        assertNull(available.cwd)
        assertNull(available.repoRoot)
        assertNull(available.mission?.title)
        assertNull(available.mission?.workingDirectory)

        val opened = json.decodeFromString(
            OpenedSession.serializer(),
            """{"sessionId":"s1","updatedAt":10,"workingState":"idle","title":" ","cwd":"\n"}""",
        )
        assertNull(opened.title)
        assertNull(opened.cwd)

        val search = json.decodeFromString(
            SessionSearchResult.serializer(),
            """{"sessionId":"s1","title":"  ","updatedAt":1793031051857.0483}""",
        )
        assertNull(search.title)

        val diff = json.decodeFromString(
            GetGitDiffResult.serializer(),
            """{"success":false,"unavailableReason":" ","unavailableMessage":"   "}""",
        )
        assertNull(diff.unavailableReason)
        assertNull(diff.unavailableMessage)

        val automation = json.decodeFromString(
            Automation.serializer(),
            """{"id":"a1","name":"Nightly","description":" ","schedule":"","model":"  ","computerId":"","computerName":"   "}""",
        )
        assertNull(automation.description)
        assertNull(automation.schedule)
        assertNull(automation.model)
        assertNull(automation.computerId)
        assertNull(automation.computerName)
    }

    @Test
    fun malformedPermissionOptionsAreDroppedWithoutFailingTheRequest() {
        val mixed = json.decodeFromString(
            PermissionRequest.serializer(),
            """{"sessionId":"s1","requestId":"r1","toolUses":[],"options":[
                "not-an-object",
                null,
                {"label":"Missing value"},
                {"label":123,"value":"proceed_always"},
                {"label":"Allow","value":"proceed_once"}
            ]}""",
        )
        assertEquals(listOf("proceed_once"), mixed.options.map { it.value.value })
        assertEquals(listOf("Allow"), mixed.options.map { it.label?.value })

        val allBad = json.decodeFromString(
            PermissionRequest.serializer(),
            """{"sessionId":"s1","requestId":"r2","toolUses":[],"options":["bad",null,{"label":"No value"},{"label":42,"value":"x"}]}""",
        )
        assertEquals(emptyList<PermissionOption>(), allBad.options)
    }

    @Test
    fun blankValuePermissionOptionsAreDroppedAndBlankLabelsNormalizeToNull() {
        val decoded = json.decodeFromString(
            PermissionRequest.serializer(),
            """{"sessionId":"s1","requestId":"r1","toolUses":[],"options":[
                {"label":"Yes, allow","value":"proceed_once"},
                {"label":"   ","value":"proceed_always"},
                {"value":"cancel"},
                {"label":"Phantom","value":"   "},
                {"label":"","value":""}
            ]}""",
        )
        assertEquals(3, decoded.options.size)
        assertEquals(listOf("proceed_once", "proceed_always", "cancel"), decoded.options.map { it.value.toString() })
        assertEquals(listOf("Yes, allow", null, null), decoded.options.map { it.label?.toString() })
    }

    @Test
    fun fractionalWireTimestampsDecodeAcrossAllTimestampDtos() {
        val available = json.decodeFromString(
            AvailableSession.serializer(),
            """{"sessionId":"s1","createdAt":1780000000.99,"updatedAt":1780000010.25,"mission":{"state":"running","elapsedMs":2160000.5}}""",
        )
        assertEquals(1_780_000_000L, available.createdAt)
        assertEquals(1_780_000_010L, available.updatedAt)
        assertEquals(2_160_000L, available.mission?.elapsedMs)

        val opened = json.decodeFromString(
            OpenedSession.serializer(),
            """{"sessionId":"s1","updatedAt":1780000011.8,"workingState":"idle"}""",
        )
        assertEquals(1_780_000_011L, opened.updatedAt)

        val list = json.decodeFromString(
            ListAvailableSessionsResult.serializer(),
            """{"sessions":[],"hasMore":true,"nextCursor":1780000005.5}""",
        )
        assertEquals(WireCursor("1780000005.5"), list.nextCursor)

        val loaded = json.decodeFromString(
            LoadSessionResult.serializer(),
            """{"settings":{"modelId":"m","reasoningEffort":"high"},"updatedAt":1780000020.4}""",
        )
        assertEquals(1_780_000_020L, loaded.updatedAt)

        val search = json.decodeFromString(
            SessionSearchResult.serializer(),
            """{"sessionId":"s1","title":"Fix CI","updatedAt":1793031051857.0483}""",
        )
        assertEquals(1_793_031_051_857L, search.updatedAt)

        val automation = json.decodeFromString(
            Automation.serializer(),
            """{"id":"a1","name":"Nightly","createdAt":1784000000000.9,"updatedAt":1784000000001.1}""",
        )
        assertEquals(1_784_000_000_000L, automation.createdAt)
        assertEquals(1_784_000_000_001L, automation.updatedAt)

        val ciJob = json.decodeFromString(
            CiJob.serializer(),
            """{"id":"j1","repoFullName":"org/repo","filePath":".github/workflows/ci.yml","createdAt":100.7,"updatedAt":200.3}""",
        )
        assertEquals(100L, ciJob.createdAt)
        assertEquals(200L, ciJob.updatedAt)

        val restSession = json.decodeFromString(
            RestSession.serializer(),
            """{"sessionId":"s1","createdAt":1784000000100.5,"updatedAt":1784000000200.8}""",
        )
        assertEquals(1_784_000_000_100L, restSession.createdAt)
        assertEquals(1_784_000_000_200L, restSession.updatedAt)

        val activity = json.decodeFromString(
            ActivityResult.serializer(),
            """{"lastActiveAt":1784000000999.99}""",
        )
        assertEquals(1_784_000_000_999L, activity.lastActiveAt)

        val prStatus = json.decodeFromString(
            PullRequestStatusResult.serializer(),
            """{"subject":{"sessionId":"s1"},"resolvedAt":1784000000500.5,"staleAfterMs":60000.25}""",
        )
        assertEquals(1_784_000_000_500L, prStatus.resolvedAt)
        assertEquals(60_000L, prStatus.staleAfterMs)

        val workstreamPage = json.decodeFromString(
            MissionSessionPageWire.serializer(),
            """{"sessions":[{"id":"o1","title":"   ","createdAt":1784000000010.5,"updatedAt":1784000000020.9}]}""",
        ).parse()
        assertNull(workstreamPage.sessions.single().session.title)
        assertEquals(1_784_000_000_010L, workstreamPage.sessions.single().session.createdAt)
        assertEquals(1_784_000_000_020L, workstreamPage.sessions.single().session.updatedAt)
    }

    @Test
    fun goldenRealDaemonPayloadsDecodeCleanlyAtTheBoundary() {
        val search = json.decodeFromString(
            SearchSessionsResult.serializer(),
            """{
                "query": "flaky",
                "sessions": [{
                    "sessionId": "s-real",
                    "title": "   ",
                    "updatedAt": 1793031051857.0483,
                    "hits": [{
                        "docId": "d1",
                        "kind": "message_text",
                        "toolName": "  ",
                        "messageRole": "assistant",
                        "snippets": ["Fixed the <mark>flaky</mark> test in CI"]
                    }]
                }]
            }""",
        )
        val result = search.sessions.single()
        assertNull(result.title)
        assertEquals(1_793_031_051_857L, result.updatedAt)
        assertNull(result.hits.single().toolName)
        assertEquals(listOf("Fixed the <mark>flaky</mark> test in CI"), result.hits.single().snippets)

        val loaded = json.decodeFromString(
            LoadSessionResult.serializer(),
            """{
                "settings": {"modelId": "claude-opus-5-5", "reasoningEffort": "high"},
                "cwd": "  ",
                "updatedAt": 1780000123.75,
                "session": {
                    "title": "",
                    "messages": [
                        {"id": "m1", "role": "user", "hiddenFromUserViews": true, "content": [{"type": "text", "text": "<system-reminder>internal</system-reminder>"}]},
                        {"id": "m2", "role": "assistant", "content": [
                            {"type": "tool_use", "id": "t1", "name": "TodoWrite", "input": {"todos": "1. [completed] Audit boundary"}},
                            {"type": "image", "source": {"type": "base64", "media_type": "image/png", "data": ""}},
                            {"type": "document", "source": {"type": "base64", "media_type": "application/pdf", "data": ""}}
                        ]}
                    ]
                },
                "pendingPermissions": [{
                    "requestId": "req-1",
                    "toolUses": [],
                    "options": [
                        {"label": "Allow", "value": "proceed_once"},
                        {"label": "  ", "value": "cancel"},
                        {"label": "Broken", "value": "   "}
                    ]
                }]
            }""",
        )
        assertNull(loaded.cwd)
        assertEquals(1_780_000_123L, loaded.updatedAt)
        assertNull(loaded.session.title)
        assertEquals(2, loaded.session.messages.size)
        val pending = loaded.pendingPermissions.single()
        assertEquals(listOf("proceed_once", "cancel"), pending.options.map { it.value.value })
        assertEquals(listOf("Allow", null), pending.options.map { it.label?.value })

        val titleEvent = json.decodeFromString(
            SessionEvent.TitleUpdated.serializer(),
            """{"sessionId":"s-real","title":"   ","updateType":"auto"}""",
        )
        assertNull(titleEvent.title)

        val turnCompleted = json.decodeFromString(
            SessionEvent.AgentTurnCompleted.serializer(),
            """{"sessionId":"s-real","reason":"end_turn","durationMs":1542.89}""",
        )
        assertEquals(1_542L, turnCompleted.durationMs)
    }

    @Test
    fun boundaryPrimitivesRejectInvalidValuesAndPreserveSurrogatePairs() {
        assertThrows(IllegalArgumentException::class.java) { NonBlankString("   ") }
        assertThrows(SerializationException::class.java) {
            json.decodeFromString(NonBlankStringSerializer, "\"  \"")
        }
        assertThrows(SerializationException::class.java) {
            json.decodeFromString(NullableNonBlankStringSerializer, "123")
        }

        assertEquals(0L, json.decodeFromString(EpochLongSerializer, "0.95"))
        assertEquals(0L, json.decodeFromString(EpochLongSerializer, "1e-10000000"))
        assertEquals(-1L, json.decodeFromString(EpochLongSerializer, "-1.9"))
        assertEquals(1_780_000_000_000L, json.decodeFromString(EpochLongSerializer, "1.78e12"))
        assertThrows(SerializationException::class.java) {
            json.decodeFromString(EpochLongSerializer, "\"1780000000\"")
        }
        assertThrows(SerializationException::class.java) {
            json.decodeFromString(EpochLongSerializer, "1e10000000")
        }

        assertEquals("a…", "a😀b".truncateCodePoints(2))
        assertEquals("…", "😀b".truncateCodePoints(1))
        assertEquals("…", "abc".truncateCodePoints(0))
        assertEquals("abc", "abc".truncateCodePoints(3))
        assertEquals(1, "a😀b".codePointSafeEnd(2))
        assertEquals(3, "a😀b".codePointSafeStart(2))
    }

    @Test
    fun epochLongSerializerHandlesLongBoundariesFractionalAndOutOfRangeValues() {
        assertEquals(Long.MIN_VALUE, json.decodeFromString(EpochLongSerializer, "-9223372036854775808"))
        assertEquals(Long.MAX_VALUE, json.decodeFromString(EpochLongSerializer, "9223372036854775807"))
        assertEquals(Long.MIN_VALUE, json.decodeFromString(EpochLongSerializer, "-9223372036854775808.0"))
        assertEquals(Long.MAX_VALUE, json.decodeFromString(EpochLongSerializer, "9223372036854775807.0"))
        assertEquals(Long.MIN_VALUE, json.decodeFromString(EpochLongSerializer, "-9223372036854775808.9999"))
        assertEquals(Long.MAX_VALUE, json.decodeFromString(EpochLongSerializer, "9223372036854775807.9999"))
        assertEquals(1_793_031_051_857L, json.decodeFromString(EpochLongSerializer, "1793031051857.0483"))
        assertEquals(0L, json.decodeFromString(EpochLongSerializer, "-0.99"))

        for (outOfRange in listOf("9223372036854775808", "-9223372036854775809", "9223372036854775808.0", "-9223372036854775809.0", "1e19", "-1e19")) {
            assertThrows(outOfRange, SerializationException::class.java) {
                json.decodeFromString(EpochLongSerializer, outOfRange)
            }
        }
    }

    @Test
    fun wireCursorPreservesFractionalPrecisionVerbatimAndRejectsNonNumbers() {
        val result = json.decodeFromString(
            ListAvailableSessionsResult.serializer(),
            """{"sessions":[],"hasMore":true,"nextCursor":100.8}""",
        )
        assertEquals(WireCursor("100.8"), result.nextCursor)
        assertEquals("100.8", result.nextCursor?.token)

        val encoded = json.encodeToString(
            ListAvailableSessionsParams.serializer(),
            ListAvailableSessionsParams(limit = 60, endBefore = result.nextCursor),
        )
        assertEquals("""{"limit":60,"endBefore":100.8}""", encoded)

        val integerCursor = WireCursor(1_700_000_800L)
        assertEquals(WireCursor("1700000800"), integerCursor)
        assertEquals(
            """{"endBefore":1700000800}""",
            json.encodeToString(ListAvailableSessionsParams.serializer(), ListAvailableSessionsParams(endBefore = integerCursor)),
        )

        assertEquals(true, WireCursor("100.5") < WireCursor("100.8"))
        assertEquals(0, WireCursor("100.8").compareTo(WireCursor("100.80")))
        assertEquals(true, WireCursor("100.8") > WireCursor(100L))

        for (invalid in listOf("\"100.8\"", "true", "false", "{}", "[]", "\"abc\"")) {
            assertThrows(invalid, SerializationException::class.java) {
                json.decodeFromString(WireCursor.serializer(), invalid)
            }
        }
        assertThrows(IllegalArgumentException::class.java) { WireCursor("not-a-number") }
        assertThrows(IllegalArgumentException::class.java) { WireCursor("01") }
    }
}
