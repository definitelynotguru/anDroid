package dev.parthd.protocol

import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Mission payloads shaped like the desktop bundle's schemas and a real `progress_log.jsonl`. */
class MissionDecodeTest {
    private val json = FrameCodec.json

    private fun notification(body: String): SessionEvent? = SessionEvent.fromNotification(
        Frame.Notification(
            SessionEvent.SESSION_NOTIFICATION,
            json.parseToJsonElement("""{"sessionId":"orch-1","notification":$body}""").jsonObject,
        ),
    )

    private fun <T> decode(serializer: KSerializer<T>, text: String): T = json.decodeFromString(serializer, text)

    private fun <T> encode(serializer: KSerializer<T>, value: T): JsonObject = json.encodeToJsonElement(serializer, value).jsonObject

    @Test
    fun missionStateChangedDecodes() {
        val event = notification("""{"type":"mission_state_changed","state":"orchestrator_turn","updatedAt":"2026-06-02T10:33:20.581Z"}""")

        assertEquals(
            SessionEvent.MissionStateChanged("orch-1", MissionState.OrchestratorTurn, "2026-06-02T10:33:20.581Z"),
            event,
        )
    }

    @Test
    fun unknownMissionStateDecodesToUnknownInsteadOfFailingTheEvent() {
        val event = notification("""{"type":"mission_state_changed","state":"hibernating"}""") as SessionEvent.MissionStateChanged

        assertEquals(MissionState.Unknown, event.state)
    }

    @Test
    fun missionFeaturesChangedDecodesTheFullList() {
        val event = notification(
            """{"type":"mission_features_changed","features":[$FEATURE,{"id":"api","description":"Build the API","status":"pending","skillName":"backend-worker","preconditions":[],"expectedBehavior":[]}]}""",
        ) as SessionEvent.MissionFeaturesChanged

        assertEquals(listOf("calendar-integration", "api"), event.features.map { it.id })
        val first = event.features.first()
        assertEquals("in_progress", first.status)
        assertEquals(NonBlankString("fullstack-worker"), first.skillName)
        assertEquals(listOf("walking-skeleton-shell"), first.preconditions)
        assertEquals(NonBlankString("calendar"), first.milestone)
        assertEquals("w-1", first.currentWorkerSessionId)
        assertNull(first.completedWorkerSessionId)
        assertEquals(emptyList<String>(), event.features.last().fulfills)
    }

    @Test
    fun missionProgressEntryDecodesEveryEntryType() {
        val event = notification("""{"type":"mission_progress_entry","progressLog":$EVERY_ENTRY}""") as SessionEvent.MissionProgressChanged
        val log = event.progressLog

        assertEquals(11, log.size)
        assertEquals(MissionProgressEntry.MissionAccepted("2026-06-02T09:39:48.089Z", "F1 Race Strategy AI Advisor"), log[0])
        assertEquals(MissionProgressEntry.MissionPaused("t1", "feature_retry_limit_exceeded"), log[1])
        assertEquals(MissionProgressEntry.MissionResumed("t2", "w-1"), log[2])
        assertEquals(MissionProgressEntry.MissionRunStarted("t3", NonBlankString("9 features across 7 milestones.")), log[3])
        assertEquals(MissionProgressEntry.WorkerStarted("t4", "w-1", "worker_2138a031", "calendar-integration", NonBlankString("glm-5"), null), log[4])
        assertEquals(MissionProgressEntry.WorkerSelectedFeature("t5", "w-1", "calendar-integration"), log[5])
        val completed = log[6] as MissionProgressEntry.WorkerCompleted
        assertEquals("success", completed.successState)
        assertEquals("4b12ee6", completed.commitId)
        assertEquals(0, completed.exitCode)
        assertEquals(true, completed.validatorsPassed)
        val handoff = completed.handoff!!
        assertEquals("Scaffolded the frontend.", handoff.salientSummary)
        assertEquals("cd client && npm run build", handoff.verification.commandsRun.single().command)
        assertEquals("renders the calendar", handoff.tests.added.single().cases.single().name)
        assertEquals("non_blocking", handoff.discoveredIssues.single().severity)
        assertEquals(true, handoff.skillFeedback?.followedProcedure)
        assertEquals(
            MissionProgressEntry.WorkerFailed("t7", null, "worker_df667ac1", null, NonBlankString("Spawn error: RPC Error"), null),
            log[7],
        )
        assertEquals(MissionProgressEntry.WorkerPaused("t8", "w-2", null), log[8])
        val dismissed = log[9] as MissionProgressEntry.HandoffItemsDismissed
        assertEquals("discovered_issue", dismissed.dismissals.single().type)
        assertEquals(MissionProgressEntry.MilestoneValidationTriggered("t10", "calendar", "calendar-integration"), log[10])
    }

