package dev.parthd.android.machines

import dev.parthd.android.MachineId

import dev.parthd.android.auth.Credential
import dev.parthd.android.auth.CredentialSource
import dev.parthd.android.chat.ApprovalsBroker
import dev.parthd.android.chat.ChatSessions
import dev.parthd.android.chat.ChatStatus
import dev.parthd.android.chat.FirstTurnPhase
import dev.parthd.android.chat.ToolStatus
import dev.parthd.android.chat.TranscriptItem
import dev.parthd.android.debug.Category
import dev.parthd.android.debug.RecordingDebugLog
import dev.parthd.android.sessions.SessionsRepository
import dev.parthd.android.sessions.SessionsState
import dev.parthd.protocol.ArchiveSessionParams
import dev.parthd.protocol.AskUserRequest
import dev.parthd.protocol.DaemonMethods
import dev.parthd.protocol.FactoryRest
import dev.parthd.protocol.GetSessionMessagesParams
import dev.parthd.protocol.ListAvailableSessionsParams
import dev.parthd.protocol.PermissionAnswer
import dev.parthd.protocol.PermissionRequest
import dev.parthd.protocol.DaemonConnection
import dev.parthd.protocol.ServerRequestHandlers
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeNotNull
import org.junit.Test
import java.nio.file.Files
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.time.Duration.Companion.seconds

private const val LIVE_CACHYOS = "88546a50-5e70-468a-99db-dfd901f2ff2c"
private const val LIVE_AEVUM = "c013dca0-a744-4950-9eaa-e1665d0a4a50"

/** Runs only with `FACTORY_API_KEY` set, against the real API and relay. */
class LiveMachinesTest {
    private val apiKey: String? = System.getenv("FACTORY_API_KEY")

    private fun repository(scope: CoroutineScope, debug: RecordingDebugLog, broker: ApprovalsBroker? = null) = MachinesRepository(
        scope = scope,
        client = OkHttpClient(),
        credentials = CredentialSource { Credential.ApiKey(apiKey!!) },
        prefsStorage = object : MachinePrefsStorage {
            override fun load(): Map<MachineId, MachinePrefs> = emptyMap()

            override fun save(machineId: MachineId, prefs: MachinePrefs) = Unit
        },
        debug = debug,
        requests = broker ?: NoAnswers,
    )

    private object NoAnswers : ServerRequestBroker, ServerRequestHandlers {
        override fun handlersFor(machineId: MachineId) = this

        override fun follow(scope: CoroutineScope, machineId: MachineId, connection: DaemonConnection) = Unit

        override suspend fun onPermission(request: PermissionRequest) = awaitCancellation()

        override suspend fun onAskUser(request: AskUserRequest) = awaitCancellation()
    }

    private suspend fun MachinesRepository.awaitCachyos(debug: RecordingDebugLog) {
        setForeground(true)
        val settled = withTimeout(60.seconds) {
            machines.first { list ->
                list.any { it.machine.id == MachineId(LIVE_CACHYOS) && it.status in setOf(MachineStatus.Online, MachineStatus.Offline, MachineStatus.AuthRejected) }
            }
        }.single { it.machine.id == MachineId(LIVE_CACHYOS) }
        if (settled.status != MachineStatus.Online) {
            debug.entries.filter { it.category != Category.Frame }.forEach { println(debug.redact("${it.category} ${it.machine} ${it.message} ${it.data}")) }
        }
        assertEquals("cachyos must be Online; is its daemon running with --remote-access?", MachineStatus.Online, settled.status)
    }

    @Test
    fun theRealApiListsBothMachines() = runBlocking {
        assumeNotNull("no FACTORY_API_KEY", apiKey)

        val machines = mergeMachines(FactoryRest(apiKey!!, OkHttpClient()).listComputers(), emptyMap())

        val byId = machines.associateBy { it.id }
        assertEquals(Kind.MANAGED, byId.getValue(MachineId("c013dca0-a744-4950-9eaa-e1665d0a4a50")).kind)
        assertEquals(Kind.BYOM, byId.getValue(MachineId(LIVE_CACHYOS)).kind)
        assertTrue(machines.all { it.relayClientUrl == "wss://relay.factory.ai/v0/computer/${it.id.value}/client" })
    }

