package dev.parthd.android.chat

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.parthd.android.R
import dev.parthd.android.ui.components.BottomSheet
import dev.parthd.android.ui.components.ButtonStyle
import dev.parthd.android.ui.components.FactoryButton
import dev.parthd.android.ui.components.SectionLabel
import dev.parthd.android.ui.components.Spinner
import dev.parthd.android.ui.theme.FactoryTheme

/** The chat column caps at desktop's width. */
private val ColumnWidth = 768.dp

private enum class Picker { Model, Autonomy }

@Composable
fun ChatScreen(controller: ChatController, fallbackTitle: String?, onBack: () -> Unit) {
    val colors = FactoryTheme.colors
    val state by controller.state.collectAsStateWithLifecycle()
    val status by controller.status.collectAsStateWithLifecycle()
    val models by controller.models.collectAsStateWithLifecycle()
    var picker by rememberSaveable { mutableStateOf<Picker?>(null) }
    val draft = rememberTextFieldState()

    Box(Modifier.fillMaxSize().background(colors.page)) {
        Column(Modifier.fillMaxSize().safeDrawingPadding()) {
            TopBar(state.title ?: fallbackTitle, state.workingState, onBack)
            StatusBanner(status, onRetry = controller::retry)
            Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.TopCenter) {
                val transcript = state.transcript
                // state trails status by a dispatch; settings arrive with load_session, so they mark it loaded.
                if (transcript.isEmpty() && status == ChatStatus.Ready && state.settings != null && !state.working) {
                    BasicText(
                        stringResource(R.string.chat_empty),
                        Modifier.align(Alignment.Center),
                        style = FactoryTheme.type.ui.copy(color = colors.textSecondary),
                    )
                } else {
                    Transcript(transcript, state.working && transcript.lastOrNull().isQuiet(), state.workingState)
                }
            }
            Column(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp).widthIn(max = ColumnWidth).align(Alignment.CenterHorizontally),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                state.pendingPermissions.firstOrNull()?.let { request ->
                    PermissionCard(request, onAnswer = { controller.answer(request.requestId, it) })
                }
                if (state.pendingPermissions.isEmpty()) {
                    state.pendingQuestions.firstOrNull()?.let { request ->
                        AskUserCard(request, onAnswer = { controller.answer(request.requestId, it) })
                    }
                }
                if (state.queued.isNotEmpty()) QueuedStrip(state.queued)
                Composer(
                    draft = draft,
                    ready = status == ChatStatus.Ready,
                    working = state.working,
                    placeholder = stringResource(if (state.items.isEmpty()) R.string.chat_placeholder_new else R.string.chat_placeholder),
                    onSend = { if (controller.send(draft.text.toString())) draft.clearText() },
                    onStop = controller::stop,
                )
                Row(
                    modifier = Modifier.fillMaxWidth().padding(bottom = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    val settings = state.settings
                    if (settings != null) {
                        val model = models.firstOrNull { it.id == settings.modelId }
                        Chip(model?.shortDisplayName ?: model?.displayName ?: settings.modelId) { picker = Picker.Model }
                        settings.autonomyLevel?.let { level -> Chip(autonomyLabel(level)) { picker = Picker.Autonomy } }
                    }
                }
            }
        }
        val settings = state.settings
        ChoiceSheet(
            visible = picker != null && settings != null,
            title = stringResource(if (picker == Picker.Autonomy) R.string.chat_autonomy else R.string.chat_model),
            options = when (picker) {
                Picker.Model -> models.map { Choice(it.id, it.displayName, null) }
                Picker.Autonomy -> settings?.availableAutonomyLevels.orEmpty().ifEmpty { AUTONOMY_LEVELS }
                    .map { Choice(it, autonomyLabel(it), autonomyDescription(it)) }
                null -> emptyList()
            },
            selected = if (picker == Picker.Autonomy) settings?.autonomyLevel else settings?.modelId,
            empty = stringResource(R.string.chat_models_empty),
            onPick = { id ->
                when (picker) {
                    Picker.Model -> models.firstOrNull { it.id == id }?.let(controller::setModel)
                    Picker.Autonomy -> controller.setAutonomy(id)
                    null -> {}
                }
                picker = null
            },
            onDismiss = { picker = null },
        )
    }
}

private val AUTONOMY_LEVELS = listOf("off", "low", "medium", "high")

/** True when nothing on screen shows the turn is alive, so a working row is needed. */
private fun TranscriptItem?.isQuiet(): Boolean = when (this) {
    is TranscriptItem.AssistantText -> !streaming
    is TranscriptItem.Thinking -> !streaming
    is TranscriptItem.ToolRun -> status != ToolStatus.Running && status != ToolStatus.Pending
    is TranscriptItem.ExploredGroup -> !running
    else -> true
}

