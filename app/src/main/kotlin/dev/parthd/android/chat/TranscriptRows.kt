package dev.parthd.android.chat

import android.content.ClipData
import androidx.annotation.DrawableRes
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import dev.parthd.android.R
import dev.parthd.android.chat.changes.gitActionIcon
import dev.parthd.android.chat.changes.gitMessageBody
import dev.parthd.android.chat.changes.gitMessageTitle
import dev.parthd.android.chat.diff.InlineDiff
import dev.parthd.android.chat.diff.diffStat
import dev.parthd.android.chat.markdown.Markdown
import dev.parthd.android.ui.components.LocalAnimate
import dev.parthd.android.ui.components.Spinner
import dev.parthd.android.ui.theme.FactoryTheme
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.abs

internal const val ROW_STATUS_TAG = "row status"
internal const val SCROLL_FADE_TAG = "scroll fade"

internal class DisclosureAnchor(
    val viewportTop: () -> Float,
    val viewportHeight: () -> Float,
    val topPadding: () -> Float,
    val bottomPadding: () -> Float,
    val scrollBy: suspend (Float) -> Float,
) {
    private var nextToken = 0
    private var activeToken = 0

    fun beginAnchor(): Int = (++nextToken).also { activeToken = it }

    fun isActive(token: Int): Boolean = token != 0 && activeToken == token

    fun cancel() {
        activeToken = 0
    }
}

internal val LocalDisclosureAnchor = staticCompositionLocalOf<DisclosureAnchor?> { null }
internal val LocalThinkingClock = staticCompositionLocalOf<() -> Long> { System::currentTimeMillis }

private val disclosureEasing = CubicBezierEasing(0.22f, 1f, 0.36f, 1f)

@DrawableRes
internal fun toolIcon(name: String): Int = when (name) {
    "Execute" -> R.drawable.ic_terminal
    "Read" -> R.drawable.ic_book_open
    "Edit" -> R.drawable.ic_pen_line
    "MultiEdit", "ApplyPatch" -> R.drawable.ic_file_diff
    "Create" -> R.drawable.ic_file_plus
    "Grep" -> R.drawable.ic_search
    "Glob" -> R.drawable.ic_file_search
    "LS" -> R.drawable.ic_list_tree
    "WebSearch" -> R.drawable.ic_globe
    "FetchUrl" -> R.drawable.ic_link
    "Task" -> R.drawable.ic_bot
    "Skill" -> R.drawable.ic_wrench
    "AskUser" -> R.drawable.ic_circle_help
    "TodoWrite" -> R.drawable.ic_list
    else -> R.drawable.ic_file
}

@Composable
fun TranscriptRow(item: TranscriptItem, rewind: RewindOffer? = null) {
    val colors = FactoryTheme.colors
    when (item) {
        is TranscriptItem.UserMessage -> UserMessage(item, rewind)
        is TranscriptItem.AssistantText -> SelectionContainer {
            Markdown(item.text, FactoryTheme.type.body.copy(color = colors.textPrimary))
        }
        is TranscriptItem.Thinking -> ThinkingRow(item)
        is TranscriptItem.ToolRun -> ToolRow(item)
        is TranscriptItem.ExploredGroup -> {
            val files = item.allReads
            val label = when {
                item.running && files -> pluralStringResource(R.plurals.chat_exploring_files, item.count, item.count)
                item.running -> pluralStringResource(R.plurals.chat_exploring_searches, item.count, item.count)
                files -> pluralStringResource(R.plurals.chat_explored_files, item.count, item.count)
                else -> pluralStringResource(R.plurals.chat_explored_searches, item.count, item.count)
            }
            Disclosure(
                label = buildAnnotatedString { append(label) },
                icon = if (files) R.drawable.ic_book_open else R.drawable.ic_search,
                running = item.running,
            ) {
                Column { item.runs.forEach { ToolRow(it, nested = true) } }
            }
        }
        is TranscriptItem.GitActionRow -> {
            val title = gitMessageTitle(item.action)
            Disclosure(buildAnnotatedString { append(title) }, gitActionIcon(item.action), running = item.running) {
                BasicText(gitMessageBody(item.action), style = FactoryTheme.type.caption.copy(color = colors.textTertiary))
            }
        }
        is TranscriptItem.Interrupted -> BasicText(
            stringResource(R.string.chat_interrupted),
            Modifier.padding(horizontal = 6.dp),
            style = FactoryTheme.type.mono.copy(color = colors.textTertiary),
        )
        is TranscriptItem.Error -> BasicText(item.message, style = FactoryTheme.type.caption.copy(color = colors.errorText))
        is TranscriptItem.Notice -> BasicText(item.text, Modifier.padding(horizontal = 6.dp), style = FactoryTheme.type.caption.copy(color = colors.textTertiary))
    }
}

