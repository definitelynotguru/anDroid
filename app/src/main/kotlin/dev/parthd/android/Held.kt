package dev.parthd.android

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext

/**
 * Single-use release handle for a lifecycle hold (in-flight flag, refcount, URI grant, or open resource).
 * [close] runs the release action at most once even if called concurrently or repeatedly.
 */
class Hold private constructor(private val onRelease: () -> Unit) : AutoCloseable {
    private val released = AtomicBoolean(false)

    override fun close() {
        if (released.compareAndSet(false, true)) onRelease()
    }

    companion object {
        val NoOp: Hold = Hold {}.also { it.released.set(true) }

        fun once(onRelease: () -> Unit): Hold = Hold(onRelease)
    }
}

/**
 * Launches [block] on this scope and binds [hold] to the resulting [Job]'s completion, so [hold]
 * is guaranteed to close exactly once even when the scope is already cancelled, the job is
 * cancelled before its body runs, or [launch] fails synchronously.
 */
fun CoroutineScope.launchHeld(
    hold: Hold,
    context: CoroutineContext = EmptyCoroutineContext,
    block: suspend CoroutineScope.() -> Unit,
): Job {
    val job = try {
        launch(context = context, start = CoroutineStart.LAZY, block = block)
    } catch (t: Throwable) {
        hold.close()
        throw t
    }
    job.invokeOnCompletion { hold.close() }
    try {
        job.start()
    } catch (t: Throwable) {
        job.cancel()
        hold.close()
        throw t
    }
    return job
}

/**
 * Coordinates an asynchronous remote create with a caller-initiated close so the remote resource
 * is closed at most once, even when [close] arrives before readiness or while the create is in flight.
 */
class CreateCloseGate(alreadyCreated: Boolean, private val onCloseRemote: () -> Unit) {
    private enum class Phase { Waiting, Creating, Created, ClosingPending, Closed }

    private var phase = if (alreadyCreated) Phase.Created else Phase.Waiting

    val isCreated: Boolean
        get() = synchronized(this) { phase == Phase.Created }

    val isClosed: Boolean
        get() = synchronized(this) { phase == Phase.Closed }

    /**
     * Transitions from waiting for readiness to sending the remote create. Returns true if the
     * caller should send the create, or false if [close] already arrived (or create already began).
     */
    fun beginCreate(): Boolean = synchronized(this) {
        if (phase != Phase.Waiting) return false
        phase = Phase.Creating
        true
    }

    /**
     * Marks the remote resource created. Returns true if it is still open and should keep running,
     * or false if [close] already arrived (in which case [onCloseRemote] has been invoked).
     */
    fun onCreated(): Boolean {
        val shouldClose = synchronized(this) {
            when (phase) {
                Phase.Creating -> {
                    phase = Phase.Created
                    false
                }
                Phase.ClosingPending -> {
                    phase = Phase.Closed
                    true
                }
                Phase.Created -> return true
                Phase.Closed -> return false
                Phase.Waiting -> error("onCreated() called before beginCreate()")
            }
        }
        if (shouldClose) onCloseRemote()
        return !shouldClose
    }

    /** Settles a failed remote create to closed without invoking [onCloseRemote]. */
    fun onCreateFailed() {
        synchronized(this) {
            when (phase) {
                Phase.Waiting, Phase.Creating, Phase.ClosingPending -> phase = Phase.Closed
                Phase.Created, Phase.Closed -> Unit
            }
        }
    }

    /**
     * Closes the resource. Returns true when the caller should cancel the work job immediately
     * (either while waiting before create began, or after the resource was already created and
     * [onCloseRemote] ran), or false when a create is currently in flight (so [onCreated] will
     * invoke [onCloseRemote] once the create finishes) or the gate is already closing/closed.
     */
    fun close(): Boolean {
        var cancelImmediately = false
        var shouldCloseRemote = false
        synchronized(this) {
            when (phase) {
                Phase.Waiting -> {
                    phase = Phase.Closed
                    cancelImmediately = true
                }
                Phase.Creating -> {
                    phase = Phase.ClosingPending
                }
                Phase.Created -> {
                    phase = Phase.Closed
                    shouldCloseRemote = true
                    cancelImmediately = true
                }
                Phase.ClosingPending, Phase.Closed -> Unit
            }
        }
        if (shouldCloseRemote) onCloseRemote()
        return cancelImmediately
    }
}
