package dev.parthd.android.chat.diff

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.dp
import dev.parthd.android.ui.theme.FactoryTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class DiffViewTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun singleGutterRendersOldAndNewLineNumbersAndSizesToWidestLine() {
        val lines = listOf(
            DiffLine(LineKind.Context, "val keep = 0", oldLine = 12344, newLine = 12344),
            DiffLine(LineKind.Removed, "val before = 1", oldLine = 12345, newLine = null),
            DiffLine(LineKind.Added, "val after = 2", oldLine = null, newLine = 12346),
        )
        assertEquals(28.dp, numberWidth(listOf(DiffLine(LineKind.Added, "x", newLine = 9))))
        assertEquals(52.dp, numberWidth(lines))

        compose.setContent {
            FactoryTheme {
                InlineDiff(FileDiff(path = "Large.kt", lines = lines), numbers = true)
            }
        }
        compose.onNodeWithText("12344").assertIsDisplayed()
        compose.onNodeWithText("12345").assertIsDisplayed()
        compose.onNodeWithText("12346").assertIsDisplayed()
    }
}
