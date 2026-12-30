package dev.parthd.android.chat

import dev.parthd.android.chat.TranscriptItem.AssistantText
import dev.parthd.android.chat.TranscriptItem.Interrupted
import dev.parthd.android.chat.TranscriptItem.Thinking
import dev.parthd.android.chat.TranscriptItem.ToolRun
import dev.parthd.android.chat.TranscriptItem.UserMessage
import dev.parthd.android.chat.changes.GitAction
import dev.parthd.protocol.FrameCodec
import dev.parthd.protocol.LoadSessionResult
import dev.parthd.protocol.SessionSettings
import kotlinx.serialization.builtins.serializer
import dev.parthd.protocol.SessionEvent
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

private const val KEPT_ITERATING = "Plan not approved - remaining in Spec Mode. Provide feedback to refine the spec."

class TranscriptTest {
    private fun load(json: String) = FrameCodec.json.decodeFromString(LoadSessionResult.serializer(), json)

    @Test
    fun initialStateBuildsTheTranscriptFromLoadSession() {
        // Oldest first, as `daemon.load_session` returns it, in the measured shapes.
        val result = load(
            """
            {"session":{"title":"Fix the parser","messages":[
              {"id":"m1","role":"user","content":[{"type":"image","source":{}},{"type":"text","text":"Look at this"},{"type":"text","text":"and fix it"}]},
              {"id":"m2","role":"user","visibility":"llm_only","content":[{"type":"text","text":"system reminder"}]},
              {"id":"m3","role":"assistant","content":[
                {"type":"thinking","thinking":"Reading first","signature":"sig","durationMs":1153},
                {"type":"tool_use","id":"t1","name":"Read","input":{"file_path":"/work/app/Main.kt","offset":10,"limit":40}},
                {"type":"tool_use","id":"t2","name":"Grep","input":{"pattern":"parse","path":"/work/app"}}]},
              {"id":"m4","role":"tool","content":[
                {"type":"tool_result","toolUseId":"t1","isError":false,"content":"40 lines"},
                {"type":"tool_result","toolUseId":"t2","isError":true,"content":[{"type":"text","text":"bad pattern"}]}]},
              {"id":"m5","role":"assistant","content":[{"type":"text","text":"Done. "},{"type":"tool_use","id":"t3","name":"Execute","input":{"command":"bash -c 'make test'"}}]},
              {"id":"m6","role":"system","content":[{"type":"text","text":"Request cancelled by user"}]},
              {"id":"m7","role":"system","content":[{"type":"text","text":"Request interrupted by user"}]},
              {"id":"m8","role":"assistant","content":[{"type":"tool_use","id":"t4","name":"mystery_tool","input":{}}]}
            ]},
            "settings":{"modelId":"glm-5.3-flash","reasoningEffort":"high","autonomyLevel":"low"},
            "isAgentLoopInProgress":true,"workingState":"executing_tool","hasOlderMessages":true,
            "queuedMessages":[{"id":"q1","text":"After that, run lint"}]}
            """.trimIndent(),
        )

        val state = initialState(result)

        assertEquals(
            listOf(
                UserMessage("m1", "Look at this\n\nand fix it"),
                Thinking("m3/0", "m3", "Reading first", streaming = false, durationMs = 1153),
                ToolRun("t1", "Read", "Read", "/work/app/Main.kt, offset: 10, limit: 40", ToolStatus.Done, "40 lines", "m3"),
                ToolRun("t2", "Grep", "Grepped for", "\"parse\" in /work/app", ToolStatus.Error, "bad pattern", "m3"),
                AssistantText("m5/0", "m5", "Done.", streaming = false),
                ToolRun("t3", "Execute", "Execute", "make test", ToolStatus.Cancelled, null, "m5"),
                Interrupted("interrupted/m7"),
                ToolRun("t4", "mystery_tool", "mystery_tool", "", ToolStatus.Running, null, "m8"),
            ),
            state.items,
        )
        assertEquals("executing_tool", state.workingState)
        assertEquals("Fix the parser", state.title)
        assertEquals(SessionSettings("glm-5.3-flash", "high", autonomyLevel = "low"), state.settings)
        assertEquals(listOf(QueuedMessage("q1", "After that, run lint")), state.queued)
        assertEquals(true, state.hasOlderMessages)
        assertEquals(listOf("m1", "m3/0", "explored/t1", "m5/0", "t3", "interrupted/m7", "t4"), state.transcript.map { it.key })
    }

