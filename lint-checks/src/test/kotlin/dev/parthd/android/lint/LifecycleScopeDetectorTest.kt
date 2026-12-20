package dev.parthd.android.lint

import com.android.tools.lint.checks.infrastructure.LintDetectorTest.kotlin
import com.android.tools.lint.checks.infrastructure.TestFile
import com.android.tools.lint.checks.infrastructure.TestFiles.bytes
import com.android.tools.lint.checks.infrastructure.TestFiles.jar
import com.android.tools.lint.checks.infrastructure.TestLintTask.lint
import java.io.File
import java.util.jar.JarFile
import org.junit.Test

class LifecycleScopeDetectorTest {

    private fun check(vararg files: TestFile) = lint()
        .allowMissingSdk()
        .issues(
            LifecycleScopeDetector.DETACHED_SCOPE_ISSUE,
            LifecycleScopeDetector.UNSTRUCTURED_HOLD_ISSUE,
        )
        .files(precompiledStubsJar, *files)
        .run()

    @Test
    fun rejectsUncancelledDetachedScopePropertyLikePastProbes() {
        check(
            kotlin(
                """
                package dev.parthd.android.debug.export

                import kotlinx.coroutines.CoroutineDispatcher
                import kotlinx.coroutines.CoroutineScope
                import kotlinx.coroutines.Dispatchers
                import kotlinx.coroutines.SupervisorJob
                import kotlinx.coroutines.async

                class Probes(private val dispatcher: CoroutineDispatcher = Dispatchers.IO) {
                    private val stepScope = CoroutineScope(SupervisorJob() + dispatcher)

                    fun run() {
                        val deferred = stepScope.async { 1 }
                        deferred.cancel()
                    }
                }
                """,
            ).indented(),
        ).expect(
            """
            src/dev/parthd/android/debug/export/Probes.kt:10: Error: Detached CoroutineScope has no parent Job and no paired .cancel() in its owner, so coroutines launched on it can outlive the owner and leak resources. Bind it to a parent Job with SupervisorJob(parentScope.coroutineContext[Job]), call .cancel() when the owner closes, or pass an existing owner scope. [DetachedCoroutineScope]
                private val stepScope = CoroutineScope(SupervisorJob() + dispatcher)
                                        ~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~
            1 errors, 0 warnings
            """.trimIndent(),
        )
    }

    @Test
    fun rejectsAnonymousDetachedScopePassedAsArgumentLikePastAnDroidApp() {
        check(
            kotlin(
                """
                package dev.parthd.android

                import kotlinx.coroutines.CoroutineScope
                import kotlinx.coroutines.Dispatchers
                import kotlinx.coroutines.SupervisorJob

                fun openStore(scope: CoroutineScope) {}

                class Boot {
                    fun start() {
                        openStore(CoroutineScope(SupervisorJob() + Dispatchers.IO))
                    }
                }
                """,
            ).indented(),
        ).expect(
            """
            src/dev/parthd/android/Boot.kt:11: Error: Detached CoroutineScope has no parent Job and no paired .cancel() in its owner, so coroutines launched on it can outlive the owner and leak resources. Bind it to a parent Job with SupervisorJob(parentScope.coroutineContext[Job]), call .cancel() when the owner closes, or pass an existing owner scope. [DetachedCoroutineScope]
                    openStore(CoroutineScope(SupervisorJob() + Dispatchers.IO))
                              ~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~
            1 errors, 0 warnings
            """.trimIndent(),
        )
    }

    @Test
    fun rejectsDispatcherOnlyCoroutineScopeWithoutJobOrCancel() {
        check(
            kotlin(
                """
                package dev.parthd.android

                import kotlinx.coroutines.CoroutineScope
                import kotlinx.coroutines.Dispatchers

                class Worker {
                    private val scope = CoroutineScope(Dispatchers.IO)
                }
                """,
            ).indented(),
        ).expect(
            """
            src/dev/parthd/android/Worker.kt:7: Error: Detached CoroutineScope has no parent Job and no paired .cancel() in its owner, so coroutines launched on it can outlive the owner and leak resources. Bind it to a parent Job with SupervisorJob(parentScope.coroutineContext[Job]), call .cancel() when the owner closes, or pass an existing owner scope. [DetachedCoroutineScope]
                private val scope = CoroutineScope(Dispatchers.IO)
                                    ~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~
            1 errors, 0 warnings
            """.trimIndent(),
        )
    }

    @Test
    fun rejectsParentlessSupervisorJobOverridingParentContext() {
        check(
            kotlin(
                """
                package dev.parthd.android

                import kotlinx.coroutines.CoroutineScope
                import kotlinx.coroutines.SupervisorJob

                class Child(parent: CoroutineScope) {
                    private val detached = CoroutineScope(parent.coroutineContext + SupervisorJob())
                }
                """,
            ).indented(),
        ).expect(
            """
            src/dev/parthd/android/Child.kt:7: Error: Detached CoroutineScope has no parent Job and no paired .cancel() in its owner, so coroutines launched on it can outlive the owner and leak resources. Bind it to a parent Job with SupervisorJob(parentScope.coroutineContext[Job]), call .cancel() when the owner closes, or pass an existing owner scope. [DetachedCoroutineScope]
                private val detached = CoroutineScope(parent.coroutineContext + SupervisorJob())
                                       ~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~
            1 errors, 0 warnings
            """.trimIndent(),
        )
    }

