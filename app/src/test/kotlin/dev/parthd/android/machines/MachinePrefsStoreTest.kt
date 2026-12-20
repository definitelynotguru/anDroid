package dev.parthd.android.machines

import dev.parthd.android.MachineId

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class MachinePrefsStoreTest {
    private val context: Context = ApplicationProvider.getApplicationContext()

    @Test
    fun aSavedConnectionModeAndAddressAreOnDiskWhenSaveReturns() {
        val writes = mutableListOf<String>()
        val recordingContext = object : ContextWrapper(context) {
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
                val prefs = super.getSharedPreferences(name, mode)
                return object : SharedPreferences by prefs {
                    override fun edit(): SharedPreferences.Editor {
                        val editor = prefs.edit()
                        return object : SharedPreferences.Editor by editor {
                            override fun commit(): Boolean {
                                writes += "commit"
                                return editor.commit()
                            }

                            override fun apply() {
                                writes += "apply"
                                editor.apply()
                            }
                        }
                    }
                }
            }
        }
        val store = MachinePrefsStore(recordingContext)
        store.save(MachineId("machine-1"), MachinePrefs(ConnectionMode.DIRECT, "ws://box.local:47125"))

        assertEquals(listOf("commit"), writes)
        val dir = File(context.dataDir, "shared_prefs")
        val name = "reborn-${System.nanoTime()}"
        File(dir, "machines.xml").takeIf { it.exists() }?.copyTo(File(dir, "$name.xml"))
        val fromDisk = context.getSharedPreferences(name, Context.MODE_PRIVATE)
        assertEquals("DIRECT", fromDisk.getString("machine-1.mode", null))
        assertEquals("ws://box.local:47125", fromDisk.getString("machine-1.direct", null))
        assertEquals(mapOf(MachineId("machine-1") to MachinePrefs(ConnectionMode.DIRECT, "ws://box.local:47125")), store.load())
    }

    @Test
    fun anEmptyMachineIdInPrefsIsSkippedWithoutThrowing() {
        context.getSharedPreferences("machines", Context.MODE_PRIVATE).edit()
            .clear()
            .putString(".mode", ConnectionMode.DIRECT.name)
            .putString(".direct", "ws://bad.local:47125")
            .putString("machine-1.mode", ConnectionMode.DIRECT.name)
            .putString("machine-1.direct", "ws://box.local:47125")
            .commit()

        assertEquals(
            mapOf(MachineId("machine-1") to MachinePrefs(ConnectionMode.DIRECT, "ws://box.local:47125")),
            MachinePrefsStore(context).load(),
        )
    }
}