@Composable
private fun autonomyLabel(level: String) = when (level) {
    "off" -> stringResource(R.string.autonomy_off)
    "low" -> stringResource(R.string.autonomy_low)
    "medium" -> stringResource(R.string.autonomy_medium)
    "high" -> stringResource(R.string.autonomy_high)
    else -> level
}

@Composable
private fun autonomyDescription(level: String) = when (level) {
    "off" -> stringResource(R.string.autonomy_off_body)
    "low" -> stringResource(R.string.autonomy_low_body)
    "medium" -> stringResource(R.string.autonomy_medium_body)
    "high" -> stringResource(R.string.autonomy_high_body)
    else -> null
}

@Composable
private fun workingLabel(state: String): String? = when (state) {
    "thinking" -> stringResource(R.string.chat_state_thinking)
    "streaming_assistant_message" -> stringResource(R.string.chat_state_streaming)
    "executing_tool" -> stringResource(R.string.chat_state_executing)
    "waiting_for_tool_confirmation" -> stringResource(R.string.session_status_waiting)
    "compacting_conversation" -> stringResource(R.string.chat_state_compacting)
    SessionState.IDLE -> null
    else -> stringResource(R.string.session_status_working)
}

@Composable
private fun TopBar(title: String?, workingState: String, onBack: () -> Unit) {
    val colors = FactoryTheme.colors
    Row(
        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(end = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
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
            text = title ?: stringResource(R.string.chat_title_pending),
            modifier = Modifier.weight(1f),
            style = FactoryTheme.type.title.copy(color = if (title == null) colors.textTertiary else colors.textPrimary),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        workingLabel(workingState)?.let { label ->
            Row(Modifier.padding(start = 8.dp), horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
                Spinner()
                BasicText(label, style = FactoryTheme.type.caption.copy(color = colors.textSecondary))
            }
        }
    }
}

@Composable
private fun StatusBanner(status: ChatStatus, onRetry: () -> Unit) {
    val colors = FactoryTheme.colors
    when (status) {
        ChatStatus.Ready -> {}
        ChatStatus.Connecting, ChatStatus.Loading -> Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Spinner()
            BasicText(
                stringResource(if (status == ChatStatus.Loading) R.string.chat_loading else R.string.chat_connecting),
                style = FactoryTheme.type.caption.copy(color = colors.textTertiary),
            )
        }
        is ChatStatus.Failed -> Row(
            modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            BasicText(
                stringResource(R.string.chat_load_failed, status.message),
                Modifier.weight(1f),
                style = FactoryTheme.type.caption.copy(color = colors.errorText),
            )
            FactoryButton(stringResource(R.string.retry), onRetry, style = ButtonStyle.Text)
        }
    }
}

@Composable
private fun Transcript(items: List<TranscriptItem>, showWorking: Boolean, workingState: String) {
    val list = rememberLazyListState()
    // Follows new output while the newest row is in view; scrolling up leaves the reader where they are.
    var follow by remember { mutableStateOf(true) }
    LaunchedEffect(list) {
        snapshotFlow { Triple(list.isScrollInProgress, list.firstVisibleItemIndex, list.firstVisibleItemScrollOffset) }
            .collect { (scrolling, index, offset) -> if (scrolling) follow = index == 0 && offset < 48 }
    }
    val newest = items.lastOrNull()
    LaunchedEffect(items.size, newest?.key, showWorking) {
        if (follow && list.firstVisibleItemIndex != 0) list.scrollToItem(0)
    }
    // Reversed so the list starts at the newest row, at the bottom.
    LazyColumn(
        state = list,
        modifier = Modifier.fillMaxSize().widthIn(max = ColumnWidth),
        reverseLayout = true,
        verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.Bottom),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
    ) {
        if (showWorking) {
            item(key = "working") {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Spinner()
                    BasicText(
                        workingLabel(workingState) ?: "",
                        style = FactoryTheme.type.mono.copy(color = FactoryTheme.colors.textTertiary),
                    )
                }
            }
        }
        items(items.asReversed(), key = { it.key }) { TranscriptRow(it) }
    }
}

