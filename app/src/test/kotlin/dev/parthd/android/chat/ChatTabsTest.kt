package dev.parthd.android.chat

import androidx.compose.foundation.layout.width
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.layout.Column
import dev.parthd.android.chat.changes.ChangesState
import dev.parthd.android.ui.theme.FactoryTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class ChatTabsTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun bothTabsShowAndChangesCanBeSelected() {
        var selected by mutableStateOf(ChatTab.Chat)
        compose.setContent {
            FactoryTheme { Column(Modifier.width(360.dp)) { Tabs(selected, ChangesState()) { selected = it } } }
        }
        compose.onNodeWithText("Chat").assertIsDisplayed()
        compose.onNodeWithText("Changes").assertIsDisplayed().performClick()
        assertEquals(ChatTab.Changes, selected)
    }
}
