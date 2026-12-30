package dev.parthd.android.home

import android.view.View
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.LocalSaveableStateRegistry
import androidx.compose.runtime.saveable.SaveableStateRegistry
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.activity.OnBackPressedDispatcher
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import dev.parthd.android.MachineId
import dev.parthd.android.NavRouter
import dev.parthd.android.NavStack
import dev.parthd.android.Screen
import dev.parthd.android.chat.ApprovalsBroker
import dev.parthd.android.chat.ChatSessions
import dev.parthd.android.chat.ChatStatus
import dev.parthd.android.chat.DaemonHarness
import dev.parthd.android.chat.SESSION
import dev.parthd.android.chat.ScriptedDaemon
import dev.parthd.android.chat.syntheticCredentials
import dev.parthd.android.machines.ConnectionMode
import dev.parthd.android.machines.Kind
import dev.parthd.android.machines.Machine
import dev.parthd.android.machines.MachineStatus
import dev.parthd.android.machines.MachineUi
import dev.parthd.android.screens.saveShot
import dev.parthd.android.sessions.AgeBucket
import dev.parthd.android.sessions.SearchMatch
import dev.parthd.android.sessions.SearchState
import dev.parthd.android.sessions.SessionSearch
import dev.parthd.android.sessions.SessionStatus
import dev.parthd.android.sessions.SessionSummary
import dev.parthd.android.sessions.SessionsState
import dev.parthd.android.sessions.groupProjects
import dev.parthd.android.sessions.mergeSessions
import dev.parthd.protocol.FrameCodec
import dev.parthd.protocol.ListAvailableSessionsResult
import dev.parthd.protocol.ListOpenedSessionsResult
import dev.parthd.android.sessions.snippetOf
import dev.parthd.android.ui.theme.FactoryTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
class AllSessionsScreenTest {
    @get:Rule val compose = createComposeRule()

    private val machines = listOf("cachyos", "aevum").map { MachineUi(Machine(MachineId(it), it, Kind.BYOM, "", "", emptyList(), null, ConnectionMode.RELAY), MachineStatus.Online) }
    private val localId = machines[0].machine.id
    private val remoteId = machines[1].machine.id
    private val sessions = listOf(
        SessionSummary("s1", localId, "Fix CI", SessionStatus.Working, "/repo", 300),
        SessionSummary("s2", remoteId, "Deploy", SessionStatus.Idle, "/app", 200),
        SessionSummary("s3", localId, "Answer me", SessionStatus.WaitingForYou, "/repo", 100),
    )
    private val loaded = SessionsState.Loaded(groupProjects(sessions, emptyMap()))

    private var back: OnBackPressedDispatcher? = null

    private fun show(
        search: SearchState = SearchState.Idle,
        sessions: SessionsState = loaded,
        machines: List<MachineUi> = this.machines,
        onSearch: (String, Set<MachineId>?) -> Unit = { _, _ -> },
        onRetry: () -> Unit = {},
        onOpen: (MachineId, String, String) -> Unit = { _, _, _ -> },
        clock: () -> Long = System::currentTimeMillis,
    ) = compose.setContent {
        back = LocalOnBackPressedDispatcherOwner.current?.onBackPressedDispatcher
        FactoryTheme { AllSessionsScreen(sessions, machines, search, onSearch, onRetry, {}, onOpen, clock) }
    }

    private fun openFilters() {
        compose.onNodeWithTag(SEARCH_FILTERS_BUTTON_TAG).performClick()
    }

    private fun closeFilters() {
        compose.runOnUiThread { back?.onBackPressed() }
        compose.waitForIdle()
    }

    private fun pickStatusFilter(label: String) {
        openFilters()
        compose.onNodeWithText("Status").performClick()
        compose.onNodeWithText(label).performClick()
        closeFilters()
    }

    private fun pickMachineFilter(name: String) {
        openFilters()
        compose.onNodeWithText("Computer").performClick()
        compose.onNodeWithText(name).performClick()
        closeFilters()
    }

    private fun toggleActivityBucket(label: String) {
        openFilters()
        compose.onNodeWithText("Last activity").performClick()
        compose.onNodeWithText(label).performScrollTo().performClick()
        compose.onNodeWithContentDescription("Back").performScrollTo().performClick()
        closeFilters()
    }

    @Test
    fun theFiltersSheetOpensShowsCategoriesAndDismissesCleanly() {
        show()
        compose.onNodeWithText("7d").assertIsDisplayed()
        compose.onNodeWithText("30d").assertIsDisplayed()
        compose.onNodeWithText("90d").assertIsDisplayed()
        openFilters()
        listOf("FILTERS", "Last activity", "Computer", "Status", "Group by", "Sort by").forEach {
            compose.onNodeWithText(it).assertIsDisplayed()
        }
        closeFilters()
        assertEquals(0, compose.onAllNodesWithText("FILTERS").fetchSemanticsNodes().size)
    }

    @Test
    fun bothFiltersNarrowTheListAndAMatchWithNoKnownStatusShowsOnlyUnderAll() {
        assertEquals(listOf("s1", "s3"), filterSessions(sessions, localId, null).map { it.id })
        assertEquals(listOf("s3"), filterSessions(sessions, null, SessionStatus.WaitingForYou).map { it.id })
        assertEquals(emptyList<String>(), filterSessions(sessions, remoteId, SessionStatus.Working).map { it.id })

        val matches = listOf(SearchMatch(localId, "s1", "Fix CI", 1, null), SearchMatch(localId, "s7", "Unlisted", 2, null))
        assertEquals(listOf("s1", "s7"), filterMatches(matches, sessions, null).map { it.sessionId })
        assertEquals(listOf("s1"), filterMatches(matches, sessions, SessionStatus.Working).map { it.sessionId })
    }

    private val offlineLocal = listOf(
        MachineUi(Machine(localId, "cachyos", Kind.BYOM, "", "", emptyList(), null, ConnectionMode.RELAY), MachineStatus.Offline),
        MachineUi(Machine(remoteId, "aevum", Kind.MANAGED, "", "", emptyList(), null, ConnectionMode.RELAY), MachineStatus.Online),
    )
    private val keptOffline = SessionsState.Loaded(
        groupProjects(listOf(SessionSummary("stop", localId, "Stopwatch test", SessionStatus.Offline, "/repo", 100)), emptyMap()),
    )

