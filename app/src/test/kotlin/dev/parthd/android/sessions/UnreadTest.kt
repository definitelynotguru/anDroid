package dev.parthd.android.sessions

import dev.parthd.android.SessionKey

import dev.parthd.android.MachineId

import androidx.test.core.app.ApplicationProvider
import dev.parthd.android.sessions.SessionStatus.Idle
import dev.parthd.android.sessions.SessionStatus.Unread
import dev.parthd.android.sessions.SessionStatus.WaitingForYou
import dev.parthd.android.sessions.SessionStatus.Working
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.util.concurrent.CountDownLatch

@RunWith(RobolectricTestRunner::class)
class UnreadTest {
    private val thread = Dispatchers.Default.limitedParallelism(1)
    private val scope = CoroutineScope(SupervisorJob() + thread)

    @After
    fun tearDown() = scope.cancel()

    private fun session(id: String = "s1", status: SessionStatus, machine: String = "box", updatedAt: Long = 100, title: String = "Fix the login bug") =
        SessionSummary(id, MachineId(machine), title, status, "/work/app", updatedAt)

    private val s1 = SessionKey(MachineId("box"), "s1")

    private fun ReadMarks.after(vararg lists: List<SessionSummary>, viewing: SessionKey? = null) = lists.fold(this) { marks, list -> marks.next(list, viewing) }

    @Test
    fun aTurnSeenEndingOffScreenLeavesTheSessionUnread() {
        val marks = ReadMarks().after(listOf(session(status = Working)), listOf(session(status = Idle)))
        assertEquals(setOf(s1), marks.unread)
    }

    @Test
    fun aTurnThatEndsWhileItsSessionIsOnScreenStaysRead() {
        val marks = ReadMarks().after(listOf(session(status = Working)), listOf(session(status = Idle)), viewing = s1)
        assertEquals(emptySet<SessionKey>(), marks.unread)
    }

    @Test
    fun aSessionThatWaitedAndThenWentIdleOffScreenIsUnread() {
        val marks = ReadMarks().after(listOf(session(status = WaitingForYou)), listOf(session(status = Idle)))
        assertEquals(setOf(s1), marks.unread)
    }

    @Test
    fun sessionsFirstSeenIdleAreNotUnread() {
        val list = listOf(session("s1", Idle, updatedAt = 100), session("s2", Idle, updatedAt = 50), session("s3", Idle, machine = "aevum"))
        val marks = ReadMarks().after(list, list)
        assertEquals(emptySet<SessionKey>(), marks.unread)
    }

    @Test
    fun aRenameOrArchiveThatMovesUpdatedAtMarksNothing() {
        val marks = ReadMarks().after(
            listOf(session(status = Idle, updatedAt = 100)),
            listOf(session(status = Idle, updatedAt = 200, title = "Renamed")),
            listOf(session(status = Idle, updatedAt = 300, title = "Renamed")),
        )
        assertEquals(emptySet<SessionKey>(), marks.unread)
    }

    @Test
    fun theSameIdOnTwoMachinesIsReadSeparately() {
        val other = SessionKey(MachineId("other"), "s1")
        val working = listOf(session(status = Working), session(status = Working, machine = "other"))
        val idle = listOf(session(status = Idle), session(status = Idle, machine = "other"))
        val marks = ReadMarks().after(working, idle, viewing = s1)
        assertEquals(setOf(other), marks.unread)
    }

    @Test
    fun viewingAnUnreadSessionReadsIt() {
        val unread = ReadMarks().after(listOf(session(status = Working)), listOf(session(status = Idle)))
        val read = unread.next(listOf(session(status = Idle)), viewing = s1)
        assertEquals(emptySet<SessionKey>(), read.unread)
    }

    @Test
    fun aTurnThatEndsWhileItsMachineIsAwayIsUnreadWhenTheMachineReturns() {
        val marks = ReadMarks().after(listOf(session(status = Working)), emptyList(), listOf(session(status = Idle)))
        assertEquals(setOf(s1), marks.unread)
    }

