package dev.parthd.android.chat

import dev.parthd.android.chat.TranscriptItem.AssistantText
import dev.parthd.android.chat.TranscriptItem.Interrupted
import dev.parthd.android.chat.TranscriptItem.Thinking
import dev.parthd.android.chat.TranscriptItem.ToolRun
import dev.parthd.android.chat.TranscriptItem.UserMessage
import dev.parthd.protocol.Frame
import dev.parthd.protocol.FrameCodec
import dev.parthd.protocol.SessionEvent
import dev.parthd.protocol.SessionSettings
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Every daemon-to-client notification of [sessionId] in a captured stream, in arrival order. */
private fun capturedEvents(file: String, sessionId: String): List<SessionEvent> {
    val stream = checkNotNull(SessionReducerTest::class.java.getResourceAsStream("/frames/$file")) { "missing fixture $file" }
    return stream.bufferedReader().readLines().filter { it.isNotBlank() }.mapNotNull { line ->
        val record = FrameCodec.json.parseToJsonElement(line).jsonObject
        if (record.getValue("dir").jsonPrimitive.content != "down") return@mapNotNull null
        val frame = FrameCodec.decode(record.getValue("m").jsonPrimitive.content) as? Frame.Notification ?: return@mapNotNull null
        SessionEvent.fromNotification(frame)?.takeIf { it.sessionId == sessionId }
    }
}

private fun replay(file: String, sessionId: String): SessionState =
    capturedEvents(file, sessionId).fold(SessionState(settings = SessionSettings("glm-5.3-flash", "high")), ::reduce)

private val counted55 = (1..55).joinToString("\n")
private const val PROBE_PROMPT = "Run the shell command `echo phone-probe-ok` and then reply with exactly its output."
private const val PROBE_OUTPUT = "phone-probe-ok\n\n\n[Process exited with code 0]"

class SessionReducerTest {
    @Test
    fun cachyosRelayStreamEndsWithTheReplyAndAnInterruptedCount() {
        val state = replay("relay-cachyos.jsonl", "2b53e159-82c6-4875-8030-a417d409d362")

        assertEquals(
            listOf(
                UserMessage("6450a3aa-d7e9-459f-9e4b-017d3194fb22", PROBE_PROMPT),
                ToolRun(
                    "call_e27a8075edad4cafbfe2d5f7", "Execute", "Execute", "echo phone-probe-ok", ToolStatus.Done,
                    PROBE_OUTPUT, "ae3f44f3-3e5e-4a79-afa1-a6dca088f6ba",
                ),
                AssistantText("ec5c5cb7-c8af-45d3-b87a-3563786657ca/0", "ec5c5cb7-c8af-45d3-b87a-3563786657ca", "phone-probe-ok", streaming = false),
                UserMessage("dec0f6b5-4422-4bf4-a34d-c6cfc20e3ad0", "Count slowly from 1 to 200, one number per line."),
                Thinking(
                    "4d9afeff-3ca8-4e1e-a11c-88f5240e3712/0", "4d9afeff-3ca8-4e1e-a11c-88f5240e3712",
                    "The user wants me to count from 1 to 200, one number per line. This is a simple formatting/output task. " +
                        "Let me just produce the output. It's a single response, no tools needed. Should I use TodoWrite? No, it's a 1-step task." +
                        "\n\nLet me count carefully to 200.\n\n1\n2\n3\n... up to 200.\n\nI need to be careful to get it right. Let me write it",
                    streaming = false, durationMs = 805,
                ),
                AssistantText("4d9afeff-3ca8-4e1e-a11c-88f5240e3712/1", "4d9afeff-3ca8-4e1e-a11c-88f5240e3712", counted55, streaming = false),
                Thinking("4d9afeff-3ca8-4e1e-a11c-88f5240e3712/2", "4d9afeff-3ca8-4e1e-a11c-88f5240e3712", " out.", streaming = false, durationMs = 1),
                Interrupted("interrupted/f7627e89-2b36-4ff8-9bf3-0d952a5c5276"),
            ),
            state.items,
        )
        assertEquals("idle", state.workingState)
        assertEquals("Run echo phone-probe-ok command", state.title)
        assertEquals(emptyList<QueuedMessage>(), state.queued)
    }

