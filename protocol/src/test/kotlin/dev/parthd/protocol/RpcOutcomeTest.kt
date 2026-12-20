package dev.parthd.protocol

import java.io.IOException
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.SerializationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class RpcOutcomeTest {

    @Test
    fun classifiesDaemonEntityNotFoundAndDirectoryNotFoundWithDistinctKinds() {
        val sessionMissing = classifyDaemonFailure(DaemonError(DaemonError.ENTITY_NOT_FOUND, "session missing"))
        assertEquals(RpcOutcome.NotFound("session missing", NotFoundKind.Entity), sessionMissing)

        val dirMissing = classifyDaemonFailure(DaemonError(DaemonError.INVALID_PARAMS, "Directory not found: /tmp/gone"))
        assertEquals(RpcOutcome.NotFound("Directory not found: /tmp/gone", NotFoundKind.Directory), dirMissing)
    }

    @Test
    fun separatesValidationRefusalAndInternalErrorFromNotFound() {
        val validationError = classifyDaemonFailure(DaemonError(DaemonError.INVALID_PARAMS, "Not a git repository"))
        assertEquals(RpcOutcome.Refused(DaemonError.INVALID_PARAMS, "Not a git repository"), validationError)

        val internalError = classifyDaemonFailure(DaemonError(DaemonError.INTERNAL_ERROR, "sqlite busy"))
        assertEquals(RpcOutcome.Refused(DaemonError.INTERNAL_ERROR, "sqlite busy"), internalError)

        val methodMissing = classifyDaemonFailure(DaemonError(DaemonError.METHOD_NOT_FOUND, "unknown method"))
        assertEquals(RpcOutcome.Refused(DaemonError.METHOD_NOT_FOUND, "unknown method"), methodMissing)

        val conflict = classifyDaemonFailure(DaemonError(DaemonError.CONFLICT, "stale base"))
        assertEquals(RpcOutcome.Refused(DaemonError.CONFLICT, "stale base"), conflict)
    }

    @Test
    fun classifiesAuthRejectionSeparately() {
        val daemonAuth = classifyDaemonFailure(DaemonError(DaemonError.AUTHENTICATION_ERROR, "token expired"))
        assertEquals(RpcOutcome.AuthRejected("token expired"), daemonAuth)

        val rest401 = classifyDaemonFailure(FactoryRestException(401, "unauthorized"))
        assertTrue(rest401 is RpcOutcome.AuthRejected)

        val rest403 = classifyDaemonFailure(FactoryRestException(403, "forbidden"))
        assertTrue(rest403 is RpcOutcome.AuthRejected)

        val rest404 = classifyDaemonFailure(FactoryRestException(404, "not found"))
        assertTrue(rest404 is RpcOutcome.NotFound)

        val rest500 = classifyDaemonFailure(FactoryRestException(500, "server error"))
        assertTrue(rest500 is RpcOutcome.Refused && rest500.code == 500)
    }

    @Test
    fun classifiesTransportAndTimeoutFailuresAsTransientAndDecodeFailuresAsRefused() {
        val lost = ConnectionLostException("socket closed")
        assertSame(lost, (classifyDaemonFailure(lost) as RpcOutcome.Transient).cause)

        val notConn = NotConnectedException(ConnectionState.Offline(OfflineReason.ComputerOffline))
        assertSame(notConn, (classifyDaemonFailure(notConn) as RpcOutcome.Transient).cause)

        val callTimeout = CallTimeoutException("session.load", 5.seconds)
        assertSame(callTimeout, (classifyDaemonFailure(callTimeout) as RpcOutcome.Transient).cause)

        val io = IOException("connection reset")
        assertSame(io, (classifyDaemonFailure(io) as RpcOutcome.Transient).cause)

        val badJson = SerializationException("unexpected token")
        assertEquals(RpcOutcome.Refused(code = null, detail = "unexpected token"), classifyDaemonFailure(badJson))
    }

    @Test
    fun rethrowsCancellationExceptionAndClassifiesTimeoutCancellationAsTransient() {
        try {
            runBlocking { runRpcOutcome { throw CancellationException("cancelled") } }
            fail("Expected CancellationException to be rethrown")
        } catch (e: CancellationException) {
            assertEquals("cancelled", e.message)
        }

        val outcome = runBlocking {
            runRpcOutcome {
                withTimeout(1) {
                    kotlinx.coroutines.delay(5_000)
                }
            }
        }
        assertTrue("Expected Transient for TimeoutCancellationException, got $outcome", outcome is RpcOutcome.Transient)
        assertTrue((outcome as RpcOutcome.Transient).cause is TimeoutCancellationException)
    }

    @Test
    fun describeFailureHandlesBlankDetailsRefusalCodesAndTransportCauses() {
        assertEquals("Not found.", RpcOutcome.NotFound("   ").describeFailure())
        assertEquals("Authentication rejected.", RpcOutcome.AuthRejected("").describeFailure())
        assertEquals("Request refused (-32602).", RpcOutcome.Refused(code = -32602, detail = " ").describeFailure())
        assertEquals("Request refused.", RpcOutcome.Refused(code = null, detail = null).describeFailure())
        assertEquals("nothing to commit", RpcOutcome.Refused(code = -32000, detail = "nothing to commit").describeFailure())
        assertEquals(
            "The connection was lost. Check your connection and try again.",
            RpcOutcome.Transient(ConnectionLostException("drop")).describeFailure(),
        )
        assertEquals(
            "The machine did not respond in time.",
            RpcOutcome.Transient(CallTimeoutException("m", 5.seconds)).describeFailure(),
        )
    }
}
