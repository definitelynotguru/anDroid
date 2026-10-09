package dev.parthd.android.sessions

import dev.parthd.protocol.FrameCodec
import dev.parthd.protocol.GetSessionMessagesResult
import dev.parthd.protocol.ListAvailableSessionsResult
import dev.parthd.protocol.ListOpenedSessionsResult
import org.junit.Assert.assertEquals
import org.junit.Test

private const val BOX = "machine-box"
private const val LAPTOP = "machine-laptop"

/** Shaped like a measured `daemon.list_available_sessions` page: workingState null, children tagged subagent. */
private val availablePage = FrameCodec.json.decodeFromString(
    ListAvailableSessionsResult.serializer(),
    """
    {"sessions":[
      {"sessionId":"s-alpha-1","updatedAt":1700000900,"createdAt":1700000000,"title":"Fix the widget","cwd":"/home/dev/alpha","repoRoot":null,"messagesCount":12,"workingState":null,"tags":[]},
      {"sessionId":"s-alpha-child","updatedAt":1700000950,"title":"Explore","cwd":"/home/dev/alpha","callingSessionId":"s-alpha-1","tags":[{"name":"subagent"}]},
      {"sessionId":"s-beta-1","updatedAt":1700000500,"title":"","cwd":"/home/dev/beta/","repoRoot":"/home/dev"},
      {"sessionId":"s-alpha-2","updatedAt":1700000100,"title":"Old idea","cwd":"/home/dev/alpha"},
      {"sessionId":"s-archived","updatedAt":1700000990,"title":"Gone","cwd":"/home/dev/alpha","archivedAt":"2023-11-14T22:00:00Z"},
      {"sessionId":"s-nowhere","updatedAt":1700000300,"title":"Scratch","cwd":null},
      {"sessionId":"s-blank","updatedAt":1700000200,"title":"Blank dir","cwd":"  "}
    ],"hasMore":false,"nextCursor":null}
    """.trimIndent(),
).sessions

/** Shaped like a measured `daemon.list_opened_sessions` result. */
private val openedList = FrameCodec.json.decodeFromString(
    ListOpenedSessionsResult.serializer(),
    """
    {"sessions":[
      {"sessionId":"s-beta-1","updatedAt":1700001000,"workingState":"executing_tool","title":"Beta work","cwd":"/home/dev/beta/","pendingPermissionRequestCount":0,"pendingAskUserRequestCount":0},
      {"sessionId":"s-alpha-2","updatedAt":1700000100,"workingState":"waiting_for_tool_confirmation","title":null,"cwd":"/home/dev/alpha","pendingPermissionRequestCount":1,"pendingAskUserRequestCount":0},
      {"sessionId":"s-new","updatedAt":1700001100,"workingState":"thinking","title":"Just started","cwd":"/srv/gamma"},
      {"sessionId":"s-new-child","updatedAt":1700001200,"workingState":"streaming_assistant_message","cwd":"/srv/gamma","callingSessionId":"s-new"}
    ]}
    """.trimIndent(),
).sessions

class SessionsTest {
    @Test
    fun statusComesFromTheWorkingStateAndPendingRequests() {
        val cases = listOf(
            Triple(null, 0, 0) to SessionStatus.Idle,
            Triple("idle", 0, 0) to SessionStatus.Idle,
            Triple("thinking", 0, 0) to SessionStatus.Working,
            Triple("streaming_assistant_message", 0, 0) to SessionStatus.Working,
            Triple("executing_tool", 0, 0) to SessionStatus.Working,
            Triple("waiting_for_tool_confirmation", 0, 0) to SessionStatus.WaitingForYou,
            Triple("waiting_for_user_answer", 0, 0) to SessionStatus.WaitingForYou,
            Triple("idle", 1, 0) to SessionStatus.WaitingForYou,
            Triple(null, 0, 2) to SessionStatus.WaitingForYou,
        )
        assertEquals(cases.map { it.second }, cases.map { (input, _) -> sessionStatus(input.first, input.second, input.third) })
    }

    @Test
    fun mergingDropsChildrenAndArchivedAndLetsOpenedSessionsWin() {
        assertEquals(
            listOf(
                SessionSummary("s-alpha-1", BOX, "Fix the widget", SessionStatus.Idle, "/home/dev/alpha", 1700000900),
                SessionSummary("s-beta-1", BOX, "Beta work", SessionStatus.Working, "/home/dev/beta/", 1700001000),
                SessionSummary("s-alpha-2", BOX, "Old idea", SessionStatus.WaitingForYou, "/home/dev/alpha", 1700000100),
                SessionSummary("s-nowhere", BOX, "Scratch", SessionStatus.Idle, null, 1700000300),
                SessionSummary("s-blank", BOX, "Blank dir", SessionStatus.Idle, "  ", 1700000200),
                SessionSummary("s-new", BOX, "Just started", SessionStatus.Working, "/srv/gamma", 1700001100),
            ),
            mergeSessions(BOX, availablePage, openedList),
        )
    }

