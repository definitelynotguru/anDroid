package dev.parthd.android.chat

import dev.parthd.android.machines.ServerRequestBroker
import dev.parthd.protocol.AskUserAnswer
import dev.parthd.protocol.AskUserRequest
import dev.parthd.protocol.DaemonConnection
import dev.parthd.protocol.PermissionAnswer
import dev.parthd.protocol.PermissionRequest
import dev.parthd.protocol.ServerRequestHandlers
import dev.parthd.protocol.SessionEvent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** A server request waiting on the user. [requestId] is the JSON-RPC id, unique per machine. */
sealed interface PendingRequest {
    val machineId: String
    val sessionId: String
    val requestId: String

    data class Permission(override val machineId: String, val request: PermissionRequest) : PendingRequest {
        override val sessionId get() = request.sessionId
        override val requestId get() = request.requestId
    }

    data class Question(override val machineId: String, val request: AskUserRequest) : PendingRequest {
        override val sessionId get() = request.sessionId
        override val requestId get() = request.requestId
    }
}

/**
 * Holds every permission and AskUser request across machines until the user answers it. Each
 * daemon request suspends in [handlersFor] until [answer] completes it; when the connection drops
 * the request is cancelled and leaves [pending]. Thread-safe.
 */
class ApprovalsBroker : ServerRequestBroker {
    private class Entry(val request: PendingRequest, val answer: CompletableDeferred<Any>) {
        var waiters = 0
    }

    private val lock = Any()
    private var closed = false
    private val entries = LinkedHashMap<Pair<String, String>, Entry>()

    // A resolution can be processed before the handler for its request registers, so the last
    // [RESOLVED_MEMORY] of each kind are kept per machine for a late handler to find.
    private val resolvedRequests = mutableMapOf<String, LinkedHashSet<String>>()
    private val resolvedTools = mutableMapOf<String, LinkedHashSet<String>>()

    private val _pending = MutableStateFlow<List<PendingRequest>>(emptyList())

    /** Oldest first. */
    val pending: StateFlow<List<PendingRequest>> = _pending.asStateFlow()

    fun close() {
        val active = synchronized(lock) {
            closed = true
            resolvedRequests.clear()
            resolvedTools.clear()
            entries.values.toList().also {
                entries.clear()
                publish()
            }
        }
        active.forEach { it.answer.cancel(CancellationException(SIGNED_OUT)) }
    }

    override fun handlersFor(machineId: String): ServerRequestHandlers = object : ServerRequestHandlers {
        override suspend fun onPermission(request: PermissionRequest): PermissionAnswer =
            await(PendingRequest.Permission(machineId, request)) as PermissionAnswer

        override suspend fun onAskUser(request: AskUserRequest): AskUserAnswer =
            await(PendingRequest.Question(machineId, request)) as AskUserAnswer
    }

    /** False when the request is gone: answered elsewhere, or its connection dropped. */
    fun answer(machineId: String, requestId: String, answer: PermissionAnswer): Boolean = complete(machineId, requestId, answer)

    fun answer(machineId: String, requestId: String, answer: AskUserAnswer): Boolean = complete(machineId, requestId, answer)

    /**
     * Drops requests another client already answered: `permission_resolved` names the request,
     * and an AskUser is over once its tool has a result. The daemon gets no reply from here.
     * Subscribed before this returns, since [DaemonConnection.events] does not replay.
     */
    override fun follow(scope: CoroutineScope, machineId: String, connection: DaemonConnection) {
        scope.launch(start = CoroutineStart.UNDISPATCHED) { connection.events.collect { withdrawResolved(machineId, it) } }
    }

    internal fun withdrawResolved(machineId: String, event: SessionEvent) {
        when (event) {
            is SessionEvent.PermissionResolved -> withdraw(machineId, resolvedRequests, event.requestId) { it.requestId == event.requestId }
            is SessionEvent.ToolResult -> withdraw(machineId, resolvedTools, event.toolUseId) {
                it is PendingRequest.Question && it.request.toolCallId == event.toolUseId
            }
            else -> {}
        }
    }

    private suspend fun await(request: PendingRequest): Any {
        val key = request.machineId to request.requestId
        // load_session re-sends a pending request, so a second copy waits on the first one's answer,
        // and the entry stays until the last copy is answered or cancelled.
        val entry = synchronized(lock) {
            if (closed || resolved(request)) return@synchronized null
            entries.getOrPut(key) { Entry(request, CompletableDeferred()) }.also {
                it.waiters++
                publish()
            }
        } ?: throw CancellationException(ANSWERED_ELSEWHERE)
        try {
            return entry.answer.await()
        } finally {
            synchronized(lock) {
                entry.waiters--
                if (entry.waiters == 0 && entries[key] === entry) {
                    entries.remove(key)
                    publish()
                }
            }
        }
    }

    private fun complete(machineId: String, requestId: String, value: Any): Boolean = synchronized(lock) {
        if (closed) return false
        val entry = entries.remove(machineId to requestId) ?: return false
        publish()
        entry.answer.complete(value)
    }

    private fun withdraw(machineId: String, memory: MutableMap<String, LinkedHashSet<String>>, id: String, matches: (PendingRequest) -> Boolean) =
        synchronized(lock) {
            if (closed) return@synchronized
            val recent = memory.getOrPut(machineId) { LinkedHashSet() }
            recent.add(id)
            if (recent.size > RESOLVED_MEMORY) recent.remove(recent.first())
            val gone = entries.filter { (key, entry) -> key.first == machineId && matches(entry.request) }.keys
            if (gone.isEmpty()) return@synchronized
            gone.forEach { entries.remove(it)?.answer?.cancel(CancellationException(ANSWERED_ELSEWHERE)) }
            publish()
        }

    private fun resolved(request: PendingRequest) = resolvedRequests[request.machineId]?.contains(request.requestId) == true ||
        (request is PendingRequest.Question && resolvedTools[request.machineId]?.contains(request.request.toolCallId) == true)

    private fun publish() {
        _pending.value = entries.values.map { it.request }
    }

    private companion object {
        const val RESOLVED_MEMORY = 256
        const val ANSWERED_ELSEWHERE = "answered by another client"
        const val SIGNED_OUT = "account session closed"
    }
}

fun List<PendingRequest>.forSession(machineId: String, sessionId: String) = filter { it.machineId == machineId && it.sessionId == sessionId }
