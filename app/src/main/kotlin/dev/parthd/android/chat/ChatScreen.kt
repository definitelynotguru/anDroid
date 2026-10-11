package dev.parthd.android.chat

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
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
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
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
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.parthd.android.R
import dev.parthd.android.chat.changes.ChangesPane
import dev.parthd.android.chat.changes.ChangesState
import dev.parthd.android.chat.changes.GitAction
import dev.parthd.android.chat.changes.GitActionSheet
import dev.parthd.android.chat.changes.requestUrl
import dev.parthd.android.chat.diff.diffStat
import dev.parthd.android.ui.components.BottomSheet
import dev.parthd.android.ui.components.ButtonStyle
import dev.parthd.android.ui.components.FactoryButton
import dev.parthd.android.ui.components.SectionLabel
import dev.parthd.android.ui.components.Spinner
import dev.parthd.android.ui.theme.FactoryTheme
import kotlinx.coroutines.delay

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

    var tab by rememberSaveable { mutableStateOf(ChatTab.Chat) }
    val changes by controller.changes.state.collectAsStateWithLifecycle()
    var gitMenu by rememberSaveable { mutableStateOf(false) }
    val uriHandler = LocalUriHandler.current
    DisposableEffect(tab) {
        controller.showChanges(tab == ChatTab.Changes)
        onDispose { controller.showChanges(false) }
    }
    val onGitAction: (GitAction) -> Unit = { action ->
        if (action == GitAction.ViewPullRequest) {
            requestUrl(changes.diff)?.let(uriHandler::openUri)
        } else if (controller.runGitAction(action)) {
            tab = ChatTab.Chat
        }
    }

    Box(Modifier.fillMaxSize().background(colors.page)) {
        Column(Modifier.fillMaxSize().safeDrawingPadding()) {
            TopBar(headerTitle(state.title, fallbackTitle, state.items), state.workingState, onBack)
            StatusBanner(status, onRetry = controller::retry)
            Tabs(tab, changes, onSelect = { tab = it })
            if (tab == ChatTab.Changes) {
                ChangesPane(
                    state = changes,
                    working = state.working || status != ChatStatus.Ready,
                    onRefresh = { controller.changes.refresh() },
                    onCommit = controller.changes::commit,
                    onAction = onGitAction,
                    onOpenMenu = { gitMenu = true },
                    modifier = Modifier.weight(1f),
                )
                return@Column
            }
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
        GitActionSheet(
            visible = gitMenu && tab == ChatTab.Changes,
            state = changes,
            working = state.working || status != ChatStatus.Ready,
            onAction = onGitAction,
            onDismiss = { gitMenu = false },
        )
    }
}

internal enum class ChatTab { Chat, Changes }

/** Chat and Changes, with the uncommitted totals beside Changes once known. */
@Composable
internal fun Tabs(selected: ChatTab, changes: ChangesState, onSelect: (ChatTab) -> Unit) {
    val colors = FactoryTheme.colors
    val diff = changes.diff
    Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp)) {
        ChatTab.entries.forEach { tab ->
            val active = tab == selected
            // Intrinsic width, so the indicator's fillMaxWidth spans this tab rather than the whole row.
            Column(
                Modifier
                    .width(IntrinsicSize.Max)
                    .heightIn(min = 40.dp)
                    .clickable(role = Role.Tab) { onSelect(tab) }
                    .padding(horizontal = 8.dp),
                verticalArrangement = Arrangement.Bottom,
            ) {
                Row(
                    Modifier.padding(vertical = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    BasicText(
                        stringResource(if (tab == ChatTab.Chat) R.string.chat_tab_chat else R.string.chat_tab_changes),
                        style = FactoryTheme.type.ui.copy(color = if (active) colors.textPrimary else colors.textSecondary),
                    )
                    if (tab == ChatTab.Changes && diff != null && diff.unstagedFiles.isNotEmpty()) {
                        BasicText(diffStat(diff.unstagedTotalAdditions, diff.unstagedTotalDeletions), style = FactoryTheme.type.mono)
                    }
                }
                Box(Modifier.align(Alignment.CenterHorizontally).fillMaxWidth().height(2.dp).background(if (active) colors.accentFill else colors.page))
            }
        }
    }
    Box(Modifier.fillMaxWidth().height(1.dp).background(colors.borderInner))
}

internal const val TRANSCRIPT_TAG = "transcript"

private const val SLOW_LOAD_MILLIS = 8_000L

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

/** Placeholders the daemon and the session list use before a session has a real title. */
private val PLACEHOLDER_TITLES = setOf("new session", "untitled")

/**
 * The session's own title once it is real, else the session list's, else the first line of the
 * first user message, so a new session's header does not wait for a reload. Null shows the
 * pending title.
 */
internal fun headerTitle(sessionTitle: String?, listTitle: String?, items: List<TranscriptItem>): String? {
    val firstMessage = items.firstNotNullOfOrNull { it as? TranscriptItem.UserMessage }?.text?.lineSequence()?.firstOrNull { it.isNotBlank() }
    return sequenceOf(sessionTitle, listTitle, firstMessage)
        .mapNotNull { it?.trim() }
        .firstOrNull { it.isNotEmpty() && it.lowercase() !in PLACEHOLDER_TITLES }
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
internal fun StatusBanner(status: ChatStatus, onRetry: () -> Unit) {
    val colors = FactoryTheme.colors
    when (status) {
        ChatStatus.Ready -> {}
        ChatStatus.Connecting, ChatStatus.Loading -> Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // Unkeyed so a reconnect mid-load keeps the timer; it resets when the banner leaves this branch.
            var slow by remember { mutableStateOf(false) }
            LaunchedEffect(Unit) {
                delay(SLOW_LOAD_MILLIS)
                slow = true
            }
            Spinner()
            BasicText(
                stringResource(
                    when {
                        status == ChatStatus.Connecting -> R.string.chat_connecting
                        slow -> R.string.chat_loading_slow
                        else -> R.string.chat_loading
                    },
                ),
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
internal fun Transcript(items: List<TranscriptItem>, showWorking: Boolean, workingState: String) {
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
    // A message the user just sent brings them back down, even from scrollback.
    LaunchedEffect(newest?.key) {
        if (newest is TranscriptItem.UserMessage && newest.pending) {
            follow = true
            list.scrollToItem(0)
        }
    }
    // Reversed so a long list opens at the newest row; Top keeps a short one at the top of the pane.
    LazyColumn(
        state = list,
        modifier = Modifier.fillMaxSize().widthIn(max = ColumnWidth).testTag(TRANSCRIPT_TAG),
        reverseLayout = true,
        verticalArrangement = Arrangement.spacedBy(6.dp, Alignment.Top),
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

internal fun formatDuration(ms: Long): String {
    val seconds = (ms + 500) / 1000
    return when {
        seconds < 1 -> "1s"
        seconds < 60 -> "${seconds}s"
        else -> "${seconds / 60}m ${seconds % 60}s"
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
