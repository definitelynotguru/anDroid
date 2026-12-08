package dev.parthd.android.live

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.net.ServerSocket
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.TimeUnit

class LiveLanesScriptTest {
    private val authFiles = mapOf(
        "auth.v2.keyring" to "synthetic-keyring-entry",
        "auth.v2.file" to "synthetic-auth-file",
        "auth.v2.key" to "synthetic-auth-key",
        "auth.json" to """{"synthetic":"token"}""",
    )

    private fun requireSetsid() {
        val process = ProcessBuilder("sh", "-c", "command -v setsid >/dev/null 2>&1").start()
        assumeTrue("setsid is required to run live-lanes.sh", process.waitFor(5, TimeUnit.SECONDS) && process.exitValue() == 0)
    }

    private fun plantHostFactory(callerHome: File): File = File(callerHome, ".factory").apply {
        mkdirs()
        File(this, "hooks.json").writeText("""{"hooks":{"SessionStart":[]}}""")
        File(this, "settings.json").writeText("""{"model":"host-only"}""")
        authFiles.forEach { (name, content) -> File(this, name).writeText(content) }
    }

    private fun killGroupIfPresent(laneDir: File) {
        val pid = File(laneDir, "daemon.pid").takeIf { it.isFile }?.readText()?.trim()?.takeIf { it.all(Char::isDigit) && it.isNotEmpty() } ?: return
        runCatching { ProcessBuilder("kill", "-KILL", "--", "-$pid").start().waitFor(5, TimeUnit.SECONDS) }
    }

    private fun script(): File {
        val candidates = listOf(File("scripts/live-lanes.sh"), File("../scripts/live-lanes.sh"))
        return candidates.firstOrNull { it.isFile } ?: error("scripts/live-lanes.sh not found from ${File(".").absolutePath}")
    }

    private fun run(script: File, env: Map<String, String>, out: File, vararg args: String): Pair<Int, String> {
        val process = ProcessBuilder(listOf("bash", script.absolutePath) + args)
            .redirectErrorStream(true)
            .redirectOutput(out)
            .apply { environment().putAll(env) }
            .start()
        assertTrue("live-lanes.sh ${args.joinToString(" ")} timed out", process.waitFor(30, TimeUnit.SECONDS))
        return process.exitValue() to out.readText()
    }

    @Test
    fun startIsolatesTheDaemonFromHostHooksAndSettingsWhileKeepingAuth() {
        requireSetsid()
        val laneId = allocateTestPort()
        val laneDir = File("/tmp/anDroid-live/$laneId")
        val callerHome = Files.createTempDirectory("live-lanes-home").toFile()
        val probe = File(callerHome, "probe.txt")
        val out = File(callerHome, "cmd.out")
        plantHostFactory(callerHome)

        val fakeDroid = File(callerHome, "fake-droid").apply {
            writeText(
                """
                #!/usr/bin/env bash
                set -euo pipefail
                {
                    echo "HOME=${'$'}HOME"
                    ls -1 "${'$'}HOME/.factory" 2>/dev/null | sort || true
                } >"${probe.absolutePath}"
                echo "WebSocket endpoint: ws://127.0.0.1:0"
                exec sleep 60
                """.trimIndent() + "\n",
            )
            setExecutable(true)
        }
        val script = script()
        val env = mapOf("HOME" to callerHome.absolutePath, "DROID" to fakeDroid.absolutePath)
        try {
            val (startCode, startOut) = run(script, env, out, "start", laneId)
            assertEquals("start failed: $startOut", 0, startCode)
            val lines = probe.readLines()
            val daemonHome = lines.first().removePrefix("HOME=")
            val entries = lines.drop(1).toSet()
            assertNotEquals("daemon inherited caller HOME", callerHome.absolutePath, daemonHome)
            assertFalse("host hooks reached the lane daemon: $entries", "hooks.json" in entries)
            assertFalse("host settings reached the lane daemon: $entries", "settings.json" in entries)
            assertEquals("expected only the four auth files in the lane daemon HOME", authFiles.keys, entries)
            authFiles.forEach { (name, expected) ->
                assertEquals(expected, File(daemonHome, ".factory/$name").readText())
            }

            val (stopCode, stopOut) = run(script, env, out, "stop", laneId)
            assertEquals("stop failed: $stopOut", 0, stopCode)
            authFiles.keys.forEach { name ->
                assertFalse("copied $name remained after stop", File(daemonHome, ".factory/$name").exists())
            }
        } finally {
            runCatching { run(script, env, out, "stop", laneId) }
            killGroupIfPresent(laneDir)
            laneDir.deleteRecursively()
            callerHome.deleteRecursively()
        }
    }

