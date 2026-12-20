package dev.parthd.protocol

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeNotNull
import org.junit.Before
import org.junit.Test
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Runs against `droid daemon --port 47125`. Needs `-Pdaemon=ws://127.0.0.1:47125` and the
 * FACTORY_API_KEY environment variable; skipped otherwise. With `-Precord=true` every frame lands
 * in `src/test/resources/frames/live-session.jsonl`.
 */
class LiveDaemonTest {
    private val url = System.getProperty("daemon")
    private val apiKey = System.getenv("FACTORY_API_KEY")

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var repo: Path
    private lateinit var connection: DaemonConnection
    private val events = ConcurrentLinkedQueue<SessionEvent>()

    private val handlers = object : ServerRequestHandlers {
        override suspend fun onPermission(request: PermissionRequest) = PermissionAnswer(selectedOption = "proceed_once")

        override suspend fun onAskUser(request: AskUserRequest) = AskUserAnswer(
            answers = request.questions.map { AskUserAnswer.Answer(it.index, it.question, it.options.first()) },
        )
    }

    @Before
    fun setUp() {
        assumeNotNull("no -Pdaemon=<url>", url)
        assumeNotNull("no FACTORY_API_KEY", apiKey)

        repo = Files.createTempDirectory("android-live-test")
        git("init", "-b", "main")
        git("config", "user.email", "test@android.dev")
        git("config", "user.name", "anDroid test")
        Files.writeString(repo.resolve("seed.txt"), "hello from seed\n")
        git("add", ".")
        git("commit", "-m", "seed")

        val recorder = FrameRecorder("live-session", listOf(apiKey!!))
        connection = DaemonConnection(
            endpoint = Endpoint.Direct(url!!),
            credential = DaemonCredential.ApiKey(apiKey),
            client = OkHttpClient(),
            handlers = handlers,
            scope = scope,
            trace = recorder,
        )
        scope.launch { connection.events.collect { events.add(it) } }
        connection.connect()
    }

    @After
    fun tearDown() {
        if (::connection.isInitialized) connection.close()
        scope.cancel()
        if (::repo.isInitialized) repo.toFile().deleteRecursively()
    }

    private fun git(vararg args: String) {
        val process = ProcessBuilder("git", *args).directory(repo.toFile()).redirectErrorStream(true).start()
        val output = process.inputStream.readBytes().decodeToString()
        check(process.waitFor() == 0) { "git ${args.joinToString(" ")} failed: $output" }
    }

    private var consumed = 0

    // Consumptive: a matcher never sees events an earlier awaitEvent already returned past.
    private suspend fun awaitEvent(timeout: Duration, describe: String, matches: (SessionEvent) -> Boolean): SessionEvent {
        val deadline = System.nanoTime() + timeout.inWholeNanoseconds
        while (System.nanoTime() < deadline) {
            val snapshot = events.toList()
            for (i in consumed until snapshot.size) {
                if (matches(snapshot[i])) {
                    consumed = i + 1
                    return snapshot[i]
                }
            }
            delay(50)
        }
        throw AssertionError("no event matching $describe within $timeout; saw ${events.map { it::class.simpleName }}")
    }

    private suspend fun awaitTurnCompleted(timeout: Duration = 90.seconds): SessionEvent.AgentTurnCompleted =
        awaitEvent(timeout, "agent_turn_completed") { it is SessionEvent.AgentTurnCompleted } as SessionEvent.AgentTurnCompleted