    @Test
    fun aSessionShownOfflineMidTurnIsUnreadOnlyOnceItsMachineReturnsIdle() {
        val away = ReadMarks().after(listOf(session(status = Working)), listOf(session(status = SessionStatus.Offline)))
        assertEquals(emptySet<SessionKey>(), away.unread)
        assertEquals(setOf(s1), away.next(listOf(session(status = Idle)), viewing = null).unread)
    }

    @Test
    fun aReadSessionStaysReadThroughAReconnect() {
        val read = ReadMarks()
            .after(listOf(session(status = Working)), listOf(session(status = Idle)))
            .next(listOf(session(status = Idle)), viewing = s1)
        val afterReconnect = read.after(listOf(session(status = Idle)), emptyList(), listOf(session(status = Idle)), listOf(session(status = Idle, updatedAt = 400)))
        assertEquals(emptySet<SessionKey>(), afterReconnect.unread)
    }

    @Test
    fun workingAndWaitingShowOverUnreadAndAnOpenSessionIsRead() {
        assertEquals(Working, shownStatus(Working, unread = true, open = false))
        assertEquals(WaitingForYou, shownStatus(WaitingForYou, unread = true, open = false))
        assertEquals(Unread, shownStatus(Idle, unread = true, open = false))
        assertEquals(Idle, shownStatus(Idle, unread = true, open = true))
        assertEquals(Idle, shownStatus(Idle, unread = false, open = false))
    }

    @Test
    fun aChatLeftWhileItsTurnRunsIsUnreadOnceTheListShowsTheTurnEnded() {
        val before = ReadMarks().next(listOf(session(status = Idle, updatedAt = 100)), viewing = s1)
        val left = before.leftWorking(s1, updatedAt = 100)
        val stale = left.next(listOf(session(status = Idle, updatedAt = 100)), viewing = null)
        assertEquals("a list from before the send is not the turn's end", emptySet<SessionKey>(), stale.unread)
        val ended = stale.next(listOf(session(status = Idle, updatedAt = 160)), viewing = null)
        assertEquals(setOf(s1), ended.unread)
    }

    @Test
    fun aChatLeftWhileWorkingAndOpenedAgainBeforeTheTurnEndsStaysRead() {
        val left = ReadMarks().leftWorking(s1, updatedAt = 100)
        val read = left.after(listOf(session(status = Idle, updatedAt = 160)), viewing = s1)
        assertEquals(emptySet<SessionKey>(), read.after(listOf(session(status = Idle, updatedAt = 200))).unread)
    }

    @Test
    fun aChatLeftWhileWorkingBeforeItsSessionIsListedIsUnreadWhenTheFirstListShowsItIdle() {
        // A session made on this phone whose turn is shorter than one poll is first listed already idle.
        val left = ReadMarks().leftWorking(s1, updatedAt = null)
        assertEquals(setOf(s1), left.after(listOf(session(status = Idle, updatedAt = 160))).unread)
    }

    private fun loaded(vararg sessions: SessionSummary): SessionsState = SessionsState.Loaded(groupProjects(sessions.toList(), emptyMap()))

    private fun UnreadSessions.statusOf(key: SessionKey): SessionStatus? =
        state.value.summaries().firstOrNull { it.key == key }?.status

    private fun UnreadSessions.await(key: SessionKey, status: SessionStatus) = runBlocking {
        withTimeout(15_000) { state.first { _ -> statusOf(key) == status } }
    }

    private fun awaitSaved(storage: UnreadStorage, unread: Set<SessionKey>) = runBlocking {
        withTimeout(15_000) { while (storage.load() != unread) delay(20) }
    }

    /** Lets the tracker's single thread drain, so a status that should not change has had its chance to. */
    private fun settle() = runBlocking { repeat(20) { withContext(thread) { yield() } } }

    @Test
    fun aTurnThatEndsWhileTheAppIsAwayFromItsSessionOnScreenIsUnreadUntilTheAppReturns() {
        val list = MutableStateFlow(loaded(session(status = Working)))
        val foreground = MutableStateFlow(true)
        val unread = UnreadSessions(scope, list, foreground)
        unread.view(s1)
        unread.await(s1, Working)
        foreground.value = false
        settle()
        list.value = loaded(session(status = Idle))
        unread.await(s1, Unread)
        foreground.value = true
        unread.await(s1, Idle)
    }