    @Test
    fun anIdleSessionCancelsToolsThatNeverGotAResult() {
        val state = initialState(
            load(
                """
                {"session":{"messages":[{"id":"m1","role":"assistant","content":[{"type":"tool_use","id":"t1","name":"Execute","input":{"command":"sleep 100"}}]}]},
                 "settings":{"modelId":"glm-5.3-flash","reasoningEffort":"high"},"workingState":"idle"}
                """.trimIndent(),
            ),
        )
        assertEquals(listOf(ToolRun("t1", "Execute", "Execute", "sleep 100", ToolStatus.Cancelled, null, "m1")), state.items)
        assertEquals(false, state.working)
        assertEquals(null, state.title)
    }

    @Test
    fun onlyTheFinalBlockOfTheLastAssistantMessageInProgressKeepsStreaming() {
        val messages = """[
            {"id":"a0","role":"assistant","content":[{"type":"text","text":"Old "}]},
            {"id":"u1","role":"user","content":[{"type":"text","text":"Next"}]},
            {"id":"a1","role":"assistant","content":[{"type":"thinking","thinking":"Hmm "},{"type":"text","text":"Hel "}]}]"""
        fun state(working: String, body: String = messages) = initialState(
            load("""{"session":{"messages":$body},"settings":{"modelId":"glm-5.3-flash","reasoningEffort":"high"},"workingState":"$working"}"""),
        )

        assertEquals(
            listOf(
                AssistantText("a0/0", "a0", "Old", streaming = false),
                UserMessage("u1", "Next"),
                Thinking("a1/0", "a1", "Hmm", streaming = false),
                AssistantText("a1/1", "a1", "Hel ", streaming = true),
            ),
            state("streaming_assistant_message").items,
        )
        assertEquals(
            listOf(
                AssistantText("a0/0", "a0", "Old", streaming = false),
                UserMessage("u1", "Next"),
                Thinking("a1/0", "a1", "Hmm", streaming = false),
                AssistantText("a1/1", "a1", "Hel", streaming = false),
            ),
            state("idle").items,
        )

        val thinkingThenTool = """[
            {"id":"a1","role":"assistant","content":[
              {"type":"thinking","thinking":"Planning "},
              {"type":"tool_use","id":"t1","name":"Execute","input":{"command":"ls"}}
            ]}]"""
        assertEquals(
            listOf(
                Thinking("a1/0", "a1", "Planning", streaming = false),
                ToolRun("t1", "Execute", "Execute", "ls", ToolStatus.Running, null, "a1"),
            ),
            state("executing_tool", thinkingThenTool).items,
        )

        val thinkingOnly = """[{"id":"a1","role":"assistant","content":[{"type":"thinking","thinking":"Still "}]}]"""
        assertEquals(
            listOf(Thinking("a1/0", "a1", "Still ", streaming = true)),
            state("thinking", thinkingOnly).items,
        )
    }

    @Test
    fun registryHeadersFollowDesktop() {
        fun header(name: String, input: String) = toolDisplay(name).let { it.title to it.header(FrameCodec.json.parseToJsonElement(input) as JsonObject) }

        assertEquals("Execute" to "ls -la", header("Execute", """{"command":"/bin/bash -lc \"ls -la\""}"""))
        assertEquals("Read" to "/a/b.kt", header("Read", """{"file_path":"/a/b.kt"}"""))
        assertEquals("Grepped for" to "\"TODO\" in src, glob: *.kt", header("Grep", """{"pattern":"TODO","path":"src","glob_pattern":"*.kt"}"""))
        assertEquals("Searched files for" to "*.kt, *.kts in app", header("Glob", """{"patterns":["*.kt","*.kts"],"folder":"app"}"""))
        assertEquals("Listed content of" to "/work", header("LS", """{"directory_path":"/work"}"""))
        assertEquals("Searched the web for" to "\"compose lazy list\"", header("WebSearch", """{"query":"compose lazy list"}"""))
        assertEquals(
            "Plan" to "Updated: 3 total (1 pending, 1 in progress, 1 completed)",
            header("TodoWrite", """{"todos":[{"content":"a","status":"pending"},{"content":"b","status":"in_progress"},{"content":"c","status":"completed"}]}"""),
        )
        assertEquals("Multi Edit" to "/a.kt", header("MultiEdit", """{"file_path":"/a.kt"}"""))
        assertEquals("SomethingNew" to "", header("SomethingNew", """{"x":1}"""))
    }

