package dev.parthd.android.chat

import dev.parthd.android.chat.TranscriptItem.AssistantText
import dev.parthd.android.chat.TranscriptItem.Interrupted
import dev.parthd.android.chat.TranscriptItem.ToolRun
import dev.parthd.android.chat.TranscriptItem.UserMessage
import dev.parthd.protocol.FrameCodec
import dev.parthd.protocol.LoadSessionResult
import dev.parthd.protocol.SessionEvent
import dev.parthd.protocol.SessionSettings
import dev.parthd.protocol.ToolUse
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import org.junit.Assert.assertEquals
import org.junit.Test

class HiddenMessagesTest {
    private fun load(messages: String) = initialState(
        FrameCodec.json.decodeFromString(
            LoadSessionResult.serializer(),
            """{"session":{"messages":[$messages]},"settings":{"modelId":"glm-5.3-flash","reasoningEffort":"high"},"workingState":"idle"}""",
        ),
    )

    private fun message(json: String) = FrameCodec.json.parseToJsonElement(json) as JsonObject

    @Test
    fun loadedMessagesHiddenFromUserViewsShowNoRowWhateverTheirRole() {
        val state = load(
            """
            {"id":"u1","role":"user","content":[{"type":"text","text":"Fix the parser"}]},
            {"id":"u2","role":"user","visibility":"both","hiddenFromUserViews":true,"content":[{"type":"text","text":"Hidden question"}]},
            {"id":"a1","role":"assistant","hiddenFromUserViews":true,"content":[{"type":"text","text":"Hidden answer"},{"type":"tool_use","id":"t1","name":"Execute","input":{"command":"make"}}]},
            {"id":"r1","role":"tool","content":[{"type":"tool_result","toolUseId":"t1","isError":false,"content":"ok"}]},
            {"id":"s1","role":"system","hiddenFromUserViews":true,"content":[{"type":"text","text":"Request interrupted by user"}]},
            {"id":"a2","role":"assistant","content":[{"type":"text","text":"Done"}]}
            """.trimIndent(),
        )

        assertEquals(listOf(UserMessage("u1", "Fix the parser"), AssistantText("a2/0", "a2", "Done", streaming = false)), state.items)
    }

    @Test
    fun onlyAJsonTrueHidesAMessage() {
        val state = load(
            """
            {"id":"u1","role":"user","hiddenFromUserViews":false,"content":[{"type":"text","text":"Flag false"}]},
            {"id":"u2","role":"user","hiddenFromUserViews":"true","content":[{"type":"text","text":"Flag as a string"}]},
            {"id":"a1","role":"assistant","hiddenFromUserViews":false,"content":[{"type":"text","text":"Shown answer"}]},
            {"id":"s1","role":"system","hiddenFromUserViews":null,"content":[{"type":"text","text":"Request cancelled by user"}]}
            """.trimIndent(),
        )

        assertEquals(
            listOf(
                UserMessage("u1", "Flag false"),
                UserMessage("u2", "Flag as a string"),
                AssistantText("a1/0", "a1", "Shown answer", streaming = false),
                Interrupted("interrupted/s1"),
            ),
            state.items,
        )
    }

    @Test
    fun streamedMessagesHiddenFromUserViewsShowNoRowWhateverTheirRole() {
        val start = SessionState(items = listOf(UserMessage("u1", "Fix the parser")), settings = SessionSettings("glm-5.3-flash", "high"))
        val events = listOf(
            SessionEvent.CreateMessage("s", message("""{"id":"u2","role":"user","hiddenFromUserViews":true,"content":[{"type":"text","text":"Hidden question"}]}""")),
            SessionEvent.AssistantTextDelta("s", "a1", 0, "Hidden "),
            SessionEvent.ToolCall("s", ToolUse("t1", "Execute", message("""{"command":"make"}"""))),
            SessionEvent.CreateMessage(
                "s",
                message(
                    """{"id":"a1","role":"assistant","hiddenFromUserViews":true,"content":[{"type":"text","text":"Hidden answer"},""" +
                        """{"type":"tool_use","id":"t1","name":"Execute","input":{"command":"make"}}]}""",
                ),
            ),
            SessionEvent.CreateMessage("s", message("""{"id":"s1","role":"system","hiddenFromUserViews":true,"content":[{"type":"text","text":"Request interrupted by user"}]}""")),
            SessionEvent.CreateMessage("s", message("""{"id":"a2","role":"assistant","content":[{"type":"text","text":"Done"}]}""")),
        )

        val state = events.fold(start, ::reduce)

        assertEquals(listOf(UserMessage("u1", "Fix the parser"), AssistantText("a2/0", "a2", "Done", streaming = false)), state.items)
    }

