package dev.parthd.android.chat

import dev.parthd.protocol.AskUserQuestion
import dev.parthd.protocol.PermissionOption
import dev.parthd.protocol.PermissionRequest
import org.junit.Assert.assertEquals
import org.junit.Test

class ApprovalCardsTest {
    @Test
    fun theEditOptionIsHiddenAndAnEmptyListStillOffersCancel() {
        val request = PermissionRequest(
            sessionId = "s1",
            requestId = "r1",
            options = listOf(
                PermissionOption("Proceed", "proceed_once"),
                PermissionOption("Edit plan", "proceed_edit"),
                PermissionOption("No, keep iterating", "cancel"),
            ),
        )
        assertEquals(listOf("proceed_once", "cancel"), answerableOptions(request).map { it.value })
        assertEquals(listOf("cancel"), answerableOptions(request.copy(options = emptyList())).map { it.value })
    }

    @Test
    fun answersListPickedOptionsInTheirOrderThenTheTypedText() {
        val question = AskUserQuestion(1, "Stack", "Which ones?", listOf("Kotlin", "Rust", "Go"), multiSelect = true)
        assertEquals("Kotlin, Go", answerText(question, setOf("Go", "Kotlin"), ""))
        assertEquals("Kotlin, Zig", answerText(question, setOf("Kotlin"), "  Zig "))
        assertEquals("Zig", answerText(question, emptySet(), "Zig"))
        assertEquals("", answerText(question, emptySet(), "   "))
    }
}