    private fun user(text: String, visibility: String?) = FrameCodec.json.parseToJsonElement(
        buildString {
            append("""{"id":"u1","role":"user",""")
            if (visibility != null) append(""""visibility":"$visibility",""")
            append(""""content":[{"type":"text","text":${FrameCodec.json.encodeToString(String.serializer(), text)}}]}""")
        },
    ) as JsonObject

    private fun userBlocks(vararg texts: String, visibility: String? = null, id: String = "u1") = FrameCodec.json.parseToJsonElement(
        buildString {
            append("""{"id":"$id","role":"user",""")
            if (visibility != null) append(""""visibility":"$visibility",""")
            append(""""content":[""")
            append(texts.joinToString(",") { """{"type":"text","text":${FrameCodec.json.encodeToString(String.serializer(), it)}}""" })
            append("]}")
        },
    ) as JsonObject

    private fun shown(vararg texts: String) = transcriptOf(listOf(userBlocks(*texts)))

    @Test
    fun aReminderAtTheStartIsHidden() {
        assertEquals(
            listOf(UserMessage("u1", "Fix the parser")),
            shown("<system-reminder>Current date: 2026-10-16.</system-reminder>\nFix the parser"),
        )
    }

    @Test
    fun aReminderInTheMiddleIsHidden() {
        assertEquals(listOf(UserMessage("u1", "Fix the parser")), shown("Fix <system-reminder>\nnote\n</system-reminder>the parser"))
    }

    @Test
    fun twoTagsInOneBlockAreBothHidden() {
        assertEquals(
            listOf(UserMessage("u1", "Hi there")),
            shown("<system-reminder>a</system-reminder>Hi<system-notification>b</system-notification> there<system-reminder>c</system-reminder>"),
        )
    }

    @Test
    fun anUnclosedTagStaysVisible() {
        assertEquals(listOf(UserMessage("u1", "<system-reminder> stays visible")), shown("<system-reminder> stays visible"))
        assertEquals(listOf(UserMessage("u1", "Hi </system-reminder> there")), shown("Hi </system-reminder> there"))
    }

    @Test
    fun aNestedOpenerIsCutFromTheInnermostOneAsOnDesktop() {
        assertEquals(listOf(UserMessage("u1", "<system-reminder>a c")), shown("<system-reminder>a<system-reminder>b</system-reminder> c"))
    }

    @Test
    fun aGreetCommandShowsOnlyItsRunningRow() {
        // As droid 0.243 stores `/greet Bob`: the expanded prompt, then the user-only status.
        val messages = listOf(
            userBlocks("<system-notification>\nSay hi to Bob in one word.\n\n</system-notification>", id = "n1"),
            userBlocks("/greet is running", visibility = "user_only", id = "r1"),
        )
        val items = transcriptOf(messages)
        assertEquals(listOf("r1"), items.map { it.key })
        assertEquals(emptyList<UserMessage>(), items.filterIsInstance<UserMessage>())
    }

    @Test
    fun keepIteratingOnASpecIsNeitherAFailureNorAUserMessage() {
        // As the daemon stores Keep iterating, measured by CliNoticesLiveTest lane 1: an error result, then a user-only note.
        val messages = listOf(
            json("""{"id":"a1","role":"assistant","content":[{"type":"tool_use","id":"t1","name":"ExitSpecMode","input":{"plan":"- one\n- two"}}]}"""),
            json("""{"id":"r1","role":"tool","visibility":"both","content":[{"type":"tool_result","toolUseId":"t1","isError":true,"content":"Error: $KEPT_ITERATING"}]}"""),
            json("""{"id":"n1","role":"user","visibility":"user_only","content":[{"type":"text","text":"$KEPT_ITERATING"}]}"""),
        )
        val items = transcriptOf(messages)
        val run = items.filterIsInstance<ToolRun>().single()
        assertTrue("keeping on iterating reads as a failure", run.status != ToolStatus.Error)
        assertEquals(listOf("t1", "n1"), items.map { it.key })
        assertEquals(emptyList<UserMessage>(), items.filterIsInstance<UserMessage>())
    }

