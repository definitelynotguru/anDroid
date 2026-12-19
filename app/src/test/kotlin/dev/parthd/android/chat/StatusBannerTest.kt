package dev.parthd.android.chat

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import org.junit.Assert.assertEquals
import dev.parthd.android.ui.theme.FactoryTheme
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class StatusBannerTest {
    @get:Rule val compose = createComposeRule()

    private var status by mutableStateOf<ChatStatus>(ChatStatus.Loading)

    @Before
    fun setUp() {
        compose.mainClock.autoAdvance = false
    }

    private fun show(initial: ChatStatus) {
        status = initial
        compose.setContent { FactoryTheme { StatusBanner(status, onRetry = {}) } }
        compose.mainClock.advanceTimeByFrame()
    }

    private fun switchTo(next: ChatStatus) {
        status = next
        // With autoAdvance off, the write reaches the recomposer only once its snapshot is applied.
        Snapshot.sendApplyNotifications()
        compose.mainClock.advanceTimeByFrame()
    }

    private fun assertShown(text: String) {
        compose.onNodeWithText(text).assertIsDisplayed()
    }

    private fun assertMissing(text: String) {
        compose.onNodeWithText(text).assertDoesNotExist()
    }

    @Test
    fun loadingTurnsSlowAfterEightSeconds() {
        show(ChatStatus.Loading)
        compose.mainClock.advanceTimeBy(7_900)
        assertShown(LOADING)
        assertMissing(SLOW)

        compose.mainClock.advanceTimeBy(200)
        assertShown(SLOW)
        assertMissing(LOADING)
    }

    @Test
    fun aReconnectDuringALongLoadDoesNotRestartTheSlowTimer() {
        show(ChatStatus.Loading)
        compose.mainClock.advanceTimeBy(7_000)
        switchTo(ChatStatus.Connecting)
        assertShown(CONNECTING)
        switchTo(ChatStatus.Loading)
        compose.mainClock.advanceTimeBy(2_000)

        assertShown(SLOW)
    }

    @Test
    fun connectingNeverShowsTheSlowText() {
        show(ChatStatus.Connecting)
        compose.mainClock.advanceTimeBy(10_000)

        assertShown(CONNECTING)
        assertMissing(SLOW)
    }

    @Test
    fun loadingAgainAfterReadyStartsAFreshTimer() {
        show(ChatStatus.Loading)
        compose.mainClock.advanceTimeBy(9_000)
        assertShown(SLOW)

        switchTo(ChatStatus.Ready)
        assertMissing(SLOW)
        switchTo(ChatStatus.Loading)
        compose.mainClock.advanceTimeBy(1_000)
        assertShown(LOADING)
        assertMissing(SLOW)

        compose.mainClock.advanceTimeBy(8_000)
        assertShown(SLOW)
    }

    @Test
    fun connectingOffersRetryNowOnlyWhenReconnectIsWired() {
        show(ChatStatus.Connecting)
        assertShown(CONNECTING)
        assertMissing("Retry now")
    }

    @Test
    fun connectingInvokesOnReconnectWhenProvided() {
        var reconnected = 0
        status = ChatStatus.Connecting
        compose.setContent { FactoryTheme { StatusBanner(status, onRetry = {}, onReconnect = { reconnected++ }) } }
        compose.mainClock.advanceTimeByFrame()
        assertShown(CONNECTING)
        compose.onNodeWithText("Retry now").performClick()
        assertEquals(1, reconnected)
    }

    @Test
    fun failedStatusDefaultsToNonUnreachableSoDaemonRefusalsKeepBanner() {
        val gone = ChatStatus.Failed("Session not found", gone = true)
        assertEquals(false, gone.unreachable)
        show(gone)
        assertShown("Could not load the session. Session not found")
        assertShown("Retry")
    }

    private companion object {
        const val CONNECTING = "Offline. Reconnecting…"
        const val LOADING = "Loading session"
        const val SLOW = "Still loading. Long sessions can take a minute the first time."
    }
}
