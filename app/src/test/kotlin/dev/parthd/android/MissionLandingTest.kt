package dev.parthd.android

import org.junit.Assert.assertEquals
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
}