    @Test
    fun marksSurviveARestartAndSigningOutClearsThem() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val list = MutableStateFlow(loaded(session(status = Working)))
        val store = UnreadStore(context)
        val first = UnreadSessions(scope, list, MutableStateFlow(true), store)
        first.await(s1, Working)
        list.value = loaded(session(status = Idle))
        first.await(s1, Unread)
        awaitSaved(store, setOf(s1))

        val restarted = UnreadSessions(scope, MutableStateFlow(loaded(session(status = Idle))), MutableStateFlow(true), UnreadStore(context))
        restarted.await(s1, Unread)
        assertEquals("a launch that starts signed in keeps the marks", Unread, restarted.statusOf(s1))

        restarted.close(purge = true)
        assertEquals(SessionsState.NoMachine, restarted.state.value)
        assertEquals(emptySet<SessionKey>(), UnreadStore(context).load())

        val afterSignOut = UnreadSessions(scope, MutableStateFlow(loaded(session(status = Idle))), MutableStateFlow(true), UnreadStore(context))
        settle()
        assertEquals(Idle, afterSignOut.statusOf(s1))
    }

    @Test
    fun aLaunchThatStartsSignedOutClearsMarksALogOutLeftBehind() {
        val storage = UnreadStorage.Memory(setOf(s1))
        val accountStorage = dev.parthd.android.AccountStorage(dev.parthd.android.chat.FirstTurnStorage.Memory(), storage)
        val sessions = dev.parthd.android.AccountSessions(accountStorage, factory = { _, _ -> error("signed out") })
        sessions.onRestoredSignedOut()

        assertEquals(emptySet<SessionKey>(), storage.load())
    }

    @Test
    fun aClearBeforeTheTrackerStartsIsStillSaved() {
        val storage = UnreadStorage.Memory(setOf(s1))
        val release = holdTheTracker()
        val unread = UnreadSessions(scope, MutableStateFlow(loaded(session(status = Idle))), MutableStateFlow(true), storage)
        unread.close(purge = true)
        release.countDown()
        settle()

        assertEquals(SessionsState.NoMachine, unread.state.value)
        assertEquals(emptySet<SessionKey>(), storage.load())
    }

    @Test
    fun aChatClosedWhileItsTurnRunsShowsUnreadOnlyOnceAFreshListShowsItIdle() {
        val list = MutableStateFlow(loaded(session(status = Idle, updatedAt = 100)))
        val unread = UnreadSessions(scope, list, MutableStateFlow(true))
        unread.view(s1)
        settle()
        unread.closedWhileWorking(s1)
        unread.view(null)
        settle()
        assertEquals("the list from before the send still shows", Idle, unread.statusOf(s1))
        list.value = loaded(session(status = Idle, updatedAt = 160))
        unread.await(s1, Unread)
    }

    @Test
    fun aChatClosedWhileItsTurnRunsBeforeTheListLoadsIsUnreadOnceTheListShowsItIdle() {
        val list = MutableStateFlow<SessionsState>(SessionsState.Loading)
        val unread = UnreadSessions(scope, list, MutableStateFlow(true))
        unread.view(s1)
        settle()
        unread.closedWhileWorking(s1)
        unread.view(null)
        settle()
        list.value = loaded(session(status = Idle, updatedAt = 160))
        unread.await(s1, Unread)
    }

    /** Holds the tracker's thread until the returned latch is released, so a test can change the list before the tracker runs. */
    private fun holdTheTracker(): CountDownLatch {
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        scope.launch {
            started.countDown()
            release.await()
        }
        started.await()
        return release
    }

    @Test
    fun aSessionTheFirstListShowsWorkingIsUnreadWhenItsTurnEndsBeforeTheTrackerRuns() {
        val release = holdTheTracker()
        val list = MutableStateFlow(loaded(session(status = Working)))
        val unread = UnreadSessions(scope, list, MutableStateFlow(true))
        list.value = loaded(session(status = Idle))
        release.countDown()
        unread.await(s1, Unread)
    }

    @Test
    fun aListThatLandsBetweenClosingAWorkingChatAndLeavingItsScreenKeepsTheLeaveMark() {
        val list = MutableStateFlow(loaded(session(status = Idle, updatedAt = 100), session("s2", Idle, updatedAt = 50)))
        val unread = UnreadSessions(scope, list, MutableStateFlow(true))
        unread.view(s1)
        settle()
        unread.closedWhileWorking(s1)
        list.value = loaded(session(status = Idle, updatedAt = 100), session("s2", Idle, updatedAt = 70))
        settle()
        unread.view(null)
        settle()
        list.value = loaded(session(status = Idle, updatedAt = 160), session("s2", Idle, updatedAt = 70))
        unread.await(s1, Unread)
    }

    @Test
    fun aWorkingListThatLandsAfterSignOutLeavesNoMarkForTheNextAccount() {
        val storage = UnreadStorage.Memory()
        val oldList = MutableStateFlow(loaded(session(status = Working)))
        val oldUnread = UnreadSessions(scope, oldList, MutableStateFlow(true), storage)
        settle()
        oldUnread.close(purge = true)
        // A poll the old account sent before signing out answers late on the dead account's list.
        oldList.value = loaded(session(status = Working, updatedAt = 120))
        settle()
        assertEquals(SessionsState.NoMachine, oldUnread.state.value)
        assertEquals(emptySet<SessionKey>(), storage.load())

        val nextList = MutableStateFlow<SessionsState>(SessionsState.NoMachine)
        val nextUnread = UnreadSessions(scope, nextList, MutableStateFlow(true), storage)
        nextList.value = loaded(session(status = Idle, updatedAt = 200))
        nextUnread.await(s1, Idle)
    }

    @Test
    fun aListTheOldAccountLeftIsNotReadForTheNextAccount() {
        val storage = UnreadStorage.Memory()
        val oldList = MutableStateFlow(loaded(session(status = Working)))
        val oldUnread = UnreadSessions(scope, oldList, MutableStateFlow(true), storage)
        oldUnread.await(s1, Working)

        val release = holdTheTracker()
        oldUnread.close(purge = true)
        oldList.value = SessionsState.NoMachine
        val nextList = MutableStateFlow<SessionsState>(SessionsState.NoMachine)
        val nextUnread = UnreadSessions(scope, nextList, MutableStateFlow(true), storage)
        nextUnread.view(null)
        release.countDown()
        settle()

        nextList.value = loaded(session(status = Idle, updatedAt = 200))
        runBlocking { withTimeout(15_000) { nextUnread.state.first { _ -> nextUnread.statusOf(s1) != null } } }
        assertEquals(Idle, nextUnread.statusOf(s1))
    }

    @Test
    fun theOldAccountsWorkingListStillUpWhenTheNextAccountSignsInLeavesNoMark() {
        val storage = UnreadStorage.Memory()
        val oldList = MutableStateFlow(loaded(session(status = Working)))
        val oldUnread = UnreadSessions(scope, oldList, MutableStateFlow(true), storage)
        oldUnread.await(s1, Working)

        oldUnread.close(purge = true)
        val nextList = MutableStateFlow<SessionsState>(SessionsState.NoMachine)
        val nextUnread = UnreadSessions(scope, nextList, MutableStateFlow(true), storage)
        nextUnread.view(null)
        settle()
        oldList.value = SessionsState.NoMachine
        settle()

        nextList.value = loaded(session(status = Idle, updatedAt = 200))
        runBlocking { withTimeout(15_000) { nextUnread.state.first { _ -> nextUnread.statusOf(s1) != null } } }
        assertEquals(Idle, nextUnread.statusOf(s1))
    }

    @Test
    fun anEmptyMachineIdInPrefsIsSkippedWithoutThrowing() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        context.getSharedPreferences("unread", android.content.Context.MODE_PRIVATE).edit()
            .clear()
            .putStringSet(UnreadStore.SESSIONS, setOf("${UnreadStore.SEPARATOR}s1", "box${UnreadStore.SEPARATOR}s1"))
            .putString(UnreadStore.ACCOUNT, "alpha")
            .commit()

        assertEquals(setOf(SessionKey(MachineId("box"), "s1")), UnreadStore(context).load("alpha"))
    }
}
