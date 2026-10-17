package dev.parthd.protocol

import dev.parthd.protocol.ConnectionEffect.CancelRetry
import dev.parthd.protocol.ConnectionEffect.CloseSocket
import dev.parthd.protocol.ConnectionEffect.FailPending
import dev.parthd.protocol.ConnectionEffect.OpenSocket
import dev.parthd.protocol.ConnectionEffect.ScheduleRetry
import dev.parthd.protocol.ConnectionEffect.SendAuthenticate
import dev.parthd.protocol.ConnectionEffect.SendRelayAuth
import dev.parthd.protocol.ConnectionInput.Authenticated
import dev.parthd.protocol.ConnectionInput.AuthFailed
import dev.parthd.protocol.ConnectionInput.Close
import dev.parthd.protocol.ConnectionInput.Connect
import dev.parthd.protocol.ConnectionInput.RelayAuthOk
import dev.parthd.protocol.ConnectionInput.RelayAuthRejected
import dev.parthd.protocol.ConnectionInput.RetryDue
import dev.parthd.protocol.ConnectionInput.SocketClosed
import dev.parthd.protocol.ConnectionInput.SocketFailed
import dev.parthd.protocol.ConnectionInput.SocketOpened
import dev.parthd.protocol.ConnectionState.Authenticating
import dev.parthd.protocol.ConnectionState.Backoff
import dev.parthd.protocol.ConnectionState.Connecting
import dev.parthd.protocol.ConnectionState.Idle
import dev.parthd.protocol.ConnectionState.Offline
import dev.parthd.protocol.ConnectionState.Ready
import dev.parthd.protocol.ConnectionState.RelayAuth
import org.junit.Assert.assertEquals
import org.junit.Test

class ConnectionStateTest {
    private val now = 1_000_000L
    private val direct = ConnectionReducer(relay = false)
    private val relay = ConnectionReducer(relay = true)

    private fun ConnectionReducer.run(vararg inputs: ConnectionInput, from: ConnectionState = Idle): List<Transition> {
        var state = from
        return inputs.map { input -> reduce(state, input, now).also { state = it.state } }
    }

    @Test
    fun directHappyPath() {
        val steps = direct.run(Connect, SocketOpened, Authenticated("user_1", "org_1"))

        assertEquals(
            listOf(
                Transition(Connecting(0), listOf(CancelRetry, OpenSocket)),
                Transition(Authenticating(0), listOf(SendAuthenticate)),
                Transition(Ready("user_1", "org_1")),
            ),
            steps,
        )
    }

    @Test
    fun relayHappyPathGoesThroughRelayAuth() {
        val steps = relay.run(Connect, SocketOpened, RelayAuthOk, Authenticated("user_1", "org_1"))

        assertEquals(
            listOf(
                Transition(Connecting(0), listOf(CancelRetry, OpenSocket)),
                Transition(RelayAuth(0), listOf(SendRelayAuth)),
                Transition(Authenticating(0), listOf(SendAuthenticate)),
                Transition(Ready("user_1", "org_1")),
            ),
            steps,
        )
    }

    @Test
    fun close4000GoesOfflineAndDoesNotRetry() {
        val steps = relay.run(Connect, SocketOpened, SocketClosed(4000, "computer not connected"), RetryDue)

        assertEquals(Transition(Offline(OfflineReason.ComputerOffline), listOf(CloseSocket, FailPending("computer not connected"))), steps[2])
        assertEquals(Transition(Offline(OfflineReason.ComputerOffline)), steps[3])
    }

    @Test
    fun close4000WhileReadyGoesOffline() {
        val steps = relay.run(SocketClosed(4000, "computer not connected"), from = Ready("user_1", "org_1"))

        assertEquals(Offline(OfflineReason.ComputerOffline), steps.single().state)
    }

    @Test
    fun connectAfterOfflineStartsAgain() {
        val steps = relay.run(Connect, from = Offline(OfflineReason.ComputerOffline))

        assertEquals(Transition(Connecting(0), listOf(CancelRetry, OpenSocket)), steps.single())
    }

