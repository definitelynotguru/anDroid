package dev.parthd.android.missions

import dev.parthd.android.MachineId
import dev.parthd.protocol.AvailableSession
import dev.parthd.protocol.MissionFeature
import dev.parthd.protocol.MissionProgressEntry
import dev.parthd.protocol.MissionSnapshot
import dev.parthd.protocol.MissionState
import dev.parthd.protocol.MissionSummary
import dev.parthd.protocol.SessionTag
import dev.parthd.protocol.FrameCodec
import dev.parthd.protocol.NonBlankString
import dev.parthd.protocol.WorkerState
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MissionsTest {
    private fun tag(role: String) = SessionTag(MISSION_TAG, mapOf("role" to role, "missionId" to "m"))

    @Test
    fun rowsKeepOnlyOrchestratorsAndCarryTheListedMission() {
        val sessions = listOf(
            AvailableSession(
                sessionId = "o1",
                createdAt = 1_700_000_000,
                updatedAt = 1_700_000_500,
                title = NonBlankString("Session title"),
                cwd = NonBlankString("/elsewhere"),
                tags = listOf(tag(ROLE_ORCHESTRATOR)),
                mission = MissionSummary(MissionState.Running, title = NonBlankString("Checkout redesign"), workingDirectory = NonBlankString("/work/shop/"), completedFeatures = 3, totalFeatures = 8, elapsedMs = 60_000),
            ),
            AvailableSession(sessionId = "w1", updatedAt = 1, tags = listOf(tag(ROLE_WORKER))),
            AvailableSession(sessionId = "gone", updatedAt = 1, archivedAt = "2025-01-01T00:00:00Z", mission = MissionSummary(MissionState.Completed)),
            AvailableSession(sessionId = "plain", updatedAt = 1, title = NonBlankString("Not a mission")),
            AvailableSession(sessionId = "o2", updatedAt = 1_700_000_100, cwd = NonBlankString("/work/api"), tags = listOf(tag(ROLE_ORCHESTRATOR))),
        )

        val rows = missionRows(MachineId("box"), "Workstation", sessions)

        assertEquals(listOf("o1", "o2"), rows.map { it.sessionId })
        assertEquals(
            MissionRow("o1", MachineId("box"), "Workstation", "Checkout redesign", MissionState.Running, "shop", 3, 8, 1_700_000_000, 1_700_000_500, 60_000, workingDirectory = "/work/shop/"),
            rows[0],
        )
        assertEquals(MissionRow("o2", MachineId("box"), "Workstation", "Mission", MissionState.Unknown, "api", 0, 0, 1_700_000_100, 1_700_000_100, null, untitled = true, workingDirectory = "/work/api"), rows[1])
    }

    @Test
    fun anyWorkerTagOrArchiveDropsARowAndBlankTitlesAndMissingTimesFallBack() {
        val sessions = listOf(
            AvailableSession(sessionId = "both", updatedAt = 1, tags = listOf(tag(ROLE_ORCHESTRATOR), tag(ROLE_WORKER))),
            AvailableSession(sessionId = "worker", updatedAt = 1, tags = listOf(tag(ROLE_WORKER)), mission = MissionSummary(MissionState.Running, title = NonBlankString("Worker"))),
            AvailableSession(sessionId = "archived", updatedAt = 1, archivedAt = "2025-01-01T00:00:00Z", tags = listOf(tag(ROLE_ORCHESTRATOR))),
            FrameCodec.json.decodeFromString(
                AvailableSession.serializer(),
                """{"sessionId":"blank","updatedAt":1700000500,"title":"Session title","mission":{"state":"running","title":"  ","createdAt":"2023-11-14T22:13:20Z"}}""",
            ),
            FrameCodec.json.decodeFromString(
                AvailableSession.serializer(),
                """{"sessionId":"untimed","updatedAt":1700000400,"title":" ","tags":[{"name":"$MISSION_TAG","metadata":{"role":"$ROLE_ORCHESTRATOR","missionId":"m"}}]}""",
            ),
        )

        val rows = missionRows(MachineId("box"), "Workstation", sessions)

        assertEquals(listOf("blank", "untimed"), rows.map { it.sessionId })
        assertEquals(listOf("Session title", "Mission"), rows.map { it.title })
        assertEquals(listOf(1_700_000_000L, 1_700_000_400L), rows.map { it.createdAt })
    }

    @Test
    fun anOrchestratorIsKnownByItsTypeItsTagOrALegacyTagAndOtherSessionsStayOut() {
        val listed = MissionSummary(MissionState.Running, title = NonBlankString("Listed"))
        val sessions = listOf(
            AvailableSession(sessionId = "by-type", updatedAt = 6, decompSessionType = "orchestrator"),
            AvailableSession(sessionId = "by-tag", updatedAt = 5, tags = listOf(tag(ROLE_ORCHESTRATOR))),
            AvailableSession(sessionId = "legacy", updatedAt = 4, tags = listOf(SessionTag("mission-orchestrator", mapOf("missionId" to "legacy")))),
            AvailableSession(sessionId = "untagged", updatedAt = 3, mission = listed),
            AvailableSession(sessionId = "worker-type", updatedAt = 2, decompSessionType = "worker", mission = listed),
            AvailableSession(sessionId = "legacy-worker", updatedAt = 2, tags = listOf(SessionTag("mission-worker", mapOf("missionId" to "legacy"))), mission = listed),
            AvailableSession(sessionId = "v2-worker", updatedAt = 2, tags = listOf(SessionTag("mission-v2", mapOf("kind" to "agent", "missionId" to "m"))), mission = listed),
            // A chat that carries mission metadata but no orchestrator mark, as a raw title showed up in the list.
            AvailableSession(
                sessionId = "chat",
                updatedAt = 1,
                title = NonBlankString("user?chat.Responding to user greeting message."),
                tags = listOf(SessionTag("btw-fork")),
                mission = MissionSummary(MissionState.Running, title = NonBlankString("user?chat.Responding to user greeting message.")),
            ),
        )
        assertEquals(listOf("by-type", "by-tag", "legacy", "untagged"), missionRows(MachineId("box"), "Workstation", sessions).map { it.sessionId })
    }

    @Test
    fun titlesDecodeHtmlEntities() {
        val row = missionRows(
            MachineId("box"),
            "Workstation",
            listOf(AvailableSession(sessionId = "o1", updatedAt = 1, tags = listOf(tag(ROLE_ORCHESTRATOR)), mission = MissionSummary(MissionState.Running, title = NonBlankString("Lunex VM - 8-bit Virtual CPU &amp; Assembly Emulator")))),
        ).single()
        assertEquals("Lunex VM - 8-bit Virtual CPU & Assembly Emulator", row.title)
        assertEquals("<a href=\"x\">Tom's</a> & co", decodeEntities("&lt;a href=&quot;x&quot;&gt;Tom&#39;s&lt;/a&gt; &amp; co"))
        assertEquals("caf\u00e9 \u2014 \ud83d\ude80 it's", decodeEntities("caf&#233; &#x2014; &#X1F680; it&apos;s"))
        assertEquals("&amp;lt; stays once, &bogus; &#0; &#xZZ; & alone", decodeEntities("&amp;amp;lt; stays once, &bogus; &#0; &#xZZ; & alone"))
    }

    @Test
    fun runningIsEveryStateButPausedAndCompleted() {
        val running = MissionState.entries.filter(MissionFilter.Running::matches)
        assertEquals(MissionState.entries - MissionState.Paused - MissionState.Completed, running)
        assertEquals(listOf(MissionState.Paused), MissionState.entries.filter(MissionFilter.Paused::matches))
        assertEquals(listOf(MissionState.Completed), MissionState.entries.filter(MissionFilter.Completed::matches))
        assertEquals(MissionState.entries, MissionState.entries.filter(MissionFilter.All::matches))
        assertEquals("No missions yet", MissionFilter.All.empty)
    }

    @Test
    fun pauseShowsWhileRunningAndResumeWhilePaused() {
        assertEquals(listOf(MissionState.Running, MissionState.OrchestratorTurn), MissionState.entries.filter(::canPause))
        assertEquals(listOf(MissionState.Paused), MissionState.entries.filter(::canResume))
    }

    private fun feature(id: String, status: String, milestone: String? = null, skill: String? = null, workers: List<String> = emptyList()) =
        MissionFeature(id = id, status = status, milestone = NonBlankString.of(milestone), skillName = NonBlankString.of(skill), workerSessionIds = workers)

    @Test
    fun featuresGroupByMilestoneFinishedFirstThenStartedThenPending() {
        val features = listOf(
            feature("ui-shell", "pending", "ui"),
            feature("cart-api", "in_progress", "core-api"),
            feature("auth", "completed", "foundation"),
            feature("orders-api", "completed", "core-api"),
            feature("dropped", "cancelled", "core-api"),
            feature("schema", "completed", "foundation"),
            feature("loose-end", "pending"),
        )

        val groups = groupFeatures(features)

        assertEquals(listOf("Milestone 1 · Foundation", "Milestone 2 · Core Api", "Milestone 3 · Ui", "Milestone 4 · Unassigned"), groups.map { it.heading })
        assertEquals(listOf("orders-api", "cart-api", "dropped"), groups[1].features.map { it.id })
        assertEquals(listOf("auth", "schema"), groups[0].features.map { it.id })
        assertEquals(emptyList<MilestoneGroup>(), groupFeatures(emptyList()))
    }

    @Test
    fun pendingMilestonesKeepPlanOrderCountingFromTheirFirstNonValidatorFeature() {
        val features = listOf(
            feature("check-b", "pending", "b", skill = "scrutiny-validator"),
            feature("a1", "pending", "a"),
            feature("b1", "pending", "b"),
        )
        assertEquals(listOf("a", "b"), groupFeatures(features).map { it.milestone })
    }

    private val mission = MissionSnapshot(
        state = MissionState.Running,
        features = listOf(
            feature("checkout-form", "completed", "ui", workers = listOf("w1")),
            feature("cart-api", "in_progress", "core", workers = listOf("w2")),
            feature("scrutiny-core", "pending", "core", skill = "scrutiny-validator", workers = listOf("v1")),
        ),
        workerSessionIds = listOf("w1", "w2", "v1"),
        workerStates = mapOf("w1" to WorkerState("2025-06-01T10:00:00Z", completedAt = "2025-06-01T10:20:00Z", exitCode = 0)),
    )

    @Test
    fun workersAreNumberedApartFromValidatorsAndKnowTheirFeature() {
        assertEquals(
            listOf(
                WorkerRow("w1", "Worker #1", WorkerStatus.Done, feature = "Checkout form"),
                WorkerRow("w2", "Worker #2", WorkerStatus.Running, feature = "Cart api"),
                WorkerRow("v1", "Validator #1", WorkerStatus.Running, feature = "Scrutiny core"),
            ),
            workerRows(mission),
        )
    }

    @Test
    fun aWorkerWithNoStateButACompletedLogEntryIsDone() {
        val logged = MissionSnapshot(
            state = MissionState.Running,
            workerSessionIds = listOf("w1", "w2"),
            progressLog = listOf(MissionProgressEntry.WorkerCompleted("2025-06-01T10:20:00Z", "w1", "checkout-form", successState = "failure", exitCode = 2)),
        )
        assertEquals(
            listOf(
                WorkerRow("w1", "Worker #1", WorkerStatus.Failed(2), feature = null),
                WorkerRow("w2", "Worker #2", WorkerStatus.Running, feature = null),
            ),
            workerRows(logged),
        )
    }

    @Test
    fun aStartedStateYieldsToACompletedLogEntryAndACompletedAtAloneIsDone() {
        val t = "2025-06-01T10:00:00Z"
        val mixed = MissionSnapshot(
            state = MissionState.Running,
            workerSessionIds = listOf("w1", "w2"),
            workerStates = mapOf("w1" to WorkerState(t), "w2" to WorkerState(t, completedAt = "2025-06-01T10:20:00Z")),
            progressLog = listOf(MissionProgressEntry.WorkerCompleted("2025-06-01T10:20:00Z", "w1", "checkout-form", successState = "failure", exitCode = 2)),
        )
        assertEquals(
            listOf(
                WorkerRow("w1", "Worker #1", WorkerStatus.Failed(2), feature = null),
                WorkerRow("w2", "Worker #2", WorkerStatus.Done, feature = null),
            ),
            workerRows(mixed),
        )
    }

    @Test
    fun theLastCompletedOrFailedEntryDecidesHowAWorkerEnded() {
        val t = "2025-06-01T10:00:00Z"
        val ended = WorkerState(t, completedAt = t, exitCode = 0)
        val mission = MissionSnapshot(
            state = MissionState.Running,
            workerSessionIds = listOf("ok", "crashed", "partial", "broke", "broke-later", "credits", "exit-only", "exit-zero"),
            workerStates = mapOf("ok" to ended, "crashed" to ended, "broke-later" to ended, "exit-only" to WorkerState(t, exitCode = 137), "exit-zero" to ended),
            progressLog = listOf(
                MissionProgressEntry.WorkerCompleted(t, "ok", "a", successState = "success", exitCode = 0),
                MissionProgressEntry.WorkerFailed(t, "crashed", "s", reason = NonBlankString("Worker process exited unexpectedly")),
                MissionProgressEntry.WorkerCompleted(t, "partial", "a", successState = "partial", exitCode = 0),
                MissionProgressEntry.WorkerCompleted(t, "broke", "a", successState = "failure", exitCode = 1),
                MissionProgressEntry.WorkerCompleted(t, "broke-later", "a", successState = "success", exitCode = 0),
                MissionProgressEntry.WorkerFailed(t, "broke-later", "s", exitCode = 2, reason = null, failureReason = "worker_exited_without_handoff"),
                MissionProgressEntry.WorkerFailed(t, "credits", "s", reason = null, failureReason = "unrecoverable_usage_402"),
            ),
        )
        assertEquals(
            listOf(
                WorkerStatus.Done,
                WorkerStatus.Failed(0, "Worker process exited unexpectedly"),
                WorkerStatus.Failed(0),
                WorkerStatus.Failed(1),
                WorkerStatus.Failed(2, failureReason = "worker_exited_without_handoff"),
                WorkerStatus.Failed(null, failureReason = "unrecoverable_usage_402"),
                WorkerStatus.Failed(137),
                WorkerStatus.Done,
            ),
            workerRows(mission).map { it.status },
        )
    }

    @Test
    fun aBlankWorkerFailedReasonFromWireIsAbsent() {
        val entry = FrameCodec.json.decodeFromString(
            MissionProgressEntry.serializer(),
            """{"timestamp":"t","type":"worker_failed","workerSessionId":"w1","spawnId":"s","exitCode":2,"reason":"   "}""",
        ) as MissionProgressEntry.WorkerFailed
        assertNull(entry.reason)
        assertNull((workerStatus(MissionSnapshot(MissionState.Running, progressLog = listOf(entry)), "w1") as WorkerStatus.Failed).reason)
    }

    @Test
    fun logLinesFollowDesktopsTemplates() {
        val t = "2025-06-01T10:00:00Z"
        val lines = listOf(
            MissionProgressEntry.MissionAccepted(t, "Checkout"),
            MissionProgressEntry.MissionRunStarted(t),
            MissionProgressEntry.MissionRunStarted(t, NonBlankString("Starting with the API")),
            MissionProgressEntry.WorkerStarted(t, "w2", "s2", featureId = "cart-api"),
            MissionProgressEntry.WorkerStarted(t, "w2", "s3", featureId = "cart-api", modelId = NonBlankString("m-small"), substitutedFromModelId = NonBlankString("m-big")),
            MissionProgressEntry.WorkerSelectedFeature(t, "w1", "checkout-form"),
            MissionProgressEntry.WorkerCompleted(t, "w1", "checkout-form", successState = "success", exitCode = 0),
            MissionProgressEntry.WorkerFailed(t, "w2", "s2", exitCode = 1, reason = NonBlankString("Exited without a handoff")),
            MissionProgressEntry.WorkerFailed(t, null, "s9", reason = NonBlankString("Out of credits")),
            MissionProgressEntry.WorkerPaused(t, "w2"),
            MissionProgressEntry.WorkerStarted(t, "v1", "s4", featureId = "scrutiny-core"),
            MissionProgressEntry.MilestoneValidationTriggered(t, "core-api", "scrutiny-core"),
            MissionProgressEntry.WorkerStarted(t, "orc", "s5"),
            MissionProgressEntry.MissionPaused(t, "feature_retry_limit_exceeded"),
            MissionProgressEntry.MissionResumed(t),
            MissionProgressEntry.HandoffItemsDismissed(t),
        ).map { logLine(it, mission, orchestratorId = "orc") }

        assertEquals(
            listOf(
                "Mission accepted",
                "Run started",
                "Run started · Starting with the API",
                "Worker #2 started Cart api",
                "Worker #2 started Cart api (m-big blocked by org policy, using m-small)",
                "Worker #1 selected Checkout form",
                "Worker #1 completed Checkout form",
                "Worker #2 failed Cart api · Exited without a handoff",
                "Worker failed · Out of credits",
                "Worker #2 paused Cart api",
                "Validator #1 started Scrutiny core",
                "Validator started Core Api",
                "Orchestrator started orc",
                "Mission paused",
                "Mission resumed",
                "Handoff items dismissed",
            ),
            lines,
        )
    }

    @Test
    fun anUnknownEntryIsANeutralLineNamingItsType() {
        val entry = MissionProgressEntry.Unknown("2025-06-01T10:00:00Z", "scope_changed", JsonObject(emptyMap()))
        assertEquals("Scope changed", logLine(entry, mission, "orc"))
    }

    @Test
    fun theLogsRunsWinOverTheListedTime() {
        val log = listOf(
            MissionProgressEntry.MissionAccepted("2025-06-01T10:00:00Z", "x"),
            MissionProgressEntry.MissionRunStarted("2025-06-01T10:30:00.000+00:00"),
        )
        val now = 1_748_775_600_000 + 3_600_000
        assertEquals(90 * 60_000L, elapsedMs(42, MissionSnapshot(MissionState.Running, progressLog = log), now))
        assertEquals(0L, elapsedMs(null, MissionSnapshot(MissionState.Completed, progressLog = log), now))
        assertEquals(null, elapsedMs(null, MissionSnapshot(MissionState.Running), now))
        assertEquals(null, elapsedMs(null, MissionSnapshot(MissionState.Running, progressLog = listOf(MissionProgressEntry.MissionRunStarted("not a time"))), now))
        assertEquals("2h 5m", formatElapsed(125 * 60_000L))
        assertEquals("45s", formatElapsed(45_000))
    }

    @Test
    fun activeTimeSumsTheRunsInTheLogAndLeavesOutPausesAndPlanning() {
        // Planned and paused months ago, then resumed half an hour ago: once read as 3147h 36m.
        val now = 1_781_185_000_000
        val accepted = now - 3147 * 3_600_000L - 36 * 60_000L
        fun iso(ms: Long) = java.time.Instant.ofEpochMilli(ms).toString()
        val log = listOf(
            MissionProgressEntry.MissionAccepted(iso(accepted), "Lunex VM"),
            MissionProgressEntry.MissionRunStarted(iso(accepted + 60_000)),
            MissionProgressEntry.MissionPaused(iso(accepted + 6 * 60_000)),
            MissionProgressEntry.MissionResumed(iso(now - 30 * 60_000)),
        )
        assertEquals(35 * 60_000L, elapsedMs(null, MissionSnapshot(MissionState.Running, progressLog = log), now))
        assertEquals(35 * 60_000L, elapsedMs(9_999_999, MissionSnapshot(MissionState.Running, progressLog = log), now))
        // Not running, a run left open ends at the last entry.
        val unclosed = listOf(log[1], MissionProgressEntry.MissionAccepted(iso(accepted + 11 * 60_000), "x"))
        assertEquals(10 * 60_000L, elapsedMs(null, MissionSnapshot(MissionState.Completed, progressLog = unclosed), now))
        // No run in the log yet: the daemon's time, else unknown.
        val planned = MissionSnapshot(MissionState.Planning, progressLog = log.take(1))
        assertEquals(null, elapsedMs(null, planned, now))
        assertEquals(42L, elapsedMs(42, planned, now))
        // A log that ends on its run start counts nothing, so the daemon's time stands.
        val justStarted = MissionSnapshot(MissionState.Completed, progressLog = listOf(log[1]))
        assertEquals(0L, elapsedMs(null, justStarted, now))
        assertEquals(42L, elapsedMs(42, justStarted, now))
    }

    @Test
    fun activeTimeIsNullWhenUnknownAndFormatsAnyKnownTimeIncludingZero() {
        assertEquals(null, activeTime(null))
        assertEquals("0s", activeTime(0))
        assertEquals("35m", activeTime(35 * 60_000L))
    }

    @Test
    fun theListedTimeKeepsCountingOnlyWhileTheOrchestratorDrivesTheRun() {
        val fetched = 1_748_775_600_000
        val now = fetched + 5_000
        assertEquals(65_000L, elapsedMs(60_000, MissionSnapshot(MissionState.Running), now, listedAtMs = fetched))
        assertEquals(65_000L, elapsedMs(60_000, MissionSnapshot(MissionState.OrchestratorTurn), now, listedAtMs = fetched))
        assertEquals(60_000L, elapsedMs(60_000, MissionSnapshot(MissionState.Paused), now, listedAtMs = fetched))
        assertEquals(60_000L, elapsedMs(60_000, MissionSnapshot(MissionState.Completed), now, listedAtMs = fetched))
        assertEquals(60_000L, elapsedMs(60_000, MissionSnapshot(MissionState.Running), fetched - 1_000, listedAtMs = fetched))
    }

    @Test
    fun elapsedClampsReversedTimesAndSkipsOnesItCannotRead() {
        val log = listOf(
            MissionProgressEntry.MissionAccepted("garbled", "x"),
            MissionProgressEntry.MissionRunStarted("2025-06-01T10:30:00Z"),
            MissionProgressEntry.MissionResumed("2025-06-01T10:00:00Z"),
        )
        assertEquals(0L, elapsedMs(null, MissionSnapshot(MissionState.Completed, progressLog = log), 0))
        assertEquals(0L, elapsedMs(null, MissionSnapshot(MissionState.Running, progressLog = log), 1_748_773_800_000 - 60_000))
        assertEquals(60_000L, elapsedMs(null, MissionSnapshot(MissionState.Running, progressLog = log), 1_748_773_800_000 + 60_000))
        val unreadableEnd = listOf(MissionProgressEntry.MissionAccepted("2025-06-01T10:00:00Z", "x"), MissionProgressEntry.MissionResumed("garbled"))
        assertEquals(null, elapsedMs(null, MissionSnapshot(MissionState.Completed, progressLog = unreadableEnd), 1_748_772_000_000 + 60_000))
    }

    @Test
    fun rowsRememberWhenTheyWereFetched() {
        val rows = missionRows(MachineId("box"), "Workstation", listOf(AvailableSession(sessionId = "o1", updatedAt = 1, tags = listOf(tag(ROLE_ORCHESTRATOR)))), fetchedAtMs = 123)
        assertEquals(123L, rows.single().fetchedAtMs)
    }

    @Test
    fun theStateLabelsAreDesktops() {
        assertEquals("Orchestrator turn", stateLabel(MissionState.OrchestratorTurn))
        assertEquals("Awaiting input", stateLabel(MissionState.AwaitingInput))
        assertEquals(null, stateLabel(MissionState.Unknown))
        assertTrue(isValidator(feature("x", "pending", skill = "user-testing-validator")))
        assertFalse(isValidator(null))
    }
    @Test
    fun shortPathAndMissionTimestampFormatRealValuesAndKeepSafeDefaults() {
        assertEquals("~/proj", shortPath("/home/dev/proj"))
        assertEquals("~", shortPath("/Users/dev/"))
        assertEquals("/homework/y", shortPath("/homework/y"))
        assertEquals("""C:\Users\dev\p""", shortPath("""C:\Users\dev\p"""))
        assertEquals("", missionTimestamp(0))
        val formatted = missionTimestamp(1_700_000_000L)
        assertTrue("unexpected missionTimestamp format: $formatted", Regex("""^\d{1,2} [A-Z][a-z]{2}, \d{2}:\d{2}$""").matches(formatted))
    }
}