    @Test
    fun startCleansCopiedAuthFilesWhenDaemonExitsImmediately() {
        requireSetsid()
        val laneId = allocateTestPort()
        val laneDir = File("/tmp/anDroid-live/$laneId")
        val callerHome = Files.createTempDirectory("live-lanes-home").toFile()
        val probe = File(callerHome, "early-exit-probe.txt")
        val out = File(callerHome, "cmd.out")
        plantHostFactory(callerHome)

        val fakeDroid = File(callerHome, "fake-droid").apply {
            writeText(
                """
                #!/usr/bin/env bash
                {
                    echo "HOME=${'$'}HOME"
                    ls -1 "${'$'}HOME/.factory" 2>/dev/null | sort || true
                } >"${probe.absolutePath}"
                exit 1
                """.trimIndent() + "\n",
            )
            setExecutable(true)
        }
        val script = script()
        val env = mapOf("HOME" to callerHome.absolutePath, "DROID" to fakeDroid.absolutePath)
        try {
            val (startCode, startOut) = run(script, env, out, "start", laneId)
            assertNotEquals("start should fail when daemon exits early: $startOut", 0, startCode)
            assertTrue("fake daemon never ran before start failed: $startOut", probe.isFile)
            val lines = probe.readLines()
            val daemonHome = lines.first().removePrefix("HOME=")
            assertEquals("auth files were not copied before early exit", authFiles.keys, lines.drop(1).filter { it.isNotBlank() }.toSet())
            authFiles.keys.forEach { name ->
                assertFalse("copied $name remained after failed start", File(daemonHome, ".factory/$name").exists())
            }
        } finally {
            killGroupIfPresent(laneDir)
            laneDir.deleteRecursively()
            callerHome.deleteRecursively()
        }
    }

    @Test
    fun stopCleansAuthFilesEvenWhenPidFileIsMissing() {
        requireSetsid()
        val laneId = allocateTestPort()
        val laneDir = File("/tmp/anDroid-live/$laneId")
        val callerHome = Files.createTempDirectory("live-lanes-home").toFile()
        val out = File(callerHome, "cmd.out")
        val laneFactory = File(laneDir, "home/.factory").apply { mkdirs() }
        authFiles.forEach { (name, content) -> File(laneFactory, name).writeText(content) }
        val script = script()
        val env = mapOf("HOME" to callerHome.absolutePath)
        try {
            val (stopCode, stopOut) = run(script, env, out, "stop", laneId)
            assertNotEquals("stop should fail when daemon.pid is missing: $stopOut", 0, stopCode)
            authFiles.keys.forEach { name ->
                assertFalse("copied $name remained when stop ran without pid file", File(laneFactory, name).exists())
            }
        } finally {
            laneDir.deleteRecursively()
            callerHome.deleteRecursively()
        }
    }

    @Test
    fun stopStillCleansAuthFilesWhenDaemonIgnoresSigterm() {
        requireSetsid()
        val laneId = allocateTestPort()
        val laneDir = File("/tmp/anDroid-live/$laneId")
        val callerHome = Files.createTempDirectory("live-lanes-home").toFile()
        val out = File(callerHome, "cmd.out")
        plantHostFactory(callerHome)

        val fakeDroid = File(callerHome, "fake-droid").apply {
            writeText(
                """
                #!/usr/bin/env bash
                trap '' TERM
                echo "WebSocket endpoint: ws://127.0.0.1:0"
                while true; do sleep 1; done
                """.trimIndent() + "\n",
            )
            setExecutable(true)
        }
        val script = script()
        val env = mapOf(
            "HOME" to callerHome.absolutePath,
            "DROID" to fakeDroid.absolutePath,
            "LANE_STOP_WAIT_TENTHS" to "5",
        )
        try {
            val (startCode, startOut) = run(script, env, out, "start", laneId)
            assertEquals("start failed: $startOut", 0, startCode)

            val (stopCode, stopOut) = run(script, env, out, "stop", laneId)
            assertNotEquals("stop should fail when daemon ignores SIGTERM: $stopOut", 0, stopCode)
            authFiles.keys.forEach { name ->
                assertFalse("copied $name remained after failed stop", File(laneDir, "home/.factory/$name").exists())
            }
        } finally {
            killGroupIfPresent(laneDir)
            laneDir.deleteRecursively()
            callerHome.deleteRecursively()
        }
    }

