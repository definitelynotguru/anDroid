package dev.parthd.protocol

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeNotNull
import org.junit.Test
import kotlin.time.Duration.Companion.seconds

/**
 * Connects to a Droid Computer through Factory's relay. Needs `-Prelay=<computerId>` and the
 * FACTORY_API_KEY environment variable; skipped otherwise. A paused computer makes the relay close
 * with 4000, which surfaces as [OfflineReason.ComputerOffline].
 */
class RelayLiveTest {
    private val computerId = System.getProperty("relay")
    private val apiKey = System.getenv("FACTORY_API_KEY")

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val handlers = object : ServerRequestHandlers {
        override suspend fun onPermission(request: PermissionRequest) = PermissionAnswer(selectedOption = "cancel")

        override suspend fun onAskUser(request: AskUserRequest) = AskUserAnswer(answers = emptyList(), cancelled = true)
    }

    @After
    fun tearDown() {
        scope.cancel()
    }

    @Test
    fun relayConnectAuthenticateAndListSessions() = runBlocking {
        assumeNotNull("no -Prelay=<computerId>", computerId)
        assumeNotNull("no FACTORY_API_KEY", apiKey)

        val connection = DaemonConnection(
            endpoint = Endpoint.Relay("wss://relay.factory.ai/v0/computer/$computerId/client", token = apiKey!!),
            credential = DaemonCredential.ApiKey(apiKey),
            client = OkHttpClient(),
            handlers = handlers,
            scope = scope,
            onFrame = FrameRecorder("relay-live", listOf(apiKey)),
        )
        connection.connect()
        try {
            withTimeout(60.seconds) {
                when (val state = connection.state.first { it is ConnectionState.Ready || it is ConnectionState.Offline }) {
                    is ConnectionState.Ready -> {
                        assertTrue(state.userId.isNotEmpty())
                        assertTrue(state.orgId.isNotEmpty())
                    }
                    is ConnectionState.Offline ->
                        if (state.reason == OfflineReason.ComputerOffline) {
                            fail("relay closed with 4000: computer $computerId is offline; restart it first")
                        } else {
                            fail("relay or daemon rejected the key: $state")
                        }
                    else -> Unit
                }
            }

            val sessions = connection.call(DaemonMethods.ListOpenedSessions, ListOpenedSessionsParams(), timeout = 30.seconds)
            println("relay: ${sessions.sessions.size} opened sessions on $computerId")

            val available = connection.call(
                DaemonMethods.ListAvailableSessions,
                ListAvailableSessionsParams(limit = 5),
                timeout = 30.seconds,
            )
            println("relay: ${available.sessions.size} available sessions on $computerId")
        } finally {
            connection.close()
        }
    }
}
