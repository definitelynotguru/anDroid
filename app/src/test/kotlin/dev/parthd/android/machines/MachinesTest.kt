package dev.parthd.android.machines

import dev.parthd.android.MachineId

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import dev.parthd.android.R
import dev.parthd.protocol.Computer
import dev.parthd.protocol.ConnectionState
import dev.parthd.protocol.Endpoint
import dev.parthd.protocol.FrameCodec
import dev.parthd.protocol.OfflineReason
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

private const val AEVUM = "c013dca0-a744-4950-9eaa-e1665d0a4a50"
private const val CACHYOS = "88546a50-5e70-468a-99db-dfd901f2ff2c"

/** `GET /api/v0/computers`, captured live on 2026-10-07. */
fun capturedComputers(): List<Computer> {
    val text = checkNotNull(object {}.javaClass.getResource("/computers.json")).readText()
    val array = FrameCodec.json.parseToJsonElement(text).jsonObject.getValue("computers")
    return FrameCodec.json.decodeFromJsonElement(ListSerializer(Computer.serializer()), array)
}

class MachinesTest {
    private val byomDirect = mapOf(MachineId("88546a50-5e70-468a-99db-dfd901f2ff2c") to MachinePrefs(ConnectionMode.DIRECT, "ws://192.168.29.113:47125"))

    @Test
    fun mergeBuildsBothMachinesFromTheCapturedList() {
        val machines = mergeMachines(capturedComputers(), byomDirect)

        assertEquals(
            listOf(
                Machine(
                    id = MachineId(CACHYOS),
                    name = "cachyos",
                    kind = Kind.BYOM,
                    relayClientUrl = "wss://relay.factory.ai/v0/computer/88546a50-5e70-468a-99db-dfd901f2ff2c/client",
                    remoteUser = "parthd",
                    repoDirs = emptyList(),
                    direct = DirectEndpoint("ws://192.168.29.113:47125"),
                    mode = ConnectionMode.DIRECT,
                    hostId = "7fc53c51-a0cc-458d-8cea-e1af9db50c47",
                ),
                Machine(
                    id = MachineId(AEVUM),
                    name = "aevum",
                    kind = Kind.MANAGED,
                    relayClientUrl = "wss://relay.factory.ai/v0/computer/c013dca0-a744-4950-9eaa-e1665d0a4a50/client",
                    remoteUser = "factory-user",
                    repoDirs = listOf("/home/factory-user/repos/Recall"),
                    direct = null,
                    mode = ConnectionMode.RELAY,
                    hostId = "abe97c87-0b5c-4e94-97cb-4c840ad32b91",
                ),
            ),
            machines,
        )
    }

    @Test
    fun withoutPrefsEveryMachineUsesTheRelay() {
        val machines = mergeMachines(capturedComputers(), emptyMap())
        assertEquals(listOf(ConnectionMode.RELAY, ConnectionMode.RELAY), machines.map { it.mode })
        assertEquals(listOf(null, null), machines.map { it.direct })
    }

    @Test
    fun ownMachinesSortBeforeDroidComputersThenByName() {
        val base = capturedComputers().first()
        val computers = listOf(
            base.copy(id = "m2", name = "zeta", providerType = "e2b"),
            base.copy(id = "b2", name = "Workstation", providerType = "byom"),
            base.copy(id = "m1", name = "alpha", providerType = "e2b"),
            base.copy(id = "b1", name = "laptop", providerType = "byom"),
        )
        assertEquals(listOf("b1", "b2", "m1", "m2").map(::MachineId), mergeMachines(computers, emptyMap()).map { it.id })
    }

    @Test
    fun mergeMachinesSkipsComputersWithBlankIds() {
        val base = capturedComputers().first()
        val computers = listOf(
            base.copy(id = "", name = "empty"),
            base.copy(id = "   ", name = "blank"),
            base.copy(id = "m1", name = "valid"),
        )
        assertEquals(listOf(MachineId("m1")), mergeMachines(computers, emptyMap()).map { it.id })
    }

    @Test
    fun aSavedAddressIsIgnoredInRelayMode() {
        val prefs = mapOf(MachineId("88546a50-5e70-468a-99db-dfd901f2ff2c") to MachinePrefs(ConnectionMode.RELAY, "ws://192.168.29.113:47125"))
        val cachyos = mergeMachines(capturedComputers(), prefs).single { it.id == MachineId(CACHYOS) }
        assertNull(cachyos.direct)
        assertEquals(ConnectionMode.RELAY, cachyos.mode)
    }

    @Test
    fun endpointsFollowTheMode() {
        val machineId = "88546a50-5e70-468a-99db-dfd901f2ff2c"
        val machine = mergeMachines(capturedComputers(), byomDirect).single { it.id == MachineId(machineId) }
        val relay = Endpoint.Relay("wss://relay.factory.ai/v0/computer/$machineId/client", "tok")
        val direct = Endpoint.Direct("ws://192.168.29.113:47125")

        assertEquals(listOf(direct), endpointsFor(machine, "tok"))
        assertEquals(listOf(direct, relay), endpointsFor(machine.copy(mode = ConnectionMode.AUTO), "tok"))
        assertEquals(listOf(relay), endpointsFor(machine.copy(mode = ConnectionMode.RELAY), "tok"))
        assertEquals(listOf(relay), endpointsFor(machine.copy(mode = ConnectionMode.AUTO, direct = null), "tok"))
    }

