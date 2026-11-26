package dev.parthd.android.settings

import dev.parthd.android.auth.AuthController
import dev.parthd.android.auth.Credential
import dev.parthd.android.auth.WorkOsAuth
import dev.parthd.android.chat.ApprovalsBroker
import dev.parthd.android.chat.DaemonHarness
import dev.parthd.android.chat.ScriptedDaemon
import dev.parthd.android.chat.await
import dev.parthd.android.chat.syntheticCredentials
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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
}