    @Test
    fun unknownProgressEntryTypeKeepsTheRestOfTheLog() {
        val event = notification(
            """{"type":"mission_progress_entry","progressLog":[{"timestamp":"t0","type":"mission_accepted","title":"A"},{"timestamp":"t1","type":"budget_warning","spent":3}]}""",
        ) as SessionEvent.MissionProgressChanged

        assertEquals(MissionProgressEntry.MissionAccepted("t0", "A"), event.progressLog[0])
        val unknown = event.progressLog[1] as MissionProgressEntry.Unknown
        assertEquals("budget_warning", unknown.type)
        assertEquals("t1", unknown.timestamp)
        assertEquals(JsonPrimitive(3), unknown.raw["spent"])
    }

    @Test
    fun malformedKnownProgressEntryDegradesToUnknown() {
        val event = notification(
            """{"type":"mission_progress_entry","progressLog":[{"timestamp":"t0","type":"worker_started"},{"timestamp":"t1","type":"mission_resumed"}]}""",
        ) as SessionEvent.MissionProgressChanged

        assertEquals("worker_started", (event.progressLog[0] as MissionProgressEntry.Unknown).type)
        assertEquals(MissionProgressEntry.MissionResumed("t1"), event.progressLog[1])
    }

    @Test
    fun aMalformedHandoffDropsOnlyTheHandoffAndABrokenWorkerCompletedOnlyItself() {
        val event = notification(
            """{"type":"mission_progress_entry","progressLog":[
                {"timestamp":"t0","type":"mission_accepted","title":"A"},
                {"timestamp":"t1","type":"worker_completed","workerSessionId":"w-1","featureId":"f","successState":"success","exitCode":0,"handoff":"not an object"},
                {"timestamp":"t2","type":"worker_completed","workerSessionId":"w-2","featureId":"g","successState":"success","exitCode":"zero","handoff":{"salientSummary":7}},
                {"timestamp":"t3","type":"mission_resumed"}
            ]}""",
        ) as SessionEvent.MissionProgressChanged
        val log = event.progressLog

        assertEquals(MissionProgressEntry.MissionAccepted("t0", "A"), log[0])
        assertEquals(MissionProgressEntry.WorkerCompleted("t1", "w-1", "f", "success", exitCode = 0, handoff = null), log[1])
        assertEquals("worker_completed", (log[2] as MissionProgressEntry.Unknown).type)
        assertEquals(MissionProgressEntry.MissionResumed("t3"), log[3])
    }

    @Test
    fun heartbeatAndWorkerLifecycleEventsDecode() {
        assertEquals(
            SessionEvent.MissionHeartbeat("orch-1", "2026-10-07T00:00:00Z"),
            notification("""{"type":"mission_heartbeat","timestamp":"2026-10-07T00:00:00Z"}"""),
        )
        assertEquals(
            SessionEvent.MissionWorkerStarted("orch-1", "w-1"),
            notification("""{"type":"mission_worker_started","workerSessionId":"w-1"}"""),
        )
        assertEquals(
            SessionEvent.MissionWorkerCompleted("orch-1", "w-1", 1),
            notification("""{"type":"mission_worker_completed","workerSessionId":"w-1","exitCode":1}"""),
        )
    }