@Composable
private fun TranscriptRow(item: TranscriptItem) {
    val colors = FactoryTheme.colors
    when (item) {
        is TranscriptItem.UserMessage -> Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterEnd) {
            Markdown(
                text = item.text,
                style = FactoryTheme.type.body.copy(color = colors.textPrimary),
                modifier = Modifier
                    .padding(start = 48.dp)
                    .alpha(if (item.pending) 0.6f else 1f)
                    .background(colors.selected, FactoryTheme.shapes.surface)
                    .border(1.dp, colors.borderInner, FactoryTheme.shapes.surface)
                    .padding(horizontal = 12.dp, vertical = 8.dp),
            )
        }
        is TranscriptItem.AssistantText -> Markdown(item.text, FactoryTheme.type.body.copy(color = colors.textPrimary))
        is TranscriptItem.Thinking -> {
            val label = when {
                item.streaming -> stringResource(R.string.chat_thinking)
                item.durationMs != null -> stringResource(R.string.chat_thought_for, formatDuration(item.durationMs))
                else -> stringResource(R.string.chat_thought)
            }
            Expandable(label, null, running = item.streaming) {
                BasicText(item.text.trim(), style = FactoryTheme.type.caption.copy(color = colors.textSecondary))
            }
        }
        is TranscriptItem.ToolRun -> ToolRow(item)
        is TranscriptItem.ExploredGroup -> Expandable(
            title = if (item.allReads) {
                pluralStringResource(R.plurals.chat_explored_files, item.count, item.count)
            } else {
                pluralStringResource(R.plurals.chat_explored_searches, item.count, item.count)
            },
            header = null,
            running = item.running,
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) { item.runs.forEach { ToolRow(it) } }
        }
        is TranscriptItem.Interrupted -> BasicText(
            stringResource(R.string.chat_interrupted),
            style = FactoryTheme.type.mono.copy(color = colors.textTertiary),
        )
        is TranscriptItem.Error -> BasicText(item.message, style = FactoryTheme.type.caption.copy(color = colors.errorText))
    }
}

internal fun formatDuration(ms: Long): String {
    val seconds = (ms + 500) / 1000
    return when {
        seconds < 1 -> "1s"
        seconds < 60 -> "${seconds}s"
        else -> "${seconds / 60}m ${seconds % 60}s"
    }
}

@Composable
private fun ToolRow(run: TranscriptItem.ToolRun) {
    val colors = FactoryTheme.colors
    val running = run.status == ToolStatus.Running || run.status == ToolStatus.Pending
    Expandable(run.title, run.header.ifEmpty { null }, running, status = run.status) {
        val text = when {
            run.status == ToolStatus.Cancelled -> stringResource(R.string.chat_tool_cancelled)
            run.result.isNullOrBlank() -> stringResource(if (running) R.string.chat_tool_running else R.string.chat_tool_no_output)
            else -> run.result.trimEnd()
        }
        BasicText(
            text = text,
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 300.dp)
                .background(colors.surface, FactoryTheme.shapes.surface)
                .border(1.dp, colors.borderInner, FactoryTheme.shapes.surface)
                .verticalScroll(rememberScrollState())
                .padding(8.dp),
            style = FactoryTheme.type.mono.copy(color = if (run.status == ToolStatus.Error) colors.errorText else colors.textSecondary),
        )
    }
}

/** Desktop's 34dp tool row: chevron, verb in secondary, arguments in tertiary, status at the end. */
@Composable
private fun Expandable(
    title: String,
    header: String?,
    running: Boolean,
    status: ToolStatus? = null,
    content: @Composable () -> Unit,
) {
    val colors = FactoryTheme.colors
    var open by rememberSaveable { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 34.dp)
                .clickable(role = Role.Button) { open = !open },
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Image(
                painter = painterResource(R.drawable.ic_chevron_right),
                contentDescription = null,
                modifier = Modifier.size(12.dp).rotate(if (open) 90f else 0f),
                colorFilter = ColorFilter.tint(colors.textTertiary),
            )
            BasicText(title, style = FactoryTheme.type.mono.copy(color = colors.textSecondary), maxLines = 1)
            BasicText(
                header.orEmpty(),
                modifier = Modifier.weight(1f),
                style = FactoryTheme.type.mono.copy(color = colors.textTertiary),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            when {
                running -> Spinner()
                status == ToolStatus.Error -> BasicText("!", style = FactoryTheme.type.mono.copy(color = colors.errorText))
                status == ToolStatus.Done -> Image(
                    painter = painterResource(R.drawable.ic_check),
                    contentDescription = null,
                    modifier = Modifier.size(12.dp),
                    colorFilter = ColorFilter.tint(colors.successText),
                )
                else -> {}
            }
        }
        if (open) {
            Box(Modifier.padding(start = 18.dp, top = 2.dp, bottom = 4.dp)) { content() }
        }
    }
}

