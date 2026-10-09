package dev.parthd.android.debug

/**
 * Writes every uncaught exception to the journal before the process dies. The write is
 * synchronous (the queue's writer coroutine may already be gone), then [exit] runs: by default
 * it chains to the previous default handler, or prints like the JVM would when there is none.
 * Tests inject [exit] so nothing actually dies.
 */
class CrashReporter(
    private val journal: DebugJournal,
    private val previous: Thread.UncaughtExceptionHandler? = Thread.getDefaultUncaughtExceptionHandler(),
    private val exit: (Thread, Throwable) -> Unit = { thread, error ->
        previous?.uncaughtException(thread, error) ?: error.printStackTrace()
    },
) : Thread.UncaughtExceptionHandler {
    fun install() = Thread.setDefaultUncaughtExceptionHandler(this)

    override fun uncaughtException(thread: Thread, error: Throwable) {
        try {
            journal.recordCrash(thread, error)
        } finally {
            exit(thread, error)
        }
    }
}