    @Test
    fun anOfflineLocalMachineSearchedOnlyInTheCloudShowsItsKeptTitlesAndSaysWhatWasSearched() {
        show(SearchState.Results("stopwatch", asked = setOf(localId, remoteId), onCloud = setOf(localId, remoteId)), keptOffline, offlineLocal)
        compose.onNodeWithText("Stopwatch test").assertIsDisplayed()
        compose.onNodeWithText("cachyos is offline. Only its session titles and its sessions synced to the cloud were searched.").assertIsDisplayed()
        assertEquals(0, compose.onAllNodesWithText("No sessions mention \"stopwatch\".").fetchSemanticsNodes().size)
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Config(qualifiers = "w411dp-h914dp-xxhdpi")
    fun withThePhoneOfflineTheKeptTitlesStillMatchAndTheNoteSaysOnlyTitlesWereSearched() {
        val kept = SessionsState.Loaded(
            groupProjects(
                listOf(
                    SessionSummary("stop", localId, "Stopwatch test", SessionStatus.Offline, "/repo", 100),
                    SessionSummary("watch", remoteId, "Stopwatch on the computer", SessionStatus.Offline, "/app", 90),
                    SessionSummary("other", localId, "Fix CI", SessionStatus.Offline, "/repo", 80),
                ),
                emptyMap(),
            ),
        )
        val unreachable = offlineLocal.map { it.copy(status = MachineStatus.Offline) }
        val both = setOf(localId, remoteId)
        show(SearchState.Results("Stopwatch", asked = both, failed = both, onCloud = both), kept, unreachable)
        compose.saveShot("120-offline-search")

        compose.onNodeWithText("Stopwatch test").assertIsDisplayed()
        compose.onNodeWithText("Stopwatch on the computer").assertIsDisplayed()
        assertEquals(0, compose.onAllNodesWithText("Fix CI").fetchSemanticsNodes().size)
        compose.onNodeWithText("Search did not answer on aevum, cachyos. Only their session titles on this phone were searched.").assertIsDisplayed()
        compose.onNodeWithText("Retry").assertIsDisplayed()
    }

    @Test
    fun aFailedHostedSearchIsNotCalledCloudCoverage() {
        show(SearchState.Results("stopwatch", asked = setOf(localId), failed = setOf(localId), onCloud = setOf(localId)), keptOffline, offlineLocal)
        compose.onNodeWithText("Search did not answer on cachyos. Only its session titles on this phone were searched.").assertIsDisplayed()
        assertEquals(0, compose.onAllNodesWithText("cachyos is offline", substring = true).fetchSemanticsNodes().size)
    }

    @Test
    fun aSearchThatCouldNotReachAMachineDoesNotClaimNothingMatches() {
        show(SearchState.Results("Mission", asked = setOf(localId, remoteId), onCloud = setOf(localId, remoteId)), keptOffline, offlineLocal)
        compose.onNodeWithText("Nothing found for \"Mission\" in what could be searched.").assertIsDisplayed()
        assertEquals(0, compose.onAllNodesWithText("No sessions mention \"Mission\".").fetchSemanticsNodes().size)
    }

    @Test
    fun matchesShowWhileAMachineIsStillSearchingAndTheSpinnerNamesIt() {
        val hosted = SearchMatch(remoteId, "s9", "List files in qa-scratch", 5, snippetOf("count the Stopwatch lines"))
        show(SearchState.Results("Stopwatch", listOf(hosted), asked = setOf(localId, remoteId), searching = setOf(localId)))
        compose.onNodeWithText("List files in qa-scratch").assertIsDisplayed()
        compose.onNodeWithText("Searching cachyos").assertIsDisplayed()
    }

    @Test
    fun aSearchWhoseMatchesAKeptFilterHidesSaysSoAndClearFiltersShowsThem() {
        val match = SearchMatch(remoteId, "s2", "Deploy", 1_000, snippetOf("the Stopwatch class"))
        show(SearchState.Results("Stopwatch", listOf(match), asked = setOf(localId, remoteId)))
        pickStatusFilter("Unread")
        compose.onNodeWithText("No matches with these filters.").assertIsDisplayed()
        assertEquals(0, compose.onAllNodesWithText("No sessions mention \"Stopwatch\".").fetchSemanticsNodes().size)

        compose.onNodeWithText("Clear filters").performClick()
        compose.onNodeWithText("the Stopwatch class").assertIsDisplayed()
    }

    @Test
    fun aMatchWhoseMarkEndsInASpaceShowsItsRow() {
        val match = SearchMatch(localId, "s1", "Fix CI", 1_000, snippetOf("the build is <mark>flaky </mark>"))
        show(SearchState.Results("flaky", listOf(match), asked = setOf(localId)))
        compose.onNodeWithText("the build is flaky").assertIsDisplayed()
    }

    @Test
    fun anEmptyListWithNoFiltersSaysNoSessionsYet() {
        show(sessions = SessionsState.Loaded(groupProjects(emptyList(), emptyMap())))
        compose.onNodeWithText("No sessions yet.").assertIsDisplayed()
        assertEquals(0, compose.onAllNodesWithText("No sessions match these filters.").fetchSemanticsNodes().size)
        assertEquals(0, compose.onAllNodesWithText("Clear filters").fetchSemanticsNodes().size)
    }

    @Test
    fun aListThatFiltersEmptyOffersClearFilters() {
        show()
        toggleActivityBucket("Last 24 hours")
        compose.onNodeWithText("No sessions match these filters.").assertIsDisplayed()

        compose.onNodeWithText("Clear filters").performClick()
        compose.onNodeWithText("Fix CI").assertIsDisplayed()
    }

    @Test
    fun activityBucketsCombineWithOrAndTheOtherFiltersWithAnd() {
        val now = 1_700_000_000L
        val day = 86_400L
        val aged = listOf(
            SessionSummary("fresh", localId, "Fresh", SessionStatus.Working, null, now - day),
            SessionSummary("two", localId, "Two days", SessionStatus.Idle, null, now - day - 1),
            SessionSummary("week", remoteId, "A week", SessionStatus.Working, null, now - 7 * day),
            SessionSummary("old", localId, "Old", SessionStatus.Working, null, now - 30 * day - 1),
            SessionSummary("live", remoteId, "Live again", SessionStatus.Idle, null, now - 40 * day, activityAt = now - 60),
        )
        val nowMillis = now * 1000
        assertEquals(listOf("live", "fresh"), filterSessions(aged, null, null, setOf(AgeBucket.Day), nowMillis).map { it.id })
        assertEquals(listOf("old"), filterSessions(aged, null, null, setOf(AgeBucket.Older), nowMillis).map { it.id })
        assertEquals(listOf("fresh", "two", "old"), filterSessions(aged, localId, null, setOf(AgeBucket.Day, AgeBucket.ThreeDays, AgeBucket.Older), nowMillis).map { it.id })
        assertEquals(listOf("fresh", "old"), filterSessions(aged, localId, SessionStatus.Working, setOf(AgeBucket.Day, AgeBucket.Older), nowMillis).map { it.id })
        assertEquals(listOf("week"), filterSessions(aged, null, null, setOf(AgeBucket.Week), nowMillis).map { it.id })
        assertEquals(aged.size, filterSessions(aged, null, null, emptySet(), nowMillis).size)

        val matches = listOf(
            SearchMatch(localId, "fresh", "Fresh", null, null),
            SearchMatch(localId, "unknown", "Unlisted", (now - 2 * day) * 1000, null),
            SearchMatch(localId, "undated", "Undated", null, null),
        )
        assertEquals(listOf("fresh"), filterMatches(matches, aged, null, setOf(AgeBucket.Day), nowMillis).map { it.sessionId })
        assertEquals(listOf("unknown"), filterMatches(matches, aged, null, setOf(AgeBucket.ThreeDays), nowMillis).map { it.sessionId })
        assertEquals(3, filterMatches(matches, aged, null, emptySet(), nowMillis).size)
    }

    @Test
    fun theActivityClockIsReadOnOpenAndOnEachActivityChange() {
        val day = 86_400_000L
        var now = 1_700_000_000_000L
        val edge = listOf(SessionSummary("edge", localId, "On the edge", SessionStatus.Idle, null, (now - day) / 1000))
        show(sessions = SessionsState.Loaded(groupProjects(edge, emptyMap())), clock = { now })
        toggleActivityBucket("Last 24 hours")
        compose.onNodeWithText("On the edge").assertIsDisplayed()

        now += 60_000
        compose.mainClock.advanceTimeBy(60_000)
        compose.onNodeWithText("On the edge").assertIsDisplayed()

        toggleActivityBucket("Over 30 days ago")
        assertEquals(0, compose.onAllNodesWithText("On the edge").fetchSemanticsNodes().size)
        toggleActivityBucket("1–3 days ago")
        compose.onNodeWithText("On the edge").assertIsDisplayed()
    }

    @Test
    fun aPickThatBringsInANewerSessionShowsItAtTheTop() {
        val now = 1_700_000_000_000L
        val day = 86_400L
        val old = (1..30).map { SessionSummary("o$it", localId, "Old $it", SessionStatus.Idle, null, now / 1000 - 40 * day - it) }
        val fresh = SessionSummary("fresh", localId, "Fresh", SessionStatus.Idle, null, now / 1000 - 60)
        show(sessions = SessionsState.Loaded(groupProjects(old + fresh, emptyMap())), clock = { now })
        toggleActivityBucket("Over 30 days ago")
        compose.onNodeWithText("Old 1").assertIsDisplayed()

        toggleActivityBucket("Last 24 hours")
        compose.onNodeWithText("Fresh").assertIsDisplayed()
    }

    @Test
    fun aStatusOrMachineChangeReadsTheActivityClockAgainAndStatusAsksNothing() {
        val day = 86_400_000L
        var now = 1_700_000_000_000L
        val edge = listOf(
            SessionSummary("e1", localId, "Status edge", SessionStatus.Idle, null, (now - day) / 1000),
            SessionSummary("e2", localId, "Machine edge", SessionStatus.Idle, null, (now - day + 60_000) / 1000),
        )
        val asked = mutableListOf<Pair<String, Set<MachineId>?>>()
        show(sessions = SessionsState.Loaded(groupProjects(edge, emptyMap())), clock = { now }, onSearch = { query, scope -> asked += query to scope })
        toggleActivityBucket("Last 24 hours")
        compose.onNodeWithText("Status edge").assertIsDisplayed()
        compose.onNodeWithText("Machine edge").assertIsDisplayed()
        compose.mainClock.advanceTimeBy(1_000)
        compose.waitForIdle()
        val before = asked.size

        now += 30_000
        pickStatusFilter("Idle")
        assertEquals(0, compose.onAllNodesWithText("Status edge").fetchSemanticsNodes().size)
        compose.onNodeWithText("Machine edge").assertIsDisplayed()
        compose.mainClock.advanceTimeBy(1_000)
        compose.waitForIdle()
        assertEquals(before, asked.size)

        now += 60_000
        pickMachineFilter("cachyos")
        assertEquals(0, compose.onAllNodesWithText("Machine edge").fetchSemanticsNodes().size)
    }

    @Test
    fun agesCompareInMillisecondsSoAFractionPastADayIsOlder() {
        val now = 1_700_000_000_900L
        val listed = listOf(SessionSummary("listed", localId, "Listed", SessionStatus.Idle, null, 1_699_913_600L))
        val matches = listOf(SearchMatch(localId, "match", "Matched", 1_699_913_600_400L, snippetOf("a flaky build")))
        assertEquals(emptyList<String>(), filterSessions(listed, null, null, setOf(AgeBucket.Day), now).map { it.id })
        assertEquals(listOf("listed"), filterSessions(listed, null, null, setOf(AgeBucket.ThreeDays), now).map { it.id })
        assertEquals(emptyList<String>(), filterMatches(matches, emptyList(), null, setOf(AgeBucket.Day), now).map { it.sessionId })
        assertEquals(listOf("match"), filterMatches(matches, emptyList(), null, setOf(AgeBucket.ThreeDays), now).map { it.sessionId })

        var search by mutableStateOf<SearchState>(SearchState.Idle)
        compose.setContent {
            back = LocalOnBackPressedDispatcherOwner.current?.onBackPressedDispatcher
            FactoryTheme { AllSessionsScreen(SessionsState.Loaded(groupProjects(listed, emptyMap())), machines, search, { _, _ -> }, {}, {}, { _, _, _ -> }, { now }) }
        }
        toggleActivityBucket("Last 24 hours")
        assertEquals(0, compose.onAllNodesWithText("Listed").fetchSemanticsNodes().size)
        toggleActivityBucket("Last 24 hours")
        toggleActivityBucket("1–3 days ago")
        compose.onNodeWithText("Listed").assertIsDisplayed()

        search = SearchState.Results("flaky", matches, asked = setOf(localId))
        compose.onNodeWithText("a flaky build").assertIsDisplayed()
        toggleActivityBucket("1–3 days ago")
        toggleActivityBucket("Last 24 hours")
        assertEquals(0, compose.onAllNodesWithText("a flaky build").fetchSemanticsNodes().size)
    }

    @Test
    fun typingSearchesAfterAPauseAndAMatchOpensItsSessionOnItsMachine() {
        val asked = mutableListOf<Pair<String, Set<MachineId>?>>()
        val opened = mutableListOf<Pair<String, String>>()
        var state by mutableStateOf<SearchState>(SearchState.Idle)
        compose.setContent {
            FactoryTheme { AllSessionsScreen(loaded, emptyList(), state, { query, machines -> asked += query to machines }, {}, {}, { machine, id, _ -> opened += machine.value to id }) }
        }
        compose.onNodeWithText("Deploy").performClick()
        assertEquals(listOf("aevum" to "s2"), opened)
        compose.mainClock.autoAdvance = false
        compose.onNode(hasSetTextAction()).performTextInput("flaky")
        compose.mainClock.advanceTimeBy(200)
        assertEquals(emptyList<String>(), asked.map { it.first }.filter { it.isNotEmpty() })
        compose.mainClock.advanceTimeBy(400)
        assertEquals("flaky" to null, asked.last())

        compose.mainClock.autoAdvance = true
        state = SearchState.Results("flaky", listOf(SearchMatch(localId, "s1", "Fix CI", 1_000, snippetOf("why is it flaky"))), asked = setOf(localId))
        compose.onNodeWithText("why is it flaky").performClick()
        assertEquals("cachyos" to "s1", opened.last())
    }

    @Test
    fun aMachineChipScopesTheSearchAndAStatusChipAsksNothing() {
        val asked = mutableListOf<Pair<String, Set<MachineId>?>>()
        show(onSearch = { query, scope -> asked += query to scope })
        compose.onNode(hasSetTextAction()).performTextInput("flaky")
        compose.waitUntil(3_000) { asked.any { it.first == "flaky" } }

        pickMachineFilter("aevum")
        compose.waitUntil(3_000) { asked.last() == ("flaky" to setOf(remoteId)) }
        val before = asked.size
        pickStatusFilter("Working")
        toggleActivityBucket("Last 24 hours")
        compose.mainClock.advanceTimeBy(1_000)
        compose.waitForIdle()
        assertEquals(before, asked.size)
    }

    @Test
    fun eachFlatRowNamesItsMachine() {
        show()
        assertEquals(2, compose.onAllNodesWithText("cachyos", substring = true).fetchSemanticsNodes().size)
        assertEquals(1, compose.onAllNodesWithText("aevum", substring = true).fetchSemanticsNodes().size)
    }

    @Test
    fun sidebarIdleSearchAndActiveSearchShowOneAuthoritativeActivityAgeAndKeepRecentStoredIn7dLookBack() {
        val now = 1_700_000_000L
        val threeWeeksAgo = now - 21 * 86_400
        val threeMinutesAgo = now - 180
        val stored = FrameCodec.json.decodeFromString(
            ListAvailableSessionsResult.serializer(),
            """{"sessions":[{"sessionId":"s1","updatedAt":$threeMinutesAgo,"title":"Fix CI"}],"hasMore":false,"nextCursor":null}""",
        ).sessions
        val live = FrameCodec.json.decodeFromString(
            ListOpenedSessionsResult.serializer(),
            """{"sessions":[{"sessionId":"s1","updatedAt":$threeWeeksAgo,"workingState":"idle"}]}""",
        ).sessions
        val merged = mergeSessions(localId, stored, live).single()
        assertEquals(threeMinutesAgo, merged.activityAt)
        assertEquals(
            listOf("s1"),
            filterSessions(listOf(merged), null, null, emptySet(), now * 1000, LookBackWindow.SevenDays).map { it.id },
        )

        var searchState by mutableStateOf<SearchState>(SearchState.Idle)
        compose.setContent {
            FactoryTheme {
                Column {
                    SidebarSessionRow(merged, nowSeconds = now, selected = false, onClick = {})
                    AllSessionsScreen(
                        sessions = SessionsState.Loaded(groupProjects(listOf(merged), emptyMap())),
                        machines = machines,
                        search = searchState,
                        onSearch = { _, _ -> },
                        onRetry = {},
                        onBack = {},
                        onOpen = { _, _, _ -> },
                        clock = { now * 1000 },
                        initialLookBack = LookBackWindow.SevenDays,
                    )
                }
            }
        }
        compose.onNodeWithText("3m").assertIsDisplayed()
        compose.onNodeWithText("3m ago", substring = true).assertIsDisplayed()
        assertEquals(0, compose.onAllNodesWithText("3w", substring = true).fetchSemanticsNodes().size)

        // Even when the search backend reports a different match timestamp (older or newer), a listed
        // session keeps the same authoritative activityAt age across Sidebar, idle Search, and active Search.
        searchState = SearchState.Results(
            query = "flaky",
            matches = listOf(SearchMatch(localId, "s1", "Fix CI", (now - 10) * 1000, snippetOf("why is it flaky"))),
            asked = setOf(localId),
        )
        compose.waitForIdle()
        compose.onNodeWithText("3m").assertIsDisplayed()
        compose.onNodeWithText("3m ago", substring = true).assertIsDisplayed()
        assertEquals(0, compose.onAllNodesWithText("now", substring = true).fetchSemanticsNodes().size)
    }

    @Test
    fun aMatchRowShowsTheLaterOfItsOwnAndItsSessionsTime() {
        val now = System.currentTimeMillis() / 1000
        val listed = listOf(SessionSummary("s1", localId, "Fix CI", SessionStatus.Idle, null, now - 120))
        val match = SearchMatch(localId, "s1", "Fix CI", (now - 40 * 86_400) * 1000, snippetOf("why is it flaky"))
        show(search = SearchState.Results("flaky", listOf(match), asked = setOf(localId)), sessions = SessionsState.Loaded(groupProjects(listed, emptyMap())))
        compose.onNodeWithText("2m ago", substring = true).assertIsDisplayed()
        assertEquals(0, compose.onAllNodesWithText("5w", substring = true).fetchSemanticsNodes().size)
    }

    @Test
    fun erasingTheQueryAsksWithEmptyTextSoTheListReturns() {
        val asked = mutableListOf<String>()
        show(onSearch = { query, _ -> asked += query })
        compose.onNode(hasSetTextAction()).performTextInput("flaky")
        compose.waitUntil(3_000) { "flaky" in asked }
        compose.onNode(hasSetTextAction()).performTextClearance()
        compose.waitUntil(3_000) { asked.last().isEmpty() }
        assertEquals("", asked.last())
    }

    @Test
    fun aMatchSortsAndFiltersByTheLaterOfItsOwnAndItsSessionsTime() {
        val now = 1_700_000_000L
        val day = 86_400L
        val listed = listOf(SessionSummary("busy", localId, "Busy", SessionStatus.Idle, null, now - 60))
        val matches = listOf(
            SearchMatch(localId, "quiet", "Quiet", (now - 2 * 60 * 60) * 1000, null),
            SearchMatch(localId, "busy", "Busy", (now - 40 * day) * 1000, null),
        )
        assertEquals(listOf("busy", "quiet"), filterMatches(matches, listed, null, setOf(AgeBucket.Day), now * 1000).map { it.sessionId })
        assertEquals(emptyList<String>(), filterMatches(matches, listed, null, setOf(AgeBucket.Older), now * 1000).map { it.sessionId })
        assertEquals(listOf("busy", "quiet"), filterMatches(matches, listed, null, emptySet(), now * 1000).map { it.sessionId })
    }

    @Test
    fun loadingAndNoMachineAreNotAnEmptyList() {
        var sessions by mutableStateOf<SessionsState>(SessionsState.Loading)
        compose.setContent { FactoryTheme { AllSessionsScreen(sessions, emptyList(), SearchState.Idle, { _, _ -> }, {}, {}, { _, _, _ -> }) } }
        compose.onNodeWithText("Loading sessions").assertIsDisplayed()
        assertEquals(0, compose.onAllNodesWithText("No sessions match these filters.").fetchSemanticsNodes().size)

        sessions = SessionsState.NoMachine
        compose.onNodeWithText("No machine is connected.").assertIsDisplayed()
        assertEquals(0, compose.onAllNodesWithText("No sessions match these filters.").fetchSemanticsNodes().size)
    }

    @Test
    fun aFailedMachineIsNamedWithRetryAndNoEmptyMessage() {
        var retried = 0
        show(search = SearchState.Results("flaky", asked = setOf(remoteId), failed = setOf(remoteId)), onRetry = { retried++ })
        compose.onNodeWithText("Search did not answer on aevum. Only its session titles on this phone were searched.").assertIsDisplayed()
        assertEquals(0, compose.onAllNodesWithText("No sessions mention \"flaky\".").fetchSemanticsNodes().size)
        compose.onNodeWithText("Retry").performClick()
        assertEquals(1, retried)
    }

    @Test
    fun matchesShowWhileAnotherMachineIsStillSearchingAndACappedMachineIsNamed() {
        val match = SearchMatch(localId, "s1", "Fix CI", 1_000, snippetOf("why is it flaky"))
        show(search = SearchState.Results("flaky", listOf(match), asked = setOf(localId, remoteId), searching = setOf(remoteId), capped = setOf(localId)))
        compose.onNodeWithText("why is it flaky").assertIsDisplayed()
        compose.onNodeWithText("Searching aevum").assertIsDisplayed()
        compose.onNodeWithText("Showing the first 50 matches on cachyos.").assertIsDisplayed()
    }

    @Test
    fun aMachineTheHostedSearchMayHaveCutShortIsNamed() {
        val match = SearchMatch(remoteId, "c1", "Deploy notes", 1_000, snippetOf("a flaky deploy"))
        show(search = SearchState.Results("flaky", listOf(match), asked = setOf(remoteId), cloudCapped = setOf(remoteId)))
        compose.onNodeWithText("Hosted search stops at the newest 100 matches, so aevum may have more.").assertIsDisplayed()
        assertEquals(0, compose.onAllNodesWithText("Showing the first 50 matches on aevum.").fetchSemanticsNodes().size)
    }

    @Test
    fun withNoMachineToAskTheSearchSaysSo() {
        show(search = SearchState.Results("flaky"))
        compose.onNodeWithText("No machine is connected, so nothing was searched.").assertIsDisplayed()
        assertEquals(0, compose.onAllNodesWithText("No sessions mention \"flaky\".").fetchSemanticsNodes().size)
    }

    @Test
    fun aMatchShowsARenameAndLeavesOnAnArchiveFromItsSessionMenu() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val daemons = DaemonHarness(ApprovalsBroker())
        try {
            val daemon = ScriptedDaemon(
                "[]",
                answers = mapOf(
                    "daemon.search_sessions" to """{"query":"flaky","sessions":[{"sessionId":"$SESSION","title":"Fix CI","updatedAt":1000,"hits":[{"docId":"d","kind":"message_text","messageRole":"user","snippets":["why is it flaky"]}]}]}""",
                    "daemon.rename_session" to """{"success":true}""",
                    "daemon.archive_session" to """{"success":true,"archivedAt":"2026-10-21T06:00:00Z"}""",
                ),
            )
            val connections = MutableStateFlow(mapOf(localId to runBlocking { daemons.connect(daemon) }))
            val search = SessionSearch(scope, connections)
            val chats = ChatSessions(scope, connections, syntheticCredentials, ApprovalsBroker(), onRenamed = search::renamed, onArchived = search::archived)
            compose.setContent {
                val state by search.state.collectAsState()
                FactoryTheme { AllSessionsScreen(loaded, machines, state, search::search, search::retry, {}, { _, _, _ -> }) }
            }
            compose.onNode(hasSetTextAction()).performTextInput("flaky")
            compose.waitUntil(5_000) { compose.onAllNodesWithText("why is it flaky").fetchSemanticsNodes().isNotEmpty() }

            val chat = chats.open("cachyos", SESSION)
            compose.waitUntil(5_000) { chat.status.value == ChatStatus.Ready }
            chat.rename("Fix CI for good")
            compose.waitUntil(5_000) { compose.onAllNodesWithText("Fix CI for good").fetchSemanticsNodes().isNotEmpty() }
            chat.archive()
            compose.waitUntil(5_000) { compose.onAllNodesWithText("why is it flaky").fetchSemanticsNodes().isEmpty() }
            compose.onNodeWithText("No sessions mention \"flaky\".").assertIsDisplayed()
            assertEquals(1, daemon.calls.count { it.first == "daemon.search_sessions" })
        } finally {
            scope.cancel()
            daemons.close()
        }
    }