    @Test
    fun aRejectionWithoutAReasonBacksOffUntilFourInARow() {
        val refused = AuthFailed(-32001, "Internal error")
        val steps = direct.run(
            Connect,
            SocketOpened, refused, RetryDue,
            SocketOpened, refused, RetryDue,
            SocketOpened, refused, RetryDue,
            SocketOpened, refused, RetryDue,
        )

        val answers = listOf(2, 5, 8, 11).map { steps[it] }
        assertEquals(listOf(1, 2, 3), answers.take(3).map { (it.state as Backoff).attempt })
        assertEquals(
            Transition(Offline(OfflineReason.AuthRejected), listOf(CloseSocket, FailPending("daemon rejected the key: Internal error"))),
            answers.last(),
        )
        assertEquals(Offline(OfflineReason.AuthRejected), steps.last().state)
    }

    @Test
    fun aDroppedSocketBetweenRejectionsKeepsTheCount() {
        val refused = AuthFailed(-32001, "Internal error")
        val steps = direct.run(
            Connect,
            SocketOpened, refused, RetryDue,
            SocketFailed("Connection reset"), RetryDue,
            SocketOpened, refused, RetryDue,
            SocketOpened, refused, RetryDue,
            SocketOpened, refused,
        )

        val backoffs = listOf(2, 4, 7, 10).map { steps[it].state as Backoff }
        assertEquals(listOf(1, 2, 3, 4), backoffs.map { it.attempt })
        assertEquals(listOf(1, 1, 2, 3), backoffs.map { it.rejections })
        assertEquals(Offline(OfflineReason.AuthRejected), steps.last().state)
    }

    @Test
    fun aReadyBetweenRejectionsStartsTheCountAgain() {
        val refused = AuthFailed(-32001, "Internal error")
        val steps = direct.run(
            Connect,
            SocketOpened, refused, RetryDue,
            SocketOpened, refused, RetryDue,
            SocketOpened, refused, RetryDue,
            SocketOpened, Authenticated("u", "o"), SocketFailed("reset"), RetryDue,
            SocketOpened, refused,
        )

        assertEquals(Ready("u", "o"), steps[11].state)
        assertEquals(Backoff::class, steps.last().state::class)
    }

    @Test
    fun aKeyCheckTheDaemonCouldNotRunKeepsBackingOff() {
        val unavailable = AuthFailed(-32001, "Authentication service is temporarily unavailable. Please try again.", "verification_unavailable")
        val inputs = listOf(Connect) + List(ConnectionReducer.REJECTIONS_TO_CONFIRM + 1) { listOf(SocketOpened, unavailable, RetryDue) }.flatten()
        val steps = direct.run(*inputs.toTypedArray())

        val answers = listOf(2, 5, 8, 11, 14).map { steps[it].state as Backoff }
        assertEquals(listOf(1, 2, 3, 4, 5), answers.map { it.attempt })
        assertEquals(listOf(0, 0, 0, 0, 0), answers.map { it.rejections })
    }

    @Test
    fun aRejectionWithAnIdentityReasonGoesOfflineAtOnce() {
        for (reason in listOf("user_mismatch", "organization_selection_mismatch", "organization_access_denied")) {
            val steps = direct.run(Connect, SocketOpened, AuthFailed(-32001, "refused", reason))
            assertEquals(reason, Offline(OfflineReason.AuthRejected), steps.last().state)
        }
    }

    @Test
    fun relayAuthErrorGoesOfflineAuthRejected() {
        val steps = relay.run(Connect, SocketOpened, RelayAuthRejected("bad token"))

        assertEquals(Offline(OfflineReason.AuthRejected), steps[2].state)
    }

    @Test
    fun genericDropBacksOffWithAttemptOneThenTwo() {
        val steps = direct.run(
            Connect,
            SocketOpened,
            Authenticated("user_1", "org_1"),
            SocketClosed(1006, "abnormal"),
            RetryDue,
            SocketFailed("Connection refused"),
            RetryDue,
            SocketOpened,
            Authenticated("user_1", "org_1"),
        )

        assertEquals(
            Transition(
                Backoff(1, now + 1_000, "socket closed: 1006 abnormal"),
                listOf(CloseSocket, FailPending("socket closed: 1006 abnormal"), ScheduleRetry(1_000)),
            ),
            steps[3],
        )
        assertEquals(Transition(Connecting(1), listOf(OpenSocket)), steps[4])
        assertEquals(
            Transition(
                Backoff(2, now + 2_000, "Connection refused"),
                listOf(CloseSocket, FailPending("Connection refused"), ScheduleRetry(2_000)),
            ),
            steps[5],
        )
        assertEquals(Connecting(2), steps[6].state)
        assertEquals(Authenticating(2), steps[7].state)
        assertEquals(Ready("user_1", "org_1"), steps[8].state)
    }