    @Test
    fun aStreamedKeepIteratingResultIsNotAFailure() {
        val running = transcriptOf(
            listOf(json("""{"id":"a1","role":"assistant","content":[{"type":"tool_use","id":"t1","name":"ExitSpecMode","input":{}}]}""")),
            inProgress = true,
        )
        val state = reduce(
            SessionState(items = running),
            SessionEvent.ToolResult("s1", "r1", "t1", JsonPrimitive("Error: $KEPT_ITERATING"), isError = true),
        )
        val run = state.items.filterIsInstance<ToolRun>().single()
        assertTrue("keeping on iterating reads as a failure", run.status != ToolStatus.Error && run.status != ToolStatus.Running)
    }

    @Test
    fun aRealExitSpecModeErrorStillFails() {
        val messages = listOf(
            json("""{"id":"a1","role":"assistant","content":[{"type":"tool_use","id":"t1","name":"ExitSpecMode","input":{}}]}"""),
            json("""{"id":"r1","role":"tool","content":[{"type":"tool_result","toolUseId":"t1","isError":true,"content":"Error: plan is required"}]}"""),
        )
        assertEquals(ToolStatus.Error, transcriptOf(messages).filterIsInstance<ToolRun>().single().status)
    }

    @Test
    fun theLegacyModelNoticeIsNotAUserMessage() {
        val notice = "gpt-6-sol is a legacy model, so this session uses gpt-6.1-sol (reasoning level: High) instead. " +
            "To keep using gpt-6-sol, select it in the model picker and choose \\\"Keep using legacy\\\", or add it to legacyModelOverrides in settings.json."
        // The CLI writes it as a user-only system message (droid 0.244 bundle), and the QA phone drew a user-only user message.
        for (role in listOf("user", "system")) {
            val items = transcriptOf(listOf(json("""{"id":"n1","role":"$role","visibility":"user_only","content":[{"type":"text","text":"$notice"}]}""")))
            assertEquals(role, listOf(TranscriptItem.Notice("n1", notice.replace("\\\"", "\""))), items)
        }
    }

    @Test
    fun aUserOnlyMessageWithAnAttachmentKeepsItsAttachment() {
        val message = """{"id":"u1","role":"user","visibility":"user_only","content":[{"type":"text","text":"See this"},""" +
            """{"type":"image","source":{"type":"base64","data":"aGk=","mediaType":"image/png"}}]}"""
        assertEquals(listOf(UserMessage("u1", "See this", images = listOf(MessageImage("aGk=", "image/png")))), transcriptOf(listOf(json(message))))
    }

    private fun json(text: String) = FrameCodec.json.parseToJsonElement(text) as JsonObject

    @Test
    fun anImagePathReminderBlockIsDroppedAndThePhotoAndTextStay() {
        val message = FrameCodec.json.parseToJsonElement(
            """{"id":"u1","role":"user","content":[
              {"type":"image","source":{"type":"base64","mediaType":"image/png","data":"iVBO"}},
              {"type":"text","text":"<system-reminder>Attached image local file paths:\n- Image 1: /home/me/.factory/temp/images/a.png\n</system-reminder>"},
              {"type":"text","text":"What is in this picture?"}]}""",
        ) as JsonObject
        assertEquals(
            listOf(UserMessage("u1", "What is in this picture?", images = listOf(MessageImage("iVBO", "image/png")))),
            transcriptOf(listOf(message)),
        )
    }

    @Test
    fun everyTagInDesktopsTableIsHidden() {
        listOf(
            "system-reminder", "system-notification", "remote-delegation-instructions",
            "user-delegation-instructions", "slack-thread", "slack-image-manifest",
        ).forEach { tag ->
            assertEquals(tag, listOf(UserMessage("u1", "Hi")), shown("<$tag>\nhidden\n</$tag>Hi"))
        }
        assertEquals(listOf(UserMessage("u1", "<factory-other>kept</factory-other> Hi")), shown("<factory-other>kept</factory-other> Hi"))
    }

    @Test
    fun aQueuedMessageHidesItsTagsToo() {
        val result = load(
            """{"session":{"messages":[]},"settings":{"modelId":"glm-5.3-flash","reasoningEffort":"high"},"workingState":"streaming_assistant_message",
               "queuedMessages":[{"id":"q1","content":[{"type":"text","text":"<system-reminder>x</system-reminder>"},{"type":"text","text":"Then lint"}]}]}""",
        )
        assertEquals(listOf(QueuedMessage("q1", "Then lint")), initialState(result).queued)
    }

