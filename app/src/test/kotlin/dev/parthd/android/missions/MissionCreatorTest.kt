package dev.parthd.android.missions

import dev.parthd.android.MachineId
import dev.parthd.android.chat.ApprovalsBroker
import dev.parthd.android.chat.DaemonHarness
import dev.parthd.android.chat.ScriptedDaemon
import dev.parthd.android.chat.await
import dev.parthd.android.chat.syntheticCredentials
import dev.parthd.protocol.ReadyStretch
import dev.parthd.protocol.MissionReadiness
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch

class MissionCreatorTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val daemons = DaemonHarness(ApprovalsBroker())
    private val connections = MutableStateFlow<Map<MachineId, ReadyStretch>>(emptyMap())
    private val creator = MissionCreator(scope, connections, syntheticCredentials, newId = { "mission-1" })
    private val draft = MissionDraft(MachineId("box"), " /work/shop ", " Checkout redesign ", " Rebuild the checkout. ")

    @After
    fun tearDown() {
        scope.cancel()
        daemons.close()
    }

    private fun ScriptedDaemon.methods() = calls.map { it.first }.filterNot { it == "daemon.get_default_settings" }

    private fun ScriptedDaemon.params(method: String) = calls.first { it.first == method }.second

    @Test
    fun aWarningWaitsForProceedThenTheMissionIsInitializedTaggedAndGivenItsGoal() = runBlocking {
        val daemon = ScriptedDaemon(
            "[]",
            answers = mapOf(
                "daemon.inspect_mission_readiness" to
                    """{"isGitRepo":true,"hasRemote":true,"remoteUrl":"git@x:y.git","isEmpty":false,"warning":{"state":"low_score","level":2}}""",
            ),
        )
        connections.value = mapOf(MachineId("box") to daemons.connect(daemon))

        creator.start(draft)
        val warned = creator.state.await { it is NewMissionState.NotReady } as NewMissionState.NotReady
        assertTrue(warned.reason, warned.reason.contains("Your current score is a 2/5."))
        assertTrue(warned.reportHint)
        assertEquals(listOf("daemon.inspect_mission_readiness"), daemon.methods())
        assertEquals("/work/shop", daemon.params("daemon.inspect_mission_readiness").getValue("cwd").jsonPrimitive.content)

        creator.proceed()
        assertEquals(NewMissionState.Created(MachineId("box"), "mission-1"), creator.state.await { it is NewMissionState.Created })
        assertEquals(
            listOf("daemon.inspect_mission_readiness", "daemon.acknowledge_mission_readiness_warning", "daemon.initialize_session", "daemon.add_user_message"),
            daemon.methods(),
        )
        assertEquals("/work/shop", daemon.params("daemon.acknowledge_mission_readiness_warning").getValue("cwd").jsonPrimitive.content)
        val init = daemon.params("daemon.initialize_session")
        assertEquals("mission", init.getValue("interactionMode").jsonPrimitive.content)
        assertEquals("orchestrator", init.getValue("decompSessionType").jsonPrimitive.content)
        assertEquals("Checkout redesign", init.getValue("title").jsonPrimitive.content)
        assertEquals("mission-1", init.getValue("sessionId").jsonPrimitive.content)
        assertEquals("high", init.getValue("autonomyLevel").jsonPrimitive.content)
        assertEquals(null, init["privacyLevel"])
        assertEquals(
            JsonArray(
                listOf(
                    JsonObject(
                        mapOf(
                            "name" to JsonPrimitive("mission-session"),
                            "metadata" to JsonObject(mapOf("role" to JsonPrimitive("orchestrator"), "missionId" to JsonPrimitive("mission-1"))),
                        ),
                    ),
                ),
            ),
            init.getValue("tags"),
        )
        val goal = daemon.params("daemon.add_user_message")
        assertEquals("mission-1", goal.getValue("sessionId").jsonPrimitive.content)
        assertEquals("Rebuild the checkout.", goal.getValue("text").jsonPrimitive.content)
    }

    @Test
    fun anOkRepositoryStartsWithoutAskingAndAFailedCheckCountsAsOk() = runBlocking {
        val ok = ScriptedDaemon("[]", answers = mapOf("daemon.inspect_mission_readiness" to """{"isGitRepo":true,"hasRemote":true,"isEmpty":false,"warning":{"state":"ok"}}"""))
        connections.value = mapOf(MachineId("box") to daemons.connect(ok))
        creator.start(draft)
        creator.state.await { it is NewMissionState.Created }
        assertEquals(listOf("daemon.inspect_mission_readiness", "daemon.initialize_session", "daemon.add_user_message"), ok.methods())

        creator.acknowledge()
        val broken = ScriptedDaemon("[]", failing = setOf("daemon.inspect_mission_readiness"))
        connections.value = mapOf(MachineId("box") to daemons.connect(broken))
        creator.start(draft)
        creator.state.await { it is NewMissionState.Created }
        assertEquals(listOf("daemon.inspect_mission_readiness", "daemon.initialize_session", "daemon.add_user_message"), broken.methods())
    }

    @Test
    fun signingOutClearsAFailureAndDropsAStartStillRunning() = runBlocking {
        creator.start(draft)
        creator.state.await { it is NewMissionState.Failed }
        creator.close()
        assertEquals(NewMissionState.Idle, creator.state.value)

        val next = MissionCreator(scope, connections, syntheticCredentials, newId = { "mission-2" })
        val release = CountDownLatch(1)
        val daemon = ScriptedDaemon("[]").apply { deferUntil = { method, _ -> release.takeIf { method == "daemon.initialize_session" } } }
        connections.value = mapOf(MachineId("box") to daemons.connect(daemon))
        next.start(draft)
        withTimeout(5_000) { while (daemon.calls.none { it.first == "daemon.initialize_session" }) delay(10) }
        next.close()
        assertEquals(NewMissionState.Idle, next.state.value)
        release.countDown()
        delay(300)
        assertEquals(NewMissionState.Idle, next.state.value)
    }

    @Test
    fun aFolderThatIsNotOnTheMachineFailsBeforeInitializing() = runBlocking {
        val daemon = ScriptedDaemon("[]", errors = mapOf("daemon.inspect_mission_readiness" to """{"code":-32602,"message":"Directory not found"}"""))
        connections.value = mapOf(MachineId("box") to daemons.connect(daemon))

        creator.start(draft)
        assertEquals(
            NewMissionState.Failed("/work/shop is not on this machine. Choose another folder."),
            creator.state.await { it is NewMissionState.Failed },
        )
        delay(200)
        assertEquals(listOf("daemon.inspect_mission_readiness"), daemon.methods())
    }

    @Test
    fun aFolderGoneByTheTimeTheWarningIsAcceptedSaysSo() = runBlocking {
        val daemon = ScriptedDaemon(
            "[]",
            answers = mapOf("daemon.inspect_mission_readiness" to """{"isGitRepo":false,"hasRemote":false,"isEmpty":false,"warning":{"state":"no_git"}}"""),
        )
        connections.value = mapOf(MachineId("box") to daemons.connect(daemon))
        creator.start(draft)
        creator.state.await { it is NewMissionState.NotReady }

        daemon.errors = mapOf(
            "daemon.acknowledge_mission_readiness_warning" to """{"code":-32602,"message":"Directory not found"}""",
            "daemon.initialize_session" to """{"code":-32602,"message":"Directory not found"}""",
        )
        creator.proceed()
        assertEquals(
            NewMissionState.Failed("/work/shop is not on this machine. Choose another folder."),
            creator.state.await { it is NewMissionState.Failed },
        )
    }

    @Test
    fun aRefusedInitializeIsShownPlainlyAndSendsNoGoal() = runBlocking {
        val daemon = ScriptedDaemon(
            "[]",
            failing = setOf("daemon.initialize_session"),
            answers = mapOf("daemon.inspect_mission_readiness" to """{"isGitRepo":true,"hasRemote":true,"isEmpty":false}"""),
        )
        connections.value = mapOf(MachineId("box") to daemons.connect(daemon))

        creator.start(draft)
        assertEquals(NewMissionState.Failed("daemon.initialize_session refused"), creator.state.await { it is NewMissionState.Failed })
        assertEquals(listOf("daemon.inspect_mission_readiness", "daemon.initialize_session"), daemon.methods())
    }

    @Test
    fun aSessionThatComesBackOutOfMissionModeFailsAndGetsNoGoal() = runBlocking {
        val daemon = ScriptedDaemon(
            "[]",
            answers = mapOf(
                "daemon.inspect_mission_readiness" to """{"isGitRepo":true,"hasRemote":true,"isEmpty":false}""",
                "daemon.initialize_session" to """{"sessionId":"mission-1","settings":{"modelId":"m1","reasoningEffort":"high","interactionMode":"auto"}}""",
            ),
        )
        connections.value = mapOf(MachineId("box") to daemons.connect(daemon))

        creator.start(draft)
        val failed = creator.state.await { it !is NewMissionState.Starting && it !is NewMissionState.Idle }
        assertEquals(NewMissionState.Failed("The machine started a plain session instead of a mission. Its droid may not support missions yet."), failed)
        assertEquals(listOf("daemon.inspect_mission_readiness", "daemon.initialize_session"), daemon.methods())
    }

    @Test
    fun aSessionThatReportsNoModeIsPlainToo() = runBlocking {
        val daemon = ScriptedDaemon(
            "[]",
            answers = mapOf(
                "daemon.inspect_mission_readiness" to """{"isGitRepo":true,"hasRemote":true,"isEmpty":false}""",
                "daemon.initialize_session" to """{"sessionId":"mission-1","settings":{"modelId":"m1","reasoningEffort":"high"}}""",
            ),
        )
        connections.value = mapOf(MachineId("box") to daemons.connect(daemon))

        creator.start(draft)
        assertTrue(creator.state.await { it !is NewMissionState.Starting && it !is NewMissionState.Idle } is NewMissionState.Failed)
        assertEquals(listOf("daemon.inspect_mission_readiness", "daemon.initialize_session"), daemon.methods())
    }

    @Test
    fun aGoalThatFailsToSendIsRetriedOnTheSameMissionInsteadOfStartingAnother() = runBlocking {
        val daemon = ScriptedDaemon(
            "[]",
            failing = setOf("daemon.add_user_message"),
            answers = mapOf("daemon.inspect_mission_readiness" to """{"isGitRepo":true,"hasRemote":true,"isEmpty":false}"""),
        )
        connections.value = mapOf(MachineId("box") to daemons.connect(daemon))

        creator.start(draft)
        val failed = creator.state.await { it is NewMissionState.Failed } as NewMissionState.Failed
        assertTrue(failed.message, failed.message.startsWith("The mission was created but its goal was not sent."))
        assertEquals(listOf("daemon.inspect_mission_readiness", "daemon.initialize_session", "daemon.add_user_message"), daemon.methods())

        daemon.failing = emptySet()
        creator.start(draft)
        assertEquals(NewMissionState.Created(MachineId("box"), "mission-1"), creator.state.await { it is NewMissionState.Created })
        assertEquals(1, daemon.methods().count { it == "daemon.initialize_session" })
        val goals = daemon.calls.filter { it.first == "daemon.add_user_message" }.map { it.second.getValue("sessionId").jsonPrimitive.content }
        assertEquals(listOf("mission-1", "mission-1"), goals)
    }

    @Test
    fun startProceedAndARetryEachTakeTheHoldBeforeTheirFirstCall() = runBlocking<Unit> {
        val daemon = ScriptedDaemon(
            "[]",
            failing = setOf("daemon.add_user_message"),
            answers = mapOf(
                "daemon.inspect_mission_readiness" to """{"isGitRepo":true,"hasRemote":true,"isEmpty":false,"warning":{"state":"low_score","level":2}}""",
            ),
        )
        connections.value = mapOf(MachineId("box") to daemons.connect(daemon))
        // The daemon calls already made when each hold was taken.
        val holds = mutableListOf<List<String>>()
        val held = MissionCreator(scope, connections, syntheticCredentials, newId = { "mission-1" }, onTurnStarted = { holds += daemon.methods() })

        held.start(draft)
        assertEquals(listOf(emptyList<String>()), holds)
        held.state.await { it is NewMissionState.NotReady }

        held.proceed()
        assertEquals(listOf("daemon.inspect_mission_readiness"), holds.last())
        held.state.await { it is NewMissionState.Failed }

        daemon.failing = emptySet()
        val before = daemon.methods()
        held.start(draft)
        assertEquals(before, holds.last())
        assertEquals(3, holds.size)
        held.state.await { it is NewMissionState.Created }
    }

    @Test
    fun aSignOutBetweenATapAndItsStartDropsTheDraftTheTapRead() = runBlocking {
        val daemon = ScriptedDaemon(
            "[]",
            failing = setOf("daemon.add_user_message"),
            answers = mapOf(
                "daemon.inspect_mission_readiness" to """{"isGitRepo":true,"hasRemote":true,"isEmpty":false,"warning":{"state":"low_score","level":2}}""",
            ),
        )
        connections.value = mapOf(MachineId("box") to daemons.connect(daemon))
        // The hold is taken after a tap is admitted and before its job starts, so a sign-out here lands in between.
        var signOutAtHold = false
        lateinit var raced: MissionCreator
        raced = MissionCreator(scope, connections, syntheticCredentials, newId = { "mission-1" }, onTurnStarted = {
            if (signOutAtHold) raced.close()
        })

        raced.start(draft)
        raced.state.await { it is NewMissionState.NotReady }
        signOutAtHold = true
        raced.proceed()
        delay(300)
        assertEquals(NewMissionState.Idle, raced.state.value)
        assertEquals(listOf("daemon.inspect_mission_readiness"), daemon.methods())

        var signOutAtRetry = false
        lateinit var racedRetry: MissionCreator
        racedRetry = MissionCreator(scope, connections, syntheticCredentials, newId = { "mission-2" }, onTurnStarted = {
            if (signOutAtRetry) racedRetry.close()
        })
        racedRetry.start(draft)
        racedRetry.state.await { it is NewMissionState.NotReady }
        racedRetry.proceed()
        racedRetry.state.await { (it as? NewMissionState.Failed)?.unsent != null }
        val sent = daemon.methods()
        signOutAtRetry = true
        racedRetry.start(draft)
        delay(300)
        assertEquals(NewMissionState.Idle, racedRetry.state.value)
        assertEquals(sent, daemon.methods())
    }

    @Test
    fun retriesThatFailAgainKeepTheUnsentMissionSoTheGoalStillGoesToIt() = runBlocking {
        val daemon = ScriptedDaemon("[]", failing = setOf("daemon.add_user_message"))
        val box = daemons.connect(daemon)
        connections.value = mapOf(MachineId("box") to box)

        creator.start(draft)
        creator.state.await { it is NewMissionState.Failed }

        creator.start(draft)
        val goalFailedAgain = creator.state.await { it is NewMissionState.Failed && daemon.methods().count { m -> m == "daemon.add_user_message" } == 2 }
        assertEquals("mission-1", (goalFailedAgain as NewMissionState.Failed).unsent?.sessionId)

        connections.value = emptyMap()
        creator.start(draft)
        val disconnected = creator.state.await { it is NewMissionState.Failed && it.message == "The machine is not connected." }
        assertEquals("mission-1", (disconnected as NewMissionState.Failed).unsent?.sessionId)

        creator.start(draft.copy(goal = " "))
        assertEquals("mission-1", (creator.state.value as NewMissionState.Failed).unsent?.sessionId)

        connections.value = mapOf(MachineId("box") to box)
        daemon.failing = emptySet()
        creator.start(draft)
        assertEquals(NewMissionState.Created(MachineId("box"), "mission-1"), creator.state.await { it is NewMissionState.Created })
        assertEquals(1, daemon.methods().count { it == "daemon.initialize_session" })
    }

    @Test
    fun aChangedFormAfterAFailedGoalStartsANewMission() = runBlocking {
        var ids = 0
        val creator = MissionCreator(scope, connections, syntheticCredentials, newId = { "mission-${++ids}" })
        val daemon = ScriptedDaemon("[]", failing = setOf("daemon.add_user_message"))
        connections.value = mapOf(MachineId("box") to daemons.connect(daemon))

        creator.start(draft)
        creator.state.await { it is NewMissionState.Failed }
        daemon.failing = emptySet()
        creator.start(draft.copy(cwd = "/work/other"))
        assertEquals(NewMissionState.Created(MachineId("box"), "mission-2"), creator.state.await { it is NewMissionState.Created })
        assertEquals(2, daemon.methods().count { it == "daemon.initialize_session" })
    }

    @Test
    fun aSecondStartWhileStartingIsIgnored() = runBlocking {
        val release = CountDownLatch(1)
        val daemon = ScriptedDaemon("[]")
        daemon.beforeAnswer = { method -> if (method == "daemon.inspect_mission_readiness") release.await() }
        connections.value = mapOf(MachineId("box") to daemons.connect(daemon))

        creator.start(draft)
        assertEquals(NewMissionState.Starting, creator.state.value)
        creator.start(draft)
        release.countDown()
        assertEquals(NewMissionState.Created(MachineId("box"), "mission-1"), creator.state.await { it is NewMissionState.Created })
        delay(200)
        assertEquals(listOf("daemon.inspect_mission_readiness", "daemon.initialize_session", "daemon.add_user_message"), daemon.methods())
    }

    @Test
    fun signedOutOrDisconnectedFailsPlainlyAndSendsNothing() = runBlocking {
        val daemon = ScriptedDaemon("[]")
        connections.value = mapOf(MachineId("box") to daemons.connect(daemon))
        val signedOut = MissionCreator(scope, connections, { null }, newId = { "mission-1" })

        signedOut.start(draft)
        assertEquals(NewMissionState.Failed("You are signed out."), signedOut.state.await { it is NewMissionState.Failed })

        creator.start(draft.copy(machineId = MachineId("elsewhere")))
        assertEquals(NewMissionState.Failed("The machine is not connected."), creator.state.await { it is NewMissionState.Failed })

        assertEquals(listOf("daemon.inspect_mission_readiness"), daemon.methods())
    }

    @Test
    fun aRetryWithOnlyTheGoalEditedSendsItToTheSameMission() = runBlocking {
        var ids = 0
        val creator = MissionCreator(scope, connections, syntheticCredentials, newId = { "mission-${++ids}" })
        val daemon = ScriptedDaemon("[]", failing = setOf("daemon.add_user_message"))
        connections.value = mapOf(MachineId("box") to daemons.connect(daemon))

        creator.start(draft)
        creator.state.await { it is NewMissionState.Failed }
        daemon.failing = emptySet()
        creator.start(draft.copy(goal = " Rebuild the checkout page. "))
        assertEquals(NewMissionState.Created(MachineId("box"), "mission-1"), creator.state.await { it is NewMissionState.Created })
        assertEquals(1, daemon.methods().count { it == "daemon.initialize_session" })
        val goal = daemon.calls.last { it.first == "daemon.add_user_message" }.second
        assertEquals("mission-1", goal.getValue("sessionId").jsonPrimitive.content)
        assertEquals("Rebuild the checkout page.", goal.getValue("text").jsonPrimitive.content)
    }

    @Test
    fun readinessWarningsUseDesktopsFullText() {
        val tail = " Missions can only run effectively when there are strong validation capabilities built into the project. " +
            "By proceeding, you are claiming that these capabilities exist or taking the risk that the Mission will incorrectly infer how to QA your application."
        fun reason(state: String, level: Int? = null) = readinessReason(MissionReadiness.ReadinessWarning(state, level))
        assertEquals("You are about to run a Mission on a repository that is not yet agent-ready enough for this. Your current score is a 2/5.$tail", reason("low_score", 2))
        assertEquals(
            "You are about to run a Mission on a repository that has no agent readiness report yet, so we cannot confirm it is agent-ready enough for this.$tail",
            reason("no_report"),
        )
        assertEquals(
            "You are about to run a Mission on a git repository that has no remote configured, so we cannot evaluate its agent readiness.$tail",
            reason("no_remote"),
        )
        assertEquals("You are about to run a Mission on a folder that is not a git repository, so we cannot evaluate its agent readiness.$tail", reason("no_git"))
    }

    @Test
    fun aMissingNameOrGoalFailsAtOnce() {
        creator.start(draft.copy(goal = "  "))
        assertTrue(creator.state.value is NewMissionState.Failed)
    }

    @Test
    fun acknowledgeWhileStartingDoesNotDropCreatedMission() = runBlocking {
        val release = CountDownLatch(1)
        val daemon = ScriptedDaemon("[]").apply {
            deferUntil = { method, _ -> release.takeIf { method == "daemon.initialize_session" } }
        }
        connections.value = mapOf(MachineId("box") to daemons.connect(daemon))

        creator.start(draft)
        withTimeout(5_000) { while (daemon.calls.none { it.first == "daemon.initialize_session" }) delay(10) }
        assertEquals(NewMissionState.Starting, creator.state.value)

        creator.acknowledge()
        assertEquals(NewMissionState.Starting, creator.state.value)

        release.countDown()
        assertEquals(NewMissionState.Created(MachineId("box"), "mission-1"), creator.state.await { it is NewMissionState.Created })
    }
}