@Composable
private fun QueuedStrip(queued: List<QueuedMessage>) {
    val colors = FactoryTheme.colors
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(colors.surface, FactoryTheme.shapes.surface)
            .border(1.dp, colors.borderOuter, FactoryTheme.shapes.surface)
            .padding(horizontal = 10.dp, vertical = 6.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        SectionLabel(stringResource(R.string.chat_queued))
        queued.forEach {
            BasicText(
                it.text,
                style = FactoryTheme.type.caption.copy(color = colors.textSecondary),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun Composer(draft: TextFieldState, ready: Boolean, working: Boolean, placeholder: String, onSend: () -> Unit, onStop: () -> Unit) {
    val colors = FactoryTheme.colors
    val shape = FactoryTheme.shapes.surface
    val hasText = draft.text.isNotBlank()
    val canSend = ready && hasText
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(colors.surface, shape)
            .border(1.dp, colors.borderInner, shape)
            .padding(start = 12.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
        verticalAlignment = Alignment.Bottom,
    ) {
        val style = FactoryTheme.type.body.copy(color = colors.textPrimary)
        BasicTextField(
            state = draft,
            modifier = Modifier.weight(1f).padding(vertical = 8.dp),
            textStyle = style,
            lineLimits = TextFieldLineLimits.MultiLine(maxHeightInLines = 6),
            cursorBrush = SolidColor(colors.accentFill),
            decorator = { inner ->
                Box {
                    if (draft.text.isEmpty()) BasicText(placeholder, style = style.copy(color = colors.textTertiary))
                    inner()
                }
            },
        )
        if (working) {
            val stop = stringResource(R.string.chat_stop)
            Box(
                modifier = Modifier
                    .size(48.dp)
                    .semantics { contentDescription = stop }
                    .clickable(role = Role.Button, onClick = onStop),
                contentAlignment = Alignment.Center,
            ) {
                Box(Modifier.size(32.dp).background(colors.borderStrong, FactoryTheme.shapes.control), contentAlignment = Alignment.Center) {
                    Box(Modifier.size(10.dp).background(colors.textPrimary, RoundedCornerShape(1.dp)))
                }
            }
        }
        if (!working || hasText) {
            val send = stringResource(R.string.chat_send)
            Box(
                modifier = Modifier
                    .size(48.dp)
                    .semantics { contentDescription = send }
                    .clickable(enabled = canSend, role = Role.Button, onClick = onSend),
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    Modifier.size(32.dp).alpha(if (canSend) 1f else 0.4f).background(colors.accentFill, FactoryTheme.shapes.control),
                    contentAlignment = Alignment.Center,
                ) {
                    Image(
                        painter = painterResource(R.drawable.ic_chevron_up),
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                        colorFilter = ColorFilter.tint(colors.onAccent),
                    )
                }
            }
        }
    }
}

@Composable
private fun Chip(text: String, onClick: () -> Unit) {
    val colors = FactoryTheme.colors
    Box(Modifier.heightIn(min = 40.dp).clickable(role = Role.Button, onClick = onClick), contentAlignment = Alignment.Center) {
        BasicText(
            text = text,
            modifier = Modifier
                .border(1.dp, colors.borderInner, FactoryTheme.shapes.control)
                .padding(horizontal = 8.dp, vertical = 4.dp),
            style = FactoryTheme.type.caption.copy(color = colors.textSecondary),
            maxLines = 1,
        )
    }
}

private data class Choice(val id: String, val label: String, val description: String?)

@Composable
private fun ChoiceSheet(
    visible: Boolean,
    title: String,
    options: List<Choice>,
    selected: String?,
    empty: String,
    onPick: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = FactoryTheme.colors
    BottomSheet(visible, onDismiss) {
        Column(Modifier.padding(vertical = 12.dp)) {
            SectionLabel(title, Modifier.padding(horizontal = 16.dp, vertical = 6.dp))
            if (options.isEmpty()) {
                BasicText(empty, Modifier.padding(16.dp), style = FactoryTheme.type.caption.copy(color = colors.textTertiary))
            }
            options.forEach { option ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .clickable(role = Role.Button) { onPick(option.id) }
                        .padding(horizontal = 16.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        BasicText(option.label, style = FactoryTheme.type.ui.copy(color = colors.textPrimary))
                        option.description?.let { BasicText(it, style = FactoryTheme.type.caption.copy(color = colors.textTertiary)) }
                    }
                    if (option.id == selected) {
                        Spacer(Modifier.width(8.dp))
                        Image(
                            painter = painterResource(R.drawable.ic_check),
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                            colorFilter = ColorFilter.tint(colors.accentFill),
                        )
                    }
                }
            }
        }
    }
}