    @Test
    fun listRowCarriesTheMissionSummary() {
        val result = decode(
            ListAvailableSessionsResult.serializer(),
            """{"sessions":[
                {"sessionId":"orch-1","updatedAt":1780000000,"tags":[{"name":"mission","metadata":{"kind":"orchestrator","missionId":"orch-1"}}],
                 "mission":{"state":"running","title":"F1 Advisor","workingDirectory":"/home/p/f1","createdAt":"2026-06-02T09:39:48.089Z","updatedAt":null,"elapsedMs":2160000,"completedFeatures":3,"totalFeatures":9}},
                {"sessionId":"plain","updatedAt":1780000001}
            ],"hasMore":false}""",
        )

        assertEquals(
            MissionSummary(
                MissionState.Running,
                NonBlankString("F1 Advisor"),
                NonBlankString("/home/p/f1"),
                "2026-06-02T09:39:48.089Z",
                null,
                2160000,
                3,
                9,
            ),
            result.sessions[0].mission,
        )
        assertNull(result.sessions[1].mission)
    }

    @Test
    fun malformedMissionSummaryDropsOnlyTheMission() {
        val row = decode(AvailableSession.serializer(), """{"sessionId":"orch-1","updatedAt":1,"title":"Kept","mission":{"title":"no state"}}""")

        assertEquals(NonBlankString("Kept"), row.title)
        assertNull(row.mission)
    }

    @Test
    fun unknownStateInTheListSummaryStillDecodes() {
        val row = decode(AvailableSession.serializer(), """{"sessionId":"orch-1","updatedAt":1,"mission":{"state":"archived_v3"}}""")

        assertEquals(MissionState.Unknown, row.mission?.state)
    }

    @Test
    fun loadSessionCarriesTheMissionSnapshot() {
        val result = decode(
            LoadSessionResult.serializer(),
            """{"settings":{"modelId":"m","reasoningEffort":"high","interactionMode":"mission"},
                "mission":{"state":"paused","updatedAt":"2026-06-02T10:33:20.581Z","title":"F1 Advisor","workingDirectory":"/home/p/f1",
                  "features":[$FEATURE],
                  "progressLog":[{"timestamp":"t0","type":"mission_accepted","title":"F1 Advisor"},{"timestamp":"t1","type":"mission_paused"}],
                  "workerSessionIds":["w-1","w-2"],
                  "workerStates":{"w-1":{"startedAt":"t0","completedAt":"t1","exitCode":0},"w-2":{"startedAt":"t1"}},
                  "tokenUsage":{"inputTokens":10,"outputTokens":5,"cacheCreationTokens":0,"cacheReadTokens":2,"thinkingTokens":1},
                  "tokenUsageBySessionId":{"w-1":{"inputTokens":4,"outputTokens":2,"cacheCreationTokens":0,"cacheReadTokens":0,"thinkingTokens":0}}}}""",
        )
        val mission = result.mission!!

        assertEquals(MissionState.Paused, mission.state)
        assertEquals(NonBlankString("F1 Advisor"), mission.title)
        assertEquals("calendar-integration", mission.features.single().id)
        assertEquals(MissionProgressEntry.MissionPaused("t1"), mission.progressLog.last())
        assertEquals(listOf("w-1", "w-2"), mission.workerSessionIds)
        assertEquals(WorkerState("t0", "t1", 0), mission.workerStates["w-1"])
        assertEquals(WorkerState("t1"), mission.workerStates["w-2"])
        assertEquals(10L, mission.tokenUsage?.inputTokens)
        assertEquals(4L, mission.tokenUsageBySessionId.getValue("w-1").inputTokens)
    }

    @Test
    fun loadSessionWithoutAMissionHasNoSnapshot() {
        val result = decode(LoadSessionResult.serializer(), """{"settings":{"modelId":"m","reasoningEffort":"high"}}""")

        assertNull(result.mission)
    }

    @Test
    fun missionApprovalDetailsDecode() {
        val propose = decode(
            ToolConfirmation.serializer(),
            """{"toolUse":{"id":"t1","name":"ProposeMission","input":{}},"confirmationType":"propose_mission",
                "details":{"type":"propose_mission","proposal":"# Plan\n\n- calendar","title":"F1 Advisor"}}""",
        )
        val start = decode(
            ToolConfirmation.serializer(),
            """{"toolUse":{"id":"t2","name":"StartMissionRun","input":{}},"confirmationType":"start_mission_run",
                "details":{"type":"start_mission_run","runningMissionCount":2,"runningMissionSessionIds":["a","b"]}}""",
        )

        assertEquals(NonBlankString("# Plan\n\n- calendar"), propose.details?.proposal)
        assertEquals(NonBlankString("F1 Advisor"), propose.details?.title)
        assertEquals(2, start.details?.runningMissionCount)
        assertEquals(listOf("a", "b"), start.details?.runningMissionSessionIds)
    }

