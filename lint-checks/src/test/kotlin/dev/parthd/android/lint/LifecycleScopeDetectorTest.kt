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
    fun rejectsParentlessSupervisorJobOverridingParentContextEvenWhenParentCancels() {
        check(
            kotlin(
                """
                package dev.parthd.android

                import kotlinx.coroutines.CoroutineScope
                import kotlinx.coroutines.SupervisorJob
                import kotlinx.coroutines.cancel

                class Child(private val parent: CoroutineScope) {
                    private val detached = CoroutineScope(parent.coroutineContext + SupervisorJob())

                    fun close() {
                        parent.cancel()
                    }
                }
                """,
            ).indented(),
        ).expect(
            """
            src/dev/parthd/android/Child.kt:8: Error: Detached CoroutineScope has no parent Job and no paired .cancel() in its owner, so coroutines launched on it can outlive the owner and leak resources. Bind it to a parent Job with SupervisorJob(parentScope.coroutineContext[Job]), call .cancel() when the owner closes, or pass an existing owner scope. [DetachedCoroutineScope]
                private val detached = CoroutineScope(parent.coroutineContext + SupervisorJob())
                                       ~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~
            1 errors, 0 warnings
            """.trimIndent(),
        )
    }

    @Test
    fun rejectsNullableParentJobPassedToSupervisorJob() {
        check(
            kotlin(
                """
                package dev.parthd.android

                import kotlinx.coroutines.CoroutineScope
                import kotlinx.coroutines.Dispatchers
                import kotlinx.coroutines.Job
                import kotlinx.coroutines.SupervisorJob

                class NullableParent(private val parentJob: Job?) {
                    private val fromParam = CoroutineScope(SupervisorJob(parentJob) + Dispatchers.IO)

                    fun makeLocal() {
                        val maybe: Job? = parentJob
                        val fromLocal = CoroutineScope(SupervisorJob(maybe))
                    }
                }
                """,
            ).indented(),
        ).expect(
            """
            src/dev/parthd/android/NullableParent.kt:9: Error: Detached CoroutineScope has no parent Job and no paired .cancel() in its owner, so coroutines launched on it can outlive the owner and leak resources. Bind it to a parent Job with SupervisorJob(parentScope.coroutineContext[Job]), call .cancel() when the owner closes, or pass an existing owner scope. [DetachedCoroutineScope]
                private val fromParam = CoroutineScope(SupervisorJob(parentJob) + Dispatchers.IO)
                                        ~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~
            src/dev/parthd/android/NullableParent.kt:13: Error: Detached CoroutineScope has no parent Job and no paired .cancel() in its owner, so coroutines launched on it can outlive the owner and leak resources. Bind it to a parent Job with SupervisorJob(parentScope.coroutineContext[Job]), call .cancel() when the owner closes, or pass an existing owner scope. [DetachedCoroutineScope]
                    val fromLocal = CoroutineScope(SupervisorJob(maybe))
                                    ~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~
            2 errors, 0 warnings
            """.trimIndent(),
        )
    }

    @Test
    fun allowsParentBoundContextAliasedThroughValWithPlus() {
        check(
            kotlin(
                """
                package dev.parthd.android

                import kotlinx.coroutines.CoroutineScope
                import kotlinx.coroutines.Dispatchers
                import kotlinx.coroutines.Job
                import kotlinx.coroutines.SupervisorJob

                class AliasedContext(parent: CoroutineScope, nonNullParentJob: Job) {
                    private val ctxDispatcher = parent.coroutineContext + Dispatchers.IO
                    private val childDispatcher = CoroutineScope(ctxDispatcher)

                    private val ctxSupervisor = parent.coroutineContext + SupervisorJob(parent.coroutineContext[Job])
                    private val childSupervisor = CoroutineScope(ctxSupervisor)

                    private val childNonNullJob = CoroutineScope(SupervisorJob(nonNullParentJob) + Dispatchers.Default)
                }
                """,
            ).indented(),
        ).expectClean()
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
    fun rejectsHoldUseInsideRawLaunchOnExternalHold() {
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
                            hold.use {
                                // wake
                            }
                        }
                    }
                }
                """,
            ).indented(),
        ).expect(
            """
            src/dev/parthd/android/machines/Machines.kt:11: Error: Releasing Hold inside a launch/async body leaks the hold if the coroutine is cancelled before it starts. Pass the Hold to scope.launchHeld(hold) { ... } instead. [UnstructuredHoldRelease]
                        hold.use {
                        ^
            1 errors, 0 warnings
            """.trimIndent(),
        )
    }

    @Test
    fun rejectsDiscardedHoldReturnValueInBlockAndUnitLambdas() {
        check(
            kotlin(
                """
                package dev.parthd.android.machines

                import dev.parthd.android.Hold
                import kotlinx.coroutines.CoroutineScope
                import kotlinx.coroutines.launch

                class Leaker(private val scope: CoroutineScope) {
                    fun acquire(keys: List<String>) {
                        Hold.once {}
                        keys.forEach { Hold.once {} }
                        scope.launch { Hold.once {} }
                    }
                }
                """,
            ).indented(),
        ).expect(
            """
            src/dev/parthd/android/machines/Leaker.kt:9: Error: Hold acquired but discarded without closing or handing to scope.launchHeld(hold) or hold.use { ... }. Bind the Hold to launchHeld or AutoCloseable.use so it cannot leak. [UnstructuredHoldRelease]
                    Hold.once {}
                    ~~~~~~~~~~~~
            src/dev/parthd/android/machines/Leaker.kt:10: Error: Hold acquired but discarded without closing or handing to scope.launchHeld(hold) or hold.use { ... }. Bind the Hold to launchHeld or AutoCloseable.use so it cannot leak. [UnstructuredHoldRelease]
                    keys.forEach { Hold.once {} }
                                   ~~~~~~~~~~~~
            src/dev/parthd/android/machines/Leaker.kt:11: Error: Hold acquired but discarded without closing or handing to scope.launchHeld(hold) or hold.use { ... }. Bind the Hold to launchHeld or AutoCloseable.use so it cannot leak. [UnstructuredHoldRelease]
                    scope.launch { Hold.once {} }
                                   ~~~~~~~~~~~~
            3 errors, 0 warnings
            """.trimIndent(),
        )
    }

    @Test
    fun rejectsArbitraryCoroutineContextCallAfterPlusWhileAllowingKnownNonJobElements() {
        check(
            kotlin(
                """
                package dev.parthd.android

                import kotlin.coroutines.CoroutineContext
                import kotlin.coroutines.EmptyCoroutineContext
                import kotlinx.coroutines.CoroutineExceptionHandler
                import kotlinx.coroutines.CoroutineName
                import kotlinx.coroutines.CoroutineScope
                import kotlinx.coroutines.Dispatchers
                import kotlinx.coroutines.SupervisorJob

                fun extraContext(): CoroutineContext = SupervisorJob()

                class ContextCalls(private val parent: CoroutineScope) {
                    private val bad = CoroutineScope(parent.coroutineContext + extraContext())
                    private val good = CoroutineScope(
                        parent.coroutineContext +
                            Dispatchers.IO +
                            CoroutineName("worker") +
                            CoroutineExceptionHandler { _, _ -> } +
                            EmptyCoroutineContext,
                    )
                }
                """,
            ).indented(),
        ).expect(
            """
            src/dev/parthd/android/ContextCalls.kt:14: Error: Detached CoroutineScope has no parent Job and no paired .cancel() in its owner, so coroutines launched on it can outlive the owner and leak resources. Bind it to a parent Job with SupervisorJob(parentScope.coroutineContext[Job]), call .cancel() when the owner closes, or pass an existing owner scope. [DetachedCoroutineScope]
                private val bad = CoroutineScope(parent.coroutineContext + extraContext())
                                  ~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~
            1 errors, 0 warnings
            """.trimIndent(),
        )
    }

    @Test
    fun rejectsExternalHoldsReleasedViaLocalsLoopsAndCallsInsideRawLaunch() {
        check(
            kotlin(
                """
                package dev.parthd.android.machines

                import dev.parthd.android.Hold
                import kotlinx.coroutines.CoroutineScope
                import kotlinx.coroutines.launch

                class Pick(val hold: Hold)

                class LoopLeaks(private val scope: CoroutineScope) {
                    fun bad(items: List<Pick>, holds: List<Hold>, external: Hold) {
                        scope.launch {
                            for (pick in items) {
                                pick.hold.use {}
                            }
                            for (hold in holds) {
                                hold.close()
                            }
                            holds.forEach { it.close() }
                            val alias = external
                            alias.close()
                            holds.first().close()
                        }
                    }
                }
                """,
            ).indented(),
        ).expect(
            """
            src/dev/parthd/android/machines/Pick.kt:13: Error: Releasing Hold inside a launch/async body leaks the hold if the coroutine is cancelled before it starts. Pass the Hold to scope.launchHeld(hold) { ... } instead. [UnstructuredHoldRelease]
                            pick.hold.use {}
                            ~~~~~~~~~~~~~~~~
            src/dev/parthd/android/machines/Pick.kt:16: Error: Releasing Hold inside a launch/async body leaks the hold if the coroutine is cancelled before it starts. Pass the Hold to scope.launchHeld(hold) { ... } instead. [UnstructuredHoldRelease]
                            hold.close()
                            ~~~~~~~~~~~~
            src/dev/parthd/android/machines/Pick.kt:18: Error: Releasing Hold inside a launch/async body leaks the hold if the coroutine is cancelled before it starts. Pass the Hold to scope.launchHeld(hold) { ... } instead. [UnstructuredHoldRelease]
                        holds.forEach { it.close() }
                                        ~~~~~~~~~~
            src/dev/parthd/android/machines/Pick.kt:20: Error: Releasing Hold inside a launch/async body leaks the hold if the coroutine is cancelled before it starts. Pass the Hold to scope.launchHeld(hold) { ... } instead. [UnstructuredHoldRelease]
                        alias.close()
                        ~~~~~~~~~~~~~
            src/dev/parthd/android/machines/Pick.kt:21: Error: Releasing Hold inside a launch/async body leaks the hold if the coroutine is cancelled before it starts. Pass the Hold to scope.launchHeld(hold) { ... } instead. [UnstructuredHoldRelease]
                        holds.first().close()
                        ~~~~~~~~~~~~~~~~~~~~~
            5 errors, 0 warnings
            """.trimIndent(),
        )
    }

    @Test
    fun rejectsMutableLocalHoldReassignedFromExternalInsideRawLaunch() {
        check(
            kotlin(
                """
                package dev.parthd.android.machines

                import dev.parthd.android.Hold
                import kotlinx.coroutines.CoroutineScope
                import kotlinx.coroutines.launch

                class MutableLeak(private val scope: CoroutineScope) {
                    fun bad(external: Hold) {
                        scope.launch {
                            var alias = Hold.NoOp
                            alias = external
                            alias.close()

                            var other = Hold.once {}
                            other = external
                            other.use {}
                        }
                    }
                }
                """,
            ).indented(),
        ).expect(
            """
            src/dev/parthd/android/machines/MutableLeak.kt:12: Error: Releasing Hold inside a launch/async body leaks the hold if the coroutine is cancelled before it starts. Pass the Hold to scope.launchHeld(hold) { ... } instead. [UnstructuredHoldRelease]
                        alias.close()
                        ~~~~~~~~~~~~~
            src/dev/parthd/android/machines/MutableLeak.kt:16: Error: Releasing Hold inside a launch/async body leaks the hold if the coroutine is cancelled before it starts. Pass the Hold to scope.launchHeld(hold) { ... } instead. [UnstructuredHoldRelease]
                        other.use {}
                        ~~~~~~~~~~~~
            2 errors, 0 warnings
            """.trimIndent(),
        )
    }

    @Test
    fun rejectsNonFinalLocalHoldAndAllowsFinalLocalHoldInJava() {
        check(
            java(
                """
                package dev.parthd.android.machines;

                import dev.parthd.android.Hold;
                import kotlin.Unit;
                import kotlin.coroutines.EmptyCoroutineContext;
                import kotlinx.coroutines.CoroutineScope;
                import kotlinx.coroutines.CoroutineStart;
                import kotlinx.coroutines.CoroutineStubsKt;

                class JavaHoldFixture {
                    void check(CoroutineScope scope, Hold external) {
                        CoroutineStubsKt.launch(
                            scope,
                            EmptyCoroutineContext.INSTANCE,
                            CoroutineStart.DEFAULT,
                            (s, cont) -> {
                                Hold reassigned = Hold.Companion.once(() -> Unit.INSTANCE);
                                reassigned = external;
                                reassigned.close();

                                Hold nonFinal = Hold.Companion.once(() -> Unit.INSTANCE);
                                nonFinal.close();

                                final Hold local = Hold.Companion.once(() -> Unit.INSTANCE);
                                local.close();
                                return Unit.INSTANCE;
                            }
                        );
                    }
                }
                """,
            ).indented(),
        ).expect(
            """
            src/dev/parthd/android/machines/JavaHoldFixture.java:19: Error: Releasing Hold inside a launch/async body leaks the hold if the coroutine is cancelled before it starts. Pass the Hold to scope.launchHeld(hold) { ... } instead. [UnstructuredHoldRelease]
                            reassigned.close();
                            ~~~~~~~~~~~~~~~~~~
            src/dev/parthd/android/machines/JavaHoldFixture.java:22: Error: Releasing Hold inside a launch/async body leaks the hold if the coroutine is cancelled before it starts. Pass the Hold to scope.launchHeld(hold) { ... } instead. [UnstructuredHoldRelease]
                            nonFinal.close();
                            ~~~~~~~~~~~~~~~~
            2 errors, 0 warnings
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
                import kotlinx.coroutines.launch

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

                    fun makeAll(keys: List<String>): List<Hold> = keys.map { Hold.once {} }

                    fun localHoldInsideRawLaunch(clear: () -> Unit) {
                        scope.launch {
                            Hold.once(clear).use {}
                            val local = Hold.once(clear)
                            try {
                                // work
                            } finally {
                                local.close()
                            }
                            Hold.NoOp.use {}
                        }
                    }

                    fun consumeInsideLaunchHeld(items: List<Pick>) {
                        scope.launchHeld(Hold.once { items.forEach { it.hold.close() } }) {
                            for (pick in items) {
                                pick.hold.use {
                                    // work
                                }
                            }
                        }
                    }

                    class Pick(val hold: Hold)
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
