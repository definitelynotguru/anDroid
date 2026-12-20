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
    start: CoroutineStart = CoroutineStart.DEFAULT,
    block: suspend CoroutineScope.() -> Unit,
): Job {
    val deferStart = start == CoroutineStart.DEFAULT
    val job = try {
        launch(context = context, start = if (deferStart) CoroutineStart.LAZY else start, block = block)
    } catch (t: Throwable) {
        hold.close()
        throw t
    }
    job.invokeOnCompletion { hold.close() }
    if (deferStart) {
        try {
            job.start()
        } catch (t: Throwable) {
            job.cancel()
            hold.close()
            throw t
        }
    }
    return job
}

/**
 * Coordinates an asynchronous remote create with a caller-initiated close so the remote resource
 * is closed at most once, even when [close] arrives while the create is still in flight.
 */
class CreateCloseGate(alreadyCreated: Boolean, private val onCloseRemote: () -> Unit) {
    private enum class Phase { Pending, Created, ClosingPending, Closed }

    private var phase = if (alreadyCreated) Phase.Created else Phase.Pending

    val isCreated: Boolean
        get() = synchronized(this) { phase == Phase.Created }

    /**
     * Marks the remote resource created. Returns true if it is still open and should keep running,
     * or false if [close] already arrived (in which case [onCloseRemote] has been invoked).
     */
    fun onCreated(): Boolean {
        val shouldClose = synchronized(this) {
            when (phase) {
                Phase.Pending -> {
                    phase = Phase.Created
                    false
                }
                Phase.ClosingPending -> {
                    phase = Phase.Closed
                    true
                }
                Phase.Created -> return true
                Phase.Closed -> return false
            }
        }
        if (shouldClose) onCloseRemote()
        return !shouldClose
    }

    /**
     * Closes the resource. Returns true when it was already created (so [onCloseRemote] ran and the
     * caller may cancel the work job), or false when the create is still in flight (so [onCreated]
     * will invoke [onCloseRemote] once the create finishes) or already closed.
     */
    fun close(): Boolean {
        val shouldClose = synchronized(this) {
            when (phase) {
                Phase.Pending -> {
                    phase = Phase.ClosingPending
                    false
                }
                Phase.Created -> {
                    phase = Phase.Closed
                    true
                }
                Phase.ClosingPending, Phase.Closed -> false
            }
        }
        if (shouldClose) onCloseRemote()
        return shouldClose
    }
}