    @Test
    fun readinessResultDecodesWithAndWithoutAWarning() {
        val warned = decode(
            MissionReadiness.serializer(),
            """{"isGitRepo":true,"hasRemote":true,"remoteUrl":"git@github.com:p/f1.git","isEmpty":false,"warning":{"state":"low_score","level":2,"repoUrl":"https://github.com/p/f1"}}""",
        )
        val bare = decode(MissionReadiness.serializer(), """{"isGitRepo":false,"hasRemote":false,"remoteUrl":null,"isEmpty":true}""")
        val badWarning = decode(
            MissionReadiness.serializer(),
            """{"isGitRepo":true,"hasRemote":false,"remoteUrl":null,"isEmpty":false,"warning":{"level":9}}""",
        )

        assertEquals(MissionReadiness.ReadinessWarning("low_score", 2, "https://github.com/p/f1"), warned.warning)
        assertNull(bare.remoteUrl)
        assertNull(bare.warning)
        assertNull(badWarning.warning)
        assertTrue(badWarning.isGitRepo)
    }

    @Test
    fun missionMethodsAreRegistered() {
        assertEquals(DaemonMethods.InspectMissionReadiness, DaemonMethods.all["daemon.inspect_mission_readiness"])
        assertEquals(DaemonMethods.AcknowledgeMissionReadinessWarning, DaemonMethods.all["daemon.acknowledge_mission_readiness_warning"])
        assertEquals(DaemonMethods.KillWorkerSession, DaemonMethods.all["daemon.kill_worker_session"])
        assertEquals(EmptyResult, json.decodeFromString(DaemonMethods.KillWorkerSession.result, "{}"))
    }

    @Test
    fun listParamsEncodeMissionFiltersAndLeaveOutNulls() {
        val params = ListAvailableSessionsParams(
            limit = 50,
            includeMissionMetadata = true,
            filter = SessionListFilter(missionSessions = true, missionVersion = "v1", missionStates = listOf(MissionState.Running, MissionState.Paused)),
        )
        val encoded = encode(ListAvailableSessionsParams.serializer(), params)

        assertEquals(setOf("limit", "includeMissionMetadata", "filter"), encoded.keys)
        val filter = encoded.getValue("filter").jsonObject
        assertEquals(setOf("missionSessions", "missionVersion", "missionStates"), filter.keys)
        assertEquals(listOf("running", "paused"), filter.getValue("missionStates").jsonArray.map { it.jsonPrimitive.content })
        assertEquals(params, json.decodeFromJsonElement(ListAvailableSessionsParams.serializer(), encoded))
    }

    @Test
    fun settingsParamsCarryMissionSettingsOnlyWhenSet() {
        val settings = MissionSettings(workerModel = NonBlankString("glm-5"), workerReasoningEffort = "high", skipScrutiny = true)
        val init = InitializeSessionParams(cwd = "/home/p/f1", token = "<token>", interactionMode = "mission", missionSettings = settings)
        val update = UpdateSessionSettingsParams(sessionId = "orch-1", interactionMode = "mission", missionSettings = settings)

        val initJson = encode(InitializeSessionParams.serializer(), init)
        val updateJson = encode(UpdateSessionSettingsParams.serializer(), update)

        assertEquals(setOf("workerModel", "workerReasoningEffort", "skipScrutiny"), initJson.getValue("missionSettings").jsonObject.keys)
        assertEquals(setOf("sessionId", "interactionMode", "missionSettings"), updateJson.keys)
        assertEquals(init, json.decodeFromJsonElement(InitializeSessionParams.serializer(), initJson))
        assertEquals(update, json.decodeFromJsonElement(UpdateSessionSettingsParams.serializer(), updateJson))
        assertFalse("missionSettings" in encode(InitializeSessionParams.serializer(), init.copy(missionSettings = null)))
        assertFalse("missionSettings" in encode(UpdateSessionSettingsParams.serializer(), update.copy(missionSettings = null)))
    }