    @Test
    fun startRefusesSymlinkedLaneDirWithoutCopyingAuthFiles() {
        requireSetsid()
        val laneId = allocateTestPort()
        val laneRoot = File("/tmp/anDroid-live").apply { mkdirs() }
        val laneDir = File(laneRoot, laneId)
        val callerHome = Files.createTempDirectory("live-lanes-home").toFile()
        val targetDir = File(callerHome, "target").apply { mkdirs() }
        val out = File(callerHome, "cmd.out")
        plantHostFactory(callerHome)
        Files.createSymbolicLink(laneDir.toPath(), targetDir.toPath())

        val fakeDroid = File(callerHome, "fake-droid").apply {
            writeText("#!/usr/bin/env bash\necho 'WebSocket endpoint: ws://127.0.0.1:0'\nexec sleep 60\n")
            setExecutable(true)
        }
        val script = script()
        val env = mapOf("HOME" to callerHome.absolutePath, "DROID" to fakeDroid.absolutePath)
        try {
            val (startCode, startOut) = run(script, env, out, "start", laneId)
            assertNotEquals("start should reject a symlinked lane dir: $startOut", 0, startCode)
            authFiles.keys.forEach { name ->
                assertFalse("auth file $name was copied through symlink", File(targetDir, "home/.factory/$name").exists())
            }
        } finally {
            killGroupIfPresent(targetDir)
            Files.deleteIfExists(laneDir.toPath())
            callerHome.deleteRecursively()
        }
    }

    private fun allocateTestPort(): String {
        repeat(20) {
            val port = ServerSocket(0).use { it.localPort }.toString()
            if (!File("/tmp/anDroid-live/$port").exists()) return port
        }
        error("could not allocate an unused lane test port")
    }

    private fun waitUntil(timeoutMs: Long = 5_000L, condition: () -> Boolean): Boolean {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (System.nanoTime() < deadline) {
            if (condition()) return true
            Thread.sleep(50)
        }
        return condition()
    }

    @Test
    fun startRunAndStopRejectTraversalLaneIdsWithoutTouchingOutsidePaths() {
        requireSetsid()
        val escapeName = "anDroid-escape-${UUID.randomUUID()}"
        val traversalId = "../$escapeName"
        val laneRoot = File("/tmp/anDroid-live").apply { mkdirs() }
        val outsideDir = File("/tmp/$escapeName")
        val sentinel = File(outsideDir, "home/sentinel.txt").apply {
            parentFile?.mkdirs()
            writeText("keep-me")
        }
        val outsideAuth = File(outsideDir, "home/.factory/auth.json").apply {
            parentFile?.mkdirs()
            writeText("outside-secret")
        }
        val callerHome = Files.createTempDirectory("live-lanes-home").toFile()
        val out = File(callerHome, "cmd.out")
        plantHostFactory(callerHome)
        val fakeDroid = File(callerHome, "fake-droid").apply {
            writeText("#!/usr/bin/env bash\necho 'WebSocket endpoint: ws://127.0.0.1:0'\nexec sleep 60\n")
            setExecutable(true)
        }
        val script = script()
        val env = mapOf(
            "HOME" to callerHome.absolutePath,
            "DROID" to fakeDroid.absolutePath,
            "FACTORY_API_KEY" to "synthetic-key",
        )
        try {
            assertTrue("expected lane root to exist", laneRoot.isDirectory)
            val (startCode, startOut) = run(script, env, out, "start", traversalId)
            assertNotEquals("start should reject traversal lane id: $startOut", 0, startCode)
            assertTrue("start deleted file outside lane root", sentinel.isFile)
            assertEquals("outside-secret", outsideAuth.readText())

            val (stopCode, stopOut) = run(script, env, out, "stop", traversalId)
            assertNotEquals("stop should reject traversal lane id: $stopOut", 0, stopCode)
            assertTrue("stop deleted auth outside lane root", outsideAuth.isFile)

            val (runCode, runOut) = run(script, env, out, "run", traversalId, "*NoSuchTest*")
            assertNotEquals("run should reject traversal lane id: $runOut", 0, runCode)
            assertTrue("run touched file outside lane root", sentinel.isFile)

            for (badPort in listOf("0", "65536", "not-a-port")) {
                val (code, output) = run(script, env, out, "start", badPort)
                assertNotEquals("start should reject invalid lane port '$badPort': $output", 0, code)
            }
        } finally {
            killGroupIfPresent(outsideDir)
            outsideDir.deleteRecursively()
            callerHome.deleteRecursively()
        }
    }

