package dev.parthd.android.notify

import dev.parthd.android.MachineId
import dev.parthd.android.RequestKey
import dev.parthd.android.SessionKey
import dev.parthd.android.chat.PendingRequest
import dev.parthd.android.sessions.SessionStatus
import dev.parthd.android.sessions.SessionSummary
import dev.parthd.protocol.AskUserQuestion
import dev.parthd.protocol.AskUserRequest
import dev.parthd.protocol.FrameCodec
import dev.parthd.protocol.PermissionRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AlertsTest {
    @Test
    fun approveIsProceedOnceEvenWhenBroaderOptionsAreOffered() {
        val request = permission("exec", options = """[{"label":"Yes, allow","value":"proceed_once"},{"label":"Always","value":"proceed_always"},{"label":"No","value":"cancel"}]""")
        assertEquals("proceed_once", approveOption(request))
        assertEquals("cancel", denyOption(request))
    }

    @Test
    fun noApproveWithoutProceedOnce() {
        assertNull(approveOption(permission("exec", options = """[{"label":"Always","value":"proceed_always"},{"label":"No","value":"cancel"}]""")))
    }

    @Test
    fun requestsThatMustBeReadFirstOnlyOfferDeny() {
        for (type in listOf("exit_spec_mode", "propose_mission", "start_mission_run", "recommend_mission", "droid_shield_violation")) {
            val request = permission(type)
            assertNull(type, approveOption(request))
            assertEquals(type, "cancel", denyOption(request))
        }
    }

    @Test
    fun aScriptThatBundlesASpecApprovalOnlyOffersDeny() {
        val request = decode(
            """{"sessionId":"s1","requestId":"r1","toolUses":[{"toolUse":{"id":"t1","name":"Script","input":{}},"confirmationType":"script",
                "details":{"type":"script","calls":[
                    {"toolName":"Execute","toolInput":{"command":"ls"},"confirmation":{"type":"exec","command":"ls"}},
                    {"toolName":"ExitSpecMode","toolInput":{},"confirmation":{"type":"exit_spec_mode","plan":"Do it"}}]}}],
                "options":[{"label":"Yes","value":"proceed_once"},{"label":"No","value":"cancel"}]}""",
        )
        assertNull(approveOption(request))
    }

    @Test
    fun blankNamedScriptCallWithReadFirstConfirmationStillBlocksLockScreenApprove() {
        for (type in listOf("droid_shield_violation", "exit_spec_mode", "propose_mission", "start_mission_run", "recommend_mission")) {
            val solo = decode(
                """{"sessionId":"s1","requestId":"r1","toolUses":[{"toolUse":{"id":"t1","name":"Script","input":{}},"confirmationType":"script",
                    "details":{"type":"script","calls":[
                        {"toolName":"   ","toolInput":{},"confirmation":{"type":"$type","reason":"Review required","plan":"Plan"}}]}}],
                    "options":[{"label":"Yes","value":"proceed_once"},{"label":"No","value":"cancel"}]}""",
            )
            assertNull("solo $type", approveOption(solo))
            assertEquals("solo $type", "cancel", denyOption(solo))

            val bundled = decode(
                """{"sessionId":"s1","requestId":"r2","toolUses":[{"toolUse":{"id":"t2","name":"Script","input":{}},"confirmationType":"script",
                    "details":{"type":"script","calls":[
                        {"toolName":"Execute","toolInput":{"command":"ls"},"confirmation":{"type":"exec","command":"ls"}},
                        {"toolName":"  \t ","toolInput":{},"confirmation":{"type":"$type","reason":"Review required","plan":"Plan"}}]}}],
                    "options":[{"label":"Yes","value":"proceed_once"},{"label":"No","value":"cancel"}]}""",
            )
            assertNull("bundled $type", approveOption(bundled))
            assertEquals("bundled $type", "cancel", denyOption(bundled))
        }
    }

    @Test
    fun aQuestionShowsItsFirstQuestionWithNoButtons() {
        val question = AskUserRequest("s1", "q1", "tool-1", listOf(AskUserQuestion(1, "Color", "Pick a color", listOf("Red")), AskUserQuestion(2, "Name", "Name it", emptyList())))
        val alert = inputAlert(PendingRequest.Question(MachineId("box"), question), "Fix the build")
        assertEquals("Pick a color", alert.text)
        assertNull(alert.approve)
        assertNull(alert.deny)
        assertEquals("", inputAlert(PendingRequest.Question(MachineId("box"), question.copy(questions = emptyList())), "Fix the build").text)
    }

    @Test
    fun theAlertNamesTheFirstToolAndCountsTheRest() {
        val request = decode(
            """{"sessionId":"s1","requestId":"r1","toolUses":[
                {"toolUse":{"id":"t1","name":"Execute","input":{"command":"rm -rf build","summary":"Clean the build"}},"confirmationType":"exec"},
                {"toolUse":{"id":"t2","name":"Edit","input":{"file_path":"a.kt"}},"confirmationType":"edit"}],
                "options":[{"label":"Yes","value":"proceed_once"},{"label":"No","value":"cancel"}]}""",
        )
        val alert = inputAlert(PendingRequest.Permission(MachineId("box"), request), "Fix the build")
        assertEquals("Clean the build: rm -rf build (+1 more)", alert.text)
        assertEquals("Fix the build", alert.sessionTitle)
        assertEquals("3:box/r1", alert.tag)
    }

    @Test
    fun requestAndSessionTagsAreCollisionFreeAcrossSlashes() {
        val firstRequest = requestTag(RequestKey(MachineId("a"), "b/c"))
        val secondRequest = requestTag(RequestKey(MachineId("a/b"), "c"))
        assertEquals("1:a/b/c", firstRequest)
        assertEquals("3:a/b/c", secondRequest)
        assertNotEquals(firstRequest, secondRequest)

        val firstSession = sessionTag(SessionKey(MachineId("a"), "b/c"))
        val secondSession = sessionTag(SessionKey(MachineId("a/b"), "c"))
        assertEquals("1:a/b/c", firstSession)
        assertEquals("3:a/b/c", secondSession)
        assertNotEquals(firstSession, secondSession)
    }

    @Test
    fun aTurnShorterThanAMinuteIsNotReported() {
        val watch = TurnWatch()
        assertEquals(emptyList<SessionSummary>(), watch.update(listOf(session(SessionStatus.Working)), 0))
        assertEquals(emptyList<SessionSummary>(), watch.update(listOf(session(SessionStatus.Idle)), 59_999))
    }

    @Test
    fun aTurnOfAMinuteOrMoreIsReportedOnce() {
        val watch = TurnWatch()
        watch.update(listOf(session(SessionStatus.Working)), 0)
        watch.update(listOf(session(SessionStatus.WaitingForYou)), 30_000)
        assertEquals(listOf("s1"), watch.update(listOf(session(SessionStatus.Idle)), 60_000).map { it.id })
        assertEquals(emptyList<SessionSummary>(), watch.update(listOf(session(SessionStatus.Idle)), 120_000))
    }

    @Test
    fun aSessionThatLeavesTheListDoesNotFinishWhenItComesBack() {
        val watch = TurnWatch()
        watch.update(listOf(session(SessionStatus.Working)), 0)
        watch.update(emptyList(), 30_000)
        assertEquals(emptyList<SessionSummary>(), watch.update(listOf(session(SessionStatus.Idle)), 90_000))
    }

    @Test
    fun aSessionShownOfflineDoesNotFinishATurnWhenItsMachineReturns() {
        val watch = TurnWatch()
        watch.update(listOf(session(SessionStatus.Working)), 0)
        watch.update(listOf(session(SessionStatus.Offline)), 30_000)
        assertEquals(emptyList<SessionSummary>(), watch.update(listOf(session(SessionStatus.Idle)), 90_000))
    }

    @Test
    fun blankPermissionOptionsDroppedAtDecodeNeverExposeLockScreenActions() {
        val blankApprove = permission("exec", options = """[{"label":"Yes","value":"   "},{"label":"No","value":"cancel"}]""")
        assertNull(approveOption(blankApprove))
        assertEquals("cancel", denyOption(blankApprove))

        val blankDeny = permission("exec", options = """[{"label":"Yes","value":"proceed_once"},{"label":"No","value":"   "}]""")
        assertEquals("proceed_once", approveOption(blankDeny))
        assertNull(denyOption(blankDeny))
    }

    private fun session(status: SessionStatus) = SessionSummary("s1", MachineId("box"), "Fix the build", status, "/repo", 0)

    private fun permission(type: String, options: String = """[{"label":"Yes","value":"proceed_once"},{"label":"No","value":"cancel"}]""") = decode(
        """{"sessionId":"s1","requestId":"r1","toolUses":[{"toolUse":{"id":"t1","name":"Execute","input":{"command":"ls"}},"confirmationType":"$type"}],"options":$options}""",
    )

    private fun decode(json: String): PermissionRequest = FrameCodec.json.decodeFromString(PermissionRequest.serializer(), json)
}
