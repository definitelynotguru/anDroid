package dev.parthd.android.chat

import android.content.ClipData
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.foundation.text.input.setTextAndSelectAll
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.movableContentOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.parthd.android.FoldPosture
import dev.parthd.android.LocalFoldPosture
import dev.parthd.android.LocalLeaveHost
import dev.parthd.android.LocalPanelOpen
import dev.parthd.android.LocalSidebarToggle
import dev.parthd.android.PaneBorder
import dev.parthd.android.PanelPlacement
import dev.parthd.android.R
import dev.parthd.android.RequestKey
import dev.parthd.android.Scrim
import dev.parthd.android.SidebarToggle
import dev.parthd.android.chat.changes.ChangesPane
import dev.parthd.android.chat.changes.DiffScope
import dev.parthd.android.chat.changes.GitAction
import dev.parthd.android.chat.changes.GitActionSheet
import dev.parthd.android.chat.changes.requestUrl
import dev.parthd.android.chat.files.FilesPane
import dev.parthd.android.chat.files.GitMarks
import dev.parthd.android.chat.files.LeaveWithEditSheet
import dev.parthd.android.chat.terminal.TerminalPane
import dev.parthd.android.currentWindowClass
import dev.parthd.android.missions.lastSegment
import dev.parthd.android.ui.components.BottomSheet
import dev.parthd.android.ui.components.ButtonStyle
import dev.parthd.android.ui.components.FactoryButton
import dev.parthd.android.ui.components.LocalAnimate
import dev.parthd.android.ui.components.LocalSurfaceFocus
import dev.parthd.android.ui.components.Spinner
import dev.parthd.android.ui.components.SurfaceFocus
import dev.parthd.android.ui.components.blockHorizontalSwipe
import dev.parthd.android.ui.theme.FactoryTheme
import dev.parthd.protocol.AskUserAnswer
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlin.math.abs

private val ColumnWidth = 768.dp
private val TranscriptVerticalPadding = 14.dp
private val MinSuggestionMenuHeight = 104.dp
private val MinSuggestionRowHeight = 56.dp
internal const val JUMP_TO_LATEST_TAG = "chat_jump_to_latest"

/** [embedded] leaves out the top bar and the tabs, for a screen that brings its own. */
@OptIn(ExperimentalCoroutinesApi::class)
@Composable
fun ChatScreen(
    controller: ChatController,
    fallbackTitle: String?,
    onBack: () -> Unit,
    embedded: Boolean = false,
    onStartMission: (() -> Unit)? = null,
    onOpenSession: ((Forked) -> Unit)? = null,
    machineName: String? = null,
    /** Called once the daemon archived the session from the menu. Closing the screen is the default. */
    onArchived: () -> Unit = onBack,
    /** Opens the session a spec approved in a new chat made. Without it, the spec bar offers no new chat. */
    onSpecHandoff: ((SpecHandoff) -> Unit)? = null,
    /** Opens the session a rewind made. Without it, a user message offers no rewind. */
    onRewound: ((Rewound) -> Unit)? = null,
    /** What the session lists say of a rewind here. A rewind already running still lands through [onRewound] when this turns Off. */
    rewindGate: RewindGate = RewindGate.On,
    /** When embedded in a host that owns the Changes tab (such as MissionScreen), routes Session Details' Changes row there. */
    onOpenChanges: (() -> Unit)? = null,
    /** Reconnects the machine's daemon connection when the offline banner offers "Retry now". */
    onReconnect: (() -> Unit)? = null,
    /** Opens Connection settings from the unreachable-computer card; falls back to Session Details when null. */
    onOpenSettings: (() -> Unit)? = null,
) {
    key(controller.machineId, controller.sessionId) {
        ChatScreenBody(
            controller = controller,
            fallbackTitle = fallbackTitle,
            onBack = onBack,
            embedded = embedded,
            onStartMission = onStartMission,
            onOpenSession = onOpenSession,
            machineName = machineName,
            onArchived = onArchived,
            onSpecHandoff = onSpecHandoff,
            onRewound = onRewound,
            rewindGate = rewindGate,
            onOpenChanges = onOpenChanges,
            onReconnect = onReconnect,
            onOpenSettings = onOpenSettings,
        )
    }
}

internal sealed interface ChatSheet {
    data object Settings : ChatSheet
    data object ComposerMenu : ChatSheet
    data class Picker(val picker: ComposerPicker) : ChatSheet
    data object Context : ChatSheet
    data class Session(val sheet: SessionSheet) : ChatSheet
    data class Rewind(val messageKey: String) : ChatSheet
    data object GitActions : ChatSheet
    data object OpenPanel : ChatSheet
    data object Plan : ChatSheet
    data class ExitQuestion(val requestId: String) : ChatSheet