    @Test
    fun aHiddenUserMessageStillLeavesTheQueue() {
        val start = SessionState(workingState = "thinking", queued = listOf(QueuedMessage("u2", "Hidden question")))

        val state = reduce(start, SessionEvent.CreateMessage("s", message("""{"id":"u2","role":"user","hiddenFromUserViews":true,"content":[{"type":"text","text":"Hidden question"}]}""")))

        assertEquals(emptyList<TranscriptItem>(), state.items)
        assertEquals(emptyList<QueuedMessage>(), state.queued)
    }

    @Test
    fun aHiddenInterruptStillCancelsTheToolsOfTheTurnItEnded() {
        val messages = listOf(
            """{"id":"a1","role":"assistant","content":[{"type":"tool_use","id":"t1","name":"Execute","input":{"command":"make"}}]}""",
            """{"id":"s1","role":"system","hiddenFromUserViews":true,"content":[{"type":"text","text":"Request interrupted by user"}]}""",
            """{"id":"u2","role":"user","content":[{"type":"text","text":"Try again"}]}""",
            """{"id":"a2","role":"assistant","content":[{"type":"tool_use","id":"t2","name":"Execute","input":{"command":"make test"}}]}""",
        ).map(::message)

        val items = transcriptOf(messages, inProgress = true)

        assertEquals(
            listOf("t1" to ToolStatus.Cancelled, "u2" to null, "t2" to ToolStatus.Running),
            items.map { it.key to (it as? ToolRun)?.status },
        )
    }

    @Test
    fun aHiddenTodoWriteStillSetsThePlan() {
        val state = load(
            """
            {"id":"a1","role":"assistant","content":[{"type":"tool_use","id":"t1","name":"TodoWrite","input":{"todos":"1. [completed] Read"}}]},
            {"id":"r1","role":"tool","content":[{"type":"tool_result","toolUseId":"t1","isError":false,"content":"ok"}]},
            {"id":"a2","role":"assistant","hiddenFromUserViews":true,"content":[{"type":"tool_use","id":"t2","name":"TodoWrite","input":{"todos":"1. [in_progress] Hidden step"}}]},
            {"id":"r2","role":"tool","content":[{"type":"tool_result","toolUseId":"t2","isError":false,"content":"ok"}]}
            """.trimIndent(),
        )

        assertEquals(listOf(PlanStep("Hidden step", PlanStep.IN_PROGRESS)), state.plan)
        assertEquals(listOf("t1"), state.transcript.map { it.key })
    }

    @Test
    fun aSessionWhoseOnlyTodoWriteIsHiddenStillHasAPlan() {
        val state = load(
            """
            {"id":"a1","role":"assistant","hiddenFromUserViews":true,"content":[{"type":"tool_use","id":"t1","name":"TodoWrite","input":{"todos":"1. [in_progress] Hidden step"}}]},
            {"id":"r1","role":"tool","content":[{"type":"tool_result","toolUseId":"t1","isError":false,"content":"ok"}]}
            """.trimIndent(),
        )

        assertEquals(listOf(PlanStep("Hidden step", PlanStep.IN_PROGRESS)), state.plan)
        assertEquals(emptyList<TranscriptItem>(), state.transcript)
    }

    @Test
    fun aHiddenTodoWriteInOlderHistoryIsThePlan() {
        val newestFirst = listOf(
            """{"id":"r2","role":"tool","content":[{"type":"tool_result","toolUseId":"t2","isError":false,"content":"ok"}]}""",
            """{"id":"a2","role":"assistant","hiddenFromUserViews":true,"content":[{"type":"tool_use","id":"t2","name":"TodoWrite","input":{"todos":"1. [in_progress] Hidden step"}}]}""",
            """{"id":"r1","role":"tool","content":[{"type":"tool_result","toolUseId":"t1","isError":false,"content":"ok"}]}""",
            """{"id":"a1","role":"assistant","content":[{"type":"tool_use","id":"t1","name":"TodoWrite","input":{"todos":"1. [completed] Read"}}]}""",
        ).map(::message)

        assertEquals(listOf(PlanStep("Hidden step", PlanStep.IN_PROGRESS)), latestPlan(newestFirst, mutableSetOf()))
    }

