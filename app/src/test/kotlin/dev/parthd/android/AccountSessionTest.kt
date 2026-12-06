package dev.parthd.android

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.test.core.app.ApplicationProvider
import dev.parthd.android.auth.AuthController
import dev.parthd.android.auth.AuthState
import dev.parthd.android.auth.Credential
import dev.parthd.android.auth.CredentialVault
import dev.parthd.android.auth.WorkOsAuth
import dev.parthd.android.auth.accountId
import dev.parthd.android.chat.ApprovalsBroker
import dev.parthd.android.chat.DaemonHarness
import dev.parthd.android.chat.FirstTurn
import dev.parthd.android.chat.FirstTurnPhase
import dev.parthd.android.chat.FirstTurnStorage
import dev.parthd.android.chat.FirstTurnStore
import dev.parthd.android.chat.ScriptedDaemon
import dev.parthd.android.machines.FolderChecks
import dev.parthd.android.machines.MachinePrefs
import dev.parthd.android.machines.MachinePrefsStorage
import dev.parthd.android.notify.Notifier
import dev.parthd.android.sessions.SessionKey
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
    private val saved = linkedMapOf<String, MachinePrefs>()

    override fun load(): Map<String, MachinePrefs> = saved.toMap()

    override fun save(machineId: String, prefs: MachinePrefs) {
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
        unread.save(setOf(SessionKey("box", "s1")))
        val storage = AccountStorage(firstTurns = FirstTurnStore(context), unread = unread)
        val (_, sessions) = harness(SessionTestVault(null), storage)

        assertNull(sessions.current.value)
        assertEquals(emptySet<SessionKey>(), unread.load())
    }

    @Test
    fun signOutClosesSessionSealsCredentialsAndIsolatesNextAccount() = runBlocking {
        val storage = AccountStorage.memory()
        storage.unread.save(setOf(SessionKey("box", "s1")))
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
            val folders = FolderChecks(sessionA.scope, MutableStateFlow(mapOf("box" to daemons.connect(daemon))))
            folders.check("box", listOf("/secret/repo"))
            withTimeout(5_000) { folders.known.first { ("box" to "/secret/repo") in it } }

            assertTrue(auth.signOut())
            assertNull("session must be null synchronously on signOut return", sessions.current.value)
            assertFalse("session scope must be cancelled", sessionA.scope.isActive)
            assertNull("closed session credentials must return null", sessionA.credentials.freshCredential(false))
            assertEquals(emptyList<FirstTurn>(), sessionA.chats.turns.value)
            assertEquals(emptyList<FirstTurn>(), storage.firstTurns.load())
            assertEquals(emptySet<SessionKey>(), storage.unread.load())
            assertEquals(emptyMap<Pair<String, String>, Boolean>(), sessionA.folders.known.value)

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
    fun signOutFailsClosedWhenFirstTurnDiskCommitFailsLeavingSessionAndVaultIntact() = runBlocking {
        val allowCommit = AtomicBoolean(true)
        val firstTurnStore = FirstTurnStore(commitControlledContext(allowCommit))
        firstTurnStore.save(listOf(FirstTurn("a1", "Keep me", "box", "/repo", phase = FirstTurnPhase.Refused("s1", "busy"))))
        val storage = AccountStorage(firstTurns = firstTurnStore, unread = UnreadStorage.Memory(setOf(SessionKey("box", "s1"))))
        val vault = SessionTestVault(Credential.ApiKey("key-alpha"))
        val (auth, sessions) = harness(vault, storage)
        val sessionA = checkNotNull(sessions.current.value)

        allowCommit.set(false)
        assertFalse(auth.signOut())

        assertSame("aborted sign-out keeps the active AccountSession", sessionA, sessions.current.value)
        assertTrue("aborted sign-out keeps session scope active", sessionA.scope.isActive)
        assertEquals(AuthState.SignedIn(Credential.ApiKey("key-alpha")), auth.state.value)
        assertEquals(Credential.ApiKey("key-alpha"), vault.load())
        assertEquals(listOf("Keep me"), sessionA.chats.turns.value.map { it.text })
        assertEquals(setOf(SessionKey("box", "s1")), storage.unread.load())

        allowCommit.set(true)
        assertTrue(auth.signOut())
        assertNull(sessions.current.value)
        assertEquals(AuthState.SignedOut, auth.state.value)
        assertNull(vault.load())
        assertEquals(emptyList<FirstTurn>(), firstTurnStore.load())
        assertEquals(emptySet<SessionKey>(), storage.unread.load())
    }

    @Test
    fun credentialExpiryClosesSessionKeepsSameUserDraftsAndDropsForeignAccountDrafts() = runBlocking {
        val alphaJwt = jwt("""{"sub":"user-alpha","exp":1790000030}""")
        val betaJwt = jwt("""{"sub":"user-beta","exp":1790009999}""")
        val storage = AccountStorage.memory()
        storage.unread.save(setOf(SessionKey("box", "s1")))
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
    fun signOutFailsClosedWhenUnreadDiskCommitFailsLeavingSessionAndVaultIntact() = runBlocking {
        val allowCommit = AtomicBoolean(true)
        val unreadStore = UnreadStore(commitControlledContext(allowCommit, "account-session-unread-commit-test"))
        unreadStore.save(setOf(SessionKey("box", "s1")))
        val storage = AccountStorage(firstTurns = FirstTurnStorage.Memory(), unread = unreadStore)
        val vault = SessionTestVault(Credential.ApiKey("key-alpha"))
        val (auth, sessions) = harness(vault, storage)
        val sessionA = checkNotNull(sessions.current.value)

        allowCommit.set(false)
        assertFalse(auth.signOut())

        assertSame("aborted sign-out keeps the active AccountSession", sessionA, sessions.current.value)
        assertTrue("aborted sign-out keeps session scope active", sessionA.scope.isActive)
        assertEquals(AuthState.SignedIn(Credential.ApiKey("key-alpha")), auth.state.value)
        assertEquals(Credential.ApiKey("key-alpha"), vault.load())
        assertEquals(setOf(SessionKey("box", "s1")), unreadStore.load())

        allowCommit.set(true)
        assertTrue(auth.signOut())
        assertNull(sessions.current.value)
        assertEquals(AuthState.SignedOut, auth.state.value)
        assertNull(vault.load())
        assertEquals(emptySet<SessionKey>(), unreadStore.load())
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
    fun signOutFailsClosedWhenStorageThrowsLeavingSessionAndVaultIntact() = runBlocking {
        val throwingFirstTurns = object : FirstTurnStorage {
            override fun load(): List<FirstTurn> = emptyList()
            override fun save(turns: List<FirstTurn>): Boolean = throw IllegalStateException("disk I/O failure")
        }
        val storage = AccountStorage(firstTurns = throwingFirstTurns, unread = UnreadStorage.Memory(setOf(SessionKey("box", "s1"))))
        val vault = SessionTestVault(Credential.ApiKey("key-alpha"))
        val (auth, sessions) = harness(vault, storage)
        val sessionA = checkNotNull(sessions.current.value)

        assertFalse(auth.signOut())
        assertSame("throwing sign-out must keep active AccountSession", sessionA, sessions.current.value)
        assertTrue("throwing sign-out must keep session scope active", sessionA.scope.isActive)
        assertEquals(AuthState.SignedIn(Credential.ApiKey("key-alpha")), auth.state.value)
        assertEquals(Credential.ApiKey("key-alpha"), vault.load())
    }

    @Test
    fun abortedSignOutWhenUnreadCommitFailsKeepsPersistedFirstTurnsIntactForRestart() = runBlocking {
        val allowUnreadCommit = AtomicBoolean(true)
        val firstTurns = FirstTurnStorage.Memory(
            listOf(FirstTurn("a1", "Fix the login race", "box", "/repo", phase = FirstTurnPhase.Refused("s1", "busy"))),
        )
        val unreadStore = UnreadStore(commitControlledContext(allowUnreadCommit, "account-session-aborted-first-turn-test"))
        unreadStore.save(setOf(SessionKey("box", "s1")))
        val storage = AccountStorage(firstTurns = firstTurns, unread = unreadStore)
        val vault = SessionTestVault(Credential.ApiKey("key-alpha"))
        val (auth, sessions) = harness(vault, storage)
        val sessionA = checkNotNull(sessions.current.value)

        allowUnreadCommit.set(false)
        assertFalse(auth.signOut())

        assertSame(sessionA, sessions.current.value)
        assertEquals(listOf("Fix the login race"), firstTurns.load().map { it.text })
        assertEquals(setOf(SessionKey("box", "s1")), unreadStore.load())

        val (_, restarted) = harness(SessionTestVault(Credential.ApiKey("key-alpha")), storage)
        assertEquals(
            "fresh container after restart must still recover the pending first turn",
            listOf("Fix the login race"),
            checkNotNull(restarted.current.value).chats.turns.value.map { it.text },
        )
        restarted.current.value?.close(purgeStorage = false)
        Unit
    }

    @Test
    fun failedAndroidAtomicSignOutCommitPreservesBothFirstTurnsAndUnreadForRestart(): Unit = runBlocking {
        val allowCommit = AtomicBoolean(true)
        val storage = AccountStorage.android(commitControlledContext(allowCommit, "account-session-atomic-commit-test"))
        val alphaId = Credential.ApiKey("key-alpha").accountId()
        storage.firstTurns.save(
            listOf(FirstTurn("a1", "Fix the login race", "box", "/repo", phase = FirstTurnPhase.Refused("s1", "busy"), accountId = alphaId)),
        )
        storage.unread.save(setOf(SessionKey("box", "s1")), accountId = alphaId)
        val vault = SessionTestVault(Credential.ApiKey("key-alpha"))
        val (auth, sessions) = harness(vault, storage)
        val sessionA = checkNotNull(sessions.current.value)

        allowCommit.set(false)
        assertFalse(auth.signOut())

        assertSame(sessionA, sessions.current.value)
        assertEquals(listOf("Fix the login race"), storage.firstTurns.load().map { it.text })
        assertEquals(setOf(SessionKey("box", "s1")), storage.unread.load(alphaId))

        val (_, restarted) = harness(SessionTestVault(Credential.ApiKey("key-alpha")), storage)
        assertEquals(listOf("Fix the login race"), checkNotNull(restarted.current.value).chats.turns.value.map { it.text })
        restarted.current.value?.close(purgeStorage = false)

        allowCommit.set(true)
        assertTrue(auth.signOut())
        assertEquals(emptyList<FirstTurn>(), storage.firstTurns.load())
        assertEquals(emptySet<SessionKey>(), storage.unread.load(alphaId))
    }

    @Test
    fun failedUnreadPurgeOnSwitchStillClosesOldUnreadAndDoesNotLeakMarksToNextAccount(): Unit = runBlocking {
        val allowCommit = AtomicBoolean(true)
        val storage = AccountStorage.android(commitControlledContext(allowCommit, "account-session-switch-unread-test"))
        val vault = SessionTestVault(Credential.ApiKey("key-alpha"))
        val (auth, sessions) = harness(vault, storage)
        val sessionA = checkNotNull(sessions.current.value)
        storage.unread.save(setOf(SessionKey("box", "s1")), accountId = sessionA.accountId)

        allowCommit.set(false)
        sessions.onSignedIn(Credential.ApiKey("key-beta"), auth)
        val sessionB = checkNotNull(sessions.current.value)

        assertNotSame(sessionA, sessionB)
        assertTrue("old session must be closed", sessionA.isClosed)
        assertEquals(SessionsState.NoMachine, sessionA.unread.state.value)
        val betaList = MutableStateFlow<SessionsState>(
            SessionsState.Loaded(
                groupProjects(
                    listOf(
                        SessionSummary(
                            id = "s1",
                            machineId = "box",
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
        val alphaId = Credential.ApiKey("key-alpha").accountId()
        val legacyStore = FirstTurnStore(context)
        legacyStore.save(
            listOf(FirstTurn("a1", "Recover across upgrade", "box", "/repo", phase = FirstTurnPhase.Refused("s1", "busy"), accountId = alphaId)),
        )
        val storage = AccountStorage.android(context)
        val (auth, sessions) = harness(SessionTestVault(Credential.ApiKey("key-alpha")), storage)
        val session = checkNotNull(sessions.current.value)

        assertEquals(listOf("Recover across upgrade"), session.chats.turns.value.map { it.text })
        assertTrue(auth.signOut())
        assertEquals(emptyList<FirstTurn>(), legacyStore.load())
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
            accountId = alpha.accountId(),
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
            setOf(SessionKey("box", "s1")),
            storage.unread.load(session.accountId),
        )
        assertTrue(auth.signOut())
        assertEquals(
            "sign-out must purge the legacy unread prefs file on disk",
            emptySet<String>(),
            prefsContext.restart().getSharedPreferences("unread", Context.MODE_PRIVATE).getStringSet("sessions", emptySet()),
        )
    }

    @Test
    fun signedOutUpgradeClearsLegacyUnreadFileAndBlocksLaterAdoption() {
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

        // Even if the signed-out startup clear fails on disk, a later sign-in must not adopt untagged marks.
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
        val sessionB = runBlocking { withTimeout(5_000) { blockedSessions.current.first { it != null }!! } }
        assertEquals(emptySet<SessionKey>(), blockedStorage.unread.load(sessionB.accountId))
        sessionB.close(purgeStorage = false)
    }

    @Test
    fun failedSignOutCommitLeavesMemoryAndDiskConsistentSoLaterUnreadWritePreservesDrafts(): Unit = runBlocking {
        val allowCommit = AtomicBoolean(true)
        val prefsContext = RealisticPrefsContext(context, allowCommit)
        val storage = AccountStorage.android(prefsContext)
        val alphaId = Credential.ApiKey("key-alpha").accountId()
        storage.firstTurns.save(
            listOf(FirstTurn("a1", "Fix the login race", "box", "/repo", phase = FirstTurnPhase.Refused("s1", "busy"), accountId = alphaId)),
        )
        storage.unread.save(setOf(SessionKey("box", "s1")), accountId = alphaId)
        val vault = SessionTestVault(Credential.ApiKey("key-alpha"))
        val (auth, sessions) = harness(vault, storage)
        val sessionA = checkNotNull(sessions.current.value)

        allowCommit.set(false)
        assertFalse(auth.signOut())
        assertSame(sessionA, sessions.current.value)
        assertEquals(
            "failed sign-out commit must leave in-memory first turns consistent with disk",
            listOf("Fix the login race"),
            storage.firstTurns.load().map { it.text },
        )

        // Disk recovers and a later unread write flushes its SharedPreferences file.
        allowCommit.set(true)
        assertTrue(storage.unread.save(setOf(SessionKey("box", "s2")), accountId = alphaId))

        // Process restart reads strictly from persisted disk snapshots.
        val restartedStorage = AccountStorage.android(prefsContext.restart(AtomicBoolean(true)))
        val (_, restarted) = harness(SessionTestVault(Credential.ApiKey("key-alpha")), restartedStorage)
        assertEquals(
            "a later unread write after an aborted logout must never erase pending first turns on disk",
            listOf("Fix the login race"),
            checkNotNull(restarted.current.value).chats.turns.value.map { it.text },
        )
        restarted.current.value?.close(purgeStorage = false)
        sessionA.close(purgeStorage = false)
    }

    @Test
    fun tokenRefreshWithFallbackHashTokenKeepsSessionCredentialsWorking() = runBlocking {
        val initialJwt = jwt("""{"exp":1790000030}""")
        val refreshedJwt = jwt("""{"exp":1790007200}""")
        assertTrue("precondition: fallback hash identity changes across access tokens", Credential.WorkOs(initialJwt, "r1", 1).accountId() != Credential.WorkOs(refreshedJwt, "r2", 2).accountId())
        val storage = AccountStorage.memory()
        val vault = SessionTestVault(Credential.WorkOs(initialJwt, "old-refresh", now + 30_000))
        val (_, sessions) = harness(vault, storage)
        val sessionA = checkNotNull(sessions.current.value)

        enqueue(200, """{"access_token":"$refreshedJwt","refresh_token":"new-refresh"}""")
        val first = sessionA.credentials.freshCredential(forceRefresh = false)
        assertNotNull("refresh with fallback-hash token must return the refreshed credential", first)
        assertEquals(refreshedJwt, (first as Credential.WorkOs).accessToken)
        assertEquals("refreshed credential must preserve the session accountId", sessionA.accountId, first.accountId())

        val second = sessionA.credentials.freshCredential(forceRefresh = false)
        assertNotNull("later credential reads after fallback-hash refresh must still succeed", second)
        assertEquals(refreshedJwt, (second as Credential.WorkOs).accessToken)
        assertSame(sessionA, sessions.current.value)

        // Drafts and unread marks saved after refresh must survive process death restoring the refreshed vault.
        assertTrue(sessionA.chats.create("box", "", firstMessage = "Survives fallback-hash refresh"))
        storage.unread.save(setOf(SessionKey("box", "s1")), accountId = sessionA.accountId)

        val (_, restarted) = harness(SessionTestVault(checkNotNull(vault.load())), storage)
        val restoredSession = checkNotNull(restarted.current.value)
        assertEquals(sessionA.accountId, restoredSession.accountId)
        assertEquals(listOf("Survives fallback-hash refresh"), restoredSession.chats.turns.value.map { it.text })
        assertEquals(setOf(SessionKey("box", "s1")), storage.unread.load(restoredSession.accountId))
        sessionA.close(purgeStorage = false)
        restoredSession.close(purgeStorage = false)

        // An independent sign-in with another fallback-hash token still isolates from the previous account.
        val independent = Credential.WorkOs(jwt("""{"exp":1790009999,"jti":"other"}"""), "other-refresh", Long.MAX_VALUE)
        assertTrue(independent.accountId() != sessionA.accountId)
        val (_, otherSessions) = harness(SessionTestVault(independent), storage)
        val otherSession = checkNotNull(otherSessions.current.value)
        assertEquals(emptyList<FirstTurn>(), otherSession.chats.turns.value)
        assertEquals(emptySet<SessionKey>(), storage.unread.load(otherSession.accountId))
        otherSession.close(purgeStorage = false)
        Unit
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
        Unit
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
            storage.unread.save(setOf(SessionKey("box", "s1")), accountId = alphaId)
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

            // B cannot open while purge still fails.
            auth.signInWithApiKey("key-beta")
            val blocked = withTimeout(5_000) { auth.state.first { it is AuthState.Error || it is AuthState.SignedIn } }
            assertTrue("$failureMode: B must be refused while purge fails, got $blocked", blocked is AuthState.Error)
            assertNull(sessions.current.value)
            assertNull(vault.load())

            // Disk recovers: B signs in, purges A's leftovers durably, and restart sees nothing of A.
            mode.set(CommitMode.SUCCEED)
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
        seedStorage.unread.save(setOf(SessionKey("box", "s2")), accountId = betaId)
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

    private fun commitControlledContext(allowCommit: AtomicBoolean, prefsName: String = "account-session-commit-test"): Context {
        val prefsContext = RealisticPrefsContext(context, allowCommit)
        val single = prefsContext.getSharedPreferences(prefsName, Context.MODE_PRIVATE)
        return object : ContextWrapper(context) {
            override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = single
        }
    }
}