    @Test
    fun aQueuedPhotoKeepsItsThumbnail() {
        val result = load(
            """{"session":{"messages":[]},"settings":{"modelId":"glm-5.3-flash","reasoningEffort":"high"},"workingState":"streaming_assistant_message",
               "queuedMessages":[{"id":"q1","content":[{"type":"image","source":{"type":"base64","data":"/9j/4AAQ","mediaType":"image/jpeg"}},{"type":"document","source":{"type":"text","mediaType":"text/plain","data":"hi","name":"n.txt"}}]}]}""",
        )
        assertEquals(
            listOf(QueuedMessage("q1", "", listOf(MessageImage("/9j/4AAQ", "image/jpeg")), listOf(MessageFile("n.txt", "text/plain")))),
            initialState(result).queued,
        )
    }

    @Test
    fun aDocumentBlockWithNoSourceShowsNothing() {
        val message = FrameCodec.json.parseToJsonElement("""{"id":"u1","role":"user","content":[{"type":"document"}]}""") as JsonObject
        assertEquals(emptyList<TranscriptItem>(), messageItems(message, "u1"))
    }

    @Test
    fun aDocumentBlockWithAnEmptySourceShowsNothing() {
        val message = FrameCodec.json.parseToJsonElement(
            """{"id":"u1","role":"user","content":[{"type":"document","source":{}},{"type":"document","source":{"type":"text"}}]}""",
        ) as JsonObject
        assertEquals(emptyList<TranscriptItem>(), messageItems(message, "u1"))
    }

    @Test
    fun aDocumentBlockWithANameButNoDataShowsNothing() {
        val message = FrameCodec.json.parseToJsonElement("""{"id":"u1","role":"user","content":[{"type":"document","source":{"name":"a.pdf"}}]}""") as JsonObject
        assertEquals(emptyList<TranscriptItem>(), messageItems(message, "u1"))
    }

    @Test
    fun anEmptyTextFileStaysAfterItsEcho() {
        val message = FrameCodec.json.parseToJsonElement(
            """{"id":"u1","role":"user","content":[{"type":"document","source":{"type":"text","mediaType":"text/plain","data":"","name":"notes.txt"}}]}""",
        ) as JsonObject
        assertEquals(listOf(UserMessage("u1", "", files = listOf(MessageFile("notes.txt", "text/plain")))), messageItems(message, "u1"))
    }

    @Test
    fun anImageBlockWithEmptyDataShowsNothing() {
        val message = FrameCodec.json.parseToJsonElement("""{"id":"u1","role":"user","content":[{"type":"image","source":{"type":"base64","data":"","mediaType":"image/jpeg"}}]}""") as JsonObject
        assertEquals(emptyList<TranscriptItem>(), messageItems(message, "u1"))
    }

    @Test
    fun anImageBlockWithNoSourceOrNoDataShowsNothingAndOneWithNoTypeIsAJpeg() {
        fun items(content: String) = messageItems(FrameCodec.json.parseToJsonElement("""{"id":"u1","role":"user","content":[$content]}""") as JsonObject, "u1")
        assertEquals(emptyList<TranscriptItem>(), items("""{"type":"image"}"""))
        assertEquals(emptyList<TranscriptItem>(), items("""{"type":"image","source":{"type":"base64","mediaType":"image/png"}}"""))
        assertEquals(
            listOf(UserMessage("u1", "", images = listOf(MessageImage("AAAA", "image/jpeg")))),
            items("""{"type":"image","source":{"type":"base64","data":"AAAA"}}"""),
        )
    }

    @Test
    fun onlyAUserOnlyMarkerBecomesAGitActionRow() {
        val marker = "<factory-git-action>\ncommit\n</factory-git-action>"
        assertEquals(emptyList<TranscriptItem>(), transcriptOf(listOf(user(marker, "llm_only"))))
        assertEquals(listOf(UserMessage("u1", marker)), transcriptOf(listOf(user(marker, null))))
        val surrounded = "hello\n$marker"
        assertEquals(emptyList<UserMessage>(), transcriptOf(listOf(user(surrounded, "user_only"))).filterIsInstance<UserMessage>())
        val view = "<factory-git-action>\nview-pull-request\n</factory-git-action>"
        assertEquals(emptyList<UserMessage>(), transcriptOf(listOf(user(view, "user_only"))).filterIsInstance<UserMessage>())
        assertEquals(listOf(TranscriptItem.GitActionRow("u1", GitAction.Commit)), transcriptOf(listOf(user("  $marker\n", "user_only"))))
    }

