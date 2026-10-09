package dev.parthd.android.sessions

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.parthd.android.R
import dev.parthd.android.ui.components.ButtonStyle
import dev.parthd.android.ui.components.FactoryButton
import dev.parthd.android.ui.components.Spinner
import dev.parthd.android.ui.theme.FactoryTheme
import kotlinx.coroutines.CancellationException

private sealed interface HistoryState {
    data object Loading : HistoryState

    data class Loaded(val items: List<HistoryItem>) : HistoryState

    data class Failed(val message: String) : HistoryState
}

/** A session's history, read-only for now. P5 turns it into the chat. */
@Composable
fun SessionScreen(
    title: String,
    sessionId: String,
    load: suspend () -> List<HistoryItem>,
    onBack: () -> Unit,
) {
    val colors = FactoryTheme.colors
    var attempt by rememberSaveable(sessionId) { mutableIntStateOf(0) }
    var state by remember(sessionId) { mutableStateOf<HistoryState>(HistoryState.Loading) }
    LaunchedEffect(sessionId, attempt) {
        state = HistoryState.Loading
        state = try {
            HistoryState.Loaded(load())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            HistoryState.Failed(e.message ?: e.javaClass.simpleName)
        }
    }

    Column(Modifier.fillMaxSize().background(colors.page).safeDrawingPadding()) {
        Row(
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(end = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .size(48.dp)
                    .clickable(role = Role.Button, onClickLabel = stringResource(R.string.back), onClick = onBack),
                contentAlignment = Alignment.Center,
            ) {
                Image(
                    painter = painterResource(R.drawable.ic_chevron_left),
                    contentDescription = stringResource(R.string.back),
                    modifier = Modifier.size(20.dp),
                    colorFilter = ColorFilter.tint(colors.textSecondary),
                )
            }
            BasicText(
                text = title,
                modifier = Modifier.weight(1f),
                style = FactoryTheme.type.title.copy(color = colors.textPrimary),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
            when (val current = state) {
                HistoryState.Loading -> Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Spinner()
                    BasicText(stringResource(R.string.session_history_loading), style = FactoryTheme.type.caption.copy(color = colors.textTertiary))
                }
                is HistoryState.Failed -> Column(
                    modifier = Modifier.padding(horizontal = 24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    BasicText(
                        stringResource(R.string.session_history_failed, current.message),
                        style = FactoryTheme.type.caption.copy(color = colors.errorText),
                    )
                    FactoryButton(stringResource(R.string.retry), { attempt++ }, style = ButtonStyle.Secondary)
                }
                is HistoryState.Loaded -> if (current.items.isEmpty()) {
                    BasicText(stringResource(R.string.session_history_empty), style = FactoryTheme.type.ui.copy(color = colors.textSecondary))
                } else {
                    // Reversed so the list starts at the newest message, at the bottom.
                    LazyColumn(
                        modifier = Modifier.fillMaxSize().widthIn(max = 768.dp),
                        reverseLayout = true,
                        verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.Bottom),
                        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
                    ) {
                        items(current.items.asReversed(), key = { it.key }) { HistoryRow(it) }
                    }
                }
            }
        }
    }
}

@Composable
private fun HistoryRow(item: HistoryItem) {
    val colors = FactoryTheme.colors
    when (item) {
        is HistoryItem.UserText -> Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterEnd) {
            BasicText(
                text = item.text,
                modifier = Modifier
                    .widthIn(max = 560.dp)
                    .padding(start = 48.dp)
                    .background(colors.selected, FactoryTheme.shapes.surface)
                    .border(1.dp, colors.borderInner, FactoryTheme.shapes.surface)
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                style = FactoryTheme.type.body.copy(color = colors.textPrimary),
            )
        }
        is HistoryItem.AssistantText -> BasicText(item.text, style = FactoryTheme.type.body.copy(color = colors.textPrimary))
        is HistoryItem.ToolUse -> BasicText(
            text = item.name,
            style = FactoryTheme.type.mono.copy(color = colors.textTertiary),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