    @Test
    fun missionSettingsDecodeFromTheDefaultsAndTheSettingsEcho() {
        val defaults = decode(DefaultSettings.serializer(), """{"modelId":"glm-5.3-flash","missionSettings":$RECORDED_MISSION_SETTINGS}""")
        val echo = notification(
            """{"type":"settings_updated","requestId":"c3bfcc7a-90fb-4dae-b4d9-9ecfdf53747d","settings":{"availableAutonomyLevels":["off","low","medium","high"],""" +
                """"missionSettings":$RECORDED_MISSION_SETTINGS,"migrationActive":false}}""",
        ) as SessionEvent.SettingsUpdated
        val loaded = decode(
            SessionSettings.serializer(),
            """{"modelId":"claude-haiku-5-5","reasoningEffort":"off","interactionMode":"mission","tags":[{"name":"mission-session","metadata":{"role":"orchestrator","missionId":"b6c3"}}]}""",
        )

        val recorded = MissionSettings(
            workerModel = NonBlankString("custom:DeepSeek-V4-Flash---OpenCode-Go-5"),
            workerReasoningEffort = "max",
            validationWorkerModel = NonBlankString("custom:GLM-5.3-Flash-[GMI-Cloud]-0"),
            validationWorkerReasoningEffort = "high",
            skipScrutiny = true,
            skipUserTesting = true,
        )
        assertEquals(recorded, defaults.missionSettings)
        assertEquals(recorded, echo.settings.missionSettings)
        assertEquals("c3bfcc7a-90fb-4dae-b4d9-9ecfdf53747d", echo.requestId)
        assertNull(loaded.missionSettings)
        assertNull((notification("""{"type":"settings_updated","settings":{"modelId":"m1"}}""") as SessionEvent.SettingsUpdated).settings.missionSettings)
    }

    @Test
    fun anEmptyMissionSettingsReadEncodesAsAnEmptyObject() {
        val read = encode(UpdateSessionSettingsParams.serializer(), UpdateSessionSettingsParams(sessionId = "orch-1", missionSettings = MissionSettings()))

        assertEquals(setOf("sessionId", "missionSettings"), read.keys)
        assertEquals(JsonObject(emptyMap()), read.getValue("missionSettings"))
    }

    @Test
    fun missionMethodParamsRoundTrip() {
        val kill = KillWorkerSessionParams("orch-1", "w-1")
        val cwd = CwdParams("/home/p/f1")

        assertEquals(setOf("sessionId", "workerSessionId"), encode(KillWorkerSessionParams.serializer(), kill).keys)
        assertEquals(kill, json.decodeFromJsonElement(KillWorkerSessionParams.serializer(), encode(KillWorkerSessionParams.serializer(), kill)))
        assertEquals(cwd, json.decodeFromJsonElement(CwdParams.serializer(), encode(CwdParams.serializer(), cwd)))
    }

    @Test
    fun validateWorkingDirectorySendsThePathAndDecodesBothAnswers() {
        assertEquals(DaemonMethods.ValidateWorkingDirectory, DaemonMethods.all["daemon.validate_working_directory"])
        assertEquals(
            """{"workingDirectory":"/home/p/f1"}""",
            json.encodeToString(DaemonMethods.ValidateWorkingDirectory.params, WorkingDirectoryParams("/home/p/f1")),
        )
        assertEquals(
            WorkingDirectoryCheck(isValid = false, error = NonBlankString("Directory not found")),
            decode(DaemonMethods.ValidateWorkingDirectory.result, """{"isValid":false,"error":"Directory not found"}"""),
        )
        assertEquals(
            WorkingDirectoryCheck(isValid = true, resolvedPath = NonBlankString("/home/p/f1")),
            decode(DaemonMethods.ValidateWorkingDirectory.result, """{"isValid":true,"resolvedPath":"/home/p/f1"}"""),
        )
    }