    @Test
    fun rejectsGlobalScopeAndUncancelledMainScope() {
        check(
            kotlin(
                """
                package dev.parthd.android

                import kotlinx.coroutines.GlobalScope
                import kotlinx.coroutines.MainScope
                import kotlinx.coroutines.launch

                class BadScopes {
                    private val ui = MainScope()
                    fun fire() {
                        GlobalScope.launch { }
                    }
                }
                """,
            ).indented(),
        ).expect(
            """
            src/dev/parthd/android/BadScopes.kt:8: Error: Detached MainScope has no parent Job and no paired .cancel() in its owner, so coroutines launched on it can outlive the owner and leak resources. Bind it to a parent Job with SupervisorJob(parentScope.coroutineContext[Job]), call .cancel() when the owner closes, or pass an existing owner scope. [DetachedCoroutineScope]
                private val ui = MainScope()
                                 ~~~~~~~~~~~
            src/dev/parthd/android/BadScopes.kt:10: Error: Do not use GlobalScope: coroutines launched on it outlive their owner and leak resources. Launch on an owner-bound CoroutineScope (or scope.launchHeld(hold) when holding a resource). [DetachedCoroutineScope]
                    GlobalScope.launch { }
                    ~~~~~~~~~~~
            2 errors, 0 warnings
            """.trimIndent(),
        )
    }

    @Test
    fun allowsParentBoundScopesAndPairedCancelInOwner() {
        check(
            kotlin(
                """
                package dev.parthd.android

                import kotlinx.coroutines.CoroutineDispatcher
                import kotlinx.coroutines.CoroutineScope
                import kotlinx.coroutines.Dispatchers
                import kotlinx.coroutines.Job
                import kotlinx.coroutines.SupervisorJob
                import kotlinx.coroutines.cancel
                import kotlinx.coroutines.job

                class GoodOwner(parent: CoroutineScope, dispatcher: CoroutineDispatcher) {
                    private val root = CoroutineScope(SupervisorJob() + Dispatchers.Default)
                    private val childInline = CoroutineScope(parent.coroutineContext + SupervisorJob(parent.coroutineContext[Job]))
                    private val childJob = SupervisorJob(parent.coroutineContext.job)
                    private val childViaVal = CoroutineScope(parent.coroutineContext + childJob)
                    private val sub = CoroutineScope(SupervisorJob(root.coroutineContext.job) + dispatcher)

                    fun runLocal() {
                        val local = CoroutineScope(SupervisorJob() + Dispatchers.IO)
                        try {
                            // work
                        } finally {
                            local.cancel()
                        }
                    }

                    fun close() {
                        root.cancel()
                    }
                }
                """,
            ).indented(),
        ).expectClean()
    }

    @Test
    fun rejectsHoldClosedInsideRawLaunchLikePastBugD7d09a01() {
        check(
            kotlin(
                """
                package dev.parthd.android.machines

                import dev.parthd.android.Hold
                import kotlinx.coroutines.CoroutineScope
                import kotlinx.coroutines.launch

                class Machines(private val scope: CoroutineScope) {
                    fun wake(clear: () -> Unit) {
                        val hold = Hold.once(clear)
                        scope.launch {
                            try {
                                // wake
                            } finally {
                                hold.close()
                            }
                        }
                    }
                }
                """,
            ).indented(),
        ).expect(
            """
            src/dev/parthd/android/machines/Machines.kt:14: Error: Releasing Hold inside a launch/async body leaks the hold if the coroutine is cancelled before it starts. Pass the Hold to scope.launchHeld(hold) { ... } instead. [UnstructuredHoldRelease]
                            hold.close()
                            ~~~~~~~~~~~~
            1 errors, 0 warnings
            """.trimIndent(),
        )
    }

    @Test
    fun rejectsDiscardedHoldReturnValue() {
        check(
            kotlin(
                """
                package dev.parthd.android.machines

                import dev.parthd.android.Hold

                class Leaker {
                    fun acquire() {
                        Hold.once {}
                    }
                }
                """,
            ).indented(),
        ).expect(
            """
            src/dev/parthd/android/machines/Leaker.kt:7: Error: Hold acquired but discarded without closing or handing to scope.launchHeld(hold) or hold.use { ... }. Bind the Hold to launchHeld or AutoCloseable.use so it cannot leak. [UnstructuredHoldRelease]
                    Hold.once {}
                    ~~~~~~~~~~~~
            1 errors, 0 warnings
            """.trimIndent(),
        )
    }

    @Test
    fun allowsLaunchHeldAndUse() {
        check(
            kotlin(
                """
                package dev.parthd.android.machines

                import dev.parthd.android.Hold
                import dev.parthd.android.launchHeld
                import kotlinx.coroutines.CoroutineScope

                class GoodHolder(private val scope: CoroutineScope) {
                    fun wake(clear: () -> Unit) {
                        val hold = Hold.once(clear)
                        scope.launchHeld(hold) {
                            // work
                        }
                    }

                    fun syncWork(clear: () -> Unit) {
                        Hold.once(clear).use {
                            // work
                        }
                    }

                    fun show(hide: () -> Unit): () -> Unit = Hold.once(hide)::close
                }
                """,
            ).indented(),
        ).expectClean()
    }

    companion object {
        private val precompiledStubsJar: TestFile by lazy {
            val jarPath = requireNotNull(System.getProperty("lint.test.stubs.jar")) {
                "System property lint.test.stubs.jar must be set by Gradle"
            }
            val jarFile = File(jarPath)
            val entries = JarFile(jarFile).use { jf ->
                jf.entries().asSequence()
                    .filter { !it.isDirectory && (it.name.endsWith(".class") || it.name.endsWith(".kotlin_module")) }
                    .map { entry -> bytes(entry.name, jf.getInputStream(entry).readBytes()) }
                    .toList()
            }
            jar("libs/lint-test-stubs.jar", *entries.toTypedArray())
        }
    }
}