    @Test
    fun aStreamedTodoWriteKeepsThePlanWhenItsMessageArrivesHidden() {
        val start = SessionState(items = listOf(UserMessage("u1", "Fix the parser")), workingState = "executing_tool")
        val events = listOf(
            SessionEvent.ToolCall("s", ToolUse("t1", "TodoWrite", message("""{"todos":"1. [in_progress] Hidden step"}"""))),
            SessionEvent.ToolResult("s", "a1", "t1"),
            SessionEvent.CreateMessage(
                "s",
                message("""{"id":"a1","role":"assistant","hiddenFromUserViews":true,"content":[{"type":"tool_use","id":"t1","name":"TodoWrite","input":{"todos":"1. [in_progress] Hidden step"}}]}"""),
            ),
        )

        val state = events.fold(start, ::reduce)

        assertEquals(listOf(PlanStep("Hidden step", PlanStep.IN_PROGRESS)), state.plan)
        assertEquals(listOf(UserMessage("u1", "Fix the parser")), state.transcript)
    }

    @Test
    fun aHiddenToolResultDoesNotShowInAVisibleRun() {
        val state = load(
            """
            {"id":"a1","role":"assistant","content":[{"type":"tool_use","id":"t1","name":"Execute","input":{"command":"make"}}]},
            {"id":"r1","role":"tool","hiddenFromUserViews":true,"content":[{"type":"tool_result","toolUseId":"t1","isError":false,"content":"HIDDEN OUTPUT"}]}
            """.trimIndent(),
        )

        assertEquals(listOf(Triple("t1", ToolStatus.Done, null)), state.transcript.map { Triple(it.key, (it as ToolRun).status, it.result) })
    }

    @Test
    fun aVisibleTodoWriteWhoseHiddenResultFailedFallsBackToThePlanBefore() {
        val state = load(
            """
            {"id":"a0","role":"assistant","content":[{"type":"tool_use","id":"t0","name":"TodoWrite","input":{"todos":"1. [in_progress] Old successful plan"}}]},
            {"id":"r0","role":"tool","content":[{"type":"tool_result","toolUseId":"t0","isError":false,"content":"ok"}]},
            {"id":"a1","role":"assistant","content":[{"type":"tool_use","id":"t1","name":"TodoWrite","input":{"todos":"1. [in_progress] New plan"}}]},
            {"id":"r1","role":"tool","hiddenFromUserViews":true,"content":[{"type":"tool_result","toolUseId":"t1","isError":true,"content":"HIDDEN ERROR"}]}
            """.trimIndent(),
        )

        val old = listOf(PlanStep("Old successful plan", PlanStep.IN_PROGRESS))
        assertEquals(old, state.loadedPlan)
        assertEquals(old, state.settledPlan)
        assertEquals(
            listOf(Triple("t0", ToolStatus.Done, "ok"), Triple("t1", ToolStatus.Error, null)),
            state.transcript.map { Triple(it.key, (it as ToolRun).status, it.result) },
        )
    }

    @Test
    fun aLoadedHiddenTodoWriteBetweenTwoInterruptionsShowsOneInterruption() {
        val state = load(
            """
            {"id":"s1","role":"system","content":[{"type":"text","text":"Request interrupted by user"}]},
            {"id":"a1","role":"assistant","hiddenFromUserViews":true,"content":[{"type":"tool_use","id":"t1","name":"TodoWrite","input":{"todos":"1. [in_progress] Hidden step"}}]},
            {"id":"s2","role":"system","content":[{"type":"text","text":"Request cancelled by user"}]}
            """.trimIndent(),
        )

        assertEquals(listOf("interrupted/s1", "t1", "interrupted/s2"), state.items.map { it.key })
        assertEquals(listOf<TranscriptItem>(Interrupted("interrupted/s2")), state.transcript)
        assertEquals(listOf(PlanStep("Hidden step", PlanStep.IN_PROGRESS)), state.plan)
    }

