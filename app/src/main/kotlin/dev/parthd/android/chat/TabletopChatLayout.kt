package dev.parthd.android.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt
import dev.parthd.android.FoldPosture
import dev.parthd.android.LocalSidebarToggle
import dev.parthd.android.R
import dev.parthd.android.SidebarToggle
import dev.parthd.android.chat.diff.diffStat
import dev.parthd.android.ui.components.LocalAnimate
import dev.parthd.android.ui.theme.FactoryTheme
import dev.parthd.protocol.GitDiff
import kotlinx.coroutines.delay

internal const val TABLETOP_TOP_PANE_TAG = "tabletop top pane"
internal const val TABLETOP_HINGE_TAG = "tabletop hinge"
internal const val TABLETOP_BOTTOM_PANE_TAG = "tabletop bottom pane"
internal const val TABLETOP_SWITCH_TAG = "tabletop view switch"
internal const val TABLETOP_ACTIONS_TAG = "tabletop quick actions"
internal const val TABLETOP_STOP_TAG = "tabletop stop"
internal const val TABLETOP_PLAN_TAG = "tabletop plan"
internal const val TABLETOP_CHANGES_TAG = "tabletop changes"

/** The active surface in the top half of a tabletop chat (Fold-C and Fold-D). */
internal enum class TabletopView { Chat, Changes, Terminal }

internal fun tabletopViewFor(openTab: PanelTab?): TabletopView? = when (openTab) {
    null -> TabletopView.Chat
    PanelTab.Changes -> TabletopView.Changes
    PanelTab.Terminal -> TabletopView.Terminal
    PanelTab.Files -> null
}

private val TabletopDeckMaxWidth = 680.dp
private val TabletopMinHalfHeight = 160.dp
private val TabletopMinSingleRowTitle = 140.dp
private val QuickChipShape = RoundedCornerShape(8.dp)
private val SwitchOuterRadius = 8.dp
private val SwitchInnerShape = RoundedCornerShape(6.dp)
private val SwitchVisualHeight = 36.dp

/**
 * Splits an active session across a horizontal fold hinge (artboards Fold-C and Fold-D):
 * top half holds the header bar, segmented Chat / Changes / Terminal switch, and active surface;
 * bottom half holds quick-action chips (Stop, Plan, Changes) and the centered Composer or prompt.
 */