    companion object {
        val Saver = Saver<ChatSheet?, ArrayList<String>>(
            save = { sheet ->
                when (sheet) {
                    null -> arrayListOf()
                    Settings -> arrayListOf(SETTINGS)
                    ComposerMenu -> arrayListOf(COMPOSER_MENU)
                    is Picker -> arrayListOf(PICKER, sheet.picker.name)
                    Context -> arrayListOf(CONTEXT)
                    is Session -> arrayListOf(SESSION, sheet.sheet.name)
                    is Rewind -> arrayListOf(REWIND, sheet.messageKey)
                    GitActions -> arrayListOf(GIT_ACTIONS)
                    OpenPanel -> arrayListOf(OPEN_PANEL)
                    Plan -> arrayListOf(PLAN)
                    is ExitQuestion -> arrayListOf(EXIT_QUESTION, sheet.requestId)
                }
            },
            restore = { saved ->
                when (saved.firstOrNull()) {
                    SETTINGS -> Settings
                    COMPOSER_MENU -> ComposerMenu
                    PICKER -> saved.getOrNull(1)?.let { runCatching { Picker(ComposerPicker.valueOf(it)) }.getOrNull() }
                    CONTEXT -> Context
                    SESSION -> saved.getOrNull(1)?.let { runCatching { Session(SessionSheet.valueOf(it)) }.getOrNull() }
                    REWIND -> saved.getOrNull(1)?.let(::Rewind)
                    GIT_ACTIONS -> GitActions
                    OPEN_PANEL -> OpenPanel
                    PLAN -> Plan
                    EXIT_QUESTION -> saved.getOrNull(1)?.let(::ExitQuestion)
                    else -> null
                }
            },
        )

        private const val SETTINGS = "settings"
        private const val COMPOSER_MENU = "composer menu"
        private const val PICKER = "picker"
        private const val CONTEXT = "context"
        private const val SESSION = "session"
        private const val REWIND = "rewind"
        private const val GIT_ACTIONS = "git actions"
        private const val OPEN_PANEL = "open panel"
        private const val PLAN = "plan"
        private const val EXIT_QUESTION = "exit question"
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
@Composable
private fun ChatScreenBody(
    controller: ChatController,
    fallbackTitle: String?,
    onBack: () -> Unit,
    embedded: Boolean,
    onStartMission: (() -> Unit)?,
    onOpenSession: ((Forked) -> Unit)?,
    machineName: String?,
    onArchived: () -> Unit,
    onSpecHandoff: ((SpecHandoff) -> Unit)?,
    onRewound: ((Rewound) -> Unit)?,
    rewindGate: RewindGate,
    onOpenChanges: (() -> Unit)?,
    onReconnect: (() -> Unit)?,
    onOpenSettings: (() -> Unit)?,
) {
    val colors = FactoryTheme.colors
    val context = LocalContext.current
    val activity = LocalActivity.current
    val panel = rememberSaveable(saver = PanelState.Saver) { PanelState() }
    val taskId = (activity?.taskId ?: 0).coerceAtLeast(0)
    val files = remember(controller, taskId) { controller.filesFor(taskId) }
    if (!embedded) RememberSessionPanelSpill(controller, files, taskId)
    val leaveHost = LocalLeaveHost.current
    if (!embedded && leaveHost != null) {
        DisposableEffect(leaveHost, files) {
            val unregister = leaveHost.register { files.requestLeave(SessionExit.Leave) }
            onDispose(unregister)
        }
        LaunchedEffect(leaveHost, files, leaveHost.hasPending) {
            if (leaveHost.hasPending && files.state.value.leave == null && files.requestLeave(SessionExit.Leave)) {
                leaveHost.cancel()
            }
        }
    }
    var activeSheet by rememberSaveable(stateSaver = ChatSheet.Saver) { mutableStateOf<ChatSheet?>(null) }
    val fileLeaving by remember(files) { files.state.map { it.leave?.go == false }.distinctUntilChanged() }
        .collectAsStateWithLifecycle(false)
    val asking = !embedded && fileLeaving
    val shownSheet = if (asking) null else activeSheet
    val window = currentWindowClass()
    val tabletop = (LocalFoldPosture.current as? FoldPosture.Tabletop)?.takeIf { !embedded }
    val openTab = panel.shown
    val placement = window.panel
    val beside = tabletop == null && openTab != null && placement == PanelPlacement.Beside
    val occluded = tabletop == null && openTab != null && placement == PanelPlacement.Page
    val occludedState = remember { mutableStateOf(occluded) }
    SideEffect { occludedState.value = occluded }
    val initial = remember(controller) { currentSnapshot(controller.state) }
    val state by remember(controller) {
        snapshotFlow { occludedState.value }.flatMapLatest { hidden -> if (hidden) emptyFlow() else controller.state }
    }.collectAsStateWithLifecycle(initial)
    val liveWorking by remember(controller) {
        controller.state.map { it.working }.distinctUntilChanged()
    }.collectAsStateWithLifecycle(initial.working)
    val status by controller.status.collectAsStateWithLifecycle()
    val models by controller.models.collectAsStateWithLifecycle()
    val skills by controller.skills.collectAsStateWithLifecycle()
    val legacyOverrides by controller.legacyOverrides.collectAsStateWithLifecycle()
    val commands by controller.commands.collectAsStateWithLifecycle()
    val fileMatches by controller.mentions.matches.collectAsStateWithLifecycle()
    val compaction by controller.compaction.collectAsStateWithLifecycle()
    val contextUsage by controller.context.collectAsStateWithLifecycle()
    val daemonVersion by controller.daemonVersion.collectAsStateWithLifecycle()
    LaunchedEffect(status) {
        if (status != ChatStatus.Ready && (activeSheet is ChatSheet.Picker || activeSheet == ChatSheet.Settings || activeSheet is ChatSheet.ExitQuestion)) {
            activeSheet = null
        }
    }
    val rewinding = (shownSheet as? ChatSheet.Rewind)?.messageKey?.let { key -> state.items.firstOrNull { it.key == key } as? TranscriptItem.UserMessage }
    val exiting = (shownSheet as? ChatSheet.ExitQuestion)?.requestId?.let { id -> state.pendingQuestions.firstOrNull()?.takeIf { it.requestId == id } }
    val activePlan = state.plan?.takeIf { showsPlan(it, state.working) }
    val chatSheetOpen = asking || when (shownSheet) {
        null -> false
        ChatSheet.Settings, is ChatSheet.Picker -> state.settings != null
        ChatSheet.ComposerMenu, ChatSheet.Context, is ChatSheet.Session, ChatSheet.OpenPanel -> true
        ChatSheet.Plan -> activePlan != null
        is ChatSheet.Rewind -> rewinding != null
        ChatSheet.GitActions -> openTab == PanelTab.Changes
        is ChatSheet.ExitQuestion -> exiting != null
    }
    val parentFocus = LocalSurfaceFocus.current
    val panelCovered = tabletop == null && openTab != null && !beside
    val covered = parentFocus.covered || panelCovered || chatSheetOpen
    var panelFocused by remember { mutableStateOf(false) }
    val panelHasFocus = openTab != null && panelFocused
    val siblingFocused = parentFocus.siblingFocused || panelHasFocus
    val chatAutoFocus = !covered && !siblingFocused
    val chatAutoFocusNow by rememberUpdatedState(chatAutoFocus)
    // Decided as soon as a permission becomes current, even while the transcript is frozen under a Compact page.
    val permissionFocus = remember(controller) { HashMap<RequestKey, Boolean>() }
    LaunchedEffect(controller) {
        controller.state
            .map { it.pendingPermissions.firstOrNull()?.requestId?.let { id -> RequestKey(controller.machineKey, id) } }
            .distinctUntilChanged()
            .collect { key ->
                if (key == null) {
                    permissionFocus.clear()
                } else if (key !in permissionFocus) {
                    permissionFocus.clear()
                    permissionFocus[key] = chatAutoFocusNow
                }
            }
    }
    val firstTurn by controller.firstTurn.collectAsStateWithLifecycle()
    val unknownFirstTurn by controller.unknownFirstTurn.collectAsStateWithLifecycle()
    var saveFailed by rememberSaveable { mutableStateOf(false) }
    var shownFirstTurn by rememberSaveable { mutableStateOf<String?>(null) }
    var firstTurnInComposer by rememberSaveable { mutableStateOf<String?>(null) }
    val draftStore = LocalSessionDraftStore.current
    val initialDraft = remember(draftStore, controller) {
        val saved = draftStore?.get(controller.key) ?: SessionDraft.Empty
        val live = controller.draft.value
        when {
            saved.attachments.isEmpty() ->
                if (live.items.isEmpty() && live.pending == 0) saved else saved.copy(retry = null)
            live.pending == 0 && live.items.isEmpty() -> {
                controller.restoreAttachments(saved.attachments)
                saved
            }
            live.pending == 0 && attachmentsMatch(live.items, saved.attachments) -> saved
            else -> saved.copy(attachments = emptyList(), retry = null)
        }
    }
    val attached by controller.draft.collectAsStateWithLifecycle()
    val draft = remember(controller) {
        val initialText = initialDraft.text.ifEmpty {
            firstTurn?.takeIf { it.attempt == firstTurnInComposer }?.text.orEmpty()
        }
        TextFieldState(initialText = initialText)
    }
    var restoredRetry by remember(controller) {
        mutableStateOf(if (initialDraft.text.isNotEmpty() || initialDraft.attachments.isNotEmpty()) initialDraft.retry else null)
    }
    val archiveGeneration by controller.archiveGeneration.collectAsStateWithLifecycle()
    var clearedArchiveGeneration by remember(controller) { mutableStateOf(controller.archiveGeneration.value) }
    var awaitingPostArchiveEdit by remember(controller) { mutableStateOf(false) }
    DisposableEffect(controller) {
        val dispose = controller.onAttachmentEdit { restoredRetry = null }
        onDispose(dispose)
    }
    val clearArchivedDraft: (Long) -> Unit = { generation ->
        draft.clearText()
        restoredRetry = null
        firstTurnInComposer = null
        awaitingPostArchiveEdit = true
        clearedArchiveGeneration = generation
    }
    val currentDraftToStore by rememberUpdatedState<() -> SessionDraft?> {
        // Read `attached` and `archiveGeneration` so snapshotFlow reacts while checking live
        // StateFlow values so a stale window resuming or disposing after an archive never writes over newer drafts.
        attached
        archiveGeneration
        if (controller.archiveGeneration.value > clearedArchiveGeneration) return@rememberUpdatedState null
        val current = draft.text.toString()
        val ownedByFirstTurn = firstTurnInComposer != null &&
            firstTurn?.attempt == firstTurnInComposer &&
            firstTurn?.text == current
        if (ownedByFirstTurn) {
            SessionDraft.Empty
        } else if (awaitingPostArchiveEdit && current.isEmpty()) {
            null
        } else {
            SessionDraft(current, controller.draft.value.items, restoredRetry)
        }
    }
    LaunchedEffect(draftStore, controller.key, draft) {
        if (draftStore == null) return@LaunchedEffect
        snapshotFlow { currentDraftToStore() }.collect { snapshot ->
            if (snapshot != null) {
                if (!snapshot.isEmpty) awaitingPostArchiveEdit = false
                draftStore.put(controller.key, snapshot)
            }
        }
    }
    DisposableEffect(draftStore, controller.key, draft) {
        onDispose {
            currentDraftToStore()?.let { draftStore?.put(controller.key, it) }
        }
    }
    val onUserTextEdit: (CharSequence) -> Unit = remember(controller.machineId, controller.sessionId) {
        { current ->
            awaitingPostArchiveEdit = false
            restoredRetry = null
            if (current.isBlank()) firstTurnInComposer = null
        }
    }
    val onAttach: (() -> List<PickedFile>, () -> Unit) -> Unit = remember(controller) {
        { resolve, release ->
            val pickGeneration = clearedArchiveGeneration
            controller.attachLater(resolve, release) {
                if (controller.archiveGeneration.value == pickGeneration) {
                    awaitingPostArchiveEdit = false
                }
            }
        }
    }
    val onRemoveAttachment: (String) -> Unit = remember(controller) {
        { id ->
            if (controller.removeAttachment(id) && controller.archiveGeneration.value == clearedArchiveGeneration) {
                awaitingPostArchiveEdit = false
            }
        }
    }
    val pendingRestored by controller.restoredDrafts.collectAsStateWithLifecycle()
    val composerEmpty = draft.text.isEmpty() && attached.items.isEmpty() && attached.pending == 0 && restoredRetry == null && firstTurnInComposer == null
    LaunchedEffect(controller, composerEmpty, pendingRestored) {
        if (!composerEmpty || pendingRestored.isEmpty()) return@LaunchedEffect
        if (draft.text.isNotEmpty() || restoredRetry != null || firstTurnInComposer != null) return@LaunchedEffect
        val restored = controller.takeRestoredDraft() ?: return@LaunchedEffect
        restoredRetry = restored.retry
        if (restored.text.isNotEmpty()) {
            draft.setTextAndPlaceCursorAtEnd(restored.text)
        }
    }
    LaunchedEffect(firstTurn) {
        val waiting = firstTurn ?: run {
            shownFirstTurn = null
            firstTurnInComposer = null
            return@LaunchedEffect
        }
        if (waiting.attempt == shownFirstTurn) {
            if (firstTurnInComposer == waiting.attempt && draft.text.isEmpty() && restoredRetry == null) {
                draft.setTextAndPlaceCursorAtEnd(waiting.text)
            }
            return@LaunchedEffect
        }
        shownFirstTurn = waiting.attempt
        saveFailed = false
        if (draft.text.isBlank()) {
            draft.setTextAndPlaceCursorAtEnd(waiting.text)
            firstTurnInComposer = waiting.attempt
            restoredRetry = null
        } else {
            firstTurnInComposer = null
        }
    }
    val panes = rememberSaveableStateHolder()
    val changesScope = rememberSaveable { mutableStateOf<DiffScope?>(null) }
    val reportPanel = LocalPanelOpen.current
    val panelOpen = openTab != null
    DisposableEffect(panelOpen) {
        reportPanel(panelOpen)
        onDispose { reportPanel(false) }
    }
    val rewind by controller.rewind.collectAsStateWithLifecycle()
    val rewindOffer = if (onRewound != null && rewindGate != RewindGate.Off && rewindable(state)) {
        RewindOffer(
            blocked = when {
                status != ChatStatus.Ready || rewindGate == RewindGate.Unknown -> stringResource(R.string.session_action_not_ready)
                state.working || compaction == Compaction.Running -> stringResource(R.string.chat_rewind_idle_only)
                else -> null
            },
            start = { activeSheet = ChatSheet.Rewind(it.key) },
        )
    } else {
        null
    }
    val rewindReady = rewindOffer != null && rewindOffer.blocked == null
    val exitTo by rememberUpdatedState<(SessionExit) -> Unit> { exit ->
        when (exit) {
            SessionExit.Leave -> leaveHost?.proceed()
            is SessionExit.Fork -> controller.fork(exit.title)
            SessionExit.Archive -> controller.archive(taskId)
            is SessionExit.Rewind -> if (rewindReady) controller.rewind(exit.message)
            is SessionExit.RewoundTo -> onRewound?.invoke(exit.rewound)
        }
    }
    val leaveFor: (SessionExit) -> Unit = { if (files.requestLeave(it)) exitTo(it) }
    if (!embedded) {
        LaunchedEffect(files) {
            files.state.map { it.leave?.go == true }.distinctUntilChanged().collect { go ->
                if (go) files.takeLeave()?.let { exitTo(it) }
            }
        }
    }
    if (onOpenSession != null) LaunchedEffect(controller) { controller.forks.collect { onOpenSession(it) } }
    LaunchedEffect(archiveGeneration) {
        if (archiveGeneration > clearedArchiveGeneration) {
            clearArchivedDraft(archiveGeneration)
        }
    }
    if (!embedded) {
        LaunchedEffect(controller) {
            controller.archived.collect {
                val currentGeneration = controller.archiveGeneration.value
                if (currentGeneration > clearedArchiveGeneration) {
                    clearArchivedDraft(currentGeneration)
                }
                onArchived()
            }
        }
    }
    val renameField = rememberTextFieldState()
    val forkField = rememberTextFieldState()
    if (onSpecHandoff != null) LaunchedEffect(controller) { controller.handoffs.collect { onSpecHandoff(it) } }
    if (onRewound != null) {
        LaunchedEffect(controller) {
            controller.rewinds.collect {
                if (activeSheet is ChatSheet.Rewind) activeSheet = null
                leaveFor(SessionExit.RewoundTo(it))
            }
        }
    }
    val startingNewChat by controller.startingNewChat.collectAsStateWithLifecycle()
    val forking by controller.forking.collectAsStateWithLifecycle()
    var notice by remember { mutableStateOf<Pair<SlashNotice, String>?>(null) }
    LaunchedEffect(compaction) {
        (compaction as? Compaction.Done)?.let {
            notice = SlashNotice.Compressed(it.removedCount) to draft.text.toString()
            controller.acknowledgeCompaction(it)
        }
    }

    val changes by controller.changes.state.collectAsStateWithLifecycle()
    val uriHandler = LocalUriHandler.current
    val transcriptVisible = !panelCovered
    LifecycleStartEffect(controller, taskId, transcriptVisible) {
        val hide = if (transcriptVisible) controller.markVisible(taskId) else null
        onStopOrDispose { hide?.invoke() }
    }
    val changesVisible = panel.shown == PanelTab.Changes
    val filesVisible = panel.shown == PanelTab.Files
    if (!embedded) {
        // Keying Changes separately from posture avoids re-fetching a full diff on fold/unfold.
        LifecycleStartEffect(changesVisible) {
            controller.showChanges(changesVisible)
            onStopOrDispose {
                if (activity?.isChangingConfigurations != true) controller.showChanges(false)
            }
        }
        LifecycleStartEffect(files, filesVisible) {
            files.show(filesVisible)
            onStopOrDispose {
                if (activity?.isChangingConfigurations != true) files.show(false)
            }
        }
    }
    val editingFile by remember(files) { files.state.map { it.open?.editing == true }.distinctUntilChanged() }
        .collectAsStateWithLifecycle(false)
    val contentActive = !parentFocus.covered && !chatSheetOpen
    BackHandler(enabled = contentActive && editingFile && filesVisible, onBack = files::closeEditor)
    BackHandler(enabled = contentActive && panelOpen && !(editingFile && filesVisible), onBack = panel::close)
    val onGitAction: (GitAction) -> Unit = { action ->
        if (action == GitAction.ViewPullRequest) {
            requestUrl(changes.diff)?.let(uriHandler::openUri)
        } else if (controller.runGitAction(action) && (tabletop != null || window.panel != PanelPlacement.Beside)) {
            panel.close()
        }
    }

    val transcriptListState = rememberLazyListState()
    var transcriptFollow by rememberSaveable { mutableStateOf(true) }
    var planExpanded by rememberSaveable(controller.key) { mutableStateOf(false) }
    val currentChanges by rememberUpdatedState(changes)
    val currentLiveWorking by rememberUpdatedState(liveWorking)
    val currentStatus by rememberUpdatedState(status)
    val currentOnGitAction by rememberUpdatedState(onGitAction)
    val currentFiles by rememberUpdatedState(files)
    val renderPane = remember(controller) {
        movableContentOf { tab: PanelTab ->
            panes.SaveableStateProvider(tab.name) {
                when (tab) {
                    PanelTab.Changes -> ChangesPane(
                        state = currentChanges,
                        working = currentLiveWorking || currentStatus != ChatStatus.Ready,
                        onRefresh = { controller.changes.refresh(manual = true) },
                        onCommit = controller.changes::commit,
                        onAction = currentOnGitAction,
                        onOpenMenu = { activeSheet = ChatSheet.GitActions },
                        modifier = Modifier.fillMaxSize(),
                        pickedScope = changesScope,
                    )
                    PanelTab.Files -> {
                        val marks = remember(currentChanges.diff) { currentChanges.diff?.let { GitMarks(it.unstagedFiles) } ?: GitMarks.None }
                        FilesPane(currentFiles, marks, Modifier.fillMaxSize())
                    }
                    PanelTab.Terminal -> TerminalPane(controller.terminals, Modifier.fillMaxSize())
                }
            }
        }
    }

    val title = headerTitle(state.title, fallbackTitle, state.items, state.cwd)
    val project = state.cwd?.let(::lastSegment)?.takeIf { it.isNotBlank() }
    val subtitle = listOfNotNull(project, changes.diff?.branch?.takeIf { it.isNotBlank() }).joinToString(" · ").takeIf { it.isNotEmpty() }
    val pendingPermission = state.pendingPermissions.isNotEmpty()
    val pendingQuestion = state.pendingQuestions.isNotEmpty()
    val ready = status == ChatStatus.Ready
    val permission = state.pendingPermissions.firstOrNull()
    val question = state.pendingQuestions.firstOrNull()
    val suggestionOpen = permission == null && question == null &&
        draft.selection.collapsed && composerToken(draft.text, draft.selection.start) != null
    val noImagesModel = state.settings?.modelId
        ?.takeIf { id -> models.any { it.id == id && it.noImageSupport } }
        ?.let { modelLabel(it, models) }
    val noPdfsModel = state.settings?.modelId
        ?.takeIf { id -> models.any { it.id == id && !it.supportsPDFs } }
        ?.let { modelLabel(it, models) }
    val attachmentBytes = remember(attached.items) { attached.items.sumOf(::wireBytes) }

    val unreachableFailure = (status as? ChatStatus.Failed)?.takeIf { it.unreachable && state.transcript.isEmpty() }

    val renderTranscript: @Composable () -> Unit = {
        val transcript = state.transcript
        // state trails status by a dispatch; settings arrive with load_session, so they mark it loaded.
        val popupOpen = draft.selection.collapsed && composerToken(draft.text, draft.selection.start) != null
        if (unreachableFailure != null) {
            UnreachableComputerCard(
                machineName = machineName,
                metadata = stringResource(R.string.chat_load_failed, unreachableFailure.message),
                onRetry = controller::retry,
                onConnectionSettings = onOpenSettings ?: { activeSheet = ChatSheet.Session(SessionSheet.Details) },
                onBrowseOffline = if (!embedded) onBack else null,
            )
        } else if (transcript.isEmpty() && status == ChatStatus.Ready && state.settings != null && !state.working && !popupOpen) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                BasicText(
                    stringResource(R.string.chat_empty),
                    style = FactoryTheme.type.ui.copy(color = colors.textSecondary),
                )
            }
        } else {
            CompositionLocalProvider(LocalThinkingClock provides controller.thinkingClock) {
                Transcript(
                    items = transcript,
                    showWorking = state.working && transcript.lastOrNull().isQuiet(),
                    workingState = state.workingState,
                    rewind = rewindOffer,
                    list = transcriptListState,
                    follow = transcriptFollow,
                    onFollowChange = { transcriptFollow = it },
                )
            }
        }
    }

