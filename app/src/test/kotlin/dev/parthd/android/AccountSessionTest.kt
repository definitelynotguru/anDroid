package dev.parthd.android

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import dev.parthd.android.auth.AuthController
import dev.parthd.android.auth.AuthState
import dev.parthd.android.auth.Credential
import dev.parthd.android.auth.CredentialVault
import dev.parthd.android.auth.WorkOsAuth
import dev.parthd.android.auth.accountId
import dev.parthd.android.chat.ApprovalsBroker
import dev.parthd.android.chat.Attachment
import dev.parthd.android.chat.DaemonHarness
import dev.parthd.android.chat.DocumentKind
import dev.parthd.android.chat.FirstTurn
import dev.parthd.android.chat.FirstTurnPhase
import dev.parthd.android.chat.FirstTurnStorage
import dev.parthd.android.chat.FirstTurnStore
import dev.parthd.android.chat.ScriptedDaemon
import dev.parthd.android.machines.FolderChecks
import dev.parthd.android.machines.MachinePrefs
import dev.parthd.android.machines.MachinePrefsStorage
import dev.parthd.android.notify.Notifier
import dev.parthd.android.sessions.SessionStatus
import dev.parthd.android.sessions.SessionSummary
import dev.parthd.android.sessions.SessionsState
import dev.parthd.android.sessions.UnreadSessions
import dev.parthd.android.sessions.UnreadStorage
import dev.parthd.android.sessions.UnreadStore
import dev.parthd.android.sessions.groupProjects
import dev.parthd.android.sessions.summaries
import dev.parthd.android.auth.CredentialSource
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.util.Base64
import java.util.concurrent.atomic.AtomicBoolean

private class SessionTestVault(var saved: Credential? = null) : CredentialVault {
    override fun save(credential: Credential) {
        saved = credential
    }

    override fun load() = saved

    override fun clear() {
        saved = null
    }
}

private class SessionTestPrefs : MachinePrefsStorage {
    private val saved = linkedMapOf<MachineId, MachinePrefs>()

    override fun load(): Map<MachineId, MachinePrefs> = saved.toMap()

    override fun save(machineId: MachineId, prefs: MachinePrefs) {
        saved[machineId] = prefs
    }
}

private class RecordingServiceControl : Notifier.ServiceControl {
    val calls = mutableListOf<String>()

    override fun start() {
        calls += "start"
    }

    override fun stop(): Boolean {
        calls += "stop"
        return true
    }
}

