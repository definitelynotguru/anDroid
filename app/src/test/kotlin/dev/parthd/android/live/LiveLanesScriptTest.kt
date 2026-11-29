package dev.parthd.android.live

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.TimeUnit

class LiveLanesScriptTest {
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
        val laneId = "test-${UUID.randomUUID()}"
        val laneDir = File("/tmp/anDroid-live/$laneId")
        val callerHome = Files.createTempDirectory("live-lanes-home").toFile()
        val probe = File(callerHome, "probe.txt")
        val out = File(callerHome, "cmd.out")
        val hostFactory = File(callerHome, ".factory").apply { mkdirs() }
        File(hostFactory, "hooks.json").writeText("""{"hooks":{"SessionStart":[]}}""")
        File(hostFactory, "settings.json").writeText("""{"model":"host-only"}""")
        File(hostFactory, "auth.v2.keyring").writeText("synthetic-keyring-entry")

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
            assertTrue("auth file was not copied into the lane daemon HOME: $entries", "auth.v2.keyring" in entries)
            assertEquals("synthetic-keyring-entry", File(daemonHome, ".factory/auth.v2.keyring").readText())

            val (stopCode, stopOut) = run(script, env, out, "stop", laneId)
            assertEquals("stop failed: $stopOut", 0, stopCode)
            assertFalse("copied auth file remained after stop", File(daemonHome, ".factory/auth.v2.keyring").exists())
        } finally {
            runCatching { run(script, env, out, "stop", laneId) }
            laneDir.deleteRecursively()
            callerHome.deleteRecursively()
        }
    }
}
