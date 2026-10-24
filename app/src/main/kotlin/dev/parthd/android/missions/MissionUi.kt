package dev.parthd.android.missions

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.parthd.android.R
import dev.parthd.android.ui.theme.FactoryTheme
import dev.parthd.protocol.MissionState

/** Desktop's status label in a bordered chip, tinted by how much the state needs the user. */
@Composable
internal fun StateChip(state: MissionState, modifier: Modifier = Modifier) {
    val label = stateLabel(state) ?: return
    val colors = FactoryTheme.colors
    val tint = when (state) {
        MissionState.Running, MissionState.OrchestratorTurn -> colors.accentText
        MissionState.AwaitingInput, MissionState.Paused -> colors.warningText
        MissionState.Completed -> colors.successText
        else -> colors.textSecondary
    }
    BasicText(
        text = label,
        modifier = modifier
            .border(1.dp, colors.borderInner, FactoryTheme.shapes.control)
            .padding(horizontal = 6.dp, vertical = 2.dp),
        style = FactoryTheme.type.label.copy(color = tint),
        maxLines = 1,
    )
}

/** Desktop's header while a resume waits on the orchestrator: Resuming, tinted as running. */
@Composable
internal fun ResumingChip(modifier: Modifier = Modifier) {
    val colors = FactoryTheme.colors
    BasicText(
        text = stringResource(R.string.mission_resuming),
        modifier = modifier
            .border(1.dp, colors.borderInner, FactoryTheme.shapes.control)
            .padding(horizontal = 6.dp, vertical = 2.dp),
        style = FactoryTheme.type.label.copy(color = colors.accentText),
        maxLines = 1,
    )
}

/** Completed over total features, in desktop's progress green. */
@Composable
internal fun FeatureProgress(completed: Int, total: Int, modifier: Modifier = Modifier) {
    val colors = FactoryTheme.colors
    val fraction = if (total > 0) (completed.toFloat() / total).coerceIn(0f, 1f) else 0f
    Box(modifier.height(4.dp).background(colors.borderOuter, FactoryTheme.shapes.control)) {
        if (fraction > 0f) Box(Modifier.fillMaxWidth(fraction).fillMaxHeight().background(colors.successFill, FactoryTheme.shapes.control))
    }
}

@Composable
internal fun FilterChip(text: String, selected: Boolean, enabled: Boolean = true, onClick: () -> Unit) {
    val colors = FactoryTheme.colors
    val shape = FactoryTheme.shapes.control
    Box(Modifier.heightIn(min = 48.dp).selectable(selected, enabled = enabled, role = Role.RadioButton, onClick = onClick), contentAlignment = Alignment.Center) {
        BasicText(
            text = text,
            modifier = Modifier
                .background(if (selected) colors.selected else colors.surfaceRaised, shape)
                .border(1.dp, if (selected) colors.borderStrong else colors.borderInner, shape)
                .padding(horizontal = 10.dp, vertical = 6.dp),
            style = FactoryTheme.type.caption.copy(color = if (selected) colors.textPrimary else colors.textSecondary),
        )
    }
}

/** Back, a one-line title, and room for actions on the right. */
@Composable
internal fun MissionTopBar(title: String, onBack: () -> Unit, actions: @Composable RowScope.() -> Unit = {}) {
    val colors = FactoryTheme.colors
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(end = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(
            modifier = Modifier.size(48.dp).clickable(role = Role.Button, onClickLabel = stringResource(R.string.back), onClick = onBack),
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
        actions()
    }
}