    @Test
    fun crashedDaemonRemovesItsCopiedAuthFilesWithoutManualStop() {
        requireSetsid()
        val port = allocateTestPort()
        val laneDir = File("/tmp/anDroid-live/$port")
        val callerHome = Files.createTempDirectory("live-lanes-home").toFile()
        val daemonPidFile = File(callerHome, "daemon-child.pid")
        val out = File(callerHome, "cmd.out")
        plantHostFactory(callerHome)

        val fakeDroid = File(callerHome, "fake-droid").apply {
            writeText(
                """
                #!/usr/bin/env bash
                echo "${'$'}${'$'}" >"${daemonPidFile.absolutePath}"
                echo "WebSocket endpoint: ws://127.0.0.1:$port"
                exec sleep 60
                """.trimIndent() + "\n",
            )
            setExecutable(true)
        }
        val script = script()
        val env = mapOf("HOME" to callerHome.absolutePath, "DROID" to fakeDroid.absolutePath)
        var daemonPid: String? = null
        try {
            val (startCode, startOut) = run(script, env, out, "start", port)
            assertEquals("start failed: $startOut", 0, startCode)
            assertTrue("fake daemon did not record its pid", daemonPidFile.isFile)
            daemonPid = daemonPidFile.readText().trim()
            val laneFactory = File(laneDir, "home/.factory")
            authFiles.keys.forEach { name ->
                assertTrue("expected $name while daemon runs", File(laneFactory, name).isFile)
            }

            val killExit = ProcessBuilder("kill", "-KILL", daemonPid).start().waitFor()
            assertEquals("failed to kill fake daemon pid $daemonPid", 0, killExit)

            val cleaned = waitUntil(timeoutMs = 5_000L) {
                authFiles.keys.none { name -> File(laneFactory, name).exists() }
            }
            assertTrue(
                "copied auth files outlived crashed daemon: ${laneFactory.list()?.toList()}",
                cleaned,
            )
        } finally {
            daemonPid?.let { runCatching { ProcessBuilder("kill", "-KILL", it).start().waitFor(5, TimeUnit.SECONDS) } }
            killGroupIfPresent(laneDir)
            laneDir.deleteRecursively()
            callerHome.deleteRecursively()
        }
    }

    @Test
    fun runInfersDaemonHomeForExplicitLoopbackUrlOfThisLaneAndNotForOtherEndpoints() {
        requireSetsid()
        val port = allocateTestPort()
        val otherPort = allocateTestPort()
        val laneDir = File("/tmp/anDroid-live/$port")
        val callerHome = Files.createTempDirectory("live-lanes-home").toFile()
        val tempRepo = File(callerHome, "repo").apply { File(this, "scripts").mkdirs() }
        val scriptCopy = File(tempRepo, "scripts/live-lanes.sh").apply {
            writeText(script().readText())
            setExecutable(true)
        }
        val envDump = File(callerHome, "gradle-env.txt")
        File(tempRepo, "gradlew").apply {
            writeText(
                """
                #!/usr/bin/env bash
                {
                    echo "LIVE_DAEMON=${'$'}{LIVE_DAEMON:-}"
                    echo "LANE_DAEMON_HOME=${'$'}{LANE_DAEMON_HOME:-}"
                    echo "LANE_DIR=${'$'}{LANE_DIR:-}"
                } >"${envDump.absolutePath}"
                """.trimIndent() + "\n",
            )
            setExecutable(true)
        }
        val out = File(callerHome, "cmd.out")
        plantHostFactory(callerHome)
        val fakeDroid = File(callerHome, "fake-droid").apply {
            writeText("#!/usr/bin/env bash\necho 'WebSocket endpoint: ws://127.0.0.1:$port'\nexec sleep 60\n")
            setExecutable(true)
        }
        val baseEnv = mapOf(
            "HOME" to callerHome.absolutePath,
            "DROID" to fakeDroid.absolutePath,
            "FACTORY_API_KEY" to "synthetic-key",
        )
        try {
            val (startCode, startOut) = run(scriptCopy, baseEnv, out, "start", port)
            assertEquals("start failed: $startOut", 0, startCode)

            val expectedHome = File(laneDir, "home").absolutePath
            for (sameLaneUrl in listOf("ws://127.0.0.1:$port", "ws://localhost:$port/")) {
                val (runCode, runOut) = run(scriptCopy, baseEnv + ("LIVE_DAEMON" to sameLaneUrl), out, "run", port, "*HiddenMessagesLiveTest*")
                assertEquals("run failed for $sameLaneUrl: $runOut", 0, runCode)
                val captured = envDump.readLines().associate { it.substringBefore('=') to it.substringAfter('=') }
                assertEquals("expected inferred LANE_DAEMON_HOME for $sameLaneUrl", expectedHome, captured["LANE_DAEMON_HOME"])
            }

            val otherUrl = "ws://127.0.0.1:$otherPort"
            val (otherCode, otherOut) = run(scriptCopy, baseEnv + ("LIVE_DAEMON" to otherUrl), out, "run", port, "*HiddenMessagesLiveTest*")
            assertEquals("run failed for $otherUrl: $otherOut", 0, otherCode)
            val otherCaptured = envDump.readLines().associate { it.substringBefore('=') to it.substringAfter('=') }
            assertEquals("expected empty LANE_DAEMON_HOME for foreign endpoint $otherUrl", "", otherCaptured["LANE_DAEMON_HOME"])
        } finally {
            runCatching { run(scriptCopy, baseEnv, out, "stop", port) }
            killGroupIfPresent(laneDir)
            laneDir.deleteRecursively()
            callerHome.deleteRecursively()
        }
    }
}