@RunWith(RobolectricTestRunner::class)
class AccountSessionTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val server = MockWebServer()
    private val client = OkHttpClient()
    private var now = 1_790_000_000_000L
    private lateinit var baseUrl: String

    @Before
    fun setUp() {
        server.start()
        baseUrl = server.url("/").toString().removeSuffix("/")
    }

    @After
    fun tearDown() {
        scope.cancel()
        server.close()
    }

    private fun jwt(payload: String) =
        "h.${Base64.getUrlEncoder().withoutPadding().encodeToString(payload.toByteArray())}.s"

    private fun enqueue(code: Int, body: String) {
        server.enqueue(MockResponse.Builder().code(code).body(body).addHeader("Content-Type", "application/json").build())
    }

    private fun harness(
        vault: SessionTestVault,
        storage: AccountStorage = AccountStorage.memory(),
        serviceControl: RecordingServiceControl = RecordingServiceControl(),
    ): Pair<AuthController, AccountSessions> {
        val foreground = MutableStateFlow(false)
        val serviceHeld = MutableStateFlow(false)
        val tracker = Notifier.ServiceTracker(serviceControl)
        val sessions = AccountSessions(
            storage = storage,
            factory = { accountId, credentials ->
                AccountSession(
                    accountId = accountId,
                    context = context,
                    upstreamCredentials = credentials,
                    client = client,
                    storage = storage,
                    prefsStorage = SessionTestPrefs(),
                    foreground = foreground,
                    serviceHeld = serviceHeld,
                    serviceTracker = tracker,
                    baseUrl = baseUrl,
                )
            },
        )
        val auth = AuthController(
            vault = vault,
            workOs = WorkOsAuth(client, workOsBaseUrl = "$baseUrl/user_management", factoryBaseUrl = baseUrl, clock = { now }, sleep = {}),
            validate = {},
            scope = scope,
            clock = { now },
            lifecycle = sessions,
        )
        return auth to sessions
    }

    @Test
    fun signedOutLaunchClearsUnreadStoreSynchronouslyBeforeReturning() {
        val unread = UnreadStore(context)
        unread.save(setOf(SessionKey(MachineId("box"), "s1")))
        val storage = AccountStorage(firstTurns = FirstTurnStore(context), unread = unread)
        val (_, sessions) = harness(SessionTestVault(null), storage)

        assertNull(sessions.current.value)
        assertEquals(emptySet<SessionKey>(), unread.load())
    }

    @Test
    fun signOutClosesSessionSealsCredentialsAndIsolatesNextAccount() = runBlocking {
        val storage = AccountStorage.memory()
        storage.unread.save(setOf(SessionKey(MachineId("box"), "s1")))
        storage.firstTurns.save(listOf(FirstTurn("a1", "Secret prompt", "box", "/repo", phase = FirstTurnPhase.Refused("s1", "busy"))))
        val (auth, sessions) = harness(SessionTestVault(Credential.ApiKey("key-alpha")), storage)

        val sessionA = checkNotNull(sessions.current.value)
        assertEquals(Credential.ApiKey("key-alpha").accountId(), sessionA.accountId)
        assertTrue(sessionA.scope.isActive)
        assertEquals(Credential.ApiKey("key-alpha"), sessionA.credentials.freshCredential(false))
        assertEquals(1, sessionA.chats.turns.value.size)

        // Populate FolderChecks directly to verify sign-out wipes it inside the container.
        val daemons = DaemonHarness(ApprovalsBroker())
        try {
            val daemon = ScriptedDaemon("[]", answers = mapOf("daemon.validate_working_directory" to """{"isValid":true}"""))
            val folders = FolderChecks(sessionA.scope, MutableStateFlow(mapOf(MachineId("box") to daemons.connect(daemon))))
            folders.check(MachineId("box"), listOf("/secret/repo"))
            withTimeout(5_000) { folders.known.first { FolderKey(MachineId("box"), "/secret/repo") in it } }

            auth.signOut()
            assertNull("session must be null synchronously on signOut return", sessions.current.value)
            assertFalse("session scope must be cancelled", sessionA.scope.isActive)
            assertNull("closed session credentials must return null", sessionA.credentials.freshCredential(false))
            assertEquals(emptyList<FirstTurn>(), sessionA.chats.turns.value)
            assertEquals(emptyList<FirstTurn>(), storage.firstTurns.load())
            assertEquals(emptySet<SessionKey>(), storage.unread.load())
            assertEquals(emptyMap<FolderKey, Boolean>(), sessionA.folders.known.value)

            auth.signInWithApiKey("key-beta")
            val sessionB = withTimeout(5_000) { sessions.current.first { it != null }!! }
            assertNotSame(sessionA, sessionB)
            assertNotSame(sessionA.machines, sessionB.machines)
            assertNotSame(sessionA.chats, sessionB.chats)
            assertNotSame(sessionA.folders, sessionB.folders)
            assertNotSame(sessionA.approvals, sessionB.approvals)
            assertNotSame(sessionA.unread, sessionB.unread)
            assertNotSame(sessionA.search, sessionB.search)
            assertNotSame(sessionA.sessionDefaults, sessionB.sessionDefaults)
            assertNotSame(sessionA.workstreams, sessionB.workstreams)
            assertNotSame(sessionA.automations, sessionB.automations)
            assertNull("closed session A can never obtain session B's credential", sessionA.credentials.freshCredential(false))
            assertEquals(Credential.ApiKey("key-beta"), sessionB.credentials.freshCredential(false))
        } finally {
            daemons.close()
        }
    }

    @Test
    fun signOutRollsForwardWhenFirstTurnDiskCommitFailsAndBlocksNextAccountUntilPurgeSucceeds() = runBlocking {
        val allowCommit = AtomicBoolean(true)
        val prefsContext = RealisticPrefsContext(context, allowCommit)
        val firstTurnStore = FirstTurnStore(prefsContext)
        firstTurnStore.save(listOf(FirstTurn("a1", "Keep me", "box", "/repo", phase = FirstTurnPhase.Refused("s1", "busy"))))
        val storage = AccountStorage(firstTurns = firstTurnStore, unread = UnreadStorage.Memory(setOf(SessionKey(MachineId("box"), "s1"))))
        val vault = SessionTestVault(Credential.ApiKey("key-alpha"))
        val (auth, sessions) = harness(vault, storage)
        val sessionA = checkNotNull(sessions.current.value)

        allowCommit.set(false)
        auth.signOut()

        assertNull("sign-out rolls forward even when first-turn disk commit fails", sessions.current.value)
        assertFalse("session A scope cancels on sign-out", sessionA.scope.isActive)
        assertEquals(AuthState.SignedOut, auth.state.value)
        assertNull(vault.load())
        assertEquals(emptySet<SessionKey>(), storage.unread.load())

        // Next account cannot open while first-turn purge still fails on disk.
        auth.signInWithApiKey("key-beta")
        val failed = withTimeout(5_000) { auth.state.first { it is AuthState.Error || it is AuthState.SignedIn } }
        assertTrue("next account must not open while first-turn purge fails, got $failed", failed is AuthState.Error)
        assertNull(sessions.current.value)
        assertNull(vault.load())

        // Once disk recovers, next account purges leftover first turns durably and opens cleanly.
        allowCommit.set(true)
        auth.signInWithApiKey("key-beta")
        val sessionB = withTimeout(5_000) { sessions.current.first { it != null }!! }
        assertEquals(emptyList<FirstTurn>(), sessionB.chats.turns.value)
        assertEquals(emptyList<FirstTurn>(), FirstTurnStore(prefsContext.restart(AtomicBoolean(true))).load())
        sessionB.close(purgeStorage = false)
    }

    @Test
    fun credentialExpiryClosesSessionKeepsSameUserDraftsAndDropsForeignAccountDrafts() = runBlocking {
        val alphaJwt = jwt("""{"sub":"user-alpha","exp":1790000030}""")
        val betaJwt = jwt("""{"sub":"user-beta","exp":1790009999}""")
        val storage = AccountStorage.memory()
        storage.unread.save(setOf(SessionKey(MachineId("box"), "s1")))
        storage.firstTurns.save(listOf(FirstTurn("a1", "Alpha draft", "box", "/repo", phase = FirstTurnPhase.Refused("s1", "busy"))))
        val vault = SessionTestVault(Credential.WorkOs(alphaJwt, "refresh-alpha", now + 30_000))
        val (auth, sessions) = harness(vault, storage)
        val sessionA = checkNotNull(sessions.current.value)
        assertEquals(listOf("Alpha draft"), sessionA.chats.turns.value.map { it.text })

        enqueue(401, """{"error":"invalid_grant"}""")
        assertNull(auth.freshCredential(forceRefresh = false))

        assertNull("expiry closes the AccountSession", sessions.current.value)
        assertFalse(sessionA.scope.isActive)
        assertEquals(emptySet<SessionKey>(), storage.unread.load())
        assertEquals(listOf("Alpha draft"), storage.firstTurns.load().map { it.text })

        // Same user re-signs in: recovers draft.
        val sameUserReAuth = Credential.WorkOs(jwt("""{"sub":"user-alpha","exp":1790009999}"""), "refresh-2", Long.MAX_VALUE)
        sessions.onSignedIn(sameUserReAuth, auth)
        val sessionA2 = checkNotNull(sessions.current.value)
        assertEquals(listOf("Alpha draft"), sessionA2.chats.turns.value.map { it.text })

        // Different user signs in after expiry: drops alpha's draft.
        sessions.onExpired()
        sessions.onSignedIn(Credential.WorkOs(betaJwt, "refresh-beta", Long.MAX_VALUE), auth)
        val sessionB = checkNotNull(sessions.current.value)
        assertEquals(emptyList<FirstTurn>(), sessionB.chats.turns.value)
        assertEquals(emptyList<FirstTurn>(), storage.firstTurns.load())
    }

    @Test
    fun credentialExpiryPreservesComposerDraftsForSameAccountAndPurgesOnSwitchOrSignOut() = runBlocking {
        val alphaJwt = jwt("""{"sub":"user-alpha","exp":1790000030}""")
        val betaJwt = jwt("""{"sub":"user-beta","exp":1790009999}""")
        val key = SessionKey(MachineId("box"), "s1")
        val doc = Attachment.Document("d1", "notes.txt", DocumentKind.Text, "hello".toByteArray())
        val vault = SessionTestVault(Credential.WorkOs(alphaJwt, "refresh-alpha", now + 30_000))
        val (auth, sessions) = harness(vault)
        val sessionA1 = checkNotNull(sessions.current.value)
        sessionA1.drafts.put(key, "Unsent alpha thought", listOf(doc))

        enqueue(401, """{"error":"invalid_grant"}""")
        assertNull(auth.freshCredential(forceRefresh = false))
        assertNull(sessions.current.value)
        assertFalse("expiry retains alpha drafts until re-auth or sign-out", sessionA1.drafts.isClosed)

        val alphaReAuth = Credential.WorkOs(jwt("""{"sub":"user-alpha","exp":1790009999}"""), "refresh-2", Long.MAX_VALUE)
        assertTrue(sessions.onSignedIn(alphaReAuth, auth))
        val sessionA2 = checkNotNull(sessions.current.value)
        assertEquals("Unsent alpha thought", sessionA2.drafts.get(key).text)
        assertEquals(1, sessionA2.drafts.get(key).attachments.size)

        // Different account signing in after expiry closes and purges alpha's retained drafts.
        sessions.onExpired()
        assertTrue(sessions.onSignedIn(Credential.WorkOs(betaJwt, "refresh-beta", Long.MAX_VALUE), auth))
        val sessionB = checkNotNull(sessions.current.value)
        assertTrue(sessionA2.drafts.isClosed)
        assertTrue(sessionA2.drafts.get(key).isEmpty)
        assertTrue(sessionB.drafts.get(key).isEmpty)

        // Explicit sign-out after expiry also closes and purges retained drafts.
        sessionB.drafts.put(key, "Beta unsent draft")
        sessions.onExpired()
        sessions.onSignOut()
        assertTrue(sessionB.drafts.isClosed)
        assertTrue(sessionB.drafts.get(key).isEmpty)
        assertTrue(sessions.onSignedIn(Credential.WorkOs(betaJwt, "refresh-beta-2", Long.MAX_VALUE), auth))
        val sessionB2 = checkNotNull(sessions.current.value)
        assertTrue(sessionB2.drafts.get(key).isEmpty)
        sessionB2.close(purgeStorage = false)
    }

    @Test
    fun tokenRefreshKeepsSameAccountSessionAlive() = runBlocking {
        val initialJwt = jwt("""{"sub":"user-alpha","exp":1790000030}""")
        val refreshedJwt = jwt("""{"sub":"user-alpha","exp":1790007200}""")
        val vault = SessionTestVault(Credential.WorkOs(initialJwt, "old-refresh", now + 30_000))
        val (auth, sessions) = harness(vault)
        val sessionA = checkNotNull(sessions.current.value)

        enqueue(200, """{"access_token":"$refreshedJwt","refresh_token":"new-refresh"}""")
        val fresh = sessionA.credentials.freshCredential(forceRefresh = false)

        assertNotNull(fresh)
        assertEquals(refreshedJwt, (fresh as Credential.WorkOs).accessToken)
        assertSame("token refresh must not tear down AccountSession", sessionA, sessions.current.value)
        assertTrue(sessionA.scope.isActive)
    }

    @Test
    fun serviceTrackerIgnoresStaleOnDestroyAcrossSignOutAndNextAccountStart() {
        val service = RecordingServiceControl()
        val tracker = Notifier.ServiceTracker(service)

        tracker.start()
        tracker.stop()
        // Account B starts the service before Account A's async SessionsService.onDestroy runs.
        tracker.start()
        tracker.serviceEnded()
        tracker.stop()

        assertEquals(listOf("start", "stop", "start", "stop"), service.calls)
    }

    @Test
    fun signOutRollsForwardWhenUnreadDiskCommitFailsAndBlocksNextAccountUntilPurgeSucceeds() = runBlocking {
        val allowCommit = AtomicBoolean(true)
        val prefsContext = RealisticPrefsContext(context, allowCommit)
        val unreadStore = UnreadStore(prefsContext)
        unreadStore.save(setOf(SessionKey(MachineId("box"), "s1")))
        prefsContext.flushApplies()
        val storage = AccountStorage(firstTurns = FirstTurnStorage.Memory(), unread = unreadStore)
        val vault = SessionTestVault(Credential.ApiKey("key-alpha"))
        val (auth, sessions) = harness(vault, storage)
        val sessionA = checkNotNull(sessions.current.value)

        allowCommit.set(false)
        auth.signOut()

        assertNull("sign-out rolls forward even when unread disk commit fails", sessions.current.value)
        assertFalse("session A scope cancels on sign-out", sessionA.scope.isActive)
        assertEquals(AuthState.SignedOut, auth.state.value)
        assertNull(vault.load())

        auth.signInWithApiKey("key-beta")
        val failed = withTimeout(5_000) { auth.state.first { it is AuthState.Error || it is AuthState.SignedIn } }
        assertTrue("next account must not open while unread purge fails, got $failed", failed is AuthState.Error)
        assertNull(sessions.current.value)
        assertNull(vault.load())

        allowCommit.set(true)
        auth.signInWithApiKey("key-beta")
        val sessionB = withTimeout(5_000) { sessions.current.first { it != null }!! }
        assertEquals(emptySet<SessionKey>(), UnreadStore(prefsContext.restart(AtomicBoolean(true))).load())
        sessionB.close(purgeStorage = false)
    }

    @get:org.junit.Rule
    val compose = androidx.compose.ui.test.junit4.createComposeRule()

    @Test
    fun keyOnAccountIdPreservesSaveableStateAcrossRecreatedSessionAndResetsOnSignOut() {
        val (_, firstSessions) = harness(SessionTestVault(Credential.ApiKey("key-alpha")))
        val (_, restoredSessions) = harness(SessionTestVault(Credential.ApiKey("key-alpha")))
        val (_, otherSessions) = harness(SessionTestVault(Credential.ApiKey("key-beta")))
        val sessionA1 = checkNotNull(firstSessions.current.value)
        val sessionA2 = checkNotNull(restoredSessions.current.value)
        val sessionB = checkNotNull(otherSessions.current.value)
        assertNotSame(sessionA1, sessionA2)

        val active = androidx.compose.runtime.mutableStateOf<AccountSession?>(sessionA1)
        val restored = androidx.compose.ui.test.junit4.StateRestorationTester(compose)
        var writeDraft: ((String) -> Unit)? = null
        restored.setContent {
            val session = active.value
            if (session != null) {
                androidx.compose.runtime.key(session.accountId) {
                    val draft = androidx.compose.runtime.saveable.rememberSaveable { androidx.compose.runtime.mutableStateOf("") }
                    writeDraft = { draft.value = it }
                    androidx.compose.foundation.text.BasicText(draft.value)
                }
            }
        }
        compose.runOnIdle { checkNotNull(writeDraft)("kept across process death") }
        compose.waitForIdle()
        compose.onNode(androidx.compose.ui.test.hasText("kept across process death")).assertExists()

        // Process death constructs a new AccountSession for the same accountId.
        compose.runOnIdle { active.value = sessionA2 }
        restored.emulateSavedInstanceStateRestore()
        compose.onNode(androidx.compose.ui.test.hasText("kept across process death")).assertExists()

        // Account switch clears saved state.
        compose.runOnIdle { active.value = sessionB }
        compose.waitForIdle()
        compose.onNode(androidx.compose.ui.test.hasText("kept across process death")).assertDoesNotExist()
        sessionA1.close(purgeStorage = false)
        sessionA2.close(purgeStorage = false)
        sessionB.close(purgeStorage = false)
    }

    @Test
    fun signOutRollsForwardWhenStorageThrowsAndBlocksNextAccountUntilStorageRecovers() = runBlocking {
        var shouldThrow = false
        val throwingFirstTurns = object : FirstTurnStorage {
            override fun load(): List<FirstTurn> = emptyList()
            override fun save(turns: List<FirstTurn>): Boolean {
                if (shouldThrow) throw IllegalStateException("disk I/O failure")
                return true
            }
        }
        val storage = AccountStorage(firstTurns = throwingFirstTurns, unread = UnreadStorage.Memory(setOf(SessionKey(MachineId("box"), "s1"))))
        val vault = SessionTestVault(Credential.ApiKey("key-alpha"))
        val (auth, sessions) = harness(vault, storage)
        val sessionA = checkNotNull(sessions.current.value)

        shouldThrow = true
        auth.signOut()
        assertNull("sign-out rolls forward even when storage throws", sessions.current.value)
        assertFalse("session A scope cancels on sign-out", sessionA.scope.isActive)
        assertEquals(AuthState.SignedOut, auth.state.value)
        assertNull(vault.load())

        auth.signInWithApiKey("key-beta")
        val failed = withTimeout(5_000) { auth.state.first { it is AuthState.Error || it is AuthState.SignedIn } }
        assertTrue("next account must not open while storage throws, got $failed", failed is AuthState.Error)
        assertNull(sessions.current.value)
        assertNull(vault.load())

        shouldThrow = false
        auth.signInWithApiKey("key-beta")
        val sessionB = withTimeout(5_000) { sessions.current.first { it != null }!! }
        assertEquals(AuthState.SignedIn(Credential.ApiKey("key-beta")), auth.state.value)
        sessionB.close(purgeStorage = false)
    }

    @Test
    fun signOutWhenUnreadCommitFailsStillClearsSessionAndVaultAndBlocksNextOpenUntilUnreadPurges() = runBlocking {
        val allowUnreadCommit = AtomicBoolean(true)
        val prefsContext = RealisticPrefsContext(context, allowUnreadCommit)
        val firstTurns = FirstTurnStorage.Memory(
            listOf(FirstTurn("a1", "Fix the login race", "box", "/repo", phase = FirstTurnPhase.Refused("s1", "busy"))),
        )
        val unreadStore = UnreadStore(prefsContext)
        unreadStore.save(setOf(SessionKey(MachineId("box"), "s1")))
        prefsContext.flushApplies()
        val storage = AccountStorage(firstTurns = firstTurns, unread = unreadStore)
        val vault = SessionTestVault(Credential.ApiKey("key-alpha"))
        val (auth, sessions) = harness(vault, storage)
        val sessionA = checkNotNull(sessions.current.value)

        allowUnreadCommit.set(false)
        auth.signOut()

        assertNull(sessions.current.value)
        assertTrue(sessionA.isClosed)
        assertNull(vault.load())
        assertEquals(AuthState.SignedOut, auth.state.value)
        assertEquals(emptyList<FirstTurn>(), firstTurns.load())

        auth.signInWithApiKey("key-beta")
        val failed = withTimeout(5_000) { auth.state.first { it is AuthState.Error || it is AuthState.SignedIn } }
        assertTrue("next account must not open while unread purge fails, got $failed", failed is AuthState.Error)
        assertNull(sessions.current.value)

        allowUnreadCommit.set(true)
        auth.signInWithApiKey("key-beta")
        val sessionB = withTimeout(5_000) { sessions.current.first { it != null }!! }
        assertEquals(emptySet<SessionKey>(), UnreadStore(prefsContext.restart(AtomicBoolean(true))).load())
        sessionB.close(purgeStorage = false)
    }

    @Test
    fun failedAndroidSignOutCommitRollsForwardAndNextOpenPurgesLeftoversDurably(): Unit = runBlocking {
        val allowCommit = AtomicBoolean(true)
        val prefsContext = RealisticPrefsContext(context, allowCommit)
        val storage = AccountStorage.android(prefsContext)
        val alphaId = checkNotNull(Credential.ApiKey("key-alpha").accountId())
        storage.firstTurns.save(
            listOf(FirstTurn("a1", "Fix the login race", "box", "/repo", phase = FirstTurnPhase.Refused("s1", "busy"), accountId = alphaId)),
        )
        storage.unread.save(setOf(SessionKey(MachineId("box"), "s1")), accountId = alphaId)
        prefsContext.flushApplies()
        val vault = SessionTestVault(Credential.ApiKey("key-alpha"))
        val (auth, sessions) = harness(vault, storage)
        val sessionA = checkNotNull(sessions.current.value)

        allowCommit.set(false)
        auth.signOut()

        assertNull(sessions.current.value)
        assertTrue(sessionA.isClosed)
        assertEquals(AuthState.SignedOut, auth.state.value)
        assertNull(vault.load())

        allowCommit.set(true)
        auth.signInWithApiKey("key-beta")
        val sessionB = withTimeout(5_000) { sessions.current.first { it != null }!! }
        assertEquals(emptyList<FirstTurn>(), sessionB.chats.turns.value)
        sessionB.close(purgeStorage = false)

        val restartedStorage = AccountStorage.android(prefsContext.restart(AtomicBoolean(true)))
        assertEquals(emptyList<FirstTurn>(), restartedStorage.firstTurns.load())
        assertEquals(emptySet<SessionKey>(), restartedStorage.unread.load(alphaId))
    }

    @Test
    fun failedUnreadPurgeOnSwitchClosesOldSessionRefusesNewSessionUntilPurgeSucceedsAndNeverLeaksMarks(): Unit = runBlocking {
        val allowCommit = AtomicBoolean(true)
        val prefsContext = RealisticPrefsContext(context, allowCommit)
        val storage = AccountStorage.android(prefsContext)
        val vault = SessionTestVault(Credential.ApiKey("key-alpha"))
        val (auth, sessions) = harness(vault, storage)
        val sessionA = checkNotNull(sessions.current.value)
        storage.unread.save(setOf(SessionKey(MachineId("box"), "s1")), accountId = sessionA.accountId)
        prefsContext.flushApplies()

        allowCommit.set(false)
        assertFalse(sessions.onSignedIn(Credential.ApiKey("key-beta"), auth))
        assertTrue("old session must be closed", sessionA.isClosed)
        assertEquals(SessionsState.NoMachine, sessionA.unread.state.value)
        assertNull("new session must not open while unread purge fails", sessions.current.value)

        allowCommit.set(true)
        assertTrue(sessions.onSignedIn(Credential.ApiKey("key-beta"), auth))
        val sessionB = checkNotNull(sessions.current.value)
        assertNotSame(sessionA, sessionB)
        val betaList = MutableStateFlow<SessionsState>(
            SessionsState.Loaded(
                groupProjects(
                    listOf(
                        SessionSummary(
                            id = "s1",
                            machineId = MachineId("box"),
                            title = "Alpha session",
                            status = SessionStatus.Idle,
                            cwd = "/repo",
                            updatedAt = 100,
                        ),
                    ),
                    emptyMap(),
                ),
            ),
        )
        val betaUnread = UnreadSessions(sessionB.scope, betaList, MutableStateFlow(true), storage.unread, accountId = sessionB.accountId)
        assertEquals(SessionStatus.Idle, betaUnread.state.value.summaries().single().status)
        sessionB.close(purgeStorage = false)
    }

    @Test
    fun androidAccountStorageRecoversExistingFirstTurnsAcrossUpgradeAndClearsOnSignOut(): Unit = runBlocking {
        val alphaId = checkNotNull(Credential.ApiKey("key-alpha").accountId())
        val legacyStore = FirstTurnStore(context)
        legacyStore.save(
            listOf(FirstTurn("a1", "Recover across upgrade", "box", "/repo", phase = FirstTurnPhase.Refused("s1", "busy"), accountId = alphaId)),
        )
        val storage = AccountStorage.android(context)
        val (auth, sessions) = harness(SessionTestVault(Credential.ApiKey("key-alpha")), storage)
        val session = checkNotNull(sessions.current.value)

        assertEquals(listOf("Recover across upgrade"), session.chats.turns.value.map { it.text })
        auth.signOut()
        assertEquals(emptyList<FirstTurn>(), FirstTurnStore(context).load())
        assertEquals(emptyList<FirstTurn>(), storage.firstTurns.load())
    }

    @Test
    fun inFlightCredentialRefreshReturnsNullWhenSessionClosesConcurrently(): Unit = runBlocking {
        val alpha = Credential.ApiKey("key-alpha")
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Credential?>()
        val gatedUpstream = CredentialSource {
            started.complete(Unit)
            release.await()
        }
        val session = AccountSession(
            accountId = checkNotNull(alpha.accountId()),
            context = context,
            upstreamCredentials = gatedUpstream,
            client = client,
            storage = AccountStorage.memory(),
            prefsStorage = SessionTestPrefs(),
            foreground = MutableStateFlow(false),
            serviceHeld = MutableStateFlow(false),
            serviceTracker = Notifier.ServiceTracker(RecordingServiceControl()),
            baseUrl = baseUrl,
        )

        val pending = async { session.credentials.freshCredential(forceRefresh = true) }
        withTimeout(5_000) { started.await() }
        session.close(purgeStorage = false)
        release.complete(alpha)

        assertNull("credential returned after session close must be dropped", withTimeout(5_000) { pending.await() })
    }

    @Test
    fun androidAccountStorageRecoversExistingUnreadMarksAcrossUpgradeAndClearsOnSignOut(): Unit = runBlocking {
        val prefsContext = RealisticPrefsContext(context, AtomicBoolean(true))
        // Base f703b917 layout: unread marks live in the "unread" prefs file without an account tag.
        prefsContext.getSharedPreferences("unread", Context.MODE_PRIVATE)
            .edit()
            .putStringSet("sessions", setOf("box\ns1"))
            .commit()
        val storage = AccountStorage.android(prefsContext)
        val (auth, sessions) = harness(SessionTestVault(Credential.ApiKey("key-alpha")), storage)
        val session = checkNotNull(sessions.current.value)

        assertEquals(
            "upgrade from base unread file must keep existing unread marks for the restored account",
            setOf(SessionKey(MachineId("box"), "s1")),
            storage.unread.load(session.accountId),
        )
        auth.signOut()
        assertEquals(
            "sign-out must purge the legacy unread prefs file on disk",
            emptySet<String>(),
            prefsContext.restart().getSharedPreferences("unread", Context.MODE_PRIVATE).getStringSet("sessions", emptySet()),
        )
    }

    @Test
    fun signedOutUpgradeClearsLegacyUnreadFileAndBlocksLaterAdoption() = runBlocking {
        val allowCommit = AtomicBoolean(true)
        val prefsContext = RealisticPrefsContext(context, allowCommit)
        prefsContext.getSharedPreferences("unread", Context.MODE_PRIVATE)
            .edit()
            .putStringSet("sessions", setOf("box\ns1"))
            .commit()

        val storage = AccountStorage.android(prefsContext)
        val (_, sessions) = harness(SessionTestVault(null), storage)

        assertNull(sessions.current.value)
        assertEquals(
            "signed-out startup must purge legacy unread marks on disk",
            emptySet<String>(),
            prefsContext.restart().getSharedPreferences("unread", Context.MODE_PRIVATE).getStringSet("sessions", emptySet()),
        )

        // When signed-out startup clear fails on disk, a later sign-in must be refused until purge succeeds and never adopt untagged marks.
        val blockedContext = RealisticPrefsContext(context, AtomicBoolean(true))
        blockedContext.getSharedPreferences("unread", Context.MODE_PRIVATE)
            .edit()
            .putStringSet("sessions", setOf("box\ns1"))
            .commit()
        val denyCommit = AtomicBoolean(false)
        val blockedRestart = blockedContext.restart(allowCommit = denyCommit)
        val blockedStorage = AccountStorage.android(blockedRestart)
        val (blockedAuth, blockedSessions) = harness(SessionTestVault(null), blockedStorage)
        blockedAuth.signInWithApiKey("key-beta")
        val failed = withTimeout(5_000) { blockedAuth.state.first { it is AuthState.Error || it is AuthState.SignedIn } }
        assertTrue("sign-in must fail while legacy unread purge fails, got $failed", failed is AuthState.Error)
        assertNull(blockedSessions.current.value)

        denyCommit.set(true)
        blockedAuth.signInWithApiKey("key-beta")
        val sessionB = withTimeout(5_000) { blockedSessions.current.first { it != null }!! }
        assertEquals(emptySet<SessionKey>(), blockedStorage.unread.load(sessionB.accountId))
        sessionB.close(purgeStorage = false)
    }

    @Test
    fun failedSignOutCommitRollsForwardAndDoesNotLeakDraftsToNextAccountAfterRecovery(): Unit = runBlocking {
        val allowCommit = AtomicBoolean(true)
        val prefsContext = RealisticPrefsContext(context, allowCommit)
        val storage = AccountStorage.android(prefsContext)
        val alphaId = checkNotNull(Credential.ApiKey("key-alpha").accountId())
        storage.firstTurns.save(
            listOf(FirstTurn("a1", "Fix the login race", "box", "/repo", phase = FirstTurnPhase.Refused("s1", "busy"), accountId = alphaId)),
        )
        storage.unread.save(setOf(SessionKey(MachineId("box"), "s1")), accountId = alphaId)
        prefsContext.flushApplies()
        val vault = SessionTestVault(Credential.ApiKey("key-alpha"))
        val (auth, sessions) = harness(vault, storage)
        val sessionA = checkNotNull(sessions.current.value)

        allowCommit.set(false)
        auth.signOut()
        assertNull(sessions.current.value)
        assertTrue(sessionA.isClosed)
        assertEquals(AuthState.SignedOut, auth.state.value)
        assertNull(vault.load())

        // Disk recovers, B signs in and writes its own unread mark.
        allowCommit.set(true)
        auth.signInWithApiKey("key-beta")
        val sessionB = withTimeout(5_000) { sessions.current.first { it != null }!! }
        assertTrue(storage.unread.save(setOf(SessionKey(MachineId("box"), "s2")), accountId = sessionB.accountId))
        prefsContext.flushApplies()

        // Process restart reads strictly from persisted disk snapshots.
        val restartedStorage = AccountStorage.android(prefsContext.restart(AtomicBoolean(true)))
        val (_, restarted) = harness(SessionTestVault(checkNotNull(vault.load())), restartedStorage)
        val restoredB = checkNotNull(restarted.current.value)
        assertEquals(emptyList<FirstTurn>(), restoredB.chats.turns.value)
        assertEquals(setOf(SessionKey(MachineId("box"), "s2")), restartedStorage.unread.load(restoredB.accountId))
        restoredB.close(purgeStorage = false)
        sessionB.close(purgeStorage = false)
    }

    @Test
    fun refreshReturningDifferentSubExpiresSessionAndNeverExposesNewCredentialToOldAccount(): Unit = runBlocking {
        val alphaJwt = jwt("""{"sub":"user-alpha","exp":1790000030}""")
        val betaJwt = jwt("""{"sub":"user-beta","exp":1790007200}""")
        val vault = SessionTestVault(Credential.WorkOs(alphaJwt, "refresh-alpha", now + 30_000))
        val (auth, sessions) = harness(vault)
        val sessionA = checkNotNull(sessions.current.value)

        enqueue(200, """{"access_token":"$betaJwt","refresh_token":"refresh-beta"}""")
        val returned = sessionA.credentials.freshCredential(forceRefresh = false)

        assertNull("refresh returning a different sub must never return B's credential to A", returned)
        assertTrue("session A must close when refresh returns a different sub", sessionA.isClosed)
        assertFalse("session A scope must cancel on sub mismatch", sessionA.scope.isActive)
        assertNull("current session must be cleared on sub mismatch", sessions.current.value)
        assertNull("vault must be cleared on sub mismatch", vault.load())
        assertEquals(AuthState.Error("Your session expired. Sign in again."), auth.state.value)
        assertNull("later credential reads by A must stay null", sessionA.credentials.freshCredential(forceRefresh = true))
    }

    @Test
    fun failedPurgeAtSignedOutStartupRefusesSignInUntilPurgeSucceedsThenOpensCleanly(): Unit = runBlocking {
        val seedMode = java.util.concurrent.atomic.AtomicReference(CommitMode.SUCCEED)
        val seedContext = RealisticPrefsContext(context, seedMode)
        // Base pre-upgrade disk state: untagged unread mark and untagged first turn.
        seedContext.getSharedPreferences("unread", Context.MODE_PRIVATE)
            .edit()
            .putStringSet("sessions", setOf("box\ns1"))
            .commit()
        FirstTurnStore(seedContext).save(
            listOf(FirstTurn("a1", "Legacy draft", "box", "/repo", phase = FirstTurnPhase.Refused("s1", "busy"), accountId = null)),
        )

        val mode = java.util.concurrent.atomic.AtomicReference(CommitMode.FAIL_BEFORE_WRITE)
        val launchedContext = seedContext.restart(mode)
        val storage = AccountStorage.android(launchedContext)
        val vault = SessionTestVault(null)
        val (auth, sessions) = harness(vault, storage)
        assertNull(sessions.current.value)

        // While purge fails before write, B sign-in must be refused with Error and leave vault empty.
        auth.signInWithApiKey("key-beta")
        val firstError = withTimeout(5_000) { auth.state.first { it is AuthState.Error || it is AuthState.SignedIn } }
        assertTrue("sign-in must fail when foreign/legacy purge fails, got $firstError", firstError is AuthState.Error)
        assertNull("session must not open when purge fails", sessions.current.value)
        assertNull("vault must not save B when purge fails", vault.load())

        // Even if commit writes then returns false, B sign-in must still be refused.
        mode.set(CommitMode.FAIL_AFTER_WRITE)
        auth.signInWithApiKey("key-beta")
        val secondError = withTimeout(5_000) { auth.state.first { it is AuthState.Error || it is AuthState.SignedIn } }
        assertTrue("sign-in must still fail when commit returns false after write, got $secondError", secondError is AuthState.Error)
        assertNull(sessions.current.value)
        assertNull(vault.load())

        // Once disk commits succeed, retry opens B cleanly and restart adopts nothing legacy.
        mode.set(CommitMode.SUCCEED)
        auth.signInWithApiKey("key-beta")
        val sessionB = withTimeout(5_000) { sessions.current.first { it != null }!! }
        assertEquals(AuthState.SignedIn(Credential.ApiKey("key-beta")), auth.state.value)
        assertEquals(emptyList<FirstTurn>(), sessionB.chats.turns.value)
        assertEquals(emptySet<SessionKey>(), storage.unread.load(sessionB.accountId))
        sessionB.close(purgeStorage = false)

        val restartedStorage = AccountStorage.android(launchedContext.restart(java.util.concurrent.atomic.AtomicReference(CommitMode.SUCCEED)))
        val (_, restartedSessions) = harness(SessionTestVault(checkNotNull(vault.load())), restartedStorage)
        val restoredB = checkNotNull(restartedSessions.current.value)
        assertEquals(emptyList<FirstTurn>(), restoredB.chats.turns.value)
        assertEquals(emptySet<SessionKey>(), restartedStorage.unread.load(restoredB.accountId))
        restoredB.close(purgeStorage = false)
    }

    @Test
    fun signOutRollsForwardWhenStorageCommitFailsAndNextAccountNeverSeesOldData(): Unit = runBlocking {
        for (failureMode in listOf(CommitMode.FAIL_BEFORE_WRITE, CommitMode.FAIL_AFTER_WRITE)) {
            val mode = java.util.concurrent.atomic.AtomicReference(CommitMode.SUCCEED)
            val prefsContext = RealisticPrefsContext(context, mode)
            val storage = AccountStorage.android(prefsContext)
            val alphaId = checkNotNull(Credential.ApiKey("key-alpha").accountId())
            storage.firstTurns.save(
                listOf(FirstTurn("a1", "Alpha secret draft", "box", "/repo", phase = FirstTurnPhase.Refused("s1", "busy"), accountId = alphaId)),
            )
            storage.unread.save(setOf(SessionKey(MachineId("box"), "s1")), accountId = alphaId)
            prefsContext.flushApplies()

            val vault = SessionTestVault(Credential.ApiKey("key-alpha"))
            val (auth, sessions) = harness(vault, storage)
            val sessionA = checkNotNull(sessions.current.value)
            assertEquals(listOf("Alpha secret draft"), sessionA.chats.turns.value.map { it.text })

            // Failed purge during sign-out still signs A out, closes session, and clears vault.
            mode.set(failureMode)
            auth.signOut()
            assertNull("$failureMode: sign-out must close session", sessions.current.value)
            assertTrue("$failureMode: session A must be closed", sessionA.isClosed)
            assertFalse("$failureMode: session A scope must be cancelled", sessionA.scope.isActive)
            assertNull("$failureMode: vault must be cleared", vault.load())
            assertEquals("$failureMode: auth must publish SignedOut", AuthState.SignedOut, auth.state.value)

            if (failureMode == CommitMode.FAIL_BEFORE_WRITE) {
                // Disk still holds A's data: B cannot open while purge fails.
                auth.signInWithApiKey("key-beta")
                val blocked = withTimeout(5_000) { auth.state.first { it is AuthState.Error || it is AuthState.SignedIn } }
                assertTrue("$failureMode: B must be refused while purge fails, got $blocked", blocked is AuthState.Error)
                assertNull(sessions.current.value)
                assertNull(vault.load())
                mode.set(CommitMode.SUCCEED)
            }

            // B signs in (purging leftovers if still on disk, or succeeding directly when FAIL_AFTER_WRITE already flushed empty).
            auth.signInWithApiKey("key-beta")
            val sessionB = withTimeout(5_000) { sessions.current.first { it != null }!! }
            assertEquals(emptyList<FirstTurn>(), sessionB.chats.turns.value)
            assertEquals(emptySet<SessionKey>(), storage.unread.load(sessionB.accountId))
            sessionB.close(purgeStorage = false)

            val restartedStorage = AccountStorage.android(prefsContext.restart(java.util.concurrent.atomic.AtomicReference(CommitMode.SUCCEED)))
            val (_, restartedSessions) = harness(SessionTestVault(checkNotNull(vault.load())), restartedStorage)
            val restoredB = checkNotNull(restartedSessions.current.value)
            assertEquals("$failureMode: B after restart must never see A's first turns", emptyList<FirstTurn>(), restoredB.chats.turns.value)
            assertEquals("$failureMode: B after restart must never see A's unread marks", emptySet<SessionKey>(), restartedStorage.unread.load(restoredB.accountId))
            restoredB.close(purgeStorage = false)
        }
    }

    @Test
    fun vaultRestoreOfAAfterFailedSignInByBAdoptsNothingForeign(): Unit = runBlocking {
        val alphaId = checkNotNull(Credential.ApiKey("key-alpha").accountId())
        val betaId = checkNotNull(Credential.ApiKey("key-beta").accountId())
        val seedContext = RealisticPrefsContext(context, java.util.concurrent.atomic.AtomicReference(CommitMode.SUCCEED))
        val seedStorage = AccountStorage.android(seedContext)
        seedStorage.firstTurns.save(
            listOf(
                FirstTurn("a1", "Alpha own draft", "box", "/repo", phase = FirstTurnPhase.Refused("s1", "busy"), accountId = alphaId),
                FirstTurn("b1", "Beta foreign draft", "box", "/repo", phase = FirstTurnPhase.Refused("s2", "busy"), accountId = betaId),
            ),
        )
        seedStorage.unread.save(setOf(SessionKey(MachineId("box"), "s2")), accountId = betaId)
        seedContext.flushApplies()

        // Process 1: vault holds A, commit fails -> restore stays signed out, vault keeps A.
        val failMode = java.util.concurrent.atomic.AtomicReference(CommitMode.FAIL_BEFORE_WRITE)
        val p1Context = seedContext.restart(failMode)
        val vault = SessionTestVault(Credential.ApiKey("key-alpha"))
        val (auth1, sessions1) = harness(vault, AccountStorage.android(p1Context))
        assertEquals("failed restore must stay SignedOut", AuthState.SignedOut, auth1.state.value)
        assertNull("failed restore must not open session A", sessions1.current.value)
        assertEquals("failed restore must keep A in vault", Credential.ApiKey("key-alpha"), vault.load())

        // B attempts sign-in in Process 1 and fails -> vault must still hold A, never B.
        auth1.signInWithApiKey("key-beta")
        val failedB = withTimeout(5_000) { auth1.state.first { it is AuthState.Error || it is AuthState.SignedIn } }
        assertTrue("B sign-in must fail while commit fails, got $failedB", failedB is AuthState.Error)
        assertNull(sessions1.current.value)
        assertEquals("failed sign-in by B must not overwrite A in vault", Credential.ApiKey("key-alpha"), vault.load())

        // Process 2: disk recovers and vault restores A -> foreign B records are durably removed.
        val p2Context = p1Context.restart(java.util.concurrent.atomic.AtomicReference(CommitMode.SUCCEED))
        val p2Storage = AccountStorage.android(p2Context)
        val (auth2, sessions2) = harness(vault, p2Storage)
        assertEquals(AuthState.SignedIn(Credential.ApiKey("key-alpha")), auth2.state.value)
        val restoredA = checkNotNull(sessions2.current.value)
        assertEquals(listOf("Alpha own draft"), restoredA.chats.turns.value.map { it.text })
        assertEquals(emptySet<SessionKey>(), p2Storage.unread.load(restoredA.accountId))
        restoredA.close(purgeStorage = false)

        // Disk check after another restart: foreign B records are durably gone.
        val p3Storage = AccountStorage.android(p2Context.restart(java.util.concurrent.atomic.AtomicReference(CommitMode.SUCCEED)))
        assertEquals(listOf("Alpha own draft"), p3Storage.firstTurns.load().map { it.text })
        assertEquals(emptySet<SessionKey>(), p3Storage.unread.load(betaId))
    }

    @Test
    fun failedUnreadPrepareOnDifferentAccountSignInPreservesExpiredUsersDrafts(): Unit = runBlocking {
        val alphaJwt = jwt("""{"sub":"user-alpha","exp":1790000030}""")
        val allowUnread = AtomicBoolean(true)
        val allowTurns = AtomicBoolean(true)
        val unreadContext = RealisticPrefsContext(context, allowUnread)
        val turnsContext = RealisticPrefsContext(context, allowTurns)
        val storage = AccountStorage(firstTurns = FirstTurnStore(turnsContext), unread = UnreadStore(unreadContext))
        val vault = SessionTestVault(Credential.WorkOs(alphaJwt, "refresh-alpha", now + 30_000))
        val alphaId = checkNotNull(vault.load()?.accountId())
        storage.firstTurns.save(
            listOf(FirstTurn("a1", "Alice expired draft", "box", "/repo", phase = FirstTurnPhase.Refused("s1", "busy"), accountId = alphaId)),
        )
        storage.unread.save(setOf(SessionKey(MachineId("box"), "s1")), accountId = alphaId)
        unreadContext.flushApplies()

        val (auth, sessions) = harness(vault, storage)
        assertEquals(listOf("Alice expired draft"), checkNotNull(sessions.current.value).chats.turns.value.map { it.text })

        // Unread disk writes fail before Alice's credential expires, so Alice's unread mark stays on disk while her draft stays on disk.
        allowUnread.set(false)
        enqueue(401, """{"error":"invalid_grant"}""")
        assertNull(auth.freshCredential(forceRefresh = false))
        assertNull(sessions.current.value)

        // Bob tries to sign in while unread commit fails and first-turn commit succeeds: sign-in fails and Alice's draft survives.
        auth.signInWithApiKey("key-beta")
        val failedBob = withTimeout(5_000) { auth.state.first { it is AuthState.Error || it is AuthState.SignedIn } }
        assertTrue("Bob sign-in must fail when unread prepare fails, got $failedBob", failedBob is AuthState.Error)
        assertNull(sessions.current.value)

        // Storage recovers and Alice signs back in: her draft is still intact.
        allowUnread.set(true)
        assertTrue(sessions.onSignedIn(Credential.WorkOs(jwt("""{"sub":"user-alpha","exp":1790009999}"""), "refresh-2", Long.MAX_VALUE), auth))
        val restoredAlice = checkNotNull(sessions.current.value)
        assertEquals(listOf("Alice expired draft"), restoredAlice.chats.turns.value.map { it.text })
        restoredAlice.close(purgeStorage = false)
    }

    @Test
    fun failedDiscardBeforeExpiryDoesNotDeleteDraftWhenSameUserSignsBackIn(): Unit = runBlocking {
        val alphaJwt = jwt("""{"sub":"user-alpha","exp":1790000030}""")
        val mode = java.util.concurrent.atomic.AtomicReference(CommitMode.SUCCEED)
        val prefsContext = RealisticPrefsContext(context, mode)
        val storage = AccountStorage.android(prefsContext)
        val vault = SessionTestVault(Credential.WorkOs(alphaJwt, "refresh-alpha", now + 30_000))
        val alphaId = checkNotNull(vault.load()?.accountId())
        storage.firstTurns.save(
            listOf(FirstTurn("a1", "Alice refused draft", "box", "/repo", phase = FirstTurnPhase.Refused("s1", "busy"), accountId = alphaId)),
        )

        val (auth, sessions) = harness(vault, storage)
        val sessionA = checkNotNull(sessions.current.value)
        assertEquals(listOf("Alice refused draft"), sessionA.chats.turns.value.map { it.text })

        // Discard fails before writing to disk; UI keeps the draft.
        mode.set(CommitMode.FAIL_BEFORE_WRITE)
        assertFalse(sessionA.chats.discardTurn("a1"))
        assertEquals(listOf("Alice refused draft"), sessionA.chats.turns.value.map { it.text })

        // Credential expires on the same process before disk recovers.
        enqueue(401, """{"error":"invalid_grant"}""")
        assertNull(auth.freshCredential(forceRefresh = false))
        assertNull(sessions.current.value)

        // Disk recovers and Alice signs back in on the same process: draft must survive in memory and on disk.
        mode.set(CommitMode.SUCCEED)
        assertTrue(sessions.onSignedIn(Credential.WorkOs(jwt("""{"sub":"user-alpha","exp":1790009999}"""), "refresh-2", Long.MAX_VALUE), auth))
        val sessionA2 = checkNotNull(sessions.current.value)
        assertEquals(listOf("Alice refused draft"), sessionA2.chats.turns.value.map { it.text })
        sessionA2.close(purgeStorage = false)

        val restartedStorage = AccountStorage.android(prefsContext.restart(java.util.concurrent.atomic.AtomicReference(CommitMode.SUCCEED)))
        assertEquals(listOf("Alice refused draft"), restartedStorage.firstTurns.load().map { it.text })
    }

    @Test
    fun failedSignInByBPreservesExpiredAsDraftsInMemoryAndAcrossRestart(): Unit = runBlocking {
        val alphaJwt = jwt("""{"sub":"user-alpha","exp":1790000030}""")
        val allowTurns = AtomicBoolean(true)
        val unreadContext = RealisticPrefsContext(context, AtomicBoolean(true))
        val turnsContext = RealisticPrefsContext(context, allowTurns)
        val storage = AccountStorage(firstTurns = FirstTurnStore(turnsContext), unread = UnreadStore(unreadContext))
        val vault = SessionTestVault(Credential.WorkOs(alphaJwt, "refresh-alpha", now + 30_000))
        val alphaId = checkNotNull(vault.load()?.accountId())
        storage.firstTurns.save(
            listOf(FirstTurn("a1", "Alice expired draft", "box", "/repo", phase = FirstTurnPhase.Refused("s1", "busy"), accountId = alphaId)),
        )

        val (auth, sessions) = harness(vault, storage)
        assertEquals(listOf("Alice expired draft"), checkNotNull(sessions.current.value).chats.turns.value.map { it.text })

        // Alice's credential expires: unread is cleared cleanly and her draft stays on disk.
        enqueue(401, """{"error":"invalid_grant"}""")
        assertNull(auth.freshCredential(forceRefresh = false))
        assertNull(sessions.current.value)

        // Bob attempts sign-in while first-turn commit fails: SharedPreferences memory drops Alice's draft, disk still holds it.
        allowTurns.set(false)
        auth.signInWithApiKey("key-beta")
        val failedBob = withTimeout(5_000) { auth.state.first { it is AuthState.Error || it is AuthState.SignedIn } }
        assertTrue("Bob sign-in must fail when first-turn prepare fails, got $failedBob", failedBob is AuthState.Error)
        assertNull(sessions.current.value)

        // Disk recovers and Alice signs back in on the same process: her draft must survive in memory and after restart.
        allowTurns.set(true)
        assertTrue(sessions.onSignedIn(Credential.WorkOs(jwt("""{"sub":"user-alpha","exp":1790009999}"""), "refresh-2", Long.MAX_VALUE), auth))
        val restoredAlice = checkNotNull(sessions.current.value)
        assertEquals("Alice's draft must survive in memory after Bob's failed prepare", listOf("Alice expired draft"), restoredAlice.chats.turns.value.map { it.text })
        restoredAlice.close(purgeStorage = false)

        val restartedTurns = FirstTurnStore(turnsContext.restart(AtomicBoolean(true))).load()
        assertEquals("Alice's draft must survive on disk after Bob's failed prepare", listOf("Alice expired draft"), restartedTurns.map { it.text })
    }

    @Test
    fun failedSignInByBPreservesAsUnreadMarksInMemoryAndAcrossRestart(): Unit = runBlocking {
        val alphaId = checkNotNull(Credential.ApiKey("key-alpha").accountId())
        val seedContext = RealisticPrefsContext(context, AtomicBoolean(true))
        val seedStorage = AccountStorage.android(seedContext)
        seedStorage.unread.save(setOf(SessionKey(MachineId("box"), "s1")), accountId = alphaId)
        seedStorage.firstTurns.save(
            listOf(FirstTurn("a1", "Alice saved draft", "box", "/repo", phase = FirstTurnPhase.Refused("s1", "busy"), accountId = alphaId)),
        )
        seedContext.flushApplies()

        val allowCommit = AtomicBoolean(false)
        val launchedContext = seedContext.restart(allowCommit)
        val storage = AccountStorage.android(launchedContext)
        val sessions = AccountSessions(
            storage = storage,
            factory = { accountId, credentials ->
                AccountSession(
                    accountId = accountId,
                    context = context,
                    upstreamCredentials = credentials,
                    client = client,
                    storage = storage,
                    prefsStorage = SessionTestPrefs(),
                    foreground = MutableStateFlow(false),
                    serviceHeld = MutableStateFlow(false),
                    serviceTracker = Notifier.ServiceTracker(RecordingServiceControl()),
                    baseUrl = baseUrl,
                )
            },
        )

        // Bob attempts to open while disk commits fail: unread.prepare(beta) removes Alice's marks in prefs memory and returns false.
        assertFalse(sessions.onSignedIn(Credential.ApiKey("key-beta"), CredentialSource { Credential.ApiKey("key-beta") }, restored = false))
        assertNull(sessions.current.value)

        // Disk recovers and Alice signs in on the same process: her unread mark and draft must survive in memory and after restart.
        allowCommit.set(true)
        assertTrue(sessions.onSignedIn(Credential.ApiKey("key-alpha"), CredentialSource { Credential.ApiKey("key-alpha") }, restored = false))
        val sessionA = checkNotNull(sessions.current.value)
        try {
            assertEquals("Alice's unread mark must survive in memory after Bob's failed prepare", setOf(SessionKey(MachineId("box"), "s1")), storage.unread.load(alphaId))
            assertEquals("Alice's draft must survive in memory after Bob's failed prepare", listOf("Alice saved draft"), sessionA.chats.turns.value.map { it.text })

            // Simulate process death without closing the session (close() always purges unread marks on expiry/sign-out).
            val restartedStorage = AccountStorage.android(launchedContext.restart(AtomicBoolean(true)))
            assertEquals("Alice's unread mark must survive on disk after Bob's failed prepare", setOf(SessionKey(MachineId("box"), "s1")), restartedStorage.unread.load(alphaId))
            assertEquals("Alice's draft must survive on disk after Bob's failed prepare", listOf("Alice saved draft"), restartedStorage.firstTurns.load().map { it.text })
        } finally {
            sessionA.close(purgeStorage = false)
        }
    }
}
