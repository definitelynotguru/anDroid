package dev.parthd.android.settings

import dev.parthd.android.auth.AuthController
import dev.parthd.android.auth.Credential
import dev.parthd.android.auth.WorkOsAuth
import dev.parthd.android.chat.ApprovalsBroker
import dev.parthd.android.chat.DaemonHarness
import dev.parthd.android.chat.ScriptedDaemon
import dev.parthd.android.chat.await
import dev.parthd.android.chat.syntheticCredentials
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionDefaultsEditorTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val daemons = DaemonHarness(ApprovalsBroker())

    @After
    fun tearDown() {
        scope.cancel()
        daemons.close()
    }

    @Test
    fun signingOutForgetsEveryComputersDefaultsBeforeLogOutReturns() = runBlocking {
        val connection = daemons.connect(ScriptedDaemon("[]"))
        val auth = AuthController(MemoryVault(Credential.ApiKey("old-key")), WorkOsAuth(OkHttpClient()), validate = {}, scope = scope)
        val editor = SessionDefaultsEditor(scope, MutableStateFlow(mapOf("a" to connection)), auth)
        editor.load("a")
        val loaded = editor.state.await { it["a"] is MachineDefaults.Loaded }["a"] as MachineDefaults.Loaded
        assertEquals("m1", loaded.settings.modelId)
        assertEquals(listOf("m1", "m3"), loaded.models.map { it.id })

        auth.signOut()
        assertEquals(emptyMap<String, MachineDefaults>(), editor.state.value)
    }

    @Test
    fun aPickOnAComputerWithNoConnectionSendsNothingAndSaysSo() = runBlocking {
        val daemon = ScriptedDaemon("[]")
        val connections = MutableStateFlow(mapOf("a" to daemons.connect(daemon)))
        val editor = SessionDefaultsEditor(scope, connections, syntheticCredentials)
        editor.load("a")
        val loaded = editor.state.await { it["a"] is MachineDefaults.Loaded }["a"] as MachineDefaults.Loaded
        connections.value = emptyMap()
        editor.write(loaded.source, DefaultsWrite(DefaultField.Autonomy, "low"))

        val after = editor.state.value["a"] as MachineDefaults.Loaded
        assertEquals(Refusal.Disconnected(DefaultField.Autonomy), after.refused)
        assertNull(after.saving)
        assertEquals("high", after.settings.autonomyLevel)
        assertEquals(0, daemon.calls.count { it.first == "daemon.update_session_defaults" })
    }

    @Test
    fun aRefreshAfterSignOutOverAConnectionStillReadySendsNothingAndKeepsNothing() = runBlocking {
        val old = ScriptedDaemon("[]")
        val auth = AuthController(MemoryVault(Credential.ApiKey("old-key")), WorkOsAuth(OkHttpClient()), validate = {}, scope = scope)
        // The old account's connection stays Ready after sign-out, as MachinesRepository tears it down later.
        val connections = MutableStateFlow(mapOf("a" to daemons.connect(old)))
        val editor = SessionDefaultsEditor(scope, connections, auth)
        editor.load("a")
        editor.state.await { it["a"] is MachineDefaults.Loaded }
        val readsBefore = old.calls.count { it.first == "daemon.get_default_settings" }

        auth.signOut()
        connections.value = connections.value + ("b" to daemons.connect(ScriptedDaemon("[]")))
        editor.load("a")
        assertEquals(emptyMap<String, MachineDefaults>(), editor.state.value)

        // The next account's own connection reads, and its read queues behind anything the old one sent. auth.state shows a sign-in
        // before listeners hear it, in the order they joined, so this listener hearing it means the editor has too.
        val signedIn = CompletableDeferred<Unit>()
        auth.onAccountChanged { if (it) signedIn.complete(Unit) }
        auth.signInWithApiKey("new-key")
        withTimeout(5_000) { signedIn.await() }
        val fresh = ScriptedDaemon("[]")
        connections.value = mapOf("c" to daemons.connect(fresh))
        editor.load("c")
        editor.state.await { it["c"] is MachineDefaults.Loaded }
        assertEquals(readsBefore, old.calls.count { it.first == "daemon.get_default_settings" })
        assertEquals(setOf("c"), editor.state.value.keys)
    }

    @Test
    fun aSocketThatDropsAndComesBackOnTheSameConnectionReadsTheDefaultsAgain() = runBlocking {
        val daemon = ScriptedDaemon("[]")
        val connection = daemons.connect(daemon, sockets = 2)
        val connections = MutableStateFlow(mapOf("a" to connection))
        val editor = SessionDefaultsEditor(scope, connections, syntheticCredentials)
        editor.load("a")
        val before = editor.state.await { it["a"] is MachineDefaults.Loaded }["a"] as MachineDefaults.Loaded
        val stretch = connection.readyStretch.value

        connections.value = emptyMap()
        editor.state.await { (it["a"] as? MachineDefaults.Loaded)?.live == false }
        // Changed on the computer while the phone was away.
        daemon.defaultSettings = daemon.defaultSettings.replace(""""autonomyLevel":"high"""", """"autonomyLevel":"low"""")
        checkNotNull(daemon.socket).close(1000, null)
        withTimeout(10_000) { connection.readyStretch.first { it > stretch } }
        connections.value = mapOf("a" to connection)

        val after = editor.state.await { (it["a"] as? MachineDefaults.Loaded)?.settings?.autonomyLevel == "low" }["a"] as MachineDefaults.Loaded
        assertNotSame(before.source, after.source)
        assertTrue(after.live)
    }
}