    @Test
    fun aevumRelayStreamSkipsTheEmptyThinkingBlock() {
        val state = replay("relay-aevum.jsonl", "69d45aff-8cff-47f5-a465-d995190f74c7")

        assertEquals(
            listOf(
                UserMessage("c59191eb-96f3-46c3-9bcf-4bfe8864368c", PROBE_PROMPT),
                ToolRun(
                    "call_Sg0LknInwqROoW9HG5wnCYMX", "Execute", "Execute", "echo phone-probe-ok", ToolStatus.Done,
                    PROBE_OUTPUT, "af4b0e7d-bc74-498f-bb9d-42958c76d498",
                ),
                AssistantText("7025746e-aa84-41d2-a241-050f6d81d7c6/0", "7025746e-aa84-41d2-a241-050f6d81d7c6", "phone-probe-ok", streaming = false),
                UserMessage("56bdb9b7-c02b-49bf-b81c-f9ee9c59bada", "Count slowly from 1 to 200, one number per line."),
                AssistantText(
                    "ed07d5d9-b5cf-4c9e-ad52-ae5c16dc0912/1", "ed07d5d9-b5cf-4c9e-ad52-ae5c16dc0912",
                    (1..20).joinToString("") { "$it\n" }, streaming = false,
                ),
                Interrupted("interrupted/957661e7-2d41-45e5-a6bf-f8045ce867b1"),
            ),
            state.items,
        )
        assertEquals("phone-probe-ok", state.title)
    }

    @Test
    fun localDaemonStreamShowsTheAskUserRunAndItsAnswer() {
        val state = replay("live-session.jsonl", "350e5cf7-e800-45a0-a2eb-98e4c3ade414")

        assertEquals(
            listOf(
                UserMessage("d115bad0-0432-452c-8970-d96858528768", "Run the shell command `echo anDroid-live-ok` and nothing else."),
                ToolRun(
                    "chatcmpl-tool-aa398090ea7bdd7e", "Execute", "Execute", "echo anDroid-live-ok", ToolStatus.Done,
                    "anDroid-live-ok\n\n\n[Process exited with code 0]", "6496bdd5-1d29-4e30-b373-ecfcfed50cc5",
                ),
                AssistantText("9fd560e1-d3b5-461d-8cea-d1a6233d4461/0", "9fd560e1-d3b5-461d-8cea-d1a6233d4461", "anDroid-live-ok", streaming = false),
                UserMessage(
                    "6da1192a-81bc-4a43-8797-a4ce4f9cbb4a",
                    "Use the AskUser tool to ask me one multiple-choice question \"Pick a color\" with options Red and Blue, then reply with the color I picked.",
                ),
                ToolRun(
                    "chatcmpl-tool-bb80c27b60c9dba9", "AskUser", "Ask User", "", ToolStatus.Done,
                    "1. [question] Pick a color\n[answer] Red", "54b622fe-5b0c-419d-af8c-f1dd76889d9d",
                ),
                AssistantText("74e394a3-6df5-404e-a8ca-b94bc3b68b77/0", "74e394a3-6df5-404e-a8ca-b94bc3b68b77", "You picked Red.", streaming = false),
                UserMessage("0737edbc-f1b5-498e-926d-da42032c0b6e", "Count from 1 to 200, one number per line. Do not use any tools."),
                Thinking(
                    "3d7e1e61-6f5f-45c4-b44e-d49dabf8a9d4/0", "3d7e1e61-6f5f-45c4-b44e-d49dabf8a9d4",
                    "Just output 1 to 200, no tools.", streaming = false, durationMs = 83,
                ),
                AssistantText("3d7e1e61-6f5f-45c4-b44e-d49dabf8a9d4/1", "3d7e1e61-6f5f-45c4-b44e-d49dabf8a9d4", "1\n2\n3\n4\n5\n", streaming = false),
                Interrupted("interrupted/1f8d33c0-524a-4f36-be39-e226113ba31d"),
            ),
            state.items,
        )
    }

    @Test
    fun midStreamTheReplyIsStillStreamingAndTheToolIsRunning() {
        val events = capturedEvents("relay-cachyos.jsonl", "2b53e159-82c6-4875-8030-a417d409d362")
        val beforeResult = events.takeWhile { it !is SessionEvent.ToolResult }
        val state = beforeResult.fold(SessionState(), ::reduce)

        val run = state.items.last() as ToolRun
        assertEquals(ToolStatus.Running, run.status)
        assertEquals("echo phone-probe-ok", run.header)
        assertTrue(state.working)

        val countDeltas = events.withIndex().filter { (_, it) -> it is SessionEvent.AssistantTextDelta && it.messageId.startsWith("4d9afeff") }
        val upToThird = events.take(countDeltas[2].index + 1).fold(SessionState(), ::reduce)
        val streaming = upToThird.items.single { it.key == "4d9afeff-3ca8-4e1e-a11c-88f5240e3712/1" } as AssistantText
        assertEquals("1\n2\n3\n4\n5\n6\n7", streaming.text)
        assertTrue(streaming.streaming)
    }