    @Test
    fun aGitActionMarkerBecomesAGitActionRowThatSpinsWhileItsTurnRuns() {
        val marker = FrameCodec.json.parseToJsonElement(
            """{"id":"g1","role":"user","visibility":"user_only","content":[{"type":"text","text":"<factory-git-action>\ncommit-and-push\n</factory-git-action>"}]}""",
        ) as JsonObject
        val items = transcriptOf(listOf(marker))
        assertEquals(listOf(TranscriptItem.GitActionRow("g1", GitAction.CommitAndPush)), items)
        assertEquals(TranscriptItem.GitActionRow("g1", GitAction.CommitAndPush, running = true), markRunningGitAction(items, working = true).single())
        val later = items + UserMessage("u2", "Thanks")
        assertEquals(later, markRunningGitAction(later, working = true))
    }

    @Test
    fun aStoredMessageWithAPhotoAndTwoFilesKeepsThemAndHidesTheDaemonsPathNote() {
        // The shape droid 0.244 stored for the attachment probe, with the data cut short.
        val message = FrameCodec.json.parseToJsonElement(
            """
            {"id":"u1","role":"user","content":[
              {"type":"image","source":{"type":"base64","data":"/9j/4AAQ","mediaType":"image/jpeg"}},
              {"type":"document","source":{"type":"base64","mediaType":"application/pdf","data":"JVBERi0x","name":"probe.pdf","path":"/home/u/.factory/sessions/s/attachments/1.pdf"}},
              {"type":"document","source":{"type":"text","mediaType":"text/plain","data":"hello from a text file","name":"notes.txt"}},
              {"type":"document","source":{"type":"text","mediaType":"text/plain","data":"no name"}},
              {"type":"text","text":"<system-reminder>Attached image local file paths:\n- Image 1: /tmp/1.jpeg</system-reminder>"},
              {"type":"text","text":"Name the colors"}]}
            """.trimIndent(),
        ) as JsonObject
        assertEquals(
            listOf(
                UserMessage(
                    "u1",
                    "Name the colors",
                    images = listOf(MessageImage("/9j/4AAQ", "image/jpeg")),
                    files = listOf(MessageFile("probe.pdf", "application/pdf"), MessageFile("notes.txt", "text/plain"), MessageFile(null, "text/plain")),
                ),
            ),
            messageItems(message, "#0"),
        )
    }

    @Test
    fun aMessageOfOnlyAPhotoIsStillShown() {
        val message = FrameCodec.json.parseToJsonElement(
            """{"id":"u2","role":"user","content":[{"type":"image","source":{"type":"base64","data":"/9j/","mediaType":"image/png"}}]}""",
        ) as JsonObject
        assertEquals(listOf(UserMessage("u2", "", images = listOf(MessageImage("/9j/", "image/png")))), messageItems(message, "#0"))
    }

    @Test
    fun reducerCapturesThinkingStartAndFreezesElapsedDurationOnStop() {
        var state = reduce(SessionState(), SessionEvent.ThinkingTextDelta("s1", "a1", 0, "Checking"), nowMs = 10_000L)
        state = reduce(state, SessionEvent.ThinkingTextDelta("s1", "a1", 0, " files"), nowMs = 12_000L)
        val live = state.items.single() as Thinking
        assertEquals(10_000L, live.startedAtMs)
        assertEquals(true, live.streaming)
        assertEquals(null, live.durationMs)

        val stopped = reduce(state, SessionEvent.AgentTurnCompleted("s1", "cancelled"), nowMs = 14_200L)
        val frozen = stopped.items.filterIsInstance<Thinking>().single()
        assertEquals(false, frozen.streaming)
        assertEquals(4_200L, frozen.durationMs)
        assertEquals(null, frozen.startedAtMs)

        val afterMessage = reduce(
            stopped,
            SessionEvent.CreateMessage("s1", json("""{"id":"a1","role":"assistant","content":[{"type":"thinking","thinking":"Checking files"}]}""")),
            nowMs = 30_000L,
        )
        val preserved = afterMessage.items.filterIsInstance<Thinking>().single()
        assertEquals(4_200L, preserved.durationMs)
        assertEquals(null, preserved.startedAtMs)
    }

