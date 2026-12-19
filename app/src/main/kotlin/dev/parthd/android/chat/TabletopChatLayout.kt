package dev.parthd.android.chat

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.exclude
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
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
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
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
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.Placeable
import androidx.compose.ui.layout.SubcomposeLayout
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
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

internal val LocalTabletopClock = compositionLocalOf<() -> Long> { System::currentTimeMillis }

/** The active surface in the top half of a tabletop chat (Fold-C and Fold-D). */
internal enum class TabletopView { Chat, Changes, Files, Terminal }

internal fun tabletopViewFor(openTab: PanelTab?): TabletopView = when (openTab) {
    null -> TabletopView.Chat
    PanelTab.Changes -> TabletopView.Changes
    PanelTab.Files -> TabletopView.Files
    PanelTab.Terminal -> TabletopView.Terminal
}

private val TabletopDeckMaxWidth = 680.dp
private val TabletopMinImeDeckHeight = 160.dp
private val TabletopMinPromptHeight = 172.dp
private val TabletopMinBannerHeight = 20.dp
private val TabletopMinSingleRowTitle = 140.dp
private val TabletopMinSingleRowPlan = 120.dp
private val QuickChipShape = RoundedCornerShape(8.dp)
private val SwitchOuterRadius = 8.dp
private val SwitchInnerShape = RoundedCornerShape(6.dp)
private val SwitchVisualHeight = 36.dp

/**
 * Splits an active session across a horizontal fold hinge (artboards Fold-C and Fold-D):
 * top half holds the header bar, segmented Chat / Changes / Files / Terminal switch, and active surface;
 * bottom half holds quick-action chips (Stop, Plan, Changes) and the centered Composer or prompt.
 */
@Composable
internal fun TabletopChatLayout(
    posture: FoldPosture.Tabletop,
    title: String?,
    subtitle: String?,
    activeView: TabletopView,
    onSelectView: (TabletopView) -> Unit,
    onTitleClick: () -> Unit,
    onMenuClick: () -> Unit,
    working: Boolean,
    workingState: String,
    workingStartedAtMs: Long?,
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
    val imeInsets = WindowInsets.ime
    val systemInsets = WindowInsets.safeDrawing.exclude(imeInsets)
    val topInsets = systemInsets.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal)
    val bottomInsets = systemInsets.only(WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal)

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
            imeInsets = imeInsets,
            topInsets = topInsets,
            backdropColor = colors.surface,
            seamColor = colors.borderOuter,
            modifier = Modifier.fillMaxSize(),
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
                        onMenuClick = onMenuClick,
                        working = working,
                        workingState = workingState,
                        workingStartedAtMs = workingStartedAtMs,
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
                        .fillMaxWidth()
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
                    BoxWithConstraints(
                        Modifier
                            .widthIn(max = TabletopDeckMaxWidth)
                            .fillMaxWidth(),
                    ) {
                        TabletopDeckLayout(
                            modifier = Modifier
                                .fillMaxWidth()
                                .verticalScroll(rememberScrollState()),
                            viewportMinHeightPx = constraints.minHeight,
                            viewportMaxHeightPx = constraints.maxHeight,
                            hasPendingPrompt = hasPendingPrompt,
                            quickActions = {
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
                            },
                            banners = { maxBannerHeight ->
                                Column(
                                    Modifier
                                        .fillMaxWidth()
                                        .then(
                                            if (maxBannerHeight != null) {
                                                Modifier.heightIn(max = maxBannerHeight).verticalScroll(rememberScrollState())
                                            } else {
                                                Modifier
                                            },
                                        ),
                                    verticalArrangement = Arrangement.spacedBy(8.dp),
                                    content = bannersAboveComposer,
                                )
                            },
                            composer = composer,
                        )
                    }
                }
            },
        )
    }
}

/**
 * Splits full window height into exact top / hinge / bottom slots anchored to the reported
 * window-space hinge bounds without relocating the physical hinge. When a tall IME leaves less
 * than [TabletopMinImeDeckHeight] below the hinge, the top pane and physical hinge stay locked
 * while the bottom deck floats wholly above both the hinge and the IME without changing slots.
 */
