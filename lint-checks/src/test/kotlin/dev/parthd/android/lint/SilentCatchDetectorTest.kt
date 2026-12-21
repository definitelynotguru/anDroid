package dev.parthd.android.lint

import com.android.tools.lint.checks.infrastructure.LintDetectorTest.java
import com.android.tools.lint.checks.infrastructure.LintDetectorTest.kotlin
import com.android.tools.lint.checks.infrastructure.TestFile
import com.android.tools.lint.checks.infrastructure.TestFiles.bytes
import com.android.tools.lint.checks.infrastructure.TestFiles.jar
import com.android.tools.lint.checks.infrastructure.TestLintTask.lint
import java.io.File
import java.util.jar.JarFile
import org.junit.Test

class SilentCatchDetectorTest {

    private fun check(vararg files: TestFile) = lint()
        .allowMissingSdk()
        .issues(
            SilentCatchDetector.SWALLOWED_CANCELLATION_ISSUE,
            SilentCatchDetector.SILENT_BROAD_CATCH_ISSUE,
        )
        .files(precompiledStubsJar, *files)
        .run()

    @Test
    fun flagsBareCatchReturningNullInSuspendFunction() {
        check(
            kotlin(
                """
                package dev.parthd.android.machines

                import kotlinx.coroutines.CancellationException

                class Checker {
                    suspend fun check(): Boolean? = try {
                        true
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        null
                    }
                }
                """,
            ).indented(),
        ).expect(
            """
            src/dev/parthd/android/machines/Checker.kt:10: Error: Silent broad catch of Exception collapses failures into a sentinel value and hides transient vs permanent errors. Use callOutcome / runRpcOutcome with an exhaustive when on RpcOutcome, catch a specific exception type, or propagate a typed failure state. [SilentBroadCatch]
                } catch (_: Exception) {
                  ^
            1 errors, 0 warnings
            """.trimIndent(),
        )
    }

    @Test
    fun flagsBareCatchReturningEmptyListLikePastComposerSuggestions() {
        check(
            kotlin(
                """
                package dev.parthd.android.chat

                import kotlinx.coroutines.CancellationException

                class Suggestions {
                    suspend fun fetch(): List<String> = try {
                        listOf("a.kt")
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        emptyList()
                    }
                }
                """,
            ).indented(),
        ).expect(
            """
            src/dev/parthd/android/chat/Suggestions.kt:10: Error: Silent broad catch of Exception collapses failures into a sentinel value and hides transient vs permanent errors. Use callOutcome / runRpcOutcome with an exhaustive when on RpcOutcome, catch a specific exception type, or propagate a typed failure state. [SilentBroadCatch]
                } catch (_: Exception) {
                  ^
            1 errors, 0 warnings
            """.trimIndent(),
        )
    }

    @Test
    fun flagsLoggedThenNullCatchInSuspendRepositoryLikePastFolderChecks() {
        check(
            kotlin(
                """
                package dev.parthd.android.machines

                import kotlinx.coroutines.CancellationException

                class Logger {
                    fun record(msg: String) {}
                }

                class Repo(private val debug: Logger) {
                    suspend fun exists(): Boolean? = try {
                        true
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        debug.record(e.message ?: "failed")
                        null
                    }
                }
                """,
            ).indented(),
        ).expect(
            """
            src/dev/parthd/android/machines/Logger.kt:14: Error: Silent broad catch of Exception collapses failures into a sentinel value and hides transient vs permanent errors. Use callOutcome / runRpcOutcome with an exhaustive when on RpcOutcome, catch a specific exception type, or propagate a typed failure state. [SilentBroadCatch]
                } catch (e: Exception) {
                  ^
            1 errors, 0 warnings
            """.trimIndent(),
        )
    }

    @Test
    fun flagsSwallowedCancellationInSuspendFunctionAndLaunchLambda() {
        check(
            kotlin(
                """
                package dev.parthd.android.missions

                import kotlinx.coroutines.CoroutineScope
                import kotlinx.coroutines.launch

                class Loader(private val scope: CoroutineScope) {
                    var failed: String? = null

                    suspend fun load() {
                        try {
                            failed = null
                        } catch (e: Exception) {
                            failed = e.message
                        }
                    }

                    fun start() {
                        scope.launch {
                            try {
                                failed = null
                            } catch (e: Throwable) {
                                failed = e.message
                            }
                        }
                    }
                }
                """,
            ).indented(),
        ).expect(
            """
            src/dev/parthd/android/missions/Loader.kt:12: Error: Catching Exception in a suspend context swallows CancellationException and breaks structured concurrency. Rethrow CancellationException before catching Exception, or use callOutcome / runRpcOutcome. [SwallowedCancellation]
                    } catch (e: Exception) {
                      ^
            src/dev/parthd/android/missions/Loader.kt:21: Error: Catching Throwable in a suspend context swallows CancellationException and breaks structured concurrency. Rethrow CancellationException before catching Throwable, or use callOutcome / runRpcOutcome. [SwallowedCancellation]
                        } catch (e: Throwable) {
                          ^
            2 errors, 0 warnings
            """.trimIndent(),
        )
    }

    @Test
    fun flagsGuardedSilentCatchReturningSentinel() {
        check(
            kotlin(
                """
                package dev.parthd.android.chat

                import kotlinx.coroutines.CancellationException
                import kotlinx.coroutines.TimeoutCancellationException

                class Logger {
                    fun record(msg: String) {}
                }

                class GuardedSilent(private val debug: Logger) {
                    suspend fun fetchNull(): String? = try {
                        "ok"
                    } catch (e: Exception) {
                        if (e is CancellationException) throw e
                        null
                    }

                    suspend fun fetchEmpty(): List<String> = try {
                        listOf("a")
                    } catch (e: Exception) {
                        if (e is CancellationException) throw e
                        emptyList()
                    }

                    suspend fun fetchLoggedNull(): String? = try {
                        "ok"
                    } catch (e: Exception) {
                        if (e is CancellationException && e !is TimeoutCancellationException) throw e
                        debug.record(e.message ?: "failed")
                        null
                    }
                }
                """,
            ).indented(),
        ).expect(
            """
            src/dev/parthd/android/chat/Logger.kt:13: Error: Silent broad catch of Exception collapses failures into a sentinel value and hides transient vs permanent errors. Use callOutcome / runRpcOutcome with an exhaustive when on RpcOutcome, catch a specific exception type, or propagate a typed failure state. [SilentBroadCatch]
                } catch (e: Exception) {
                  ^
            src/dev/parthd/android/chat/Logger.kt:20: Error: Silent broad catch of Exception collapses failures into a sentinel value and hides transient vs permanent errors. Use callOutcome / runRpcOutcome with an exhaustive when on RpcOutcome, catch a specific exception type, or propagate a typed failure state. [SilentBroadCatch]
                } catch (e: Exception) {
                  ^
            src/dev/parthd/android/chat/Logger.kt:27: Error: Silent broad catch of Exception collapses failures into a sentinel value and hides transient vs permanent errors. Use callOutcome / runRpcOutcome with an exhaustive when on RpcOutcome, catch a specific exception type, or propagate a typed failure state. [SilentBroadCatch]
                } catch (e: Exception) {
                  ^
            3 errors, 0 warnings
            """.trimIndent(),
        )
    }