    @Test
    fun backoffDelayIsCappedAtThirtySeconds() {
        val inputs = List(8) { listOf(SocketFailed("Connection refused"), RetryDue) }.flatten()
        val backoffs = direct.run(Connect, *inputs.toTypedArray()).map { it.state }.filterIsInstance<Backoff>()

        assertEquals(listOf(1, 2, 3, 4, 5, 6, 7, 8), backoffs.map { it.attempt })
        assertEquals(
            listOf(1_000L, 2_000L, 4_000L, 8_000L, 16_000L, 30_000L, 30_000L, 30_000L),
            backoffs.map { it.retryAtMillis - now },
        )
    }

    @Test
    fun dropAfterReadyStartsBackoffAtAttemptOne() {
        val steps = direct.run(
            Connect, SocketFailed("refused"), RetryDue, SocketOpened, Authenticated("u", "o"), SocketFailed("reset"),
        )

        assertEquals(Backoff(1, now + 1_000, "reset"), steps.last().state)
    }

    @Test
    fun authenticateFailureOtherThanAuthBacksOff() {
        val steps = direct.run(Connect, SocketOpened, AuthFailed(-32700, "Parse error"))

        assertEquals(Backoff(1, now + 1_000, "authenticate failed: -32700 Parse error"), steps[2].state)
    }

    @Test
    fun closeFromAnyStateGoesIdleAndFailsPendingCalls() {
        val expected = Transition(Idle, listOf(CancelRetry, CloseSocket, FailPending("connection closed")))

        assertEquals(expected, direct.reduce(Ready("u", "o"), Close, now))
        assertEquals(expected, direct.reduce(Backoff(3, now, "x"), Close, now))
        assertEquals(Transition(Idle), direct.reduce(Idle, Close, now))
    }

    @Test
    fun connectAndCloseAreIdempotent() {
        assertEquals(Transition(Ready("u", "o")), direct.reduce(Ready("u", "o"), Connect, now))
        assertEquals(Transition(Connecting(0)), direct.reduce(Connecting(0), Connect, now))
    }

    @Test
    fun socketEventsAfterCloseAreIgnored() {
        assertEquals(Transition(Idle), direct.reduce(Idle, SocketClosed(1000, ""), now))
        assertEquals(Transition(Idle), direct.reduce(Idle, SocketFailed("late"), now))
        assertEquals(Transition(Backoff(1, 5, "x")), direct.reduce(Backoff(1, 5, "x"), SocketFailed("late"), now))
    }
    @Test
    fun mismatchedHandshakeAndRetryInputsHaveNoEffects() {
        val states = listOf(
            Idle, Connecting(2), RelayAuth(2), Authenticating(2), Ready("u", "o"),
            Backoff(2, 1_002_000, "failed"), Offline(OfflineReason.AuthRejected),
        )
        for (reducer in listOf(direct, relay)) {
            for (state in states) {
                if (state !is Connecting) assertEquals(Transition(state), reducer.reduce(state, SocketOpened, now))
                if (state !is RelayAuth) {
                    assertEquals(Transition(state), reducer.reduce(state, RelayAuthOk, now))
                    assertEquals(Transition(state), reducer.reduce(state, RelayAuthRejected("late"), now))
                }
                if (state !is Authenticating) {
                    assertEquals(Transition(state), reducer.reduce(state, Authenticated("u", "o"), now))
                    assertEquals(Transition(state), reducer.reduce(state, AuthFailed(-32001, "late"), now))
                }
                if (state !is Backoff) assertEquals(Transition(state), reducer.reduce(state, RetryDue, now))
                if (state is Connecting || state is RelayAuth || state is Authenticating || state is Ready) {
                    assertEquals(Transition(state), reducer.reduce(state, Connect, now))
                }
            }
        }
    }

    @Test
    fun failingAuthenticationCarriesThePreviousRetryCount() {
        assertEquals(
            Transition(
                Backoff(4, 1_008_000, "auth timed out"),
                listOf(CloseSocket, FailPending("auth timed out"), ScheduleRetry(8_000)),
            ),
            direct.reduce(Authenticating(3), SocketFailed("auth timed out"), now),
        )
        assertEquals(
            Transition(Connecting(3), listOf(CancelRetry, OpenSocket)),
            direct.reduce(Backoff(3, 1_008_000, "failed"), Connect, now),
        )
    }

}