    @Test
    fun aBlankTitleBecomesUntitled() {
        val merged = mergeSessions(BOX, availablePage, emptyList())
        assertEquals("Untitled", merged.single { it.id == "s-beta-1" }.title)
        assertEquals(SessionStatus.Idle, merged.single { it.id == "s-beta-1" }.status)
    }

    @Test
    fun oneMachineGroupsByFolderNewestFirstWithoutMachineNames() {
        val groups = groupProjects(mergeSessions(BOX, availablePage, openedList), mapOf(BOX to "box"))

        assertEquals(
            listOf(
                Triple("gamma", "/srv/gamma", listOf("s-new")),
                Triple("beta", "/home/dev/beta/", listOf("s-beta-1")),
                Triple("alpha", "/home/dev/alpha", listOf("s-alpha-1", "s-alpha-2")),
                // Null and blank folders share the one no-folder group.
                Triple(null, null, listOf("s-nowhere", "s-blank")),
            ),
            groups.map { Triple(it.name, it.cwd, it.sessions.map { s -> s.id }) },
        )
        assertEquals(listOf<String?>(null, null, null, null), groups.map { it.machineName })
        assertEquals(listOf(BOX, BOX, BOX, BOX), groups.map { it.machineId })
    }

    /** With two machines every group is labelled, since there is no default machine on the phone. */
    @Test
    fun twoMachinesKeepSameNamedFoldersApartAndNameTheMachine() {
        val box = listOf(SessionSummary("b1", BOX, "On box", SessionStatus.Idle, "/work/app", 1700000500))
        val laptop = listOf(
            SessionSummary("l1", LAPTOP, "On laptop", SessionStatus.Working, "/work/app", 1700000800),
            SessionSummary("l2", LAPTOP, "Laptop older", SessionStatus.Idle, "/work/app", 1700000400),
        )

        val groups = groupProjects(box + laptop, mapOf(BOX to "box", LAPTOP to "laptop"))

        assertEquals(
            listOf(
                ProjectGroup(LAPTOP, "laptop", "/work/app", "app", listOf(laptop[0], laptop[1])),
                ProjectGroup(BOX, "box", "/work/app", "app", box),
            ),
            groups,
        )
        assertEquals(listOf("$LAPTOP|/work/app", "$BOX|/work/app"), groups.map { it.key })
    }

    @Test
    fun relativeAgesUseDesktopsShortUnits() {
        val now = 1_700_000_000L
        val cases = linkedMapOf(
            0L to "now",
            59L to "now",
            60L to "1m",
            6 * 60L + 59 to "6m",
            3_599L to "59m",
            3_600L to "1h",
            23 * 3_600L to "23h",
            86_400L to "1d",
            3 * 86_400L to "3d",
            6 * 86_400L + 86_399 to "6d",
            604_800L to "1w",
            5 * 604_800L to "5w",
            // A clock a little behind the machine's still reads as now.
            -30L to "now",
        )
        assertEquals(cases.values.toList(), cases.keys.map { relativeAge(now, now - it) })
    }

    @Test
    fun historyKeepsWhatAPersonSaidAndNamesToolsOldestFirst() {
        // Newest first, as `daemon.get_session_messages` returns it.
        val page = FrameCodec.json.decodeFromString(
            GetSessionMessagesResult.serializer(),
            """
            {"messages":[
              {"id":"m5","seq":5,"role":"assistant","createdAt":1700000005000,"content":[{"type":"thinking","thinking":"hmm"},{"type":"text","text":"Done. "},{"type":"tool_use","id":"t2","name":"Execute","input":{}}]},
              {"id":"m4","seq":4,"role":"tool","createdAt":1700000004000,"content":[{"type":"tool_result","tool_use_id":"t1","content":"ok"}]},
              {"id":"m3","seq":3,"role":"assistant","createdAt":1700000003000,"content":[{"type":"tool_use","id":"t1","name":"Read","input":{}}]},
              {"id":"m2","seq":2,"role":"user","visibility":"llm_only","createdAt":1700000002000,"content":[{"type":"text","text":"system reminder"}]},
              {"id":"m1","seq":1,"role":"user","createdAt":1700000001000,"content":[{"type":"image","source":{}},{"type":"text","text":"Look at this"},{"type":"text","text":"and fix it"}]}
            ],"hasMore":true,"nextCursor":"m1"}
            """.trimIndent(),
        )

        assertEquals(
            listOf(
                HistoryItem.UserText("m1", "Look at this\n\nand fix it"),
                HistoryItem.ToolUse("m3/0", "Read"),
                HistoryItem.AssistantText("m5/1", "Done."),
                HistoryItem.ToolUse("m5/2", "Execute"),
            ),
            historyItems(page.messages),
        )
    }
}
