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
        val sessionErr = DaemonError(DaemonError.ENTITY_NOT_FOUND, "session missing")
        val sessionMissing = classifyDaemonFailure(sessionErr)
        assertEquals(RpcOutcome.NotFound("session missing", NotFoundKind.Entity, sessionErr), sessionMissing)
        assertSame(sessionErr, sessionMissing.causeOrNull())

        val dirErr = DaemonError(DaemonError.INVALID_PARAMS, "Directory not found: /tmp/gone")
        val dirMissing = classifyDaemonFailure(dirErr)
        assertEquals(RpcOutcome.NotFound("Directory not found: /tmp/gone", NotFoundKind.Directory, dirErr), dirMissing)
        assertSame(dirErr, dirMissing.causeOrNull())

        val exactDirErr = DaemonError(DaemonError.INVALID_PARAMS, "Directory not found")
        assertEquals(RpcOutcome.NotFound("Directory not found", NotFoundKind.Directory, exactDirErr), classifyDaemonFailure(exactDirErr))

        val parenDirErr = DaemonError(DaemonError.INVALID_PARAMS, "Directory not found (/tmp/gone)")
        assertEquals(RpcOutcome.NotFound("Directory not found (/tmp/gone)", NotFoundKind.Directory, parenDirErr), classifyDaemonFailure(parenDirErr))
    }

    @Test
    fun classifiesPermissionDeniedContainingDirectoryNotFoundAsRefused() {
        val permErr = DaemonError(DaemonError.INVALID_PARAMS, "Permission denied: /repo/Directory not found")
        assertEquals(
            RpcOutcome.Refused(DaemonError.INVALID_PARAMS, "Permission denied: /repo/Directory not found", permErr),
            classifyDaemonFailure(permErr),
        )
    }

    @Test
    fun separatesValidationRefusalAndInternalErrorFromNotFound() {
        val validationErr = DaemonError(DaemonError.INVALID_PARAMS, "Not a git repository")
        assertEquals(RpcOutcome.Refused(DaemonError.INVALID_PARAMS, "Not a git repository", validationErr), classifyDaemonFailure(validationErr))

        val internalErr = DaemonError(DaemonError.INTERNAL_ERROR, "sqlite busy")
        assertEquals(RpcOutcome.Refused(DaemonError.INTERNAL_ERROR, "sqlite busy", internalErr), classifyDaemonFailure(internalErr))

        val methodErr = DaemonError(DaemonError.METHOD_NOT_FOUND, "unknown method")
        assertEquals(RpcOutcome.Refused(DaemonError.METHOD_NOT_FOUND, "unknown method", methodErr), classifyDaemonFailure(methodErr))

        val conflictErr = DaemonError(DaemonError.CONFLICT, "stale base")
        assertEquals(RpcOutcome.Refused(DaemonError.CONFLICT, "stale base", conflictErr), classifyDaemonFailure(conflictErr))
    }

    @Test
    fun classifiesAuthRejectionSeparately() {
        val authErr = DaemonError(DaemonError.AUTHENTICATION_ERROR, "token expired")
        val daemonAuth = classifyDaemonFailure(authErr)
        assertEquals(RpcOutcome.AuthRejected("token expired", authErr), daemonAuth)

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
        assertEquals(RpcOutcome.Refused(code = null, detail = "unexpected token", cause = badJson), classifyDaemonFailure(badJson))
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
    fun propagatesOuterWithTimeoutCancellationInsteadOfReturningTransient() {
        var ranAfter = false
        try {
            runBlocking {
                withTimeout(20) {
                    runRpcOutcome {
                        kotlinx.coroutines.delay(5_000)
                    }
                    ranAfter = true
                }
            }
            fail("Expected outer withTimeout TimeoutCancellationException to propagate")
        } catch (_: TimeoutCancellationException) {
            assertEquals(false, ranAfter)
        }
    }

    @Test
    fun describeFailureHandlesBlankDetailsRefusalCodesAndTransportCauses() {
        assertEquals("Not found.", RpcOutcome.NotFound("   ").describeFailure())
        assertEquals("Authentication rejected.", RpcOutcome.AuthRejected("").describeFailure())
        assertEquals("Request refused (-32602).", RpcOutcome.Refused(code = -32602, detail = " ").describeFailure())
        assertEquals("Request refused.", RpcOutcome.Refused(code = null, detail = null).describeFailure())
        assertEquals("IllegalStateException", classifyDaemonFailure(IllegalStateException()).describeFailure())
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

    @Test
    fun describeFailureKeepsPlainIOMessagesAndMasksSubclasses() {
        assertEquals("connection reset", RpcOutcome.Transient(IOException("connection reset")).describeFailure())
        assertEquals("Check your connection.", RpcOutcome.Transient(IOException("")).describeFailure())
        class CustomIo(message: String) : IOException(message)
        assertEquals("Check your connection.", RpcOutcome.Transient(CustomIo("HTTP 401 rejected")).describeFailure())
    }
}
