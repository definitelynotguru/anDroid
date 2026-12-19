package dev.parthd.android.missions

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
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

/** Segmented feature progress bar matching Factory Desktop Mission Control rows. */
@Composable
internal fun SegmentedFeatureProgress(completed: Int, total: Int, modifier: Modifier = Modifier) {
    val colors = FactoryTheme.colors
    val segmentShape = RoundedCornerShape(2.dp)
    val segments = when {
        total <= 0 -> 4
        total <= 12 -> total
        else -> 12
    }
    val filled = when {
        total <= 0 -> 0
        total <= 12 -> completed.coerceIn(0, total)
        else -> ((completed.coerceIn(0, total).toFloat() / total) * segments).toInt().coerceIn(0, segments)
    }
    Row(
        modifier = modifier.height(5.dp),
        horizontalArrangement = Arrangement.spacedBy(3.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        repeat(segments) { index ->
            Box(
                Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .background(if (index < filled) colors.textSecondary else colors.borderInner.copy(alpha = 0.55f), segmentShape),
            )
        }
    }
}

/** Continuous feature progress bar for the Mission detail status strip. */
@Composable
internal fun FeatureProgress(completed: Int, total: Int, modifier: Modifier = Modifier) {
    val colors = FactoryTheme.colors
    val fraction = if (total > 0) (completed.toFloat() / total).coerceIn(0f, 1f) else 0f
    val shape = RoundedCornerShape(2.dp)
    Box(modifier.height(4.dp).background(colors.borderInner.copy(alpha = 0.55f), shape)) {
        if (fraction > 0f) Box(Modifier.fillMaxWidth(fraction).fillMaxHeight().background(colors.textSecondary, shape))
    }
}

/** High-contrast filter pill for Mission Control (inverted solid fill when selected). */
@Composable
internal fun MissionFilterPill(text: String, selected: Boolean, enabled: Boolean = true, onClick: () -> Unit) {
    val colors = FactoryTheme.colors
    val shape = RoundedCornerShape(6.dp)
    Box(
        Modifier
            .heightIn(min = 40.dp)
            .selectable(selected, enabled = enabled, role = Role.RadioButton, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        BasicText(
            text = text,
            modifier = Modifier
                .background(if (selected) colors.textPrimary else colors.page, shape)
                .then(if (selected) Modifier else Modifier.border(1.dp, colors.borderInner, shape))
                .padding(horizontal = 14.dp, vertical = 7.dp),
            style = FactoryTheme.type.ui.copy(
                fontSize = 13.sp,
                fontWeight = if (selected) FontWeight.Medium else FontWeight.Normal,
                color = if (selected) colors.page else colors.textSecondary,
            ),
            maxLines = 1,
        )
    }
}

/** Dot + uppercase mono status label for Mission Detail's status strip. */
@Composable
internal fun MissionStatusBadge(state: MissionState, resuming: Boolean, modifier: Modifier = Modifier) {
    val colors = FactoryTheme.colors
    val rawLabel = if (resuming) stringResource(R.string.mission_resuming) else stateLabel(state)
    val label = rawLabel?.uppercase() ?: return
    val (dotColor, textColor) = when {
        resuming -> colors.accentFill to colors.accentText
        state == MissionState.Completed -> colors.successFill to colors.successText
        state == MissionState.Paused -> colors.textTertiary to colors.textSecondary
        state == MissionState.AwaitingInput || state == MissionState.Running || state == MissionState.OrchestratorTurn ->
            colors.accentFill to colors.accentText
        else -> colors.textTertiary to colors.textSecondary
    }
    Row(
        modifier = modifier,
        horizontalArrangement = Arrangement.spacedBy(7.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(7.dp).background(dotColor, CircleShape))
        BasicText(
            text = label,
            style = FactoryTheme.type.mono.copy(
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium,
                letterSpacing = 0.6.sp,
                color = textColor,
            ),
            maxLines = 1,
        )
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
