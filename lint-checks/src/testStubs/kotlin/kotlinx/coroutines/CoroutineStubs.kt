package kotlinx.coroutines

import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext

open class CancellationException(message: String? = null) : IllegalStateException(message)

class TimeoutCancellationException(message: String) : CancellationException(message)

interface Job : CoroutineContext.Element {
    fun cancel()
    companion object Key : CoroutineContext.Key<Job>
}

interface CompletableJob : Job

interface Deferred<out T> : Job {
    suspend fun await(): T
}

interface CoroutineScope {
    val coroutineContext: CoroutineContext
}

object GlobalScope : CoroutineScope {
    override val coroutineContext: CoroutineContext = EmptyCoroutineContext
}

abstract class CoroutineDispatcher : CoroutineContext.Element {
    override val key: CoroutineContext.Key<*> get() = Key
    companion object Key : CoroutineContext.Key<CoroutineDispatcher>
}

object Dispatchers {
    val Default: CoroutineDispatcher = object : CoroutineDispatcher() {}
    val IO: CoroutineDispatcher = object : CoroutineDispatcher() {}
    val Main: CoroutineDispatcher = object : CoroutineDispatcher() {}
}

class CoroutineName(val name: String) : CoroutineContext.Element {
    override val key: CoroutineContext.Key<*> get() = Key
    companion object Key : CoroutineContext.Key<CoroutineName>
}

interface CoroutineExceptionHandler : CoroutineContext.Element {
    companion object Key : CoroutineContext.Key<CoroutineExceptionHandler>
}

fun CoroutineExceptionHandler(handler: (CoroutineContext, Throwable) -> Unit): CoroutineExceptionHandler =
    object : CoroutineExceptionHandler {
        override val key: CoroutineContext.Key<*> get() = CoroutineExceptionHandler.Key
    }

enum class CoroutineStart { DEFAULT, LAZY, ATOMIC, UNDISPATCHED }

fun CoroutineScope(context: CoroutineContext): CoroutineScope = object : CoroutineScope {
    override val coroutineContext: CoroutineContext = context
}

fun MainScope(): CoroutineScope = CoroutineScope(Dispatchers.Main)

fun SupervisorJob(parent: Job? = null): CompletableJob = object : CompletableJob {
    override val key: CoroutineContext.Key<*> get() = Job.Key
    override fun cancel() {}
}

fun Job(parent: Job? = null): CompletableJob = object : CompletableJob {
    override val key: CoroutineContext.Key<*> get() = Job.Key
    override fun cancel() {}
}

val CoroutineContext.job: Job
    get() = this[Job] ?: error("No job")

fun CoroutineScope.cancel() {}

fun CoroutineScope.launch(
    context: CoroutineContext = EmptyCoroutineContext,
    start: CoroutineStart = CoroutineStart.DEFAULT,
    block: suspend CoroutineScope.() -> Unit,
): Job = Job()

fun <T> CoroutineScope.async(
    context: CoroutineContext = EmptyCoroutineContext,
    start: CoroutineStart = CoroutineStart.DEFAULT,
    block: suspend CoroutineScope.() -> T,
): Deferred<T> = object : Deferred<T> {
    override val key: CoroutineContext.Key<*> get() = Job.Key
    override fun cancel() {}
    override suspend fun await(): T = error("stub")
}