    @Test
    fun flagsSwallowedCancellationBeforeUnrelatedThrow() {
        check(
            kotlin(
                """
                package dev.parthd.android.chat

                import kotlinx.coroutines.CancellationException

                class BadCancelGuard {
                    suspend fun loadIf(): String? = try {
                        "ok"
                    } catch (e: Exception) {
                        if (e is CancellationException) return null
                        throw e
                    }

                    suspend fun loadWhen(): String? = try {
                        "ok"
                    } catch (e: Exception) {
                        when (e) {
                            is CancellationException -> return null
                            else -> throw e
                        }
                    }
                }
                """,
            ).indented(),
        ).expect(
            """
            src/dev/parthd/android/chat/BadCancelGuard.kt:8: Error: Catching Exception in a suspend context swallows CancellationException and breaks structured concurrency. Rethrow CancellationException before catching Exception, or use callOutcome / runRpcOutcome. [SwallowedCancellation]
                } catch (e: Exception) {
                  ^
            src/dev/parthd/android/chat/BadCancelGuard.kt:15: Error: Catching Exception in a suspend context swallows CancellationException and breaks structured concurrency. Rethrow CancellationException before catching Exception, or use callOutcome / runRpcOutcome. [SwallowedCancellation]
                } catch (e: Exception) {
                  ^
            2 errors, 0 warnings
            """.trimIndent(),
        )
    }

    @Test
    fun flagsEmptyBroadCatchInNonSuspendCode() {
        check(
            kotlin(
                """
                package dev.parthd.android.settings

                class Store {
                    fun save() {
                        try {
                            Unit
                        } catch (_: Exception) {
                        }
                    }
                }
                """,
            ).indented(),
        ).expect(
            """
            src/dev/parthd/android/settings/Store.kt:7: Error: Silent broad catch of Exception collapses failures into a sentinel value and hides transient vs permanent errors. Use callOutcome / runRpcOutcome with an exhaustive when on RpcOutcome, catch a specific exception type, or propagate a typed failure state. [SilentBroadCatch]
                    } catch (_: Exception) {
                      ^
            1 errors, 0 warnings
            """.trimIndent(),
        )
    }

    @Test
    fun allowsTypedCatchAndRethrownCancellationAndTypedFailurePropagation() {
        check(
            kotlin(
                """
                package dev.parthd.android.chat

                import java.io.IOException
                import kotlinx.coroutines.CancellationException
                import kotlinx.coroutines.TimeoutCancellationException

                sealed interface LoadResult {
                    data class Ok(val v: String) : LoadResult
                    data class Failed(val msg: String) : LoadResult
                }

                class GoodRepo {
                    suspend fun load(): LoadResult = try {
                        LoadResult.Ok("ok")
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        LoadResult.Failed(e.message ?: "err")
                    }

                    suspend fun loadWithGuard(): LoadResult = try {
                        LoadResult.Ok("ok")
                    } catch (e: Exception) {
                        if (e is CancellationException && e !is TimeoutCancellationException) throw e
                        LoadResult.Failed(e.message ?: "err")
                    }

                    fun parse(): String? = try {
                        "x"
                    } catch (_: IOException) {
                        null
                    }

                    suspend fun cleanupAndRethrow() {
                        try {
                            Unit
                        } catch (t: Throwable) {
                            throw t
                        }
                    }
                }
                """,
            ).indented(),
        ).expectClean()
    }

    @Test
    fun allowsNonSuspendLifecycleCleanupThatLogs() {
        check(
            kotlin(
                """
                package dev.parthd.android

                class Logger {
                    fun record(msg: String) {}
                }

                class Session(private val debug: Logger) {
                    fun closeSafely(block: () -> Unit) {
                        try {
                            block()
                        } catch (e: Exception) {
                            debug.record(e.message ?: "close failed")
                        }
                    }
                }
                """,
            ).indented(),
        ).expectClean()
    }

    @Test
    fun flagsSwallowedCancellationThroughInlineForEachLambda() {
        check(
            kotlin(
                """
                package dev.parthd.android.sessions

                class BatchLoader {
                    var failed: String? = null

                    suspend fun loadAll(items: List<String>) {
                        items.forEach { item ->
                            try {
                                failed = item
                            } catch (e: Exception) {
                                failed = e.message
                            }
                        }
                    }
                }
                """,
            ).indented(),
        ).expect(
            """
            src/dev/parthd/android/sessions/BatchLoader.kt:10: Error: Catching Exception in a suspend context swallows CancellationException and breaks structured concurrency. Rethrow CancellationException before catching Exception, or use callOutcome / runRpcOutcome. [SwallowedCancellation]
                        } catch (e: Exception) {
                          ^
            1 errors, 0 warnings
            """.trimIndent(),
        )
    }

    @Test
    fun flagsSwallowedCancellationInsideCustomInlineHelperInSuspendFunction() {
        check(
            kotlin(
                """
                package dev.parthd.android.auth

                class InlineHolder {
                    var failed: String? = null

                    private inline fun guarded(block: () -> Unit) = block()

                    suspend fun signIn() {
                        guarded {
                            try {
                                failed = null
                            } catch (e: Exception) {
                                failed = e.message
                            }
                        }
                    }
                }
                """,
            ).indented(),
        ).expect(
            """
            src/dev/parthd/android/auth/InlineHolder.kt:12: Error: Catching Exception in a suspend context swallows CancellationException and breaks structured concurrency. Rethrow CancellationException before catching Exception, or use callOutcome / runRpcOutcome. [SwallowedCancellation]
                        } catch (e: Exception) {
                          ^
            1 errors, 0 warnings
            """.trimIndent(),
        )
    }

    @Test
    fun allowsNonSuspendForEachLambdaWithLoggedCatch() {
        check(
            kotlin(
                """
                package dev.parthd.android.chat

                class Runner {
                    val errors = mutableListOf<String>()

                    fun each(items: List<() -> Unit>) {
                        items.forEach {
                            try {
                                it()
                            } catch (e: Exception) {
                                errors += e.message ?: "failed"
                            }
                        }
                    }
                }
                """,
            ).indented(),
        ).expectClean()
    }

    @Test
    fun respectsSuppressSilentBroadCatch() {
        check(
            kotlin(
                """
                package dev.parthd.android.debug

                class Journal {
                    @Suppress("SilentBroadCatch")
                    fun record(): String? = try {
                        "ok"
                    } catch (_: Exception) {
                        null
                    }
                }
                """,
            ).indented(),
        ).expectClean()
    }

    @Test
    fun flagsWhenGuardedSilentCatchReturningSentinel() {
        check(
            kotlin(
                """
                package dev.parthd.android.chat

                import kotlinx.coroutines.CancellationException

                class Logger {
                    fun record(msg: String) {}
                }

                sealed interface LoadResult {
                    data class Ok(val v: String) : LoadResult
                    data class Failed(val msg: String) : LoadResult
                }

                class WhenGuarded(private val debug: Logger) {
                    suspend fun fetchNull(): String? = try {
                        "ok"
                    } catch (e: Exception) {
                        when (e) {
                            is CancellationException -> throw e
                            else -> null
                        }
                    }

                    suspend fun fetchLoggedNull(): String? = try {
                        "ok"
                    } catch (e: Exception) {
                        return when (e) {
                            is CancellationException -> throw e
                            else -> {
                                debug.record(e.message ?: "failed")
                                null
                            }
                        }
                    }

                    suspend fun fetchSubjectless(): List<String> = try {
                        listOf("a")
                    } catch (e: Exception) {
                        when {
                            e is CancellationException -> throw e
                            else -> emptyList()
                        }
                    }

                    suspend fun fetchTypedFailure(): LoadResult = try {
                        LoadResult.Ok("ok")
                    } catch (e: Exception) {
                        when (e) {
                            is CancellationException -> throw e
                            else -> LoadResult.Failed(e.message ?: "err")
                        }
                    }

                    suspend fun handleNonCancellationWhen(important: Boolean) {
                        try {
                            debug.record("work")
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            when {
                                important -> LoadResult.Failed(e.message ?: "err")
                                else -> Unit
                            }
                        }
                    }
                }
                """,
            ).indented(),
        ).expect(
            """
            src/dev/parthd/android/chat/Logger.kt:17: Error: Silent broad catch of Exception collapses failures into a sentinel value and hides transient vs permanent errors. Use callOutcome / runRpcOutcome with an exhaustive when on RpcOutcome, catch a specific exception type, or propagate a typed failure state. [SilentBroadCatch]
                } catch (e: Exception) {
                  ^
            src/dev/parthd/android/chat/Logger.kt:26: Error: Silent broad catch of Exception collapses failures into a sentinel value and hides transient vs permanent errors. Use callOutcome / runRpcOutcome with an exhaustive when on RpcOutcome, catch a specific exception type, or propagate a typed failure state. [SilentBroadCatch]
                } catch (e: Exception) {
                  ^
            src/dev/parthd/android/chat/Logger.kt:38: Error: Silent broad catch of Exception collapses failures into a sentinel value and hides transient vs permanent errors. Use callOutcome / runRpcOutcome with an exhaustive when on RpcOutcome, catch a specific exception type, or propagate a typed failure state. [SilentBroadCatch]
                } catch (e: Exception) {
                  ^
            3 errors, 0 warnings
            """.trimIndent(),
        )
    }

