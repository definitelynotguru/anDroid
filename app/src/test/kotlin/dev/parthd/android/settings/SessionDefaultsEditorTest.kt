package dev.parthd.android.settings

import dev.parthd.android.chat.ApprovalsBroker
import dev.parthd.android.chat.DaemonHarness
import dev.parthd.android.chat.ScriptedDaemon
import dev.parthd.android.chat.await
import dev.parthd.android.chat.syntheticCredentials
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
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
    fun signingOutForgetsEveryComputersDefaults() = runBlocking {
        val connection = daemons.connect(ScriptedDaemon("[]"))
        val editor = SessionDefaultsEditor(scope, MutableStateFlow(mapOf("a" to connection)), syntheticCredentials)
        val signedIn = MutableStateFlow(true)
        scope.launch { editor.clearWhenSignedOut(signedIn) }
        editor.load("a")
        val loaded = editor.state.await { it["a"] is MachineDefaults.Loaded }["a"] as MachineDefaults.Loaded
        assertEquals("m1", loaded.settings.modelId)
        assertEquals(listOf("m1", "m3"), loaded.models.map { it.id })

        signedIn.value = false
        editor.state.await { it.isEmpty() }
        Unit
    }

    @Test
    fun aWriteForAComputerWithNoConnectionSendsNothing() = runBlocking {
        val daemon = ScriptedDaemon("[]")
        val connections = MutableStateFlow(mapOf("a" to daemons.connect(daemon)))
        val editor = SessionDefaultsEditor(scope, connections, syntheticCredentials)
        editor.load("a")
        editor.state.await { it["a"] is MachineDefaults.Loaded }
        connections.value = emptyMap()
        editor.write("a", DefaultsWrite(DefaultField.Autonomy, "low"))
        delay(300)
        assertEquals(0, daemon.calls.count { it.first == "daemon.update_session_defaults" })
        assertEquals(null, (editor.state.value["a"] as MachineDefaults.Loaded).saving)
    }
}
