package dev.parthd.android.chat

import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.SaverScope
import dev.parthd.protocol.AskUserQuestion
import dev.parthd.protocol.ConfirmationDetails
import dev.parthd.protocol.FrameCodec
import dev.parthd.protocol.NonBlankString
import dev.parthd.protocol.PermissionOption
import dev.parthd.protocol.PermissionRequest
import dev.parthd.protocol.ScriptCall
import dev.parthd.protocol.ToolConfirmation
import dev.parthd.protocol.ToolUse
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

internal fun input(vararg pairs: Pair<String, String>) = JsonObject(pairs.associate { (key, value) -> key to JsonPrimitive(value) })

internal fun execute(id: String, command: String, summary: String? = null, impact: String? = null, riskLevel: String? = null, reason: String? = null) =
    ToolConfirmation(
        ToolUse(id, "Execute", input(*listOfNotNull("command" to command, summary?.let { "summary" to it }, riskLevel?.let { "riskLevel" to it }).toTypedArray())),
        "exec",
        ConfirmationDetails("exec", fullCommand = NonBlankString.of(command), impactLevel = impact, riskLevelReason = NonBlankString.of(reason)),
    )

class ApprovalsTest {
    @Test
    fun theEditOptionIsHiddenAndAnEmptyListStillOffersCancel() {
        val request = PermissionRequest(
            sessionId = "s1",
            requestId = "r1",
            options = listOf(
                PermissionOption(NonBlankString("Proceed"), NonBlankString("proceed_once")),
                PermissionOption(NonBlankString("Edit plan"), NonBlankString("proceed_edit")),
                PermissionOption(NonBlankString("No, keep iterating"), NonBlankString("cancel")),
            ),
        )
        assertEquals(listOf("proceed_once", "cancel"), answerableOptions(request).map { it.value.value })
        assertEquals(listOf("cancel"), answerableOptions(request.copy(options = emptyList())).map { it.value.value })
    }

    @Test
    fun aBlankOptionLabelFallsBackToANameFromItsValue() {
        val request = FrameCodec.json.decodeFromString(
            PermissionRequest.serializer(),
            """{"sessionId":"s1","requestId":"r1","options":[
                {"label":"Yes, allow","value":"proceed_once"},
                {"label":" ","value":"proceed_always"},
                {"label":"","value":"proceed_auto_run_medium"},
                {"label":"","value":"cancel"},
                {"label":"","value":"_"},
                {"label":"","value":" "},
                {"label":"","value":""}
            ]}""",
        )
        val options = answerableOptions(request)
        assertEquals(listOf("Yes, allow", "Proceed always", "Proceed auto run medium", "Cancel", "_"), options.map { it.label?.value })
        assertEquals(listOf("proceed_once", "proceed_always", "proceed_auto_run_medium", "cancel", "_"), options.map { it.value.value })
        val onlyBlank = FrameCodec.json.decodeFromString(
            PermissionRequest.serializer(),
            """{"sessionId":"s1","requestId":"r1","options":[{"label":"","value":""}]}""",
        )
        assertEquals(listOf("cancel"), answerableOptions(onlyBlank).map { it.value.value })
    }

    @Test
    fun scriptCallsSpreadIntoOneRowEachBlankNameFallsBackAndTypelessCallsAreDropped() {
        val script = ToolConfirmation(
            ToolUse("t1", "Script"),
            ToolConfirmation.SCRIPT,
            ConfirmationDetails(
                "script",
                impactLevel = "medium",
                calls = listOf(
                    ScriptCall(NonBlankString("Execute"), input("command" to "ls -la"), ConfirmationDetails("exec", command = NonBlankString("ls"), impactLevel = "low")),
                    ScriptCall(NonBlankString("Edit"), JsonPrimitive("not an object"), ConfirmationDetails("edit", filePath = NonBlankString("src/A.kt"))),
                    ScriptCall(NonBlankString("Read"), input(), ConfirmationDetails("")),
                    ScriptCall(null, input("command" to "whoami"), ConfirmationDetails("exec", command = NonBlankString("whoami"))),
                ),
            ),
        )
        val plain = execute("t2", "echo hi")
        val rows = pendingTools(PermissionRequest("s1", "r1", toolUses = listOf(script, plain)))

        assertEquals(listOf("t1:0", "t1:1", "t1:3", "t2"), rows.map { it.toolUse.id })
        assertEquals(listOf("Execute", "Edit", "Script", "Execute"), rows.map { it.toolUse.name })
        assertEquals(listOf("exec", "edit", "exec", "exec"), rows.map { it.confirmationType })
        assertEquals(listOf("ls -la", "src/A.kt", "whoami", "echo hi"), rows.map { toolCommand(it) })
        assertEquals("low", riskLevel(rows.first()))
    }

    @Test
    fun aScriptWhoseCallsAreAllMalformedKeepsItsOwnRow() {
        val script = ToolConfirmation(
            ToolUse("t1", "Script"),
            ToolConfirmation.SCRIPT,
            ConfirmationDetails("script", calls = listOf(ScriptCall(NonBlankString("Read"), input(), ConfirmationDetails("")), ScriptCall(null, input(), null))),
        )
        assertEquals(listOf(script), pendingTools(PermissionRequest("s1", "r1", toolUses = listOf(script))))
    }