    @Test
    fun flagsCompoundAndCancellationGuardSwallowingCancellation() {
        check(
            kotlin(
                """
                package dev.parthd.android.chat

                import kotlinx.coroutines.CancellationException

                sealed interface LoadResult {
                    data class Ok(val v: String) : LoadResult
                    data class Failed(val msg: String) : LoadResult
                }

                class ConditionalCancel {
                    suspend fun guardedReturnNull(condition: Boolean): String? = try {
                        "ok"
                    } catch (e: Exception) {
                        if (e is CancellationException && condition) throw e
                        return null
                    }

                    suspend fun guardedTypedFailure(condition: Boolean): LoadResult = try {
                        LoadResult.Ok("ok")
                    } catch (e: Exception) {
                        if (condition && e is CancellationException) throw e
                        LoadResult.Failed(e.message ?: "err")
                    }

                    suspend fun unconditionalOrGuard(condition: Boolean): LoadResult = try {
                        LoadResult.Ok("ok")
                    } catch (e: Exception) {
                        if (e is CancellationException || condition) throw e
                        LoadResult.Failed(e.message ?: "err")
                    }
                }
                """,
            ).indented(),
        ).expect(
            """
            src/dev/parthd/android/chat/LoadResult.kt:13: Error: Silent broad catch of Exception collapses failures into a sentinel value and hides transient vs permanent errors. Use callOutcome / runRpcOutcome with an exhaustive when on RpcOutcome, catch a specific exception type, or propagate a typed failure state. [SilentBroadCatch]
                } catch (e: Exception) {
                  ^
            src/dev/parthd/android/chat/LoadResult.kt:13: Error: Catching Exception in a suspend context swallows CancellationException and breaks structured concurrency. Rethrow CancellationException before catching Exception, or use callOutcome / runRpcOutcome. [SwallowedCancellation]
                } catch (e: Exception) {
                  ^
            src/dev/parthd/android/chat/LoadResult.kt:20: Error: Catching Exception in a suspend context swallows CancellationException and breaks structured concurrency. Rethrow CancellationException before catching Exception, or use callOutcome / runRpcOutcome. [SwallowedCancellation]
                } catch (e: Exception) {
                  ^
            3 errors, 0 warnings
            """.trimIndent(),
        )
    }

    @Test
    fun allowsCancellationLoggingBranchFollowedByUnconditionalThrow() {
        check(
            kotlin(
                """
                package dev.parthd.android.chat

                import kotlinx.coroutines.CancellationException

                class Logger {
                    fun record(msg: String) {}
                }

                class LoggingRethrow(private val debug: Logger) {
                    suspend fun run() {
                        try {
                            debug.record("work")
                        } catch (e: Exception) {
                            if (e is CancellationException) {
                                debug.record("cancelled")
                            }
                            throw e
                        }
                    }
                }
                """,
            ).indented(),
        ).expectClean()
    }

    @Test
    fun flagsBranchWithEarlyReturnBeforeThrowAsNotAlwaysThrowing() {
        check(
            kotlin(
                """
                package dev.parthd.android.chat

                import kotlinx.coroutines.CancellationException

                sealed interface LoadResult {
                    data class Ok(val v: String) : LoadResult
                    data class Failed(val msg: String) : LoadResult
                }

                class EarlyExitBeforeThrow {
                    suspend fun loadIfGuard(stop: Boolean): LoadResult? = try {
                        LoadResult.Ok("ok")
                    } catch (e: Exception) {
                        if (e is CancellationException) {
                            if (stop) return null
                            throw e
                        }
                        LoadResult.Failed(e.message ?: "err")
                    }

                    suspend fun loadCatchClause(stop: Boolean): LoadResult? = try {
                        LoadResult.Ok("ok")
                    } catch (e: CancellationException) {
                        if (stop) return null
                        throw e
                    } catch (e: Exception) {
                        LoadResult.Failed(e.message ?: "err")
                    }

                    suspend fun loadNonLocalReturnLambda(stop: Boolean): LoadResult? = try {
                        LoadResult.Ok("ok")
                    } catch (e: Exception) {
                        run { if (stop) return null }
                        throw e
                    }

                    suspend fun loadNamedNonLocalReturnLambda(stop: Boolean): LoadResult? = try {
                        LoadResult.Ok("ok")
                    } catch (e: Exception) {
                        run(block = { if (stop) return null })
                        throw e
                    }

                    suspend fun loadElvisThrow(fallback: LoadResult?): LoadResult = try {
                        LoadResult.Ok("ok")
                    } catch (e: Exception) {
                        fallback ?: throw e
                    }

                    suspend fun loadLoopReturn(cond: Boolean): LoadResult? = try {
                        LoadResult.Ok("ok")
                    } catch (e: Exception) {
                        while (cond) {
                            return null
                        }
                        throw e
                    }

                    suspend fun loadSafeCallInlineLambda(target: String?): LoadResult = try {
                        LoadResult.Ok("ok")
                    } catch (e: Exception) {
                        target?.run {
                            if (e is CancellationException) throw e
                        }
                        LoadResult.Failed(e.message ?: "err")
                    }
                }
                """,
            ).indented(),
        ).expect(
            """
            src/dev/parthd/android/chat/LoadResult.kt:13: Error: Catching Exception in a suspend context swallows CancellationException and breaks structured concurrency. Rethrow CancellationException before catching Exception, or use callOutcome / runRpcOutcome. [SwallowedCancellation]
                } catch (e: Exception) {
                  ^
            src/dev/parthd/android/chat/LoadResult.kt:26: Error: Catching Exception in a suspend context swallows CancellationException and breaks structured concurrency. Rethrow CancellationException before catching Exception, or use callOutcome / runRpcOutcome. [SwallowedCancellation]
                } catch (e: Exception) {
                  ^
            src/dev/parthd/android/chat/LoadResult.kt:32: Error: Catching Exception in a suspend context swallows CancellationException and breaks structured concurrency. Rethrow CancellationException before catching Exception, or use callOutcome / runRpcOutcome. [SwallowedCancellation]
                } catch (e: Exception) {
                  ^
            src/dev/parthd/android/chat/LoadResult.kt:39: Error: Catching Exception in a suspend context swallows CancellationException and breaks structured concurrency. Rethrow CancellationException before catching Exception, or use callOutcome / runRpcOutcome. [SwallowedCancellation]
                } catch (e: Exception) {
                  ^
            src/dev/parthd/android/chat/LoadResult.kt:46: Error: Catching Exception in a suspend context swallows CancellationException and breaks structured concurrency. Rethrow CancellationException before catching Exception, or use callOutcome / runRpcOutcome. [SwallowedCancellation]
                } catch (e: Exception) {
                  ^
            src/dev/parthd/android/chat/LoadResult.kt:52: Error: Catching Exception in a suspend context swallows CancellationException and breaks structured concurrency. Rethrow CancellationException before catching Exception, or use callOutcome / runRpcOutcome. [SwallowedCancellation]
                } catch (e: Exception) {
                  ^
            src/dev/parthd/android/chat/LoadResult.kt:61: Error: Catching Exception in a suspend context swallows CancellationException and breaks structured concurrency. Rethrow CancellationException before catching Exception, or use callOutcome / runRpcOutcome. [SwallowedCancellation]
                } catch (e: Exception) {
                  ^
            7 errors, 0 warnings
            """.trimIndent(),
        )
    }

