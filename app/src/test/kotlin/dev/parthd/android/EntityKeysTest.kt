package dev.parthd.android

import androidx.compose.runtime.saveable.SaverScope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class EntityKeysTest {
    private val scope = SaverScope { true }

    @Test
    fun machineIdSaverRoundTripsAndRejectsEmpty() {
        val box = MachineId("box")
        val saved = with(MachineIdSaver) { scope.save(box) }!!
        assertEquals("box", saved)
        assertEquals(box, MachineIdSaver.restore(saved))

        val savedNull = with(MachineIdSaver) { scope.save(null) }!!
        assertEquals("", savedNull)
        assertNull(MachineIdSaver.restore(savedNull))
        assertNull(MachineIdSaver.restore(""))
    }

    @Test
    fun machineIdSetSaverRoundTripsAndDropsEmptyEntries() {
        val ids = linkedSetOf(MachineId("box"), MachineId("laptop"))
        val saved = with(MachineIdSetSaver) { scope.save(ids) }!!
        assertEquals(ids, MachineIdSetSaver.restore(saved))
        assertEquals(setOf(MachineId("box")), MachineIdSetSaver.restore(arrayListOf("box", "")))
        assertEquals(emptySet<MachineId>(), MachineIdSetSaver.restore(arrayListOf()))
    }

    @Test
    fun machineStringMapSaverRoundTripsAndDropsMalformedEntries() {
        val map = mapOf(MachineId("box") to "/repo", MachineId("laptop") to "/work")
        val saved = with(MachineStringMapSaver) { scope.save(map) }!!
        assertEquals(map, MachineStringMapSaver.restore(saved))
        assertEquals(mapOf(MachineId("box") to "/repo"), MachineStringMapSaver.restore(arrayListOf("box", "/repo", "dangling")))
        assertEquals(emptyMap<MachineId, String>(), MachineStringMapSaver.restore(arrayListOf("", "/repo")))
        assertEquals(emptyMap<MachineId, String>(), MachineStringMapSaver.restore(arrayListOf()))
    }

    @Test
    fun requestKeySaverRoundTripsAndRejectsMalformedLists() {
        val key = RequestKey(MachineId("box"), "req-1")
        val saved = with(RequestKeySaver) { scope.save(key) }!!
        assertEquals(key, RequestKeySaver.restore(saved))

        val savedNull = with(RequestKeySaver) { scope.save(null) }!!
        assertNull(RequestKeySaver.restore(savedNull))
        assertNull(RequestKeySaver.restore(arrayListOf("box")))
        assertNull(RequestKeySaver.restore(arrayListOf("", "req-1")))
        assertNull(RequestKeySaver.restore(arrayListOf("box", "req-1", "extra")))
    }

    @Test
    fun folderKeySaverRoundTripsAndRejectsMalformedLists() {
        val key = FolderKey(MachineId("box"), "/repo")
        val saved = with(FolderKeySaver) { scope.save(key) }!!
        assertEquals(key, FolderKeySaver.restore(saved))

        val savedNull = with(FolderKeySaver) { scope.save(null) }!!
        assertNull(FolderKeySaver.restore(savedNull))
        assertNull(FolderKeySaver.restore(arrayListOf("box")))
        assertNull(FolderKeySaver.restore(arrayListOf("", "/repo")))
        assertNull(FolderKeySaver.restore(arrayListOf("box", "/repo", "extra")))
    }
}