    @Test
    fun aMessageQueuedWithAttachmentsKeepsThem() {
        val images = listOf(MessageImage("/9j/4AAQ", "image/jpeg"))
        val files = listOf(MessageFile("a.pdf", "application/pdf"))
        val queued = sent(SessionState(workingState = "thinking"), "m-3", "", images, files)
        assertEquals(listOf(QueuedMessage("m-3", "", images, files)), queued.queued)
    }

    @Test
    fun aDrainOrAHandBackTakesItsMessagesOutOfTheQueueByRequestId() {
        val state = SessionState(
            workingState = "executing_tool",
            queued = listOf(QueuedMessage("m1", "a", requestId = "r1"), QueuedMessage("m2", "b", requestId = "r2"), QueuedMessage("m3", "c", requestId = "r3")),
        )
        val drained = SessionEvent.QueuedMessagesDiscarded("s1", drainedRequestIds = listOf("r1", "r3"), messages = listOf(SessionEvent.DiscardedMessage("r1", "a")))
        assertEquals(listOf("m2"), reduce(state, drained).queued.map { it.id })
        assertEquals(listOf("m1", "m3"), reduce(state, SessionEvent.QueuedMessageHandedBack("s1", "r2", "b")).queued.map { it.id })
        assertEquals(listOf("m1", "m3"), reduce(state, SessionEvent.QueuedMessagesDiscarded("s1", text = "b", requestId = "r2")).queued.map { it.id })
    }

    @Test
    fun aMessageSentWhileWorkingQueuesUntilTheDaemonEchoesIt() {
        val working = SessionState(workingState = "thinking")
        val queued = sent(working, "m-2", "And then this")
        assertEquals(listOf(QueuedMessage("m-2", "And then this")), queued.queued)
        assertEquals(emptyList<TranscriptItem>(), queued.items)

        val echoed = reduce(queued, createMessage("""{"id":"m-2","role":"user","content":[{"type":"text","text":"And then this"}]}"""))
        assertEquals(emptyList<QueuedMessage>(), echoed.queued)
        assertEquals(listOf(UserMessage("m-2", "And then this")), echoed.items)

        val idle = sent(SessionState(), "m-1", "Hello")
        assertEquals(listOf(UserMessage("m-1", "Hello", pending = true)), idle.items)
        val confirmed = reduce(idle, createMessage("""{"id":"m-1","role":"user","content":[{"type":"text","text":"Hello"}]}"""))
        assertEquals(listOf(UserMessage("m-1", "Hello")), confirmed.items)

        val failed = unsent(idle, "m-1", "The machine is not connected.")
        assertEquals(listOf(TranscriptItem.Error("error/m-1", "The machine is not connected.")), failed.items)
    }

    @Test
    fun settingsUpdatesMergeIntoTheSessionSettings() {
        val state = SessionState(settings = SessionSettings("glm-5.3-flash", "high", autonomyLevel = "off"))
        val updated = reduce(
            state,
            SessionEvent.SettingsUpdated("s", SessionEvent.SettingsPatch(autonomyLevel = "high")),
        )
        assertEquals(SessionSettings("glm-5.3-flash", "high", autonomyLevel = "high"), updated.settings)
    }

    @Test
    fun consecutiveExploreRunsFoldIntoOneRow() {
        fun run(id: String, name: String) = ToolRun(id, name, toolDisplay(name).title, "", ToolStatus.Done)
        val items = listOf(
            run("t1", "Read"), run("t2", "Read"),
            AssistantText("a/0", "a", "Now searching", streaming = false),
            run("t3", "Grep"), run("t4", "Read"), run("t5", "LS"),
            run("t6", "Execute"),
            run("t7", "Glob"),
        )

        val folded = foldExplored(items)

        assertEquals(
            listOf(
                TranscriptItem.ExploredGroup("explored/t1", listOf(items[0], items[1]) as List<ToolRun>),
                items[2],
                TranscriptItem.ExploredGroup("explored/t3", listOf(items[3], items[4], items[5]) as List<ToolRun>),
                items[6],
                items[7],
            ),
            folded,
        )
        assertTrue((folded[0] as TranscriptItem.ExploredGroup).allReads)
        assertFalse((folded[2] as TranscriptItem.ExploredGroup).allReads)
        assertEquals(3, (folded[2] as TranscriptItem.ExploredGroup).count)
    }

    @Test
    fun aLiveUserOnlySystemMessageShowsAsANoticeOnce() {
        val note = """{"id":"n1","role":"system","visibility":"user_only","content":[{"type":"text","text":"gpt-6-sol is a legacy model"}]}"""
        val shown = reduce(SessionState(), createMessage(note))
        assertEquals(listOf(TranscriptItem.Notice("n1", "gpt-6-sol is a legacy model")), shown.items)
        assertEquals(shown.items, reduce(shown, createMessage(note)).items)
    }