    @Test
    fun fullSessionLifecycle() = runBlocking {
        val ready = withTimeout(20.seconds) {
            connection.state.first { it is ConnectionState.Ready } as ConnectionState.Ready
        }
        assertTrue(ready.userId.isNotEmpty())
        assertTrue(ready.orgId.isNotEmpty())
        assertEquals("0.235.0", connection.connectionStatus.first { it != null }?.droidCLIVersion)

        val defaults = connection.call(DaemonMethods.GetDefaultSettings, NoParams)
        assertEquals("glm-5.3-flash", defaults.modelId)

        val sessionId = UUID.randomUUID().toString()
        val initialized = connection.call(
            DaemonMethods.InitializeSession,
            InitializeSessionParams(cwd = repo.toString(), token = apiKey!!, sessionId = sessionId, autonomyLevel = "off", modelId = "glm-5.3-flash"),
        )
        assertEquals(sessionId, initialized.sessionId)
        assertEquals("glm-5.3-flash", initialized.settings.modelId)

        val opened = connection.call(DaemonMethods.ListOpenedSessions, ListOpenedSessionsParams())
        assertEquals(sessionId, opened.sessions.single { it.sessionId == sessionId }.sessionId)

        // Turn 1: a shell command under autonomy "off" must raise a permission request.
        connection.call(
            DaemonMethods.AddUserMessage,
            AddUserMessageParams(sessionId = sessionId, text = "Run the shell command `echo anDroid-live-ok` and nothing else.", messageId = UUID.randomUUID().toString()),
        )
        val permission = awaitEvent(90.seconds, "permission request") { it is PermissionRequest } as PermissionRequest
        assertEquals(sessionId, permission.sessionId)
        assertEquals("exec", permission.toolUses.single().confirmationType)
        assertEquals("Execute", permission.toolUses.single().toolUse.name)
        assertTrue(permission.options.any { it.label?.value == "Yes, allow" && it.value.value == "proceed_once" })

        val resolved = awaitEvent(90.seconds, "permission_resolved") { it is SessionEvent.PermissionResolved } as SessionEvent.PermissionResolved
        assertEquals("proceed_once", resolved.selectedOption)
        awaitEvent(30.seconds, "assistant_text_delta") { it is SessionEvent.AssistantTextDelta }
        assertEquals("completed", awaitTurnCompleted().reason)

        // Turn 2: AskUser.
        connection.call(
            DaemonMethods.AddUserMessage,
            AddUserMessageParams(
                sessionId = sessionId,
                text = "Use the AskUser tool to ask me one multiple-choice question \"Pick a color\" with options Red and Blue, then reply with the color I picked.",
                messageId = UUID.randomUUID().toString(),
            ),
        )
        val ask = awaitEvent(90.seconds, "ask_user request") { it is AskUserRequest } as AskUserRequest
        assertEquals(sessionId, ask.sessionId)
        assertEquals("Pick a color", ask.questions.single().question)
        assertEquals(listOf("Red", "Blue"), ask.questions.single().options)
        assertEquals("completed", awaitTurnCompleted().reason)

        // Turn 3: interrupt a long turn.
        connection.call(
            DaemonMethods.AddUserMessage,
            AddUserMessageParams(sessionId = sessionId, text = "Count from 1 to 200, one number per line. Do not use any tools.", messageId = UUID.randomUUID().toString()),
        )
        awaitEvent(60.seconds, "deltas of the long turn") { it is SessionEvent.AssistantTextDelta }
        connection.call(DaemonMethods.InterruptSession, SessionIdParams(sessionId))
        assertEquals("cancelled", awaitTurnCompleted().reason)

        // Git: the repo is clean, the diff is empty but typed.
        val diff = connection.call(DaemonMethods.GetGitDiff, GetGitDiffParams(sessionId))
        assertTrue(diff.success)
        assertEquals("main", diff.data!!.branch)
        assertEquals("", diff.data.diff)
        val branches = connection.call(DaemonMethods.ListGitBranches, ListGitBranchesParams(cwd = repo.toString()))
        assertTrue(branches.isGitRepository)
        assertEquals("main", branches.currentBranch?.value)

        // Files: read with fingerprint, write, then write stale.
        val read = connection.call(DaemonMethods.GetWorkspaceFileContent, GetFileContentParams(sessionId, "seed.txt"))
        assertEquals("hello from seed\n", read.content)
        assertNotNull(read.fingerprint)
        val written = connection.call(
            DaemonMethods.WriteWorkspaceFileContent,
            WriteFileContentParams(sessionId, "seed.txt", "hello from seed\nedited by the live test\n", baseFingerprint = read.fingerprint),
        )
        assertTrue(written.fingerprint.isNotEmpty())
        val stale = try {
            connection.call(
                DaemonMethods.WriteWorkspaceFileContent,
                WriteFileContentParams(sessionId, "seed.txt", "stale write\n", baseFingerprint = read.fingerprint),
            )
            throw AssertionError("expected DaemonError")
        } catch (e: DaemonError) {
            e
        }
        assertEquals(DaemonError.CONFLICT, stale.code)
        assertEquals("File changed since the edit started", stale.message)
        val reread = connection.call(DaemonMethods.GetWorkspaceFileContent, GetFileContentParams(sessionId, "seed.txt"))
        assertEquals("hello from seed\nedited by the live test\n", reread.content)

        // Terminal: run a PTY in the session's cwd and see its output.
        val terminalId = UUID.randomUUID().toString()
        val terminal = connection.call(
            DaemonMethods.CreateTerminal,
            CreateTerminalParams(sessionId = sessionId, terminalId = terminalId, cols = 80, rows = 24, cwd = repo.toString()),
        )
        assertTrue(terminal.success)
        connection.call(DaemonMethods.WriteTerminalData, WriteTerminalDataParams(sessionId, terminalId, "echo hi\n"))
        val terminalData = awaitEvent(30.seconds, "daemon.terminal_data containing hi") {
            it is SessionEvent.TerminalData && it.terminalId == terminalId && it.data.contains("hi")
        } as SessionEvent.TerminalData
        assertTrue(terminalData.data.contains("hi"))
        val closed = connection.call(DaemonMethods.CloseTerminal, TerminalParams(sessionId, terminalId))
        assertTrue(closed.success)

        // Archive the session.
        val archived = connection.call(DaemonMethods.ArchiveSession, ArchiveSessionParams(sessionId))
        assertTrue(archived.success)
        val archiveEvent = awaitEvent(10.seconds, "archive_state_changed") { it is SessionEvent.ArchiveStateChanged } as SessionEvent.ArchiveStateChanged
        assertEquals(sessionId, archiveEvent.sessionId)
        assertNotNull(archiveEvent.archivedAt)

        val available = connection.call(DaemonMethods.ListAvailableSessions, ListAvailableSessionsParams(limit = 10, includeArchived = true))
        assertTrue(available.sessions.any { it.sessionId == sessionId && it.archivedAt != null })
    }
}
