package dev.parthd.protocol

import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Boundary contract tests pinning real daemon and cloud payload quirks at `:protocol` decode:
 * blank optional display strings normalize to null, blank-value permission options are dropped,
 * and fractional epoch numbers decode cleanly across all timestamp DTOs.
 */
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
        assertEquals(1_780_000_005L, list.nextCursor)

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
}