    @Test
    fun flagsSilentCatchWithIfElseCancellationGuard() {
        check(
            kotlin(
                """
                package dev.parthd.android.chat

                import kotlinx.coroutines.CancellationException

                class Logger {
                    fun record(msg: String) {}
                }

                class IfElseGuarded(private val debug: Logger) {
                    suspend fun fetch(): String? = try {
                        "ok"
                    } catch (e: Exception) {
                        debug.record(e.message ?: "failed")
                        if (e is CancellationException) throw e else null
                    }
                }
                """,
            ).indented(),
        ).expect(
            """
            src/dev/parthd/android/chat/Logger.kt:12: Error: Silent broad catch of Exception collapses failures into a sentinel value and hides transient vs permanent errors. Use callOutcome / runRpcOutcome with an exhaustive when on RpcOutcome, catch a specific exception type, or propagate a typed failure state. [SilentBroadCatch]
                } catch (e: Exception) {
                  ^
            1 errors, 0 warnings
            """.trimIndent(),
        )
    }

    @Test
    fun allowsFinallyRethrowSafeHelperLocalAndInlineLambdaRethrow() {
        check(
            kotlin(
                """
                package dev.parthd.android.chat

                import kotlinx.coroutines.CancellationException

                class Logger {
                    fun record(msg: String) {}
                }

                enum class Kind { OK, FAILED }

                fun classifyDaemonFailure(t: Throwable): Kind = Kind.FAILED

                class SafeControlFlow(private val debug: Logger) {
                    suspend fun rethrowInFinally() {
                        try {
                            debug.record("work")
                        } catch (e: Exception) {
                            try {
                                debug.record("cleanup")
                            } finally {
                                throw e
                            }
                        }
                    }

                    suspend fun initFromSafeHelper(): Kind = try {
                        Kind.OK
                    } catch (e: Exception) {
                        val outcome = classifyDaemonFailure(e)
                        when (outcome) {
                            Kind.OK -> Kind.OK
                            Kind.FAILED -> Kind.FAILED
                        }
                    }

                    suspend fun rethrowInInlineRun(): Kind = try {
                        Kind.OK
                    } catch (e: Exception) {
                        run {
                            if (e is CancellationException) throw e
                        }
                        Kind.FAILED
                    }

                    suspend fun whenBodiedCancellationClause(): Kind? = try {
                        Kind.OK
                    } catch (e: CancellationException) {
                        when (e) {
                            is kotlinx.coroutines.TimeoutCancellationException -> null
                            else -> throw e
                        }
                    } catch (e: Exception) {
                        Kind.FAILED
                    }
                }
                """,
            ).indented(),
        ).expectClean()
    }

    @Test
    fun allowsDisjointClassGuardWithElseThrow() {
        check(
            kotlin(
                """
                package dev.parthd.android.chat

                import java.io.IOException
                import kotlinx.coroutines.CancellationException

                class Logger {
                    fun record(msg: String) {}
                }

                sealed interface LoadResult {
                    data class Ok(val v: String) : LoadResult
                    data class Failed(val msg: String) : LoadResult
                }

                class DisjointGuard(private val debug: Logger) {
                    suspend fun loadIf(): String? = try {
                        "ok"
                    } catch (e: Exception) {
                        if (e is IOException) {
                            debug.record("io")
                        } else {
                            throw e
                        }
                        null
                    }

                    suspend fun loadWhen(): LoadResult = try {
                        LoadResult.Ok("ok")
                    } catch (e: Exception) {
                        when (e) {
                            is IOException -> LoadResult.Failed("io")
                            is CancellationException -> throw e
                            else -> LoadResult.Failed(e.message ?: "err")
                        }
                    }

                    suspend fun loadNegatedDisjoint(): String? = try {
                        "ok"
                    } catch (e: Exception) {
                        if (e !is IOException) throw e
                        null
                    }
                }
                """,
            ).indented(),
        ).expectClean()
    }

    @Test
    fun allowsImmutableCatchParamAliasAndRejectsMutableAlias() {
        check(
            kotlin(
                """
                package dev.parthd.android.chat

                import kotlinx.coroutines.CancellationException

                sealed interface LoadResult {
                    data class Ok(val v: String) : LoadResult
                    data class Failed(val msg: String) : LoadResult
                }

                class CatchAlias {
                    suspend fun immutableAlias(): LoadResult = try {
                        LoadResult.Ok("ok")
                    } catch (e: Exception) {
                        val cause = e
                        if (cause is CancellationException) throw cause
                        LoadResult.Failed(cause.message ?: "err")
                    }

                    suspend fun mutableAlias(other: Exception): LoadResult = try {
                        LoadResult.Ok("ok")
                    } catch (e: Exception) {
                        var cause: Exception = e
                        cause = other
                        if (cause is CancellationException) throw cause
                        LoadResult.Failed(e.message ?: "err")
                    }

                    suspend fun shadowedLambdaParam(other: Exception): LoadResult = try {
                        LoadResult.Ok("ok")
                    } catch (e: Exception) {
                        other.let { e -> if (e is CancellationException) throw e }
                        LoadResult.Failed(e.message ?: "err")
                    }
                }
                """,
            ).indented(),
        ).expect(
            """
            src/dev/parthd/android/chat/LoadResult.kt:21: Error: Catching Exception in a suspend context swallows CancellationException and breaks structured concurrency. Rethrow CancellationException before catching Exception, or use callOutcome / runRpcOutcome. [SwallowedCancellation]
                } catch (e: Exception) {
                  ^
            src/dev/parthd/android/chat/LoadResult.kt:30: Error: Catching Exception in a suspend context swallows CancellationException and breaks structured concurrency. Rethrow CancellationException before catching Exception, or use callOutcome / runRpcOutcome. [SwallowedCancellation]
                } catch (e: Exception) {
                  ^
            2 errors, 0 warnings
            """.trimIndent(),
        )
    }

