package dev.parthd.android.home

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import dev.parthd.android.machines.ConnectionMode
import dev.parthd.android.machines.Kind
import dev.parthd.android.machines.Machine
import dev.parthd.android.machines.MachineStatus
import dev.parthd.android.machines.MachineUi
import dev.parthd.android.sessions.SearchMatch
import dev.parthd.android.sessions.SearchState
import dev.parthd.android.sessions.SessionStatus
import dev.parthd.android.sessions.SessionSummary
import dev.parthd.android.ui.theme.FactoryTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class AllSessionsScreenTest {
    @get:Rule val compose = createComposeRule()

    private val sessions = listOf(
        SessionSummary("s1", "cachyos", "Fix CI", SessionStatus.Working, "/repo", 300),
        SessionSummary("s2", "aevum", "Deploy", SessionStatus.Idle, "/app", 200),
        SessionSummary("s3", "cachyos", "Answer me", SessionStatus.WaitingForYou, "/repo", 100),
    )

    @Test
    fun bothFiltersNarrowTheListAndAMatchWithNoKnownStatusShowsOnlyUnderAll() {
        assertEquals(listOf("s1", "s3"), filterSessions(sessions, "cachyos", null).map { it.id })
        assertEquals(listOf("s3"), filterSessions(sessions, null, SessionStatus.WaitingForYou).map { it.id })
        assertEquals(emptyList<String>(), filterSessions(sessions, "aevum", SessionStatus.Working).map { it.id })

        val matches = listOf(SearchMatch("cachyos", "s1", "Fix CI", 1, null), SearchMatch("cachyos", "s7", "Unlisted", 2, null))
        assertEquals(listOf("s1", "s7"), filterMatches(matches, sessions, null).map { it.sessionId })
        assertEquals(listOf("s1"), filterMatches(matches, sessions, SessionStatus.Working).map { it.sessionId })
    }

    @Test
    fun typingSearchesAfterAPauseAndAMatchOpensItsSession() {
        val asked = mutableListOf<Pair<String, Set<String>?>>()
        val opened = mutableListOf<String>()
        var state by mutableStateOf<SearchState>(SearchState.Idle)
        compose.setContent {
            FactoryTheme {
                AllSessionsScreen(
                    sessions = sessions,
                    machines = emptyList(),
                    search = state,
                    onSearch = { query, machines -> asked += query to machines },
                    onBack = {},
                    onOpen = { _, id, _ -> opened += id },
                )
            }
        }
        compose.onNodeWithText("Fix CI").assertIsDisplayed()
        compose.mainClock.autoAdvance = false
        compose.onNode(hasSetTextAction()).performTextInput("flaky")
        compose.mainClock.advanceTimeBy(200)
        assertEquals(emptyList<String>(), asked.map { it.first }.filter { it.isNotEmpty() })
        compose.mainClock.advanceTimeBy(400)
        assertEquals("flaky" to null, asked.last())

        compose.mainClock.autoAdvance = true
        state = SearchState.Done("flaky", listOf(SearchMatch("cachyos", "s1", "Fix CI", 1_000, "why is it flaky")), emptySet())
        compose.onNodeWithText("why is it flaky").performClick()
        assertEquals(listOf("s1"), opened)
    }

    @Test
    fun aMachineChipScopesTheSearchAndAStatusChipAsksNothing() {
        val asked = mutableListOf<Pair<String, Set<String>?>>()
        val machines = listOf("cachyos", "aevum").map { MachineUi(Machine(it, it, Kind.BYOM, "", "", emptyList(), null, ConnectionMode.RELAY), MachineStatus.Online) }
        compose.setContent { FactoryTheme { AllSessionsScreen(sessions, machines, SearchState.Idle, { query, scope -> asked += query to scope }, {}, { _, _, _ -> }) } }
        compose.onNode(hasSetTextAction()).performTextInput("flaky")
        compose.waitUntil(3_000) { asked.any { it.first == "flaky" } }

        compose.onNodeWithText("aevum").performClick()
        compose.waitUntil(3_000) { asked.last() == ("flaky" to setOf("aevum")) }
        val before = asked.size
        // The chip row comes before the list, whose Working session also reads "Working".
        compose.onAllNodesWithText("Working")[0].performClick()
        compose.mainClock.advanceTimeBy(1_000)
        compose.waitForIdle()
        assertEquals(before, asked.size)
    }

    @Test
    fun recreationKeepsTheQueryAndDoesNotClearTheResults() {
        val asked = mutableListOf<String>()
        val restoration = StateRestorationTester(compose)
        restoration.setContent {
            FactoryTheme { AllSessionsScreen(sessions, emptyList(), SearchState.Done("flaky", emptyList(), emptySet()), { query, _ -> asked += query }, {}, { _, _, _ -> }) }
        }
        compose.onNode(hasSetTextAction()).performTextInput("flaky")
        compose.waitUntil(3_000) { "flaky" in asked }
        val before = asked.size

        restoration.emulateSavedInstanceStateRestore()
        compose.mainClock.advanceTimeBy(1_000)
        compose.waitForIdle()
        compose.onNode(hasSetTextAction()).assertTextEquals("flaky")
        // An empty query would clear the results the screen came back to.
        assertEquals(false, asked.drop(before).any { it.isEmpty() })
    }

    @Test
    fun aMachineThatDidNotAnswerIsNamed() {
        compose.setContent {
            FactoryTheme { AllSessionsScreen(sessions, emptyList(), SearchState.Done("flaky", emptyList(), setOf("aevum")), { _, _ -> }, {}, { _, _, _ -> }) }
        }
        compose.onNodeWithText("Search did not answer on aevum.").assertIsDisplayed()
        assertEquals(1, compose.onAllNodesWithText("No sessions mention \"flaky\".").fetchSemanticsNodes().size)
    }
}
