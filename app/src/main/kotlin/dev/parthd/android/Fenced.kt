package dev.parthd.android

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicReference

/**
 * Holds state whose async answers can only be published with a [Ticket] minted when the work
 * began. Every [begin], [beginIf], or [invalidate] advances the holder's epoch atomically with
 * its state transition, so any late answer carrying an older ticket is rejected on [commit].
 *
 * All transitions run under one leaf lock and never emit flows or run callbacks while holding it.
 * [live] reads [value] on the collector's own turn so an observer woken before an invalidation
 * never sees a pre-invalidation value.
 */
class Fenced<S>(
    initial: S,
    private val onCommitted: (() -> Unit)? = null,
) {
    class Ticket internal constructor(
        internal val owner: Fenced<*>,
        internal val rootEpoch: Long,
        internal val key: Any? = null,
        internal val keyEpoch: Long = 0L,
    ) {
        override fun equals(other: Any?): Boolean =
            other is Ticket &&
                owner === other.owner &&
                rootEpoch == other.rootEpoch &&
                key == other.key &&
                keyEpoch == other.keyEpoch

        override fun hashCode(): Int {
            var h = System.identityHashCode(owner)
            h = 31 * h + rootEpoch.hashCode()
            h = 31 * h + (key?.hashCode() ?: 0)
            h = 31 * h + keyEpoch.hashCode()
            return h
        }
    }

    private data class Snapshot<S>(val version: Long, val value: S, val ticket: Ticket)

    private inner class Drain<T>(private val read: (Snapshot<S>) -> T, private val emit: (T) -> Unit) {
        private var emittedVersion = 0L
        private var active = false

        fun flush() {
            while (true) {
                val target = synchronized(lock) {
                    if (active) return
                    val latest = core.get()
                    if (latest.version <= emittedVersion) return
                    active = true
                    latest
                }
                var completed = false
                try {
                    emit(read(target))
                    completed = true
                } finally {
                    synchronized(lock) {
                        if (completed && target.version > emittedVersion) emittedVersion = target.version
                        active = false
                    }
                }
            }
        }
    }

    private val lock = Any()
    private val core = AtomicReference(Snapshot(0L, initial, Ticket(this, 0L)))
    private var rootEpoch = 0L
    private var nextKeyEpoch = 0L
    private val keyEpochs = HashMap<Any, Long>()
    private val tick = MutableStateFlow(0L)
    private val _state = MutableStateFlow(initial)
    private val _tickets = MutableStateFlow(core.get().ticket)
    private val stateDrain = Drain({ it.value }) { _state.value = it }
    private val ticketDrain = Drain({ it.ticket }) { _tickets.value = it }

    val value: S get() = core.get().value
    val state: StateFlow<S> = _state.asStateFlow()
    val tickets: StateFlow<Ticket> = _tickets.asStateFlow()

    fun <R> live(select: (S) -> R): Flow<R> = tick.map { select(value) }.distinctUntilChanged()

    fun isCurrent(ticket: Ticket): Boolean = synchronized(lock) { isCurrentLocked(ticket) }

    fun begin(transform: (S) -> S = { it }): Ticket {
        val ticket = synchronized(lock) { advanceRootLocked { current, _ -> transform(current) } }
        notifyObservers()
        return ticket
    }

    fun beginIf(predicate: (S) -> Boolean, transform: (S) -> S): Ticket? =
        beginIfWithTicket(predicate) { current, _ -> transform(current) }

    fun beginIfWithTicket(predicate: (S) -> Boolean, transform: (S, Ticket) -> S): Ticket? {
        val ticket = synchronized(lock) {
            if (!predicate(core.get().value)) return null
            advanceRootLocked(transform)
        }
        notifyObservers()
        return ticket
    }

    fun invalidate(transform: (S) -> S = { it }) {
        synchronized(lock) { advanceRootLocked { current, _ -> transform(current) } }
        notifyObservers()
    }

    fun invalidateIf(predicate: (S) -> Boolean, transform: (S) -> S): Boolean {
        val changed = synchronized(lock) {
            if (!predicate(core.get().value)) return false
            advanceRootLocked { current, _ -> transform(current) }
            true
        }
        if (changed) notifyObservers()
        return changed
    }

    fun commit(ticket: Ticket, transform: (S) -> S): Boolean {
        val committed = synchronized(lock) {
            if (!isCurrentLocked(ticket)) return false
            val current = core.get()
            core.set(Snapshot(current.version + 1L, transform(current.value), current.ticket))
            true
        }
        if (committed) notifyObservers()
        return committed
    }

    fun beginKeyIfWithTicket(key: Any, predicate: (S) -> Boolean, transform: (S, Ticket) -> S): Ticket? {
        val ticket = synchronized(lock) {
            if (!predicate(core.get().value)) return null
            advanceKeyLocked(key, transform)
        }
        notifyObservers()
        return ticket
    }

    fun beginKeyIf(parent: Ticket, key: Any, predicate: (S) -> Boolean, transform: (S) -> S): Ticket? {
        val ticket = synchronized(lock) {
            if (!isCurrentLocked(parent) || !predicate(core.get().value)) return null
            advanceKeyLocked(key) { current, _ -> transform(current) }
        }
        notifyObservers()
        return ticket
    }

    fun invalidateKeys(parent: Ticket, keys: Collection<Any>, transform: (S) -> S = { it }): Boolean {
        val committed = synchronized(lock) {
            if (!isCurrentLocked(parent)) return false
            keys.forEach { keyEpochs.remove(it) }
            val current = core.get()
            core.set(Snapshot(current.version + 1L, transform(current.value), current.ticket))
            true
        }
        if (committed) notifyObservers()
        return committed
    }

    private fun advanceRootLocked(transform: (S, Ticket) -> S): Ticket {
        rootEpoch += 1L
        keyEpochs.clear()
        val ticket = Ticket(this, rootEpoch)
        val current = core.get()
        core.set(Snapshot(current.version + 1L, transform(current.value, ticket), ticket))
        return ticket
    }

    private fun advanceKeyLocked(key: Any, transform: (S, Ticket) -> S): Ticket {
        nextKeyEpoch += 1L
        keyEpochs[key] = nextKeyEpoch
        val ticket = Ticket(this, rootEpoch, key, nextKeyEpoch)
        val current = core.get()
        core.set(Snapshot(current.version + 1L, transform(current.value, ticket), current.ticket))
        return ticket
    }

    private fun isCurrentLocked(ticket: Ticket): Boolean {
        if (ticket.owner !== this || ticket.rootEpoch != rootEpoch) return false
        val key = ticket.key ?: return true
        return keyEpochs[key] == ticket.keyEpoch
    }

    private fun notifyObservers() {
        val latest = core.get().version
        tick.update { current -> maxOf(current, latest) }
        stateDrain.flush()
        onCommitted?.invoke()
        ticketDrain.flush()
    }
}