    @Test
    fun flagsCustomRunMethodAndAllowsStdlibScopeRethrows() {
        check(
            kotlin(
                """
                package dev.parthd.android.chat

                import kotlinx.coroutines.CancellationException

                sealed interface LoadResult {
                    data class Ok(val v: String) : LoadResult
                    data class Failed(val msg: String) : LoadResult
                }

                class Query {
                    fun run(block: () -> Unit) {}
                }

                class ScopeResolution {
                    suspend fun customQueryRun(query: Query): LoadResult = try {
                        LoadResult.Ok("ok")
                    } catch (e: Exception) {
                        query.run { throw e }
                        LoadResult.Failed(e.message ?: "err")
                    }

                    suspend fun stdlibQualifiedRun(): LoadResult = try {
                        LoadResult.Ok("ok")
                    } catch (e: Exception) {
                        kotlin.run { throw e }
                    }

                    suspend fun stdlibLetRethrow(): LoadResult = try {
                        LoadResult.Ok("ok")
                    } catch (e: Exception) {
                        e.let { throw it }
                    }

                    suspend fun stdlibAlsoRethrow(): LoadResult = try {
                        LoadResult.Ok("ok")
                    } catch (e: Exception) {
                        e.also { if (e is CancellationException) throw e }
                        LoadResult.Failed(e.message ?: "err")
                    }

                    suspend fun stdlibWithRethrow(): LoadResult = try {
                        LoadResult.Ok("ok")
                    } catch (e: Exception) {
                        with(e) { if (e is CancellationException) throw e }
                        LoadResult.Failed(e.message ?: "err")
                    }
                }
                """,
            ).indented(),
        ).expect(
            """
            src/dev/parthd/android/chat/LoadResult.kt:17: Error: Catching Exception in a suspend context swallows CancellationException and breaks structured concurrency. Rethrow CancellationException before catching Exception, or use callOutcome / runRpcOutcome. [SwallowedCancellation]
                } catch (e: Exception) {
                  ^
            1 errors, 0 warnings
            """.trimIndent(),
        )
    }

    @Test
    fun flagsSafeCallArgumentThrowAndEarlyReturn() {
        check(
            kotlin(
                """
                package dev.parthd.android.chat

                sealed interface LoadResult {
                    data class Ok(val v: String) : LoadResult
                    data class Failed(val msg: String) : LoadResult
                }

                class Logger {
                    fun record(msg: Any) {}
                }

                class SafeCallArgs {
                    suspend fun safeCallThrowArg(logger: Logger?): LoadResult = try {
                        LoadResult.Ok("ok")
                    } catch (e: Exception) {
                        logger?.record(throw e)
                        LoadResult.Failed(e.message ?: "err")
                    }

                    suspend fun safeCallReturnArgBeforeThrow(logger: Logger?): LoadResult? = try {
                        LoadResult.Ok("ok")
                    } catch (e: Exception) {
                        logger?.record(return null)
                        throw e
                    }

                    suspend fun nonSafeCallThrowArg(logger: Logger): LoadResult = try {
                        LoadResult.Ok("ok")
                    } catch (e: Exception) {
                        logger.record(throw e)
                        LoadResult.Failed(e.message ?: "err")
                    }
                }
                """,
            ).indented(),
        ).expect(
            """
            src/dev/parthd/android/chat/LoadResult.kt:15: Error: Catching Exception in a suspend context swallows CancellationException and breaks structured concurrency. Rethrow CancellationException before catching Exception, or use callOutcome / runRpcOutcome. [SwallowedCancellation]
                } catch (e: Exception) {
                  ^
            src/dev/parthd/android/chat/LoadResult.kt:22: Error: Catching Exception in a suspend context swallows CancellationException and breaks structured concurrency. Rethrow CancellationException before catching Exception, or use callOutcome / runRpcOutcome. [SwallowedCancellation]
                } catch (e: Exception) {
                  ^
            2 errors, 0 warnings
            """.trimIndent(),
        )
    }

    @Test
    fun flagsEarlyReturnInsideIfAndWhenConditions() {
        check(
            kotlin(
                """
                package dev.parthd.android.chat

                import kotlinx.coroutines.CancellationException

                sealed interface LoadResult {
                    data class Ok(val v: String) : LoadResult
                    data class Failed(val msg: String) : LoadResult
                }

                class ConditionControlFlow {
                    suspend fun ifOrLeftMayExit(stop: Boolean): LoadResult = try {
                        LoadResult.Ok("ok")
                    } catch (e: Exception) {
                        if (run { if (stop) return LoadResult.Failed("stop"); false } || e is CancellationException) {
                            throw e
                        }
                        LoadResult.Failed(e.message ?: "err")
                    }

                    suspend fun ifAndRightMayExit(stop: Boolean): LoadResult = try {
                        LoadResult.Ok("ok")
                    } catch (e: Exception) {
                        if (e is CancellationException && run { if (stop) return LoadResult.Failed("stop"); true }) {
                            throw e
                        }
                        LoadResult.Failed(e.message ?: "err")
                    }

                    suspend fun ifConditionMayExitBothBranchesThrow(stop: Boolean): LoadResult = try {
                        LoadResult.Ok("ok")
                    } catch (e: Exception) {
                        if (run { if (stop) return LoadResult.Failed("stop"); true }) throw e else throw e
                    }

                    suspend fun whenConditionMayExit(stop: Boolean): LoadResult = try {
                        LoadResult.Ok("ok")
                    } catch (e: Exception) {
                        when {
                            run { if (stop) return LoadResult.Failed("stop"); false } || e is CancellationException -> throw e
                            else -> throw e
                        }
                    }

                    suspend fun ifOrShortCircuitsBeforeRightMayExit(stop: Boolean): LoadResult = try {
                        LoadResult.Ok("ok")
                    } catch (e: Exception) {
                        if (e is CancellationException || run { if (stop) return LoadResult.Failed("stop"); false }) {
                            throw e
                        }
                        LoadResult.Failed(e.message ?: "err")
                    }
                }
                """,
            ).indented(),
        ).expect(
            """
            src/dev/parthd/android/chat/LoadResult.kt:13: Error: Catching Exception in a suspend context swallows CancellationException and breaks structured concurrency. Rethrow CancellationException before catching Exception, or use callOutcome / runRpcOutcome. [SwallowedCancellation]
                } catch (e: Exception) {
                  ^
            src/dev/parthd/android/chat/LoadResult.kt:22: Error: Catching Exception in a suspend context swallows CancellationException and breaks structured concurrency. Rethrow CancellationException before catching Exception, or use callOutcome / runRpcOutcome. [SwallowedCancellation]
                } catch (e: Exception) {
                  ^
            src/dev/parthd/android/chat/LoadResult.kt:31: Error: Catching Exception in a suspend context swallows CancellationException and breaks structured concurrency. Rethrow CancellationException before catching Exception, or use callOutcome / runRpcOutcome. [SwallowedCancellation]
                } catch (e: Exception) {
                  ^
            src/dev/parthd/android/chat/LoadResult.kt:37: Error: Catching Exception in a suspend context swallows CancellationException and breaks structured concurrency. Rethrow CancellationException before catching Exception, or use callOutcome / runRpcOutcome. [SwallowedCancellation]
                } catch (e: Exception) {
                  ^
            4 errors, 0 warnings
            """.trimIndent(),
        )
    }

    @Test
    fun handlesDeepQualifiedCallChainWithoutExponentialTraversal() {
        check(
            kotlin(
                """
                package dev.parthd.android.chat

                import kotlinx.coroutines.CancellationException

                sealed interface LoadResult {
                    data class Ok(val v: String) : LoadResult
                    data class Failed(val msg: String) : LoadResult
                }

                class Builder {
                    fun step(): Builder = this
                }

                class DeepChain {
                    suspend fun runChain(builder: Builder): LoadResult = try {
                        LoadResult.Ok("ok")
                    } catch (e: Exception) {
                        builder
                            .step().step().step().step().step()
                            .step().step().step().step().step()
                            .step().step().step().step().step()
                            .step().step().step().step().step()
                            .step().step().step().step().step()
                        if (e is CancellationException) throw e
                        LoadResult.Failed(e.message ?: "err")
                    }
                }
                """,
            ).indented(),
        ).expectClean()
    }