    private fun streamedHiddenTodoWriteAfterAnInterruption() = listOf(
        SessionEvent.ToolCall("s", ToolUse("t1", "TodoWrite", message("""{"todos":"1. [in_progress] Hidden step"}"""))),
        SessionEvent.ToolResult("s", "r1", "t1"),
        SessionEvent.CreateMessage(
            "s",
            message("""{"id":"a1","role":"assistant","hiddenFromUserViews":true,"content":[{"type":"tool_use","id":"t1","name":"TodoWrite","input":{"todos":"1. [in_progress] Hidden step"}}]}"""),
        ),
    ).fold(SessionState(items = listOf(Interrupted("interrupted/s1")), workingState = "executing_tool"), ::reduce)

    @Test
    fun aStreamedInterruptionAfterAHiddenTodoWriteShowsOneInterruption() {
        val state = reduce(
            streamedHiddenTodoWriteAfterAnInterruption(),
            SessionEvent.CreateMessage("s", message("""{"id":"s2","role":"system","content":[{"type":"text","text":"Request interrupted by user"}]}""")),
        )

        assertEquals(listOf("interrupted/s1", "t1", "interrupted/s2"), state.items.map { it.key })
        assertEquals(listOf<TranscriptItem>(Interrupted("interrupted/s2")), state.transcript)
    }

    @Test
    fun aCancelledTurnAfterAHiddenTodoWriteShowsOneInterruption() {
        val state = reduce(streamedHiddenTodoWriteAfterAnInterruption(), SessionEvent.AgentTurnCompleted("s", "cancelled", turnId = "turn2"))

        assertEquals(listOf("interrupted/s1", "t1", "interrupted/turn2"), state.items.map { it.key })
        assertEquals(listOf<TranscriptItem>(Interrupted("interrupted/turn2")), state.transcript)
    }

    @Test
    fun aLaterHiddenResultKeepsTheOutputAnEarlierShownResultShowed() {
        val state = load(
            """
            {"id":"a1","role":"assistant","content":[{"type":"tool_use","id":"t1","name":"Execute","input":{"command":"make"}}]},
            {"id":"r1","role":"tool","content":[{"type":"tool_result","toolUseId":"t1","isError":false,"content":"VISIBLE FIRST"}]},
            {"id":"r2","role":"tool","hiddenFromUserViews":true,"content":[{"type":"tool_result","toolUseId":"t1","isError":false,"content":"HIDDEN SECOND"}]}
            """.trimIndent(),
        )

        assertEquals(listOf(Triple("t1", ToolStatus.Done, "VISIBLE FIRST")), state.transcript.map { Triple(it.key, (it as ToolRun).status, it.result) })
    }

    @Test
    fun aLaterShownResultReplacesTheOutputOfAnEarlierHiddenOne() {
        val state = load(
            """
            {"id":"a1","role":"assistant","content":[{"type":"tool_use","id":"t1","name":"Execute","input":{"command":"make"}}]},
            {"id":"r1","role":"tool","hiddenFromUserViews":true,"content":[{"type":"tool_result","toolUseId":"t1","isError":false,"content":"HIDDEN FIRST"}]},
            {"id":"r2","role":"tool","content":[{"type":"tool_result","toolUseId":"t1","isError":false,"content":"VISIBLE SECOND"}]}
            """.trimIndent(),
        )

        assertEquals(listOf(Triple("t1", ToolStatus.Done, "VISIBLE SECOND")), state.transcript.map { Triple(it.key, (it as ToolRun).status, it.result) })
    }

    private fun todoWriteWithTwoResults(first: Boolean, second: Boolean) = listOf(
        """{"id":"a0","role":"assistant","content":[{"type":"tool_use","id":"t0","name":"TodoWrite","input":{"todos":"1. [in_progress] Old successful plan"}}]}""",
        """{"id":"r0","role":"tool","content":[{"type":"tool_result","toolUseId":"t0","isError":false,"content":"ok"}]}""",
        """{"id":"a1","role":"assistant","content":[{"type":"tool_use","id":"t1","name":"TodoWrite","input":{"todos":"1. [in_progress] New plan"}}]}""",
        """{"id":"r1","role":"tool","content":[{"type":"tool_result","toolUseId":"t1","isError":$first,"content":"first"}]}""",
        """{"id":"r2","role":"tool","content":[{"type":"tool_result","toolUseId":"t1","isError":$second,"content":"second"}]}""",
    )