/**
 * Runs at most one in-flight query over a [Fenced] holder. Every [run] invalidates the previous
 * ticket and cancels the previous job before starting the new work; [cancel] invalidates the
 * current ticket and cancels the job atomically with its state transition.
 */
class LatestQuery<S>(
    private val scope: CoroutineScope,
    initial: S,
    onCommitted: (() -> Unit)? = null,
) {
    private val holder = Fenced(initial, onCommitted)
    private val jobLock = Any()
    private var active: Job? = null

    val value: S get() = holder.value
    val state: StateFlow<S> get() = holder.state

    fun run(
        onStart: (S) -> S = { it },
        work: suspend (Fenced.Ticket) -> Unit,
    ): Fenced.Ticket {
        val ticket = holder.begin(onStart)
        val job = scope.launch(start = CoroutineStart.LAZY) { work(ticket) }
        var toCancel: Job? = null
        var shouldStart = false
        synchronized(jobLock) {
            if (holder.isCurrent(ticket)) {
                toCancel = active
                active = job
                shouldStart = true
            } else {
                toCancel = job
            }
        }
        toCancel?.cancel()
        if (shouldStart) job.start()
        return ticket
    }

    fun commit(ticket: Fenced.Ticket, transform: (S) -> S): Boolean = holder.commit(ticket, transform)

    fun isCurrent(ticket: Fenced.Ticket): Boolean = holder.isCurrent(ticket)

    fun cancel(transform: (S) -> S = { it }) {
        holder.invalidate(transform)
        val previous = synchronized(jobLock) {
            val old = active
            active = null
            old
        }
        previous?.cancel()
    }
}