    @Test
    fun flagsEarlyReturnInsideCastOperandInCondition() {
        check(
            kotlin(
                """
                package dev.parthd.android.chat

                import kotlinx.coroutines.CancellationException

                sealed interface LoadResult {
                    data class Ok(val v: String) : LoadResult
                    data class Failed(val msg: String) : LoadResult
                }

                class CastConditionControlFlow {
                    suspend fun ifOrCastOperandMayExit(stop: Boolean, candidate: Any?): LoadResult? = try {
                        LoadResult.Ok("ok")
                    } catch (e: Exception) {
                        if ((run { if (stop) return null; candidate } as? String) != null || e is CancellationException) {
                            throw e
                        }
                        LoadResult.Failed(e.message ?: "err")
                    }
                }
                """,
            ).indented(),
        ).expect(
            """
            src/dev/parthd/android/chat/LoadResult.kt:13: Error: Catching Exception in a suspend context swallows CancellationException and breaks structured concurrency. Rethrow CancellationException before catching Exception, or use callOutcome / runRpcOutcome. [SwallowedCancellation]
                } catch (e: Exception) {
                  ^
            1 errors, 0 warnings
            """.trimIndent(),
        )
    }

    @Test
    fun flagsSilentBroadCatchWhenNestedRunRethrowsCancellationInsideAndGuard() {
        check(
            kotlin(
                """
                package dev.parthd.android.chat

                import kotlinx.coroutines.CancellationException

                class GuardedSilentCatch {
                    suspend fun nestedThrowInAndCondition(): String? = try {
                        "ok"
                    } catch (e: Exception) {
                        if (run { if (e is CancellationException) throw e; true } && e is CancellationException) {
                            throw e
                        }
                        null
                    }
                }
                """,
            ).indented(),
        ).expect(
            """
            src/dev/parthd/android/chat/GuardedSilentCatch.kt:8: Error: Silent broad catch of Exception collapses failures into a sentinel value and hides transient vs permanent errors. Use callOutcome / runRpcOutcome with an exhaustive when on RpcOutcome, catch a specific exception type, or propagate a typed failure state. [SilentBroadCatch]
                } catch (e: Exception) {
                  ^
            1 errors, 0 warnings
            """.trimIndent(),
        )
    }

    @Test
    fun allowsBooleanLiteralShortCircuitBeforeEarlyReturnInCondition() {
        check(
            kotlin(
                """
                package dev.parthd.android.chat

                class LiteralConditionShortCircuit {
                    suspend fun falseAndRightMayExitBeforeThrow(stop: Boolean): String? = try {
                        "ok"
                    } catch (e: Exception) {
                        if (false && run { if (stop) return null; true }) Unit
                        throw e
                    }

                    suspend fun trueOrRightMayExitBeforeThrow(stop: Boolean): String? = try {
                        "ok"
                    } catch (e: Exception) {
                        if (true || run { if (stop) return null; false }) Unit
                        throw e
                    }
                }
                """,
            ).indented(),
        ).expectClean()
    }

    @Test
    fun flagsSubjectedBooleanWhenAndPreservesSubjectlessTrueWhen() {
        check(
            kotlin(
                """
                package dev.parthd.android.chat

                import kotlinx.coroutines.CancellationException

                class SubjectedWhenCases {
                    fun onFailure(e: Exception) {}

                    suspend fun subjectedBooleanWhen(flag: Boolean): String? = try {
                        "ok"
                    } catch (e: Exception) {
                        when (flag) {
                            true -> throw e
                            false -> null
                        }
                    }

                    suspend fun subjectlessTrueWhen() {
                        try {
                            Unit
                        } catch (e: Exception) {
                            when {
                                true -> throw e
                            }
                        }
                    }

                    suspend fun subjectedFalseWhenNotStrippedAsGuard(flag: Boolean): String? = try {
                        "ok"
                    } catch (e: Exception) {
                        if (e is CancellationException) throw e
                        when (flag) {
                            false -> onFailure(e)
                        }
                        null
                    }
                }
                """,
            ).indented(),
        ).expect(
            """
            src/dev/parthd/android/chat/SubjectedWhenCases.kt:10: Error: Catching Exception in a suspend context swallows CancellationException and breaks structured concurrency. Rethrow CancellationException before catching Exception, or use callOutcome / runRpcOutcome. [SwallowedCancellation]
                } catch (e: Exception) {
                  ^
            1 errors, 0 warnings
            """.trimIndent(),
        )
    }

    @Test
    fun evaluatesCancellationReachabilityInStdlibScopeLambdas() {
        check(
            kotlin(
                """
                package dev.parthd.android.chat

                import kotlinx.coroutines.CancellationException

                class ScopeLambdaReachability {
                    suspend fun guardedNonLocalReturnInCastRun(candidate: Any?): String {
                        try {
                            return "ok"
                        } catch (e: Exception) {
                            val s = (run { if (e !is CancellationException) return "failed"; candidate } as? String)
                            throw e
                        }
                    }

                    suspend fun unguardedNonLocalReturnInCastRun(stop: Boolean, candidate: Any?): String {
                        try {
                            return "ok"
                        } catch (e: Exception) {
                            val s = (run { if (stop) return "failed"; candidate } as? String)
                            throw e
                        }
                    }

                    suspend fun localLabeledReturnWithoutOuterThrow(cond: Boolean): Int = try {
                        0
                    } catch (e: Exception) {
                        run {
                            if (cond) return@run 1
                            throw e
                        }
                    }

                    suspend fun localLabeledReturnWithOuterThrow(cond: Boolean): Int {
                        try {
                            return 0
                        } catch (e: Exception) {
                            run {
                                if (cond) return@run 1
                                throw e
                            }
                            throw e
                        }
                    }

                    suspend fun localReturnFollowedByNonLocalReturn(cond: Boolean, stop: Boolean): String {
                        try {
                            return "ok"
                        } catch (e: Exception) {
                            run {
                                if (cond) return@run 1
                                if (stop) return "failed"
                                throw e
                            }
                            throw e
                        }
                    }

                    suspend fun nestedRunOuterLabeledReturnWithOuterThrow(cond: Boolean): Int {
                        try {
                            return 0
                        } catch (e: Exception) {
                            val v: Int = run outer@{
                                run inner@{
                                    if (cond) return@outer 1
                                    throw e
                                }
                                throw e
                            }
                            throw e
                        }
                    }

                    suspend fun nestedRunOuterLabeledReturnWithoutOuterThrow(cond: Boolean): Int = try {
                        0
                    } catch (e: Exception) {
                        run outer@{
                            run inner@{
                                if (cond) return@outer 1
                                throw e
                            }
                            throw e
                        }
                    }
                }
                """,
            ).indented(),
        ).expect(
            """
            src/dev/parthd/android/chat/ScopeLambdaReachability.kt:18: Error: Catching Exception in a suspend context swallows CancellationException and breaks structured concurrency. Rethrow CancellationException before catching Exception, or use callOutcome / runRpcOutcome. [SwallowedCancellation]
                    } catch (e: Exception) {
                      ^
            src/dev/parthd/android/chat/ScopeLambdaReachability.kt:26: Error: Catching Exception in a suspend context swallows CancellationException and breaks structured concurrency. Rethrow CancellationException before catching Exception, or use callOutcome / runRpcOutcome. [SwallowedCancellation]
                } catch (e: Exception) {
                  ^
            src/dev/parthd/android/chat/ScopeLambdaReachability.kt:48: Error: Catching Exception in a suspend context swallows CancellationException and breaks structured concurrency. Rethrow CancellationException before catching Exception, or use callOutcome / runRpcOutcome. [SwallowedCancellation]
                    } catch (e: Exception) {
                      ^
            src/dev/parthd/android/chat/ScopeLambdaReachability.kt:75: Error: Catching Exception in a suspend context swallows CancellationException and breaks structured concurrency. Rethrow CancellationException before catching Exception, or use callOutcome / runRpcOutcome. [SwallowedCancellation]
                } catch (e: Exception) {
                  ^
            4 errors, 0 warnings
            """.trimIndent(),
        )
    }