private val UserBubbleShape = RoundedCornerShape(8.dp)

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun UserMessage(item: TranscriptItem.UserMessage, rewind: RewindOffer?) {
    val colors = FactoryTheme.colors
    var menu by remember { mutableStateOf(false) }
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    val dashColor = colors.borderStrong
    Box(Modifier.fillMaxWidth().padding(start = 36.dp), contentAlignment = Alignment.CenterEnd) {
        Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(5.dp)) {
            Column(
                Modifier
                    .widthIn(max = 560.dp)
                    .alpha(if (item.pending) 0.78f else 1f)
                    .background(colors.userBubble, UserBubbleShape)
                    .then(
                        if (item.pending) {
                            Modifier.drawBehind {
                                val r = 8.dp.toPx()
                                drawRoundRect(
                                    color = dashColor,
                                    cornerRadius = CornerRadius(r, r),
                                    style = Stroke(
                                        width = 1.dp.toPx(),
                                        pathEffect = PathEffect.dashPathEffect(floatArrayOf(5.dp.toPx(), 4.dp.toPx())),
                                    ),
                                )
                            }
                        } else {
                            Modifier.border(1.dp, colors.userBubbleBorder, UserBubbleShape)
                        },
                    )
                    .combinedClickable(onClick = {}, onLongClick = { menu = true })
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (item.images.isNotEmpty() || item.files.isNotEmpty()) MessageAttachments(item.images, item.files)
                if (item.text.isNotEmpty()) Markdown(item.text, FactoryTheme.type.body.copy(color = colors.userBubbleText))
            }
            if (item.pending) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Image(
                        painter = painterResource(R.drawable.ic_clock),
                        contentDescription = null,
                        modifier = Modifier.size(12.dp),
                        colorFilter = ColorFilter.tint(colors.textTertiary),
                    )
                    BasicText(
                        text = stringResource(R.string.chat_sending),
                        style = FactoryTheme.type.caption.copy(color = colors.textTertiary),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
        if (menu) {
            val popupShape = RoundedCornerShape(8.dp)
            Popup(
                alignment = Alignment.TopEnd,
                offset = IntOffset(0, 0),
                onDismissRequest = { menu = false },
                properties = PopupProperties(focusable = true),
            ) {
                Column(
                    Modifier
                        .widthIn(max = 280.dp)
                        .background(colors.surfaceRaised, popupShape)
                        .border(1.dp, colors.borderInner, popupShape)
                        .padding(vertical = 4.dp),
                ) {
                    MenuItem(R.drawable.ic_copy, stringResource(R.string.chat_copy_message)) {
                        scope.launch { clipboard.setClipEntry(ClipEntry(ClipData.newPlainText("message", item.text))) }
                        menu = false
                    }
                    if (rewind != null && !item.pending) {
                        MenuItem(R.drawable.ic_rewind, stringResource(R.string.chat_rewind_action), blocked = rewind.blocked) {
                            menu = false
                            rewind.start(item)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun MenuItem(@DrawableRes icon: Int, label: String, blocked: String? = null, onClick: () -> Unit) {
    val colors = FactoryTheme.colors
    Row(
        modifier = Modifier
            .heightIn(min = 44.dp)
            .alpha(if (blocked == null) 1f else 0.4f)
            .clickable(enabled = blocked == null, role = Role.Button, onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Image(painterResource(icon), null, Modifier.size(14.dp), colorFilter = ColorFilter.tint(colors.textSecondary))
        Column(Modifier.weight(1f, fill = false)) {
            BasicText(label, style = FactoryTheme.type.ui.copy(color = colors.textPrimary))
            blocked?.let { BasicText(it, style = FactoryTheme.type.caption.copy(color = colors.textTertiary)) }
        }
    }
}

@Composable
private fun ScrollFadeBox(
    fadeColor: Color,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    val scroll = rememberScrollState()
    Box(modifier.fillMaxWidth().heightIn(max = 300.dp)) {
        Box(Modifier.fillMaxWidth().verticalScroll(scroll)) { content() }
        if (scroll.canScrollForward) {
            Box(
                Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .height(28.dp)
                    .background(Brush.verticalGradient(listOf(fadeColor.copy(alpha = 0f), fadeColor)))
                    .testTag(SCROLL_FADE_TAG),
            )
        }
    }
}

@Composable
private fun ThinkingRow(item: TranscriptItem.Thinking) {
    val colors = FactoryTheme.colors
    val animate = LocalAnimate.current
    val clock = LocalThinkingClock.current
    val startedAt = item.startedAtMs
    var elapsed by remember(item.key, startedAt) {
        mutableLongStateOf(if (item.streaming && startedAt != null) (clock() - startedAt).coerceAtLeast(0L) else 0L)
    }
    if (item.streaming && animate && startedAt != null) {
        LaunchedEffect(item.key, startedAt) {
            while (true) {
                elapsed = (clock() - startedAt).coerceAtLeast(0L)
                delay(1_000)
            }
        }
    }
    val label = when {
        item.streaming -> if (elapsed >= 1_000) stringResource(R.string.chat_thinking_for, formatDuration(elapsed)) else stringResource(R.string.chat_thinking)
        item.durationMs != null -> stringResource(R.string.chat_thought_for, formatDuration(item.durationMs))
        else -> stringResource(R.string.chat_thought)
    }
    Disclosure(label = buildAnnotatedString { append(label) }, icon = null, running = item.streaming, showSpinner = false) {
        ScrollFadeBox(fadeColor = colors.page) {
            Markdown(item.text.trim(), FactoryTheme.type.caption.copy(color = colors.textTertiary))
        }
    }
}

@Composable
private fun ToolRow(run: TranscriptItem.ToolRun, nested: Boolean = false) {
    val colors = FactoryTheme.colors
    val running = run.status == ToolStatus.Running || run.status == ToolStatus.Pending
    val failed = stringResource(R.string.chat_tool_failed)
    val declined = stringResource(R.string.chat_spec_kept_iterating)
    val additions = run.diff.sumOf { it.additions }
    val deletions = run.diff.sumOf { it.deletions }
    val stat = if (run.diff.isNotEmpty()) diffStat(additions, deletions) else null
    val label = buildAnnotatedString {
        append(run.title)
        if (run.header.isNotEmpty()) append(' ').append(run.header)
        if (stat != null) {
            append("  ")
            append(stat)
        }
        if (run.status == ToolStatus.Error) withStyle(SpanStyle(color = colors.errorText)) { append(failed) }
        if (run.status == ToolStatus.Declined) withStyle(SpanStyle(color = colors.textTertiary)) { append(declined) }
    }
    val expandedShape = RoundedCornerShape(8.dp)
    val boxModifier = Modifier
        .clip(expandedShape)
        .background(colors.codeBackground, expandedShape)
        .border(1.dp, colors.borderOuter, expandedShape)
    Disclosure(label, toolIcon(run.name), running, status = run.status, nested = nested, showDoneDot = run.name == "Execute") {
        if (run.diff.isNotEmpty() && run.status != ToolStatus.Error) {
            ScrollFadeBox(fadeColor = colors.codeBackground, modifier = boxModifier) {
                Column(Modifier.fillMaxWidth()) {
                    run.diff.forEach { file ->
                        if (run.diff.size > 1) {
                            BasicText(file.path, Modifier.padding(horizontal = 8.dp, vertical = 4.dp), style = FactoryTheme.type.mono.copy(color = colors.textSecondary))
                        }
                        InlineDiff(file)
                    }
                }
            }
            return@Disclosure
        }
        val text = when {
            run.status == ToolStatus.Cancelled -> stringResource(R.string.chat_tool_cancelled)
            run.result.isNullOrBlank() -> stringResource(if (running) R.string.chat_tool_running else R.string.chat_tool_no_output)
            run.status == ToolStatus.Declined -> run.result.removePrefix("Error: ").trimEnd()
            else -> run.result.trimEnd()
        }
        ScrollFadeBox(fadeColor = colors.codeBackground, modifier = boxModifier) {
            SelectionContainer {
                BasicText(
                    text = text,
                    modifier = Modifier.fillMaxWidth().padding(10.dp),
                    style = FactoryTheme.type.mono.copy(color = if (run.status == ToolStatus.Error) colors.errorText else colors.textSecondary),
                )
            }
        }
    }
}

@Composable
private fun shimmer(base: Color, running: Boolean): Brush? {
    if (!running || !LocalAnimate.current) return null
    val transition = rememberInfiniteTransition(label = "shimmer")
    val x by transition.animateFloat(
        initialValue = -300f,
        targetValue = 900f,
        animationSpec = infiniteRepeatable(tween(2_000, easing = LinearEasing), RepeatMode.Restart),
        label = "shimmer x",
    )
    val bright = FactoryTheme.colors.textPrimary
    return Brush.linearGradient(listOf(base, bright, base), start = Offset(x, 0f), end = Offset(x + 200f, 0f))
}

@Composable
private fun Disclosure(
    label: androidx.compose.ui.text.AnnotatedString,
    @DrawableRes icon: Int?,
    running: Boolean,
    status: ToolStatus? = null,
    nested: Boolean = false,
    showSpinner: Boolean = true,
    showDoneDot: Boolean = false,
    content: @Composable () -> Unit,
) {
    val colors = FactoryTheme.colors
    val anchor = LocalDisclosureAnchor.current
    var open by rememberSaveable { mutableStateOf(false) }
    val visibility = remember { MutableTransitionState(open) }
    visibility.targetState = open
    var rowCoords by remember { mutableStateOf<LayoutCoordinates?>(null) }
    var headerCoords by remember { mutableStateOf<LayoutCoordinates?>(null) }
    var anchorTargetY by remember { mutableFloatStateOf(Float.NaN) }
    var anchorExpanding by remember { mutableStateOf(false) }
    var anchorToken by remember { mutableIntStateOf(0) }
    if (anchor != null) {
        LaunchedEffect(anchor, anchorToken) {
            if (anchorToken == 0) return@LaunchedEffect
            val targetY = anchorTargetY
            if (targetY.isNaN()) return@LaunchedEffect
            val expanding = anchorExpanding
            var settledFrames = 0
            while (anchor.isActive(anchorToken)) {
                withFrameNanos {}
                if (!anchor.isActive(anchorToken)) break
                val coords = headerCoords?.takeIf { it.isAttached } ?: break
                val currentY = coords.positionInRoot().y - anchor.viewportTop()
                val desiredY = if (expanding) {
                    val viewportHeight = anchor.viewportHeight()
                    if (viewportHeight > 0f) {
                        val rowHeight = rowCoords?.takeIf { it.isAttached }?.size?.height?.toFloat() ?: coords.size.height.toFloat()
                        val topBound = minOf(targetY, anchor.topPadding()).coerceAtLeast(0f)
                        val bottomBound = (viewportHeight - anchor.bottomPadding()).coerceAtLeast(topBound)
                        val maxY = (bottomBound - rowHeight).coerceAtLeast(topBound)
                        targetY.coerceIn(topBound, maxY)
                    } else {
                        targetY
                    }
                } else {
                    targetY
                }
                val delta = desiredY - currentY
                val settled = visibility.isIdle && visibility.currentState == expanding
                if (abs(delta) >= 0.5f) {
                    val consumed = anchor.scrollBy(delta)
                    if (settled && (abs(consumed) < 0.5f || ++settledFrames >= 2)) break
                } else if (settled) {
                    break
                }
            }
        }
    }
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val chevron by animateFloatAsState(if (open) 0f else -90f, tween(200), label = "chevron")
    val base = FactoryTheme.type.mono.copy(color = colors.textSecondary)
    val brush = shimmer(colors.textSecondary, running)
    val style: TextStyle = if (brush != null) base.copy(brush = brush) else base
    Column(Modifier.fillMaxWidth().onGloballyPositioned { rowCoords = it }) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 28.dp)
                .onGloballyPositioned { headerCoords = it }
                .background(if (pressed) colors.hover else Color.Transparent, FactoryTheme.shapes.surface)
                .clickable(interactionSource = interaction, indication = null, role = Role.Button) {
                    val nextOpen = !open
                    val liveY = if (anchor != null) {
                        headerCoords?.takeIf { it.isAttached }?.let { it.positionInRoot().y - anchor.viewportTop() }
                    } else {
                        null
                    }
                    if (anchor != null && liveY != null) {
                        anchorTargetY = liveY
                        anchorExpanding = nextOpen
                        anchorToken = anchor.beginAnchor()
                    }
                    open = nextOpen
                }
                .padding(horizontal = if (nested) 4.dp else 2.dp, vertical = 2.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (icon != null) {
                Image(
                    painterResource(icon),
                    null,
                    Modifier.size(13.dp),
                    colorFilter = ColorFilter.tint(if (status == ToolStatus.Error) colors.errorText else colors.textTertiary),
                )
            }
            BasicText(label, Modifier.weight(1f, fill = false), style = style, maxLines = 1, overflow = TextOverflow.Ellipsis)
            when {
                running && showSpinner -> Spinner(Modifier.testTag(ROW_STATUS_TAG))
                status == ToolStatus.Error -> Box(Modifier.size(6.dp).background(colors.errorText, CircleShape).testTag(ROW_STATUS_TAG))
                status == ToolStatus.Done && showDoneDot -> Box(Modifier.size(6.dp).background(colors.successText, CircleShape))
                else -> {}
            }
            Image(
                painterResource(R.drawable.ic_chevron_down),
                contentDescription = null,
                modifier = Modifier.size(11.dp).rotate(chevron),
                colorFilter = ColorFilter.tint(colors.textTertiary),
            )
        }
        AnimatedVisibility(
            visibleState = visibility,
            enter = expandVertically(tween(280, easing = disclosureEasing)) + fadeIn(tween(280, easing = disclosureEasing)),
            exit = shrinkVertically(tween(200, easing = disclosureEasing)) + fadeOut(tween(200, easing = disclosureEasing)),
        ) {
            Box(Modifier.padding(start = 12.dp, top = 4.dp, bottom = 4.dp)) { content() }
        }
    }
}
