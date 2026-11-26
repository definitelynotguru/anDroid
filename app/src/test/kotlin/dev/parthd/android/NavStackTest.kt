package dev.parthd.android

import androidx.compose.runtime.saveable.SaverScope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class NavStackTest {
    private val s1 = Screen.Session(OpenSession("box", "s1", "First"))
    private val s2 = Screen.Session(OpenSession("box", "s2", "Second"))
    private val mission = Screen.Mission(OpenSession("box", "m1", "Mission"))

    @Test
    fun aHomeTapReplacesEverythingOpen() {
        val stack = NavStack(listOf(Screen.Inbox, s1))
        assertEquals(NavStack(listOf(s2)), stack.fromHome(s2))
        assertEquals(NavStack(listOf(Screen.Settings)), stack.fromHome(Screen.Settings))
    }

    @Test
    fun aHomeTapOnTheScreenAlreadyOpenKeepsIt() {
        val stack = NavStack(listOf(s1))
        assertSame(stack, stack.fromHome(Screen.Session(OpenSession("box", "s1", ""))))
    }

    @Test
    fun aTapInsideOpensOverAndBackReturns() {
        val stack = NavStack(listOf(Screen.Inbox)).push(s1)
        assertEquals(NavStack(listOf(Screen.Inbox, s1)), stack)
        assertEquals(NavStack(listOf(Screen.Inbox)), stack.pop())
        assertEquals(NavStack(), stack.pop().pop())
    }

    @Test
    fun closingTheTopIgnoresTheTitleItLearnedSinceItOpened() {
        val opened = Screen.Session(OpenSession("box", "s1", ""))
        // A Home tap on the open session replaces it with Home's title while its chat stays composed.
        val stack = NavStack(listOf(Screen.Inbox, opened)).fromHome(s1)
        assertEquals(NavStack(), stack.close(opened))
    }

    @Test
    fun closingAScreenThatIsNoLongerOnTopChangesNothing() {
        val stack = NavStack(listOf(s2))
        assertSame(stack, stack.close(s1))
    }

    @Test
    fun aStartedSessionReplacesTheSessionOnTop() {
        assertEquals(NavStack(listOf(Screen.Inbox, s2)), NavStack(listOf(Screen.Inbox, s1)).showSession(s2.open))
    }

    @Test
    fun aStartedSessionOpensOverAnyOtherScreen() {
        assertEquals(NavStack(listOf(Screen.Missions, s2)), NavStack(listOf(Screen.Missions)).showSession(s2.open))
        assertEquals(NavStack(listOf(s2)), NavStack().showSession(s2.open))
    }

    @Test
    fun aNotificationForTheSessionOnTopChangesNothing() {
        val stack = NavStack(listOf(s1))
        assertSame(stack, stack.showSession(OpenSession("box", "s1", "")))
    }

    @Test
    fun aCreatedMissionLandsOverMissionControl() {
        val created = OpenSession("box", "m2", "")
        assertEquals(NavStack(listOf(Screen.Missions, Screen.Mission(created))), NavStack(listOf(Screen.Missions)).landMission(created))
        assertEquals(NavStack(listOf(Screen.Missions, Screen.Mission(created))), NavStack(listOf(Screen.Missions, mission, s1)).landMission(created))
        assertEquals(NavStack(listOf(Screen.Inbox, Screen.Missions, Screen.Mission(created))), NavStack(listOf(Screen.Inbox)).landMission(created))
    }

    @Test
    fun closedByListsTheScreensTheNextStackDropped() {
        val stack = NavStack(listOf(Screen.AllSessions, s1))
        assertEquals(listOf(Screen.AllSessions, s1), stack.closedBy(stack.fromHome(s2)))
        assertEquals(listOf(s1), stack.closedBy(stack.pop()))
        // The session stays open, so its chat is not closed and opened again.
        assertEquals(listOf(Screen.AllSessions), stack.closedBy(stack.fromHome(Screen.Session(OpenSession("box", "s1", "")))))
    }

    @Test
    fun aHomeTapEndsTheChatsAndTheSearchItReplaced() {
        val stack = NavStack(listOf(Screen.AllSessions, mission, s1))
        val ended = ended(stack, stack.fromHome(s2))
        assertEquals(listOf("chat box m1", "chat box s1", "search"), ended.sorted())
    }

    @Test
    fun backFromAWorkerEndsOnlyTheWorkersChat() {
        val stack = NavStack(listOf(Screen.Missions, mission, s1))
        assertEquals(listOf("chat box s1"), ended(stack, stack.pop()))
    }

    @Test
    fun aHomeTapOnAMissionsOwnSessionKeepsItsChat() {
        val stack = NavStack(listOf(Screen.Missions, mission))
        assertEquals(emptyList<String>(), ended(stack, stack.fromHome(Screen.Session(mission.open))))
    }

    @Test
    fun theSessionOnScreenIsTheTopSessionOrMission() {
        assertEquals(mission.open, NavStack(listOf(Screen.Missions, mission)).session)
        assertEquals(s1.open, NavStack(listOf(mission, s1)).session)
        assertNull(NavStack(listOf(mission, Screen.Inbox)).session)
    }

    @Test
    fun leavingAScreenWithNothingOpenEndsNothing() {
        val stack = NavStack(listOf(Screen.Inbox))
        assertEquals(emptyList<String>(), ended(stack, stack.pop()))
    }

    @Test
    fun leavingAWorkstreamEndsItsOrchestratorsChat() {
        val stack = NavStack(listOf(Screen.Workstream("o1", "Lighthouse", "box")))
        assertEquals(listOf("chat box o1"), ended(stack, stack.fromHome(null)))
    }

    @Test
    fun anAgentOpenedOverAWorkstreamKeepsTheOrchestratorsChat() {
        val stack = NavStack(listOf(Screen.Workstream("o1", "Lighthouse", "box")))
        assertEquals(emptyList<String>(), ended(stack, stack.push(Screen.Session(OpenSession("box", "a1", "Lantern agent")))))
    }

    @Test
    fun aWorkstreamOnNoListedMachineEndsNoChat() {
        val stack = NavStack(listOf(Screen.Workstream("o1", "Lighthouse", null)))
        assertEquals(emptyList<String>(), ended(stack, stack.pop()))
    }

    @Test
    fun aHomeTapOnTheOpenWorkstreamKeepsItWhateverTitleItHas() {
        val stack = NavStack(listOf(Screen.Workstream("o1", "Lighthouse", "box")))
        assertSame(stack, stack.fromHome(Screen.Workstream("o1", "Renamed", "box")))
    }

    @Test
    fun aWorkstreamSurvivesSavingWithOrWithoutItsMachine() {
        val stack = NavStack(listOf(Screen.Workstream("o1", "Lighthouse", "box"), Screen.Workstream("o2", "Beacon", null), s1))
        val saved = with(NavStack.Saver) { SaverScope { true }.save(stack) }!!
        assertEquals(stack, NavStack.Saver.restore(saved))
    }

    @Test
    fun aWorkstreamThatLearnsItsMachineEndsThatChatWhenItLeaves() {
        val opened = NavStack(listOf(Screen.Workstream("o1", "Lighthouse", null), s1))
        val learned = opened.learned(Screen.Workstream("o1", "Lighthouse", "box"))
        assertEquals(listOf(Screen.Workstream("o1", "Lighthouse", "box"), s1), learned.screens)
        assertEquals(emptyList<String>(), ended(opened, learned))
        assertEquals(listOf("chat box o1", "chat box s1"), ended(learned, NavStack()))
    }

    private fun ended(from: NavStack, to: NavStack): List<String> {
        val ended = mutableListOf<String>()
        assertSame(to, from.moveTo(to, { machine, session -> ended += "chat $machine $session" }, { ended += "search" }))
        return ended
    }

    @Test
    fun aSheetOpenedBesideAnotherReplacesIt() {
        val sheets = HomeSheets()
        sheets.show(HomeSheet.Account)
        sheets.show(HomeSheet.Machine("box"))
        assertEquals(HomeSheet.Machine("box"), sheets.open)
        assertEquals("box", sheets.machineId)
    }

    @Test
    fun showingASheetReturnsTheOneItReplaced() {
        val sheets = HomeSheets()
        assertNull(sheets.show(HomeSheet.NewMission))
        assertEquals(HomeSheet.NewMission, sheets.show(HomeSheet.Machine("box")))
        assertNull(sheets.show(HomeSheet.Machine("box")))
    }

    @Test
    fun aReplacedSheetCannotCloseItsReplacement() {
        val sheets = HomeSheets(HomeSheet.Machine("box"))
        // The account sheet's dismissal lands after a machine tap in it replaced it.
        sheets.close(HomeSheet.Account)
        assertEquals(HomeSheet.Machine("box"), sheets.open)
        sheets.close(HomeSheet.Machine("box"))
        assertNull(sheets.open)
    }

    @Test
    fun theOpenSheetSurvivesSavingAsStrings() {
        for (sheet in listOf(null, HomeSheet.Account, HomeSheet.Machine("box"), HomeSheet.NewMission)) {
            val saved = with(HomeSheets.Saver) { SaverScope { true }.save(HomeSheets(sheet)) }!!
            assertEquals(sheet, HomeSheets.Saver.restore(saved)?.open)
        }
    }

    @Test
    fun aSidebarTapOnNewSessionEmptiesTheStack() {
        assertEquals(NavStack(), NavStack(listOf(Screen.Inbox, s1)).fromHome(null))
    }

    @Test
    fun theSidebarsStateSurvivesSavingAndEachSizeKeepsItsOwn() {
        val state = SidebarState()
        state.toggle(WindowClass.Compact)
        assertTrue(state.shown(WindowClass.Compact))
        assertTrue("a docked sidebar starts shown", state.shown(WindowClass.Large))
        state.toggle(WindowClass.Expanded)
        assertFalse(state.shown(WindowClass.Large))
        assertTrue("collapsing the docked column leaves the drawer as it was", state.shown(WindowClass.Medium))
        val saved = with(SidebarState.Saver) { SaverScope { true }.save(state) }!!
        val restored = SidebarState.Saver.restore(saved)!!
        assertEquals(true to true, restored.drawerOpen to restored.collapsed)
        restored.closeDrawer()
        assertFalse(restored.shown(WindowClass.Compact))
    }

    @Test
    fun theStackSurvivesSavingAsStrings() {
        val stack = NavStack(listOf(Screen.Inbox, Screen.AllSessions, Screen.Settings, Screen.SettingsGeneral, Screen.SettingsAppearance, Screen.Missions, mission, s1))
        val saved = with(NavStack.Saver) { SaverScope { true }.save(stack) }!!
        assertEquals(stack, NavStack.Saver.restore(saved))
    }
}