    /** A running aevum gets one real `/activity`; a paused one gets nothing and stays paused. cachyos never does. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun keepAwakeReportsActivityOnlyForARunningDroidComputer() = runBlocking {
        assumeNotNull("no FACTORY_API_KEY", apiKey)
        val debug = RecordingDebugLog().apply { addSecret(apiKey!!) }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default.limitedParallelism(1))
        val machines = repository(scope, debug)
        fun activity() = debug.entries.filter { it.category == Category.Machines && it.message.startsWith("activity") }
        try {
            machines.setForeground(true)
            val aevum = withTimeout(60.seconds) {
                machines.machines.first { list -> list.any { it.machine.id == MachineId(LIVE_AEVUM) && it.status in setOf(MachineStatus.Online, MachineStatus.Paused) } }
            }.single { it.machine.id == MachineId(LIVE_AEVUM) }
            val stops = listOf(machines.keepAwake(MachineId(LIVE_AEVUM)), machines.keepAwake(MachineId(LIVE_CACHYOS)))
            try {
                if (aevum.status == MachineStatus.Online) {
                    val started = System.currentTimeMillis()
                    val sent = withTimeout(30.seconds) {
                        while (activity().isEmpty()) delay(100)
                        activity()
                    }.single()
                    assertEquals("activity sent", sent.message)
                    assertEquals(aevum.machine.name, sent.machine)
                    val lastActiveAt = sent.data!!.getValue("lastActiveAt").jsonPrimitive.long
                    assertTrue("lastActiveAt $lastActiveAt is not near now", lastActiveAt in started - 60_000..System.currentTimeMillis() + 60_000)
                } else {
                    delay(10.seconds)
                    assertEquals(emptyList<RecordingDebugLog.Entry>(), activity())
                    assertEquals(MachineStatus.Paused, machines.machines.first().single { it.machine.id == MachineId(LIVE_AEVUM) }.status)
                }
            } finally {
                stops.forEach { it() }
            }
            println("live: aevum was ${aevum.status}; activity entries: ${activity().map { "${it.machine} ${it.message} ${it.data}" }}")
        } finally {
            machines.close()
            withTimeout(10.seconds) { machines.readyConnections.first { it.isEmpty() } }
            scope.cancel()
        }
    }

    /** Needs `droid daemon --remote-access` running on cachyos. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun cachyosProjectsAndHistoryComeThroughTheRelay() = runBlocking {
        assumeNotNull("no FACTORY_API_KEY", apiKey)
        val debug = RecordingDebugLog().apply { addSecret(apiKey!!) }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default.limitedParallelism(1))
        val sessionsScope = CoroutineScope(SupervisorJob() + Dispatchers.Default.limitedParallelism(1))
        val machines = repository(scope, debug)
        val sessions = SessionsRepository(
            scope = sessionsScope,
            connections = machines.readyConnections,
            machineNames = machines.machines.map { list -> list.associate { it.machine.id to it.machine.name } },
        )
        try {
            val started = System.nanoTime()
            machines.awaitCachyos(debug)
            val readyMs = (System.nanoTime() - started) / 1_000_000

            val groups = withTimeout(60.seconds) {
                sessions.state.first { state -> state is SessionsState.Loaded && state.groups.any { it.machineId == MachineId(LIVE_CACHYOS) } } as SessionsState.Loaded
            }.groups.filter { it.machineId == MachineId(LIVE_CACHYOS) }
            val groupsMs = (System.nanoTime() - started) / 1_000_000
            val shown = groups.flatMap { it.sessions }
            assertTrue(groups.isNotEmpty())

            val connection = machines.readyConnections.value.getValue(MachineId("88546a50-5e70-468a-99db-dfd901f2ff2c"))
            val firstPage = connection.call(DaemonMethods.ListAvailableSessions, ListAvailableSessionsParams(limit = 60), timeout = 30.seconds).sessions
            val children = firstPage.filter { it.callingSessionId != null }.map { it.sessionId }.toSet()
            assertTrue("no subagent child is listed", shown.none { it.id in children })

            val newest = shown.maxBy { it.updatedAt }
            val historyStarted = System.nanoTime()
            val raw = connection.call(DaemonMethods.GetSessionMessages, GetSessionMessagesParams(newest.id, limit = 20), timeout = 30.seconds).messages
            val historyMs = (System.nanoTime() - historyStarted) / 1_000_000
            assertTrue("a message with a role", raw.any { (it["role"] as? JsonPrimitive)?.content?.isNotEmpty() == true })

            println(
                "live: cachyos Ready after $readyMs ms, ${groups.size} projects with ${shown.size} sessions after $groupsMs ms " +
                    "(${children.size} children hidden on page 1), history of the newest session: ${raw.size} messages in $historyMs ms",
            )
        } finally {
            machines.close()
            withTimeout(10.seconds) { machines.readyConnections.first { it.isEmpty() } }
            sessionsScope.cancel()
            scope.cancel()
        }
    }

    /**
     * Needs the cachyos daemon to run on this computer, since the new session's folder is a local
     * temporary directory. Answers one permission through the broker, as the app does.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun cachyosChatsInANewSessionThroughTheRelay() = runBlocking<Unit> {
        assumeNotNull("no FACTORY_API_KEY", apiKey)
        val debug = RecordingDebugLog().apply { addSecret(apiKey!!) }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default.limitedParallelism(1))
        val chatScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val broker = ApprovalsBroker()
        val machines = repository(scope, debug, broker)
        val chats = ChatSessions(chatScope, machines.readyConnections, CredentialSource { Credential.ApiKey(apiKey!!) }, broker, debug)
        val folder = Files.createTempDirectory("anDroid-p5-live").toFile()
        var sessionId: String? = null
        val lines = mutableListOf<String>()
        fun ms(since: Long) = (System.nanoTime() - since) / 1_000_000
        try {
            machines.awaitCachyos(debug)
            val connection = machines.readyConnections.value.getValue(MachineId("88546a50-5e70-468a-99db-dfd901f2ff2c"))

            var started = System.nanoTime()
            chats.create(LIVE_CACHYOS, folder.absolutePath, firstMessage = "Reply with the single word pong and nothing else. Do not use any tools.")
            val created = withTimeout(60.seconds) { chats.created.first { it != null } }
            assertEquals("initialize_session failed", emptyList<FirstTurnPhase.Failed>(), chats.turns.value.mapNotNull { it.phase as? FirstTurnPhase.Failed })
            sessionId = checkNotNull(created).sessionId
            lines += "initialize_session ${ms(started)} ms"

            val events = ConcurrentLinkedQueue<String>()
            chatScope.launch { connection.connection.events.collect { if (it.sessionId == sessionId) events += it::class.simpleName.orEmpty() } }
            val chat = chats.open(LIVE_CACHYOS, sessionId)
            started = System.nanoTime()
            withTimeout(30.seconds) { chat.status.first { it == ChatStatus.Ready || it is ChatStatus.Failed } }
            assertEquals(ChatStatus.Ready, chat.status.value)
            lines += "load_session ${ms(started)} ms, settings ${withTimeout(30.seconds) { chat.state.first { it.settings != null } }.settings}, models ${withTimeout(30.seconds) { chat.models.first { it.isNotEmpty() } }.size}"

            started = System.nanoTime()
            withTimeout(30.seconds) { chat.state.first { it.working } }
            val firstText = withTimeout(120.seconds) { chat.state.first { s -> s.items.any { it is TranscriptItem.AssistantText } } }
            lines += "first assistant text after ${ms(started)} ms"
            val answered = withTimeout(120.seconds) {
                chat.state.first { s -> !s.working && s.items.any { it is TranscriptItem.AssistantText && !it.streaming } }
            }
            val reply = answered.items.filterIsInstance<TranscriptItem.AssistantText>().last().text
            assertTrue("reply was '$reply'", reply.contains("pong", ignoreCase = true))
            assertTrue(firstText.items.isNotEmpty())
            lines += "pong turn ${ms(started)} ms, reply '$reply', items ${answered.items.map { it::class.simpleName }}"

            chat.setAutonomy("off")
            withTimeout(30.seconds) { chat.state.first { it.settings?.autonomyLevel == "off" } }
            started = System.nanoTime()
            assertTrue("send refused", chat.send("Use the Execute tool to run exactly this command: echo p5-live-check. Then reply with the word done."))
            val asked = withTimeoutOrNull(120.seconds) { chat.state.first { it.pendingPermissions.isNotEmpty() } }?.pendingPermissions?.single()
                ?: throw AssertionError(
                    debug.redact(
                        "no permission request within 120 s; items ${chat.state.value.items.map { item -> if (item is TranscriptItem.ToolRun) "${item.name}/${item.status}" else item::class.simpleName }}, " +
                            "working ${chat.state.value.working}, events ${events.toList().takeLast(20)}, last frames ${debug.messages(Category.Frame).takeLast(15)}",
                    ),
                )
            lines += "permission after ${ms(started)} ms: ${asked.toolUses.map { it.toolUse.name + "/" + it.confirmationType }} options ${asked.options.map { it.value }}"
            val proceed = asked.options.first { it.value.value == "proceed_once" }
            assertTrue(chat.answer(asked.requestId, PermissionAnswer(proceed.value.value)))
            val ran = withTimeout(120.seconds) {
                chat.state.first { s -> !s.working && s.items.any { it is TranscriptItem.ToolRun && it.name == "Execute" && it.status == ToolStatus.Done } }
            }
            val run = ran.items.filterIsInstance<TranscriptItem.ToolRun>().first { it.name == "Execute" }
            assertTrue("Execute output was '${run.result}'", run.result.orEmpty().contains("p5-live-check"))
            assertTrue(ran.pendingPermissions.isEmpty())
            lines += "permission turn ${ms(started)} ms, Execute header '${run.header}'"

            chat.setAutonomy("high")
            started = System.nanoTime()
            assertTrue("send refused", chat.send("Write the numbers from 1 to 400 as words, one per line. Do not use any tools."))
            withTimeout(120.seconds) { chat.state.first { s -> s.items.lastOrNull().let { it is TranscriptItem.AssistantText && it.streaming } } }
            val streamingMs = ms(started)
            chat.stop()
            val stopped = withTimeout(60.seconds) { chat.state.first { s -> !s.working && s.items.lastOrNull() is TranscriptItem.Interrupted } }
            assertEquals(1, stopped.items.count { it is TranscriptItem.Interrupted })
            lines += "interrupt: streaming after $streamingMs ms, settled ${ms(started) - streamingMs} ms after stop"

            lines += "event types ${events.toSet()}"
            lines.forEach { println("live chat: ${debug.redact(it)}") }
            chats.close(LIVE_CACHYOS, sessionId)
        } finally {
            sessionId?.let { id ->
                runCatching {
                    machines.readyConnections.value[MachineId("88546a50-5e70-468a-99db-dfd901f2ff2c")]?.call(DaemonMethods.ArchiveSession, ArchiveSessionParams(id, force = true), timeout = 30.seconds)
                }
            }
            machines.close()
            withTimeout(10.seconds) { machines.readyConnections.first { it.isEmpty() } }
            chatScope.cancel()
            scope.cancel()
            folder.deleteRecursively()
        }
    }
}