    @Test
    fun aLocalMachineThatAnsweredOnItsDaemonAndThenDroppedIsNotCalledCloudOnly() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val daemons = DaemonHarness(ApprovalsBroker())
        try {
            val daemon = ScriptedDaemon(
                "[]",
                answers = mapOf(
                    "daemon.search_sessions" to """{"query":"fl","sessions":[{"sessionId":"s1","title":"Fix CI","updatedAt":1000,"hits":[{"docId":"d","kind":"message_text","messageRole":"user","snippets":["why is it flaky"]}]}]}""",
                ),
            )
            val connections = MutableStateFlow(mapOf(localId to runBlocking { daemons.connect(daemon) }))
            val search = SessionSearch(scope, connections)
            var listed by mutableStateOf(machines)
            compose.setContent {
                val state by search.state.collectAsState()
                FactoryTheme { AllSessionsScreen(loaded, listed, state, search::search, search::retry, {}, { _, _, _ -> }) }
            }
            compose.onNode(hasSetTextAction()).performTextInput("fl")
            compose.waitUntil(5_000) { compose.onAllNodesWithText("why is it flaky").fetchSemanticsNodes().isNotEmpty() }

            connections.value = emptyMap()
            listed = listOf(offlineLocal[0], machines[1])
            compose.waitForIdle()
            compose.onNodeWithText("why is it flaky").assertIsDisplayed()
            assertEquals(0, compose.onAllNodesWithText("cachyos is offline", substring = true).fetchSemanticsNodes().size)
        } finally {
            scope.cancel()
            daemons.close()
        }
    }

    @Test
    fun aSnippetReadsAsPlainWordsAroundItsBoldMatch() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val daemons = DaemonHarness(ApprovalsBroker())
        try {
            val raw = "Summary of the run so far, which covers a lot of ground before it reaches the match\\n\\n| File | Lines |\\n|---|---|\\n| `ci.yml` | 12 |\\n\\nThe **<mark>flaky</mark>** test"
            val daemon = ScriptedDaemon(
                "[]",
                answers = mapOf(
                    "daemon.search_sessions" to """{"query":"flaky","sessions":[{"sessionId":"s1","title":"Fix CI","updatedAt":1000,"hits":[{"docId":"d","kind":"message_text","messageRole":"user","snippets":["$raw"]}]}]}""",
                ),
            )
            val search = SessionSearch(scope, MutableStateFlow(mapOf(localId to runBlocking { daemons.connect(daemon) })))
            compose.setContent {
                val state by search.state.collectAsState()
                FactoryTheme { AllSessionsScreen(loaded, machines, state, search::search, search::retry, {}, { _, _, _ -> }) }
            }
            compose.onNode(hasSetTextAction()).performTextInput("flaky")
            val snippet = hasText("flaky", substring = true) and !hasSetTextAction()
            compose.waitUntil(5_000) { compose.onAllNodes(snippet, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }

            val text = compose.onNode(snippet, useUnmergedTree = true).fetchSemanticsNode().config[SemanticsProperties.Text].single()
            listOf("*", "|", "`", "\n", "---").forEach { assertFalse("'$it' shows in ${text.text}", text.text.contains(it)) }
            assertTrue("the table's words stay: ${text.text}", text.text.contains("ci.yml 12"))
            assertTrue("the match leads the two lines: ${text.text}", text.text.indexOf("flaky") in 0..40)
            val bold = text.spanStyles.filter { it.item.fontWeight == FontWeight.Bold }.map { text.text.substring(it.start, it.end) }
            assertEquals(listOf("flaky"), bold)
        } finally {
            scope.cancel()
            daemons.close()
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Config(qualifiers = "w411dp-h914dp-xxhdpi")
    fun aMatchFoundOnlyInToolCallsOrOutputShowsNoToolTextAsItsSnippet() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val daemons = DaemonHarness(ApprovalsBroker())
        try {
            val toolCall = """{"docId":"t1","kind":"tool_use","snippets":["{\\\"command\\\":\\\"cat <mark>stopwatch</mark>.py\\\"}"]}"""
            val toolOutput = """{"docId":"t2","kind":"tool_result","snippets":["v.setMergedMcpConfigs(q),await v.<mark>stopWatching</mark>()}let T=await S"]}"""
            val user = """{"docId":"m1","kind":"message_text","messageRole":"user","snippets":["Add <mark>stopwatch</mark>.py with a Stopwatch class"]}"""
            val daemon = ScriptedDaemon(
                "[]",
                answers = mapOf(
                    "daemon.search_sessions" to """{"query":"stopwatch","sessions":[
                        |{"sessionId":"s7","title":"Add stopwatch","updatedAt":3000,"hits":[$toolCall,$user]},
                        |{"sessionId":"s8","title":"Read the bundle","updatedAt":2000,"hits":[$toolOutput,$toolCall]}]}""".trimMargin().replace("\n", ""),
                ),
            )
            val search = SessionSearch(scope, MutableStateFlow(mapOf(localId to runBlocking { daemons.connect(daemon) })))
            compose.setContent {
                val state by search.state.collectAsState()
                FactoryTheme { AllSessionsScreen(loaded, machines, state, search::search, search::retry, {}, { _, _, _ -> }) }
            }
            compose.onNode(hasSetTextAction()).performTextInput("stopwatch")
            compose.waitUntil(5_000) { compose.onAllNodesWithText("Read the bundle").fetchSemanticsNodes().isNotEmpty() }
            compose.saveShot("121-search-snippets")

            compose.onNodeWithText("Add stopwatch.py with a Stopwatch class").assertIsDisplayed()
            listOf("command", "McpConfigs", "\\").forEach {
                assertEquals("'$it' shows in a snippet", 0, compose.onAllNodesWithText(it, substring = true).fetchSemanticsNodes().size)
            }
        } finally {
            scope.cancel()
            daemons.close()
        }
    }

    @Test
    fun recreationKeepsTheQueryAndTheRealResultsWithoutAskingAgain() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val daemons = DaemonHarness(ApprovalsBroker())
        try {
            val daemon = ScriptedDaemon(
                "[]",
                answers = mapOf(
                    "daemon.search_sessions" to """{"query":"flaky","sessions":[{"sessionId":"s1","title":"Fix CI","updatedAt":1000,"hits":[{"docId":"d","kind":"message_text","messageRole":"user","snippets":["why is it flaky"]}]}]}""",
                ),
            )
            val search = SessionSearch(scope, MutableStateFlow(mapOf(localId to runBlocking { daemons.connect(daemon) })))
            val restoration = StateRestorationTester(compose)
            restoration.setContent {
                val state by search.state.collectAsState()
                FactoryTheme { AllSessionsScreen(loaded, machines, state, search::search, search::retry, {}, { _, _, _ -> }) }
            }
            compose.onNode(hasSetTextAction()).performTextInput("flaky")
            compose.waitUntil(5_000) { compose.onAllNodesWithText("why is it flaky").fetchSemanticsNodes().isNotEmpty() }

            restoration.emulateSavedInstanceStateRestore()
            compose.mainClock.advanceTimeBy(1_000)
            compose.waitForIdle()
            compose.onNode(hasSetTextAction()).assertTextEquals("flaky")
            compose.onNodeWithText("why is it flaky").assertIsDisplayed()
            assertEquals(1, daemon.calls.count { it.first == "daemon.search_sessions" })
        } finally {
            scope.cancel()
            daemons.close()
        }
    }

    @Test
    fun pagesAndSettingsTabsOnlyShowWhenNavigationCallbackIsProvided() {
        show()
        assertEquals(0, compose.onAllNodesWithText("Pages").fetchSemanticsNodes().size)
        assertEquals(0, compose.onAllNodesWithText("Settings").fetchSemanticsNodes().size)
        compose.onNodeWithText("Actions").assertIsDisplayed()
    }

    @Test
    fun tappingPagesAndSettingsRowsInvokesOnNavigateTarget() {
        val navigated = mutableListOf<SearchTarget>()
        compose.setContent {
            FactoryTheme {
                AllSessionsScreen(
                    sessions = loaded,
                    machines = machines,
                    search = SearchState.Idle,
                    onSearch = { _, _ -> },
                    onRetry = {},
                    onBack = {},
                    onOpen = { _, _, _ -> },
                    onNavigateTarget = { navigated += it },
                )
            }
        }
        compose.onNodeWithText("Pages").performClick()
        compose.onNodeWithText("New Session").performClick()
        compose.onNodeWithText("Automations").performClick()
        compose.onNodeWithText("Mission Control").performClick()
        val verticalList = SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange)
        compose.onNode(verticalList).performScrollToNode(hasText("Inbox"))
        compose.onNodeWithText("Inbox").performClick()
        compose.onNode(verticalList).performScrollToNode(hasText("Settings") and !SemanticsMatcher.expectValue(SemanticsProperties.Role, androidx.compose.ui.semantics.Role.Tab))
        compose.onNode(hasText("Settings") and !SemanticsMatcher.expectValue(SemanticsProperties.Role, androidx.compose.ui.semantics.Role.Tab)).performClick()

        compose.onNode(hasText("Settings") and SemanticsMatcher.expectValue(SemanticsProperties.Role, androidx.compose.ui.semantics.Role.Tab)).performClick()
        compose.onNodeWithText("General").performClick()
        compose.onNodeWithText("Appearance").performClick()
        compose.onNodeWithText("Notifications").performClick()

        assertEquals(
            listOf(
                SearchTarget.NewSession,
                SearchTarget.Automations,
                SearchTarget.Missions,
                SearchTarget.Inbox,
                SearchTarget.Settings,
                SearchTarget.SettingsGeneral,
                SearchTarget.SettingsAppearance,
                SearchTarget.SettingsNotifications,
            ),
            navigated,
        )
    }

    @Test
    fun lookBackWindowFiltersByAgeResetsWithActivityBucketsAndClearFiltersRestoresAll() {
        val nowMs = 1_760_980_000_000L
        val sevenDaysMs = 7L * 86_400_000L
        val aged = listOf(
            SessionSummary("exact-7d", localId, "Exact boundary", SessionStatus.Idle, "/repo", (nowMs - sevenDaysMs) / 1000),
            SessionSummary("older-7d", localId, "Older than 7d", SessionStatus.Idle, "/repo", (nowMs - sevenDaysMs) / 1000 - 1),
            SessionSummary("recent", localId, "Fresh session", SessionStatus.Working, "/repo", nowMs / 1000 - 60),
        )
        assertEquals(
            listOf("recent", "exact-7d"),
            filterSessions(aged, null, null, emptySet(), nowMs, LookBackWindow.SevenDays).map { it.id },
        )

        show(sessions = SessionsState.Loaded(groupProjects(aged, emptyMap())), clock = { nowMs })
        compose.onNodeWithText("7d").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Fresh session").assertIsDisplayed()
        assertEquals(0, compose.onAllNodesWithText("Older than 7d").fetchSemanticsNodes().size)

        // Picking an activity bucket resets lookBack to All.
        toggleActivityBucket("Over 30 days ago")
        assertEquals(0, compose.onAllNodesWithText("Fresh session").fetchSemanticsNodes().size)

        // Picking a look-back window clears the activity bucket.
        compose.onNodeWithText("7d").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Fresh session").assertIsDisplayed()

        // Clear filters restores all sessions including the older one.
        openFilters()
        compose.onNodeWithText("Clear filters").performClick()
        closeFilters()
        compose.onNodeWithText("Older than 7d").assertIsDisplayed()
    }

    @Test
    fun sortByTitleAndGroupByProjectOrderAndGroupSessions() {
        val nowMs = 1_760_980_000_000L
        val unsorted = listOf(
            SessionSummary("s-zeta", localId, "Zeta task", SessionStatus.Idle, "/work/alpha", 300),
            SessionSummary("s-alpha", localId, "Alpha task", SessionStatus.Idle, "/work/beta", 100),
            SessionSummary("s-mid", remoteId, "Middle task", SessionStatus.Working, "/work/alpha", 200),
        )
        assertEquals(
            listOf("s-alpha", "s-mid", "s-zeta"),
            filterSessions(unsorted, null, null, sortBy = SessionSortBy.Title).map { it.id },
        )
        val unsortedMatches = listOf(
            SearchMatch(localId, "s-zeta", "Zeta task", 300_000, snippetOf("hit")),
            SearchMatch(localId, "s-alpha", "Alpha task", 100_000, snippetOf("hit")),
        )
        assertEquals(
            listOf("s-alpha", "s-zeta"),
            filterMatches(unsortedMatches, unsorted, null, emptySet(), nowMs, sortBy = SessionSortBy.Title).map { it.sessionId },
        )

        show(sessions = SessionsState.Loaded(groupProjects(unsorted, emptyMap())), clock = { nowMs })
        openFilters()
        compose.onNodeWithText("Group by").performClick()
        compose.onNodeWithText("Project").performClick()
        compose.onNodeWithText("Sort by").performClick()
        compose.onNodeWithText("Title").performClick()
        closeFilters()

        compose.onNodeWithText("BETA").assertIsDisplayed()
        compose.onNodeWithText("ALPHA").assertIsDisplayed()
        compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasText("Zeta task"))
        val middleY = compose.onNodeWithText("Middle task").fetchSemanticsNode().boundsInRoot.top
        val zetaY = compose.onNodeWithText("Zeta task").fetchSemanticsNode().boundsInRoot.top
        assertTrue("Middle task should sort before Zeta task within ALPHA", middleY < zetaY)
    }

    @Test
    fun searchMatchRowAlwaysShowsMachineNameWithOrWithoutSnippet() {
        val results = SearchState.Results(
            query = "token",
            matches = listOf(
                SearchMatch(localId, "s1", "Fix CI", 300_000, snippetOf("matching <mark>token</mark>")),
                SearchMatch(remoteId, "s2", "Deploy", 200_000, snippet = null),
            ),
            asked = setOf(localId, remoteId),
        )
        show(search = results)
        compose.onNodeWithText("cachyos", substring = true).assertIsDisplayed()
        compose.onNodeWithText("aevum", substring = true).assertIsDisplayed()
    }

    @Test
    fun filterChoiceRowsExposeSelectionSemanticsAndGroupByAppliesToSearchResults() {
        val results = SearchState.Results(
            query = "token",
            matches = listOf(
                SearchMatch(localId, "s1", "Fix CI", 300_000, snippetOf("matching <mark>token</mark>")),
                SearchMatch(remoteId, "s2", "Deploy", 200_000, snippetOf("another <mark>token</mark>")),
            ),
            asked = setOf(localId, remoteId),
        )
        show(search = results)
        openFilters()
        compose.onNodeWithText("Group by").performClick()
        compose.onNode(androidx.compose.ui.test.isSelectable() and hasText("None")).assertIsSelected()
        compose.onNode(androidx.compose.ui.test.isSelectable() and hasText("Computer")).performClick()
        compose.onNodeWithText("Group by").performClick()
        compose.onNode(androidx.compose.ui.test.isSelectable() and hasText("Computer")).assertIsSelected()
        compose.onNodeWithContentDescription("Back").performClick()
        closeFilters()

        compose.onNodeWithText("CACHYOS").assertIsDisplayed()
        compose.onNodeWithText("AEVUM").assertIsDisplayed()

        // Computer filter immediately scopes search matches to the picked machine.
        assertEquals(
            listOf("s1"),
            filterMatches(results.matches, emptyList(), status = null, machine = localId).map { it.sessionId },
        )
        openFilters()
        compose.onAllNodesWithText("Computer")[0].performClick()
        compose.onNode(androidx.compose.ui.test.isSelectable() and hasText("cachyos")).performClick()
        closeFilters()
        compose.onNodeWithText("Fix CI").assertIsDisplayed()
        assertEquals(0, compose.onAllNodesWithText("Deploy").fetchSemanticsNodes().size)
    }

    @Test
    fun projectFilterNarrowsSessionsAndSearchMatches() {
        val alphaSession = SessionSummary("s-a", localId, "Alpha work", SessionStatus.Idle, "/work/alpha", 300)
        val betaSession = SessionSummary("s-b", localId, "Beta work", SessionStatus.Idle, "/work/beta", 200)
        val both = listOf(alphaSession, betaSession)
        assertEquals(
            listOf("s-a"),
            filterSessions(both, machineId = null, status = null, project = "alpha").map { it.id },
        )
        val matches = listOf(
            SearchMatch(localId, "s-a", "Alpha work", 300_000, snippetOf("hit")),
            SearchMatch(localId, "s-b", "Beta work", 200_000, snippetOf("hit")),
        )
        assertEquals(
            listOf("s-a"),
            filterMatches(matches, both, status = null, project = "alpha").map { it.sessionId },
        )

        show(sessions = SessionsState.Loaded(groupProjects(both, emptyMap())))
        openFilters()
        compose.onNodeWithText("Project").performClick()
        compose.onNode(androidx.compose.ui.test.isSelectable() and hasText("alpha")).performClick()
        closeFilters()

        compose.onNodeWithText("Alpha work").assertIsDisplayed()
        assertEquals(0, compose.onAllNodesWithText("Beta work").fetchSemanticsNodes().size)
    }

    @Test
    fun openingFiltersSheetHidesUnderlyingContentFromAccessibility() {
        show()
        compose.onNodeWithText("Fix CI").assertIsDisplayed()
        compose.onNodeWithText("Look back").assertIsDisplayed()

        openFilters()
        compose.onNodeWithText("FILTERS").assertIsDisplayed()
        compose.onNodeWithText("Last activity").assertIsDisplayed()
        assertEquals(0, compose.onAllNodesWithText("Fix CI").fetchSemanticsNodes().size)
        assertEquals(0, compose.onAllNodesWithText("Look back").fetchSemanticsNodes().size)

        closeFilters()
        compose.onNodeWithText("Fix CI").assertIsDisplayed()
        compose.onNodeWithText("Look back").assertIsDisplayed()
    }

    @Test
    fun lookBackChipsMeetMinimum44dpTouchTarget() {
        show()
        listOf("7d", "30d", "90d").forEach { label ->
            compose.onNodeWithText(label)
                .assertWidthIsAtLeast(44.dp)
                .assertHeightIsAtLeast(44.dp)
        }
        compose.onAllNodesWithText("All")[compose.onAllNodesWithText("All").fetchSemanticsNodes().lastIndex]
            .assertWidthIsAtLeast(44.dp)
            .assertHeightIsAtLeast(44.dp)
    }

    @Test
    fun groupByComputerKeysByMachineIdAndDisambiguatesDuplicateDisplayNames() {
        val m1 = MachineId("m1")
        val m2 = MachineId("m2")
        val dupMachines = listOf(
            MachineUi(Machine(m1, "Workstation", Kind.BYOM, "", "", emptyList(), null, ConnectionMode.RELAY), MachineStatus.Online),
            MachineUi(Machine(m2, "Workstation", Kind.BYOM, "", "", emptyList(), null, ConnectionMode.RELAY), MachineStatus.Online),
        )
        val dupSessions = listOf(
            SessionSummary("s1", m1, "First box task", SessionStatus.Idle, "/repo", 300),
            SessionSummary("s2", m2, "Second box task", SessionStatus.Idle, "/repo", 200),
        )
        val dupMatches = listOf(
            SearchMatch(m1, "s1", "First box task", 300_000, snippetOf("hit <mark>token</mark>")),
            SearchMatch(m2, "s2", "Second box task", 200_000, snippetOf("hit <mark>token</mark>")),
        )
        assertEquals(
            mapOf(m1 to "Workstation (m1)", m2 to "Workstation (m2)"),
            computerGroupLabels(listOf(m1, m2), mapOf(m1 to "Workstation", m2 to "Workstation")),
        )

        var searchState by mutableStateOf<SearchState>(SearchState.Idle)
        compose.setContent {
            back = LocalOnBackPressedDispatcherOwner.current?.onBackPressedDispatcher
            FactoryTheme {
                AllSessionsScreen(
                    sessions = SessionsState.Loaded(groupProjects(dupSessions, emptyMap())),
                    machines = dupMachines,
                    search = searchState,
                    onSearch = { _, _ -> },
                    onRetry = {},
                    onBack = {},
                    onOpen = { _, _, _ -> },
                )
            }
        }
        openFilters()
        compose.onNodeWithText("Group by").performClick()
        compose.onNode(androidx.compose.ui.test.isSelectable() and hasText("Computer")).performClick()
        closeFilters()

        compose.onNodeWithText("WORKSTATION (M1)").assertIsDisplayed()
        compose.onNodeWithText("WORKSTATION (M2)").assertIsDisplayed()
        compose.onNodeWithText("First box task").assertIsDisplayed()
        compose.onNodeWithText("Second box task").assertIsDisplayed()

        searchState = SearchState.Results("token", dupMatches, asked = setOf(MachineId("m1"), MachineId("m2")))
        compose.waitForIdle()
        compose.onNodeWithText("WORKSTATION (M1)").assertIsDisplayed()
        compose.onNodeWithText("WORKSTATION (M2)").assertIsDisplayed()
    }

    @Test
    fun searchSectionHeaderOmitsMatchTotalWhenAnyMatchCountIsUnknown() {
        var results by mutableStateOf(
            SearchState.Results(
                query = "token",
                matches = listOf(
                    SearchMatch(localId, "s1", "Fix CI", 300_000, snippetOf("first <mark>token</mark>"), matchCount = 3),
                    SearchMatch(remoteId, "s2", "Deploy", 200_000, snippetOf("second <mark>token</mark>"), matchCount = 2),
                ),
                asked = setOf(localId, remoteId),
            ),
        )
        compose.setContent {
            FactoryTheme {
                AllSessionsScreen(loaded, machines, results, { _, _ -> }, {}, {}, { _, _, _ -> })
            }
        }
        compose.onNodeWithText("SESSIONS (5 MATCHES IN 2 SESSIONS)").assertIsDisplayed()
        compose.onNodeWithText("3 matches").assertIsDisplayed()

        results = results.copy(
            matches = listOf(
                SearchMatch(localId, "s1", "Fix CI", 300_000, snippetOf("first <mark>token</mark>"), matchCount = null),
                SearchMatch(remoteId, "s2", "Deploy", 200_000, snippetOf("second <mark>token</mark>"), matchCount = 2),
            ),
        )
        compose.waitForIdle()
        compose.onNodeWithText("SESSIONS (2)").assertIsDisplayed()
        assertEquals(0, compose.onAllNodesWithText("MATCHES IN", substring = true).fetchSemanticsNodes().size)
        assertEquals(0, compose.onAllNodesWithText("3 matches").fetchSemanticsNodes().size)
        compose.onNodeWithText("2 matches").assertIsDisplayed()
    }

    @Test
    fun emptyRestoredMachineFilterDoesNotCrashAndSearchesAcrossAllMachines() {
        val asked = mutableListOf<Pair<String, Set<MachineId>?>>()
        var shown by mutableStateOf(true)
        var snapshot: Map<String, List<Any?>>? = null
        var registry: SaveableStateRegistry? = null
        compose.setContent {
            back = LocalOnBackPressedDispatcherOwner.current?.onBackPressedDispatcher
            if (shown) {
                val restored = remember { SaveableStateRegistry(snapshot) { true } }.also { registry = it }
                CompositionLocalProvider(LocalSaveableStateRegistry provides restored) {
                    FactoryTheme {
                        AllSessionsScreen(
                            sessions = loaded,
                            machines = machines,
                            search = SearchState.Idle,
                            onSearch = { query, scope -> asked += query to scope },
                            onRetry = {},
                            onBack = {},
                            onOpen = { _, _, _ -> },
                        )
                    }
                }
            }
        }

        pickMachineFilter("aevum")
        compose.onNodeWithText("Deploy").assertIsDisplayed()
        assertEquals(0, compose.onAllNodesWithText("Fix CI").fetchSemanticsNodes().size)

        var replaced = 0
        snapshot = checkNotNull(registry).performSave().mapValues { (_, values) ->
            values.map { item ->
                if (item is MutableState<*> && item.value == "aevum") {
                    replaced++
                    mutableStateOf<String?>("")
                } else {
                    item
                }
            }
        }
        assertEquals(1, replaced)

        shown = false
        compose.waitForIdle()
        asked.clear()
        shown = true
        compose.mainClock.advanceTimeBy(1_000)
        compose.waitForIdle()

        compose.onNodeWithText("Fix CI").assertIsDisplayed()
        compose.onNodeWithText("Deploy").assertIsDisplayed()
        openFilters()
        assertEquals(0, compose.onAllNodesWithText("Clear filters").fetchSemanticsNodes().size)
        closeFilters()

        compose.onNode(hasSetTextAction()).performTextInput("flaky")
        compose.waitUntil(3_000) { asked.any { it.first == "flaky" } }
        assertEquals("flaky" to null, asked.last())
    }

    @Test
    fun searchFieldFocusesOnOpen() {
        show()
        compose.onNode(hasSetTextAction()).assertIsFocused()
    }

    @Test
    fun searchFieldSkipsAutofocusWhenFiltersSheetCoversScreen() {
        compose.setContent {
            back = LocalOnBackPressedDispatcherOwner.current?.onBackPressedDispatcher
            FactoryTheme {
                AllSessionsScreen(
                    sessions = loaded,
                    machines = machines,
                    search = SearchState.Idle,
                    onSearch = { _, _ -> },
                    onRetry = {},
                    onBack = {},
                    onOpen = { _, _, _ -> },
                    initialFiltersOpen = true,
                )
            }
        }
        assertEquals(0, compose.onAllNodes(hasSetTextAction()).fetchSemanticsNodes().size)
        compose.onNode(hasSetTextAction(), useUnmergedTree = true).assertIsNotFocused()

        closeFilters()
        compose.onNode(hasSetTextAction()).assertIsFocused()
    }

    @Test
    fun closingSearchResetsSavedQueryForNextOpen() {
        val router = NavRouter(NavStack(listOf(Screen.AllSessions)))
        compose.setContent {
            val saved = rememberSaveableStateHolder()
            SideEffect {
                router.bind(clearSearch = { saved.removeState("all sessions") })
            }
            FactoryTheme {
                if (router.top == Screen.AllSessions) {
                    saved.SaveableStateProvider("all sessions") {
                        AllSessionsScreen(
                            sessions = loaded,
                            machines = machines,
                            search = SearchState.Idle,
                            onSearch = { _, _ -> },
                            onRetry = {},
                            onBack = { router.requestClose(Screen.AllSessions) },
                            onOpen = { _, _, _ -> },
                        )
                    }
                }
            }
        }

        compose.onNode(hasSetTextAction()).performTextInput("stale query")
        compose.onNode(hasSetTextAction()).assertTextEquals("stale query")

        compose.onNodeWithText("Cancel").performClick()
        compose.waitForIdle()
        assertEquals(null, router.top)

        compose.runOnUiThread { router.requestFromHome(Screen.AllSessions) }
        compose.waitForIdle()
        compose.onNode(hasSetTextAction()).assertTextEquals("Search", "").assertIsFocused()
    }

    @Test
    @Config(qualifiers = "w360dp-h640dp-xxhdpi")
    fun lookBackBarHidesWhileImeIsOpenSoResultsHaveRoomAndReturnsWhenImeCloses() {
        var hostView: View? = null
        val match = SearchMatch(localId, "s1", "Fix CI", 300_000, snippetOf("matching <mark>token</mark>"))
        val results = SearchState.Results(
            query = "token",
            matches = listOf(match),
            asked = setOf(localId, remoteId),
            capped = setOf(localId),
            cloudCapped = setOf(remoteId),
        )
        compose.setContent {
            hostView = LocalView.current
            FactoryTheme {
                AllSessionsScreen(
                    sessions = loaded,
                    machines = machines,
                    search = results,
                    onSearch = { _, _ -> },
                    onRetry = {},
                    onBack = {},
                    onOpen = { _, _, _ -> },
                )
            }
        }
        compose.onNodeWithText("Look back").assertIsDisplayed()

        fun dispatchIme(imeDp: Int) {
            compose.runOnUiThread {
                val content = checkNotNull(hostView).rootView.findViewById<View>(android.R.id.content)
                val imePx = (imeDp * content.resources.displayMetrics.density).toInt()
                val insets = WindowInsetsCompat.Builder()
                    .setInsets(WindowInsetsCompat.Type.ime(), Insets.of(0, 0, 0, imePx))
                    .setVisible(WindowInsetsCompat.Type.ime(), imePx > 0)
                    .build()
                ViewCompat.dispatchApplyWindowInsets(content, insets)
            }
            compose.waitForIdle()
        }

        val imeDp = 280
        dispatchIme(imeDp)
        assertEquals(0, compose.onAllNodesWithText("Look back").fetchSemanticsNodes().size)
        val firstMatch = compose.onNodeWithText("Fix CI").assertIsDisplayed().getUnclippedBoundsInRoot()
        assertTrue("first match must fit above IME: $firstMatch", firstMatch.bottom <= (640 - imeDp).dp)

        dispatchIme(0)
        compose.onNodeWithText("Look back").assertIsDisplayed()
    }

    @Test
    fun lookBackBarHidesOnNonSessionTabsAndPlaceholderMatchesEachTab() {
        compose.setContent {
            FactoryTheme {
                AllSessionsScreen(
                    sessions = loaded,
                    machines = machines,
                    search = SearchState.Idle,
                    onSearch = { _, _ -> },
                    onRetry = {},
                    onBack = {},
                    onOpen = { _, _, _ -> },
                    onNavigateTarget = {},
                )
            }
        }
        val tabRole = SemanticsMatcher.expectValue(SemanticsProperties.Role, androidx.compose.ui.semantics.Role.Tab)

        compose.onNodeWithText("Search").assertIsDisplayed()
        compose.onNodeWithText("Look back").assertIsDisplayed()

        compose.onNode(hasText("Sessions") and tabRole).performClick()
        compose.onNodeWithText("Search sessions").assertIsDisplayed()
        compose.onNodeWithText("Look back").assertIsDisplayed()

        compose.onNode(hasText("Pages") and tabRole).performClick()
        compose.onNodeWithText("Search pages").assertIsDisplayed()
        assertEquals(0, compose.onAllNodesWithText("Look back").fetchSemanticsNodes().size)

        compose.onNode(hasText("Settings") and tabRole).performClick()
        compose.onNodeWithText("Search settings").assertIsDisplayed()
        assertEquals(0, compose.onAllNodesWithText("Look back").fetchSemanticsNodes().size)

        compose.onNode(hasText("Actions") and tabRole).performClick()
        compose.onNodeWithText("Search actions").assertIsDisplayed()
        assertEquals(0, compose.onAllNodesWithText("Look back").fetchSemanticsNodes().size)
    }

    @Test
    fun searchAllHistoryIsOnlyOfferedWhenTimeWindowIsNarrowed() {
        val nowMs = 1_760_980_000_000L
        val recent = SessionSummary("s1", localId, "Fix CI", SessionStatus.Idle, "/repo", nowMs / 1000 - 60)
        val results = SearchState.Results(
            query = "token",
            matches = listOf(SearchMatch(localId, "s1", "Fix CI", nowMs - 60_000, snippetOf("matching <mark>token</mark>"))),
            asked = setOf(localId),
        )
        val tabRole = SemanticsMatcher.expectValue(SemanticsProperties.Role, androidx.compose.ui.semantics.Role.Tab)
        compose.setContent {
            FactoryTheme {
                AllSessionsScreen(
                    sessions = SessionsState.Loaded(groupProjects(listOf(recent), emptyMap())),
                    machines = machines,
                    search = results,
                    onSearch = { _, _ -> },
                    onRetry = {},
                    onBack = {},
                    onOpen = { _, _, _ -> },
                    clock = { nowMs },
                    onNavigateTarget = {},
                )
            }
        }

        // Default look-back is All: Search all history must not appear in results or on Actions tab.
        assertEquals(0, compose.onAllNodesWithText("Search all history").fetchSemanticsNodes().size)
        compose.onNode(hasText("Actions") and tabRole).performClick()
        assertEquals(0, compose.onAllNodesWithText("Search all history").fetchSemanticsNodes().size)
        compose.onNodeWithText("No actions available right now.").assertIsDisplayed()

        // Narrow to 7d: Search all history appears in both results and Actions tab, and tapping it expands back to All.
        compose.onNode(hasText("All") and tabRole).performClick()
        compose.onNodeWithText("7d").performClick()
        compose.onNodeWithText("Search all history").assertIsDisplayed()

        compose.onNode(hasText("Actions") and tabRole).performClick()
        compose.onNodeWithText("Search all history").assertIsDisplayed().performClick()
        assertEquals(0, compose.onAllNodesWithText("Search all history").fetchSemanticsNodes().size)
    }

    @Test
    fun onAllTabMatchingPagesAndSettingsRenderAboveSessions() {
        val nowMs = 1_760_980_000_000L
        val matches = (1..20).map { i ->
            SearchMatch(localId, "match-$i", "Appearance notes $i", nowMs - i * 60_000L, snippetOf("tune <mark>appearance</mark> $i"))
        }
        compose.setContent {
            FactoryTheme {
                AllSessionsScreen(
                    sessions = loaded,
                    machines = machines,
                    search = SearchState.Results("appearance", matches, asked = setOf(localId)),
                    onSearch = { _, _ -> },
                    onRetry = {},
                    onBack = {},
                    onOpen = { _, _, _ -> },
                    clock = { nowMs },
                    onNavigateTarget = {},
                    initialQuery = "appearance",
                )
            }
        }

        val settingsHeaderY = compose.onNodeWithText("SETTINGS").assertIsDisplayed().getUnclippedBoundsInRoot().top
        val appearanceRowY = compose.onNodeWithText("Appearance").assertIsDisplayed().getUnclippedBoundsInRoot().top
        val sessionsHeaderY = compose.onNodeWithText("SESSIONS (20)").assertIsDisplayed().getUnclippedBoundsInRoot().top
        val firstSessionY = compose.onNodeWithText("Appearance notes 1").assertIsDisplayed().getUnclippedBoundsInRoot().top
        assertTrue("SETTINGS header must appear above SESSIONS header", settingsHeaderY < sessionsHeaderY)
        assertTrue("Matching setting row must appear above first session row", appearanceRowY < firstSessionY)
    }

    @Test
    fun longPressingIdleAndMatchedSessionRowsTriggersSessionActionsWhileTapStillOpens() {
        val opened = mutableListOf<Triple<MachineId, String, String>>()
        val longPressed = mutableListOf<Triple<MachineId, String, String>>()
        var search by mutableStateOf<SearchState>(SearchState.Idle)
        compose.setContent {
            FactoryTheme {
                AllSessionsScreen(
                    sessions = loaded,
                    machines = machines,
                    search = search,
                    onSearch = { _, _ -> },
                    onRetry = {},
                    onBack = {},
                    onOpen = { m, s, t -> opened += Triple(m, s, t) },
                    onSessionLongPress = { m, s, t -> longPressed += Triple(m, s, t) },
                )
            }
        }

        compose.onNodeWithText("Fix CI").performClick()
        assertEquals(listOf(Triple(localId, "s1", "Fix CI")), opened)
        assertTrue(longPressed.isEmpty())

        compose.onNodeWithText("Deploy").performTouchInput { longClick() }
        assertEquals(listOf(Triple(remoteId, "s2", "Deploy")), longPressed)
        assertEquals(1, opened.size)

        search = SearchState.Results(
            query = "token",
            matches = listOf(SearchMatch(localId, "s1", "Fix CI", 300_000, snippetOf("matching <mark>token</mark>"))),
            asked = setOf(localId),
        )
        compose.waitForIdle()
        compose.onNodeWithText("Fix CI").performTouchInput { longClick() }
        assertEquals(Triple(localId, "s1", "Fix CI"), longPressed.last())
        assertEquals(1, opened.size)
    }

    @Test
    @Config(qualifiers = "w360dp-h640dp-xxhdpi")
    fun typingAQueryFromScrollableIdleSearchRevealsNewlyInsertedTopSectionsInViewport() {
        val nowMs = 1_760_980_000_000L
        val many = (1..25).map { i ->
            SessionSummary("s$i", localId, "Session item $i", SessionStatus.Idle, "/repo", nowMs / 1000 - i * 60L)
        }
        compose.setContent {
            FactoryTheme {
                AllSessionsScreen(
                    sessions = SessionsState.Loaded(groupProjects(many, emptyMap())),
                    machines = machines,
                    search = SearchState.Idle,
                    onSearch = { _, _ -> },
                    onRetry = {},
                    onBack = {},
                    onOpen = { _, _, _ -> },
                    clock = { nowMs },
                    onNavigateTarget = {},
                )
            }
        }
        compose.onNodeWithText("SESSIONS (25)").assertIsDisplayed()
        assertEquals(0, compose.onAllNodesWithText("SETTINGS").fetchSemanticsNodes().size)

        compose.onNode(hasSetTextAction()).performTextInput("appearance")
        compose.waitForIdle()
        val rootBounds = compose.onRoot().getUnclippedBoundsInRoot()
        val settingsHeader = compose.onNodeWithText("SETTINGS").assertIsDisplayed().getUnclippedBoundsInRoot()
        val appearanceRow = compose.onNodeWithText("Appearance").assertIsDisplayed().getUnclippedBoundsInRoot()
        assertTrue("SETTINGS header must be visible inside viewport", settingsHeader.top >= rootBounds.top && settingsHeader.bottom <= rootBounds.bottom)
        assertTrue("Appearance row must be visible inside viewport", appearanceRow.top >= rootBounds.top && appearanceRow.bottom <= rootBounds.bottom)

        compose.onNode(hasSetTextAction()).performTextClearance()
        compose.onNode(hasSetTextAction()).performTextInput("missions")
        compose.waitForIdle()
        val pagesHeader = compose.onNodeWithText("PAGES").assertIsDisplayed().getUnclippedBoundsInRoot()
        val missionRow = compose.onNodeWithText("Mission Control").assertIsDisplayed().getUnclippedBoundsInRoot()
        assertTrue("PAGES header must be visible inside viewport", pagesHeader.top >= rootBounds.top && pagesHeader.bottom <= rootBounds.bottom)
        assertTrue("Mission Control row must be visible inside viewport", missionRow.top >= rootBounds.top && missionRow.bottom <= rootBounds.bottom)
    }
}
