package dev.parthd.android.chat

import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import dev.parthd.android.ui.theme.FactoryTheme
import dev.parthd.protocol.SessionEvent
import dev.parthd.protocol.ToolUse
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class PlanStripTest {
    @get:Rule val compose = createComposeRule()

    private fun todos(vararg steps: Pair<String, String>): JsonObject = buildJsonObject {
        put(
            "todos",
            buildJsonArray {
                steps.forEach { (content, status) -> add(buildJsonObject { put("content", content); put("status", status) }) }
            },
        )
    }

    private fun call(id: String, input: JsonObject) = SessionEvent.ToolCall("s1", ToolUse(id, "TodoWrite", input))

    @Test
    fun theLatestTodoWriteThatDidNotFailIsThePlan() {
        var state = reduce(SessionState(), call("t1", todos("Read the code" to "in_progress", "Fix it" to "pending")))
        assertEquals(listOf("Read the code", "Fix it"), state.plan?.map { it.content })

        state = reduce(state, call("t2", todos("Read the code" to "completed", "Fix it" to "in_progress")))
        assertEquals(listOf("completed", "in_progress"), state.plan?.map { it.status })

        state = reduce(state, call("t3", todos("Bogus" to "pending")))
        state = reduce(state, SessionEvent.ToolResult("s1", messageId = "m3", toolUseId = "t3", content = JsonPrimitive("bad input"), isError = true))
        assertEquals(listOf("Read the code", "Fix it"), state.plan?.map { it.content })
    }

    @Test
    fun aStepWithoutContentIsDroppedAndOtherToolsHaveNoPlan() {
        val input = buildJsonObject {
            put("todos", buildJsonArray {
                add(buildJsonObject { put("content", "  "); put("status", "pending") })
                add(buildJsonObject { put("content", "Ship it") })
            })
        }
        assertEquals(listOf(PlanStep("Ship it", "pending")), planOf("TodoWrite", input))
        assertNull(planOf("Execute", input))
    }

    @Test
    fun theStripShowsWhileStepsAreOpenOrATurnRuns() {
        val open = listOf(PlanStep("A", "completed"), PlanStep("B", "pending"))
        val finished = listOf(PlanStep("A", "completed"))
        assertTrue(showsPlan(open, working = false))
        assertTrue(showsPlan(finished, working = true))
        assertFalse(showsPlan(finished, working = false))
        assertFalse(showsPlan(null, working = true))
        assertEquals("B", currentStep(open).content)
        assertEquals("A", currentStep(finished).content)
    }

    @Test
    fun theStepInProgressWinsOverAnEarlierOpenStep() {
        val plan = listOf(PlanStep("Read", "pending"), PlanStep("Fix", "in_progress"), PlanStep("Test", "pending"))
        assertEquals("Fix", currentStep(plan).content)
    }

    @Test
    fun aCancelledTodoWriteStillCountsButAFailedOneDoesNot() {
        var state = reduce(SessionState(), call("t1", todos("Old" to "pending")))
        state = reduce(state, call("t2", todos("New" to "pending")))
        // An interrupted turn marks the call Cancelled; its list is still the latest the droid wrote.
        state = reduce(state, SessionEvent.AgentTurnCompleted("s1", reason = "cancelled"))
        assertEquals(listOf("New"), state.plan?.map { it.content })
        state = reduce(state, call("t3", todos("Broken" to "pending")))
        state = reduce(state, SessionEvent.ToolResult("s1", messageId = "m3", toolUseId = "t3", content = JsonPrimitive("bad"), isError = true))
        assertEquals(listOf("New"), state.plan?.map { it.content })
    }

    @Test
    fun anEmptyTodoWriteClearsThePlan() {
        var state = reduce(SessionState(), call("t1", todos("Read" to "pending")))
        state = reduce(state, call("t2", todos()))
        assertEquals(emptyList<PlanStep>(), state.plan)
        assertFalse(showsPlan(state.plan, working = true))
        assertEquals(emptyList<PlanStep>(), planOf("TodoWrite", todos("  " to "pending")))
    }

    @Test
    fun collapsedItNamesTheStepInProgressAndATapListsThemAll() {
        val plan = listOf(PlanStep("Read the code", "completed"), PlanStep("Fix the bug", "in_progress"), PlanStep("Add a test", "pending"))
        compose.setContent { FactoryTheme { PlanStrip(plan) } }
        compose.onNodeWithText("Fix the bug").assertIsDisplayed()
        compose.onNodeWithText("1/3").assertIsDisplayed()
        assertEquals(0, compose.onAllNodesWithText("Add a test").fetchSemanticsNodes().size)

        compose.onNodeWithText("Fix the bug").performClick()
        listOf("Plan", "Read the code", "Fix the bug", "Add a test").forEach { compose.onNodeWithText(it).assertIsDisplayed() }
    }

    private fun todoString(text: String) = buildJsonObject { put("todos", text) }

    @Test
    fun theDaemonsStringTodosAreReadAsItReadsThem() {
        assertEquals(
            listOf(PlanStep("Read", "in_progress"), PlanStep("Fix", "pending"), PlanStep("Test", "completed")),
            planOf("TodoWrite", todoString("1. [in_progress] Read\n2. [pending] Fix\n3. [completed] Test")),
        )
        assertEquals(
            listOf(PlanStep("Done", "completed"), PlanStep("Open", "pending"), PlanStep("Numbered", "pending"), PlanStep("Bare line", "pending"), PlanStep("(no description)", "pending")),
            planOf("TodoWrite", todoString("- [x] Done\n\n* [ ] Open\n3) Numbered\n  Bare line  \n4. [pending]")),
        )
        assertEquals(listOf(PlanStep("A", "completed"), PlanStep("B", "pending")), planOf("TodoWrite", todoString("""["[completed] A", "B"]""")))
        assertEquals(listOf(PlanStep("A", "in_progress")), planOf("TodoWrite", todoString("""[{"content":"A","status":"in_progress"}]""")))
    }

    @Test
    fun malformedTodosGiveNoPlanOrAnEmptyOne() {
        assertNull(planOf("TodoWrite", JsonObject(emptyMap())))
        assertNull(planOf("TodoWrite", buildJsonObject { put("todos", 5) }))
        assertEquals(emptyList<PlanStep>(), planOf("TodoWrite", todoString("""{"content": broken""")))
        assertEquals(emptyList<PlanStep>(), planOf("TodoWrite", todoString("   ")))
    }

    @Test
    fun aToolCallWithoutTodosKeepsTheListItsCallHad() {
        // droid 0.249.0 sends each TodoWrite's tool_call twice: first with an empty input, then with the list.
        var state = reduce(SessionState(), call("t1", JsonObject(emptyMap())))
        assertNull(state.plan)
        state = reduce(state, call("t1", todoString("1. [in_progress] Read\n2. [pending] Fix")))
        assertEquals(listOf("Read", "Fix"), state.plan?.map { it.content })
        state = reduce(state, call("t1", JsonObject(emptyMap())))
        assertEquals(listOf("Read", "Fix"), state.plan?.map { it.content })
    }

    @Test
    fun theLastOfSeveralTodoWritesInOneMessageIsThePlan() {
        val message = buildJsonObject {
            put("id", "a1")
            put("role", "assistant")
            put("content", buildJsonArray {
                add(buildJsonObject { put("type", "tool_use"); put("id", "t1"); put("name", "TodoWrite"); put("input", todoString("1. [pending] First")) })
                add(buildJsonObject { put("type", "tool_use"); put("id", "t2"); put("name", "TodoWrite"); put("input", todoString("1. [in_progress] Second")) })
            })
        }
        assertEquals(listOf(PlanStep("Second", "in_progress")), SessionState(items = transcriptOf(listOf(message))).plan)
    }

    @Test
    fun eachStepReadsAsOneItemWithItsStatusAndNotItsMark() {
        val plan = listOf(PlanStep("Read the code", "completed"), PlanStep("Fix the bug", "in_progress"), PlanStep("Add a test", "pending"))
        compose.setContent { FactoryTheme { PlanStrip(plan) } }
        compose.onNodeWithText("Fix the bug").performClick()
        listOf("Read the code" to "Completed", "Fix the bug" to "In progress", "Add a test" to "Pending").forEach { (step, status) ->
            compose.onNode(hasText(step) and SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, status)).assertTextEquals(step)
        }
        listOf("✓", "●", "○").forEach { assertEquals(0, compose.onAllNodesWithText(it, useUnmergedTree = true).fetchSemanticsNodes().size) }
    }
}
