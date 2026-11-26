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
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Runnable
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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.coroutines.CoroutineContext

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

    @Test
    fun aSameConnectionReconnectWithoutAMapChangeReloadsAndAcceptsTheNextPick() = runBlocking {
        val daemon = ScriptedDaemon("[]")
        daemon.answerFor = { method, _ ->
            """{"success":true,"defaults":{"modelId":"m1","reasoningEffort":"high","autonomyLevel":"medium","availableAutonomyLevels":["off","low","medium","high"]}}"""
                .takeIf { method == "daemon.update_session_defaults" }
        }
        val connection = daemons.connect(daemon, sockets = 2)
        val connections = MutableStateFlow(mapOf("a" to connection))
        val editor = SessionDefaultsEditor(scope, connections, syntheticCredentials)
        editor.load("a")
        val before = editor.state.await { it["a"] is MachineDefaults.Loaded }["a"] as MachineDefaults.Loaded
        val stretch = connection.readyStretch.value

        daemon.defaultSettings = daemon.defaultSettings.replace(""""autonomyLevel":"high"""", """"autonomyLevel":"low"""")
        checkNotNull(daemon.socket).close(1000, null)
        withTimeout(10_000) { connection.readyStretch.first { it > stretch } }

        val reloaded = editor.state.await { (it["a"] as? MachineDefaults.Loaded)?.let { loaded -> loaded.source !== before.source && loaded.live } == true }["a"] as MachineDefaults.Loaded
        assertEquals("low", reloaded.settings.autonomyLevel)

        editor.write(reloaded.source, DefaultsWrite(DefaultField.Autonomy, "medium"))
        val saved = editor.state.await { (it["a"] as? MachineDefaults.Loaded)?.let { loaded -> loaded.saving == null && loaded.settings.autonomyLevel == "medium" } == true }["a"] as MachineDefaults.Loaded
        assertNull(saved.refused)
    }

    @Test
    fun aDaemonRejectionStillShowsAfterTheSameConnectionReconnects() = runBlocking {
        val dispatcher = GatedDispatcher(Dispatchers.Default)
        val editorScope = CoroutineScope(SupervisorJob() + dispatcher)
        try {
            val daemon = ScriptedDaemon(
                "[]",
                errors = mapOf("daemon.update_session_defaults" to """{"code":-32602,"message":"Invalid session defaults request."}"""),
            )
            val connection = daemons.connect(daemon, sockets = 2)
            val connections = MutableStateFlow(mapOf("a" to connection))
            val editor = SessionDefaultsEditor(editorScope, connections, syntheticCredentials)
            editor.load("a")
            val before = editor.state.await { it["a"] is MachineDefaults.Loaded }["a"] as MachineDefaults.Loaded
            val stretch = connection.readyStretch.value

            val sawWrite = CountDownLatch(1)
            val sendRejection = CountDownLatch(1)
            daemon.deferUntil = { method, _ ->
                if (method == "daemon.update_session_defaults") {
                    sawWrite.countDown()
                    sendRejection
                } else {
                    null
                }
            }

            editor.write(before.source, DefaultsWrite(DefaultField.Autonomy, "low"))
            assertTrue("daemon never received update_session_defaults", sawWrite.await(5, TimeUnit.SECONDS))

            val resumedWithError = CountDownLatch(1)
            dispatcher.pause(resumedWithError)
            sendRejection.countDown()
            assertTrue("editor never received the daemon's rejection", resumedWithError.await(5, TimeUnit.SECONDS))

            daemon.defaultSettings = daemon.defaultSettings.replace(""""reasoningEffort":"high"""", """"reasoningEffort":"low"""")
            checkNotNull(daemon.socket).close(1000, null)
            withTimeout(10_000) { connection.readyStretch.first { it > stretch } }
            dispatcher.release()

            val after = editor.state.await {
                (it["a"] as? MachineDefaults.Loaded)?.let { loaded -> loaded.source !== before.source && loaded.live && loaded.saving == null } == true
            }["a"] as MachineDefaults.Loaded
            assertEquals("low", after.settings.reasoningEffort)
            assertEquals("high", after.settings.autonomyLevel)
            assertEquals(Refusal.Refused(DefaultField.Autonomy, "Invalid session defaults request."), after.refused)
        } finally {
            dispatcher.release()
            editorScope.cancel()
        }
    }

    private class GatedDispatcher(private val delegate: CoroutineDispatcher) : CoroutineDispatcher() {
        private val lock = Any()
        private var paused = false
        private var onQueued: CountDownLatch? = null
        private val queued = ArrayDeque<Pair<CoroutineContext, Runnable>>()

        fun pause(latch: CountDownLatch) = synchronized(lock) {
            paused = true
            onQueued = latch
        }

        fun release() {
            val pending = synchronized(lock) {
                paused = false
                onQueued = null
                queued.toList().also { queued.clear() }
            }
            pending.forEach { (context, block) -> delegate.dispatch(context, block) }
        }

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            val latch = synchronized(lock) {
                if (!paused) null else {
                    queued += context to block
                    onQueued
                }
            }
            if (latch != null) latch.countDown() else delegate.dispatch(context, block)
        }
    }
}