    @Test
    fun flagsEscapingReturnsInArrayAccessPostfixAndStringTemplate() {
        check(
            kotlin(
                """
                package dev.parthd.android.chat

                import kotlinx.coroutines.CancellationException

                class FallbackExpressionReturns {
                    suspend fun arrayIndexNonLocalReturn(xs: List<String>, stop: Boolean): String {
                        try {
                            return "ok"
                        } catch (e: Exception) {
                            run { xs[if (stop) return "ignored" else 0] }
                            throw e
                        }
                    }

                    suspend fun arrayIndexGuardedReturn(xs: List<String>): String {
                        try {
                            return "ok"
                        } catch (e: Exception) {
                            run { xs[if (e !is CancellationException) return "ignored" else 0] }
                            throw e
                        }
                    }

                    suspend fun postfixNonLocalReturn(candidate: String?, stop: Boolean): String {
                        try {
                            return "ok"
                        } catch (e: Exception) {
                            run { (if (stop) return "ignored" else candidate)!! }
                            throw e
                        }
                    }

                    suspend fun stringTemplateNonLocalReturn(stop: Boolean): String {
                        try {
                            return "ok"
                        } catch (e: Exception) {
                            run { "v=${'$'}{if (stop) return "ignored" else 0}" }
                            throw e
                        }
                    }
                }
                """,
            ).indented(),
        ).expect(
            """
            src/dev/parthd/android/chat/FallbackExpressionReturns.kt:9: Error: Catching Exception in a suspend context swallows CancellationException and breaks structured concurrency. Rethrow CancellationException before catching Exception, or use callOutcome / runRpcOutcome. [SwallowedCancellation]
                    } catch (e: Exception) {
                      ^
            src/dev/parthd/android/chat/FallbackExpressionReturns.kt:27: Error: Catching Exception in a suspend context swallows CancellationException and breaks structured concurrency. Rethrow CancellationException before catching Exception, or use callOutcome / runRpcOutcome. [SwallowedCancellation]
                    } catch (e: Exception) {
                      ^
            src/dev/parthd/android/chat/FallbackExpressionReturns.kt:36: Error: Catching Exception in a suspend context swallows CancellationException and breaks structured concurrency. Rethrow CancellationException before catching Exception, or use callOutcome / runRpcOutcome. [SwallowedCancellation]
                    } catch (e: Exception) {
                      ^
            3 errors, 0 warnings
            """.trimIndent(),
        )
    }

    @Test
    fun distinguishesWhenIsPatternFromBooleanExpressionInSubjectedWhen() {
        check(
            kotlin(
                """
                package dev.parthd.android.chat

                import kotlinx.coroutines.CancellationException

                class SubjectedWhenIsPattern {
                    suspend fun parenthesizedIsExpressionInSubjectedWhen(): String = try {
                        "ok"
                    } catch (e: Exception) {
                        val subject: Any = e
                        when (subject) {
                            (e is CancellationException) -> throw e
                            else -> "ignored"
                        }
                    }

                    suspend fun unparenthesizedIsExpressionInSubjectedWhen(): String = try {
                        "ok"
                    } catch (e: Exception) {
                        val subject: Any = e
                        when (subject) {
                            e is CancellationException -> throw e
                            else -> "ignored"
                        }
                    }

                    suspend fun positiveIsPatternInSubjectedWhen(): String = try {
                        "ok"
                    } catch (e: Exception) {
                        when (e) {
                            is CancellationException -> throw e
                            else -> "ignored"
                        }
                    }

                    suspend fun negatedIsPatternInSubjectedWhen(): String = try {
                        "ok"
                    } catch (e: Exception) {
                        when (e) {
                            !is CancellationException -> "ignored"
                            else -> throw e
                        }
                    }
                }
                """,
            ).indented(),
        ).expect(
            """
            src/dev/parthd/android/chat/SubjectedWhenIsPattern.kt:8: Error: Catching Exception in a suspend context swallows CancellationException and breaks structured concurrency. Rethrow CancellationException before catching Exception, or use callOutcome / runRpcOutcome. [SwallowedCancellation]
                } catch (e: Exception) {
                  ^
            src/dev/parthd/android/chat/SubjectedWhenIsPattern.kt:18: Error: Catching Exception in a suspend context swallows CancellationException and breaks structured concurrency. Rethrow CancellationException before catching Exception, or use callOutcome / runRpcOutcome. [SwallowedCancellation]
                } catch (e: Exception) {
                  ^
            2 errors, 0 warnings
            """.trimIndent(),
        )
    }

    @Test
    fun classifiesEscapingReturnsInLoopsAndNonScopeLambdas() {
        check(
            kotlin(
                """
                package dev.parthd.android.chat

                class EscapingReturnClassification {
                    private inline fun customInline(block: () -> Unit) {
                        block()
                    }

                    suspend fun loopLocalReturnWithOuterThrow(xs: List<Boolean>): String {
                        try {
                            return "ok"
                        } catch (e: Exception) {
                            run {
                                for (x in xs) if (x) return@run
                            }
                            throw e
                        }
                    }

                    suspend fun loopNonLocalReturnWithOuterThrow(xs: List<Boolean>): String {
                        try {
                            return "ok"
                        } catch (e: Exception) {
                            run {
                                for (x in xs) if (x) return "ignored"
                            }
                            throw e
                        }
                    }

                    suspend fun loopLocalReturnWithoutOuterThrow(xs: List<Boolean>): String {
                        try {
                            return "ok"
                        } catch (e: Exception) {
                            run {
                                for (x in xs) if (x) return@run
                                throw e
                            }
                            return "ignored"
                        }
                    }

                    suspend fun nonScopeLambdaLocalReturnWithOuterThrow(stop: Boolean): String {
                        try {
                            return "ok"
                        } catch (e: Exception) {
                            run {
                                customInline { if (stop) return@run }
                            }
                            throw e
                        }
                    }

                    suspend fun nonScopeLambdaNonLocalReturnWithOuterThrow(stop: Boolean): String {
                        try {
                            return "ok"
                        } catch (e: Exception) {
                            run {
                                customInline { if (stop) return "ignored" }
                            }
                            throw e
                        }
                    }

                    suspend fun nonScopeLambdaLocalReturnWithoutOuterThrow(stop: Boolean): String {
                        try {
                            return "ok"
                        } catch (e: Exception) {
                            run {
                                customInline { if (stop) return@run }
                                throw e
                            }
                            return "ignored"
                        }
                    }
                }
                """,
            ).indented(),
        ).expect(
            """
            src/dev/parthd/android/chat/EscapingReturnClassification.kt:22: Error: Catching Exception in a suspend context swallows CancellationException and breaks structured concurrency. Rethrow CancellationException before catching Exception, or use callOutcome / runRpcOutcome. [SwallowedCancellation]
                    } catch (e: Exception) {
                      ^
            src/dev/parthd/android/chat/EscapingReturnClassification.kt:33: Error: Catching Exception in a suspend context swallows CancellationException and breaks structured concurrency. Rethrow CancellationException before catching Exception, or use callOutcome / runRpcOutcome. [SwallowedCancellation]
                    } catch (e: Exception) {
                      ^
            src/dev/parthd/android/chat/EscapingReturnClassification.kt:56: Error: Catching Exception in a suspend context swallows CancellationException and breaks structured concurrency. Rethrow CancellationException before catching Exception, or use callOutcome / runRpcOutcome. [SwallowedCancellation]
                    } catch (e: Exception) {
                      ^
            src/dev/parthd/android/chat/EscapingReturnClassification.kt:67: Error: Catching Exception in a suspend context swallows CancellationException and breaks structured concurrency. Rethrow CancellationException before catching Exception, or use callOutcome / runRpcOutcome. [SwallowedCancellation]
                    } catch (e: Exception) {
                      ^
            4 errors, 0 warnings
            """.trimIndent(),
        )
    }

