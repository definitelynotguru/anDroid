package dev.parthd.android.chat

import dev.parthd.protocol.FrameCodec
import dev.parthd.protocol.LoadSessionResult
import dev.parthd.protocol.SessionEvent
import dev.parthd.protocol.SessionSettings
import dev.parthd.protocol.ToolUse
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class SessionEquivalenceTest {
    private val settings = SessionSettings("glm-5.3-flash", "high")

    private fun json(raw: String): JsonObject = FrameCodec.json.parseToJsonElement(raw) as JsonObject

    private fun loadState(
        messages: List<JsonObject>,
        inProgress: Boolean = false,
        workingState: String = if (inProgress) "executing_tool" else SessionState.IDLE,
    ): SessionState {
        val payload = buildJsonObject {
            put("session", buildJsonObject { put("messages", JsonArray(messages)) })
            put("settings", buildJsonObject {
                put("modelId", settings.modelId)
                put("reasoningEffort", settings.reasoningEffort)
            })
            put("workingState", workingState)
            put("isAgentLoopInProgress", inProgress)
        }
        val decoded = FrameCodec.json.decodeFromJsonElement(LoadSessionResult.serializer(), payload)
        return initialState(decoded)
    }

    private fun streamedEvents(messages: List<JsonObject>, inProgress: Boolean = false): List<SessionEvent> {
        val events = mutableListOf<SessionEvent>()
        for (message in messages) {
            val id = message.string("id") ?: continue
            val role = message.string("role")
            val blocks = (message["content"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
            if (role == "assistant") {
                blocks.forEachIndexed { index, block ->
                    when (block.string("type")) {
                        "thinking" -> {
                            val text = block.string("thinking").orEmpty()
                            if (text.isNotEmpty()) {
                                val mid = text.length / 2
                                if (mid > 0) events += SessionEvent.ThinkingTextDelta("s", id, index, text.substring(0, mid))
                                events += SessionEvent.ThinkingTextDelta("s", id, index, text.substring(mid))
                            }
                            val duration = (block["durationMs"] as? JsonPrimitive)?.contentOrNull?.toLongOrNull()
                            events += SessionEvent.ThinkingTextComplete("s", id, index, duration)
                        }
                        "text" -> {
                            val text = block.string("text").orEmpty()
                            if (text.isNotEmpty()) {
                                val mid = text.length / 2
                                if (mid > 0) events += SessionEvent.AssistantTextDelta("s", id, index, text.substring(0, mid))
                                events += SessionEvent.AssistantTextDelta("s", id, index, text.substring(mid))
                            }
                            events += SessionEvent.AssistantTextComplete("s", id, index)
                        }
                        "tool_use" -> {
                            val toolId = block.string("id") ?: "$id/$index"
                            val name = block.string("name") ?: "Tool"
                            val input = block["input"] as? JsonObject ?: JsonObject(emptyMap())
                            if (name == "TodoWrite") {
                                events += SessionEvent.ToolCall("s", ToolUse(toolId, name, JsonObject(emptyMap())))
                            }
                            events += SessionEvent.ToolCall("s", ToolUse(toolId, name, input))
                            events += SessionEvent.ToolExecutionPhaseChanged("s", toolId, name, "executing")
                        }
                    }
                }
            }
            if (role == "tool" || role == "user") {
                for (block in blocks) {
                    if (block.string("type") != "tool_result") continue
                    val toolId = block.string("toolUseId") ?: block.string("tool_use_id") ?: continue
                    val isError = (block["isError"] as? JsonPrimitive)?.booleanOrNull == true
                    events += SessionEvent.ToolResult("s", id, toolId, block["content"], isError)
                }
            }
            events += SessionEvent.CreateMessage("s", message)
        }
        if (!inProgress) {
            events += SessionEvent.AgentTurnCompleted("s", "completed")
        }
        return events
    }

    private fun messageOnlyEvents(messages: List<JsonObject>, inProgress: Boolean = false): List<SessionEvent> {
        val events = messages.map { SessionEvent.CreateMessage("s", it) }.toMutableList<SessionEvent>()
        if (!inProgress) {
            events += SessionEvent.AgentTurnCompleted("s", "completed")
        }
        return events
    }

    private fun assertEquivalent(label: String, reloaded: SessionState, live: SessionState) {
        assertEquals("$label: items", reloaded.items, live.items)
        assertEquals("$label: transcript", reloaded.transcript, live.transcript)
        assertEquals("$label: plan", reloaded.plan, live.plan)
        assertEquals("$label: loadedPlan", reloaded.loadedPlan, live.loadedPlan)
        assertEquals("$label: settledPlan", reloaded.settledPlan, live.settledPlan)
    }

    private fun assertBothLivePathsMatchReload(label: String, messages: List<JsonObject>, inProgress: Boolean = false) {
        val reloaded = loadState(messages, inProgress = inProgress)
        val start = SessionState(
            workingState = if (inProgress) "executing_tool" else SessionState.IDLE,
            settings = settings,
        )
        val liveStreamed = streamedEvents(messages, inProgress = inProgress).fold(start, ::reduce)
        assertEquivalent("$label (streamed)", reloaded, liveStreamed)

        val liveMessages = messageOnlyEvents(messages, inProgress = inProgress).fold(start, ::reduce)
        assertEquivalent("$label (create_message only)", reloaded, liveMessages)
    }

    @Test
    fun pastBugD466444dStreamedEmptyAndHiddenToolResultsMatchReload() {
        val call = json("""{"id":"a1","role":"assistant","content":[{"type":"tool_use","id":"t1","name":"Execute","input":{"command":"make"}}]}""")
        val old = json("""{"id":"r0","role":"tool","content":[{"type":"tool_result","toolUseId":"t1","isError":false,"content":"OLD"}]}""")
        val empty = json("""{"id":"r1","role":"tool","content":[{"type":"tool_result","toolUseId":"t1","isError":false}]}""")
        val hidden = json("""{"id":"r2","role":"tool","hiddenFromUserViews":true,"content":[{"type":"tool_result","toolUseId":"t1","isError":false,"content":"HIDDEN"}]}""")
        val messages = listOf(call, old, empty, hidden)

        val reloaded = loadState(messages, inProgress = false)
        // r1 stays pending (its CreateMessage never arrives, as on droid 1.3.0) while r2 arrives hidden.
        val partialEvents = listOf(
            SessionEvent.CreateMessage("s", call),
            SessionEvent.ToolResult("s", "r0", "t1", JsonPrimitive("OLD")),
            SessionEvent.CreateMessage("s", old),
            SessionEvent.ToolResult("s", "r1", "t1", null),
            SessionEvent.ToolResult("s", "r2", "t1", JsonPrimitive("HIDDEN")),
            SessionEvent.CreateMessage("s", hidden),
        )
        val live = partialEvents.fold(SessionState(settings = settings), ::reduce)
        assertEquivalent("d466444d empty pending + hidden", reloaded, live)
        assertBothLivePathsMatchReload("d466444d full messages", messages)
    }

    @Test
    fun pastBugC9211407UserOnlySystemNoticeAndAttachmentsMatchReload() {
        val messages = listOf(
            json("""{"id":"n1","role":"system","visibility":"user_only","content":[{"type":"text","text":"gpt-6-sol is a legacy model"}]}"""),
            json("""{"id":"u1","role":"user","visibility":"user_only","content":[{"type":"text","text":"See this"},{"type":"image","source":{"type":"base64","data":"aGk=","mediaType":"image/png"}}]}"""),
            json("""{"id":"u2","role":"user","content":[{"type":"document","source":{"type":"text","mediaType":"text/plain","data":"","name":"empty.txt"}}]}"""),
            json("""{"id":"g1","role":"user","visibility":"user_only","content":[{"type":"text","text":"<factory-git-action>\ncommit\n</factory-git-action>"}]}"""),
            json("""{"id":"u3","role":"user","visibility":"user_only","content":[{"type":"text","text":"/greet is running"}]}"""),
            json("""{"id":"u4","role":"user","visibility":"llm_only","content":[{"type":"text","text":"internal prompt"}]}"""),
        )

        assertBothLivePathsMatchReload("c9211407/0dd94509/3a922a44 notices & attachments", messages)
    }

    @Test
    fun pastBug6a18cc85HiddenTodoWriteFailedPlanAndHiddenInterruptMatchReload() {
        val messages = listOf(
            json("""{"id":"a0","role":"assistant","content":[{"type":"tool_use","id":"t0","name":"TodoWrite","input":{"todos":"1. [completed] Old valid plan"}}]}"""),
            json("""{"id":"r0","role":"tool","content":[{"type":"tool_result","toolUseId":"t0","isError":false,"content":"ok"}]}"""),
            json("""{"id":"a1","role":"assistant","hiddenFromUserViews":true,"content":[{"type":"tool_use","id":"t1","name":"TodoWrite","input":{"todos":"1. [in_progress] Hidden valid plan"}}]}"""),
            json("""{"id":"r1","role":"tool","hiddenFromUserViews":true,"content":[{"type":"tool_result","toolUseId":"t1","isError":false,"content":"hidden ok"}]}"""),
            json("""{"id":"a2","role":"assistant","content":[{"type":"tool_use","id":"t2","name":"TodoWrite","input":{"todos":"1. [in_progress] Broken plan"}},{"type":"tool_use","id":"t3","name":"Execute","input":{"command":"sleep 10"}}]}"""),
            json("""{"id":"r2","role":"tool","hiddenFromUserViews":true,"content":[{"type":"tool_result","toolUseId":"t2","isError":true,"content":"bad input"}]}"""),
            json("""{"id":"s1","role":"system","hiddenFromUserViews":true,"content":[{"type":"text","text":"Request interrupted by user"}]}"""),
            json("""{"id":"u1","role":"user","content":[{"type":"text","text":"Continue"}]}"""),
            json("""{"id":"a3","role":"assistant","content":[{"type":"tool_use","id":"t4","name":"Execute","input":{"command":"make test"}}]}"""),
        )

        assertBothLivePathsMatchReload("6a18cc85 hidden interrupt + plans (settled)", messages, inProgress = false)
    }

    @Test
    fun pastBug6a18cc85HiddenInterruptCancelsPriorToolsWhileLaterTurnRuns() {
        val messages = listOf(
            json("""{"id":"a1","role":"assistant","content":[{"type":"tool_use","id":"t1","name":"Execute","input":{"command":"make"}}]}"""),
            json("""{"id":"s1","role":"system","hiddenFromUserViews":true,"content":[{"type":"text","text":"Request interrupted by user"}]}"""),
            json("""{"id":"u2","role":"user","content":[{"type":"text","text":"Try again"}]}"""),
            json("""{"id":"a2","role":"assistant","content":[{"type":"tool_use","id":"t2","name":"Execute","input":{"command":"make test"}}]}"""),
        )
        val reloaded = loadState(messages, inProgress = true)
        val live = streamedEvents(messages, inProgress = true).fold(
            SessionState(workingState = "executing_tool", settings = settings),
            ::reduce,
        )
        assertEquivalent("6a18cc85 hidden interrupt (streamed inProgress)", reloaded, live)
    }

    @Test
    fun outOfOrderHiddenTodoWriteResultMatchesReload() {
        val a1 = json("""{"id":"a1","role":"assistant","hiddenFromUserViews":true,"content":[{"type":"tool_use","id":"t1","name":"TodoWrite","input":{"todos":"1. [in_progress] Hidden step"}}]}""")
        val r1 = json("""{"id":"r1","role":"tool","hiddenFromUserViews":true,"content":[{"type":"tool_result","toolUseId":"t1","isError":false,"content":"HIDDEN RESULT"}]}""")
        val reloaded = loadState(listOf(a1, r1))

        val events = listOf(
            SessionEvent.ToolCall("s", ToolUse("t1", "TodoWrite", json("""{"todos":"1. [in_progress] Hidden step"}"""))),
            SessionEvent.ToolResult("s", "r1", "t1", JsonPrimitive("HIDDEN RESULT"), isError = false),
            SessionEvent.CreateMessage("s", r1),
            SessionEvent.CreateMessage("s", a1),
        )
        val live = events.fold(SessionState(settings = settings), ::reduce)
        assertEquivalent("out-of-order hidden TodoWrite result", reloaded, live)
    }

    @Test
    fun exitSpecModeDeclinedAndErrorMatchReload() {
        val kept = "Plan not approved - remaining in Spec Mode. Provide feedback to refine the spec."
        val messages = listOf(
            json("""{"id":"a1","role":"assistant","content":[{"type":"tool_use","id":"t1","name":"ExitSpecMode","input":{"plan":"- a"}}]}"""),
            json("""{"id":"r1","role":"tool","content":[{"type":"tool_result","toolUseId":"t1","isError":true,"content":"Error: $kept"}]}"""),
            json("""{"id":"n1","role":"user","visibility":"user_only","content":[{"type":"text","text":"$kept"}]}"""),
            json("""{"id":"a2","role":"assistant","content":[{"type":"tool_use","id":"t2","name":"ExitSpecMode","input":{"plan":"- b"}}]}"""),
            json("""{"id":"r2","role":"tool","hiddenFromUserViews":true,"content":[{"type":"tool_result","toolUseId":"t2","isError":true,"content":"Error: plan is required"}]}"""),
            json("""{"id":"a3","role":"assistant","content":[{"type":"tool_use","id":"t3","name":"ExitSpecMode","input":{"plan":"- c"}}]}"""),
            json("""{"id":"r3","role":"tool","content":[{"type":"tool_result","toolUseId":"t3","isError":true,"content":"Error: $kept"}]}"""),
            json("""{"id":"r4","role":"tool","content":[{"type":"tool_result","toolUseId":"t3","isError":false,"content":"Approved"}]}"""),
        )
        assertBothLivePathsMatchReload("ExitSpecMode declined/error/retry", messages)
    }

    @Test
    fun duplicateInterruptCreateMessageLeavesLaterTurnRunningAndKeysUnique() {
        val interrupt = json("""{"id":"s1","role":"system","content":[{"type":"text","text":"Request interrupted by user"}]}""")
        val events = listOf(
            SessionEvent.ToolCall("s", ToolUse("t1", "Execute", json("""{"command":"make"}"""))),
            SessionEvent.ToolExecutionPhaseChanged("s", "t1", "Execute", "executing"),
            SessionEvent.CreateMessage("s", interrupt),
            SessionEvent.CreateMessage("s", json("""{"id":"u2","role":"user","content":[{"type":"text","text":"Next"}]}""")),
            SessionEvent.ToolCall("s", ToolUse("t2", "Execute", json("""{"command":"make test"}"""))),
            SessionEvent.ToolExecutionPhaseChanged("s", "t2", "Execute", "executing"),
        )
        val running = events.fold(SessionState(workingState = "executing_tool", settings = settings), ::reduce)
        val redelivered = reduce(running, SessionEvent.CreateMessage("s", interrupt))

        assertEquals(running, redelivered)
        assertEquals(ToolStatus.Cancelled, (redelivered.items.single { it.key == "t1" } as TranscriptItem.ToolRun).status)
        assertEquals(ToolStatus.Running, (redelivered.items.single { it.key == "t2" } as TranscriptItem.ToolRun).status)
        assertEquals(redelivered.items.map { it.key }.distinct(), redelivered.items.map { it.key })
    }

    @Test
    fun unmatchedAndHiddenDroppedToolResultsKeepNoOrphanOutcomes() {
        val initial = SessionState(workingState = "executing_tool", settings = settings)
        val afterUnmatched = reduce(initial, SessionEvent.ToolResult("s", "r0", "unknown-tool", JsonPrimitive("output")))
        assertEquals(emptyList<TranscriptItem>(), afterUnmatched.items)
        val afterSettle = reduce(afterUnmatched, SessionEvent.AgentTurnCompleted("s", "completed"))
        assertEquals(emptyMap<String, ToolOutcome>(), afterSettle.toolOutcomes)

        val afterHiddenDrop = listOf(
            SessionEvent.ToolCall("s", ToolUse("t1", "Execute", json("""{"command":"make"}"""))),
            SessionEvent.ToolResult("s", "r1", "t1", JsonPrimitive("secret")),
            SessionEvent.CreateMessage(
                "s",
                json("""{"id":"a1","role":"assistant","hiddenFromUserViews":true,"content":[{"type":"tool_use","id":"t1","name":"Execute","input":{"command":"make"}}]}"""),
            ),
        ).fold(initial, ::reduce)
        assertEquals(emptyList<TranscriptItem>(), afterHiddenDrop.items)
        assertEquals(emptyMap<String, ToolOutcome>(), afterHiddenDrop.toolOutcomes)
    }

    @Test
    fun outOfOrderToolResultMessagesMatchReloadAcrossAllVisibilityPermutations() {
        val call = json("""{"id":"a1","role":"assistant","content":[{"type":"tool_use","id":"t1","name":"Execute","input":{"command":"make"}}]}""")
        for (firstHidden in listOf(false, true)) {
            for (secondHidden in listOf(false, true)) {
                val r1 = buildJsonObject {
                    put("id", "r1")
                    put("role", "tool")
                    if (firstHidden) put("hiddenFromUserViews", true)
                    put("content", buildJsonArray {
                        add(buildJsonObject { put("type", "tool_result"); put("toolUseId", "t1"); put("isError", false); put("content", "TEXT1") })
                    })
                }
                val r2 = buildJsonObject {
                    put("id", "r2")
                    put("role", "tool")
                    if (secondHidden) put("hiddenFromUserViews", true)
                    put("content", buildJsonArray {
                        add(buildJsonObject { put("type", "tool_result"); put("toolUseId", "t1"); put("isError", false); put("content", "TEXT2") })
                    })
                }
                val reloaded = loadState(listOf(call, r1, r2))
                val live = listOf(
                    SessionEvent.CreateMessage("s", call),
                    SessionEvent.ToolResult("s", "r1", "t1", JsonPrimitive("TEXT1")),
                    SessionEvent.ToolResult("s", "r2", "t1", JsonPrimitive("TEXT2")),
                    SessionEvent.CreateMessage("s", r2),
                    SessionEvent.CreateMessage("s", r1),
                ).fold(SessionState(settings = settings), ::reduce)

                assertEquivalent("out-of-order r1(hidden=$firstHidden), r2(hidden=$secondHidden)", reloaded, live)
                assertEquals("settled live toolOutcomes should be pruned", emptyMap<String, ToolOutcome>(), live.toolOutcomes)
                assertEquals("reloaded toolOutcomes should be pruned", emptyMap<String, ToolOutcome>(), reloaded.toolOutcomes)
            }
        }

        // Delayed earlier CreateMessage(r1) arriving even after AgentTurnCompleted must not overwrite r2.
        val r1 = json("""{"id":"r1","role":"tool","content":[{"type":"tool_result","toolUseId":"t1","isError":false,"content":"OLD"}]}""")
        val r2 = json("""{"id":"r2","role":"tool","content":[{"type":"tool_result","toolUseId":"t1","isError":false,"content":"NEW"}]}""")
        val delayedLive = listOf(
            SessionEvent.CreateMessage("s", call),
            SessionEvent.ToolResult("s", "r1", "t1", JsonPrimitive("OLD")),
            SessionEvent.ToolResult("s", "r2", "t1", JsonPrimitive("NEW")),
            SessionEvent.CreateMessage("s", r2),
            SessionEvent.AgentTurnCompleted("s", "completed"),
            SessionEvent.CreateMessage("s", r1),
        ).fold(SessionState(settings = settings), ::reduce)
        assertEquivalent("delayed r1 after AgentTurnCompleted", loadState(listOf(call, r1, r2)), delayedLive)
        assertEquals(emptyMap<String, ToolOutcome>(), delayedLive.toolOutcomes)
    }

    @Test
    fun toolResultArrivingBeforeToolCallAndAssistantMessageMatchesReload() {
        val call = json("""{"id":"a1","role":"assistant","content":[{"type":"tool_use","id":"t1","name":"Execute","input":{"command":"make"}}]}""")
        val result = json("""{"id":"r1","role":"tool","content":[{"type":"tool_result","toolUseId":"t1","isError":false,"content":"OUT"}]}""")
        val reloaded = loadState(listOf(call, result))

        val live = listOf(
            SessionEvent.ToolResult("s", "r1", "t1", JsonPrimitive("OUT"), isError = false),
            SessionEvent.ToolCall("s", ToolUse("t1", "Execute", json("""{"command":"make"}"""))),
            SessionEvent.CreateMessage("s", call),
            SessionEvent.AgentTurnCompleted("s", "completed"),
        ).fold(SessionState(workingState = "executing_tool", settings = settings), ::reduce)

        assertEquivalent("ToolResult before ToolCall + CreateMessage", reloaded, live)
        val confirmed = reduce(live, SessionEvent.CreateMessage("s", result))
        assertEquivalent("ToolResult before ToolCall + late CreateMessage(r1)", reloaded, confirmed)
        assertEquals(emptyMap<String, ToolOutcome>(), confirmed.toolOutcomes)
    }

    @Test
    fun redeliveredOlderToolResultCreateMessageDoesNotOverwriteNewerShownResult() {
        val call = json("""{"id":"a1","role":"assistant","content":[{"type":"tool_use","id":"t1","name":"Execute","input":{"command":"make"}}]}""")
        val r1 = json("""{"id":"r1","role":"tool","content":[{"type":"tool_result","toolUseId":"t1","isError":false,"content":"OLD"}]}""")
        val r2 = json("""{"id":"r2","role":"tool","content":[{"type":"tool_result","toolUseId":"t1","isError":false,"content":"NEW"}]}""")
        val reloaded = loadState(listOf(call, r1, r2))

        val live = listOf(
            SessionEvent.CreateMessage("s", call),
            SessionEvent.ToolResult("s", "r1", "t1", JsonPrimitive("OLD")),
            SessionEvent.CreateMessage("s", r1),
            SessionEvent.ToolResult("s", "r2", "t1", JsonPrimitive("NEW")),
            SessionEvent.CreateMessage("s", r2),
            SessionEvent.CreateMessage("s", r1),
        ).fold(SessionState(settings = settings), ::reduce)

        assertEquivalent("redelivered CreateMessage(r1) after r1 -> r2", reloaded, live)
        assertEquals(emptyMap<String, ToolOutcome>(), live.toolOutcomes)

        val reloadedThenRedelivered = reduce(reloaded, SessionEvent.CreateMessage("s", r1))
        assertEquivalent("redelivered CreateMessage(r1) after reload", reloaded, reloadedThenRedelivered)
    }

    @Test
    fun missingSupersededToolResultMessagesDoNotGrowProjectionStateUnboundedly() {
        var state = SessionState(settings = settings)
        for (i in 0 until 300) {
            val tid = "t$i"
            val r1Id = "r1_$i"
            val r2Id = "r2_$i"
            val call = json("""{"id":"a$i","role":"assistant","content":[{"type":"tool_use","id":"$tid","name":"Execute","input":{"command":"echo $i"}}]}""")
            val r2 = json("""{"id":"$r2Id","role":"tool","content":[{"type":"tool_result","toolUseId":"$tid","isError":false,"content":"NEW_$i"}]}""")
            state = listOf(
                SessionEvent.CreateMessage("s", call),
                SessionEvent.ToolResult("s", r1Id, tid, JsonPrimitive("OLD_$i")),
                SessionEvent.ToolResult("s", r2Id, tid, JsonPrimitive("NEW_$i")),
                SessionEvent.CreateMessage("s", r2),
                SessionEvent.AgentTurnCompleted("s", "completed"),
            ).fold(state, ::reduce)
        }

        assertEquals(emptyMap<String, ToolOutcome>(), state.toolOutcomes)
        assertTrue(state.retiredToolResults.size <= MAX_RETIRED_TOOL_RESULTS)

        val lateR1 = json("""{"id":"r1_299","role":"tool","content":[{"type":"tool_result","toolUseId":"t299","isError":false,"content":"OLD_299"}]}""")
        val afterLate = reduce(state, SessionEvent.CreateMessage("s", lateR1))
        val lastRun = afterLate.items.single { it.key == "t299" } as TranscriptItem.ToolRun
        assertEquals("NEW_299", lastRun.result)
    }

    @Test
    fun duplicateHiddenInterruptCreateMessageLeavesLaterTurnRunning() {
        val hiddenInterrupt = json("""{"id":"s1","role":"system","hiddenFromUserViews":true,"content":[{"type":"text","text":"Request interrupted by user"}]}""")
        val events = listOf(
            SessionEvent.ToolCall("s", ToolUse("t1", "Execute", json("""{"command":"make"}"""))),
            SessionEvent.ToolExecutionPhaseChanged("s", "t1", "Execute", "executing"),
            SessionEvent.CreateMessage("s", hiddenInterrupt),
            SessionEvent.CreateMessage("s", json("""{"id":"u2","role":"user","content":[{"type":"text","text":"Next"}]}""")),
            SessionEvent.ToolCall("s", ToolUse("t2", "Execute", json("""{"command":"make test"}"""))),
            SessionEvent.ToolExecutionPhaseChanged("s", "t2", "Execute", "executing"),
        )
        val running = events.fold(SessionState(workingState = "executing_tool", settings = settings), ::reduce)
        val redelivered = reduce(running, SessionEvent.CreateMessage("s", hiddenInterrupt))

        assertEquals(running, redelivered)
        assertEquals(ToolStatus.Cancelled, (redelivered.items.single { it.key == "t1" } as TranscriptItem.ToolRun).status)
        assertEquals(ToolStatus.Running, (redelivered.items.single { it.key == "t2" } as TranscriptItem.ToolRun).status)

        val reloaded = loadState(
            listOf(
                json("""{"id":"a1","role":"assistant","content":[{"type":"tool_use","id":"t1","name":"Execute","input":{"command":"make"}}]}"""),
                hiddenInterrupt,
                json("""{"id":"u2","role":"user","content":[{"type":"text","text":"Next"}]}"""),
                json("""{"id":"a2","role":"assistant","content":[{"type":"tool_use","id":"t2","name":"Execute","input":{"command":"make test"}}]}"""),
            ),
            inProgress = true,
        )
        val reloadedRedelivered = reduce(reloaded, SessionEvent.CreateMessage("s", hiddenInterrupt))
        assertEquals(reloaded, reloadedRedelivered)
        assertEquals(ToolStatus.Running, (reloadedRedelivered.items.single { it.key == "t2" } as TranscriptItem.ToolRun).status)
    }

    @Test
    fun midStreamThinkingAndAssistantTextDeltasMatchInProgressReload() {
        val a0 = json("""{"id":"a0","role":"assistant","content":[{"type":"text","text":"Old "}]}""")
        val u1 = json("""{"id":"u1","role":"user","content":[{"type":"text","text":"Next"}]}""")
        val a1ThinkingMid = json("""{"id":"a1","role":"assistant","content":[{"type":"thinking","thinking":"Hmm "}]}""")
        val a1TextMid = json("""{"id":"a1","role":"assistant","content":[{"type":"thinking","thinking":"Hmm ok","durationMs":42},{"type":"text","text":"Hel "}]}""")
        val a1Final = json("""{"id":"a1","role":"assistant","content":[{"type":"thinking","thinking":"Hmm ok","durationMs":42},{"type":"text","text":"Hel lo"}]}""")

        val reloadedThinking = loadState(
            listOf(a0, u1, a1ThinkingMid),
            inProgress = true,
            workingState = "thinking",
        )
        val liveThinking = listOf(
            SessionEvent.CreateMessage("s", a0),
            SessionEvent.CreateMessage("s", u1),
            SessionEvent.ThinkingTextDelta("s", "a1", 0, "Hm"),
            SessionEvent.ThinkingTextDelta("s", "a1", 0, "m "),
        ).fold(SessionState(workingState = "thinking", settings = settings), ::reduce)
        assertEquivalent("mid-stream thinking", reloadedThinking, liveThinking)

        val reloadedText = loadState(
            listOf(a0, u1, a1TextMid),
            inProgress = true,
            workingState = "streaming_assistant_message",
        )
        val liveText = listOf(
            SessionEvent.ThinkingTextDelta("s", "a1", 0, "ok"),
            SessionEvent.ThinkingTextComplete("s", "a1", 0, durationMs = 42),
            SessionEvent.AssistantTextDelta("s", "a1", 1, "He"),
            SessionEvent.AssistantTextDelta("s", "a1", 1, "l "),
        ).fold(liveThinking, ::reduce)
        assertEquivalent("mid-stream assistant text after thinking", reloadedText, liveText)

        val tail = listOf(
            SessionEvent.AssistantTextDelta("s", "a1", 1, "lo"),
            SessionEvent.AssistantTextComplete("s", "a1", 1),
            SessionEvent.CreateMessage("s", a1Final),
            SessionEvent.AgentTurnCompleted("s", "completed"),
        )
        val expectedFinal = loadState(listOf(a0, u1, a1Final), inProgress = false)
        assertEquivalent("live mid-stream finished", expectedFinal, tail.fold(liveText, ::reduce))
        assertEquivalent("reload mid-stream resumed and finished", expectedFinal, tail.fold(reloadedText, ::reduce))
    }

    @Test
    fun randomizedTranscriptHistoriesConvergeBetweenLiveAndReload() {
        val rng = Random(20261203L)
        for (caseIndex in 0 until 60) {
            val messages = generateHistory(rng, caseIndex, length = rng.nextInt(10, 28))
            assertBothLivePathsMatchReload("random#$caseIndex", messages, inProgress = false)

            val split = rng.nextInt(1, messages.size)
            val prefix = messages.subList(0, split)
            val suffix = messages.subList(split, messages.size)
            val fullReload = loadState(messages, inProgress = false)
            val resumed = streamedEvents(suffix, inProgress = false).fold(loadState(prefix, inProgress = false), ::reduce)
            assertEquivalent("random#$caseIndex (reload@$split + live tail)", fullReload, resumed)
        }
    }

    private fun generateHistory(rng: Random, caseIndex: Int, length: Int): List<JsonObject> {
        val messages = mutableListOf<JsonObject>()
        val openToolIds = mutableListOf<String>()
        var msgSeq = 0
        var toolSeq = 0

        fun nextMsgId(prefix: String) = "c${caseIndex}_${prefix}_${msgSeq++}"
        fun nextToolId() = "c${caseIndex}_t_${toolSeq++}"

        repeat(length) {
            val kind = rng.nextInt(100)
            when {
                kind < 25 -> {
                    val id = nextMsgId("u")
                    val hidden = rng.nextInt(10) == 0
                    val variant = rng.nextInt(8)
                    val msg = buildJsonObject {
                        put("id", id)
                        put("role", "user")
                        if (hidden) put("hiddenFromUserViews", true)
                        when (variant) {
                            0 -> put("content", buildJsonArray {
                                add(buildJsonObject { put("type", "text"); put("text", "<system-reminder>meta</system-reminder>Prompt $id") })
                            })
                            1 -> {
                                put("visibility", "llm_only")
                                put("content", buildJsonArray { add(buildJsonObject { put("type", "text"); put("text", "hidden llm note") }) })
                            }
                            2 -> {
                                put("visibility", "user_only")
                                put("content", buildJsonArray { add(buildJsonObject { put("type", "text"); put("text", "Notice $id") }) })
                            }
                            3 -> {
                                put("visibility", "user_only")
                                put("content", buildJsonArray {
                                    add(buildJsonObject { put("type", "text"); put("text", "Attached $id") })
                                    add(buildJsonObject {
                                        put("type", "image")
                                        put("source", buildJsonObject { put("type", "base64"); put("data", "aGk="); put("mediaType", "image/png") })
                                    })
                                })
                            }
                            4 -> {
                                put("visibility", "user_only")
                                put("content", buildJsonArray {
                                    add(buildJsonObject { put("type", "text"); put("text", "<factory-git-action>\ncommit\n</factory-git-action>") })
                                })
                            }
                            5 -> put("content", buildJsonArray {
                                add(buildJsonObject {
                                    put("type", "document")
                                    put("source", buildJsonObject { put("type", "text"); put("mediaType", "text/plain"); put("data", ""); put("name", "empty.txt") })
                                })
                            })
                            6 -> put("content", buildJsonArray {
                                add(buildJsonObject {
                                    put("type", "document")
                                    put("source", buildJsonObject { put("type", "text"); put("mediaType", "text/plain"); put("data", "hello"); put("name", "a.txt") })
                                })
                                add(buildJsonObject { put("type", "text"); put("text", "Check file $id") })
                            })
                            else -> put("content", buildJsonArray {
                                add(buildJsonObject { put("type", "text"); put("text", "Plain $id") })
                            })
                        }
                    }
                    messages += msg
                }
                kind < 60 -> {
                    val id = nextMsgId("a")
                    val hidden = rng.nextInt(5) == 0
                    val blockCount = rng.nextInt(1, 4)
                    val content = buildJsonArray {
                        repeat(blockCount) {
                            when (rng.nextInt(5)) {
                                0 -> add(buildJsonObject {
                                    put("type", "thinking")
                                    put("thinking", "  Thinking $id  ")
                                    put("durationMs", rng.nextInt(10, 500))
                                })
                                1 -> add(buildJsonObject {
                                    put("type", "text")
                                    put("text", "Reply $id ")
                                })
                                2 -> {
                                    val tid = nextToolId()
                                    openToolIds += tid
                                    val planKind = rng.nextInt(4)
                                    val input = when (planKind) {
                                        0 -> buildJsonObject { put("todos", "1. [completed] Done $tid\n2. [in_progress] Work $tid") }
                                        1 -> buildJsonObject { put("todos", "") }
                                        2 -> buildJsonObject {
                                            put("todos", buildJsonArray {
                                                add(buildJsonObject { put("content", "Step $tid"); put("status", "pending") })
                                            })
                                        }
                                        else -> JsonObject(emptyMap())
                                    }
                                    add(buildJsonObject { put("type", "tool_use"); put("id", tid); put("name", "TodoWrite"); put("input", input) })
                                }
                                3 -> {
                                    val tid = nextToolId()
                                    openToolIds += tid
                                    add(buildJsonObject {
                                        put("type", "tool_use")
                                        put("id", tid)
                                        put("name", "ExitSpecMode")
                                        put("input", buildJsonObject { put("plan", "- spec $tid") })
                                    })
                                }
                                else -> {
                                    val tid = nextToolId()
                                    openToolIds += tid
                                    val toolName = listOf("Read", "Grep", "Glob", "LS", "Execute")[rng.nextInt(5)]
                                    val input = when (toolName) {
                                        "Read" -> buildJsonObject { put("file_path", "/a/$tid.kt") }
                                        "Grep" -> buildJsonObject { put("pattern", tid); put("path", "/a") }
                                        "Glob" -> buildJsonObject { put("patterns", buildJsonArray { add(JsonPrimitive("*.kt")) }) }
                                        "LS" -> buildJsonObject { put("directory_path", "/a") }
                                        else -> buildJsonObject { put("command", "echo $tid") }
                                    }
                                    add(buildJsonObject { put("type", "tool_use"); put("id", tid); put("name", toolName); put("input", input) })
                                }
                            }
                        }
                    }
                    messages += buildJsonObject {
                        put("id", id)
                        put("role", "assistant")
                        if (hidden) put("hiddenFromUserViews", true)
                        put("content", content)
                    }
                }
                kind < 88 && openToolIds.isNotEmpty() -> {
                    val id = nextMsgId("r")
                    val hidden = rng.nextInt(3) == 0
                    val role = if (rng.nextInt(4) == 0) "user" else "tool"
                    val target = openToolIds[rng.nextInt(openToolIds.size)]
                    val isError = rng.nextBoolean()
                    val contentElem: JsonElement? = when (rng.nextInt(5)) {
                        0 -> null
                        1 -> JsonPrimitive("")
                        2 -> JsonPrimitive("Output for $target from $id")
                        3 -> JsonPrimitive("Error: Plan not approved - remaining in Spec Mode.")
                        else -> buildJsonArray {
                            add(buildJsonObject { put("type", "text"); put("text", "Block output $id") })
                        }
                    }
                    messages += buildJsonObject {
                        put("id", id)
                        put("role", role)
                        if (hidden) put("hiddenFromUserViews", true)
                        put("content", buildJsonArray {
                            add(buildJsonObject {
                                put("type", "tool_result")
                                put(if (rng.nextInt(4) == 0) "tool_use_id" else "toolUseId", target)
                                put("isError", isError)
                                if (contentElem != null) put("content", contentElem)
                            })
                            if (role == "user" && rng.nextBoolean()) {
                                add(buildJsonObject { put("type", "text"); put("text", "Follow-up $id") })
                            }
                        })
                    }
                }
                else -> {
                    val id = nextMsgId("s")
                    val hidden = rng.nextInt(3) == 0
                    val sysKind = rng.nextInt(4)
                    messages += buildJsonObject {
                        put("id", id)
                        put("role", "system")
                        if (hidden) put("hiddenFromUserViews", true)
                        when (sysKind) {
                            0 -> put("content", buildJsonArray { add(buildJsonObject { put("type", "text"); put("text", "Request interrupted by user") }) })
                            1 -> put("content", buildJsonArray { add(buildJsonObject { put("type", "text"); put("text", "Request cancelled by user") }) })
                            2 -> {
                                put("visibility", "user_only")
                                put("content", buildJsonArray { add(buildJsonObject { put("type", "text"); put("text", "System notice $id") }) })
                            }
                            else -> put("content", buildJsonArray { add(buildJsonObject { put("type", "text"); put("text", "Internal system message $id") }) })
                        }
                    }
                }
            }
        }
        return messages
    }
}