    val renderBannersAboveComposer: @Composable ColumnScope.(scrollableQueued: Boolean) -> Unit = { scrollableQueued ->
        if (startingNewChat) {
            BasicText(
                stringResource(R.string.chat_spec_starting_new_chat),
                Modifier.padding(horizontal = 4.dp),
                style = FactoryTheme.type.caption.copy(color = colors.textSecondary),
            )
        }
        if (forking) {
            BasicText(
                stringResource(R.string.chat_forking),
                Modifier.padding(horizontal = 4.dp),
                style = FactoryTheme.type.caption.copy(color = colors.textSecondary),
            )
        }
        unknownFirstTurn?.let { pending ->
            val unknown = pending.phase as? FirstTurnPhase.Unknown ?: return@let
            val checkError = unknown.error
            Column(
                Modifier
                    .fillMaxWidth()
                    .background(colors.surfaceRaised, FactoryTheme.shapes.control)
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                BasicText(
                    when {
                        checkError == null -> stringResource(R.string.first_turn_checking_session)
                        unknown.created -> stringResource(R.string.first_turn_check_session_failed, checkError)
                        else -> stringResource(R.string.first_turn_check_failed, checkError)
                    },
                    style = FactoryTheme.type.caption.copy(color = if (checkError == null) colors.textSecondary else colors.errorText),
                )
                SelectionContainer {
                    BasicText(
                        pending.text,
                        style = FactoryTheme.type.ui.copy(color = colors.textPrimary),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    if (checkError != null) {
                        FactoryButton(
                            stringResource(R.string.retry),
                            { if (controller.retryUnknownFirstTurn(pending.attempt)) saveFailed = false },
                            style = ButtonStyle.Text,
                        )
                    }
                    FactoryButton(
                        stringResource(R.string.first_turn_discard),
                        { saveFailed = !controller.discardFirstTurn(pending.attempt) },
                        style = ButtonStyle.Text,
                    )
                }
            }
        }
        firstTurn?.let { waiting ->
            val reason = (waiting.phase as? FirstTurnPhase.Refused)?.reason
            if (reason != null) {
                val separate = shownFirstTurn == waiting.attempt && firstTurnInComposer != waiting.attempt
                if (separate) {
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .background(colors.surfaceRaised, FactoryTheme.shapes.control)
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        BasicText(reason, style = FactoryTheme.type.caption.copy(color = colors.errorText))
                        BasicText(
                            waiting.text,
                            style = FactoryTheme.type.ui.copy(color = colors.textPrimary),
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                            FactoryButton(
                                stringResource(R.string.retry),
                                {
                                    when (controller.retryFirstTurn(waiting.attempt, waiting.text)) {
                                        Submitted.Sent -> saveFailed = false
                                        Submitted.SaveFailed -> saveFailed = true
                                        else -> {}
                                    }
                                },
                                style = ButtonStyle.Text,
                            )
                            FactoryButton(
                                stringResource(R.string.first_turn_discard),
                                {
                                    if (controller.discardFirstTurn(waiting.attempt)) {
                                        saveFailed = false
                                    } else {
                                        saveFailed = true
                                    }
                                },
                                style = ButtonStyle.Text,
                            )
                        }
                    }
                } else {
                    Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                        BasicText(reason, Modifier.weight(1f), style = FactoryTheme.type.caption.copy(color = colors.errorText))
                        FactoryButton(
                            stringResource(R.string.first_turn_discard),
                            {
                                if (controller.discardFirstTurn(waiting.attempt)) {
                                    saveFailed = false
                                    if (firstTurnInComposer == waiting.attempt && draft.text.toString() == waiting.text) {
                                        draft.clearText()
                                    }
                                    firstTurnInComposer = null
                                } else {
                                    saveFailed = true
                                }
                            },
                            style = ButtonStyle.Text,
                        )
                    }
                }
            }
        }
        if (saveFailed) {
            BasicText(
                stringResource(R.string.first_turn_save_failed),
                Modifier.padding(horizontal = 4.dp),
                style = FactoryTheme.type.caption.copy(color = colors.errorText),
            )
        }
        if (state.queued.isNotEmpty() && (!scrollableQueued || !suggestionOpen)) {
            QueuedStrip(state.queued, scrollable = scrollableQueued, offline = status != ChatStatus.Ready)
        }
    }

    val renderSuggestions: @Composable () -> Unit = {
        if (permission == null && question == null) {
            SlashMenu(draft, commands, skills, notice?.takeIf { it.second == draft.text.toString() }?.first) { onUserTextEdit(draft.text) }
            MentionMenu(draft, fileMatches, { onUserTextEdit(draft.text) }, controller.mentions::query)
        }
    }

    val tabletopClock = LocalTabletopClock.current
    val workingStartedAtMs = rememberSaveable(controller.machineId, controller.sessionId, state.working) {
        if (state.working) tabletopClock() else 0L
    }.takeIf { it > 0L }

    val currentCovered by rememberUpdatedState(covered)
    val currentSiblingFocused by rememberUpdatedState(siblingFocused)
    val currentNoImagesModel by rememberUpdatedState(noImagesModel)
    val currentNoPdfsModel by rememberUpdatedState(noPdfsModel)
    val currentAttachmentBytes by rememberUpdatedState(attachmentBytes)
    val currentOnSpecHandoff by rememberUpdatedState(onSpecHandoff)
    val currentOnUserTextEdit by rememberUpdatedState(onUserTextEdit)
    val currentContext by rememberUpdatedState(context)

    val renderComposer = remember(controller) {
        movableContentOf { showStop: Boolean, showWorkingStatus: Boolean ->
            val currentReady = status == ChatStatus.Ready
            val currentPermission = state.pendingPermissions.firstOrNull()
            val currentQuestion = state.pendingQuestions.firstOrNull()
            val currentPendingPermission = currentPermission != null
            val currentPendingQuestion = currentQuestion != null
            val imagesBlockedModel = currentNoImagesModel
            val pdfsBlockedModel = currentNoPdfsModel
            Composer(
                draft = draft,
                prompt = composerPrompt(currentReady, state.transcript.isEmpty(), state.working, currentPendingPermission, currentPendingQuestion),
                status = when {
                    !showWorkingStatus -> StatusMode.Idle
                    compaction == Compaction.Running -> StatusMode.Compacting
                    else -> statusMode(state.workingState, currentPendingPermission || currentPendingQuestion)
                },
                queued = state.queued.size,
                working = state.working,
                block = sendBlock(
                    currentReady,
                    draft.text.isNotBlank(),
                    currentPendingPermission,
                    currentPendingQuestion,
                    hasAttachments = attached.items.isNotEmpty(),
                    noImages = imagesBlockedModel != null && attached.items.any { it is Attachment.Image },
                    attaching = attached.pending > 0,
                    tooLong = !fitsFrame(draft.text, currentAttachmentBytes),
                    noPdfs = pdfsBlockedModel != null && attached.items.any(::isPdf),
                ),
                onSend = {
                    val text = draft.text.toString()
                    // Only the refused message's own text retries it. An edit can replace the whole text without the composer ever being seen empty.
                    val retrying = firstTurn?.takeIf { it.attempt == firstTurnInComposer && it.text == text }?.attempt
                    val retryAttempt = if (retrying == null) restoredRetry else null
                    when (controller.submit(text, retrying, retryAttempt)) {
                        Submitted.Sent -> {
                            saveFailed = false
                            restoredRetry = null
                            firstTurnInComposer = null
                            draft.clearText()
                            draftStore?.clear(controller.key)
                        }
                        Submitted.OpenContext -> {
                            saveFailed = false
                            restoredRetry = null
                            firstTurnInComposer = null
                            draft.clearText()
                            draftStore?.clear(controller.key)
                            activeSheet = ChatSheet.Context
                        }
                        Submitted.NeedsTitle -> notice = SlashNotice.NeedsTitle to text
                        Submitted.SaveFailed -> saveFailed = true
                        Submitted.NotSent -> {}
                    }
                },
                onStop = controller::stop,
                onUserEdit = currentOnUserTextEdit,
                ready = currentReady,
                showStop = showStop,
                controls = {
                    AttachButton(onOpenMenu = { activeSheet = ChatSheet.ComposerMenu }, onPicked = { onAttach(it, {}) })
                    val settings = state.settings
                    if (settings != null) {
                        ModelChip(
                            settings,
                            models,
                            onOpen = { activeSheet = ChatSheet.Picker(ComposerPicker.Model) },
                            onCycleEffort = controller::cycleReasoningEffort,
                            modifier = Modifier.weight(1f, fill = false),
                            enabled = currentReady,
                        )
                        SessionSettingsChip(settings, enabled = currentReady) { activeSheet = ChatSheet.Settings }
                    } else if (status !is ChatStatus.Failed) {
                        LoadingChips()
                    }
                },
                answer = when {
                    currentPermission != null -> {
                        {
                            val permissionKey = RequestKey(controller.machineKey, currentPermission.requestId)
                            val allowFocus = remember(permissionKey) {
                                permissionFocus.getOrPut(permissionKey) { chatAutoFocusNow }
                            }
                            CompositionLocalProvider(
                                LocalSurfaceFocus provides SurfaceFocus(
                                    covered = currentCovered,
                                    autoFocusApprovals = allowFocus,
                                    siblingFocused = currentSiblingFocused,
                                ),
                            ) {
                                PermissionPrompt(
                                    currentPermission,
                                    1,
                                    state.pendingPermissions.size,
                                    currentReady,
                                    newChatAllowed = currentOnSpecHandoff != null,
                                ) {
                                    controller.answer(currentPermission.requestId, it)
                                }
                            }
                        }
                    }
                    currentQuestion != null -> {
                        {
                            CompositionLocalProvider(
                                LocalSurfaceFocus provides SurfaceFocus(
                                    covered = currentCovered,
                                    autoFocusApprovals = false,
                                    siblingFocused = currentSiblingFocused,
                                ),
                            ) {
                                AskUserPrompt(currentQuestion, currentReady, onCancel = { activeSheet = ChatSheet.ExitQuestion(currentQuestion.requestId) }) {
                                    controller.answer(currentQuestion.requestId, it)
                                }
                            }
                        }
                    }
                    else -> null
                },
                attachments = if (attached.items.isEmpty() && attached.skipped == null) {
                    null
                } else {
                    { AttachmentStrip(attached, imagesBlockedModel, pdfsBlockedModel, onRemoveAttachment) }
                },
                noImagesModel = imagesBlockedModel,
                hasAttachments = attached.items.isNotEmpty(),
                noPdfsModel = pdfsBlockedModel,
                onPasteImages = { paste -> onAttach({ paste.images.map { currentContext.picked(it.uri, it.mimeType) } }, paste::release) },
            )
        }
    }

    var chatFocused by remember { mutableStateOf(false) }
    val focusManager = LocalFocusManager.current
    Box(Modifier.fillMaxSize().background(colors.page)) {
        LaunchedEffect(covered) { if (covered && chatFocused) focusManager.clearFocus() }
        if (tabletop != null) {
            val activeView = tabletopViewFor(openTab)
            DisposableEffect(openTab) {
                if (openTab == null) panelFocused = false
                onDispose { panelFocused = false }
            }
            TabletopChatLayout(
                posture = tabletop,
                title = title,
                subtitle = subtitle,
                activeView = activeView,
                onSelectView = { view ->
                    when (view) {
                        TabletopView.Chat -> panel.close()
                        TabletopView.Changes -> panel.open(PanelTab.Changes)
                        TabletopView.Files -> panel.open(PanelTab.Files)
                        TabletopView.Terminal -> panel.open(PanelTab.Terminal)
                    }
                },
                onTitleClick = { activeSheet = ChatSheet.Session(SessionSheet.Details) },
                onMenuClick = { activeSheet = ChatSheet.Session(SessionSheet.Menu) },
                working = state.working,
                workingState = state.workingState,
                workingStartedAtMs = workingStartedAtMs,
                compacting = compaction == Compaction.Running,
                hasPendingPrompt = pendingPermission || pendingQuestion,
                ready = ready,
                onStop = controller::stop,
                plan = activePlan,
                onOpenPlan = { activeSheet = ChatSheet.Plan },
                diff = changes.diff,
                onOpenChanges = {
                    changesScope.value = null
                    panel.open(PanelTab.Changes)
                },
                covered = covered,
                onTopPaneFocusChanged = { focused -> panelFocused = openTab != null && focused },
                onDeckFocusChanged = { chatFocused = it },
                statusBanner = {
                    if (unreachableFailure == null || openTab != null) {
                        StatusBanner(status, onRetry = controller::retry, onReconnect = onReconnect)
                    }
                },
                topContent = {
                    when (openTab) {
                        null -> renderTranscript()
                        PanelTab.Changes, PanelTab.Terminal, PanelTab.Files -> CompositionLocalProvider(
                            LocalSurfaceFocus provides SurfaceFocus(covered = covered, autoFocusApprovals = false),
                        ) { renderPane(openTab) }
                    }
                },
                suggestionOpen = suggestionOpen,
                bannersAboveComposer = { renderBannersAboveComposer(false) },
                suggestions = { renderSuggestions() },
                composer = { renderComposer(pendingPermission || pendingQuestion, false) },
            )
        } else {
        val imeVisible = WindowInsets.ime.getBottom(LocalDensity.current) > 0
        CompositionLocalProvider(LocalAnimate provides !occluded) {
            ChatScreenLayout(
                modifier = Modifier
                    .fillMaxHeight()
                    .widthOf { if (beside) it - panelWidth(window, it) - PaneBorder else it }
                    .then(if (occluded) Modifier.clearAndSetSemantics {} else Modifier)
                    .onFocusChanged { chatFocused = it.hasFocus }
                    .focusProperties { onEnter = { if (covered) cancelFocusChange() } }
                    .focusGroup()
                    .safeDrawingPadding(),
                imeVisible = imeVisible,
                suggestionOpen = suggestionOpen,
                hasAttachments = attached.items.isNotEmpty(),
                topBar = {
                    if (!embedded) {
                        TopBar(
                            title = title,
                            subtitle = subtitle,
                            wide = placement == PanelPlacement.Beside,
                            workingState = state.workingState,
                            onBack = onBack,
                            onTitleClick = { activeSheet = ChatSheet.Session(SessionSheet.Details) },
                            onOpenPanel = if (panelOpen) null else ({ if (!panel.reopen()) activeSheet = ChatSheet.OpenPanel }),
                            onMenu = { activeSheet = ChatSheet.Session(SessionSheet.Menu) },
                        )
                    }
                },
                statusBanner = {
                    if (unreachableFailure == null) {
                        StatusBanner(status, onRetry = controller::retry, onReconnect = onReconnect)
                    }
                },
                transcript = {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
                        renderTranscript()
                    }
                },
                chips = {
                    if (!imeVisible) {
                        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            val diff = changes.diff
                            if (!embedded && diff != null && diff.unstagedFiles.isNotEmpty()) ChangesChip(diff) {
                                changesScope.value = null
                                panel.open(PanelTab.Changes)
                            }
                            if (!pendingPermission && !pendingQuestion) {
                                activePlan?.let { PlanStrip(it, expanded = planExpanded, onExpandedChange = { next -> planExpanded = next }) }
                            }
                        }
                    }
                },
                banners = {
                    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        renderBannersAboveComposer(true)
                    }
                },
                suggestions = {
                    Column(Modifier.fillMaxWidth()) {
                        renderSuggestions()
                    }
                },
                composer = {
                    renderComposer(true, true)
                },
            )
        }
        if (openTab != null && placement == PanelPlacement.Overlay) Scrim(onClick = panel::close, modifier = Modifier.blockHorizontalSwipe())
        if (openTab != null) {
            DisposableEffect(Unit) { onDispose { panelFocused = false } }
            CompositionLocalProvider(LocalSurfaceFocus provides SurfaceFocus(covered = parentFocus.covered || chatSheetOpen, autoFocusApprovals = false)) {
                Row(
                    Modifier
                        .align(Alignment.TopEnd)
                        .fillMaxHeight()
                        .widthOf { panelWidth(window, it) + if (beside) PaneBorder else 0.dp }
                        .onFocusChanged { panelFocused = it.hasFocus }
                        .focusGroup(),
                ) {
                    if (beside) Box(Modifier.fillMaxHeight().width(PaneBorder).background(colors.borderOuter))
                    SessionPanel(panel, placement, onAddPanel = { activeSheet = ChatSheet.OpenPanel }, Modifier.weight(1f).fillMaxHeight()) { tab ->
                        renderPane(tab)
                    }
                }
            }
        }
        }
        val addPhotosLauncher = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(MAX_ATTACHMENTS)) { uris ->
            if (uris.isNotEmpty()) onAttach({ uris.map { context.picked(it) } }, {})
        }
        val addFilesLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
            if (uris.isNotEmpty()) onAttach({ uris.map { context.picked(it) } }, {})
        }
        var pendingPhotoPath by rememberSaveable { mutableStateOf<String?>(null) }
        val takePhotoLauncher = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { captured ->
            val path = pendingPhotoPath
            pendingPhotoPath = null
            if (path != null) {
                val file = java.io.File(path)
                if (captured && file.exists() && file.length() > 0L) {
                    onAttach({ listOf(cameraPhotoToPickedFile(file)) }, { file.delete() })
                } else {
                    file.delete()
                }
            }
        }
        BottomSheet(
            shownSheet == ChatSheet.ComposerMenu,
            onDismiss = { if (activeSheet == ChatSheet.ComposerMenu) activeSheet = null },
        ) {
            ComposerMenuSheet(
                settings = state.settings,
                mcpServers = state.mcpServers,
                skills = skills,
                ready = status == ChatStatus.Ready,
                onOpenPicker = { picker -> activeSheet = ChatSheet.Picker(picker) },
                onToggleSpec = { spec ->
                    controller.setInteractionMode(if (spec) MODE_SPEC else MODE_NORMAL)
                    if (activeSheet == ChatSheet.ComposerMenu) activeSheet = null
                },
                onAddPhotos = {
                    if (activeSheet == ChatSheet.ComposerMenu) activeSheet = null
                    try {
                        addPhotosLauncher.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                    } catch (_: android.content.ActivityNotFoundException) {
                    }
                },
                onAddFiles = {
                    if (activeSheet == ChatSheet.ComposerMenu) activeSheet = null
                    try {
                        addFilesLauncher.launch(arrayOf(DocumentKind.Pdf.mediaType, DocumentKind.Text.mediaType))
                    } catch (_: android.content.ActivityNotFoundException) {
                    }
                },
                onTakePhoto = {
                    if (activeSheet == ChatSheet.ComposerMenu) activeSheet = null
                    val (file, uri) = createCameraPhotoTarget(context)
                    pendingPhotoPath = file.absolutePath
                    try {
                        takePhotoLauncher.launch(uri)
                    } catch (_: android.content.ActivityNotFoundException) {
                        pendingPhotoPath = null
                        file.delete()
                    }
                },
            )
        }
        val shownPicker = (shownSheet as? ChatSheet.Picker)?.picker
        val shownSettings = shownSheet == ChatSheet.Settings
        val sheetSettings = state.settings
        val dismissPicker: () -> Unit = {
            if (activeSheet is ChatSheet.Picker || activeSheet == ChatSheet.Settings) activeSheet = null
        }
        BottomSheet(
            (shownPicker != null || shownSettings) && sheetSettings != null,
            onDismiss = dismissPicker,
            scrollable = pickerScrolls(shownPicker),
        ) {
            if (shownPicker == null && shownSettings && sheetSettings != null) {
                SessionSettingsList(sheetSettings, state.mcpServers, skills) {
                    activeSheet = ChatSheet.Picker(it)
                }
            }
            if (shownPicker != null) {
                PickerContent(
                    picker = shownPicker,
                    settings = state.settings,
                    models = models,
                    skills = skills.orEmpty(),
                    mcpServers = state.mcpServers.orEmpty(),
                    onModel = {
                        controller.setModel(it)
                        dismissPicker()
                    },
                    onAutonomy = {
                        controller.setAutonomy(it)
                        dismissPicker()
                    },
                    onMode = {
                        controller.setInteractionMode(it)
                        dismissPicker()
                    },
                    onStartMission = onStartMission?.let { start ->
                        {
                            dismissPicker()
                            start()
                        }
                    },
                    legacyOverrides = legacyOverrides,
                    onKeepLegacy = {
                        controller.keepLegacy(it)
                        dismissPicker()
                    },
                    onEffort = controller::setReasoningEffort,
                )
            }
        }
        BottomSheet(shownSheet == ChatSheet.Context, onDismiss = { if (activeSheet == ChatSheet.Context) activeSheet = null }) { ContextSheet(contextUsage) }
        LaunchedEffect(activeSheet, activePlan) {
            if (activeSheet == ChatSheet.Plan && activePlan == null) activeSheet = null
        }
        BottomSheet(shownSheet == ChatSheet.Plan && activePlan != null, onDismiss = { if (activeSheet == ChatSheet.Plan) activeSheet = null }) {
            activePlan?.let { plan ->
                val done = plan.count { it.done }
                Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        BasicText(stringResource(R.string.plan_title), Modifier.weight(1f), style = FactoryTheme.type.title.copy(color = colors.textPrimary))
                        BasicText(stringResource(R.string.plan_progress, done, plan.size), style = FactoryTheme.type.mono.copy(color = colors.textTertiary))
                    }
                    PlanStepsList(plan, Modifier.fillMaxWidth())
                }
            }
        }
        val clipboard = LocalClipboard.current
        val scope = rememberCoroutineScope()
        val copyIdLabel = stringResource(R.string.clipboard_label_id)
        val copyDirLabel = stringResource(R.string.clipboard_label_directory)
        val copyTranscriptLabel = stringResource(R.string.clipboard_label_transcript)
        val copy: (String, String) -> Unit = { label, text ->
            if (text.isNotEmpty()) {
                val safeText = clipSafeText(text)
                scope.launch {
                    runCatching { clipboard.setClipEntry(ClipEntry(ClipData.newPlainText(label, safeText))) }
                }
            }
        }
        val shownSession = (shownSheet as? ChatSheet.Session)?.sheet
        val dismissSession: () -> Unit = { if (activeSheet is ChatSheet.Session) activeSheet = null }
        val currentTitle = headerTitle(state.title, fallbackTitle, state.items, state.cwd)
        BottomSheet(shownSession != null, onDismiss = dismissSession) {
            when (shownSession) {
                SessionSheet.Menu -> SessionMenu(
                    ready = status == ChatStatus.Ready,
                    cwd = state.cwd,
                    hasTranscript = transcriptHasText(state.items),
                ) { action ->
                    dismissSession()
                    when (action) {
                        SessionAction.Rename -> {
                            renameField.setTextAndSelectAll(state.title.orEmpty())
                            activeSheet = ChatSheet.Session(SessionSheet.Rename)
                        }
                        SessionAction.Fork -> {
                            forkField.setTextAndSelectAll(ChatController.forkTitle(state.title))
                            activeSheet = ChatSheet.Session(SessionSheet.Fork)
                        }
                        SessionAction.Archive -> activeSheet = ChatSheet.Session(SessionSheet.Archive)
                        SessionAction.OpenTerminal -> panel.open(PanelTab.Terminal)
                        SessionAction.CopyId -> copy(copyIdLabel, controller.sessionId)
                        SessionAction.CopyDirectory -> state.cwd?.let { copy(copyDirLabel, it) }
                        SessionAction.CopyMarkdown -> {
                            val markdown = transcriptAsMarkdown(currentTitle, state.items)
                            if (markdown.isNotBlank()) copy(copyTranscriptLabel, markdown)
                        }
                        SessionAction.Details -> activeSheet = ChatSheet.Session(SessionSheet.Details)
                    }
                }
                SessionSheet.Rename -> RenameSession(
                    renameField,
                    current = state.title,
                    onSave = { newTitle ->
                        controller.rename(newTitle)
                        dismissSession()
                    },
                    onCancel = dismissSession,
                )
                SessionSheet.Fork -> ForkSession(
                    forkField,
                    onFork = { title ->
                        dismissSession()
                        leaveFor(SessionExit.Fork(title))
                    },
                    onCancel = dismissSession,
                )
                SessionSheet.Archive -> ArchiveConfirm(
                    onArchive = {
                        dismissSession()
                        leaveFor(SessionExit.Archive)
                    },
                    onCancel = dismissSession,
                )
                SessionSheet.Details -> SessionDetails(
                    SessionFacts(
                        sessionId = controller.sessionId,
                        machine = machineName,
                        directory = state.cwd,
                        daemonVersion = daemonVersion,
                        model = state.settings?.modelId?.let { id -> models.firstOrNull { it.id == id }?.displayName?.value ?: id },
                    ),
                    onContextUsage = {
                        controller.loadContext()
                        activeSheet = ChatSheet.Context
                    },
                    title = currentTitle,
                    branch = changes.diff?.branch,
                    additions = changes.diff?.unstagedTotalAdditions,
                    deletions = changes.diff?.unstagedTotalDeletions,
                    canRename = status == ChatStatus.Ready,
                    onRename = {
                        renameField.setTextAndSelectAll(state.title.orEmpty())
                        activeSheet = ChatSheet.Session(SessionSheet.Rename)
                    },
                    onOpenChanges = {
                        changesScope.value = null
                        dismissSession()
                        if (onOpenChanges != null) onOpenChanges() else panel.open(PanelTab.Changes)
                    },
                )
                null -> Unit
            }
        }
        val closeRewind = {
            if (rewind != Rewind.Running) {
                if (activeSheet is ChatSheet.Rewind) activeSheet = null
                controller.dismissRewindFailure()
            }
        }
        val offered = rewindOffer != null
        LaunchedEffect(offered, rewind == Rewind.Running) { if (!offered && activeSheet is ChatSheet.Rewind) closeRewind() }
        BottomSheet(rewinding != null, onDismiss = closeRewind) {
            rewinding?.let { message ->
                RewindConfirm(
                    message.text,
                    rewind,
                    blocked = if (rewindOffer == null) stringResource(R.string.session_action_not_ready) else rewindOffer.blocked,
                    onCancel = closeRewind,
                    onRewind = { if (rewindReady) leaveFor(SessionExit.Rewind(message)) },
                )
            }
        }
        GitActionSheet(
            visible = shownSheet == ChatSheet.GitActions && openTab == PanelTab.Changes,
            state = changes,
            working = liveWorking || status != ChatStatus.Ready,
            onAction = onGitAction,
            onDismiss = { if (activeSheet == ChatSheet.GitActions) activeSheet = null },
        )
        NewPanelSheet(
            visible = shownSheet == ChatSheet.OpenPanel,
            panel = panel,
            onPick = {
                if (activeSheet == ChatSheet.OpenPanel) activeSheet = null
                panel.open(it)
            },
            onDismiss = { if (activeSheet == ChatSheet.OpenPanel) activeSheet = null },
        )
        AskUserExitSheet(
            visible = exiting != null,
            onStay = { if (activeSheet is ChatSheet.ExitQuestion) activeSheet = null },
            onAbort = {
                if (activeSheet is ChatSheet.ExitQuestion) activeSheet = null
                exiting?.let { controller.answer(it.requestId, AskUserAnswer(emptyList(), cancelled = true)) }
            },
        )
        if (!embedded) {
            LeaveWithEditSheet(
                files,
                onStay = {
                    leaveHost?.cancel()
                    panel.open(PanelTab.Files)
                    closeRewind()
                },
            )
        }
    }
}

