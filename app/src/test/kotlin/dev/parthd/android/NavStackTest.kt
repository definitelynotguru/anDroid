package dev.parthd.android

import androidx.compose.runtime.saveable.SaverScope
import dev.parthd.android.chat.ArchiveEvent
import dev.parthd.android.machines.ConnectionMode
import dev.parthd.android.machines.Kind
import dev.parthd.android.machines.Machine
import dev.parthd.android.machines.MachineStatus
import dev.parthd.android.machines.MachineUi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NavStackTest {
    private val s1 = Screen.Session(OpenSession(MachineId("box"), "s1", "First"))
    private val s2 = Screen.Session(OpenSession(MachineId("box"), "s2", "Second"))
    private val mission = Screen.Mission(OpenSession(MachineId("box"), "m1", "Mission"))

    @Test
    fun aHomeTapReplacesEverythingOpen() {
        val router = NavRouter(NavStack(listOf(Screen.Inbox, s1)))
        router.requestFromHome(s2)
        assertEquals(NavStack(listOf(s2)), router.stack)
        router.requestFromHome(Screen.Settings)
        assertEquals(NavStack(listOf(Screen.Settings)), router.stack)
    }

    @Test
    fun aHomeTapOnTheScreenAlreadyOpenKeepsIt() {
        val router = NavRouter(NavStack(listOf(s1)))
        var guarded = 0
        router.registerLeaveGuard(s1) { guarded++; false }
        assertTrue(router.requestFromHome(Screen.Session(OpenSession(MachineId("box"), "s1", ""))))
        assertEquals(NavStack(listOf(s1)), router.stack)
        assertEquals(0, guarded)
    }

    @Test
    fun aTapInsideOpensOverAndBackReturns() {
        val router = NavRouter(NavStack(listOf(Screen.Inbox)))
        router.requestPush(s1)
        assertEquals(NavStack(listOf(Screen.Inbox, s1)), router.stack)
        router.requestBack()
        assertEquals(NavStack(listOf(Screen.Inbox)), router.stack)
        router.requestBack()
        assertEquals(NavStack(), router.stack)
    }

    @Test
    fun closingTheTopIgnoresTheTitleItLearnedSinceItOpened() {
        val opened = Screen.Session(OpenSession(MachineId("box"), "s1", ""))
        // A Home tap on the open session replaces it with Home's title while its chat stays composed.
        val router = NavRouter(NavStack(listOf(Screen.Inbox, opened)))
        router.requestFromHome(s1)
        router.requestClose(opened)
        assertEquals(NavStack(), router.stack)
    }

    @Test
    fun closingAScreenThatIsNoLongerOnTopChangesNothing() {
        val router = NavRouter(NavStack(listOf(s2)))
        router.requestClose(s1)
        assertEquals(NavStack(listOf(s2)), router.stack)
    }

    @Test
    fun aStartedSessionReplacesTheSessionOnTop() {
        val router = NavRouter(NavStack(listOf(Screen.Inbox, s1)))
        router.requestShowSession(s2.open)
        assertEquals(NavStack(listOf(Screen.Inbox, s2)), router.stack)
    }

    @Test
    fun aStartedSessionOpensOverAnyOtherScreen() {
        val overMissions = NavRouter(NavStack(listOf(Screen.Missions)))
        overMissions.requestShowSession(s2.open)
        assertEquals(NavStack(listOf(Screen.Missions, s2)), overMissions.stack)

        val overHome = NavRouter()
        overHome.requestShowSession(s2.open)
        assertEquals(NavStack(listOf(s2)), overHome.stack)
    }

    @Test
    fun aNotificationForTheSessionOnTopChangesNothing() {
        val router = NavRouter(NavStack(listOf(s1)))
        var guarded = 0
        router.registerLeaveGuard(s1) { guarded++; false }
        assertTrue(router.requestShowSession(OpenSession(MachineId("box"), "s1", "")))
        assertEquals(NavStack(listOf(s1)), router.stack)
        assertEquals(0, guarded)
    }

    @Test
    fun aCreatedMissionLandsOverMissionControl() {
        val created = OpenSession(MachineId("box"), "m2", "")
        val fromMissions = NavRouter(NavStack(listOf(Screen.Missions)))
        fromMissions.requestLandMission(created)
        assertEquals(NavStack(listOf(Screen.Missions, Screen.Mission(created))), fromMissions.stack)

        val fromWorker = NavRouter(NavStack(listOf(Screen.Missions, mission, s1)))
        fromWorker.requestLandMission(created)
        assertEquals(NavStack(listOf(Screen.Missions, Screen.Mission(created))), fromWorker.stack)

        val fromInbox = NavRouter(NavStack(listOf(Screen.Inbox)))
        fromInbox.requestLandMission(created)
        assertEquals(NavStack(listOf(Screen.Inbox, Screen.Missions, Screen.Mission(created))), fromInbox.stack)
    }

    @Test
    fun aHomeTapEndsTheChatsAndTheSearchItReplaced() {
        val ended = mutableListOf<String>()
        val router = routerWith(listOf(Screen.AllSessions, mission, s1), ended)
        router.requestFromHome(s2)
        assertEquals(listOf("chat box m1", "chat box s1", "search"), ended.sorted())
    }

    @Test
    fun aHomeTapOnTheTopSessionKeepsItsChatAndClearsReplacedScreens() {
        val ended = mutableListOf<String>()
        val router = routerWith(listOf(Screen.AllSessions, s1), ended)
        router.requestFromHome(Screen.Session(OpenSession(MachineId("box"), "s1", "")))
        assertEquals(listOf("search"), ended)
    }

    @Test
    fun backFromAWorkerEndsOnlyTheWorkersChat() {
        val ended = mutableListOf<String>()
        val router = routerWith(listOf(Screen.Missions, mission, s1), ended)
        router.requestBack()
        assertEquals(listOf("chat box s1"), ended)
    }

    @Test
    fun aHomeTapOnAMissionsOwnSessionKeepsItsChat() {
        val ended = mutableListOf<String>()
        val router = routerWith(listOf(Screen.Missions, mission), ended)
        router.requestFromHome(Screen.Session(mission.open))
        assertEquals(emptyList<String>(), ended)
    }

    @Test
    fun theSessionOnScreenIsTheTopSessionOrMission() {
        assertEquals(mission.open, NavStack(listOf(Screen.Missions, mission)).session)
        assertEquals(s1.open, NavStack(listOf(mission, s1)).session)
        assertNull(NavStack(listOf(mission, Screen.Inbox)).session)
    }

    @Test
    fun leavingAScreenWithNothingOpenEndsNothing() {
        val ended = mutableListOf<String>()
        val router = routerWith(listOf(Screen.Inbox), ended)
        router.requestBack()
        assertEquals(emptyList<String>(), ended)
    }

    @Test
    fun leavingAWorkstreamEndsItsOrchestratorsChat() {
        val ended = mutableListOf<String>()
        val router = routerWith(listOf(Screen.Workstream("o1", "Lighthouse", MachineId("box"))), ended)
        router.requestFromHome(null)
        assertEquals(listOf("chat box o1"), ended)
    }

    @Test
    fun anAgentOpenedOverAWorkstreamKeepsTheOrchestratorsChat() {
        val ended = mutableListOf<String>()
        val router = routerWith(listOf(Screen.Workstream("o1", "Lighthouse", MachineId("box"))), ended)
        router.requestPush(Screen.Session(OpenSession(MachineId("box"), "a1", "Lantern agent")))
        assertEquals(emptyList<String>(), ended)
    }

    @Test
    fun aWorkstreamOnNoListedMachineEndsNoChat() {
        val ended = mutableListOf<String>()
        val router = routerWith(listOf(Screen.Workstream("o1", "Lighthouse", null)), ended)
        router.requestBack()
        assertEquals(emptyList<String>(), ended)
    }

    @Test
    fun aHomeTapOnTheOpenWorkstreamKeepsItWhateverTitleItHas() {
        val router = NavRouter(NavStack(listOf(Screen.Workstream("o1", "Lighthouse", MachineId("box")))))
        router.requestFromHome(Screen.Workstream("o1", "Renamed", MachineId("box")))
        assertEquals(NavStack(listOf(Screen.Workstream("o1", "Lighthouse", MachineId("box")))), router.stack)
    }

    @Test
    fun aWorkstreamSurvivesSavingWithOrWithoutItsMachine() {
        val stack = NavStack(listOf(Screen.Workstream("o1", "Lighthouse", MachineId("box")), Screen.Workstream("o2", "Beacon", null), s1))
        val saved = with(NavRouter.Saver) { SaverScope { true }.save(NavRouter(stack)) }!!
        assertEquals(stack, NavRouter.Saver.restore(saved)?.stack)
    }

    @Test
    fun aWorkstreamThatLearnsItsMachineEndsThatChatWhenItLeaves() {
        val ended = mutableListOf<String>()
        val router = routerWith(listOf(Screen.Workstream("o1", "Lighthouse", null), s1), ended)
        router.learned(Screen.Workstream("o1", "Lighthouse", MachineId("box")))
        assertEquals(listOf(Screen.Workstream("o1", "Lighthouse", MachineId("box")), s1), router.screens)
        assertEquals(emptyList<String>(), ended)
        router.requestFromHome(null)
        assertEquals(listOf("chat box o1", "chat box s1"), ended)
    }

    @Test
    fun everyTransitionThatDropsAGuardedScreenConsultsItsLeaveGuard() {
        val created = OpenSession(MachineId("box"), "m2", "")
        val cases = listOf<Pair<String, (NavRouter) -> Boolean>>(
            "back" to { it.requestBack() },
            "close" to { it.requestClose(s1) },
            "fromHome" to { it.requestFromHome(Screen.Settings) },
            "showSession" to { it.requestShowSession(s2.open) },
            "landMission" to { it.requestLandMission(created) },
            "logOut" to { it.requestLogOut() },
        )
        for ((name, action) in cases) {
            val ended = mutableListOf<String>()
            var signedOut = 0
            val router = NavRouter(
                initial = NavStack(listOf(Screen.Missions, mission, s1)),
                closeChat = { m, s -> ended += "chat ${m.value} $s" },
                onLogOut = { signedOut++ },
            )
            var asks = 0
            router.registerLeaveGuard(s1) { asks++; false }

            assertFalse("$name must pause at the leave guard", action(router))
            assertEquals(1, asks)
            assertEquals(listOf(Screen.Missions, mission, s1), router.screens)
            assertTrue(ended.isEmpty())
            assertEquals(0, signedOut)

            assertTrue("$name must commit on proceedHeld", router.proceedHeld())
            assertNull(router.pending)
            assertFalse("$name must leave s1 once approved", s1 in router.screens)
            assertTrue("$name must close s1 chat", "chat box s1" in ended)
            if (name == "logOut") assertEquals(1, signedOut)
        }
    }

    @Test
    fun requestPushFromAGuardedScreenConsultsItsLeaveGuardAndHoldsMove() {
        val ended = mutableListOf<String>()
        val router = routerWith(listOf(Screen.Inbox, s1), ended)
        var asks = 0
        router.registerLeaveGuard(s1) { asks++; false }

        assertFalse(router.requestPush(s2))
        assertEquals(1, asks)
        assertEquals(PendingMove.Push(s2), router.pending)
        assertEquals(listOf(Screen.Inbox, s1), router.screens)
        assertTrue(ended.isEmpty())

        // Pushing the screen already on top while a move is held keeps pending intact without duplicating top.
        assertTrue(router.requestPush(s1))
        assertEquals(PendingMove.Push(s2), router.pending)
        assertEquals(listOf(Screen.Inbox, s1), router.screens)

        assertTrue(router.proceedHeld())
        assertNull(router.pending)
        assertEquals(listOf(Screen.Inbox, s1, s2), router.screens)
        assertTrue(ended.isEmpty())
    }

    @Test
    fun clearingAnUnloadedMachineSheetRunsOnCommittedNavigationOnly() {
        val sheets = HomeSheets(HomeSheet.Machine(MachineId("box")))
        var loadedMachines = emptySet<MachineId>()
        val router = NavRouter(
            initial = NavStack(listOf(Screen.Inbox, s1)),
            onNavigate = { sheets.clearUnloaded { it in loadedMachines } },
        )
        router.registerLeaveGuard(s1) { false }

        assertFalse(router.requestBack())
        assertEquals(HomeSheet.Machine(MachineId("box")), sheets.open)

        assertTrue(router.proceedHeld())
        assertNull(sheets.open)

        sheets.show(HomeSheet.Machine(MachineId("box")))
        loadedMachines = setOf(MachineId("box"))
        assertTrue(router.requestBack())
        assertEquals(HomeSheet.Machine(MachineId("box")), sheets.open)

        sheets.show(HomeSheet.Account)
        assertTrue(router.requestFromHome(Screen.Settings))
        assertEquals(HomeSheet.Account, sheets.open)
    }

    @Test
    fun aNonLeavingRequestKeepsAHeldMoveIntact() {
        val ended = mutableListOf<String>()
        val router = routerWith(listOf(Screen.Inbox, s1), ended)
        router.registerLeaveGuard(s1) { false }

        assertFalse(router.requestFromHome(s2))
        assertEquals(PendingMove.FromHome(s2), router.pending)

        assertTrue(router.requestShowSession(OpenSession(MachineId("box"), "s1", "")))
        assertEquals(PendingMove.FromHome(s2), router.pending)

        assertTrue(router.requestFromHome(Screen.Session(OpenSession(MachineId("box"), "s1", ""))))
        assertEquals(listOf(Screen.Inbox, s1), router.screens)
        assertEquals(PendingMove.FromHome(s2), router.pending)

        assertTrue(router.requestFromHome(s1))
        assertEquals(PendingMove.FromHome(s2), router.pending)

        assertTrue(router.proceedHeld())
        assertEquals(listOf(s2), router.screens)
        assertEquals(listOf("chat box s1"), ended)
    }

    @Test
    fun aNonLeavingTapWhileBackIsHeldKeepsTheReturnStack() {
        val ended = mutableListOf<String>()
        val router = routerWith(listOf(Screen.Inbox, s1), ended)
        router.registerLeaveGuard(s1) { false }

        assertFalse(router.requestBack())
        assertEquals(PendingMove.Back, router.pending)

        assertTrue(router.requestFromHome(s1))
        assertEquals(listOf(Screen.Inbox, s1), router.screens)
        assertEquals(PendingMove.Back, router.pending)

        assertTrue(router.proceedHeld())
        assertEquals(listOf(Screen.Inbox), router.screens)
        assertEquals(listOf("chat box s1"), ended)
    }

    @Test
    fun chatSheetSaverPreservesEverySheetKind() {
        val sheets = listOf(
            null,
            dev.parthd.android.chat.ChatSheet.Settings,
            dev.parthd.android.chat.ChatSheet.Picker(dev.parthd.android.chat.ComposerPicker.Model),
            dev.parthd.android.chat.ChatSheet.Context,
            dev.parthd.android.chat.ChatSheet.Plan,
            dev.parthd.android.chat.ChatSheet.Session(dev.parthd.android.chat.SessionSheet.Rename),
            dev.parthd.android.chat.ChatSheet.Rewind("msg-1"),
            dev.parthd.android.chat.ChatSheet.GitActions,
            dev.parthd.android.chat.ChatSheet.OpenPanel,
            dev.parthd.android.chat.ChatSheet.ExitQuestion("req-1"),
        )
        for (sheet in sheets) {
            val saved = with(dev.parthd.android.chat.ChatSheet.Saver) { SaverScope { true }.save(sheet) }!!
            assertEquals(sheet, dev.parthd.android.chat.ChatSheet.Saver.restore(saved))
        }
    }

    @Test
    fun cancellingAHeldMoveClearsPendingWithoutLeaving() {
        val ended = mutableListOf<String>()
        val router = routerWith(listOf(Screen.Inbox, s1), ended)
        router.registerLeaveGuard(s1) { false }
        assertFalse(router.requestFromHome(Screen.Settings))
        router.cancelHeld()
        assertNull(router.pending)
        assertFalse(router.proceedHeld())
        assertEquals(listOf(Screen.Inbox, s1), router.screens)
        assertTrue(ended.isEmpty())
    }

    @Test
    fun routerSaverPreservesStackAndEveryPendingMove() {
        val moves = listOf(
            null,
            PendingMove.Back,
            PendingMove.Push(s2),
            PendingMove.Close(s1, refreshSessions = true),
            PendingMove.RemoveSession(SessionKey(MachineId("box"), "s1"), refreshSessions = true),
            PendingMove.FromHome(null),
            PendingMove.FromHome(Screen.Settings),
            PendingMove.ShowSession(s2.open),
            PendingMove.LandMission(mission.open, closeOrigin = null),
            PendingMove.LandMission(mission.open, closeOrigin = s1),
            PendingMove.LogOut,
        )
        val stack = NavStack(listOf(Screen.Inbox, s1))
        for (move in moves) {
            val router = NavRouter(stack, move, initialArchiveEventId = 7L, initialArchiveEventEpoch = 42L)
            val saved = with(NavRouter.Saver) { SaverScope { true }.save(router) }!!
            val restored = NavRouter.Saver.restore(saved)!!
            assertEquals(stack, restored.stack)
            assertEquals(move, restored.pending)
            assertEquals(42L, restored.lastReconciledArchiveEpoch)
            assertEquals(7L, restored.lastReconciledArchiveId)
        }
    }

    @Test
    fun routerSaverDropsSavedSessionsAndMovesWithBlankMachineIds() {
        val badSession = Screen.Session(OpenSession(MachineId("blank-1"), "s1", "Bad"))
        val badMission = Screen.Mission(OpenSession(MachineId("blank-2"), "m1", "Bad"))
        val router = NavRouter(
            NavStack(listOf(Screen.Inbox, badSession, badMission, s1)),
            PendingMove.ShowSession(OpenSession(MachineId("blank-3"), "s2", "Bad")),
        )
        val saved = ArrayList(
            with(NavRouter.Saver) { SaverScope { true }.save(router) }!!.map { token ->
                when (token) {
                    "blank-1", "blank-3" -> ""
                    "blank-2" -> "  "
                    else -> token
                }
            },
        )
        val restored = NavRouter.Saver.restore(saved)!!
        assertEquals(NavStack(listOf(Screen.Inbox, s1)), restored.stack)
        assertNull(restored.pending)
    }

    @Test
    fun routerSaverDropsSavedSessionsAndMovesWithBlankSessionIds() {
        val badSession = Screen.Session(OpenSession(MachineId("box"), "", "Bad"))
        val badMission = Screen.Mission(OpenSession(MachineId("box"), "   ", "Bad"))
        val router = NavRouter(
            NavStack(listOf(Screen.Inbox, badSession, badMission, s1)),
            PendingMove.ShowSession(OpenSession(MachineId("box"), "", "Bad")),
        )
        val saved = with(NavRouter.Saver) { SaverScope { true }.save(router) }!!
        val restored = NavRouter.Saver.restore(saved)!!
        assertEquals(NavStack(listOf(Screen.Inbox, s1)), restored.stack)
        assertNull(restored.pending)
    }

    private fun routerWith(screens: List<Screen>, ended: MutableList<String>) = NavRouter(
        initial = NavStack(screens),
        closeChat = { machine, session -> ended += "chat ${machine.value} $session" },
        clearSearch = { ended += "search" },
    )

    @Test
    fun aSheetOpenedBesideAnotherReplacesIt() {
        val sheets = HomeSheets()
        sheets.show(HomeSheet.Account)
        sheets.show(HomeSheet.Machine(MachineId("box")))
        assertEquals(HomeSheet.Machine(MachineId("box")), sheets.open)
        assertEquals(MachineId("box"), sheets.machineId)
    }

    @Test
    fun showingASheetReturnsTheOneItReplaced() {
        val sheets = HomeSheets()
        assertNull(sheets.show(HomeSheet.NewMission))
        assertEquals(HomeSheet.NewMission, sheets.show(HomeSheet.Machine(MachineId("box"))))
        assertNull(sheets.show(HomeSheet.Machine(MachineId("box"))))
    }

    @Test
    fun aReplacedSheetCannotCloseItsReplacement() {
        val sheets = HomeSheets(HomeSheet.Machine(MachineId("box")))
        // The account sheet's dismissal lands after a machine tap in it replaced it.
        sheets.close(HomeSheet.Account)
        assertEquals(HomeSheet.Machine(MachineId("box")), sheets.open)
        sheets.close(HomeSheet.Machine(MachineId("box")))
        assertNull(sheets.open)
    }

    @Test
    fun theOpenSheetSurvivesSavingAsStrings() {
        val actions = HomeSheet.SessionActions(OpenSession(MachineId("box"), "s-1", "Fix CI"))
        for (sheet in listOf(null, HomeSheet.Account, HomeSheet.Machine(MachineId("box")), HomeSheet.NewMission, actions)) {
            val saved = with(HomeSheets.Saver) { SaverScope { true }.save(HomeSheets(sheet)) }!!
            assertEquals(sheet, HomeSheets.Saver.restore(saved)?.open)
        }
        assertEquals(HomeSheet.Machine(MachineId("box")), HomeSheets.Saver.restore(arrayListOf("machine", "box"))?.open)
        assertNull(HomeSheets.Saver.restore(arrayListOf("machine", ""))?.open)
        assertNull(HomeSheets.Saver.restore(arrayListOf("machine"))?.open)
        assertNull(HomeSheets.Saver.restore(arrayListOf("session actions", "", "s-1", "Fix CI"))?.open)
        assertNull(HomeSheets.Saver.restore(arrayListOf("session actions", "box", "", "Fix CI"))?.open)
        assertNull(HomeSheets.Saver.restore(arrayListOf("session actions", "box"))?.open)
    }

    @Test
    fun aSidebarTapOnNewSessionEmptiesTheStack() {
        val router = NavRouter(NavStack(listOf(Screen.Inbox, s1)))
        router.requestFromHome(null)
        assertEquals(NavStack(), router.stack)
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
        val stack = NavStack(listOf(Screen.Inbox, Screen.AllSessions, Screen.Automations, Screen.Settings, Screen.SettingsGeneral, Screen.SettingsAppearance, Screen.Missions, mission, s1))
        val saved = with(NavRouter.Saver) { SaverScope { true }.save(NavRouter(stack)) }!!
        assertEquals(stack, NavRouter.Saver.restore(saved)?.stack)
    }

    @Test
    fun openConnectionSettingsOpensMachineSheetWhenListedAndFallsBackToSettings() {
        val machines = listOf(
            MachineUi(Machine(MachineId("box"), "Workstation", Kind.BYOM, "", "", emptyList(), null, ConnectionMode.RELAY), MachineStatus.Offline),
        )
        val sheets = HomeSheets()
        val router = NavRouter(NavStack(listOf(s1)))

        openConnectionSettings(MachineId("box"), machines, sheets::show) { router.requestPush(Screen.Settings) }
        assertEquals(HomeSheet.Machine(MachineId("box")), sheets.open)
        assertEquals(NavStack(listOf(s1)), router.stack)

        openConnectionSettings(MachineId("missing"), machines, sheets::show) { router.requestPush(Screen.Settings) }
        assertEquals(HomeSheet.Machine(MachineId("box")), sheets.open)
        assertEquals(NavStack(listOf(s1, Screen.Settings)), router.stack)
    }

    @Test
    fun requestRemoveSessionPrunesTopAndBuriedRoutesAcrossSessionAndMissionStacks() {
        val ended = mutableListOf<String>()
        var refreshes = 0
        val router = NavRouter(
            initial = NavStack(listOf(s1, Screen.Settings)),
            closeChat = { machine, session -> ended += "chat ${machine.value} $session" },
            onRefreshSessions = { refreshes++ },
        )

        assertTrue(router.requestRemoveSession(SessionKey(MachineId("box"), "s1"), refreshSessions = true))
        assertEquals(NavStack(listOf(Screen.Settings)), router.stack)
        assertEquals(listOf("chat box s1"), ended)
        assertEquals(1, refreshes)

        val missionEnded = mutableListOf<String>()
        val missionRouter = NavRouter(
            initial = NavStack(listOf(Screen.Missions, mission, s1)),
            closeChat = { machine, session -> missionEnded += "chat ${machine.value} $session" },
        )
        assertTrue(missionRouter.requestRemoveSession(SessionKey(MachineId("box"), "m1")))
        assertEquals(NavStack(listOf(Screen.Missions, s1)), missionRouter.stack)
        assertEquals(listOf("chat box m1"), missionEnded)

        val guardedEnded = mutableListOf<String>()
        val guarded = NavRouter(
            initial = NavStack(listOf(s1, s2)),
            closeChat = { machine, session -> guardedEnded += "chat ${machine.value} $session" },
        )
        guarded.registerLeaveGuard(s2) { false }
        assertFalse(guarded.requestBack())
        assertEquals(PendingMove.Back, guarded.pending)
        assertTrue(guarded.requestRemoveSession(SessionKey(MachineId("box"), "s1")))
        assertEquals(NavStack(listOf(s2)), guarded.stack)
        assertEquals(PendingMove.Back, guarded.pending)
        assertEquals(listOf("chat box s1"), guardedEnded)

        assertFalse(guarded.requestRemoveSession(SessionKey(MachineId("box"), "s2"), refreshSessions = true))
        assertEquals(PendingMove.RemoveSession(SessionKey(MachineId("box"), "s2"), refreshSessions = true), guarded.pending)
        assertTrue(guarded.proceedHeld())
        assertEquals(NavStack(), guarded.stack)
        assertEquals(listOf("chat box s1", "chat box s2"), guardedEnded)
    }

    @Test
    fun routerSaverDropsRemoveSessionPendingMoveWithBlankIds() {
        val router = NavRouter(
            NavStack(listOf(Screen.Inbox)),
            PendingMove.RemoveSession(SessionKey(MachineId("blank-m"), "s1"), refreshSessions = true),
        )
        val blankMachine = ArrayList(
            with(NavRouter.Saver) { SaverScope { true }.save(router) }!!.map { if (it == "blank-m") "" else it },
        )
        assertNull(NavRouter.Saver.restore(blankMachine)!!.pending)

        val blankSession = ArrayList(
            with(NavRouter.Saver) { SaverScope { true }.save(router) }!!.map { if (it == "s1") "   " else it },
        )
        assertNull(NavRouter.Saver.restore(blankSession)!!.pending)
    }

    @Test
    fun archivingAnOrchestratorPrunesMatchingWorkstreamRoutesTopBuriedAndAfterLearningMachine() {
        val ended = mutableListOf<String>()
        val ws = Screen.Workstream("o1", "Lighthouse", MachineId("box"))
        val otherWs = Screen.Workstream("o2", "Beacon", MachineId("box"))
        val agent = Screen.Session(OpenSession(MachineId("box"), "a1", "Lantern agent"))
        val router = routerWith(listOf(otherWs, ws, agent), ended)

        val event = listOf(ArchiveEvent(1L, SessionKey(MachineId("box"), "o1")))
        router.reconcileArchiveEvents(10L, event)
        assertEquals(NavStack(listOf(otherWs, agent)), router.stack)
        assertEquals(listOf("chat box o1"), ended)

        val unresolvedEnded = mutableListOf<String>()
        val unresolved = routerWith(listOf(Screen.Workstream("o1", "Lighthouse", null)), unresolvedEnded)
        unresolved.reconcileArchiveEvents(10L, event)
        assertEquals(NavStack(), unresolved.stack)
        assertEquals(emptyList<String>(), unresolvedEnded)

        val otherMachineEnded = mutableListOf<String>()
        val otherMachine = routerWith(listOf(Screen.Workstream("o1", "Lighthouse", MachineId("other"))), otherMachineEnded)
        otherMachine.reconcileArchiveEvents(10L, event)
        assertEquals(1, otherMachine.screens.size)
        assertEquals(emptyList<String>(), otherMachineEnded)
    }

    @Test
    fun archiveEventCursorPrunesAcrossRotationWithoutPruningLaterReopen() {
        val key = SessionKey(MachineId("box"), "s1")
        val oldEpoch = 100L
        val newEpoch = 200L
        val beforeRotation = NavRouter(
            NavStack(listOf(Screen.Inbox, s1)),
            initialArchiveEventId = 0L,
            initialArchiveEventEpoch = oldEpoch,
        )
        val saved = with(NavRouter.Saver) { SaverScope { true }.save(beforeRotation) }!!

        val closed = mutableListOf<String>()
        val restored = NavRouter.Saver.restore(saved)!!.apply {
            bind(closeChat = { m, s -> closed += "${m.value}:$s" })
        }
        val events = listOf(ArchiveEvent(1L, key))
        restored.reconcileArchiveEvents(oldEpoch, events)
        assertEquals(NavStack(listOf(Screen.Inbox)), restored.stack)
        assertEquals(listOf("box:s1"), closed)
        assertEquals(oldEpoch, restored.lastReconciledArchiveEpoch)
        assertEquals(1L, restored.lastReconciledArchiveId)

        restored.requestPush(s1)
        restored.reconcileArchiveEvents(oldEpoch, events)
        assertEquals(NavStack(listOf(Screen.Inbox, s1)), restored.stack)

        val freshWindow = NavRouter(
            NavStack(listOf(s1)),
            initialArchiveEventId = events.last().id,
            initialArchiveEventEpoch = oldEpoch,
        )
        freshWindow.reconcileArchiveEvents(oldEpoch, events)
        assertEquals(NavStack(listOf(s1)), freshWindow.stack)

        val savedFromDeadProcess = with(NavRouter.Saver) {
            SaverScope { true }.save(
                NavRouter(NavStack(listOf(s1)), initialArchiveEventId = 1L, initialArchiveEventEpoch = oldEpoch),
            )
        }!!
        val afterProcessDeath = NavRouter.Saver.restore(savedFromDeadProcess)!!
        assertEquals(oldEpoch, afterProcessDeath.lastReconciledArchiveEpoch)
        assertEquals(1L, afterProcessDeath.lastReconciledArchiveId)
        afterProcessDeath.reconcileArchiveEvents(newEpoch, events)
        assertEquals(NavStack(), afterProcessDeath.stack)
        assertEquals(newEpoch, afterProcessDeath.lastReconciledArchiveEpoch)
        assertEquals(1L, afterProcessDeath.lastReconciledArchiveId)
    }
}
