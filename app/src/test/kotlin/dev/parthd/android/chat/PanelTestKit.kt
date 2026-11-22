package dev.parthd.android.chat

import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.ComposeTestRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick

/**
 * Shows the session panel's [tab] ("Changes", "Files", or "Terminal") the way a user gets there: its pill once the panel has
 * one, else the plus, and with the panel closed the session menu's "Open Machine Terminal" first.
 */
internal fun ComposeTestRule.showPanel(tab: String) {
    if (onAllNodesWithTag(PANEL_TAG).fetchSemanticsNodes().isEmpty()) {
        onNode(hasContentDescription("Session menu")).performClick()
        onNodeWithText("Open Machine Terminal").performClick()
        waitForIdle()
    }
    val pill = hasText(tab) and hasAnyAncestor(hasTestTag(PANEL_TABS_TAG))
    if (onAllNodes(pill).fetchSemanticsNodes().isEmpty()) {
        onNode(hasContentDescription("Add panel")).performClick()
        onNodeWithText(PANEL_DESCRIPTIONS.getValue(tab)).performClick()
    } else {
        onNode(pill).performClick()
    }
    waitForIdle()
}

/** Closes the session panel with its back arrow or close button, back to the chat. */
internal fun ComposeTestRule.closePanel() {
    onNode(hasContentDescription("Close panel") and hasAnyAncestor(hasTestTag(PANEL_TAG))).performClick()
    waitForIdle()
}

private val PANEL_DESCRIPTIONS = mapOf(
    "Changes" to "Review the session's code changes",
    "Files" to "Browse the session's workspace",
    "Terminal" to "A shell on the session computer",
)
