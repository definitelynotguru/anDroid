package dev.parthd.android.settings

import dev.parthd.android.MachineId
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
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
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
        var editor: SessionDefaultsEditor? = null
        val auth = AuthController(
            MemoryVault(Credential.ApiKey("old-key")),
            WorkOsAuth(OkHttpClient()),
            validate = {},
            scope = scope,
            lifecycle = object : dev.parthd.android.auth.AccountLifecycle {
                override fun onSignedIn(credential: Credential, credentials: dev.parthd.android.auth.CredentialSource, restored: Boolean, commitAuth: () -> Unit): Boolean {
                    commitAuth()
                    editor = SessionDefaultsEditor(scope, MutableStateFlow(mapOf(MachineId("a") to connection)))
                    return true
                }

                override fun onSignOut() {
                    editor?.close()
                }
            },
        )
        val active = checkNotNull(editor)
        active.load(MachineId("a"))
        val loaded = active.state.await { it[MachineId("a")] is MachineDefaults.Loaded }[MachineId("a")] as MachineDefaults.Loaded
        assertEquals("m1", loaded.settings.modelId)
        assertEquals(listOf("m1", "m3"), loaded.models.map { it.id })

        auth.signOut()
        assertEquals(emptyMap<MachineId, MachineDefaults>(), active.state.value)
    }

    @Test
    fun aPickOnAComputerWithNoConnectionSendsNothingAndSaysSo() = runBlocking {
        val daemon = ScriptedDaemon("[]")
        val connections = MutableStateFlow(mapOf(MachineId("a") to daemons.connect(daemon)))
        val editor = SessionDefaultsEditor(scope, connections)
        editor.load(MachineId("a"))
        val loaded = editor.state.await { it[MachineId("a")] is MachineDefaults.Loaded }[MachineId("a")] as MachineDefaults.Loaded
        connections.value = emptyMap()
        editor.write(loaded.source, DefaultsWrite(DefaultField.Autonomy, "low"))

        val after = editor.state.value[MachineId("a")] as MachineDefaults.Loaded
        assertEquals(Refusal.Disconnected(DefaultField.Autonomy), after.refused)
        assertNull(after.saving)
        assertEquals("high", after.settings.autonomyLevel)
        assertEquals(0, daemon.calls.count { it.first == "daemon.update_session_defaults" })
    }

    @Test
    fun aFailedRereadAfterUpdateKeepsPreviousSettingsAndReportsRefusal() = runBlocking {
        val daemon = ScriptedDaemon("[]")
        val connections = MutableStateFlow(mapOf(MachineId("a") to daemons.connect(daemon)))
        val editor = SessionDefaultsEditor(scope, connections)
        editor.load(MachineId("a"))
        val loaded = editor.state.await { it[MachineId("a")] is MachineDefaults.Loaded }[MachineId("a")] as MachineDefaults.Loaded

        daemon.answers = mapOf("daemon.update_session_defaults" to """{"success":true}""")
        daemon.errors = mapOf("daemon.get_default_settings" to """{"code":-32000,"message":"reread failed"}""")
        editor.write(loaded.source, DefaultsWrite(DefaultField.Autonomy, "low"))

        val after = editor.state.await {
            val cur = it[MachineId("a")] as? MachineDefaults.Loaded
            cur != null && cur.saving == null && cur.refused != null
        }[MachineId("a")] as MachineDefaults.Loaded
        assertEquals("high", after.settings.autonomyLevel)
        assertNull(after.saving)
        assertEquals(Refusal.Refused(DefaultField.Autonomy, "reread failed"), after.refused)
    }

    @Test
    fun aRefreshAfterSignOutOverAConnectionStillReadySendsNothingAndKeepsNothing() = runBlocking {
        val old = ScriptedDaemon("[]")
        // The old account's connection stays Ready after sign-out, testing closed SessionDefaultsEditor isolation directly.
        val connections = MutableStateFlow(mapOf(MachineId("a") to daemons.connect(old)))
        var current: SessionDefaultsEditor? = null
        val signedIn = CompletableDeferred<SessionDefaultsEditor>()
        var first = true
        val auth = AuthController(
            MemoryVault(Credential.ApiKey("old-key")),
            WorkOsAuth(OkHttpClient()),
            validate = {},
            scope = scope,
            lifecycle = object : dev.parthd.android.auth.AccountLifecycle {
                override fun onSignedIn(credential: Credential, credentials: dev.parthd.android.auth.CredentialSource, restored: Boolean, commitAuth: () -> Unit): Boolean {
                    commitAuth()
                    val created = SessionDefaultsEditor(scope, connections)
                    current = created
                    if (!first) signedIn.complete(created)
                    first = false
                    return true
                }

                override fun onSignOut() {
                    current?.close()
                }
            },
        )
        val oldEditor = checkNotNull(current)
        oldEditor.load(MachineId("a"))
        oldEditor.state.await { it[MachineId("a")] is MachineDefaults.Loaded }
        val readsBefore = old.calls.count { it.first == "daemon.get_default_settings" }

        auth.signOut()
        connections.value = connections.value + (MachineId("b") to daemons.connect(ScriptedDaemon("[]")))
        oldEditor.load(MachineId("a"))
        assertEquals(emptyMap<MachineId, MachineDefaults>(), oldEditor.state.value)

        auth.signInWithApiKey("new-key")
        val nextEditor = withTimeout(5_000) { signedIn.await() }
        val fresh = ScriptedDaemon("[]")
        connections.value = mapOf(MachineId("c") to daemons.connect(fresh))
        nextEditor.load(MachineId("c"))
        nextEditor.state.await { it[MachineId("c")] is MachineDefaults.Loaded }
        assertEquals(readsBefore, old.calls.count { it.first == "daemon.get_default_settings" })
        assertEquals(setOf(MachineId("c")), nextEditor.state.value.keys)
    }

    @Test
    fun aSocketThatDropsAndComesBackOnTheSameConnectionReadsTheDefaultsAgain() = runBlocking {
        val daemon = ScriptedDaemon("[]")
        val first = daemons.connect(daemon, sockets = 2)
        val connections = MutableStateFlow(mapOf(MachineId("a") to first))
        val editor = SessionDefaultsEditor(scope, connections)
        editor.load(MachineId("a"))
        val before = editor.state.await { it[MachineId("a")] is MachineDefaults.Loaded }[MachineId("a")] as MachineDefaults.Loaded

        connections.value = emptyMap()
        editor.state.await { (it[MachineId("a")] as? MachineDefaults.Loaded)?.live == false }
        // Changed on the computer while the phone was away.
        daemon.defaultSettings = daemon.defaultSettings.replace(""""autonomyLevel":"high"""", """"autonomyLevel":"low"""")
        checkNotNull(daemon.socket).close(1000, null)
        val second = withTimeout(10_000) { first.connection.readyStretch.first { it != null && it !== first } }!!
        connections.value = mapOf(MachineId("a") to second)

        val after = editor.state.await { (it[MachineId("a")] as? MachineDefaults.Loaded)?.settings?.autonomyLevel == "low" }[MachineId("a")] as MachineDefaults.Loaded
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
        val first = daemons.connect(daemon, sockets = 2)
        val connections = MutableStateFlow(mapOf(MachineId("a") to first))
        val editor = SessionDefaultsEditor(scope, connections)
        editor.load(MachineId("a"))
        val before = editor.state.await { it[MachineId("a")] is MachineDefaults.Loaded }[MachineId("a")] as MachineDefaults.Loaded

        daemon.defaultSettings = daemon.defaultSettings.replace(""""autonomyLevel":"high"""", """"autonomyLevel":"low"""")
        checkNotNull(daemon.socket).close(1000, null)
        val second = withTimeout(10_000) { first.connection.readyStretch.first { it != null && it !== first } }!!
        connections.value = mapOf(MachineId("a") to second)

        val reloaded = editor.state.await { (it[MachineId("a")] as? MachineDefaults.Loaded)?.let { loaded -> loaded.source !== before.source && loaded.live } == true }[MachineId("a")] as MachineDefaults.Loaded
        assertEquals("low", reloaded.settings.autonomyLevel)

        editor.write(reloaded.source, DefaultsWrite(DefaultField.Autonomy, "medium"))
        val saved = editor.state.await { (it[MachineId("a")] as? MachineDefaults.Loaded)?.let { loaded -> loaded.saving == null && loaded.settings.autonomyLevel == "medium" } == true }[MachineId("a")] as MachineDefaults.Loaded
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
            val first = daemons.connect(daemon, sockets = 2)
            val connections = MutableStateFlow(mapOf(MachineId("a") to first))
            val editor = SessionDefaultsEditor(editorScope, connections)
            editor.load(MachineId("a"))
            val before = editor.state.await { it[MachineId("a")] is MachineDefaults.Loaded }[MachineId("a")] as MachineDefaults.Loaded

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
            val second = withTimeout(10_000) { first.connection.readyStretch.first { it != null && it !== first } }!!
            connections.value = mapOf(MachineId("a") to second)
            dispatcher.release()

            val after = editor.state.await {
                (it[MachineId("a")] as? MachineDefaults.Loaded)?.let { loaded -> loaded.source !== before.source && loaded.live && loaded.saving == null } == true
            }[MachineId("a")] as MachineDefaults.Loaded
            assertEquals("low", after.settings.reasoningEffort)
            assertEquals("high", after.settings.autonomyLevel)
            assertEquals(Refusal.Refused(DefaultField.Autonomy, "Invalid session defaults request."), after.refused)
        } finally {
            dispatcher.release()
            editorScope.cancel()
        }
    }

    @Test
    fun aSingleMachineReconnectLeavesOtherLoadedMachinesUntouched() = runBlocking {
        val daemonA = ScriptedDaemon("[]")
        val daemonB = ScriptedDaemon("[]")
        val stretchA = daemons.connect(daemonA, sockets = 2)
        val stretchB = daemons.connect(daemonB, sockets = 2)
        val connections = MutableStateFlow(mapOf(MachineId("a") to stretchA, MachineId("b") to stretchB))
        val editor = SessionDefaultsEditor(scope, connections)
        editor.load(MachineId("a"))
        editor.load(MachineId("b"))
        val beforeA = editor.state.await { it[MachineId("a")] is MachineDefaults.Loaded }[MachineId("a")] as MachineDefaults.Loaded
        val beforeB = editor.state.await { it[MachineId("b")] is MachineDefaults.Loaded }[MachineId("b")] as MachineDefaults.Loaded
        val readsB = daemonB.calls.count { it.first == "daemon.get_default_settings" }

        daemonA.defaultSettings = daemonA.defaultSettings.replace(""""autonomyLevel":"high"""", """"autonomyLevel":"low"""")
        checkNotNull(daemonA.socket).close(1000, null)
        val nextA = withTimeout(10_000) { stretchA.connection.readyStretch.first { it != null && it !== stretchA } }!!
        connections.value = mapOf(MachineId("a") to nextA, MachineId("b") to stretchB)

        val reloadedA = editor.state.await { (it[MachineId("a")] as? MachineDefaults.Loaded)?.let { loaded -> loaded.source !== beforeA.source && loaded.live } == true }[MachineId("a")] as MachineDefaults.Loaded
        assertEquals("low", reloadedA.settings.autonomyLevel)
        val afterB = editor.state.value[MachineId("b")] as MachineDefaults.Loaded
        assertSame(beforeB.source, afterB.source)
        assertTrue(afterB.live)
        assertEquals(readsB, daemonB.calls.count { it.first == "daemon.get_default_settings" })
    }

    @Test
    fun aFailedReloadAfterSameConnectionReconnectKeepsOldValuesAndRecoversOnRetry() = runBlocking {
        val daemon = ScriptedDaemon("[]")
        val first = daemons.connect(daemon, sockets = 2)
        val connections = MutableStateFlow(mapOf(MachineId("a") to first))
        val editor = SessionDefaultsEditor(scope, connections)
        editor.load(MachineId("a"))
        val before = editor.state.await { it[MachineId("a")] is MachineDefaults.Loaded }[MachineId("a")] as MachineDefaults.Loaded

        daemon.failing = setOf("daemon.get_default_settings")
        checkNotNull(daemon.socket).close(1000, null)
        val second = withTimeout(10_000) { first.connection.readyStretch.first { it != null && it !== first } }!!
        connections.value = mapOf(MachineId("a") to second)

        val failed = editor.state.await { (it[MachineId("a")] as? MachineDefaults.Loaded)?.refreshFailed != null }[MachineId("a")] as MachineDefaults.Loaded
        assertSame(before.source, failed.source)
        assertFalse(failed.live)
        assertEquals("high", failed.settings.autonomyLevel)
        assertNotNull(failed.refreshFailed)

        daemon.failing = emptySet()
        daemon.defaultSettings = daemon.defaultSettings.replace(""""autonomyLevel":"high"""", """"autonomyLevel":"low"""")
        editor.load(MachineId("a"))
        val recovered = editor.state.await { (it[MachineId("a")] as? MachineDefaults.Loaded)?.let { loaded -> loaded.source !== before.source && loaded.live } == true }[MachineId("a")] as MachineDefaults.Loaded
        assertEquals("low", recovered.settings.autonomyLevel)
        assertNull(recovered.refreshFailed)
    }

    @Test
    fun aFailedAutoReloadIsNotRepeatedOnSameStretchAndReloadsOnNewStretch() = runBlocking {
        val dispatcher = Dispatchers.Default.limitedParallelism(1)
        val editorScope = CoroutineScope(SupervisorJob() + dispatcher)
        try {
            val daemon = ScriptedDaemon("[]")
            val first = daemons.connect(daemon, sockets = 3)
            val connections = MutableStateFlow(mapOf(MachineId("a") to first))
            val editor = SessionDefaultsEditor(editorScope, connections)
            editor.load(MachineId("a"))
            val before = editor.state.await { it[MachineId("a")] is MachineDefaults.Loaded }[MachineId("a")] as MachineDefaults.Loaded

            daemon.failing = setOf("daemon.get_default_settings")
            checkNotNull(daemon.socket).close(1000, null)
            val second = withTimeout(10_000) { first.connection.readyStretch.first { it != null && it !== first } }!!
            connections.value = mapOf(MachineId("a") to second)
            editor.state.await { (it[MachineId("a")] as? MachineDefaults.Loaded)?.refreshFailed != null }
            val readsAfterFailure = daemon.calls.count { it.first == "daemon.get_default_settings" }

            val otherDaemon = ScriptedDaemon("[]")
            val other = daemons.connect(otherDaemon)
            connections.value = mapOf(MachineId("a") to second, MachineId("b") to other)
            editor.load(MachineId("b"))
            editor.state.await { it[MachineId("b")] is MachineDefaults.Loaded }
            connections.value = mapOf(MachineId("a") to second)
            editor.state.await { (it[MachineId("b")] as? MachineDefaults.Loaded)?.live == false }
            // Two FIFO turns on the single-threaded dispatcher ensure reconnected() and any launched startLoad enter calls.withLock.
            repeat(2) { withContext(dispatcher) {} }

            otherDaemon.defaultSettings = otherDaemon.defaultSettings.replace(""""autonomyLevel":"high"""", """"autonomyLevel":"medium"""")
            connections.value = mapOf(MachineId("a") to second, MachineId("b") to other)
            editor.state.await { (it[MachineId("b")] as? MachineDefaults.Loaded)?.live == true }
            repeat(2) { withContext(dispatcher) {} }
            editor.load(MachineId("b"))
            editor.state.await { (it[MachineId("b")] as? MachineDefaults.Loaded)?.settings?.autonomyLevel == "medium" }
            assertEquals(readsAfterFailure, daemon.calls.count { it.first == "daemon.get_default_settings" })

            daemon.failing = emptySet()
            daemon.defaultSettings = daemon.defaultSettings.replace(""""autonomyLevel":"high"""", """"autonomyLevel":"low"""")
            checkNotNull(daemon.socket).close(1000, null)
            val third = withTimeout(10_000) { first.connection.readyStretch.first { it != null && it !== second } }!!
            connections.value = mapOf(MachineId("a") to third)

            val recovered = editor.state.await {
                (it[MachineId("a")] as? MachineDefaults.Loaded)?.let { loaded ->
                    loaded.source !== before.source && loaded.live && loaded.refreshFailed == null
                } == true
            }[MachineId("a")] as MachineDefaults.Loaded
            assertEquals("low", recovered.settings.autonomyLevel)
            assertEquals(readsAfterFailure + 1, daemon.calls.count { it.first == "daemon.get_default_settings" })
        } finally {
            editorScope.cancel()
        }
    }

    @Test
    fun aFirstLoadDuringDropRecoversAutomaticallyWhenTheReplacementStretchArrives() = runBlocking {
        val daemon = ScriptedDaemon("[]")
        val first = daemons.connect(daemon, sockets = 2)
        val connections = MutableStateFlow(mapOf(MachineId("a") to first))
        val editor = SessionDefaultsEditor(scope, connections)

        checkNotNull(daemon.socket).close(1000, null)
        withTimeout(10_000) { first.connection.readyStretch.first { it !== first && !first.isActive } }
        editor.load(MachineId("a"))
        assertEquals(MachineDefaults.Loading, editor.state.value[MachineId("a")])

        val second = withTimeout(10_000) { first.connection.readyStretch.first { it != null && it !== first } }!!
        connections.value = mapOf(MachineId("a") to second)
        val loaded = editor.state.await { it[MachineId("a")] is MachineDefaults.Loaded }[MachineId("a")] as MachineDefaults.Loaded
        assertTrue(loaded.live)
        assertEquals("m1", loaded.settings.modelId)
    }

    @Test
    fun aSuccessfulWriteAcrossASameConnectionReconnectReloadsFromTheNewStretch() = runBlocking {
        val dispatcher = GatedDispatcher(Dispatchers.Default)
        val editorScope = CoroutineScope(SupervisorJob() + dispatcher)
        try {
            val daemon = ScriptedDaemon("[]")
            daemon.answerFor = { method, _ ->
                """{"success":true,"defaults":{"modelId":"m1","reasoningEffort":"high","autonomyLevel":"low","availableAutonomyLevels":["off","low","medium","high"]}}"""
                    .takeIf { method == "daemon.update_session_defaults" }
            }
            val first = daemons.connect(daemon, sockets = 2)
            val connections = MutableStateFlow(mapOf(MachineId("a") to first))
            val editor = SessionDefaultsEditor(editorScope, connections)
            editor.load(MachineId("a"))
            val before = editor.state.await { it[MachineId("a")] is MachineDefaults.Loaded }[MachineId("a")] as MachineDefaults.Loaded

            val sawWrite = CountDownLatch(1)
            val sendSuccess = CountDownLatch(1)
            daemon.deferUntil = { method, _ ->
                if (method == "daemon.update_session_defaults") {
                    sawWrite.countDown()
                    sendSuccess
                } else {
                    null
                }
            }

            editor.write(before.source, DefaultsWrite(DefaultField.Autonomy, "low"))
            assertTrue("daemon never received update_session_defaults", sawWrite.await(5, TimeUnit.SECONDS))

            val resumedWithAnswer = CountDownLatch(1)
            dispatcher.pause(resumedWithAnswer)
            sendSuccess.countDown()
            assertTrue("editor never received the write answer", resumedWithAnswer.await(5, TimeUnit.SECONDS))

            daemon.defaultSettings = daemon.defaultSettings
                .replace(""""autonomyLevel":"high"""", """"autonomyLevel":"low"""")
                .replace(""""reasoningEffort":"high"""", """"reasoningEffort":"medium"""")
            checkNotNull(daemon.socket).close(1000, null)
            val second = withTimeout(10_000) { first.connection.readyStretch.first { it != null && it !== first } }!!
            connections.value = mapOf(MachineId("a") to second)
            dispatcher.release()

            val after = editor.state.await {
                (it[MachineId("a")] as? MachineDefaults.Loaded)?.let { loaded -> loaded.source !== before.source && loaded.live && loaded.saving == null } == true
            }[MachineId("a")] as MachineDefaults.Loaded
            assertEquals("low", after.settings.autonomyLevel)
            assertEquals("medium", after.settings.reasoningEffort)
            assertNull(after.refused)
        } finally {
            dispatcher.release()
            editorScope.cancel()
        }
    }

    @Test
    fun aFirstReadThatFinishesWhileTheMachineIsOfflineReloadsOnReconnect() = runBlocking {
        val daemonA = ScriptedDaemon("[]")
        val daemonB = ScriptedDaemon("[]")
        val sawRead = CountDownLatch(1)
        val releaseRead = CountDownLatch(1)
        daemonA.deferUntil = { method, _ ->
            if (method == "daemon.get_default_settings") {
                sawRead.countDown()
                releaseRead
            } else {
                null
            }
        }
        val connA = daemons.connect(daemonA)
        val connB = daemons.connect(daemonB)
        val connections = MutableStateFlow(mapOf(MachineId("a") to connA, MachineId("b") to connB))
        val editor = SessionDefaultsEditor(scope, connections)

        editor.load(MachineId("a"))
        assertTrue("daemon never received the first get_default_settings", sawRead.await(5, TimeUnit.SECONDS))
        assertEquals(MachineDefaults.Loading, editor.state.value[MachineId("a")])

        connections.value = mapOf(MachineId("b") to connB)
        releaseRead.countDown()
        // Loading b queues behind a's read on the editor's call mutex, so b reaching Loaded guarantees a's first read finished while absent.
        editor.load(MachineId("b"))
        editor.state.await { it[MachineId("b")] is MachineDefaults.Loaded }

        daemonA.deferUntil = { _, _ -> null }
        val reconnected = daemons.connect(daemonA)
        connections.value = mapOf(MachineId("a") to reconnected, MachineId("b") to connB)

        val loaded = editor.state.await { it[MachineId("a")] is MachineDefaults.Loaded }[MachineId("a")] as MachineDefaults.Loaded
        assertEquals("m1", loaded.settings.modelId)
        assertTrue(loaded.live)
    }

    @Test
    fun aFailedFirstReadReloadsAutomaticallyOnReconnect() = runBlocking {
        val daemon = ScriptedDaemon("[]")
        daemon.failing = setOf("daemon.get_default_settings")
        val first = daemons.connect(daemon)
        val connections = MutableStateFlow(mapOf(MachineId("a") to first))
        val editor = SessionDefaultsEditor(scope, connections)

        editor.load(MachineId("a"))
        editor.state.await { it[MachineId("a")] is MachineDefaults.Failed }

        daemon.failing = emptySet()
        val reconnected = daemons.connect(daemon)
        connections.value = mapOf(MachineId("a") to reconnected)

        val loaded = editor.state.await { it[MachineId("a")] is MachineDefaults.Loaded }[MachineId("a")] as MachineDefaults.Loaded
        assertEquals("m1", loaded.settings.modelId)
        assertTrue(loaded.live)
    }

    @Test
    fun aFirstReadReplacedBeforeItRunsReloadsOnTheNewConnection() = runBlocking {
        val dispatcher = GatedDispatcher(Dispatchers.Default)
        val editorScope = CoroutineScope(SupervisorJob() + dispatcher)
        try {
            val firstDaemon = ScriptedDaemon("[]")
            val replacementDaemon = ScriptedDaemon("[]")
            replacementDaemon.defaultSettings = replacementDaemon.defaultSettings.replace(""""modelId":"m1"""", """"modelId":"m2"""")
            val first = daemons.connect(firstDaemon)
            val replacement = daemons.connect(replacementDaemon)
            val connections = MutableStateFlow(mapOf(MachineId("a") to first))
            val editor = SessionDefaultsEditor(editorScope, connections)

            val queued = CountDownLatch(1)
            dispatcher.pause(queued)
            editor.load(MachineId("a"))
            assertTrue("first read coroutine was never queued", queued.await(5, TimeUnit.SECONDS))
            assertEquals(MachineDefaults.Loading, editor.state.value[MachineId("a")])

            connections.value = mapOf(MachineId("a") to replacement)
            dispatcher.release()

            val loaded = editor.state.await { it[MachineId("a")] is MachineDefaults.Loaded }[MachineId("a")] as MachineDefaults.Loaded
            assertEquals("m2", loaded.settings.modelId)
            assertTrue(loaded.live)
            assertEquals(0, firstDaemon.calls.count { it.first == "daemon.get_default_settings" })
            assertEquals(1, replacementDaemon.calls.count { it.first == "daemon.get_default_settings" })
        } finally {
            dispatcher.release()
            editorScope.cancel()
        }
    }

    @Test
    fun aStaleWriteAfterCloseSendsNothingAndKeepsStateEmpty() = runBlocking {
        val daemon = ScriptedDaemon("[]")
        val connections = MutableStateFlow(mapOf(MachineId("a") to daemons.connect(daemon)))
        val editor = SessionDefaultsEditor(scope, connections)
        editor.load(MachineId("a"))
        val loaded = editor.state.await { it[MachineId("a")] is MachineDefaults.Loaded }[MachineId("a")] as MachineDefaults.Loaded

        editor.close()
        editor.write(loaded.source, DefaultsWrite(DefaultField.Autonomy, "low"))
        delay(200)

        assertEquals(emptyMap<MachineId, MachineDefaults>(), editor.state.value)
        assertEquals(0, daemon.calls.count { it.first == "daemon.update_session_defaults" })
    }

    @Test
    fun aPickAgainstAStaleSourceWhileAReplacementReadIsInFlightPublishesDisconnected() = runBlocking {
        val firstDaemon = ScriptedDaemon("[]")
        val replacementDaemon = ScriptedDaemon("[]")
        val sawReplacementRead = CountDownLatch(1)
        val releaseReplacementRead = CountDownLatch(1)
        replacementDaemon.deferUntil = { method, _ ->
            if (method == "daemon.get_default_settings") {
                sawReplacementRead.countDown()
                releaseReplacementRead
            } else {
                null
            }
        }
        val connections = MutableStateFlow(mapOf(MachineId("a") to daemons.connect(firstDaemon)))
        val editor = SessionDefaultsEditor(scope, connections)
        editor.load(MachineId("a"))
        val loaded = editor.state.await { it[MachineId("a")] is MachineDefaults.Loaded }[MachineId("a")] as MachineDefaults.Loaded

        connections.value = mapOf(MachineId("a") to daemons.connect(replacementDaemon))
        assertTrue("replacement read never started", sawReplacementRead.await(5, TimeUnit.SECONDS))

        editor.write(loaded.source, DefaultsWrite(DefaultField.Autonomy, "low"))
        val afterWrite = editor.state.value[MachineId("a")] as MachineDefaults.Loaded
        assertEquals(Refusal.Disconnected(DefaultField.Autonomy), afterWrite.refused)
        assertNull(afterWrite.saving)
        assertEquals(0, firstDaemon.calls.count { it.first == "daemon.update_session_defaults" })
        assertEquals(0, replacementDaemon.calls.count { it.first == "daemon.update_session_defaults" })

        releaseReplacementRead.countDown()
        val refreshed = editor.state.await {
            (it[MachineId("a")] as? MachineDefaults.Loaded)?.let { cur -> cur.source !== loaded.source && cur.live } == true
        }[MachineId("a")] as MachineDefaults.Loaded
        assertEquals(Refusal.Disconnected(DefaultField.Autonomy), refreshed.refused)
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