    @Test
    fun aTodoWriteWithAnySuccessfulResultIsTheLoadedPlanInEitherOrder() {
        val new = listOf(PlanStep("New plan", PlanStep.IN_PROGRESS))
        for ((first, second) in listOf(true to false, false to true)) {
            val state = load(todoWriteWithTwoResults(first, second).joinToString(",\n"))

            assertEquals("error first: $first", new, state.loadedPlan)
            assertEquals("error first: $first", new, state.settledPlan)
            assertEquals("error first: $first", ToolStatus.Done, (state.items.single { it.key == "t1" } as ToolRun).status)
        }
    }

    @Test
    fun aTodoWriteWithAnySuccessfulResultIsThePlanInOlderHistoryInEitherOrder() {
        val new = listOf(PlanStep("New plan", PlanStep.IN_PROGRESS))
        for ((first, second) in listOf(true to false, false to true)) {
            val newestFirst = todoWriteWithTwoResults(first, second).reversed().map(::message)

            assertEquals("error first: $first", new, latestPlan(newestFirst, mutableSetOf()))
        }
    }

    /** [messages] as the daemon streams them: each tool call or result, then the message that carries it. */
    private fun streamed(messages: List<String>, start: SessionState = SessionState(workingState = "executing_tool")): SessionState =
        messages.map(::message).flatMap { message ->
            val blocks = (message["content"] as JsonArray).map { it as JsonObject }
            blocks.mapNotNull { block ->
                when (block.string("type")) {
                    "tool_use" -> SessionEvent.ToolCall("s", ToolUse(block.string("id")!!, block.string("name")!!, block["input"] as JsonObject))
                    "tool_result" -> SessionEvent.ToolResult("s", message.string("id")!!, block.string("toolUseId")!!, block["content"], (block["isError"] as JsonPrimitive).boolean)
                    else -> null
                }
            } + SessionEvent.CreateMessage("s", message)
        }.fold(start, ::reduce)

    private fun SessionState.runs() = transcript.map { Triple(it.key, (it as ToolRun).status, it.result) }

    @Test
    fun aStreamedLaterHiddenResultKeepsTheOutputAnEarlierShownResultShowedAsOnReload() {
        val first = listOf(
            """{"id":"a1","role":"assistant","content":[{"type":"tool_use","id":"t1","name":"Execute","input":{"command":"make"}}]}""",
            """{"id":"r1","role":"tool","content":[{"type":"tool_result","toolUseId":"t1","isError":false,"content":"VISIBLE FIRST"}]}""",
        )
        val hidden = """{"id":"r2","role":"tool","hiddenFromUserViews":true,"content":[{"type":"tool_result","toolUseId":"t1","isError":false,"content":"HIDDEN SECOND"}]}"""
        val reloaded = load((first + hidden).joinToString(",\n"))

        assertEquals(listOf(Triple("t1", ToolStatus.Done, "VISIBLE FIRST")), reloaded.runs())
        assertEquals(reloaded.runs(), streamed(first + hidden).runs())
        assertEquals(reloaded.runs(), streamed(listOf(hidden), start = load(first.joinToString(",\n"))).runs())
    }

    @Test
    fun aStreamedShownResultKeepsItsOutputWhenBothResultsComeBeforeTheirMessages() {
        val call = """{"id":"a1","role":"assistant","content":[{"type":"tool_use","id":"t1","name":"Execute","input":{"command":"make"}}]}"""
        val shown = """{"id":"r1","role":"tool","content":[{"type":"tool_result","toolUseId":"t1","isError":false,"content":"VISIBLE FIRST"}]}"""
        val hidden = """{"id":"r2","role":"tool","hiddenFromUserViews":true,"content":[{"type":"tool_result","toolUseId":"t1","isError":false,"content":"HIDDEN SECOND"}]}"""
        val events = listOf(
            SessionEvent.CreateMessage("s", message(call)),
            SessionEvent.ToolResult("s", "r1", "t1", JsonPrimitive("VISIBLE FIRST")),
            SessionEvent.ToolResult("s", "r2", "t1", JsonPrimitive("HIDDEN SECOND")),
            SessionEvent.CreateMessage("s", message(shown)),
            SessionEvent.CreateMessage("s", message(hidden)),
        )

        val live = events.fold(SessionState(workingState = "executing_tool"), ::reduce)

        assertEquals(load(listOf(call, shown, hidden).joinToString(",\n")).runs(), live.runs())
    }

