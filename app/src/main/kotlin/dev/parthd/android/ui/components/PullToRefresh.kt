package dev.parthd.android.ui.components

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp

internal const val PULL_INDICATOR_TAG = "pull indicator"

private val PullThreshold = 64.dp
private val RefreshingHeight = 32.dp

/** Drag-resistance, so the indicator moves at half the finger's speed. */
private const val PULL_RESISTANCE = 0.5f

/**
 * Pulling the scrollable [content] down past its top, then letting go beyond [PullThreshold],
 * calls [onRefresh]. A spinner row shows while pulling and while [refreshing].
 */
@Composable
fun PullToRefresh(refreshing: Boolean, onRefresh: () -> Unit, modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    val density = LocalDensity.current
    val threshold = with(density) { PullThreshold.toPx() }
    val refresh by rememberUpdatedState(onRefresh)
    var pull by remember { mutableFloatStateOf(0f) }
    val connection = remember(threshold) {
        object : NestedScrollConnection {
            override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                if (source != NestedScrollSource.UserInput || available.y >= 0f || pull <= 0f) return Offset.Zero
                val taken = maxOf(available.y, -pull / PULL_RESISTANCE)
                pull = (pull + taken * PULL_RESISTANCE).coerceAtLeast(0f)
                return Offset(0f, taken)
            }

            override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
                if (source != NestedScrollSource.UserInput || available.y <= 0f) return Offset.Zero
                pull = (pull + available.y * PULL_RESISTANCE).coerceAtMost(threshold * 1.5f)
                return Offset(0f, available.y)
            }

            override suspend fun onPreFling(available: Velocity): Velocity {
                val pulled = pull
                pull = 0f
                if (pulled >= threshold) refresh()
                return Velocity.Zero
            }
        }
    }
    val height = with(density) { if (refreshing) maxOf(pull, RefreshingHeight.toPx()).toDp() else pull.toDp() }
    Column(modifier.nestedScroll(connection)) {
        if (height > 0.dp) {
            Box(Modifier.fillMaxWidth().height(height).testTag(PULL_INDICATOR_TAG), contentAlignment = Alignment.Center) {
                Spinner(Modifier.alpha(if (refreshing) 1f else (pull / threshold).coerceIn(0f, 1f)))
            }
        }
        content()
    }
}