@Composable
internal fun TabletopChatLayout(
    posture: FoldPosture.Tabletop,
    title: String?,
    subtitle: String?,
    activeView: TabletopView?,
    onSelectView: (TabletopView) -> Unit,
    onTitleClick: () -> Unit,
    working: Boolean,
    workingState: String,
    compacting: Boolean,
    hasPendingPrompt: Boolean,
    ready: Boolean,
    onStop: () -> Unit,
    plan: List<PlanStep>?,
    onOpenPlan: () -> Unit,
    diff: GitDiff?,
    onOpenChanges: () -> Unit,
    covered: Boolean,
    onTopPaneFocusChanged: (Boolean) -> Unit,
    onDeckFocusChanged: (Boolean) -> Unit,
    statusBanner: @Composable () -> Unit,
    topContent: @Composable () -> Unit,
    bannersAboveComposer: @Composable ColumnScope.() -> Unit,
    composer: @Composable () -> Unit,
) {
    val colors = FactoryTheme.colors
    val topInsets = WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal)
    val bottomInsets = WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal)

    Box(
        Modifier
            .fillMaxSize()
            .background(colors.page)
            .then(if (covered) Modifier.clearAndSetSemantics { hideFromAccessibility() } else Modifier)
            .focusProperties { onEnter = { if (covered) cancelFocusChange() } }
            .focusGroup(),
    ) {
        TabletopSplitLayout(
            hingeTopPx = posture.hingeTopPx,
            hingeHeightPx = posture.hingeHeightPx,
            // Shrink the split above the soft keyboard so the fixed bottom slot never collapses around the composer.
            modifier = Modifier.fillMaxSize().imePadding(),
            top = {
                Column(
                    Modifier
                        .fillMaxSize()
                        .background(colors.page)
                        .windowInsetsPadding(topInsets)
                        .testTag(TABLETOP_TOP_PANE_TAG),
                ) {
                    TabletopHeader(
                        title = title,
                        subtitle = subtitle,
                        activeView = activeView,
                        onSelectView = onSelectView,
                        onTitleClick = onTitleClick,
                        working = working,
                        workingState = workingState,
                        compacting = compacting,
                        hasPendingPrompt = hasPendingPrompt,
                    )
                    statusBanner()
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .weight(1f)
                            .onFocusChanged { onTopPaneFocusChanged(it.hasFocus) },
                        contentAlignment = Alignment.TopCenter,
                    ) {
                        topContent()
                    }
                }
            },
            hinge = {
                TabletopHinge(posture.hingeHeightPx)
            },
            bottom = {
                val deckGlow = colors.accentFill.copy(alpha = if (colors.isDark) 0.09f else 0f)
                Box(
                    Modifier
                        .fillMaxSize()
                        .background(colors.surface)
                        .drawBehind {
                            if (deckGlow.alpha > 0f) {
                                drawRect(
                                    brush = Brush.radialGradient(
                                        colors = listOf(deckGlow, Color.Transparent),
                                        center = Offset(size.width * 0.5f, size.height * 0.65f),
                                        radius = maxOf(size.width, size.height) * 0.65f,
                                    ),
                                )
                            }
                        }
                        .windowInsetsPadding(bottomInsets)
                        .onFocusChanged { onDeckFocusChanged(it.hasFocus) }
                        .testTag(TABLETOP_BOTTOM_PANE_TAG),
                    contentAlignment = Alignment.Center,
                ) {
                    val hasChanges = diff != null && diff.unstagedFiles.isNotEmpty()
                    val showQuickStrip = !hasPendingPrompt && (working || plan != null || hasChanges)
                    Column(
                        Modifier
                            .widthIn(max = TabletopDeckMaxWidth)
                            .fillMaxWidth()
                            .padding(horizontal = 24.dp, vertical = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        if (showQuickStrip) {
                            TabletopQuickActions(
                                working = working,
                                ready = ready,
                                onStop = onStop,
                                plan = plan,
                                onOpenPlan = onOpenPlan,
                                diff = diff.takeIf { hasChanges },
                                changesSelected = activeView == TabletopView.Changes,
                                onOpenChanges = onOpenChanges,
                            )
                        }
                        bannersAboveComposer()
                        Box(Modifier.fillMaxWidth().weight(1f, fill = false)) {
                            composer()
                        }
                    }
                }
            },
        )
    }
}

/**
 * Splits available height into exact top / hinge / bottom slots using window-space hinge bounds,
 * clamping safely so neither half collapses on short viewports or off-center folds.
 */
@Composable
private fun TabletopSplitLayout(
    hingeTopPx: Int,
    hingeHeightPx: Int,
    modifier: Modifier = Modifier,
    top: @Composable () -> Unit,
    hinge: @Composable () -> Unit,
    bottom: @Composable () -> Unit,
) {
    Layout(
        content = {
            Box(Modifier.fillMaxSize()) { top() }
            Box(Modifier.fillMaxSize()) { hinge() }
            Box(Modifier.fillMaxSize()) { bottom() }
        },
        modifier = modifier,
    ) { measurables, constraints ->
        val width = constraints.maxWidth
        val totalHeight = constraints.maxHeight
        val dividerPx = 1.dp.roundToPx().coerceAtLeast(1)
        val rawMinHalf = minOf(TabletopMinHalfHeight.roundToPx(), totalHeight / 2)
        val maxHinge = (totalHeight - 2 * rawMinHalf).coerceAtLeast(dividerPx)
        val actualHingePx = if (hingeHeightPx > 0) hingeHeightPx.coerceIn(dividerPx, maxHinge) else dividerPx
        val usablePx = (totalHeight - actualHingePx).coerceAtLeast(0)
        val minHalfPx = minOf(rawMinHalf, usablePx / 2)
        val topHeightPx = hingeTopPx.coerceIn(minHalfPx, (usablePx - minHalfPx).coerceAtLeast(minHalfPx))
        val bottomHeightPx = (usablePx - topHeightPx).coerceAtLeast(0)

        val topPlaceable = measurables[0].measure(Constraints.fixed(width, topHeightPx))
        val hingePlaceable = measurables[1].measure(Constraints.fixed(width, actualHingePx))
        val bottomPlaceable = measurables[2].measure(Constraints.fixed(width, bottomHeightPx))

        layout(width, totalHeight) {
            topPlaceable.placeRelative(0, 0)
            hingePlaceable.placeRelative(0, topHeightPx)
            bottomPlaceable.placeRelative(0, topHeightPx + actualHingePx)
        }
    }
}

