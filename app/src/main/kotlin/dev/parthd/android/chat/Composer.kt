package dev.parthd.android.chat

import android.content.ActivityNotFoundException
import android.content.Intent
import android.speech.RecognizerIntent
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.content.contentReceiver
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.InputTransformation
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.Placeable
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import kotlin.math.roundToInt
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringArrayResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.isSpecified
import androidx.compose.ui.unit.sp
import dev.parthd.android.R
import dev.parthd.android.chat.markdown.Markdown
import dev.parthd.android.missions.MODE_MISSION
import dev.parthd.android.settings.LocalRotatePhrases
import dev.parthd.android.ui.components.ButtonStyle
import dev.parthd.android.ui.components.FactoryButton
import dev.parthd.android.ui.components.FactoryTextField
import dev.parthd.android.ui.components.LocalAnimate
import dev.parthd.android.ui.components.LocalSurfaceFocus
import dev.parthd.android.ui.components.SectionLabel
import dev.parthd.android.ui.components.Spinner
import dev.parthd.android.ui.theme.FactoryTheme
import dev.parthd.protocol.ModelInfo
import dev.parthd.protocol.SessionEvent
import dev.parthd.protocol.SessionSettings
import dev.parthd.protocol.SkillInfo
import kotlinx.coroutines.delay
import kotlin.random.Random

private const val PHRASE_MILLIS = 10_000L
private const val PHRASE_FADE_MILLIS = 400

private val StopFill = Color(0xFF342F2D)
private val StopPressed = Color(0xFF403A37)
private val ComposerMinInputHeight = 44.dp
private val ComposerInputVerticalPadding = 18.dp
private val ComposerTightMinInputHeight = 32.dp
private val ComposerTightInputPad = 4.dp
internal val ComposerFooterMinHeight = 46.dp
internal val ComposerMinAttachmentHeight = 41.dp
internal val ComposerCompactAttachmentMinHeight = 26.dp

internal fun composerMinInputHeightPx(density: Density, bodyStyle: TextStyle): Int = with(density) {
    val lineSp = if (bodyStyle.lineHeight.isSpecified) bodyStyle.lineHeight else bodyStyle.fontSize
    val linePx = if (lineSp.isSpecified) lineSp.roundToPx() else 0
    maxOf(ComposerMinInputHeight.roundToPx(), linePx + ComposerInputVerticalPadding.roundToPx())
}

internal fun composerTightInputHeightPx(density: Density, bodyStyle: TextStyle): Int = with(density) {
    val lineSp = if (bodyStyle.lineHeight.isSpecified) bodyStyle.lineHeight else bodyStyle.fontSize
    val linePx = if (lineSp.isSpecified) lineSp.roundToPx() else 0
    maxOf(ComposerTightMinInputHeight.roundToPx(), linePx + (ComposerTightInputPad * 2).roundToPx())
}

/** Preferred max height in pixels when the composer sits inside a scrollable host (unbounded height): caps multi-line draft growth while preserving [ComposerMinInputHeight]. */
internal val LocalComposerSoftMaxHeight = compositionLocalOf { Constraints.Infinity }

enum class ComposerPicker { Model, Autonomy, Mode, Skills, Mcp }

