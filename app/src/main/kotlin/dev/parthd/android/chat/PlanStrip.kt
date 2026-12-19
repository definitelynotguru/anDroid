package dev.parthd.android.chat

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.parthd.android.R
import dev.parthd.android.ui.theme.FactoryTheme

/** The strip shows while a plan has open steps, and while a turn runs so its last tick shows. */
internal fun showsPlan(plan: List<PlanStep>?, working: Boolean): Boolean =
    !plan.isNullOrEmpty() && (working || plan.any { !it.done })

/** The step the collapsed strip names: the one in progress, else the first open one, else the last. */
internal fun currentStep(plan: List<PlanStep>): PlanStep = plan.firstOrNull { it.active } ?: plan.firstOrNull { !it.done } ?: plan.last()

/**
 * The session's TodoWrite plan above the composer, as desktop shows it inside its composer.
 * Collapsed, one row names the current step with "{done}/{total}"; a tap lists every step.
 */
@Composable
internal fun PlanStrip(plan: List<PlanStep>) {
    val colors = FactoryTheme.colors
    var open by rememberSaveable { mutableStateOf(false) }
    val done = plan.count { it.done }
    val stateText = stringResource(if (open) R.string.plan_expanded else R.string.plan_collapsed)
    val action = stringResource(if (open) R.string.plan_collapse else R.string.plan_expand)
    Column(
        Modifier
            .fillMaxWidth()
            .background(colors.surface, FactoryTheme.shapes.surface)
            .border(1.dp, colors.borderOuter, FactoryTheme.shapes.surface),
    ) {
        Row(
            Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .clickable(role = Role.Button, onClickLabel = action) { open = !open }
                .semantics { stateDescription = stateText }
                .padding(horizontal = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Image(painterResource(R.drawable.ic_list), null, Modifier.size(14.dp), colorFilter = ColorFilter.tint(colors.textSecondary))
            BasicText(
                if (open) stringResource(R.string.plan_title) else currentStep(plan).content,
                Modifier.weight(1f),
                style = FactoryTheme.type.caption.copy(color = colors.textPrimary),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            BasicText(stringResource(R.string.plan_progress, done, plan.size), style = FactoryTheme.type.mono.copy(color = colors.textTertiary))
            Image(
                painterResource(if (open) R.drawable.ic_chevron_up else R.drawable.ic_chevron_down),
                null,
                Modifier.size(14.dp),
                colorFilter = ColorFilter.tint(colors.textTertiary),
            )
        }
        if (open) {
            PlanStepsList(
                plan = plan,
                modifier = Modifier.fillMaxWidth().heightIn(max = PLAN_MAX_HEIGHT).verticalScroll(rememberScrollState()).padding(start = 10.dp, end = 10.dp, bottom = 8.dp),
            )
        }
    }
}

@Composable
internal fun PlanStepsList(plan: List<PlanStep>, modifier: Modifier = Modifier) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        plan.forEach { step -> StepRow(step) }
    }
}

@Composable
private fun StepRow(step: PlanStep) {
    val colors = FactoryTheme.colors
    val (mark, markColor, status) = when {
        step.done -> Triple("✓", colors.textTertiary, R.string.plan_step_completed)
        step.active -> Triple("●", colors.accentText, R.string.plan_step_in_progress)
        else -> Triple("○", colors.textTertiary, R.string.plan_step_pending)
    }
    val statusText = stringResource(status)
    Row(Modifier.semantics(mergeDescendants = true) { stateDescription = statusText }, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        BasicText(mark, Modifier.widthIn(min = 14.dp).clearAndSetSemantics {}, style = FactoryTheme.type.mono.copy(color = markColor))
        BasicText(
            step.content,
            style = FactoryTheme.type.caption.copy(
                color = if (step.done) colors.textTertiary else colors.textPrimary,
                textDecoration = if (step.done) TextDecoration.LineThrough else null,
            ),
        )
    }
}

private val PLAN_MAX_HEIGHT = 200.dp