    @Test
    fun thinkingUnderOneSecondLeavesDurationNullAndDaemonDurationWins() {
        val shortStart = reduce(SessionState(), SessionEvent.ThinkingTextDelta("s1", "a1", 0, "Quick"), nowMs = 10_000L)
        val shortEnd = reduce(shortStart, SessionEvent.ThinkingTextComplete("s1", "a1", 0, durationMs = null), nowMs = 10_400L)
        val shortItem = shortEnd.items.single() as Thinking
        assertEquals(false, shortItem.streaming)
        assertEquals(null, shortItem.durationMs)
        assertEquals(null, shortItem.startedAtMs)

        val daemonStart = reduce(SessionState(), SessionEvent.ThinkingTextDelta("s1", "a2", 0, "Reported"), nowMs = 10_000L)
        val daemonEnd = reduce(daemonStart, SessionEvent.ThinkingTextComplete("s1", "a2", 0, durationMs = 750L), nowMs = 15_000L)
        val daemonItem = daemonEnd.items.single() as Thinking
        assertEquals(750L, daemonItem.durationMs)
        assertEquals(null, daemonItem.startedAtMs)
    }

    @Test
    fun mergeThinkingTimingDropsOutageStartDoesNotRestartCompletedAndKeepsKnownDuration() {
        val priorStreaming = listOf(Thinking("a1/0", "a1", "Working", streaming = true, startedAtMs = 10_000L))
        val reloadedStillStreaming = listOf(Thinking("a1/0", "a1", "Working more", streaming = true, startedAtMs = 13_000L))
        val kept = mergeThinkingTiming(priorStreaming, reloadedStillStreaming).single() as Thinking
        assertEquals(true, kept.streaming)
        assertEquals(null, kept.startedAtMs)
        assertEquals(null, kept.durationMs)

        val reloadedSettledUnknown = listOf(Thinking("a1/0", "a1", "Working more", streaming = false, durationMs = null))
        val settledUnknown = mergeThinkingTiming(priorStreaming, reloadedSettledUnknown).single() as Thinking
        assertEquals(false, settledUnknown.streaming)
        assertEquals(null, settledUnknown.durationMs)
        assertEquals(null, settledUnknown.startedAtMs)

        val reloadedSettledAuthoritative = listOf(Thinking("a1/0", "a1", "Working more", streaming = false, durationMs = 2_400L))
        val settledAuthoritative = mergeThinkingTiming(priorStreaming, reloadedSettledAuthoritative).single() as Thinking
        assertEquals(false, settledAuthoritative.streaming)
        assertEquals(2_400L, settledAuthoritative.durationMs)
        assertEquals(null, settledAuthoritative.startedAtMs)

        val priorCompleted = listOf(Thinking("a2/0", "a2", "Done", streaming = false, durationMs = 3_500L, startedAtMs = null))
        val reloadedAsStreaming = listOf(Thinking("a2/0", "a2", "Done", streaming = true, durationMs = null, startedAtMs = 20_000L))
        val stayedCompleted = mergeThinkingTiming(priorCompleted, reloadedAsStreaming).single() as Thinking
        assertEquals(false, stayedCompleted.streaming)
        assertEquals(3_500L, stayedCompleted.durationMs)
        assertEquals(null, stayedCompleted.startedAtMs)

        val priorCompletedNoDuration = listOf(Thinking("a3/0", "a3", "Quick", streaming = false, durationMs = null, startedAtMs = null))
        val reloadedShortAsStreaming = listOf(Thinking("a3/0", "a3", "Quick", streaming = true, durationMs = null, startedAtMs = 20_000L))
        val stayedCompletedNoDuration = mergeThinkingTiming(priorCompletedNoDuration, reloadedShortAsStreaming).single() as Thinking
        assertEquals(false, stayedCompletedNoDuration.streaming)
        assertEquals(null, stayedCompletedNoDuration.durationMs)
        assertEquals(null, stayedCompletedNoDuration.startedAtMs)
    }
}
