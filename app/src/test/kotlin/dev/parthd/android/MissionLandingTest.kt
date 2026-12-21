package dev.parthd.android

import androidx.compose.runtime.saveable.SaverScope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MissionLandingTest {
    private val origin = MissionOrigin(MachineId("box"), "s1", "/repo")

    @Test
    fun aMissionStartedFromASessionOpensAndClosesThatSession() {
        assertEquals(MissionLanding.OpenAndCloseOrigin, missionLanding(sheetOpen = true, origin, OpenSession(MachineId("box"), "s1", "")))
    }

    @Test
    fun aMissionStartedFromTheListOpens() {
        assertEquals(MissionLanding.Open, missionLanding(sheetOpen = true, origin = null, onScreen = null))
        assertEquals(MissionLanding.Open, missionLanding(sheetOpen = true, origin, OpenSession(MachineId("box"), "other", "")))
    }

    @Test
    fun aMissionWhoseSheetWasDismissedIsOnlyListed() {
        assertEquals(MissionLanding.ListOnly, missionLanding(sheetOpen = false, origin, OpenSession(MachineId("box"), "s1", "")))
        assertEquals(MissionLanding.ListOnly, missionLanding(sheetOpen = false, origin = null, onScreen = null))
    }

    @Test
    fun missionOriginSaverRoundTripsAndDropsMalformedSavedState() {
        val scope = SaverScope { true }
        val saved = with(MissionOrigin.Saver) { scope.save(origin) }!!
        assertEquals(origin, MissionOrigin.Saver.restore(saved))

        val withoutCwd = MissionOrigin(MachineId("box"), "s1", null)
        val savedWithoutCwd = with(MissionOrigin.Saver) { scope.save(withoutCwd) }!!
        assertEquals(withoutCwd, MissionOrigin.Saver.restore(savedWithoutCwd))

        assertNull(with(MissionOrigin.Saver) { scope.save(null) })
        assertNull(MissionOrigin.Saver.restore(arrayListOf("", "s1", "/repo")))
        assertNull(MissionOrigin.Saver.restore(arrayListOf("box")))
        assertNull(MissionOrigin.Saver.restore(arrayListOf()))
    }
}
