package dev.parthd.android

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext

class Hold private constructor() : AutoCloseable {
    override fun close() {}

    companion object {
        val NoOp: Hold = Hold()
        fun once(onRelease: () -> Unit): Hold = Hold()
    }
}

fun CoroutineScope.launchHeld(
    hold: Hold,
    context: CoroutineContext = EmptyCoroutineContext,
    start: CoroutineStart = CoroutineStart.DEFAULT,
    block: suspend CoroutineScope.() -> Unit,
): Job = Job()
