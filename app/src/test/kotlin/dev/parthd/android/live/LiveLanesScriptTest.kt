package dev.parthd.android.live

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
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
        val laneId = "test-${UUID.randomUUID()}"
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
        val laneId = "test-${UUID.randomUUID()}"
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
        val laneId = "test-${UUID.randomUUID()}"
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
        val laneId = "test-${UUID.randomUUID()}"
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
        val env = mapOf("HOME" to callerHome.absolutePath, "DROID" to fakeDroid.absolutePath)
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
        val laneId = "test-${UUID.randomUUID()}"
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
}
