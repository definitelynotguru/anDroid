package dev.parthd.android.chat

import androidx.compose.ui.test.assertIsDisplayed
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
}