@Composable
internal fun Composer(
    draft: TextFieldState,
    prompt: ComposerPrompt,
    status: StatusMode,
    queued: Int,
    working: Boolean,
    block: SendBlock?,
    onSend: () -> Unit,
    onStop: () -> Unit,
    controls: @Composable RowScope.() -> Unit,
    rotatePhrases: Boolean = LocalRotatePhrases.current,
    answer: (@Composable () -> Unit)? = null,
    attachments: (@Composable () -> Unit)? = null,
    noImagesModel: String? = null,
    hasAttachments: Boolean = false,
    noPdfsModel: String? = null,
    onPasteImages: ((PastedImages) -> Unit)? = null,
    onUserEdit: ((CharSequence) -> Unit)? = null,
    ready: Boolean = true,
    showStop: Boolean = true,
) {
    val colors = FactoryTheme.colors
    val bodyStyle = FactoryTheme.type.body
    val shape = RoundedCornerShape(12.dp)
    val softMaxHeightPx = LocalComposerSoftMaxHeight.current
    val hasAnswer = answer != null
    Layout(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(colors.surfaceRaised)
            .border(1.dp, colors.borderInner, shape),
        content = {
            Column(Modifier.fillMaxWidth()) {
                if (status != StatusMode.Idle || queued > 0) {
                    StatusLine(status, queued, rotatePhrases)
                    SegmentDivider()
                }
            }
            Column(Modifier.fillMaxWidth()) {
                if (answer == null && attachments != null) {
                    attachments()
                    SegmentDivider()
                }
            }
            Box(Modifier.fillMaxWidth()) {
                if (answer != null) {
                    answer()
                } else {
                    InputSegment(draft, placeholder(prompt), onPasteImages, onUserEdit)
                }
            }
            Column(Modifier.fillMaxWidth()) {
                if (answer != null) SegmentDivider()
                Row(
                    Modifier.fillMaxWidth().padding(start = 4.dp, end = 6.dp, top = 2.dp, bottom = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Row(
                        Modifier.weight(1f).padding(horizontal = 4.dp),
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        content = controls,
                    )
                    if (answer == null) {
                        VoiceButton(onText = { spoken ->
                            draft.edit { append(if (length == 0 || toString().endsWith(' ')) spoken else " $spoken") }
                            onUserEdit?.invoke(draft.text)
                        })
                    }
                    if (working && showStop) StopButton(ready, onStop)
                    if (answer == null && (!working || !showStop || draft.text.isNotBlank() || hasAttachments)) {
                        SendButton(block, noImagesModel, noPdfsModel, onSend)
                    }
                }
            }
        },
    ) { measurables, constraints ->
        val bounded = constraints.hasBoundedHeight
        val width = constraints.maxWidth
        val minInputPx = composerMinInputHeightPx(this, bodyStyle)
        val headerP: Placeable
        val attachP: Placeable
        val bodyP: Placeable
        val footerP: Placeable
        val showHeader: Boolean
        if (bounded && !hasAnswer) {
            // Prioritize footer, visible attachments when present, and one full input line before optional status chrome.
            footerP = measurables[3].measure(Constraints(minWidth = width, maxWidth = width, minHeight = 0, maxHeight = constraints.maxHeight))
            val afterFooter = (constraints.maxHeight - footerP.height).coerceAtLeast(0)
            val naturalOptional = (afterFooter - minOf(minInputPx, afterFooter)).coerceAtLeast(0)
            val attachBudget = if (hasAttachments) {
                val reservedAttach = minOf(ComposerMinAttachmentHeight.roundToPx(), (afterFooter * 2) / 5)
                val floorAttach = minOf(ComposerCompactAttachmentMinHeight.roundToPx(), afterFooter / 2)
                maxOf(naturalOptional, reservedAttach, floorAttach)
            } else {
                naturalOptional
            }
            attachP = measurables[1].measure(Constraints(minWidth = width, maxWidth = width, minHeight = 0, maxHeight = attachBudget))
            val remainingForInputAndHeader = (afterFooter - attachP.height).coerceAtLeast(0)
            val headerBudget = (remainingForInputAndHeader - minOf(minInputPx, remainingForInputAndHeader)).coerceAtLeast(0)
            headerP = measurables[0].measure(Constraints(minWidth = width, maxWidth = width, minHeight = 0, maxHeight = Constraints.Infinity))
            showHeader = headerP.height > 0 && headerP.height <= headerBudget
            val bodyMax = (remainingForInputAndHeader - if (showHeader) headerP.height else 0).coerceAtLeast(0)
            bodyP = measurables[2].measure(Constraints(minWidth = width, maxWidth = width, minHeight = 0, maxHeight = bodyMax))
        } else {
            val headerMax = if (bounded) constraints.maxHeight else Constraints.Infinity
            headerP = measurables[0].measure(Constraints(minWidth = width, maxWidth = width, minHeight = 0, maxHeight = headerMax))
            showHeader = headerP.height > 0
            val attachMax = if (bounded) (constraints.maxHeight - headerP.height).coerceAtLeast(0) else Constraints.Infinity
            attachP = measurables[1].measure(Constraints(minWidth = width, maxWidth = width, minHeight = 0, maxHeight = attachMax))
            val footerMax = if (bounded) (constraints.maxHeight - headerP.height - attachP.height).coerceAtLeast(0) else Constraints.Infinity
            footerP = measurables[3].measure(Constraints(minWidth = width, maxWidth = width, minHeight = 0, maxHeight = footerMax))
            val chromeH = headerP.height + attachP.height + footerP.height
            val bodyMax = when {
                bounded -> (constraints.maxHeight - chromeH).coerceAtLeast(0)
                !hasAnswer && softMaxHeightPx != Constraints.Infinity ->
                    (softMaxHeightPx - chromeH).coerceAtLeast(minInputPx)
                else -> Constraints.Infinity
            }
            bodyP = measurables[2].measure(Constraints(minWidth = width, maxWidth = width, minHeight = 0, maxHeight = bodyMax))
        }
        val usedHeaderH = if (showHeader) headerP.height else 0
        val totalH = (usedHeaderH + attachP.height + bodyP.height + footerP.height).let {
            if (bounded) it.coerceIn(constraints.minHeight, constraints.maxHeight) else it.coerceAtLeast(constraints.minHeight)
        }
        layout(width, totalH) {
            var y = 0
            if (showHeader) {
                headerP.placeRelative(0, y)
                y += headerP.height
            }
            if (attachP.height > 0) {
                attachP.placeRelative(0, y)
                y += attachP.height
            }
            bodyP.placeRelative(0, y)
            y += bodyP.height
            footerP.placeRelative(0, y)
        }
    }
}

@Composable
internal fun SegmentDivider() = Box(Modifier.fillMaxWidth().height(1.dp).background(FactoryTheme.colors.borderInner))

@Composable
private fun placeholder(prompt: ComposerPrompt) = stringResource(
    when (prompt) {
        ComposerPrompt.NewSession -> R.string.chat_placeholder_new
        ComposerPrompt.Task -> R.string.new_session_placeholder
        ComposerPrompt.Message -> R.string.chat_placeholder
        ComposerPrompt.FollowUp -> R.string.chat_placeholder_follow_up
        ComposerPrompt.WaitingForSession -> R.string.chat_placeholder_waiting
        ComposerPrompt.SelectOption -> R.string.chat_placeholder_select_option
        ComposerPrompt.Questionnaire -> R.string.chat_placeholder_questionnaire
    },
)

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun InputSegment(
    draft: TextFieldState,
    placeholder: String,
    onPasteImages: ((PastedImages) -> Unit)?,
    onUserEdit: ((CharSequence) -> Unit)?,
) {
    val colors = FactoryTheme.colors
    val style = FactoryTheme.type.body.copy(color = colors.textPrimary)
    val receiver = if (onPasteImages == null) Modifier else Modifier.contentReceiver { takeImages(it, onPasteImages) }
    val transformation = remember(onUserEdit) {
        onUserEdit?.let { onEdit ->
            InputTransformation {
                if (changes.changeCount > 0) onEdit(asCharSequence())
            }
        }
    }
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val tight = constraints.hasBoundedHeight && maxHeight < ComposerMinInputHeight
        val minHeight = if (tight) minOf(ComposerTightMinInputHeight, maxHeight) else ComposerMinInputHeight
        val topPad = if (tight) ComposerTightInputPad else 12.dp
        val bottomPad = if (tight) ComposerTightInputPad else 6.dp
        BasicTextField(
            state = draft,
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = minHeight, max = 250.dp)
                .then(receiver),
            textStyle = style,
            lineLimits = TextFieldLineLimits.MultiLine(),
            inputTransformation = transformation,
            cursorBrush = SolidColor(colors.accentFill),
            decorator = { inner ->
                Box(
                    Modifier.padding(start = 14.dp, end = 14.dp, top = topPad, bottom = bottomPad),
                    contentAlignment = if (tight) Alignment.CenterStart else Alignment.TopStart,
                ) {
                    if (draft.text.isEmpty()) BasicText(placeholder, style = style.copy(color = colors.textTertiary), maxLines = 2, overflow = TextOverflow.Ellipsis)
                    inner()
                }
            },
        )
    }
}