    @Test
    fun aStreamedEmptyResultStaysEmptyWhenALaterHiddenResultGoesAsOnReload() {
        val call = """{"id":"a1","role":"assistant","content":[{"type":"tool_use","id":"t1","name":"Execute","input":{"command":"make"}}]}"""
        val old = """{"id":"r0","role":"tool","content":[{"type":"tool_result","toolUseId":"t1","isError":false,"content":"OLD"}]}"""
        val empty = """{"id":"r1","role":"tool","content":[{"type":"tool_result","toolUseId":"t1","isError":false}]}"""
        val hidden = """{"id":"r2","role":"tool","hiddenFromUserViews":true,"content":[{"type":"tool_result","toolUseId":"t1","isError":false,"content":"HIDDEN"}]}"""
        val events = listOf(
            SessionEvent.CreateMessage("s", message(call)),
            SessionEvent.ToolResult("s", "r0", "t1", JsonPrimitive("OLD")),
            SessionEvent.CreateMessage("s", message(old)),
            SessionEvent.ToolResult("s", "r1", "t1", null),
            SessionEvent.ToolResult("s", "r2", "t1", JsonPrimitive("HIDDEN")),
            SessionEvent.CreateMessage("s", message(hidden)),
        )

        val live = events.fold(SessionState(workingState = "executing_tool"), ::reduce)

        assertEquals(load(listOf(call, old, empty, hidden).joinToString(",\n")).runs(), live.runs())
    }

    @Test
    fun aStreamedTodoWriteWithAnySuccessfulResultIsThePlanInEitherOrderAsOnReload() {
        val new = listOf(PlanStep("New plan", PlanStep.IN_PROGRESS))
        for ((first, second) in listOf(true to false, false to true)) {
            val messages = todoWriteWithTwoResults(first, second)
            val live = streamed(messages)

            assertEquals("error first: $first", new, live.loadedPlan)
            assertEquals("error first: $first", load(messages.joinToString(",\n")).runs(), live.runs())
        }
    }

    @Test
    fun aStreamedResultLeavesAShownRunWhenItsMessageArrivesHidden() {
        val start = SessionState(items = listOf(UserMessage("u1", "Fix the parser")), workingState = "executing_tool")
        val events = listOf(
            SessionEvent.ToolCall("s", ToolUse("t1", "Execute", message("""{"command":"make"}"""))),
            SessionEvent.ToolResult("s", "r1", "t1", JsonPrimitive("HIDDEN OUTPUT")),
            SessionEvent.CreateMessage(
                "s",
                message("""{"id":"r1","role":"tool","hiddenFromUserViews":true,"content":[{"type":"tool_result","toolUseId":"t1","isError":false,"content":"HIDDEN OUTPUT"}]}"""),
            ),
        )

        val state = events.fold(start, ::reduce)

        assertEquals(listOf(Triple("t1", ToolStatus.Done, null)), state.transcript.drop(1).map { Triple(it.key, (it as ToolRun).status, it.result) })
    }

    @Test
    fun aStreamedResultStaysWhenItsMessageArrivesShown() {
        val start = SessionState(items = listOf(UserMessage("u1", "Fix the parser")), workingState = "executing_tool")
        val events = listOf(
            SessionEvent.ToolCall("s", ToolUse("t1", "Execute", message("""{"command":"make"}"""))),
            SessionEvent.ToolResult("s", "r1", "t1", JsonPrimitive("SHOWN OUTPUT")),
            SessionEvent.CreateMessage(
                "s",
                message("""{"id":"r1","role":"tool","content":[{"type":"tool_result","toolUseId":"t1","isError":false,"content":"SHOWN OUTPUT"}]}"""),
            ),
        )

        val state = events.fold(start, ::reduce)

        assertEquals(listOf(Triple("t1", ToolStatus.Done, "SHOWN OUTPUT")), state.transcript.drop(1).map { Triple(it.key, (it as ToolRun).status, it.result) })
    }
}
