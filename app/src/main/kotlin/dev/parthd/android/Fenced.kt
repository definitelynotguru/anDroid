package dev.parthd.android

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalForInheritanceCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicReference

/**
 * Holds state whose async answers can only be published through a [Ticket] minted when the work
 * began. Every [begin], [beginIf], or [invalidate] advances the holder's epoch atomically with
 * its state transition, so any late answer carrying an older ticket is rejected on [Ticket.commit].
 *
 * All transitions run under one leaf lock and never emit flows or run callbacks while holding it.
 * [state], [tickets], and [live] read directly from the canonical snapshot on every access and on
 * each collector's own turn, so observers never see a stale value after a transition returns.
 */
class Fenced<S>(
    initial: S,
    private val onCommitted: (() -> Unit)? = null,
) {
    /**
     * Capability passed to async work. Exposes only [isCurrent] and [commit] so async workers
     * cannot start new epochs or invalidate state without holding the owning [Fenced].
     */
    class Ticket<S> internal constructor(
        private val owner: Fenced<S>,
        internal val rootEpoch: Long,
        internal val key: Any? = null,
        internal val keyEpoch: Long = 0L,
    ) {
        val isCurrent: Boolean get() = owner.isCurrent(this)

        fun commit(transform: (S) -> S): Boolean = owner.commit(this, transform)

        internal fun belongsTo(holder: Fenced<*>): Boolean = owner === holder

        override fun equals(other: Any?): Boolean =
            other is Ticket<*> &&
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

    private data class Snapshot<S>(val version: Long, val value: S, val ticket: Ticket<S>)

    @OptIn(ExperimentalForInheritanceCoroutinesApi::class)
    private inner class View<R>(private val read: (Snapshot<S>) -> R) : StateFlow<R> {
        override val value: R get() = read(core.get())
        override val replayCache: List<R> get() = listOf(value)

        override suspend fun collect(collector: FlowCollector<R>): Nothing {
            var emitted = false
            var last: Any? = null
            tick.collect {
                val current = value
                if (!emitted || current != last) {
                    emitted = true
                    last = current
                    collector.emit(current)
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

    val value: S get() = core.get().value
    val state: StateFlow<S> = View { it.value }
    val tickets: StateFlow<Ticket<S>> = View { it.ticket }

    fun <R> live(select: (S) -> R): StateFlow<R> = View { select(it.value) }

    fun begin(transform: (S) -> S = { it }): Ticket<S> {
        val ticket = synchronized(lock) { advanceRootLocked { current, _ -> transform(current) } }
        notifyObservers()
        return ticket
    }

    fun beginIf(predicate: (S) -> Boolean, transform: (S) -> S): Ticket<S>? =
        beginIfWithTicket(predicate) { current, _ -> transform(current) }

    fun beginIfWithTicket(predicate: (S) -> Boolean, transform: (S, Ticket<S>) -> S): Ticket<S>? {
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

    /** Applies a synchronous state update under the lock without invalidating in-flight tickets. */
    fun updateIf(predicate: (S) -> Boolean, transform: (S) -> S): Boolean {
        val changed = synchronized(lock) {
            val current = core.get()
            if (!predicate(current.value)) return false
            val next = transform(current.value)
            if (next === current.value) return false
            core.set(Snapshot(current.version + 1L, next, current.ticket))
            true
        }
        if (changed) notifyObservers()
        return changed
    }

    fun beginKeyIfWithTicket(key: Any, predicate: (S) -> Boolean, transform: (S, Ticket<S>) -> S): Ticket<S>? {
        val ticket = synchronized(lock) {
            if (!predicate(core.get().value)) return null
            advanceKeyLocked(key, transform)
        }
        notifyObservers()
        return ticket
    }

    fun beginKeyIf(parent: Ticket<S>, key: Any, predicate: (S) -> Boolean, transform: (S) -> S): Ticket<S>? {
        val ticket = synchronized(lock) {
            if (!isCurrentLocked(parent) || !predicate(core.get().value)) return null
            advanceKeyLocked(key) { current, _ -> transform(current) }
        }
        notifyObservers()
        return ticket
    }

    fun invalidateKeys(parent: Ticket<S>, keys: Collection<Any>, transform: (S) -> S = { it }): Boolean {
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

    private fun isCurrent(ticket: Ticket<S>): Boolean = synchronized(lock) { isCurrentLocked(ticket) }

    private fun commit(ticket: Ticket<S>, transform: (S) -> S): Boolean {
        val committed = synchronized(lock) {
            if (!isCurrentLocked(ticket)) return false
            val current = core.get()
            core.set(Snapshot(current.version + 1L, transform(current.value), current.ticket))
            true
        }
        if (committed) notifyObservers()
        return committed
    }

    private fun advanceRootLocked(transform: (S, Ticket<S>) -> S): Ticket<S> {
        rootEpoch += 1L
        keyEpochs.clear()
        val ticket = Ticket(this, rootEpoch)
        val current = core.get()
        core.set(Snapshot(current.version + 1L, transform(current.value, ticket), ticket))
        return ticket
    }

    private fun advanceKeyLocked(key: Any, transform: (S, Ticket<S>) -> S): Ticket<S> {
        nextKeyEpoch += 1L
        keyEpochs[key] = nextKeyEpoch
        val ticket = Ticket(this, rootEpoch, key, nextKeyEpoch)
        val current = core.get()
        core.set(Snapshot(current.version + 1L, transform(current.value, ticket), current.ticket))
        return ticket
    }

    private fun isCurrentLocked(ticket: Ticket<S>): Boolean {
        if (!ticket.belongsTo(this) || ticket.rootEpoch != rootEpoch) return false
        val key = ticket.key ?: return true
        return keyEpochs[key] == ticket.keyEpoch
    }

    private fun notifyObservers() {
        val latest = core.get().version
        tick.update { current -> maxOf(current, latest) }
        onCommitted?.invoke()
    }
}

/**
 * Holds at most one active [Job] bound to the [Fenced.Ticket] that started it.
 * Stale registrations are rejected before replacing or cancelling the active job,
 * and [cancelStale] only cancels the active job when its ticket is no longer current.
 */
class FencedJob {
    private val lock = Any()
    private var active: Pair<Fenced.Ticket<*>, Job>? = null

    fun install(ticket: Fenced.Ticket<*>, job: Job): Boolean {
        var toCancel: Job? = null
        var admitted = false
        synchronized(lock) {
            if (ticket.isCurrent) {
                toCancel = active?.second
                active = ticket to job
                admitted = true
            } else {
                toCancel = job
            }
        }
        toCancel?.cancel()
        return admitted
    }

    fun start(ticket: Fenced.Ticket<*>, job: Job): Boolean {
        val admitted = install(ticket, job)
        if (admitted) job.start()
        return admitted
    }

    fun cancelStale() {
        val stale = synchronized(lock) {
            val current = active
            if (current != null && !current.first.isCurrent) {
                active = null
                current.second
            } else {
                null
            }
        }
        stale?.cancel()
    }
}

/**
 * Runs at most one in-flight query over a [Fenced] holder. Every [run] invalidates the previous
 * ticket and cancels the previous job before starting the new work; [cancel] invalidates the
 * current ticket and cancels only a stale job.
 */
class LatestQuery<S>(
    private val scope: CoroutineScope,
    initial: S,
    onCommitted: (() -> Unit)? = null,
) {
    private val holder = Fenced(initial, onCommitted)
    private val running = FencedJob()

    val value: S get() = holder.value
    val state: StateFlow<S> get() = holder.state

    fun run(
        onStart: (S) -> S = { it },
        work: suspend (Fenced.Ticket<S>) -> Unit,
    ): Fenced.Ticket<S> {
        val ticket = holder.begin(onStart)
        val job = scope.launch(start = CoroutineStart.LAZY) { work(ticket) }
        running.start(ticket, job)
        return ticket
    }

    fun cancel(transform: (S) -> S = { it }) {
        holder.invalidate(transform)
        running.cancelStale()
    }
}