    @Test
    fun directAddressesAreNormalized() {
        assertEquals("ws://192.168.29.113:47125", normalizeDirectUrl(" 192.168.29.113:47125/ "))
        assertEquals("ws://cachyos.tail1234.ts.net:47125", normalizeDirectUrl("ws://cachyos.tail1234.ts.net:47125"))
        assertEquals("wss://box.example:443", normalizeDirectUrl("WSS://box.example:443"))
        assertNull(normalizeDirectUrl("http://192.168.29.113:47125"))
        assertNull(normalizeDirectUrl("ws://:47125"))
        assertNull(normalizeDirectUrl("   "))
    }

    @Test
    fun aDirectAddressIsOnlyAHostAndPort() {
        val expected = linkedMapOf(
            "192.168.29.113:47125" to "ws://192.168.29.113:47125",
            "ws://192.168.29.113:47125/" to "ws://192.168.29.113:47125",
            "wss://box.example:443" to "wss://box.example:443",
            "[fd7a:115c:a1e0::1]:47125" to "ws://[fd7a:115c:a1e0::1]:47125",
            "ws://[fd7a:115c:a1e0::1]:47125" to "ws://[fd7a:115c:a1e0::1]:47125",
            "ws://trusted.local@evil.example" to null,
            "ws://u:p@host:1" to null,
            "host:47125/path" to null,
            "ws://host:47125?x=1" to null,
            "ws://host:47125#f" to null,
        )
        assertEquals(expected, expected.keys.associateWith(::normalizeDirectUrl))
    }

    @Test
    fun statusComesFromRestAndTheConnection() {
        val ready = ConnectionState.Ready("user", "org")
        val closed4000 = ConnectionState.Offline(OfflineReason.ComputerOffline)
        val rejected = ConnectionState.Offline(OfflineReason.AuthRejected)
        val backoff = ConnectionState.Backoff(1, 0, "socket closed")

        assertEquals(MachineStatus.Online, machineStatus(Kind.MANAGED, "active", ready))
        assertEquals(MachineStatus.Paused, machineStatus(Kind.MANAGED, "active", closed4000))
        assertEquals(MachineStatus.Offline, machineStatus(Kind.BYOM, "active", closed4000))
        assertEquals(MachineStatus.AuthRejected, machineStatus(Kind.BYOM, "active", rejected))
        assertEquals(MachineStatus.Connecting, machineStatus(Kind.BYOM, "active", ConnectionState.RelayAuth()))
        assertEquals(MachineStatus.Connecting, machineStatus(Kind.MANAGED, "provisioning", null))
        assertEquals(MachineStatus.Unreachable, machineStatus(Kind.MANAGED, "error", ConnectionState.Connecting()))
        assertEquals(MachineStatus.Unreachable, machineStatus(Kind.BYOM, "active", backoff))
    }

    @Test
    fun aByomMachineOffTheRelayIsExplainedApartFromAnUnreachableDaemon() {
        val closed4000 = ConnectionState.Offline(OfflineReason.ComputerOffline)
        val backoff = ConnectionState.Backoff(1, 0, "socket closed")
        val explained = listOf(
            machineStatus(Kind.BYOM, "active", closed4000),
            machineStatus(Kind.BYOM, "active", backoff),
            machineStatus(Kind.MANAGED, "active", closed4000),
            machineStatus(Kind.BYOM, "active", ConnectionState.Offline(OfflineReason.AuthRejected)),
            machineStatus(Kind.BYOM, "active", ConnectionState.Ready("user", "org")),
        ).map(::statusExplanation)

        assertEquals(
            listOf(
                R.string.machine_not_on_relay_body,
                R.string.machine_unreachable_body,
                R.string.machine_paused_body,
                R.string.machine_auth_rejected_body,
                null,
            ),
            explained,
        )
    }

    @Test
    fun journalStateLabelsAreFixedNamesThatSurviveR8() {
        assertEquals(
            listOf("Idle", "Connecting", "RelayAuth", "Authenticating", "Ready", "Backoff", "Offline"),
            listOf(
                ConnectionState.Idle,
                ConnectionState.Connecting(),
                ConnectionState.RelayAuth(),
                ConnectionState.Authenticating(),
                ConnectionState.Ready("user", "org"),
                ConnectionState.Backoff(1, 0, "cause"),
                ConnectionState.Offline(OfflineReason.ComputerOffline),
            ).map(::stateLabel),
        )
    }

    @Test
    fun onlyAPausedDroidComputerOffersWake() {
        val machines = mergeMachines(capturedComputers(), emptyMap())
        val aevum = machines.single { it.id == MachineId(AEVUM) }
        val cachyos = machines.single { it.id == MachineId(CACHYOS) }

        assertTrue(MachineUi(aevum, MachineStatus.Paused).canWake)
        assertFalse(MachineUi(aevum, MachineStatus.Paused, waking = true).canWake)
        assertFalse(MachineUi(aevum, MachineStatus.Online).canWake)
        assertFalse(MachineUi(cachyos, MachineStatus.Offline).canWake)
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class MachineCopyTest {
    private val context: Context = ApplicationProvider.getApplicationContext()

    @Test
    fun theNotOnRelayCopyNamesTheMachineAndBothWaysToConnect() {
        assertEquals(
            "cachyos isn't connected to the relay. Run droid daemon --remote-access on it, or turn on Remote Access in the Factory App.",
            context.getString(R.string.machine_not_on_relay_body, "cachyos"),
        )
        assertEquals("Could not reach the daemon. It may still be starting.", context.getString(R.string.machine_unreachable_body, "cachyos"))
        assertEquals("Computer is offline or hibernating.", context.getString(R.string.machine_paused_body, "aevum"))
    }
}