@Composable
private fun StatusLine(mode: StatusMode, queued: Int, rotate: Boolean) {
    val colors = FactoryTheme.colors
    val caption = FactoryTheme.type.caption.copy(color = colors.textTertiary)
    val first = when (mode) {
        StatusMode.Pondering -> stringResource(R.string.chat_status_thinking)
        StatusMode.Responding -> stringResource(R.string.chat_status_streaming)
        StatusMode.Waiting -> stringResource(R.string.chat_status_waiting)
        StatusMode.Compacting -> stringResource(R.string.chat_status_compacting)
        StatusMode.Idle -> null
    }
    val phrases = when (mode) {
        StatusMode.Pondering -> stringArrayResource(R.array.status_ponders)
        StatusMode.Responding -> stringArrayResource(R.array.status_responds)
        StatusMode.Waiting -> stringArrayResource(R.array.status_waits)
        else -> emptyArray()
    }
    val animate = LocalAnimate.current
    // Visual status-phrase rotation index, not entity state.
    @Suppress("UnkeyedEntityState")
    var index by remember(mode) { mutableIntStateOf(-1) }
    LaunchedEffect(mode, rotate, animate) {
        if (!animate || !rotate || phrases.isEmpty()) return@LaunchedEffect
        while (true) {
            delay(PHRASE_MILLIS)
            index = nextPhrase(phrases.size, index, Random)
        }
    }
    Row(
        Modifier.fillMaxWidth().heightIn(min = 32.dp).padding(horizontal = 12.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (first != null) {
            Spinner()
            Crossfade(phrases.getOrNull(index) ?: first, Modifier.weight(1f), animationSpec = tween(PHRASE_FADE_MILLIS), label = "status phrase") {
                BasicText(it, style = caption, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        } else {
            Spacer(Modifier.weight(1f))
        }
        if (queued > 0) BasicText(pluralStringResource(R.plurals.chat_queued, queued, queued), style = caption, maxLines = 1)
    }
}

@Composable
private fun SendButton(block: SendBlock?, noImagesModel: String?, noPdfsModel: String?, onSend: () -> Unit) {
    val colors = FactoryTheme.colors
    val label = stringResource(R.string.chat_send)
    val reason = when (block) {
        SendBlock.NotReady -> stringResource(R.string.chat_placeholder_waiting)
        SendBlock.PendingPermission -> stringResource(R.string.chat_send_pending_permission)
        SendBlock.PendingQuestion -> stringResource(R.string.chat_placeholder_questionnaire)
        SendBlock.Empty -> stringResource(R.string.chat_send_empty)
        SendBlock.NoImageSupport -> stringResource(R.string.attach_no_images, noImagesModel.orEmpty())
        SendBlock.NoPdfSupport -> stringResource(R.string.attach_no_pdfs, noPdfsModel.orEmpty())
        SendBlock.Attaching -> stringResource(R.string.attach_adding)
        SendBlock.TooLong -> stringResource(R.string.attach_too_long)
        null -> null
    }
    val active = block == null
    val buttonShape = RoundedCornerShape(6.dp)
    Box(
        Modifier
            .size(40.dp)
            .clickable(enabled = active, role = Role.Button, onClickLabel = label, onClick = onSend)
            .semantics {
                contentDescription = label
                if (reason != null) stateDescription = reason
            },
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier
                .size(28.dp)
                .background(if (active) colors.accentFill else colors.hover, buttonShape)
                .then(if (!active) Modifier.border(1.dp, colors.borderOuter, buttonShape) else Modifier),
            contentAlignment = Alignment.Center,
        ) {
            Image(
                painterResource(R.drawable.ic_arrow_up),
                null,
                Modifier.size(15.dp),
                colorFilter = ColorFilter.tint(if (active) colors.onAccent else colors.textTertiary),
            )
        }
    }
}

@Composable
private fun StopButton(enabled: Boolean, onStop: () -> Unit) {
    val colors = FactoryTheme.colors
    val label = stringResource(R.string.chat_stop)
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    Box(
        Modifier
            .size(40.dp)
            .clickable(interactionSource = interaction, indication = null, enabled = enabled, role = Role.Button, onClick = onStop)
            .semantics { contentDescription = label },
        contentAlignment = Alignment.Center,
    ) {
        Box(Modifier.size(28.dp).alpha(if (enabled) 1f else 0.5f).background(if (pressed) StopPressed else StopFill, RoundedCornerShape(6.dp)), contentAlignment = Alignment.Center) {
            Box(Modifier.size(9.dp).background(if (colors.isDark) Color(0xFFD8D4D2) else Color(0xFFF2F0F0), RoundedCornerShape(1.dp)))
        }
    }
}

@Composable
private fun VoiceButton(onText: (String) -> Unit) {
    val context = LocalContext.current
    val intent = remember {
        Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
    }
    val available = remember { intent.resolveActivity(context.packageManager) != null }
    if (!available) return
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        result.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()?.takeIf { it.isNotBlank() }?.let(onText)
    }
    val label = stringResource(R.string.voice_start)
    Box(
        Modifier
            .size(40.dp)
            .clickable(role = Role.Button, onClickLabel = label) {
                try {
                    launcher.launch(intent)
                } catch (_: ActivityNotFoundException) {
                }
            }
            .semantics { contentDescription = label },
        contentAlignment = Alignment.Center,
    ) {
        Image(painterResource(R.drawable.ic_mic), null, Modifier.size(16.dp), colorFilter = ColorFilter.tint(FactoryTheme.colors.textSecondary))
    }
}

internal fun Modifier.chipFrame(border: Color, fill: Color?, height: Dp) = drawBehind {
    val h = maxOf(height.toPx(), minOf(size.height - 4.dp.toPx(), 12.sp.toPx() + 10.dp.toPx()))
    val top = (size.height - h) / 2
    val radius = CornerRadius(4.dp.toPx())
    if (fill != null) drawRoundRect(fill, Offset(0f, top), Size(size.width, h), radius)
    val stroke = 1.dp.toPx()
    drawRoundRect(border, Offset(stroke / 2, top + stroke / 2), Size(size.width - stroke, h - stroke), radius, style = Stroke(stroke))
}

@Composable
internal fun Modifier.modeChipFrame(active: Boolean): Modifier {
    val colors = FactoryTheme.colors
    return if (active) chipFrame(colors.accentFill, colors.accentDim, 26.dp) else chipFrame(colors.borderInner, null, 26.dp)
}

@Composable
internal fun chipText() = FactoryTheme.type.caption.copy(fontSize = 12.sp, color = FactoryTheme.colors.textPrimary)

@Composable
internal fun Bars(active: Int, total: Int, muted: Boolean = false) {
    val colors = FactoryTheme.colors
    val on = if (muted) colors.borderStrong else colors.accentFill
    Row(horizontalArrangement = Arrangement.spacedBy(2.dp), verticalAlignment = Alignment.CenterVertically) {
        repeat(total) { Box(Modifier.size(6.dp, 11.dp).background(if (it < active) on else colors.borderInner, RoundedCornerShape(1.dp))) }
    }
}

@Composable
internal fun RowScope.LoadingChips() {
    val colors = FactoryTheme.colors
    val loading = stringResource(R.string.chat_settings_loading)
    @Composable
    fun chip(frameHeight: Dp, modifier: Modifier, label: Boolean) = Row(
        modifier
            .heightIn(min = 40.dp)
            .chipFrame(colors.borderInner, null, frameHeight)
            .semantics { contentDescription = loading }
            .padding(horizontal = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (label) Box(Modifier.weight(1f, fill = false).size(72.dp, 12.dp).background(colors.borderInner, RoundedCornerShape(2.dp)))
        Bars(3, 3, muted = true)
    }
    chip(28.dp, Modifier.weight(1f, fill = false), label = true)
    chip(26.dp, Modifier, label = false)
}

@Composable
private fun TextChip(text: String, active: Boolean, onClick: (() -> Unit)?) {
    Row(
        Modifier
            .heightIn(min = 40.dp)
            .modeChipFrame(active)
            .then(if (onClick != null) Modifier.clickable(role = Role.Button, onClick = onClick) else Modifier)
            .semantics { contentDescription = text }
            .padding(horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        BasicText(text, style = chipText(), maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
internal fun ModelChip(
    settings: SessionSettings,
    models: List<ModelInfo>,
    onOpen: () -> Unit,
    onCycleEffort: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    val colors = FactoryTheme.colors
    val model = models.firstOrNull { it.id == settings.modelId }
    val supported = model?.supportedReasoningEfforts.orEmpty()
    val meter = reasoningMeter(settings.reasoningEffort, supported)
    val showEffort = meter != null || (model == null && settings.reasoningEffort.isNotBlank())
    Row(modifier.heightIn(min = 40.dp).alpha(if (enabled) 1f else 0.5f), verticalAlignment = Alignment.CenterVertically) {
        val title = stringResource(R.string.model_title, modelLabel(settings.modelId, models))
        BasicText(
            chipModelLabel(settings.modelId, models),
            Modifier
                .weight(1f, fill = false)
                .widthIn(min = 32.dp)
                .heightIn(min = 40.dp)
                .clickable(enabled = enabled, role = Role.Button, onClick = onOpen)
                .semantics { contentDescription = title }
                .padding(start = 6.dp, end = if (showEffort) 4.dp else 6.dp)
                .wrapCenter(),
            style = chipText(),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (showEffort) {
            val shown = shownEffort(settings.reasoningEffort, supported)
            val fullEffort = effortLabel(shown)
            val compactEffort = chipEffortLabel(shown)
            val level = stringResource(R.string.reasoning_level, fullEffort)
            Box(
                Modifier
                    .heightIn(min = 40.dp)
                    .clickable(enabled = enabled && effortCycle(supported).size > 1, role = Role.Button, onClick = onCycleEffort)
                    .semantics { contentDescription = level }
                    .padding(start = 2.dp, end = 6.dp),
                contentAlignment = Alignment.Center,
            ) {
                BasicText(
                    compactEffort,
                    Modifier.clearAndSetSemantics {},
                    style = chipText().copy(color = colors.textTertiary),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
internal fun SettingsChips(
    settings: SessionSettings,
    models: List<ModelInfo>,
    onOpen: (ComposerPicker) -> Unit,
    onCycleEffort: () -> Unit,
    onCycleAutonomy: () -> Unit,
) {
    val colors = FactoryTheme.colors
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        itemVerticalAlignment = Alignment.CenterVertically,
    ) {
        ModelChip(settings, models, { onOpen(ComposerPicker.Model) }, onCycleEffort)
        settings.autonomyLevel?.let { level ->
            val tooltip = stringResource(R.string.autonomy_tooltip, autonomyLabel(level), autonomyDescription(level).orEmpty())
            Row(Modifier.heightIn(min = 40.dp).chipFrame(colors.borderInner, null, 26.dp), verticalAlignment = Alignment.CenterVertically) {
                BasicText(
                    stringResource(R.string.chat_autonomy),
                    Modifier
                        .weight(1f, fill = false)
                        .heightIn(min = 40.dp)
                        .clickable(role = Role.Button) { onOpen(ComposerPicker.Autonomy) }
                        .padding(start = 8.dp, end = 4.dp)
                        .wrapCenter(),
                    style = chipText(),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Box(
                    Modifier
                        .heightIn(min = 40.dp)
                        .clickable(role = Role.Button, onClick = onCycleAutonomy)
                        .semantics { contentDescription = tooltip }
                        .padding(start = 4.dp, end = 8.dp),
                    contentAlignment = Alignment.Center,
                ) { Bars(autonomyBars(level), 3) }
            }
        }
        if (isMission(settings)) {
            TextChip(stringResource(R.string.mode_mission), active = true, onClick = null)
        } else {
            val spec = isSpec(settings)
            TextChip(stringResource(if (spec) R.string.mode_spec else R.string.mode_normal), active = spec) { onOpen(ComposerPicker.Mode) }
        }
    }
}

private fun Modifier.wrapCenter() = this.then(Modifier.wrapContentHeight(Alignment.CenterVertically))

@Composable
internal fun effortLabel(effort: String) = when (effort) {
    "none" -> stringResource(R.string.effort_none)
    "off" -> stringResource(R.string.effort_off)
    "dynamic" -> stringResource(R.string.effort_dynamic)
    "minimal" -> stringResource(R.string.effort_minimal)
    "low" -> stringResource(R.string.effort_low)
    "medium" -> stringResource(R.string.effort_medium)
    "high" -> stringResource(R.string.effort_high)
    "xhigh" -> stringResource(R.string.effort_xhigh)
    "max" -> stringResource(R.string.effort_max)
    else -> effort
}

@Composable
internal fun autonomyLabel(level: String) = when (level) {
    "off" -> stringResource(R.string.autonomy_off)
    "low" -> stringResource(R.string.autonomy_low)
    "medium" -> stringResource(R.string.autonomy_medium)
    "high" -> stringResource(R.string.autonomy_high)
    else -> level
}

@Composable
internal fun autonomyDescription(level: String) = when (level) {
    "off" -> stringResource(R.string.autonomy_off_body)
    "low" -> stringResource(R.string.autonomy_low_body)
    "medium" -> stringResource(R.string.autonomy_medium_body)
    "high" -> stringResource(R.string.autonomy_high_body)
    else -> null
}

@Composable
private fun providerLabel(group: ProviderGroup) = stringResource(
    when (group) {
        ProviderGroup.Anthropic -> R.string.provider_anthropic
        ProviderGroup.OpenAI -> R.string.provider_openai
        ProviderGroup.Google -> R.string.provider_google
        ProviderGroup.XAI -> R.string.provider_xai
        ProviderGroup.DroidCore -> R.string.provider_factory
        ProviderGroup.Other -> R.string.provider_other
    },
)

internal fun pickerScrolls(picker: ComposerPicker?) = picker != ComposerPicker.Model

@Composable
internal fun ColumnScope.PickerContent(
    picker: ComposerPicker,
    settings: SessionSettings?,
    models: List<ModelInfo>,
    skills: List<SkillInfo>,
    mcpServers: List<SessionEvent.McpServer>,
    onModel: (ModelInfo) -> Unit,
    onAutonomy: (String) -> Unit,
    onMode: (String) -> Unit,
    onStartMission: (() -> Unit)? = null,
    legacyOverrides: List<String> = emptyList(),
    onKeepLegacy: (ModelInfo) -> Unit = onModel,
    onEffort: ((String) -> Unit)? = null,
) {
    when (picker) {
        ComposerPicker.Model -> ModelPicker(models, settings?.modelId, settings?.reasoningEffort, legacyOverrides, onModel, onKeepLegacy, onEffort)
        ComposerPicker.Autonomy -> AutonomyPicker(
            levels = autonomyLevels(settings?.availableAutonomyLevels.orEmpty()),
            selected = settings?.autonomyLevel,
            onPick = onAutonomy,
        )
        ComposerPicker.Mode -> ChoiceList(
            stringResource(R.string.mode_title),
            listOf(
                Choice(MODE_NORMAL, stringResource(R.string.mode_normal), stringResource(R.string.mode_normal_body)),
                Choice(MODE_SPEC, stringResource(R.string.mode_spec), stringResource(R.string.mode_spec_body)),
            ) + listOfNotNull(
                onStartMission?.let { Choice(MODE_MISSION, stringResource(R.string.mode_start_mission), stringResource(R.string.mode_mission_body)) },
            ),
            if (isSpec(settings)) MODE_SPEC else MODE_NORMAL,
        ) { mode -> if (mode == MODE_MISSION) onStartMission?.invoke() else onMode(mode) }
        ComposerPicker.Skills -> SkillList(skills)
        ComposerPicker.Mcp -> McpList(mcpServers)
    }
}

@Composable
private fun ColumnScope.ModelPicker(
    models: List<ModelInfo>,
    selected: String?,
    reasoningEffort: String?,
    legacyOverrides: List<String>,
    onPick: (ModelInfo) -> Unit,
    onKeepLegacy: (ModelInfo) -> Unit,
    onEffort: ((String) -> Unit)?,
) {
    val query = rememberTextFieldState()
    val groups = remember(models) { groupModels(models) }
    val selectedRow = remember { BringIntoViewRequester() }
    var legacyToggled by rememberSaveable { mutableStateOf<Boolean?>(null) }
    val legacyOpen = legacyToggled ?: groups.legacy.any { it.id == selected }
    var confirming by rememberSaveable { mutableStateOf<String?>(null) }
    LaunchedEffect(Unit) {
        withFrameNanos {}
        selectedRow.bringIntoView()
    }
    val legacy = confirming?.let { id -> groups.legacy.firstOrNull { it.id == id } }
    val replacement = confirming?.let { groups.replacements[it] }
    if (legacy != null && replacement != null) {
        BackHandler(enabled = !LocalSurfaceFocus.current.covered) { confirming = null }
        LegacyConfirmation(
            modelLabel(legacy.id, models),
            modelLabel(replacement.id, models),
            onKeep = { onKeepLegacy(legacy) },
            onSwitch = { onPick(replacement) },
            onCancel = { confirming = null },
        )
        return
    }
    SheetSearchField(query, stringResource(R.string.model_search), Modifier.padding(horizontal = 12.dp, vertical = 6.dp))
    fun pick(model: ModelInfo) {
        if (model.id in groups.replacements && model.id !in legacyOverrides) confirming = model.id else onPick(model)
    }

    @Composable
    fun row(model: ModelInfo) = ModelRow(model, model.id == selected, if (model.id == selected) Modifier.bringIntoViewRequester(selectedRow) else Modifier) { pick(model) }
    val text = query.text.toString()
    val listScroll = rememberScrollState()
    Box(Modifier.weight(1f, fill = false)) {
        Column(Modifier.fillMaxWidth().verticalScroll(listScroll), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            if (models.isEmpty()) Empty(stringResource(R.string.chat_models_empty))
            if (text.isNotBlank()) {
                val matches = groups.all.filter { matchesModel(text, it) }
                if (matches.isEmpty()) Empty(stringResource(R.string.model_no_match, text.trim()))
                matches.forEach { row(it) }
                Spacer(Modifier.height(8.dp))
            } else {
                if (groups.top.isNotEmpty()) {
                    SectionLabel(stringResource(R.string.model_section_recent), Modifier.padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 4.dp))
                    groups.top.forEach { row(it) }
                }
                if (groups.providers.isNotEmpty()) {
                    if (groups.top.isNotEmpty()) {
                        SectionLabel(stringResource(R.string.model_section_all), Modifier.padding(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 2.dp))
                    }
                    groups.providers.forEach { (group, inGroup) ->
                        GroupHeader(providerLabel(group))
                        inGroup.forEach { row(it) }
                    }
                }
                if (groups.custom.isNotEmpty()) {
                    GroupHeader(stringResource(R.string.model_custom))
                    groups.custom.forEach { row(it) }
                }
                if (groups.legacy.isNotEmpty()) {
                    GroupHeader(stringResource(R.string.model_legacy))
                    LegacyToggle(legacyOpen, groups.legacy.size) { legacyToggled = !legacyOpen }
                    if (legacyOpen) groups.legacy.forEach { row(it) }
                }
                Spacer(Modifier.height(8.dp))
            }
        }
        if (listScroll.canScrollBackward) {
            Box(Modifier.align(Alignment.TopCenter).fillMaxWidth().height(1.dp).background(FactoryTheme.colors.borderOuter))
        }
    }
    val currentModel = models.firstOrNull { it.id == selected }
    val efforts = currentModel?.let { effortCycle(it.supportedReasoningEfforts) }.orEmpty()
    if (onEffort != null && efforts.size > 1) {
        val currentEffort = shownEffort(reasoningEffort.orEmpty(), currentModel?.supportedReasoningEfforts.orEmpty())
        EffortBar(efforts, currentEffort, onEffort)
    }
}

@Composable
internal fun SheetSearchField(state: TextFieldState, placeholder: String, modifier: Modifier = Modifier) {
    val colors = FactoryTheme.colors
    val shape = RoundedCornerShape(8.dp)
    val style = FactoryTheme.type.ui.copy(color = colors.textPrimary)
    BasicTextField(
        state = state,
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = 40.dp)
            .background(colors.surface, shape)
            .border(1.dp, colors.borderInner, shape)
            .padding(horizontal = 12.dp, vertical = 9.dp),
        textStyle = style,
        lineLimits = TextFieldLineLimits.SingleLine,
        cursorBrush = SolidColor(colors.accentFill),
        decorator = { inner ->
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                Image(painterResource(R.drawable.ic_search), null, Modifier.size(15.dp), colorFilter = ColorFilter.tint(colors.textTertiary))
                Box(Modifier.weight(1f)) {
                    if (state.text.isEmpty()) BasicText(placeholder, style = style.copy(color = colors.textTertiary), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    inner()
                }
            }
        },
    )
}

internal const val EFFORT_TRACK_TAG = "effort_slider_track"

@Composable
internal fun chipEffortLabel(effort: String): String = when (effort.lowercase()) {
    "xhigh" -> "XHigh"
    "medium" -> "Med"
    else -> effortLabel(effort)
}

@Composable
private fun EffortBar(efforts: List<String>, current: String, onEffort: (String) -> Unit) {
    val colors = FactoryTheme.colors
    val index = efforts.indexOf(current).coerceAtLeast(0)
    val last = (efforts.size - 1).coerceAtLeast(1)
    val fraction = index.toFloat() / last
    val latestCurrent by rememberUpdatedState(current)
    val latestOnEffort by rememberUpdatedState(onEffort)
    fun pickAt(x: Float, width: Int, active: String): String {
        if (width <= 0 || efforts.isEmpty()) return active
        val next = ((x / width).coerceIn(0f, 1f) * last).roundToInt().coerceIn(0, efforts.lastIndex)
        val picked = efforts[next]
        if (picked != active) latestOnEffort(picked)
        return picked
    }
    Column(Modifier.fillMaxWidth()) {
        Box(Modifier.fillMaxWidth().height(1.dp).background(colors.borderOuter))
        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            val activeColor = colors.accentFill
            val trackColor = colors.borderStrong
            val thumbBorder = colors.borderInner
            Box(
                Modifier
                    .fillMaxWidth()
                    .height(24.dp)
                    .testTag(EFFORT_TRACK_TAG)
                    .pointerInput(efforts) {
                        detectTapGestures { offset -> pickAt(offset.x, size.width, latestCurrent) }
                    }
                    .pointerInput(efforts) {
                        var dragged = latestCurrent
                        detectHorizontalDragGestures(
                            onDragStart = { start ->
                                dragged = pickAt(start.x, size.width, latestCurrent)
                            },
                            onHorizontalDrag = { change, _ ->
                                change.consume()
                                dragged = pickAt(change.position.x, size.width, dragged)
                            },
                        )
                    }
                    .drawBehind {
                        val cy = size.height / 2f
                        val trackHeight = 4.dp.toPx()
                        val thumbRadius = 7.dp.toPx()
                        val startX = thumbRadius
                        val endX = (size.width - thumbRadius).coerceAtLeast(startX)
                        val thumbX = startX + (endX - startX) * fraction
                        drawRoundRect(
                            color = trackColor,
                            topLeft = Offset(startX, cy - trackHeight / 2f),
                            size = Size((endX - startX).coerceAtLeast(0f), trackHeight),
                            cornerRadius = CornerRadius(trackHeight / 2f),
                        )
                        drawRoundRect(
                            color = activeColor,
                            topLeft = Offset(startX, cy - trackHeight / 2f),
                            size = Size((thumbX - startX).coerceAtLeast(0f), trackHeight),
                            cornerRadius = CornerRadius(trackHeight / 2f),
                        )
                        drawCircle(color = Color.White, radius = thumbRadius, center = Offset(thumbX, cy))
                        drawCircle(color = thumbBorder, radius = thumbRadius, center = Offset(thumbX, cy), style = Stroke(1.dp.toPx()))
                    },
            )
            val effortTitle = stringResource(R.string.model_effort)
            val currentLabel = effortLabel(current)
            val next = efforts[(index + 1) % efforts.size]
            Row(
                Modifier
                    .fillMaxWidth()
                    .clickable(role = Role.Button, onClickLabel = effortTitle) { onEffort(next) }
                    .semantics { contentDescription = "$effortTitle: $currentLabel" },
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                BasicText(effortTitle, style = FactoryTheme.type.ui.copy(color = colors.textPrimary))
                BasicText(currentLabel, style = FactoryTheme.type.ui.copy(color = colors.textSecondary))
            }
        }
    }
}

@Composable
private fun ColumnScope.AutonomyPicker(levels: List<String>, selected: String?, onPick: (String) -> Unit) {
    val colors = FactoryTheme.colors
    val rowShape = RoundedCornerShape(8.dp)
    SectionLabel(stringResource(R.string.chat_autonomy), Modifier.padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 6.dp))
    levels.forEach { level ->
        val isSelected = level == selected
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 2.dp)
                .heightIn(min = 52.dp)
                .clip(rowShape)
                .background(if (isSelected) colors.selected else Color.Transparent, rowShape)
                .then(if (isSelected) Modifier.border(1.dp, colors.borderInner, rowShape) else Modifier)
                .clickable(role = Role.Button) { onPick(level) }
                .semantics { this.selected = isSelected }
                .padding(horizontal = 12.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Bars(autonomyBars(level), 3)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                BasicText(autonomyLabel(level), style = FactoryTheme.type.ui.copy(color = colors.textPrimary), maxLines = 1, overflow = TextOverflow.Ellipsis)
                autonomyDescription(level)?.let {
                    BasicText(it, style = FactoryTheme.type.caption.copy(color = colors.textTertiary), maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
            }
            Box(Modifier.width(16.dp)) {
                if (isSelected) Check()
            }
        }
    }
    Spacer(Modifier.height(10.dp))
}

@Composable
private fun LegacyToggle(open: Boolean, count: Int, onToggle: () -> Unit) = BasicText(
    if (open) stringResource(R.string.model_legacy_hide) else stringResource(R.string.model_legacy_show, count),
    Modifier
        .fillMaxWidth()
        .heightIn(min = 44.dp)
        .clickable(role = Role.Button, onClick = onToggle)
        .padding(horizontal = 16.dp)
        .wrapContentHeight(Alignment.CenterVertically),
    style = FactoryTheme.type.caption.copy(color = FactoryTheme.colors.textSecondary),
)

@Composable
private fun LegacyConfirmation(name: String, replacement: String, onKeep: () -> Unit, onSwitch: () -> Unit, onCancel: () -> Unit) {
    val colors = FactoryTheme.colors
    Column(Modifier.verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        BasicText(stringResource(R.string.model_legacy_title), style = FactoryTheme.type.title.copy(color = colors.textPrimary))
        BasicText(stringResource(R.string.model_legacy_body, name), style = FactoryTheme.type.ui.copy(color = colors.textSecondary))
        FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)) {
            FactoryButton(stringResource(R.string.cancel), onCancel, style = ButtonStyle.Text)
            FactoryButton(stringResource(R.string.model_legacy_keep), onKeep, style = ButtonStyle.Secondary)
            FactoryButton(stringResource(R.string.model_legacy_switch, replacement), onSwitch)
        }
    }
}

@Composable
private fun GroupHeader(text: String) = BasicText(
    text,
    Modifier.padding(start = 16.dp, end = 16.dp, top = 10.dp, bottom = 2.dp),
    style = FactoryTheme.type.caption.copy(fontSize = 12.sp, color = FactoryTheme.colors.textTertiary),
)

@Composable
private fun Empty(text: String) =
    BasicText(text, Modifier.padding(16.dp), style = FactoryTheme.type.caption.copy(color = FactoryTheme.colors.textTertiary))

@Composable
private fun ModelRow(model: ModelInfo, selected: Boolean, modifier: Modifier, onPick: () -> Unit) {
    val colors = FactoryTheme.colors
    val rowShape = RoundedCornerShape(8.dp)
    Row(
        modifier
            .fillMaxWidth()
            .padding(horizontal = 10.dp)
            .heightIn(min = 44.dp)
            .clip(rowShape)
            .background(if (selected) colors.selected else Color.Transparent, rowShape)
            .clickable(enabled = !selected, role = Role.Button, onClick = onPick)
            .semantics { this.selected = selected }
            .padding(horizontal = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
            BasicText(
                modelRowLabel(model),
                Modifier.weight(1f, fill = false),
                style = FactoryTheme.type.ui.copy(color = colors.textPrimary),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (model.isNew) NewBadge()
        }
        val trailing = if (isRouter(model)) stringResource(R.string.effort_dynamic) else multiplierText(model)
        // Tertiary measures under 3:1 on the light sheet.
        trailing?.let { BasicText(it, style = FactoryTheme.type.mono.copy(color = colors.textSecondary), maxLines = 1) }
        if (trailing == null && model.isCustom) CustomTag()
        Box(Modifier.width(16.dp)) {
            if (selected) Check()
        }
    }
}

@Composable
private fun NewBadge() {
    val accent = FactoryTheme.colors.accentFill
    val shape = FactoryTheme.shapes.control
    BasicText(
        stringResource(R.string.model_new),
        Modifier
            .background(accent.copy(alpha = 0.12f), shape)
            .border(1.dp, accent.copy(alpha = 0.3f), shape)
            .padding(horizontal = 4.dp, vertical = 1.dp),
        style = FactoryTheme.type.caption.copy(fontSize = 10.sp, color = FactoryTheme.colors.accentText),
        maxLines = 1,
    )
}

@Composable
private fun CustomTag() {
    val colors = FactoryTheme.colors
    val shape = FactoryTheme.shapes.control
    BasicText(
        stringResource(R.string.model_custom_tag),
        Modifier
            .border(1.dp, colors.borderInner, shape)
            .padding(horizontal = 4.dp, vertical = 1.dp),
        style = FactoryTheme.type.caption.copy(fontSize = 10.sp, color = colors.textSecondary),
        maxLines = 1,
    )
}

@Composable
private fun Check() = Image(
    painter = painterResource(R.drawable.ic_check),
    contentDescription = null,
    modifier = Modifier.size(16.dp),
    colorFilter = ColorFilter.tint(FactoryTheme.colors.accentFill),
)

internal data class Choice(val id: String, val label: String, val description: String?)

@Composable
internal fun ColumnScope.ChoiceList(title: String, options: List<Choice>, selected: String?, onPick: (String) -> Unit) {
    val colors = FactoryTheme.colors
    SectionLabel(title, Modifier.padding(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 6.dp))
    options.forEach { option ->
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .clickable(role = Role.Button) { onPick(option.id) }
                .padding(horizontal = 16.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                BasicText(option.label, style = FactoryTheme.type.ui.copy(color = colors.textPrimary))
                option.description?.let { BasicText(it, style = FactoryTheme.type.caption.copy(color = colors.textTertiary)) }
            }
            Box(Modifier.width(16.dp)) {
                if (option.id == selected) Check()
            }
        }
    }
    Spacer(Modifier.height(8.dp))
}

@Composable
private fun ColumnScope.SkillList(skills: List<SkillInfo>) {
    val colors = FactoryTheme.colors
    SectionLabel(stringResource(R.string.skills), Modifier.padding(start = 16.dp, end = 16.dp, top = 12.dp))
    BasicText(
        stringResource(R.string.skills_body),
        Modifier.padding(horizontal = 16.dp, vertical = 2.dp),
        style = FactoryTheme.type.caption.copy(color = colors.textTertiary),
    )
    if (skills.any { it.userInvocable == false }) {
        BasicText(
            stringResource(R.string.skills_model_only_body),
            Modifier.padding(horizontal = 16.dp, vertical = 2.dp),
            style = FactoryTheme.type.caption.copy(color = colors.textTertiary),
        )
    }
    if (skills.isEmpty()) Empty(stringResource(R.string.skills_empty))
    var open by rememberSaveable { mutableStateOf<String?>(null) }
    skills.forEach { skill ->
        val expanded = open == skill.name
        Column(
            Modifier
                .fillMaxWidth()
                .clickable(role = Role.Button) { open = if (expanded) null else skill.name }
                .semantics { selected = expanded }
                .padding(horizontal = 16.dp, vertical = 8.dp)
                .alpha(if (skill.enabled == false) 0.5f else 1f),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                BasicText(skill.name, style = FactoryTheme.type.mono.copy(color = colors.textPrimary))
                if (skill.userInvocable == false) {
                    BasicText(
                        stringResource(R.string.skills_model_only),
                        Modifier.border(1.dp, colors.borderInner, FactoryTheme.shapes.control).padding(horizontal = 6.dp),
                        style = FactoryTheme.type.label.copy(color = colors.textTertiary),
                    )
                }
            }
            skill.description?.value?.let {
                BasicText(
                    it,
                    style = FactoryTheme.type.caption.copy(color = colors.textSecondary),
                    maxLines = if (expanded) Int.MAX_VALUE else 3,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (expanded) SkillDetails(skill)
        }
    }
    Spacer(Modifier.height(8.dp))
}

@Composable
private fun SkillDetails(skill: SkillInfo) {
    val colors = FactoryTheme.colors
    val caption = FactoryTheme.type.caption
    BasicText(skillLocation(skill.location?.value), style = caption.copy(color = colors.textTertiary))
    skill.filePath?.value?.let { BasicText(it, style = FactoryTheme.type.mono.copy(fontSize = 12.sp, color = colors.textTertiary)) }
    Spacer(Modifier.height(4.dp))
    val content = skill.content?.value
    if (content != null) {
        Markdown(content, caption.copy(color = colors.textPrimary))
    } else {
        BasicText(stringResource(R.string.skills_no_details), style = caption.copy(color = colors.textTertiary))
    }
}

@Composable
private fun skillLocation(location: String?) = stringResource(
    when (location) {
        "project" -> R.string.skills_location_project
        "personal" -> R.string.skills_location_personal
        "builtin" -> R.string.skills_location_builtin
        "automation" -> R.string.skills_location_automation
        else -> R.string.skills_location_unknown
    },
)

@Composable
private fun ColumnScope.McpList(servers: List<SessionEvent.McpServer>) {
    val colors = FactoryTheme.colors
    SectionLabel(stringResource(R.string.mcp), Modifier.padding(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 4.dp))
    servers.forEach { server ->
        Row(
            Modifier.fillMaxWidth().heightIn(min = 40.dp).padding(horizontal = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val (label, dot) = when (server.status) {
                "connected" -> stringResource(R.string.mcp_connected) to colors.accentFill
                "connecting" -> stringResource(R.string.mcp_connecting) to colors.textTertiary
                "failed" -> stringResource(R.string.mcp_failed) to colors.errorText
                "disabled" -> stringResource(R.string.mcp_disabled) to colors.textTertiary
                else -> server.status to colors.textTertiary
            }
            Box(Modifier.size(6.dp).background(dot, CircleShape))
            BasicText(server.name, Modifier.weight(1f), style = FactoryTheme.type.mono.copy(color = colors.textPrimary), maxLines = 1, overflow = TextOverflow.Ellipsis)
            BasicText(label, style = FactoryTheme.type.caption.copy(color = colors.textTertiary))
        }
    }
    Spacer(Modifier.height(8.dp))
}
