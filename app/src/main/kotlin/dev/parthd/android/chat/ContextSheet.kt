package dev.parthd.android.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.parthd.android.R
import dev.parthd.android.ui.components.Spinner
import dev.parthd.android.ui.theme.FactoryTheme
import dev.parthd.protocol.ContextBreakdown
import java.util.Locale

sealed interface ContextUsage {
    data object Loading : ContextUsage

    data class Loaded(val breakdown: ContextBreakdown) : ContextUsage

    data object Failed : ContextUsage
}

/** Desktop's token count: 1 decimal at K, M, and B, without a trailing .0. */
internal fun compactTokens(tokens: Long): String {
    // A count that rounds up to 1000 of a unit moves to the next one, so 999,950 reads 1M and not 1000K.
    val (scale, suffix) = when {
        tokens >= 999_950_000 -> 1e9 to "B"
        tokens >= 999_950 -> 1e6 to "M"
        tokens >= 1_000 -> 1e3 to "K"
        else -> return tokens.toString()
    }
    return oneDecimal(tokens / scale).removeSuffix(".0") + suffix
}

/** Desktop's share of [budget], to 1 decimal, and "<0.1%" for a sliver. */
internal fun tokenPercent(tokens: Long, budget: Long): String {
    if (budget <= 0) return "0.0%"
    val percent = tokens * 100.0 / budget
    return if (percent > 0 && percent < 0.1) "<0.1%" else oneDecimal(percent) + "%"
}

private fun oneDecimal(value: Double) = String.format(Locale.US, "%.1f", value)

@Composable
internal fun ColumnScope.ContextSheet(usage: ContextUsage) {
    val colors = FactoryTheme.colors
    val caption = FactoryTheme.type.caption
    BasicText(
        stringResource(R.string.context_title),
        Modifier.padding(start = 16.dp, end = 16.dp, top = 6.dp, bottom = 4.dp),
        style = FactoryTheme.type.title.copy(color = colors.textPrimary),
    )
    when (usage) {
        ContextUsage.Loading -> Row(
            Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Spinner()
            BasicText(stringResource(R.string.context_loading), style = caption.copy(color = colors.textSecondary))
        }
        ContextUsage.Failed ->
            BasicText(stringResource(R.string.context_failed), Modifier.padding(horizontal = 16.dp, vertical = 8.dp), style = caption.copy(color = colors.errorText))
        is ContextUsage.Loaded -> Breakdown(usage.breakdown)
    }
    Spacer(Modifier.height(12.dp))
}

@Composable
private fun categoryColors() = FactoryTheme.colors.let { listOf(it.accentFill, it.link, it.successText, it.warningText, it.errorText, it.textSecondary) }

@Composable
private fun Breakdown(breakdown: ContextBreakdown) {
    val colors = FactoryTheme.colors
    val caption = FactoryTheme.type.caption
    val budget = breakdown.contextBudget
    BasicText(breakdown.modelDisplayName?.value ?: breakdown.modelId, Modifier.padding(horizontal = 16.dp, vertical = 4.dp), style = caption.copy(color = colors.textPrimary), maxLines = 1)
    BasicText(
        stringResource(R.string.context_summary, compactTokens(breakdown.usedTokens), compactTokens(budget), tokenPercent(breakdown.usedTokens, budget)),
        Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
        style = caption.copy(color = colors.textSecondary),
    )
    val palette = categoryColors()
    val segments = breakdown.categories.filter { it.tokens > 0 }.mapIndexed { index, category -> Triple(category.name, category.tokens, palette[index % palette.size]) } +
        Triple(stringResource(R.string.context_free), breakdown.freeTokens, colors.borderInner)
    val total = segments.sumOf { it.second }.coerceAtLeast(1)
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp).height(8.dp).clip(RoundedCornerShape(4.dp))) {
        segments.filter { it.second > 0 }.forEach { (_, tokens, color) ->
            Box(Modifier.weight(tokens.toFloat() / total).height(8.dp).background(color))
        }
    }
    segments.forEach { (name, tokens, color) -> CategoryRow(name, stringResource(R.string.context_tokens, compactTokens(tokens), tokenPercent(tokens, budget)), color) }
    BasicText(
        stringResource(R.string.context_footnote),
        Modifier.padding(start = 16.dp, end = 16.dp, top = 8.dp),
        style = caption.copy(color = colors.textTertiary),
    )
}

@Composable
private fun CategoryRow(name: String, amount: String, color: Color) {
    val colors = FactoryTheme.colors
    Row(
        Modifier.fillMaxWidth().heightIn(min = 32.dp).padding(horizontal = 16.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(8.dp).background(color, CircleShape))
        BasicText(name, Modifier.weight(1f), style = FactoryTheme.type.caption.copy(color = colors.textPrimary), maxLines = 1)
        BasicText(amount, style = FactoryTheme.type.caption.copy(color = colors.textSecondary), maxLines = 1)
    }
}
