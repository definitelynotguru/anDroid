package dev.parthd.android.chat

import dev.parthd.android.SessionKey

import dev.parthd.android.RequestKey

import dev.parthd.android.MachineId

import dev.parthd.protocol.AskUserAnswer
import dev.parthd.protocol.AskUserQuestion
import dev.parthd.protocol.AskUserRequest
import dev.parthd.protocol.PermissionAnswer
import dev.parthd.protocol.PermissionOption
import dev.parthd.protocol.PermissionRequest
import dev.parthd.protocol.NonBlankString
import dev.parthd.protocol.SessionEvent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ApprovalsBrokerTest {
    private val permission = PermissionRequest(
        sessionId = "s1",
        requestId = "r1",
        options = listOf(PermissionOption(NonBlankString("Yes, allow"), NonBlankString("proceed_once")), PermissionOption(NonBlankString("No, cancel"), NonBlankString("cancel"))),
    )
    private val question = AskUserRequest(
        sessionId = "s2",
        requestId = "r2",
        toolCallId = "tool-1",
        questions = listOf(AskUserQuestion(1, "Color", "Pick a color", listOf("Red", "Blue"))),
    )

    @Test
    fun aRequestIsPublishedUntilAnsweredAndTheAnswerGoesBackToTheDaemon() = runBlocking {
        val broker = ApprovalsBroker()
        val daemonSide = async { broker.handlersFor(MachineId("box")).onPermission(permission) }

        val published = withTimeout(5_000) { broker.pending.first { it.isNotEmpty() } }
        assertEquals(listOf(PendingRequest.Permission(MachineId("box"), permission)), published)
        assertEquals(published, published.forSession(SessionKey(MachineId("box"), "s1")))
        assertEquals(emptyList<PendingRequest>(), published.forSession(SessionKey(MachineId("laptop"), "s1")))

        assertTrue(broker.answer(RequestKey(MachineId("box"), "r1"), PermissionAnswer("proceed_once")))
        assertEquals(PermissionAnswer("proceed_once"), withTimeout(5_000) { daemonSide.await() })
        assertEquals(emptyList<PendingRequest>(), broker.pending.value)
        assertFalse("a second answer finds nothing", broker.answer(RequestKey(MachineId("box"), "r1"), PermissionAnswer("cancel")))
    }

    @Test
    fun aQuestionFromAnotherSessionStaysOutOfThisSessionsChat() = runBlocking {
        val broker = ApprovalsBroker()
        val daemonSide = async { broker.handlersFor(MachineId("box")).onAskUser(question) }
        val published = withTimeout(5_000) { broker.pending.first { it.isNotEmpty() } }

        assertEquals(emptyList<PendingRequest>(), published.forSession(SessionKey(MachineId("box"), "s1")))
        assertEquals(listOf(PendingRequest.Question(MachineId("box"), question)), published.forSession(SessionKey(MachineId("box"), "s2")))
        daemonSide.cancel()
    }

    @Test
    fun anAskUserAnswerCarriesTheChosenOption() = runBlocking {
        val broker = ApprovalsBroker()
        val daemonSide = async { broker.handlersFor(MachineId("box")).onAskUser(question) }
        withTimeout(5_000) { broker.pending.first { it.isNotEmpty() } }

        val answer = AskUserAnswer(listOf(AskUserAnswer.Answer(1, "Pick a color", "Red")))
        assertTrue(broker.answer(RequestKey(MachineId("box"), "r2"), answer))
        assertEquals(answer, withTimeout(5_000) { daemonSide.await() })
    }

    @Test
    fun aDroppedConnectionRemovesTheRequest() = runBlocking {
        val broker = ApprovalsBroker()
        val daemonSide = async { broker.handlersFor(MachineId("box")).onPermission(permission) }
        withTimeout(5_000) { broker.pending.first { it.isNotEmpty() } }

        daemonSide.cancel()
        withTimeout(5_000) { broker.pending.first { it.isEmpty() } }
        assertFalse(broker.answer(RequestKey(MachineId("box"), "r1"), PermissionAnswer("proceed_once")))
    }

    @Test
    fun aResentRequestSharesOneCardAndOneAnswer() = runBlocking {
        val broker = ApprovalsBroker()
        val first = async { broker.handlersFor(MachineId("box")).onPermission(permission) }
        withTimeout(5_000) { broker.pending.first { it.isNotEmpty() } }
        val resent = async { broker.handlersFor(MachineId("box")).onPermission(permission) }

        // The first socket dropping must not take the copy the new socket is waiting on.
        first.cancel()
        first.join()
        assertEquals(1, broker.pending.value.size)

        assertTrue(broker.answer(RequestKey(MachineId("box"), "r1"), PermissionAnswer("proceed_once")))
        assertEquals(PermissionAnswer("proceed_once"), withTimeout(5_000) { resent.await() })
        assertEquals(emptyList<PendingRequest>(), broker.pending.value)
    }

    @Test
    fun requestsOnDifferentMachinesStayApart() = runBlocking {
        val broker = ApprovalsBroker()
        val onBox = async { broker.handlersFor(MachineId("box")).onPermission(permission) }
        val onLaptop = async { broker.handlersFor(MachineId("laptop")).onPermission(permission) }
        withTimeout(5_000) { broker.pending.first { it.size == 2 } }

        assertTrue(broker.answer(RequestKey(MachineId("laptop"), "r1"), PermissionAnswer("cancel")))
        assertEquals(PermissionAnswer("cancel"), withTimeout(5_000) { onLaptop.await() })
        assertEquals(listOf(PendingRequest.Permission(MachineId("box"), permission)), broker.pending.value)
        onBox.cancel()
    }

    @Test
    fun aRequestAnsweredByAnotherClientIsWithdrawnWhenTheResolutionComesAfterIt() = runBlocking {
        val broker = ApprovalsBroker()
        val daemonSide = async { runCatching { broker.handlersFor(MachineId("box")).onPermission(permission) } }
        withTimeout(5_000) { broker.pending.first { it.isNotEmpty() } }

        broker.withdrawResolved(MachineId("box"), SessionEvent.PermissionResolved("s1", "r1", selectedOption = "proceed_once"))

        assertTrue(withTimeout(5_000) { daemonSide.await() }.exceptionOrNull() is CancellationException)
        assertEquals(emptyList<PendingRequest>(), broker.pending.value)
    }

    // The connection publishes events and starts request handlers independently, so the
    // resolution can reach the broker before the handler that it resolves.
    @Test
    fun aPermissionResolvedBeforeItsHandlerRegistersEndsAtOnceWithoutACard() = runBlocking {
        val broker = ApprovalsBroker()
        broker.withdrawResolved(MachineId("box"), SessionEvent.PermissionResolved("s1", "r1", selectedOption = "proceed_once"))

        assertEndsWithdrawnWithoutACard(broker) { broker.handlersFor(MachineId("box")).onPermission(permission) }
        val otherMachine = async { runCatching { broker.handlersFor(MachineId("laptop")).onPermission(permission) } }
        withTimeout(5_000) { broker.pending.first { it.isNotEmpty() } }
        otherMachine.cancel()
    }

    @Test
    fun anAskUserWhoseToolFinishedBeforeItsHandlerRegistersEndsAtOnceWithoutACard() = runBlocking {
        val broker = ApprovalsBroker()
        broker.withdrawResolved(MachineId("box"), SessionEvent.ToolResult("s2", messageId = "a1", toolUseId = "tool-1"))

        assertEndsWithdrawnWithoutACard(broker) { broker.handlersFor(MachineId("box")).onAskUser(question) }
    }

    @Test
    fun manyResolutionsOnOneMachineDoNotForgetAnotherMachines() = runBlocking {
        val broker = ApprovalsBroker()
        broker.withdrawResolved(MachineId("box"), SessionEvent.PermissionResolved("s1", "r1", selectedOption = "proceed_once"))
        repeat(300) { broker.withdrawResolved(MachineId("laptop"), SessionEvent.PermissionResolved("s1", "busy-$it", selectedOption = "cancel")) }

        assertEndsWithdrawnWithoutACard(broker) { broker.handlersFor(MachineId("box")).onPermission(permission) }
    }

    private suspend fun assertEndsWithdrawnWithoutACard(broker: ApprovalsBroker, handler: suspend () -> Any) = coroutineScope {
        val daemonSide = async { runCatching { handler() } }
        val outcome = withTimeoutOrNull(2_000) { daemonSide.await() }
        daemonSide.cancel()
        assertNotNull("the late handler should end at once", outcome)
        assertTrue(outcome!!.exceptionOrNull() is CancellationException)
        assertEquals(emptyList<PendingRequest>(), broker.pending.value)
    }
}