internal const val TRANSCRIPT_TAG = "transcript"

private const val SLOW_LOAD_MILLIS = 8_000L

private fun TranscriptItem?.isQuiet(): Boolean = when (this) {
    is TranscriptItem.AssistantText -> !streaming
    is TranscriptItem.Thinking -> !streaming
    is TranscriptItem.ToolRun -> status != ToolStatus.Running && status != ToolStatus.Pending
    is TranscriptItem.ExploredGroup -> !running
    else -> true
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

private fun <T> currentSnapshot(flow: StateFlow<T>): T = flow.value

internal val PLACEHOLDER_TITLES = setOf("new session", "untitled")

internal fun headerTitle(sessionTitle: String?, listTitle: String?, items: List<TranscriptItem>, cwd: String? = null): String? {
    val firstMessage = items.firstNotNullOfOrNull { item -> (item as? TranscriptItem.UserMessage)?.text?.lineSequence()?.firstOrNull { it.isNotBlank() } }
    val folder = cwd?.takeIf { firstMessage == null }?.let(::lastSegment)
    return sequenceOf(sessionTitle, listTitle, firstMessage)
        .mapNotNull { it?.trim() }
        .firstOrNull { it.isNotEmpty() && it.lowercase() !in PLACEHOLDER_TITLES }
        ?: folder?.trim()?.takeIf { it.isNotEmpty() }
}

@Composable
private fun TopBar(
    title: String?,
    subtitle: String?,
    wide: Boolean,
    workingState: String,
    onBack: () -> Unit,
    onTitleClick: () -> Unit,
    onOpenPanel: (() -> Unit)?,
    onMenu: () -> Unit,
) {
    val colors = FactoryTheme.colors
    val titleText = title ?: stringResource(R.string.chat_title_pending)
    val titleColor = if (title == null) colors.textTertiary else colors.textPrimary
    Column(Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp).padding(horizontal = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            LocalSidebarToggle.current?.let { SidebarToggle(it) }
            Box(
                modifier = Modifier.size(44.dp).clickable(role = Role.Button, onClickLabel = stringResource(R.string.back), onClick = onBack),
                contentAlignment = Alignment.Center,
            ) {
                Image(
                    painter = painterResource(R.drawable.ic_chevron_left),
                    contentDescription = stringResource(R.string.back),
                    modifier = Modifier.size(20.dp),
                    colorFilter = ColorFilter.tint(colors.textSecondary),
                )
            }
            val detailsLabel = stringResource(R.string.session_details)
            if (wide) {
                Row(
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = 44.dp)
                        .clickable(role = Role.Button, onClickLabel = detailsLabel, onClick = onTitleClick)
                        .padding(horizontal = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    BasicText(
                        text = titleText,
                        modifier = Modifier.weight(1f, fill = false),
                        style = FactoryTheme.type.ui.copy(color = titleColor),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (subtitle != null) {
                        BasicText(
                            text = subtitle,
                            style = FactoryTheme.type.mono.copy(color = colors.textTertiary),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            } else {
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = 44.dp)
                        .clickable(role = Role.Button, onClickLabel = detailsLabel, onClick = onTitleClick)
                        .padding(horizontal = 4.dp, vertical = 4.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center,
                ) {
                    BasicText(
                        text = titleText,
                        style = FactoryTheme.type.ui.copy(color = titleColor),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (subtitle != null) {
                        BasicText(
                            text = subtitle,
                            style = FactoryTheme.type.label.copy(color = colors.textTertiary),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
            workingLabel(workingState)?.let { label ->
                Row(Modifier.padding(start = 6.dp), horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
                    Spinner()
                    if (wide) BasicText(label, style = FactoryTheme.type.caption.copy(color = colors.textSecondary), maxLines = 1)
                }
            }
            onOpenPanel?.let { openPanel ->
                PanelButton(R.drawable.ic_panel_left, stringResource(R.string.panel_show), openPanel, mirrored = true)
            }
            val menu = stringResource(R.string.session_menu)
            Box(
                modifier = Modifier.size(44.dp).clickable(role = Role.Button, onClickLabel = menu, onClick = onMenu),
                contentAlignment = Alignment.Center,
            ) {
                Image(
                    painter = painterResource(R.drawable.ic_ellipsis),
                    contentDescription = menu,
                    modifier = Modifier.size(20.dp),
                    colorFilter = ColorFilter.tint(colors.textSecondary),
                )
            }
        }
        Box(Modifier.fillMaxWidth().height(1.dp).background(colors.borderOuter))
    }
}

internal enum class SessionSheet { Menu, Rename, Fork, Archive, Details }

@Composable
internal fun StatusBanner(status: ChatStatus, onRetry: () -> Unit, onReconnect: (() -> Unit)? = null) {
    val colors = FactoryTheme.colors
    when (status) {
        ChatStatus.Ready -> {}
        ChatStatus.Connecting, ChatStatus.Loading -> {
            var slow by remember { mutableStateOf(false) }
            LaunchedEffect(Unit) {
                delay(SLOW_LOAD_MILLIS)
                slow = true
            }
            if (status == ChatStatus.Connecting) {
                Column(Modifier.fillMaxWidth()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(colors.warningFill.copy(alpha = 0.14f))
                            .padding(start = 16.dp, end = 8.dp, top = 6.dp, bottom = 6.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Image(
                            painter = painterResource(R.drawable.ic_wifi_off),
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                            colorFilter = ColorFilter.tint(colors.warningText),
                        )
                        BasicText(
                            text = stringResource(R.string.chat_connecting),
                            modifier = Modifier.weight(1f),
                            style = FactoryTheme.type.ui.copy(fontSize = 13.sp, color = colors.warningText),
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (onReconnect != null) {
                            Box(
                                modifier = Modifier
                                    .heightIn(min = 36.dp)
                                    .clickable(role = Role.Button, onClick = onReconnect)
                                    .padding(horizontal = 8.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                BasicText(
                                    text = stringResource(R.string.chat_retry_now),
                                    style = FactoryTheme.type.ui.copy(
                                        fontSize = 13.sp,
                                        fontWeight = FontWeight.Medium,
                                        color = colors.warningText,
                                    ),
                                    maxLines = 1,
                                )
                            }
                        }
                    }
                    Box(Modifier.fillMaxWidth().height(1.dp).background(colors.warningFill.copy(alpha = 0.28f)))
                }
            } else {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Spinner()
                    BasicText(
                        stringResource(if (slow) R.string.chat_loading_slow else R.string.chat_loading),
                        style = FactoryTheme.type.caption.copy(color = colors.textTertiary),
                    )
                }
            }
        }
        is ChatStatus.Failed -> Column(Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(colors.errorFill.copy(alpha = 0.12f))
                    .padding(start = 16.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Image(
                    painter = painterResource(R.drawable.ic_wifi_off),
                    contentDescription = null,
                    modifier = Modifier.size(15.dp),
                    colorFilter = ColorFilter.tint(colors.errorText),
                )
                BasicText(
                    stringResource(R.string.chat_load_failed, status.message),
                    Modifier.weight(1f),
                    style = FactoryTheme.type.caption.copy(color = colors.errorText),
                )
                FactoryButton(stringResource(R.string.retry), onRetry, style = ButtonStyle.Text)
            }
            Box(Modifier.fillMaxWidth().height(1.dp).background(colors.errorFill.copy(alpha = 0.25f)))
        }
    }
}

@Composable
internal fun UnreachableComputerCard(
    machineName: String?,
    modifier: Modifier = Modifier,
    metadata: String? = null,
    lastSeenAge: String? = null,
    headline: String = stringResource(R.string.cant_reach_title),
    body: String? = if (!machineName.isNullOrBlank()) {
        stringResource(R.string.cant_reach_body_machine, machineName)
    } else {
        stringResource(R.string.cant_reach_body_generic)
    },
    browseOfflineLabel: String = stringResource(R.string.cant_reach_browse_offline),
    onRetry: (() -> Unit)? = null,
    onConnectionSettings: (() -> Unit)? = null,
    onBrowseOffline: (() -> Unit)? = null,
) {
    val colors = FactoryTheme.colors
    val iconShape = RoundedCornerShape(14.dp)
    val buttonShape = RoundedCornerShape(8.dp)
    val metaLine = listOfNotNull(
        metadata?.takeIf { it.isNotBlank() },
        lastSeenAge?.takeIf { it.isNotBlank() }?.let { stringResource(R.string.cant_reach_last_seen, it) },
    ).joinToString(" · ")
    Box(
        modifier = modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 24.dp, vertical = 32.dp),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            modifier = Modifier.widthIn(max = 360.dp).fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Box(
                modifier = Modifier
                    .size(56.dp)
                    .background(colors.surfaceRaised, iconShape)
                    .border(1.dp, colors.borderInner, iconShape),
                contentAlignment = Alignment.Center,
            ) {
                Image(
                    painter = painterResource(R.drawable.ic_monitor_x),
                    contentDescription = null,
                    modifier = Modifier.size(26.dp),
                    colorFilter = ColorFilter.tint(colors.textSecondary),
                )
            }
            Spacer(Modifier.height(18.dp))
            BasicText(
                text = headline,
                style = FactoryTheme.type.title.copy(
                    fontSize = 20.sp,
                    lineHeight = 26.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = colors.textPrimary,
                    textAlign = TextAlign.Center,
                ),
            )
            if (!body.isNullOrBlank()) {
                Spacer(Modifier.height(8.dp))
                BasicText(
                    text = body,
                    style = FactoryTheme.type.ui.copy(
                        fontSize = 14.sp,
                        lineHeight = 20.sp,
                        color = colors.textSecondary,
                        textAlign = TextAlign.Center,
                    ),
                )
            }
            if (metaLine.isNotEmpty()) {
                Spacer(Modifier.height(10.dp))
                BasicText(
                    text = metaLine,
                    style = FactoryTheme.type.mono.copy(
                        fontSize = 12.sp,
                        lineHeight = 17.sp,
                        color = colors.textTertiary,
                        textAlign = TextAlign.Center,
                    ),
                )
            }
            if (onRetry != null || onConnectionSettings != null || onBrowseOffline != null) {
                Spacer(Modifier.height(24.dp))
            }
            if (onRetry != null) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .clip(buttonShape)
                        .background(colors.accentFill, buttonShape)
                        .clickable(role = Role.Button, onClick = onRetry)
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    BasicText(
                        text = stringResource(R.string.retry),
                        style = FactoryTheme.type.ui.copy(
                            fontSize = 15.sp,
                            fontWeight = FontWeight.Medium,
                            color = colors.onAccent,
                        ),
                        maxLines = 1,
                    )
                }
            }
            if (onConnectionSettings != null) {
                Spacer(Modifier.height(10.dp))
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .clip(buttonShape)
                        .background(colors.surface, buttonShape)
                        .border(1.dp, colors.borderInner, buttonShape)
                        .clickable(role = Role.Button, onClick = onConnectionSettings)
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    BasicText(
                        text = stringResource(R.string.cant_reach_connection_settings),
                        style = FactoryTheme.type.ui.copy(
                            fontSize = 15.sp,
                            fontWeight = FontWeight.Medium,
                            color = colors.textPrimary,
                        ),
                        maxLines = 1,
                    )
                }
            }
            if (onBrowseOffline != null) {
                Spacer(Modifier.height(14.dp))
                Box(
                    modifier = Modifier
                        .heightIn(min = 44.dp)
                        .clickable(role = Role.Button, onClick = onBrowseOffline)
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    BasicText(
                        text = browseOfflineLabel,
                        style = FactoryTheme.type.ui.copy(
                            fontSize = 14.sp,
                            color = colors.textSecondary,
                        ),
                        maxLines = 1,
                    )
                }
            }
        }
    }
}

@Composable
private fun ChatScreenLayout(
    modifier: Modifier,
    imeVisible: Boolean,
    suggestionOpen: Boolean,
    hasAttachments: Boolean,
    topBar: @Composable () -> Unit,
    statusBanner: @Composable () -> Unit,
    transcript: @Composable () -> Unit,
    chips: @Composable () -> Unit,
    banners: @Composable () -> Unit,
    suggestions: @Composable () -> Unit,
    composer: @Composable () -> Unit,
) {
    val bodyStyle = FactoryTheme.type.body
    Layout(
        modifier = modifier,
        content = {
            Box(Modifier.fillMaxWidth()) { topBar() }
            Box(Modifier.fillMaxWidth()) { statusBanner() }
            Box(Modifier.fillMaxSize()) { transcript() }
            Box(Modifier.fillMaxWidth()) { chips() }
            Box(Modifier.fillMaxWidth().clipToBounds()) { banners() }
            Box(Modifier.fillMaxWidth().clipToBounds()) { suggestions() }
            Box(Modifier.fillMaxWidth()) { composer() }
        },
    ) { measurables, constraints ->
        val width = constraints.maxWidth
        val height = constraints.maxHeight
        val hPadPx = 12.dp.roundToPx()
        val colWidth = minOf((width - 2 * hPadPx).coerceAtLeast(0), ColumnWidth.roundToPx())
        val colX = (width - colWidth) / 2
        val gapPx = 8.dp.roundToPx()
        val bottomPadPx = (if (imeVisible) 4.dp else 12.dp).roundToPx()
        val minAttachPx = if (hasAttachments) {
            if (suggestionOpen) ComposerCompactAttachmentMinHeight.roundToPx() else ComposerMinAttachmentHeight.roundToPx()
        } else {
            0
        }
        val minComposerPx = composerMinInputHeightPx(this, bodyStyle) + ComposerFooterMinHeight.roundToPx() + minAttachPx
        val minMenuPx = MinSuggestionMenuHeight.roundToPx()
        val minMenuRowPx = MinSuggestionRowHeight.roundToPx()
        val minMenuYieldPx = minMenuRowPx + gapPx

        val topBarP = measurables[0].measure(Constraints(minWidth = width, maxWidth = width, minHeight = 0, maxHeight = height))
        val statusP = measurables[1].measure(
            Constraints(minWidth = width, maxWidth = width, minHeight = 0, maxHeight = (height - topBarP.height).coerceAtLeast(0)),
        )
        val requiredForTopBar = minComposerPx + if (suggestionOpen) minMenuYieldPx else 0
        // Yield the top bar only while the IME leaves too little height for the header, composer, and any open suggestion row.
        val hideTopBar = imeVisible && topBarP.height > 0 && (height - topBarP.height - statusP.height - bottomPadPx) < requiredForTopBar
        val usedTopBarH = if (hideTopBar) 0 else topBarP.height
        val bodyTopY = usedTopBarH + statusP.height
        val bodyHeight = (height - bodyTopY).coerceAtLeast(0)
        val effectiveBottomPad = minOf(bottomPadPx, bodyHeight)
        val availableAbovePad = (bodyHeight - effectiveBottomPad).coerceAtLeast(0)

        val tightSuggestion = suggestionOpen && availableAbovePad < minComposerPx + minMenuRowPx + gapPx
        val suggestionsGapPx = if (tightSuggestion) 4.dp.roundToPx() else gapPx

        // Measure composer first so banners, suggestion menus, and chips never starve the text field;
        // when both attachments and a suggestion menu compete in tight landscape height, share space
        // so the input line, compact attachments, and at least one tappable suggestion row fit.
        val composerMaxH = if (suggestionOpen) {
            if (tightSuggestion) {
                val tightFloor = composerTightInputHeightPx(this, bodyStyle) + ComposerFooterMinHeight.roundToPx() + minAttachPx
                (availableAbovePad - minMenuRowPx - suggestionsGapPx)
                    .coerceIn(minOf(tightFloor, availableAbovePad), minOf(minComposerPx, availableAbovePad))
            } else {
                maxOf(minComposerPx, availableAbovePad - minMenuPx - suggestionsGapPx).coerceAtMost(availableAbovePad)
            }
        } else {
            availableAbovePad
        }
        val composerP = measurables[6].measure(
            Constraints(minWidth = colWidth, maxWidth = colWidth, minHeight = 0, maxHeight = composerMaxH),
        )

        // Measure suggestions ahead of competing banners so refused-first-turn or status banners
        // cannot starve `/` or `@` rows in tight landscape height.
        val suggestionsGapIfShown = if (composerP.height > 0) suggestionsGapPx else 0
        val suggestionsBudget = (availableAbovePad - composerP.height - suggestionsGapIfShown).coerceAtLeast(0)
        val suggestionsP = measurables[5].measure(
            Constraints(minWidth = colWidth, maxWidth = colWidth, minHeight = 0, maxHeight = suggestionsBudget),
        )
        val suggestionsUsed = if (suggestionsP.height > 0) suggestionsP.height + suggestionsGapIfShown else 0

        val bannersGapIfShown = if (composerP.height > 0 || suggestionsP.height > 0) gapPx else 0
        val bannersBudget = (availableAbovePad - composerP.height - suggestionsUsed - bannersGapIfShown).coerceAtLeast(0)
        val bannersP = measurables[4].measure(
            Constraints(
                minWidth = colWidth,
                maxWidth = colWidth,
                minHeight = 0,
                maxHeight = if (suggestionsP.height > 0) availableAbovePad else bannersBudget,
            ),
        )
        val placeBanners = bannersP.height > 0 && (suggestionsP.height == 0 || bannersP.height <= bannersBudget)
        val bannersUsed = if (placeBanners) bannersP.height + bannersGapIfShown else 0

        val chipsGapIfShown = if (composerP.height > 0 || suggestionsP.height > 0 || placeBanners) gapPx else 0
        val chipsBudget = (availableAbovePad - composerP.height - suggestionsUsed - bannersUsed - chipsGapIfShown).coerceAtLeast(0)
        val chipsP = measurables[3].measure(
            Constraints(minWidth = colWidth, maxWidth = colWidth, minHeight = 0, maxHeight = chipsBudget),
        )
        val chipsUsed = if (chipsP.height > 0) chipsP.height + chipsGapIfShown else 0

        val transcriptHeight = (availableAbovePad - composerP.height - suggestionsUsed - bannersUsed - chipsUsed).coerceAtLeast(0)
        val transcriptP = measurables[2].measure(Constraints.fixed(width, transcriptHeight))

        layout(width, height) {
            if (!hideTopBar && topBarP.height > 0) topBarP.placeRelative(0, 0)
            if (statusP.height > 0) statusP.placeRelative(0, usedTopBarH)
            if (transcriptHeight > 0) transcriptP.placeRelative(0, bodyTopY)
            var y = bodyTopY + transcriptHeight
            if (chipsP.height > 0) {
                chipsP.placeRelative(colX, y)
                y += chipsUsed
            }
            if (placeBanners) {
                bannersP.placeRelative(colX, y)
                y += bannersUsed
            }
            if (suggestionsP.height > 0) {
                suggestionsP.placeRelative(colX, y)
                y += suggestionsUsed
            }
            if (composerP.height > 0) {
                composerP.placeRelative(colX, y)
            }
        }
    }
}

@Composable
internal fun Transcript(
    items: List<TranscriptItem>,
    showWorking: Boolean,
    workingState: String,
    rewind: RewindOffer? = null,
    list: LazyListState = rememberLazyListState(),
    follow: Boolean? = null,
    onFollowChange: ((Boolean) -> Unit)? = null,
) {
    var localFollow by rememberSaveable { mutableStateOf(true) }
    val following = follow ?: localFollow
    val setFollow: (Boolean) -> Unit = { next ->
        localFollow = next
        onFollowChange?.invoke(next)
    }
    val latestSetFollow by rememberUpdatedState(setFollow)
    val latestFollowing by rememberUpdatedState(following)
    val scope = rememberCoroutineScope()
    LaunchedEffect(list) {
        snapshotFlow { Triple(list.isScrollInProgress, list.firstVisibleItemIndex, list.firstVisibleItemScrollOffset) }
            .collect { (scrolling, index, offset) -> if (scrolling) latestSetFollow(index == 0 && offset < 48) }
    }
    val newest = items.lastOrNull()
    val newestSignature = transcriptOutputSignature(items)
    var unseenBelow by rememberSaveable { mutableStateOf(false) }
    var lastSeenNewest by rememberSaveable { mutableStateOf(newestSignature) }
    LaunchedEffect(following) {
        if (following) unseenBelow = false
    }
    LaunchedEffect(newestSignature) {
        if (newestSignature == null) {
            lastSeenNewest = null
            unseenBelow = false
        } else if (newestSignature != lastSeenNewest) {
            if (lastSeenNewest != null && !latestFollowing) unseenBelow = true
            lastSeenNewest = newestSignature
        }
    }
    LaunchedEffect(items.size, newest?.key, showWorking) {
        if (following && list.firstVisibleItemIndex != 0) list.scrollToItem(0)
    }
    val scrolledAway by remember(list) {
        derivedStateOf { list.firstVisibleItemIndex > 0 || list.firstVisibleItemScrollOffset >= 48 }
    }
    val verticalPaddingPx by rememberUpdatedState(with(LocalDensity.current) { TranscriptVerticalPadding.toPx() })
    var listCoords by remember { mutableStateOf<LayoutCoordinates?>(null) }
    val disclosureAnchor = remember(list) {
        DisclosureAnchor(
            viewportTop = { listCoords?.takeIf { it.isAttached }?.positionInRoot()?.y ?: 0f },
            viewportHeight = { listCoords?.takeIf { it.isAttached }?.size?.height?.toFloat() ?: 0f },
            topPadding = { verticalPaddingPx },
            bottomPadding = { verticalPaddingPx },
            scrollBy = { delta ->
                val consumed = list.scrollBy(delta)
                if (abs(consumed) >= 0.5f) {
                    latestSetFollow(list.firstVisibleItemIndex == 0 && list.firstVisibleItemScrollOffset < 48)
                }
                consumed
            },
        )
    }
    LaunchedEffect(list, disclosureAnchor) {
        list.interactionSource.interactions.collect { interaction ->
            if (interaction is DragInteraction.Start) disclosureAnchor.cancel()
        }
    }
    LaunchedEffect(newest?.key) {
        if (newest is TranscriptItem.UserMessage && newest.pending) {
            disclosureAnchor.cancel()
            setFollow(true)
            list.scrollToItem(0)
        }
    }
    Box(Modifier.widthIn(max = ColumnWidth).fillMaxSize().clipToBounds()) {
        CompositionLocalProvider(LocalDisclosureAnchor provides disclosureAnchor) {
            LazyColumn(
                state = list,
                modifier = Modifier
                    .fillMaxSize()
                    .onGloballyPositioned { listCoords = it }
                    .testTag(TRANSCRIPT_TAG),
                reverseLayout = true,
                verticalArrangement = Arrangement.spacedBy(10.dp, Alignment.Top),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = TranscriptVerticalPadding),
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
                items(items.asReversed(), key = { it.key }) { TranscriptRow(it, rewind) }
            }
        }
        if (!following && scrolledAway) {
            JumpToLatestButton(
                unseenBelow = unseenBelow,
                onClick = {
                    disclosureAnchor.cancel()
                    setFollow(true)
                    unseenBelow = false
                    scope.launch { list.scrollToItem(0) }
                },
                modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 8.dp),
            )
        }
    }
}

private fun mixHash(hash: Long, value: Long): Long = (hash xor value) * 1099511628211L

private fun mixTextHash(hash: Long, text: String): Long {
    var h = mixHash(hash, text.length.toLong())
    for (i in text.indices) {
        h = mixHash(h, text[i].code.toLong())
    }
    return h
}

internal fun transcriptOutputSignature(items: List<TranscriptItem>): Long? {
    if (items.isEmpty()) return null
    var h = mixHash(-3750763034362895579L, items.size.toLong())
    for (i in items.indices) {
        h = when (val item = items[i]) {
            is TranscriptItem.UserMessage -> {
                var x = mixHash(h, 1L)
                x = mixHash(x, item.key.hashCode().toLong())
                x = mixTextHash(x, item.text)
                x = mixHash(x, item.images.size.toLong())
                mixHash(x, item.files.size.toLong())
            }
            is TranscriptItem.AssistantText -> {
                var x = mixHash(h, 2L)
                x = mixHash(x, item.key.hashCode().toLong())
                x = mixTextHash(x, item.text)
                mixHash(x, if (item.streaming) 1L else 0L)
            }
            is TranscriptItem.Thinking -> {
                var x = mixHash(h, 3L)
                x = mixHash(x, item.key.hashCode().toLong())
                x = mixTextHash(x, item.text)
                x = mixHash(x, if (item.streaming) 1L else 0L)
                mixHash(x, item.durationMs ?: -1L)
            }
            is TranscriptItem.ToolRun -> {
                var x = mixHash(h, 4L)
                x = mixHash(x, item.key.hashCode().toLong())
                x = mixHash(x, item.status.ordinal.toLong())
                x = item.result?.let { mixTextHash(x, it) } ?: mixHash(x, -1L)
                x = mixHash(x, item.diff.size.toLong())
                mixHash(x, item.plan?.size?.toLong() ?: -1L)
            }
            is TranscriptItem.ExploredGroup -> {
                var x = mixHash(h, 5L)
                x = mixHash(x, item.key.hashCode().toLong())
                x = mixHash(x, item.runs.size.toLong())
                for (j in item.runs.indices) {
                    val run = item.runs[j]
                    x = mixHash(x, run.key.hashCode().toLong())
                    x = mixHash(x, run.status.ordinal.toLong())
                    x = run.result?.let { mixTextHash(x, it) } ?: mixHash(x, -1L)
                }
                x
            }
            is TranscriptItem.GitActionRow -> {
                var x = mixHash(h, 6L)
                x = mixHash(x, item.key.hashCode().toLong())
                mixHash(x, if (item.running) 1L else 0L)
            }
            is TranscriptItem.Interrupted -> {
                var x = mixHash(h, 7L)
                mixHash(x, item.key.hashCode().toLong())
            }
            is TranscriptItem.Notice -> {
                var x = mixHash(h, 8L)
                x = mixHash(x, item.key.hashCode().toLong())
                mixTextHash(x, item.text)
            }
            is TranscriptItem.Error -> {
                var x = mixHash(h, 9L)
                x = mixHash(x, item.key.hashCode().toLong())
                mixTextHash(x, item.message)
            }
        }
    }
    return h
}

@Composable
private fun JumpToLatestButton(
    unseenBelow: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = FactoryTheme.colors
    val label = stringResource(R.string.chat_jump_to_latest)
    val description = if (unseenBelow) stringResource(R.string.chat_jump_to_latest_new_output) else label
    Box(
        modifier = modifier
            .heightIn(min = 48.dp)
            .clickable(role = Role.Button, onClickLabel = label, onClick = onClick)
            .semantics { contentDescription = description }
            .testTag(JUMP_TO_LATEST_TAG),
        contentAlignment = Alignment.Center,
    ) {
        Row(
            modifier = Modifier
                .heightIn(min = 34.dp)
                .clip(CircleShape)
                .background(colors.surfaceRaised, CircleShape)
                .border(1.dp, if (unseenBelow) colors.accentFill else colors.borderStrong, CircleShape)
                .padding(horizontal = 12.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (unseenBelow) {
                Box(Modifier.size(6.dp).background(colors.accentFill, CircleShape))
            }
            Image(
                painter = painterResource(R.drawable.ic_arrow_up),
                contentDescription = null,
                modifier = Modifier.size(14.dp).rotate(180f),
                colorFilter = ColorFilter.tint(if (unseenBelow) colors.accentText else colors.textPrimary),
            )
            BasicText(
                text = label,
                modifier = Modifier.clearAndSetSemantics {},
                style = FactoryTheme.type.caption.copy(
                    color = colors.textPrimary,
                    fontWeight = FontWeight.Medium,
                ),
                maxLines = 1,
            )
        }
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

internal val QUEUED_STRIP_MAX_HEIGHT = 144.dp

@Composable
internal fun QueuedStrip(queued: List<QueuedMessage>, scrollable: Boolean = true, offline: Boolean = false) {
    val colors = FactoryTheme.colors
    val bubbleShape = RoundedCornerShape(10.dp)
    val dashColor = colors.borderStrong
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .then(
                if (scrollable) {
                    Modifier
                        .heightIn(max = QUEUED_STRIP_MAX_HEIGHT)
                        .verticalScroll(rememberScrollState())
                } else {
                    Modifier
                },
            ),
        verticalArrangement = Arrangement.spacedBy(6.dp),
        horizontalAlignment = Alignment.End,
    ) {
        queued.forEach { item ->
            Column(
                modifier = Modifier.widthIn(max = 520.dp),
                horizontalAlignment = Alignment.End,
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Column(
                    modifier = Modifier
                        .background(colors.userBubble.copy(alpha = 0.72f), bubbleShape)
                        .drawBehind {
                            val stroke = 1.dp.toPx()
                            val r = 10.dp.toPx()
                            drawRoundRect(
                                color = dashColor,
                                cornerRadius = CornerRadius(r, r),
                                style = Stroke(
                                    width = stroke,
                                    pathEffect = PathEffect.dashPathEffect(floatArrayOf(5.dp.toPx(), 4.dp.toPx())),
                                ),
                            )
                        }
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    if (item.images.isNotEmpty() || item.files.isNotEmpty()) MessageAttachments(item.images, item.files)
                    if (item.text.isNotEmpty()) {
                        BasicText(
                            item.text,
                            style = FactoryTheme.type.ui.copy(fontSize = 13.sp, color = colors.textSecondary),
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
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
                        text = stringResource(if (offline) R.string.chat_queued_offline else R.string.chat_queued_online),
                        style = FactoryTheme.type.caption.copy(color = colors.textTertiary),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}