@Composable
private fun TabletopSplitLayout(
    hingeTopPx: Int,
    hingeHeightPx: Int,
    imeInsets: WindowInsets,
    topInsets: WindowInsets,
    backdropColor: Color,
    seamColor: Color,
    modifier: Modifier = Modifier,
    top: @Composable () -> Unit,
    hinge: @Composable () -> Unit,
    bottom: @Composable () -> Unit,
) {
    Layout(
        content = {
            Box(Modifier.fillMaxSize()) { top() }
            Box(Modifier.fillMaxSize()) { hinge() }
            Box(Modifier.fillMaxSize().background(backdropColor))
            Box(Modifier.fillMaxWidth(), propagateMinConstraints = true) { bottom() }
            Box(Modifier.fillMaxWidth().height(1.dp).background(seamColor))
        },
        modifier = modifier,
    ) { measurables, constraints ->
        val width = constraints.maxWidth
        val totalHeight = constraints.maxHeight
        val dividerPx = 1.dp.roundToPx().coerceAtLeast(1)
        val topHeightPx = hingeTopPx.coerceIn(0, totalHeight)
        val requestedHingePx = if (hingeHeightPx > 0) hingeHeightPx else dividerPx
        val actualHingePx = requestedHingePx.coerceIn(0, (totalHeight - topHeightPx).coerceAtLeast(0))
        val hingeBottomPx = topHeightPx + actualHingePx
        val bottomHeightPx = (totalHeight - hingeBottomPx).coerceAtLeast(0)

        val imeBottomPx = imeInsets.getBottom(this).coerceIn(0, totalHeight)
        val topInsetPx = topInsets.getTop(this).coerceIn(0, totalHeight)
        val aboveImePx = (totalHeight - imeBottomPx).coerceAtLeast(0)
        val deckAboveImePx = aboveImePx - hingeBottomPx
        val minDeckPx = minOf(TabletopMinImeDeckHeight.roundToPx(), bottomHeightPx)
        val floatingAboveIme = imeBottomPx > 0 && deckAboveImePx < minDeckPx
        val floatBottomPx = minOf(aboveImePx, topHeightPx)
        val clampedTopInsetPx = minOf(topInsetPx, floatBottomPx)

        val topPlaceable = measurables[0].measure(Constraints.fixed(width, topHeightPx))
        val hingePlaceable = measurables[1].measure(Constraints.fixed(width, actualHingePx))
        val backdropPlaceable = measurables[2].measure(Constraints.fixed(width, bottomHeightPx))
        val bottomConstraints = if (floatingAboveIme) {
            val maxOverlayHeight = (floatBottomPx - clampedTopInsetPx).coerceAtLeast(0)
            Constraints(minWidth = width, maxWidth = width, minHeight = 0, maxHeight = maxOverlayHeight)
        } else {
            val dockedHeight = if (imeBottomPx > 0) deckAboveImePx.coerceAtLeast(0) else bottomHeightPx
            Constraints.fixed(width, dockedHeight)
        }
        val bottomPlaceable = measurables[3].measure(bottomConstraints)
        val seamPlaceable = if (floatingAboveIme) {
            measurables[4].measure(Constraints.fixed(width, dividerPx))
        } else {
            measurables[4].measure(Constraints.fixed(0, 0))
        }

        layout(width, totalHeight) {
            topPlaceable.placeRelative(0, 0)
            hingePlaceable.placeRelative(0, topHeightPx)
            backdropPlaceable.placeRelative(0, hingeBottomPx)
            val bottomY = if (floatingAboveIme) {
                (floatBottomPx - bottomPlaceable.height).coerceAtLeast(clampedTopInsetPx)
            } else {
                hingeBottomPx
            }
            bottomPlaceable.placeRelative(0, bottomY)
            if (floatingAboveIme) {
                seamPlaceable.placeRelative(0, bottomY)
            }
        }
    }
}