@Composable
private fun TabletopHinge(hingeHeightPx: Int) {
    val colors = FactoryTheme.colors
    if (hingeHeightPx <= 0) {
        Box(Modifier.fillMaxSize().background(colors.borderOuter).testTag(TABLETOP_HINGE_TAG))
    } else {
        Column(Modifier.fillMaxSize().background(colors.page).testTag(TABLETOP_HINGE_TAG)) {
            Box(Modifier.fillMaxWidth().height(1.dp).background(colors.borderOuter))
            Spacer(Modifier.weight(1f))
            Box(Modifier.fillMaxWidth().height(1.dp).background(colors.borderOuter))
        }
    }
}

@Composable
private fun TabletopHeader(
    title: String?,
    subtitle: String?,
    activeView: TabletopView?,
    onSelectView: (TabletopView) -> Unit,
    onTitleClick: () -> Unit,
    working: Boolean,
    workingState: String,
    compacting: Boolean,
    hasPendingPrompt: Boolean,
) {
    val colors = FactoryTheme.colors
    val titleText = title ?: stringResource(R.string.chat_title_pending)
    val titleColor = if (title == null) colors.textTertiary else colors.textPrimary
    val detailsLabel = stringResource(R.string.session_details)
    val showStatus = working || compacting || hasPendingPrompt
    val onOpenSidebar = LocalSidebarToggle.current

    Column(Modifier.fillMaxWidth()) {
        TabletopHeaderRow(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
            title = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    onOpenSidebar?.let { SidebarToggle(it) }
                    Row(
                        modifier = Modifier
                            .heightIn(min = 44.dp)
                            .clickable(role = Role.Button, onClickLabel = detailsLabel, onClick = onTitleClick),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        BasicText(
                            text = titleText,
                            modifier = Modifier.weight(1f, fill = false),
                            style = FactoryTheme.type.ui.copy(color = titleColor, fontWeight = FontWeight.Medium),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (subtitle != null) {
                            BasicText(
                                text = subtitle,
                                modifier = Modifier.weight(1f, fill = false),
                                style = FactoryTheme.type.mono.copy(color = colors.textTertiary),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            },
            switcher = {
                TabletopViewSwitch(activeView = activeView, onSelectView = onSelectView)
            },
            status = {
                if (showStatus) {
                    TabletopStatusBadge(
                        working = working,
                        workingState = workingState,
                        compacting = compacting,
                        hasPendingPrompt = hasPendingPrompt,
                    )
                }
            },
        )
        Box(Modifier.fillMaxWidth().height(1.dp).background(colors.borderOuter))
    }
}

/**
 * Keeps title, view switch, and status on one row at standard Fold sizes (matching Fold-C/Fold-D),
 * and wraps the switch onto a clean second row under large font scales so nothing clips or overlaps.
 */
@Composable
private fun TabletopHeaderRow(
    modifier: Modifier,
    title: @Composable () -> Unit,
    switcher: @Composable () -> Unit,
    status: @Composable () -> Unit,
) {
    Layout(
        content = {
            Box { title() }
            Box { switcher() }
            Box { status() }
        },
        modifier = modifier,
    ) { measurables, constraints ->
        val maxWidth = constraints.maxWidth
        val gapPx = 12.dp.roundToPx()
        val rowGapPx = 4.dp.roundToPx()
        val minTitlePx = (TabletopMinSingleRowTitle.toPx() * fontScale).roundToInt()
        val loose = constraints.copy(minWidth = 0, minHeight = 0)

        val switchPlaceable = measurables[1].measure(loose)
        val statusPlaceable = measurables[2].measure(loose)
        val hasStatus = statusPlaceable.width > 0
        val singleRowBudget = maxWidth - switchPlaceable.width - gapPx - (if (hasStatus) statusPlaceable.width + gapPx else 0)

        if (singleRowBudget >= minTitlePx) {
            val titlePlaceable = measurables[0].measure(loose.copy(maxWidth = singleRowBudget))
            val height = maxOf(titlePlaceable.height, switchPlaceable.height, statusPlaceable.height)
            layout(maxWidth, height) {
                titlePlaceable.placeRelative(0, (height - titlePlaceable.height) / 2)
                val statusX = maxWidth - statusPlaceable.width
                val switchSpaceEnd = if (hasStatus) statusX - gapPx else maxWidth
                val centeredSwitchX = (maxWidth - switchPlaceable.width) / 2
                val minSwitchX = titlePlaceable.width + gapPx
                val maxSwitchX = (switchSpaceEnd - switchPlaceable.width).coerceAtLeast(minSwitchX)
                val switchX = centeredSwitchX.coerceIn(minSwitchX, maxSwitchX)
                switchPlaceable.placeRelative(switchX, (height - switchPlaceable.height) / 2)
                if (hasStatus) {
                    statusPlaceable.placeRelative(statusX, (height - statusPlaceable.height) / 2)
                }
            }
        } else {
            val row1TitleBudget = (maxWidth - (if (hasStatus) statusPlaceable.width + gapPx else 0)).coerceAtLeast(0)
            val titlePlaceable = measurables[0].measure(loose.copy(maxWidth = row1TitleBudget))
            val row1Height = maxOf(titlePlaceable.height, statusPlaceable.height)
            val totalHeight = row1Height + rowGapPx + switchPlaceable.height
            layout(maxWidth, totalHeight) {
                titlePlaceable.placeRelative(0, (row1Height - titlePlaceable.height) / 2)
                if (hasStatus) {
                    statusPlaceable.placeRelative(maxWidth - statusPlaceable.width, (row1Height - statusPlaceable.height) / 2)
                }
                val switchX = ((maxWidth - switchPlaceable.width) / 2).coerceAtLeast(0)
                switchPlaceable.placeRelative(switchX, row1Height + rowGapPx)
            }
        }
    }
}

@Composable
private fun TabletopViewSwitch(
    activeView: TabletopView?,
    onSelectView: (TabletopView) -> Unit,
) {
    val colors = FactoryTheme.colors
    val switchDesc = stringResource(R.string.tabletop_view_switcher)
    val tabs = listOf(
        TabletopView.Chat to stringResource(R.string.tabletop_tab_chat),
        TabletopView.Changes to stringResource(R.string.panel_changes),
        TabletopView.Terminal to stringResource(R.string.panel_terminal),
    )

    Row(
        modifier = Modifier
            .horizontalScroll(rememberScrollState())
            .selectableGroup()
            .semantics { contentDescription = switchDesc }
            .drawBehind {
                val visualH = minOf(size.height, SwitchVisualHeight.toPx())
                val top = (size.height - visualH) / 2f
                val corner = CornerRadius(SwitchOuterRadius.toPx())
                drawRoundRect(
                    color = colors.surface,
                    topLeft = Offset(0f, top),
                    size = Size(size.width, visualH),
                    cornerRadius = corner,
                )
                drawRoundRect(
                    color = colors.borderInner,
                    topLeft = Offset(0.5.dp.toPx(), top + 0.5.dp.toPx()),
                    size = Size((size.width - 1.dp.toPx()).coerceAtLeast(0f), (visualH - 1.dp.toPx()).coerceAtLeast(0f)),
                    cornerRadius = corner,
                    style = Stroke(width = 1.dp.toPx()),
                )
            }
            .padding(horizontal = 3.dp)
            .testTag(TABLETOP_SWITCH_TAG),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        tabs.forEach { (view, label) ->
            val selected = view == activeView
            Box(
                modifier = Modifier
                    .heightIn(min = 44.dp)
                    .selectable(selected = selected, role = Role.Tab, onClick = { onSelectView(view) }),
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    modifier = Modifier
                        .heightIn(min = 30.dp)
                        .background(if (selected) colors.selected else Color.Transparent, SwitchInnerShape)
                        .padding(horizontal = 14.dp, vertical = 5.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    BasicText(
                        text = label,
                        style = FactoryTheme.type.ui.copy(
                            color = if (selected) colors.textPrimary else colors.textSecondary,
                            fontWeight = if (selected) FontWeight.Medium else FontWeight.Normal,
                        ),
                        maxLines = 1,
                        softWrap = false,
                    )
                }
            }
        }
    }
}

@Composable
private fun TabletopStatusBadge(
    working: Boolean,
    workingState: String,
    compacting: Boolean,
    hasPendingPrompt: Boolean,
) {
    val colors = FactoryTheme.colors
    val animate = LocalAnimate.current
    val ticking = working && !compacting && !hasPendingPrompt && workingState != "waiting_for_tool_confirmation"
    val start = remember(ticking) { if (ticking) System.currentTimeMillis() else 0L }
    var elapsed by remember(ticking) { mutableLongStateOf(0L) }
    if (ticking && animate) {
        LaunchedEffect(ticking) {
            while (true) {
                elapsed = System.currentTimeMillis() - start
                delay(1_000)
            }
        }
    }
    val base = when {
        compacting -> stringResource(R.string.chat_state_compacting)
        hasPendingPrompt || workingState == "waiting_for_tool_confirmation" -> stringResource(R.string.session_status_waiting)
        else -> stringResource(R.string.session_status_working)
    }
    val text = if (ticking && elapsed >= 1_000) {
        stringResource(R.string.tabletop_working_duration, base, formatDuration(elapsed))
    } else {
        base
    }
    Row(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(7.dp).background(colors.accentFill, CircleShape))
        BasicText(
            text = text,
            style = FactoryTheme.type.mono.copy(color = colors.accentText),
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun TabletopQuickActions(
    working: Boolean,
    ready: Boolean,
    onStop: () -> Unit,
    plan: List<PlanStep>?,
    onOpenPlan: () -> Unit,
    diff: GitDiff?,
    changesSelected: Boolean,
    onOpenChanges: () -> Unit,
) {
    val colors = FactoryTheme.colors
    Row(
        modifier = Modifier.fillMaxWidth().testTag(TABLETOP_ACTIONS_TAG),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            modifier = Modifier.weight(1f),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (working) {
                val stopLabel = stringResource(R.string.chat_stop)
                Row(
                    modifier = Modifier
                        .heightIn(min = 44.dp)
                        .alpha(if (ready) 1f else 0.5f)
                        .background(colors.surfaceRaised, QuickChipShape)
                        .border(1.dp, colors.borderInner, QuickChipShape)
                        .clickable(enabled = ready, role = Role.Button, onClickLabel = stopLabel, onClick = onStop)
                        .padding(horizontal = 14.dp, vertical = 10.dp)
                        .testTag(TABLETOP_STOP_TAG),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(Modifier.size(10.dp).background(colors.textPrimary, RoundedCornerShape(2.dp)))
                    BasicText(
                        text = stringResource(R.string.tabletop_stop),
                        style = FactoryTheme.type.ui.copy(color = colors.textPrimary, fontWeight = FontWeight.Medium),
                        maxLines = 1,
                        softWrap = false,
                    )
                }
            }
            if (plan != null) {
                val done = plan.count { it.done }
                val step = currentStep(plan)
                val openPlanLabel = stringResource(R.string.tabletop_plan_open)
                Row(
                    modifier = Modifier
                        .weight(1f, fill = false)
                        .heightIn(min = 44.dp)
                        .background(colors.surfaceRaised, QuickChipShape)
                        .border(1.dp, colors.borderInner, QuickChipShape)
                        .clickable(role = Role.Button, onClickLabel = openPlanLabel, onClick = onOpenPlan)
                        .padding(horizontal = 14.dp, vertical = 10.dp)
                        .testTag(TABLETOP_PLAN_TAG),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    BasicText(
                        text = stringResource(R.string.tabletop_plan_chip, done, plan.size),
                        style = FactoryTheme.type.mono.copy(color = colors.textTertiary),
                        maxLines = 1,
                        softWrap = false,
                    )
                    BasicText(
                        text = step.content,
                        modifier = Modifier.weight(1f, fill = false),
                        style = FactoryTheme.type.ui.copy(color = colors.textPrimary),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
        if (diff != null) {
            Row(
                modifier = Modifier
                    .heightIn(min = 44.dp)
                    .background(if (changesSelected) colors.selected else colors.surfaceRaised, QuickChipShape)
                    .border(1.dp, if (changesSelected) colors.borderStrong else colors.borderInner, QuickChipShape)
                    .clickable(role = Role.Button, onClickLabel = stringResource(R.string.panel_review_changes), onClick = onOpenChanges)
                    .padding(horizontal = 14.dp, vertical = 10.dp)
                    .testTag(TABLETOP_CHANGES_TAG),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                BasicText(
                    text = stringResource(R.string.panel_changes),
                    style = FactoryTheme.type.ui.copy(color = colors.textPrimary),
                    maxLines = 1,
                    softWrap = false,
                )
                BasicText(
                    text = diffStat(diff.unstagedTotalAdditions, diff.unstagedTotalDeletions),
                    style = FactoryTheme.type.mono,
                    maxLines = 1,
                    softWrap = false,
                )
            }
        }
    }
}
