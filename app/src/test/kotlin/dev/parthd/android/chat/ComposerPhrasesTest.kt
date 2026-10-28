package dev.parthd.android.chat

import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import dev.parthd.android.settings.AppSettings
import dev.parthd.android.settings.AppTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Desktop's "Disable dynamic loading statuses" reaches the composer's status line through the app theme. */
@RunWith(RobolectricTestRunner::class)
class ComposerPhrasesTest {
    @get:Rule val compose = createComposeRule()

    private fun show(settings: AppSettings) {
        compose.mainClock.autoAdvance = false
        compose.setContent {
            AppTheme(settings, dark = true) {
                Composer(
                    draft = rememberTextFieldState(),
                    prompt = ComposerPrompt.FollowUp,
                    status = StatusMode.Pondering,
                    queued = 0,
                    working = true,
                    block = null,
                    onSend = {},
                    onStop = {},
                    controls = {},
                )
            }
        }
        compose.mainClock.advanceTimeByFrame()
    }

    @Test
    fun withTheSwitchOffThePhrasesRotate() {
        show(AppSettings())
        compose.onNodeWithText("Droid is thinking…").assertExists()
        compose.mainClock.advanceTimeBy(11_000)
        compose.onAllNodesWithText("Droid is thinking…").assertCountEquals(0)
    }

    @Test
    fun withTheSwitchOnTheFixedTextStays() {
        show(AppSettings(disableDynamicLoadingStatuses = true))
        compose.mainClock.advanceTimeBy(31_000)
        compose.onNodeWithText("Droid is thinking…").assertExists()
    }
}