/**
 * Measures [quickActions], [banners], and [composer] at their real sizes without hardcoded attachment
 * guesses: when all three fit inside the deck viewport, [composer] stays pinned below a bounded-scroll
 * [banners] container; when real attachments, warnings, or tight insets leave too little room, the
 * outer scrollable deck expands vertically so neither [banners] nor the composer input is dropped or crushed.
 */
@Composable
private fun TabletopDeckLayout(
    modifier: Modifier,
    viewportMinHeightPx: Int,
    viewportMaxHeightPx: Int,
    hasPendingPrompt: Boolean,
    quickActions: @Composable () -> Unit,
    banners: @Composable (maxHeight: Dp?) -> Unit,
    composer: @Composable () -> Unit,
) {
    SubcomposeLayout(modifier = modifier) { constraints ->
        val hPadPx = (if (constraints.maxWidth < 600.dp.roundToPx()) 12.dp else 24.dp).roundToPx()
        val vPadPx = 8.dp.roundToPx()
        val gapPx = 8.dp.roundToPx()
        val contentWidth = (constraints.maxWidth - 2 * hPadPx).coerceAtLeast(0)
        val boundedViewport = viewportMaxHeightPx != Constraints.Infinity
        val availableHeight = if (boundedViewport) (viewportMaxHeightPx - 2 * vPadPx).coerceAtLeast(0) else Constraints.Infinity
        val minBannerPx = TabletopMinBannerHeight.roundToPx()

        val quickPlaceable = subcompose("quick") {
            Box(Modifier.fillMaxWidth()) { quickActions() }
        }.single().measure(
            Constraints(minWidth = 0, maxWidth = contentWidth, minHeight = 0, maxHeight = availableHeight),
        )
        val hasQuick = quickPlaceable.height > 0
        val quickGap = if (hasQuick) gapPx else 0
        val belowQuick = if (boundedViewport) {
            (availableHeight - quickPlaceable.height - quickGap).coerceAtLeast(0)
        } else {
            Constraints.Infinity
        }

        val bannerPlaceable: Placeable
        val composerPlaceable: Placeable
        if (hasPendingPrompt) {
            val minPromptPx = TabletopMinPromptHeight.roundToPx()
            val remainingForBanners = if (boundedViewport) belowQuick - minPromptPx - gapPx else -1
            val boundedBanners = boundedViewport && remainingForBanners >= minBannerPx
            val bannerMaxH = if (boundedBanners) remainingForBanners else Constraints.Infinity
            val bannerMaxDp = if (boundedBanners) remainingForBanners.toDp() else null
            bannerPlaceable = subcompose("banners") {
                Box(Modifier.fillMaxWidth()) { banners(bannerMaxDp) }
            }.single().measure(
                Constraints(minWidth = 0, maxWidth = contentWidth, minHeight = 0, maxHeight = bannerMaxH),
            )
            val bannerH = bannerPlaceable.height
            val bannerGap = if (bannerH > 0) gapPx else 0
            val composerBudget = if (boundedViewport) {
                maxOf(minPromptPx, (belowQuick - bannerH - bannerGap).coerceAtLeast(0))
            } else {
                Constraints.Infinity
            }
            composerPlaceable = subcompose("composer") {
                CompositionLocalProvider(LocalComposerSoftMaxHeight provides Constraints.Infinity) {
                    Box(Modifier.fillMaxWidth()) { composer() }
                }
            }.single().measure(
                Constraints(minWidth = contentWidth, maxWidth = contentWidth, minHeight = 0, maxHeight = composerBudget),
            )
        } else {
            composerPlaceable = subcompose("composer") {
                CompositionLocalProvider(LocalComposerSoftMaxHeight provides belowQuick) {
                    Box(Modifier.fillMaxWidth()) { composer() }
                }
            }.single().measure(
                Constraints(minWidth = contentWidth, maxWidth = contentWidth, minHeight = 0, maxHeight = Constraints.Infinity),
            )
            val remainingForBanners = if (boundedViewport) belowQuick - composerPlaceable.height - gapPx else -1
            val boundedBanners = boundedViewport && remainingForBanners >= minBannerPx
            val bannerMaxH = if (boundedBanners) remainingForBanners else Constraints.Infinity
            val bannerMaxDp = if (boundedBanners) remainingForBanners.toDp() else null
            bannerPlaceable = subcompose("banners") {
                Box(Modifier.fillMaxWidth()) { banners(bannerMaxDp) }
            }.single().measure(
                Constraints(minWidth = 0, maxWidth = contentWidth, minHeight = 0, maxHeight = bannerMaxH),
            )
        }

        val showBanners = bannerPlaceable.height > 0
        val bannerH = if (showBanners) bannerPlaceable.height else 0
        val bannerGap = if (showBanners) gapPx else 0
        val contentHeight = vPadPx * 2 + quickPlaceable.height + quickGap + bannerH + bannerGap + composerPlaceable.height
        val totalHeight = maxOf(contentHeight, viewportMinHeightPx).coerceAtLeast(constraints.minHeight)

        layout(constraints.maxWidth, totalHeight) {
            var y = vPadPx
            if (hasQuick) {
                quickPlaceable.placeRelative(hPadPx, y)
                y += quickPlaceable.height + gapPx
            }
            if (showBanners) {
                bannerPlaceable.placeRelative(hPadPx, y)
                y += bannerPlaceable.height + gapPx
            }
            composerPlaceable.placeRelative(hPadPx, y)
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
    activeView: TabletopView,
    onSelectView: (TabletopView) -> Unit,
    onTitleClick: () -> Unit,
    onMenuClick: () -> Unit,
    working: Boolean,
    workingState: String,
    workingStartedAtMs: Long?,
    compacting: Boolean,
    hasPendingPrompt: Boolean,
) {
    val colors = FactoryTheme.colors
    val titleText = title ?: stringResource(R.string.chat_title_pending)
    val titleColor = if (title == null) colors.textTertiary else colors.textPrimary
    val detailsLabel = stringResource(R.string.session_details)
    val menuLabel = stringResource(R.string.session_menu)
    val showStatus = working || compacting || hasPendingPrompt
    val onOpenSidebar = LocalSidebarToggle.current

    Column(Modifier.fillMaxWidth()) {
        TabletopHeaderRow(
            modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp, top = 4.dp, bottom = 4.dp),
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
            trailing = {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (showStatus) {
                        TabletopStatusBadge(
                            working = working,
                            workingState = workingState,
                            workingStartedAtMs = workingStartedAtMs,
                            compacting = compacting,
                            hasPendingPrompt = hasPendingPrompt,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                    }
                    Box(
                        modifier = Modifier
                            .size(44.dp)
                            .clickable(role = Role.Button, onClickLabel = menuLabel, onClick = onMenuClick),
                        contentAlignment = Alignment.Center,
                    ) {
                        Image(
                            painter = painterResource(R.drawable.ic_ellipsis),
                            contentDescription = menuLabel,
                            modifier = Modifier.size(20.dp),
                            colorFilter = ColorFilter.tint(colors.textSecondary),
                        )
                    }
                }
            },
        )
        Box(Modifier.fillMaxWidth().height(1.dp).background(colors.borderOuter))
    }
}

/**
 * Keeps title, view switch, and trailing status + menu on one row at standard Fold sizes (matching Fold-C/Fold-D),
 * and wraps the switch onto a clean second row under narrow widths or large font scales so nothing clips or overlaps.
 */
@Composable
private fun TabletopHeaderRow(
    modifier: Modifier,
    title: @Composable () -> Unit,
    switcher: @Composable () -> Unit,
    trailing: @Composable () -> Unit,
) {
    Layout(
        content = {
            Box { title() }
            Box { switcher() }
            Box { trailing() }
        },
        modifier = modifier,
    ) { measurables, constraints ->
        val maxWidth = constraints.maxWidth
        val gapPx = 12.dp.roundToPx()
        val rowGapPx = 4.dp.roundToPx()
        val minTitlePx = (TabletopMinSingleRowTitle.toPx() * fontScale).roundToInt()
        val minWrappedTitlePx = 64.dp.roundToPx()
        val loose = constraints.copy(minWidth = 0, minHeight = 0)

        val switchPlaceable = measurables[1].measure(loose)
        val maxTrailingWidth = (maxWidth - minWrappedTitlePx - gapPx).coerceAtLeast(44.dp.roundToPx()).coerceAtMost(maxWidth)
        val trailingPlaceable = measurables[2].measure(loose.copy(maxWidth = maxTrailingWidth))
        val hasTrailing = trailingPlaceable.width > 0
        val singleRowBudget = maxWidth - switchPlaceable.width - gapPx - (if (hasTrailing) trailingPlaceable.width + gapPx else 0)

        if (singleRowBudget >= minTitlePx) {
            val titlePlaceable = measurables[0].measure(loose.copy(maxWidth = singleRowBudget))
            val height = maxOf(titlePlaceable.height, switchPlaceable.height, trailingPlaceable.height)
            layout(maxWidth, height) {
                titlePlaceable.placeRelative(0, (height - titlePlaceable.height) / 2)
                val trailingX = maxWidth - trailingPlaceable.width
                val switchSpaceEnd = if (hasTrailing) trailingX - gapPx else maxWidth
                val centeredSwitchX = (maxWidth - switchPlaceable.width) / 2
                val minSwitchX = titlePlaceable.width + gapPx
                val maxSwitchX = (switchSpaceEnd - switchPlaceable.width).coerceAtLeast(minSwitchX)
                val switchX = centeredSwitchX.coerceIn(minSwitchX, maxSwitchX)
                switchPlaceable.placeRelative(switchX, (height - switchPlaceable.height) / 2)
                if (hasTrailing) {
                    trailingPlaceable.placeRelative(trailingX, (height - trailingPlaceable.height) / 2)
                }
            }
        } else {
            val row1TitleBudget = (maxWidth - (if (hasTrailing) trailingPlaceable.width + gapPx else 0)).coerceAtLeast(0)
            val titlePlaceable = measurables[0].measure(loose.copy(maxWidth = row1TitleBudget))
            val row1Height = maxOf(titlePlaceable.height, trailingPlaceable.height)
            val totalHeight = row1Height + rowGapPx + switchPlaceable.height
            layout(maxWidth, totalHeight) {
                titlePlaceable.placeRelative(0, (row1Height - titlePlaceable.height) / 2)
                if (hasTrailing) {
                    trailingPlaceable.placeRelative(maxWidth - trailingPlaceable.width, (row1Height - trailingPlaceable.height) / 2)
                }
                val switchX = ((maxWidth - switchPlaceable.width) / 2).coerceAtLeast(0)
                switchPlaceable.placeRelative(switchX, row1Height + rowGapPx)
            }
        }
    }
}

@Composable
private fun TabletopViewSwitch(
    activeView: TabletopView,
    onSelectView: (TabletopView) -> Unit,
) {
    val colors = FactoryTheme.colors
    val switchDesc = stringResource(R.string.tabletop_view_switcher)
    val tabs = listOf(
        TabletopView.Chat to stringResource(R.string.tabletop_tab_chat),
        TabletopView.Changes to stringResource(R.string.panel_changes),
        TabletopView.Files to stringResource(R.string.panel_files),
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
                        .padding(horizontal = 12.dp, vertical = 5.dp),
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
    workingStartedAtMs: Long?,
    compacting: Boolean,
    hasPendingPrompt: Boolean,
    modifier: Modifier = Modifier,
) {
    val colors = FactoryTheme.colors
    val animate = LocalAnimate.current
    val clock = LocalTabletopClock.current
    val ticking = working && !compacting && !hasPendingPrompt && workingState != "waiting_for_tool_confirmation"
    val start = workingStartedAtMs ?: remember(ticking) { if (ticking) clock() else 0L }
    var elapsed by remember(ticking, start) {
        mutableLongStateOf(if (ticking && start > 0L) (clock() - start).coerceAtLeast(0L) else 0L)
    }
    if (ticking && animate) {
        LaunchedEffect(ticking, start) {
            while (true) {
                elapsed = (clock() - start).coerceAtLeast(0L)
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
        modifier = modifier,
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
    BoxWithConstraints(Modifier.fillMaxWidth().testTag(TABLETOP_ACTIONS_TAG)) {
        val viewportWidth = maxWidth
        TabletopQuickActionsLayout(
            hasPlan = plan != null,
            viewportWidth = viewportWidth,
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            stop = {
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
            },
            plan = {
                if (plan != null) {
                    val done = plan.count { it.done }
                    val step = currentStep(plan)
                    val openPlanLabel = stringResource(R.string.tabletop_plan_open)
                    Row(
                        modifier = Modifier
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
            },
            changes = {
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
                            modifier = Modifier.weight(1f, fill = false),
                            style = FactoryTheme.type.ui.copy(color = colors.textPrimary),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        BasicText(
                            text = diffStat(diff.unstagedTotalAdditions, diff.unstagedTotalDeletions),
                            style = FactoryTheme.type.mono,
                            maxLines = 1,
                            softWrap = false,
                        )
                    }
                }
            },
        )
    }
}

/**
 * Keeps quick actions on strictly one horizontal row (~44dp tall): Stop and Plan flush-left with
 * Changes flush-right when everything fits within [viewportWidth], and horizontally scrollable
 * left-to-right on narrow widths or large font scales so chips never wrap into a second vertical row.
 */
@Composable
private fun TabletopQuickActionsLayout(
    hasPlan: Boolean,
    viewportWidth: Dp,
    modifier: Modifier,
    stop: @Composable () -> Unit,
    plan: @Composable () -> Unit,
    changes: @Composable () -> Unit,
) {
    Layout(
        content = {
            Box { stop() }
            Box { plan() }
            Box { changes() }
        },
        modifier = modifier,
    ) { measurables, constraints ->
        val viewportPx = viewportWidth.roundToPx().coerceAtLeast(0)
        val gapPx = 8.dp.roundToPx()
        val itemConstraints = Constraints(
            minWidth = 0,
            maxWidth = viewportPx,
            minHeight = 0,
            maxHeight = constraints.maxHeight,
        )

        val stopP = measurables[0].measure(itemConstraints)
        val changesP = measurables[2].measure(itemConstraints)
        val hasStop = stopP.width > 0
        val hasChanges = changesP.width > 0

        val minPlanSingleRowPx = (TabletopMinSingleRowPlan.toPx() * fontScale).roundToInt().coerceAtMost(viewportPx)
        val singleRowPlanBudget = viewportPx - (if (hasStop) stopP.width + gapPx else 0) - (if (hasChanges) changesP.width + gapPx else 0)
        val fitsViewport = if (hasPlan) {
            singleRowPlanBudget >= minPlanSingleRowPx
        } else {
            stopP.width + (if (hasStop && hasChanges) gapPx else 0) + changesP.width <= viewportPx
        }

        if (fitsViewport) {
            val planP = measurables[1].measure(itemConstraints.copy(maxWidth = singleRowPlanBudget.coerceAtLeast(0)))
            val height = maxOf(stopP.height, planP.height, changesP.height)
            layout(viewportPx, height) {
                var x = 0
                if (hasStop) {
                    stopP.placeRelative(x, (height - stopP.height) / 2)
                    x += stopP.width + gapPx
                }
                if (planP.width > 0) {
                    planP.placeRelative(x, (height - planP.height) / 2)
                }
                if (hasChanges) {
                    changesP.placeRelative(viewportPx - changesP.width, (height - changesP.height) / 2)
                }
            }
        } else {
            val planMaxWidth = if (hasPlan) maxOf(minPlanSingleRowPx, singleRowPlanBudget).coerceIn(0, viewportPx) else 0
            val planP = measurables[1].measure(itemConstraints.copy(maxWidth = planMaxWidth))
            val items = listOf(stopP, planP, changesP).filter { it.width > 0 }
            val contentWidth = items.sumOf { it.width } + gapPx * (items.size - 1).coerceAtLeast(0)
            val width = maxOf(viewportPx, contentWidth)
            val height = items.maxOfOrNull { it.height } ?: 0
            layout(width, height) {
                var x = 0
                items.forEach { item ->
                    item.placeRelative(x, (height - item.height) / 2)
                    x += item.width + gapPx
                }
            }
        }
    }
}