    @Test
    fun delegatesLabeledExpressionsInCatchAndConditions() {
        check(
            kotlin(
                """
                package dev.parthd.android.chat

                import kotlinx.coroutines.CancellationException

                class LabeledCatchFlow {
                    suspend fun labeledRunWithDeadNonLocalReturn(): String {
                        try {
                            return "ok"
                        } catch (e: Exception) {
                            tag@ run {
                                if (e !is CancellationException) return "ignored"
                            }
                            throw e
                        }
                    }

                    suspend fun labeledRunWithReachableNonLocalReturn(stop: Boolean): String {
                        try {
                            return "ok"
                        } catch (e: Exception) {
                            tag@ run {
                                if (stop) return "ignored"
                            }
                            throw e
                        }
                    }

                    suspend fun labeledConditionRethrowingCancellation(): String {
                        try {
                            return "ok"
                        } catch (e: Exception) {
                            if (tag@ (e is CancellationException)) throw e
                            return "ignored"
                        }
                    }

                    suspend fun labeledUnknownConditionRethrowingConditionally(stop: Boolean): String {
                        try {
                            return "ok"
                        } catch (e: Exception) {
                            if (tag@ stop) throw e
                            return "ignored"
                        }
                    }
                }
                """,
            ).indented(),
        ).expect(
            """
            src/dev/parthd/android/chat/LabeledCatchFlow.kt:20: Error: Catching Exception in a suspend context swallows CancellationException and breaks structured concurrency. Rethrow CancellationException before catching Exception, or use callOutcome / runRpcOutcome. [SwallowedCancellation]
                    } catch (e: Exception) {
                      ^
            src/dev/parthd/android/chat/LabeledCatchFlow.kt:40: Error: Catching Exception in a suspend context swallows CancellationException and breaks structured concurrency. Rethrow CancellationException before catching Exception, or use callOutcome / runRpcOutcome. [SwallowedCancellation]
                    } catch (e: Exception) {
                      ^
            2 errors, 0 warnings
            """.trimIndent(),
        )
    }

    @Test
    fun shortCircuitsPolyadicLogicalExpressionsInJava() {
        check(
            java(
                """
                package kotlin.coroutines;

                public interface Continuation<T> {}
                """,
            ).indented(),
            java(
                """
                package dev.parthd.android.chat;

                import kotlin.coroutines.Continuation;

                public class JavaPolyadicCatchFlow {
                    private static Object classifyDaemonFailure(Throwable t) {
                        return t;
                    }

                    public Object twoOperandAndInLocalInit(boolean a, Continuation<?> cont) {
                        try {
                            return "ok";
                        } catch (Exception e) {
                            boolean checked = a && classifyDaemonFailure(e) != null;
                            return checked ? "checked" : "ignored";
                        }
                    }

                    public Object threeOperandAndInLocalInit(boolean a, boolean b, Continuation<?> cont) {
                        try {
                            return "ok";
                        } catch (Exception e) {
                            boolean checked = a && b && classifyDaemonFailure(e) != null;
                            return checked ? "checked" : "ignored";
                        }
                    }

                    public Object threeOperandOrInLocalInit(boolean a, boolean b, Continuation<?> cont) {
                        try {
                            return "ok";
                        } catch (Exception e) {
                            boolean checked = a || b || classifyDaemonFailure(e) != null;
                            return checked ? "checked" : "ignored";
                        }
                    }

                    public Object threeOperandAndWithFirstOperandThrowing(boolean a, boolean b, Continuation<?> cont) {
                        try {
                            return "ok";
                        } catch (Exception e) {
                            boolean checked = classifyDaemonFailure(e) != null && a && b;
                            return checked ? "checked" : "ignored";
                        }
                    }

                    public Object threeOperandAndInIfCondition(boolean a, boolean b, Continuation<?> cont) {
                        try {
                            return "ok";
                        } catch (Exception e) {
                            if (a && b && classifyDaemonFailure(e) != null) {
                                return "checked";
                            }
                            return "ignored";
                        }
                    }

                    public Object threeOperandOrInIfCondition(boolean a, boolean b, Continuation<?> cont) {
                        try {
                            return "ok";
                        } catch (Exception e) {
                            if (a || b || classifyDaemonFailure(e) != null) {
                                return "checked";
                            }
                            return "ignored";
                        }
                    }

                    public Object threeOperandAndInIfConditionWithTruePrefix(Continuation<?> cont) {
                        try {
                            return "ok";
                        } catch (Exception e) {
                            if (true && true && classifyDaemonFailure(e) != null) {
                                return "checked";
                            }
                            return "ignored";
                        }
                    }

                    public Object threeOperandOrInIfConditionWithFalsePrefix(Continuation<?> cont) {
                        try {
                            return "ok";
                        } catch (Exception e) {
                            if (false || false || classifyDaemonFailure(e) != null) {
                                return "checked";
                            }
                            return "ignored";
                        }
                    }
                }
                """,
            ).indented(),
        ).expect(
            """
            src/dev/parthd/android/chat/JavaPolyadicCatchFlow.java:13: Error: Catching Exception in a suspend context swallows CancellationException and breaks structured concurrency. Rethrow CancellationException before catching Exception, or use callOutcome / runRpcOutcome. [SwallowedCancellation]
                    } catch (Exception e) {
                      ^
            src/dev/parthd/android/chat/JavaPolyadicCatchFlow.java:22: Error: Catching Exception in a suspend context swallows CancellationException and breaks structured concurrency. Rethrow CancellationException before catching Exception, or use callOutcome / runRpcOutcome. [SwallowedCancellation]
                    } catch (Exception e) {
                      ^
            src/dev/parthd/android/chat/JavaPolyadicCatchFlow.java:31: Error: Catching Exception in a suspend context swallows CancellationException and breaks structured concurrency. Rethrow CancellationException before catching Exception, or use callOutcome / runRpcOutcome. [SwallowedCancellation]
                    } catch (Exception e) {
                      ^
            src/dev/parthd/android/chat/JavaPolyadicCatchFlow.java:49: Error: Catching Exception in a suspend context swallows CancellationException and breaks structured concurrency. Rethrow CancellationException before catching Exception, or use callOutcome / runRpcOutcome. [SwallowedCancellation]
                    } catch (Exception e) {
                      ^
            src/dev/parthd/android/chat/JavaPolyadicCatchFlow.java:60: Error: Catching Exception in a suspend context swallows CancellationException and breaks structured concurrency. Rethrow CancellationException before catching Exception, or use callOutcome / runRpcOutcome. [SwallowedCancellation]
                    } catch (Exception e) {
                      ^
            5 errors, 0 warnings
            """.trimIndent(),
        )
    }

    @Test
    fun ignoresSilentBroadCatchOutsideAppPackage() {
        check(
            kotlin(
                """
                package com.example

                class ExternalHelper {
                    fun parse(): String? = try {
                        "x"
                    } catch (_: Exception) {
                        null
                    }
                }
                """,
            ).indented(),
        ).expectClean()
    }

    private companion object {
        val precompiledStubsJar: TestFile = run {
            val path = System.getProperty("lint.test.stubs.jar")
                ?: error("lint.test.stubs.jar system property not set")
            val entries = mutableListOf<TestFile>()
            JarFile(File(path)).use { jarFile ->
                for (entry in jarFile.entries()) {
                    if (!entry.isDirectory && (entry.name.endsWith(".class") || entry.name.endsWith(".kotlin_module"))) {
                        entries += bytes(entry.name, jarFile.getInputStream(entry).readBytes())
                    }
                }
            }
            jar("libs/lint-test-stubs.jar", *entries.toTypedArray())
        }
    }
}
