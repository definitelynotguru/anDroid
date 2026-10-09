package dev.parthd.android.machines

import dev.parthd.android.auth.Credential
import dev.parthd.android.auth.CredentialSource
import dev.parthd.android.debug.Category
import dev.parthd.android.debug.RecordingDebugLog
import dev.parthd.android.sessions.SessionsRepository
import dev.parthd.android.sessions.SessionsState
import dev.parthd.protocol.DaemonMethods
import dev.parthd.protocol.FactoryRest
import dev.parthd.protocol.GetSessionMessagesParams
import dev.parthd.protocol.ListAvailableSessionsParams
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeNotNull
import org.junit.Test
import kotlin.time.Duration.Companion.seconds

private const val LIVE_CACHYOS = "88546a50-5e70-468a-99db-dfd901f2ff2c"

/** Runs only with `FACTORY_API_KEY` set, against the real API and relay. */
class LiveMachinesTest {
    private val apiKey: String? = System.getenv("FACTORY_API_KEY")

    @Test
    fun theRealApiListsBothMachines() = runBlocking {
        assumeNotNull("no FACTORY_API_KEY", apiKey)

        val machines = mergeMachines(FactoryRest(apiKey!!, OkHttpClient()).listComputers(), emptyMap())

        val byId = machines.associateBy { it.id }
        assertEquals(Kind.MANAGED, byId.getValue("c013dca0-a744-4950-9eaa-e1665d0a4a50").kind)
        assertEquals(Kind.BYOM, byId.getValue(LIVE_CACHYOS).kind)
        assertTrue(machines.all { it.relayClientUrl == "wss://relay.factory.ai/v0/computer/${it.id}/client" })
    }

    /** Needs `droid daemon --remote-access` running on cachyos. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun cachyosProjectsAndHistoryComeThroughTheRelay() = runBlocking {
        assumeNotNull("no FACTORY_API_KEY", apiKey)
        val debug = RecordingDebugLog().apply { addSecret(apiKey!!) }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default.limitedParallelism(1))
        val sessionsScope = CoroutineScope(SupervisorJob() + Dispatchers.Default.limitedParallelism(1))
        val machines = MachinesRepository(
            scope = scope,
            client = OkHttpClient(),
            credentials = CredentialSource { Credential.ApiKey(apiKey!!) },
            prefsStorage = object : MachinePrefsStorage {
                override fun load(): Map<String, MachinePrefs> = emptyMap()

                override fun save(machineId: String, prefs: MachinePrefs) = Unit
            },
            debug = debug,
        )
        val sessions = SessionsRepository(
            scope = sessionsScope,
            connections = machines.readyConnections,
            machineNames = machines.machines.map { list -> list.associate { it.machine.id to it.machine.name } },
        )
        try {
            val started = System.nanoTime()
            machines.setSignedIn(true)
            machines.setForeground(true)
            val settled = withTimeout(60.seconds) {
                machines.machines.first { list ->
                    list.any { it.machine.id == LIVE_CACHYOS && it.status in setOf(MachineStatus.Online, MachineStatus.Offline, MachineStatus.AuthRejected) }
                }
            }.single { it.machine.id == LIVE_CACHYOS }
            if (settled.status != MachineStatus.Online) {
                debug.entries.filter { it.category != Category.Frame }.forEach { println(debug.redact("${it.category} ${it.machine} ${it.message} ${it.data}")) }
            }
            assertEquals("cachyos must be Online; is its daemon running with --remote-access?", MachineStatus.Online, settled.status)
            val readyMs = (System.nanoTime() - started) / 1_000_000

            val groups = withTimeout(60.seconds) {
                sessions.state.first { state -> state is SessionsState.Loaded && state.groups.any { it.machineId == LIVE_CACHYOS } } as SessionsState.Loaded
            }.groups.filter { it.machineId == LIVE_CACHYOS }
            val groupsMs = (System.nanoTime() - started) / 1_000_000
            val shown = groups.flatMap { it.sessions }
            assertTrue(groups.isNotEmpty())

            val connection = machines.readyConnections.value.getValue(LIVE_CACHYOS)
            val firstPage = connection.call(DaemonMethods.ListAvailableSessions, ListAvailableSessionsParams(limit = 60), timeout = 30.seconds).sessions
            val children = firstPage.filter { it.callingSessionId != null }.map { it.sessionId }.toSet()
            assertTrue("no subagent child is listed", shown.none { it.id in children })

            val newest = shown.maxBy { it.updatedAt }
            val historyStarted = System.nanoTime()
            val items = sessions.history(LIVE_CACHYOS, newest.id)
            val historyMs = (System.nanoTime() - historyStarted) / 1_000_000
            val raw = connection.call(DaemonMethods.GetSessionMessages, GetSessionMessagesParams(newest.id, limit = 20), timeout = 30.seconds).messages
            assertTrue("a message with a role", raw.any { (it["role"] as? JsonPrimitive)?.content?.isNotEmpty() == true })

            println(
                "live: cachyos Ready after $readyMs ms, ${groups.size} projects with ${shown.size} sessions after $groupsMs ms " +
                    "(${children.size} children hidden on page 1), history of the newest session: ${items.size} items in $historyMs ms",
            )
        } finally {
            machines.setSignedIn(false)
            withTimeout(10.seconds) { machines.readyConnections.first { it.isEmpty() } }
            sessionsScope.cancel()
            scope.cancel()
        }
    }
}