    private fun createMessage(json: String) =
        SessionEvent.CreateMessage("s", FrameCodec.json.parseToJsonElement(json) as JsonObject)

    // The transcript's list throws on a repeated key.
    private fun assertDistinctKeys(state: SessionState) = assertEquals(state.items.map { it.key }.distinct(), state.items.map { it.key })

    @Test
    fun anErrorAfterARetractionGetsItsOwnKey() {
        val state = listOf(
            SessionEvent.AssistantTextDelta("s", "a1", 0, "Let me"),
            SessionEvent.DroidError("s", "Provider overloaded"),
            SessionEvent.AssistantMessageRetracted("s", "a1"),
            SessionEvent.DroidError("s", "Provider overloaded again"),
        ).fold(SessionState(), ::reduce)

        assertEquals(listOf("Provider overloaded", "Provider overloaded again"), state.items.map { (it as TranscriptItem.Error).message })
        assertDistinctKeys(state)
    }

    @Test
    fun anInterruptionAfterARetractionGetsItsOwnKey() {
        val state = listOf(
            SessionEvent.AssistantTextDelta("s", "a1", 0, "One"),
            SessionEvent.AssistantTextDelta("s", "a2", 0, "Two"),
            SessionEvent.AgentTurnCompleted("s", "cancelled"),
            SessionEvent.AssistantMessageRetracted("s", "a1"),
            SessionEvent.AssistantMessageRetracted("s", "a2"),
            SessionEvent.AssistantTextDelta("s", "a3", 0, "Three"),
            SessionEvent.AgentTurnCompleted("s", "cancelled"),
        ).fold(SessionState(), ::reduce)

        assertEquals(2, state.items.count { it is Interrupted })
        assertDistinctKeys(state)
    }

    @Test
    fun aLateDeltaForACompletedBlockLeavesItsTextAlone() {
        val streamed = listOf(
            SessionEvent.AssistantTextDelta("s1", "a1", 0, "Hello"),
            SessionEvent.AssistantTextComplete("s1", "a1", 0),
            SessionEvent.AssistantTextDelta("s1", "a1", 0, " again"),
            SessionEvent.ThinkingTextDelta("s1", "a1", 1, "Hmm"),
            SessionEvent.ThinkingTextComplete("s1", "a1", 1),
            SessionEvent.ThinkingTextDelta("s1", "a1", 1, " more"),
        ).fold(SessionState(), ::reduce)

        assertEquals(
            listOf(AssistantText("a1/0", "a1", "Hello", streaming = false), Thinking("a1/1", "a1", "Hmm", streaming = false)),
            streamed.items,
        )
    }

    @Test
    fun retractingAnAssistantMessagePrunesItsPendingToolOutcomes() {
        val assistant = """{"id":"a1","role":"assistant","content":[{"type":"tool_use","id":"t1","name":"Execute","input":{"command":"make"}}]}"""
        val retracted = listOf(
            createMessage(assistant),
            SessionEvent.ToolResult("s", "r1", "t1", JsonPrimitive("out")),
            SessionEvent.AssistantMessageRetracted("s", "a1"),
        ).fold(SessionState(), ::reduce)

        assertEquals(emptyList<TranscriptItem>(), retracted.items)
        assertEquals(emptyMap<String, ToolOutcome>(), retracted.toolOutcomes)

        val redelivered = reduce(retracted, createMessage(assistant))
        val run = redelivered.items.single() as ToolRun
        assertEquals(ToolStatus.Pending, run.status)
        assertNull(run.result)

        val result = """{"id":"r1","role":"tool","content":[{"type":"tool_result","toolUseId":"t1","isError":false,"content":"out"}]}"""
        val retractedConfirmed = listOf(
            createMessage(assistant),
            createMessage(result),
            SessionEvent.AssistantMessageRetracted("s", "a1"),
        ).fold(SessionState(), ::reduce)
        assertEquals(emptySet<Pair<String, String>>(), retractedConfirmed.retiredToolResults)
    }

    @Test
    fun aBlankWireTitleUpdateClearsTheSessionTitle() {
        val fromNull = reduce(SessionState(title = "Old"), SessionEvent.TitleUpdated("s1", title = null))
        assertNull(fromNull.title)

        val wire = FrameCodec.json.decodeFromString(
            SessionEvent.TitleUpdated.serializer(),
            """{"sessionId":"s1","title":"   "}""",
        )
        assertNull(wire.title)
        assertNull(reduce(SessionState(title = "Old"), wire).title)
    }
}
