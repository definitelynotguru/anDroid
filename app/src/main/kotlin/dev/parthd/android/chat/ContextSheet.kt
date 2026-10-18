package dev.parthd.android.chat

import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.runtime.Composable
import dev.parthd.protocol.ContextBreakdown

/** \`daemon.get_context_breakdown\` for the Context usage sheet. */
sealed interface ContextUsage {
    data object Loading : ContextUsage

    data class Loaded(val breakdown: ContextBreakdown) : ContextUsage

    data object Failed : ContextUsage
}

/** Desktop's token count: 1 decimal at K, M, and B, without a trailing .0. */
internal fun compactTokens(tokens: Long): String = ""

/** Desktop's share of [budget], to 1 decimal, and "<0.1%" for a sliver. */
internal fun tokenPercent(tokens: Long, budget: Long): String = ""

@Composable
internal fun ColumnScope.ContextSheet(usage: ContextUsage) {
}