    @Test
    fun blankNamedScriptCallsPreserveReadFirstConfirmationsDetailsAndSpecOffer() {
        val shieldRequest = FrameCodec.json.decodeFromString(
            PermissionRequest.serializer(),
            """{"sessionId":"s1","requestId":"r1","toolUses":[{"toolUse":{"id":"t1","name":"Script","input":{}},"confirmationType":"script",
                "details":{"type":"script","calls":[
                    {"toolName":"   ","toolInput":{"command":"curl evil"},"confirmation":{"type":"droid_shield_violation","reason":"Exfiltrates secrets","command":"curl evil"}}]}}],
                "options":[{"label":"Yes","value":"proceed_once"},{"label":"No","value":"cancel"}]}""",
        )
        val shieldRows = pendingTools(shieldRequest)
        assertEquals(1, shieldRows.size)
        assertEquals("t1:0", shieldRows.single().toolUse.id)
        assertEquals("Script", shieldRows.single().toolUse.name)
        assertEquals(ToolConfirmation.DROID_SHIELD, shieldRows.single().confirmationType)
        assertEquals(true, isDroidShield(shieldRows.single()))
        assertEquals("Exfiltrates secrets", shieldRows.single().details?.reason?.value)
        assertEquals("curl evil", toolCommand(shieldRows.single()))

        val specRequest = FrameCodec.json.decodeFromString(
            PermissionRequest.serializer(),
            """{"sessionId":"s1","requestId":"r2","toolUses":[{"toolUse":{"id":"t2","name":"   ","input":{}},"confirmationType":"script",
                "details":{"type":"script","calls":[
                    {"toolName":"Execute","toolInput":{"command":"ls"},"confirmation":{"type":"exec","command":"ls"}},
                    {"toolName":"  \t ","toolInput":{},"confirmation":{"type":"exit_spec_mode","plan":"# Ship it"}}]}}],
                "options":[{"label":"Yes","value":"proceed_once"},{"label":"No","value":"cancel"}]}""",
        )
        val specRows = pendingTools(specRequest)
        assertEquals(listOf("t2:0", "t2:1"), specRows.map { it.toolUse.id })
        assertEquals(listOf("Execute", "Tool"), specRows.map { it.toolUse.name })
        assertEquals(listOf("exec", "exit_spec_mode"), specRows.map { it.confirmationType })
        assertEquals("# Ship it", reviewMarkdown(specRows[1]))
        assertEquals(listOf(SpecAutonomy.Off), specOffer(specRequest, newChatAllowed = false)?.thisChat)
    }

    @Test
    fun aScriptWithoutCallsKeepsItsOwnRow() {
        val script = ToolConfirmation(ToolUse("t1", "Script"), ToolConfirmation.SCRIPT, ConfirmationDetails("script"))
        assertEquals(listOf(script), pendingTools(PermissionRequest("s1", "r1", toolUses = listOf(script))))
    }

    @Test
    fun riskComesFromImpactLevelThenRiskLevel() {
        assertEquals("high", riskLevel(execute("t", "rm", impact = "high", riskLevel = "low")))
        assertEquals("medium", riskLevel(execute("t", "rm", riskLevel = "Medium")))
        assertNull(riskLevel(execute("t", "rm", impact = "unknown", riskLevel = "low")))
        assertNull(riskLevel(execute("t", "rm")))
    }

    @Test
    fun executeIsTitledByItsSummaryAndOtherToolsByTheirName() {
        assertEquals("List the files", toolTitle(execute("t", "ls", summary = "List the files")))
        assertEquals("Execute", toolTitle(execute("t", "ls")))
        val edit = ToolConfirmation(ToolUse("t", "MultiEdit", input("file_path" to "a.kt")), "edit", ConfirmationDetails("edit"))
        assertEquals("Multi Edit", toolTitle(edit))
        assertEquals("a.kt", toolCommand(edit))
    }

    @Test
    fun answersListPickedOptionsInTheirOrderThenTheTypedText() {
        val question = AskUserQuestion(1, "Stack", "Which ones?", listOf("Kotlin", "Rust", "Go"), multiSelect = true)
        assertEquals("Kotlin, Go", answerText(question, setOf("Go", "Kotlin"), ""))
        assertEquals("Kotlin, Zig", answerText(question, setOf("Kotlin"), "  Zig "))
        assertEquals("Zig", answerText(question, emptySet(), "Zig"))
        assertEquals("", answerText(question, emptySet(), "   "))
    }

    @Test
    fun theNextQuestionIsTheFirstUnansweredAfterTheCurrentOneWrapping() {
        val questions = (1..3).map { AskUserQuestion(it, "T$it", "Q$it") }
        assertEquals(1, nextUnanswered(questions, setOf(1), 0))
        assertEquals(0, nextUnanswered(questions, setOf(2, 3), 2))
        assertEquals(1, nextUnanswered(questions, setOf(1, 3), 2))
        assertNull(nextUnanswered(questions, setOf(1, 2, 3), 1))
    }

    @Test
    fun askUserPicksTypedAndCommittedAnswersSurviveSavedState() {
        val picked = mutableStateMapOf(1 to setOf("Red", "Blue"), 2 to emptySet())
        assertEquals(picked.toMap(), roundTrip(PickedAnswersSaver, picked).toMap())

        val typed = mapOf(1 to TextFieldState("Zig"), 2 to TextFieldState())
        assertEquals(mapOf(1 to "Zig", 2 to ""), roundTrip(TypedAnswersSaver, typed).mapValues { it.value.text.toString() })

        val committed = mutableStateMapOf(1 to "Red, Blue", 3 to "Zig")
        assertEquals(committed.toMap(), roundTrip(CommittedAnswersSaver, committed).toMap())
    }

    private fun <T : Any> roundTrip(saver: Saver<T, Any>, value: T): T {
        val saved = with(saver) { SaverScope { true }.save(value) }
        return checkNotNull(saver.restore(checkNotNull(saved)))
    }
}