    @Test
    fun progressEntriesEncodeWithTheirTypeAndRoundTrip() {
        val log = json.decodeFromString(ListSerializer, EVERY_ENTRY) + MissionProgressEntry.Unknown(
            "t11",
            "budget_warning",
            JsonObject(mapOf("type" to JsonPrimitive("budget_warning"), "timestamp" to JsonPrimitive("t11"))),
        )
        val encoded = json.encodeToJsonElement(ListSerializer, log) as JsonArray

        assertEquals("mission_accepted", encoded[0].jsonObject.getValue("type").jsonPrimitive.content)
        assertFalse("workerSessionId" in encoded[7].jsonObject)
        assertEquals("budget_warning", encoded.last().jsonObject.getValue("type").jsonPrimitive.content)
        assertEquals(log, json.decodeFromJsonElement(ListSerializer, encoded))
    }

    private companion object {
        val ListSerializer = kotlinx.serialization.builtins.ListSerializer(MissionProgressEntry.serializer())

        /** From droid 0.243.0's `settings_updated` after `update_session_settings` with `missionSettings: {}`. */
        const val RECORDED_MISSION_SETTINGS = """{"workerModel":"custom:DeepSeek-V4-Flash---OpenCode-Go-5","workerReasoningEffort":"max",""" +
            """"validationWorkerModel":"custom:GLM-5.3-Flash-[GMI-Cloud]-0","validationWorkerReasoningEffort":"high","skipScrutiny":true,"skipUserTesting":true}"""

        const val FEATURE = """{"id":"calendar-integration","description":"Implement the race calendar.","status":"in_progress",
            "skillName":"fullstack-worker","preconditions":["walking-skeleton-shell"],"expectedBehavior":["Calendar shows all races"],
            "milestone":"calendar","workerSessionIds":["w-1"],"currentWorkerSessionId":"w-1","completedWorkerSessionId":null}"""

        val EVERY_ENTRY = """[
            {"timestamp":"2026-06-02T09:39:48.089Z","type":"mission_accepted","title":"F1 Race Strategy AI Advisor"},
            {"timestamp":"t1","type":"mission_paused","pauseReason":"feature_retry_limit_exceeded"},
            {"timestamp":"t2","type":"mission_resumed","resumeWorkerSessionId":"w-1"},
            {"timestamp":"t3","type":"mission_run_started","message":"9 features across 7 milestones."},
            {"timestamp":"t4","type":"worker_started","workerSessionId":"w-1","spawnId":"worker_2138a031","featureId":"calendar-integration","modelId":"glm-5"},
            {"timestamp":"t5","type":"worker_selected_feature","workerSessionId":"w-1","featureId":"calendar-integration"},
            {"timestamp":"t6","type":"worker_completed","workerSessionId":"w-1","featureId":"calendar-integration","successState":"success",
             "returnToOrchestrator":false,"commitId":"4b12ee6","repoPath":"/home/p/f1","exitCode":0,"validatorsPassed":true,
             "handoff":{"salientSummary":"Scaffolded the frontend.","whatWasImplemented":"Vite and Tailwind.","whatWasLeftUndone":"",
               "verification":{"commandsRun":[{"command":"cd client && npm run build","exitCode":0,"observation":"Build succeeds"}]},
               "tests":{"added":[{"file":"Calendar.test.jsx","cases":[{"name":"renders the calendar","verifies":"VAL-CAL-001"}]}],"coverage":"calendar"},
               "discoveredIssues":[{"severity":"non_blocking","description":"No favicon"}],
               "skillFeedback":{"followedProcedure":true,"deviations":[]}}},
            {"timestamp":"t7","type":"worker_failed","spawnId":"worker_df667ac1","reason":"Spawn error: RPC Error"},
            {"timestamp":"t8","type":"worker_paused","workerSessionId":"w-2"},
            {"timestamp":"t9","type":"handoff_items_dismissed","dismissals":[{"type":"discovered_issue","sourceFeatureId":"calendar-integration","summary":"No favicon","justification":"Cosmetic"}]},
            {"timestamp":"t10","type":"milestone_validation_triggered","milestone":"calendar","featureId":"calendar-integration"}
        ]"""
    }
}
