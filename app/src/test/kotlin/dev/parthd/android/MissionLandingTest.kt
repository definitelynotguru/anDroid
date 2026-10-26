package dev.parthd.android

import org.junit.Assert.assertEquals
import org.junit.Test

class MissionLandingTest {
    private val origin = MissionOrigin("box", "s1", "/repo")

    @Test
    fun aMissionStartedFromASessionOpensAndClosesThatSession() {
        assertEquals(MissionLanding.OpenAndCloseOrigin, missionLanding(sheetOpen = true, origin, OpenSession("box", "s1", "")))
    }

    @Test
    fun aMissionStartedFromTheListOpens() {
        assertEquals(MissionLanding.Open, missionLanding(sheetOpen = true, origin = null, onScreen = null))
        assertEquals(MissionLanding.Open, missionLanding(sheetOpen = true, origin, OpenSession("box", "other", "")))
    }

    @Test
    fun aMissionWhoseSheetWasDismissedIsOnlyListed() {
        assertEquals(MissionLanding.ListOnly, missionLanding(sheetOpen = false, origin, OpenSession("box", "s1", "")))
        assertEquals(MissionLanding.ListOnly, missionLanding(sheetOpen = false, origin = null, onScreen = null))
    }

    @Test
    fun anOpenedMissionOpensOverANewEntryOfMissionControl() {
        val created = OpenSession("box", "m1", "")
        assertEquals(MissionsNav(open = true, entry = 4, mission = created), MissionsNav(open = false, entry = 3, mission = null).landed(MissionLanding.Open, created))
        assertEquals(MissionsNav(open = true, entry = 4, mission = created), MissionsNav(open = false, entry = 3, mission = null).landed(MissionLanding.OpenAndCloseOrigin, created))
    }

    @Test
    fun anOnlyListedMissionStillStartsMissionControlAtTheNewest() {
        val created = OpenSession("box", "m1", "")
        assertEquals(MissionsNav(open = true, entry = 4, mission = null), MissionsNav(open = true, entry = 3, mission = null).landed(MissionLanding.ListOnly, created))
    }
}
