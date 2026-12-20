package dev.parthd.android.missions

import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.parthd.android.LocalLeaveHost
import dev.parthd.android.MachineId
import dev.parthd.android.R
import dev.parthd.android.SessionKey
import dev.parthd.android.chat.Bars
import dev.parthd.android.chat.ChatController
import dev.parthd.android.chat.ChatScreen
import dev.parthd.android.chat.ChatStatus
import dev.parthd.android.chat.ContextUsage
import dev.parthd.android.chat.Forked
import dev.parthd.android.chat.RememberSessionPanelSpill
import dev.parthd.android.chat.SessionExit
import dev.parthd.android.chat.StatusBanner
import dev.parthd.android.chat.changes.ChangesPane
import dev.parthd.android.chat.changes.GitAction
import dev.parthd.android.chat.changes.GitActionSheet
import dev.parthd.android.chat.changes.requestUrl
import dev.parthd.android.chat.files.FilesPane
import dev.parthd.android.chat.files.GitMarks
import dev.parthd.android.chat.files.LeaveWithEditSheet
import dev.parthd.android.chat.modelLabel
import dev.parthd.android.chat.reasoningMeter
import dev.parthd.android.ui.components.BottomSheet
import dev.parthd.android.ui.components.ButtonStyle
import dev.parthd.android.ui.components.FactoryButton
import dev.parthd.android.ui.components.LocalSurfaceFocus
import dev.parthd.android.ui.components.Spinner
import dev.parthd.android.ui.components.StatusDot
import dev.parthd.android.ui.components.SurfaceFocus
import dev.parthd.android.ui.theme.FactoryTheme
import dev.parthd.protocol.MissionFeature
import dev.parthd.protocol.MissionSettings
import dev.parthd.protocol.MissionSnapshot
import dev.parthd.protocol.MissionState
import dev.parthd.protocol.ModelInfo
import dev.parthd.protocol.SessionSettings
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlin.math.roundToInt

enum class MissionTab { Chat, Mission, Changes, Files, Workers }

/**
 * One mission, on its orchestrator's [controller]: the snapshot comes from load_session on every
 * connection and then from the `mission_*` events. Pause interrupts the orchestrator and Resume
 * sends desktop's resume message.
 */
@Composable
fun MissionScreen(
    controller: ChatController,
    listed: MissionRow?,
    fallbackTitle: String?,
    waitOf: (workerSessionId: String) -> WorkerWait?,
    onBack: () -> Unit,
    onOpenWorker: (WorkerRow) -> Unit,
    controls: MissionControls,
    onOpenSession: ((Forked) -> Unit)? = null,
    onReconnect: (() -> Unit)? = null,
    onOpenSettings: (() -> Unit)? = null,
) {
    key(controller.machineId, controller.sessionId) {
        MissionScreenBody(controller, listed, fallbackTitle, waitOf, onBack, onOpenWorker, controls, onOpenSession, onReconnect, onOpenSettings)
    }
}

@Composable
private fun MissionScreenBody(
    controller: ChatController,
    listed: MissionRow?,
    fallbackTitle: String?,
    waitOf: (workerSessionId: String) -> WorkerWait?,
    onBack: () -> Unit,
    onOpenWorker: (WorkerRow) -> Unit,
    controls: MissionControls,
    onOpenSession: ((Forked) -> Unit)?,
    onReconnect: (() -> Unit)?,
    onOpenSettings: (() -> Unit)?,
) {
    val state by controller.state.collectAsStateWithLifecycle()
    val models by controller.models.collectAsStateWithLifecycle()
    val status by controller.status.collectAsStateWithLifecycle()
    val contextUsage by controller.context.collectAsStateWithLifecycle()
    val changes by controller.changes.state.collectAsStateWithLifecycle()
    val missingFolder by controller.missingFolder.collectAsStateWithLifecycle()
    val activity = LocalActivity.current
    val uriHandler = LocalUriHandler.current
    val taskId = (activity?.taskId ?: 0).coerceAtLeast(0)
    val files = remember(controller, taskId) { controller.filesFor(taskId) }
    RememberSessionPanelSpill(controller, files, taskId)
    var tab by rememberSaveable { mutableStateOf(MissionTab.Chat) }
    var gitActionsOpen by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(tab) {
        if (tab != MissionTab.Changes) gitActionsOpen = false
    }
    LifecycleStartEffect(tab, files) {
        controller.showChanges(tab == MissionTab.Changes)
        files.show(tab == MissionTab.Files)
        onStopOrDispose {
            if (activity?.isChangingConfigurations != true) {
                controller.showChanges(false)
                files.show(false)
            }
        }
    }
    val now by produceState(System.currentTimeMillis()) {
        while (true) {
            delay(30_000)
            value = System.currentTimeMillis()
        }
    }
    var lastWorking by remember(controller) { mutableStateOf<Boolean?>(null) }
    LaunchedEffect(controller, status, state.working) {
        if (status == ChatStatus.Ready) {
            val initial = lastWorking == null
            val finishedTurn = lastWorking == true && !state.working
            lastWorking = state.working
            if (initial || finishedTurn) controller.loadContext()
        } else {
            lastWorking = null
        }
    }
    val usagePercent = remember(contextUsage) {
        val loaded = (contextUsage as? ContextUsage.Loaded)?.breakdown
        if (loaded != null && loaded.contextBudget > 0L) {
            ((loaded.usedTokens.toDouble() / loaded.contextBudget.toDouble()) * 100.0).roundToInt().coerceIn(0, 100)
        } else {
            null
        }
    }
    val onGitAction: (GitAction) -> Unit = { action ->
        if (action == GitAction.ViewPullRequest) {
            requestUrl(changes.diff)?.let(uriHandler::openUri)
        } else {
            controller.runGitAction(action)
        }
    }
    val leaveHost = LocalLeaveHost.current
    val currentOnBack by rememberUpdatedState(onBack)
    if (leaveHost != null) {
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
    LaunchedEffect(files) {
        files.state.map { it.leave?.go == true }.distinctUntilChanged().collect { go ->
            if (!go) return@collect
            when (val exit = files.takeLeave()) {
                SessionExit.Leave -> if (leaveHost?.hasPending == true) leaveHost.proceed() else currentOnBack()
                is SessionExit.Fork -> controller.fork(exit.title)
                SessionExit.Archive -> controller.archive()
                is SessionExit.Rewind -> controller.rewind(exit.message)
                is SessionExit.RewoundTo, null -> Unit
            }
        }
    }
    val guardedBack: () -> Unit = {
        if (files.requestLeave(SessionExit.Leave)) currentOnBack()
    }
    val asking by remember(files) { files.state.map { it.leave?.go == false }.distinctUntilChanged() }
        .collectAsStateWithLifecycle(false)
    val editingFile by remember(files) { files.state.map { it.open?.editing == true }.distinctUntilChanged() }
        .collectAsStateWithLifecycle(false)
    val outerFocus = LocalSurfaceFocus.current
    val gitSheetVisible = gitActionsOpen && tab == MissionTab.Changes && !asking
    val contentActive = !outerFocus.covered && !gitSheetVisible && !asking
    BackHandler(enabled = contentActive && editingFile && tab == MissionTab.Files, onBack = files::closeEditor)
    BackHandler(enabled = contentActive && editingFile && tab != MissionTab.Files, onBack = guardedBack)
    Box(Modifier.fillMaxSize()) {
        CompositionLocalProvider(LocalSurfaceFocus provides outerFocus.copy(covered = outerFocus.covered || gitSheetVisible || asking)) {
        MissionContent(
            orchestratorId = controller.sessionId,
            // The listed row and the fallback are decoded already; decoding them again would turn "&amp;amp;" into "&".
            title = state.mission?.title?.let(::decodeEntities)?.takeIf { it.isNotBlank() } ?: listed?.takeUnless { it.untitled }?.title
                ?: state.title?.let(::decodeEntities)?.takeIf { it.isNotBlank() } ?: fallbackTitle ?: listed?.title,
            mission = state.mission,
            listed = listed,
            status = status,
            nowMs = now,
            tab = tab,
            onTab = { tab = it },
            waitOf = waitOf,
            onBack = guardedBack,
            onRetry = controller::retry,
            onPause = controller::stop,
            onResume = { onRefused -> controller.resume(MISSION_RESUME_TEXT, onRefused) },
            onOpenWorker = onOpenWorker,
            chat = {
                ChatScreen(
                    controller,
                    fallbackTitle,
                    guardedBack,
                    embedded = true,
                    onOpenSession = onOpenSession,
                    onOpenChanges = { tab = MissionTab.Changes },
                    onReconnect = onReconnect,
                    onOpenSettings = onOpenSettings,
                )
            },
            missingFolder = missingFolder,
            controls = controls,
            models = models,
            sessionSettings = state.settings,
            usagePercent = usagePercent,
            changes = {
                ChangesPane(
                    state = changes,
                    working = state.working || status != ChatStatus.Ready,
                    onRefresh = { controller.changes.refresh(manual = true) },
                    onCommit = controller.changes::commit,
                    onAction = onGitAction,
                    onOpenMenu = { gitActionsOpen = true },
                    modifier = Modifier.fillMaxSize(),
                )
            },
            files = {
                val marks = remember(changes.diff) { changes.diff?.let { GitMarks(it.unstagedFiles) } ?: GitMarks.None }
                FilesPane(files, marks, Modifier.fillMaxSize())
            },
            onReconnect = onReconnect,
        )
        }
        GitActionSheet(
            visible = gitSheetVisible,
            state = changes,
            working = state.working || status != ChatStatus.Ready,
            onAction = onGitAction,
            onDismiss = { gitActionsOpen = false },
        )
        LeaveWithEditSheet(
            files,
            onStay = {
                leaveHost?.cancel()
                tab = MissionTab.Files
            },
        )
    }
}

@Composable
fun MissionContent(
    orchestratorId: String,
    title: String?,
    mission: MissionSnapshot?,
    listed: MissionRow?,
    status: ChatStatus,
    nowMs: Long,
    tab: MissionTab,
    onTab: (MissionTab) -> Unit,
    waitOf: (workerSessionId: String) -> WorkerWait?,
    onBack: () -> Unit,
    onRetry: () -> Unit,
    onPause: () -> Unit,
    /** Sends the resume, false when it could not go out; a refusal later arrives at its callback. */
    onResume: (onRefused: (reason: String) -> Unit) -> Boolean,
    onOpenWorker: (WorkerRow) -> Unit,
    chat: @Composable () -> Unit,
    missingFolder: String? = null,
    /** Stop worker and Mission settings; without it neither shows. */
    controls: MissionControls? = null,
    /** For the settings sheet's model fields and Mission tab model badges. */
    models: List<ModelInfo> = emptyList(),
    sessionSettings: SessionSettings? = null,
    usagePercent: Int? = null,
    changes: (@Composable () -> Unit)? = null,
    files: (@Composable () -> Unit)? = null,
    onReconnect: (() -> Unit)? = null,
) {
    key(orchestratorId) {
        MissionContentBody(
            orchestratorId = orchestratorId,
            title = title,
            mission = mission,
            listed = listed,
            status = status,
            nowMs = nowMs,
            tab = tab,
            onTab = onTab,
            waitOf = waitOf,
            onBack = onBack,
            onRetry = onRetry,
            onPause = onPause,
            onResume = onResume,
            onOpenWorker = onOpenWorker,
            chat = chat,
            missingFolder = missingFolder,
            controls = controls,
            models = models,
            sessionSettings = sessionSettings,
            usagePercent = usagePercent,
            changes = changes,
            files = files,
            onReconnect = onReconnect,
        )
    }
}

@Composable
private fun MissionContentBody(
    orchestratorId: String,
    title: String?,
    mission: MissionSnapshot?,
    listed: MissionRow?,
    status: ChatStatus,
    nowMs: Long,
    tab: MissionTab,
    onTab: (MissionTab) -> Unit,
    waitOf: (workerSessionId: String) -> WorkerWait?,
    onBack: () -> Unit,
    onRetry: () -> Unit,
    onPause: () -> Unit,
    onResume: (onRefused: (reason: String) -> Unit) -> Boolean,
    onOpenWorker: (WorkerRow) -> Unit,
    chat: @Composable () -> Unit,
    missingFolder: String?,
    controls: MissionControls?,
    models: List<ModelInfo>,
    sessionSettings: SessionSettings?,
    usagePercent: Int?,
    changes: (@Composable () -> Unit)?,
    files: (@Composable () -> Unit)?,
    onReconnect: (() -> Unit)?,
) {
    val colors = FactoryTheme.colors
    val missionState = mission?.state?.takeIf { it != MissionState.Unknown } ?: listed?.state ?: MissionState.Unknown
    val total = mission?.features?.size ?: listed?.totalFeatures ?: 0
    val completed = mission?.features?.count { it.status == "completed" } ?: listed?.completedFeatures ?: 0
    val workers = mission?.let(::workerRows).orEmpty()
    val waiting = workers.count { waitOf(it.sessionId) != null }
    val ready = status == ChatStatus.Ready
    val gone = (status as? ChatStatus.Failed)?.gone == true
    val cwdPath = mission?.workingDirectory?.let(::shortPath) ?: listed?.workingDirectory?.let(::shortPath) ?: listed?.repository
    val elapsed = mission?.let { elapsedMs(listed?.elapsedMs, it, nowMs, listed?.fetchedAtMs) } ?: listed?.elapsedMs
    val elapsedText = activeTime(elapsed)
    // The orchestrator can run for a while before it reports a new state, so a sent resume holds until it does.
    var resumedAt by rememberSaveable { mutableStateOf<String?>(null) }
    var resumeError by rememberSaveable { mutableStateOf<String?>(null) }
    var failedAt by rememberSaveable { mutableStateOf<String?>(null) }
    val key = resumeKey(mission?.takeIf { it.state != MissionState.Unknown } ?: listed?.let { MissionSnapshot(it.state) })
    // A mark that moves on ends the hold and the failure shown for it, so a later pause that lands
    // on a mark seen before starts clean.
    LaunchedEffect(key) {
        if (resumedAt != key) resumedAt = null
        if (failedAt != key) resumeError = null
    }
    val resuming = key != null && key == resumedAt
    var sheet by rememberSaveable(stateSaver = MissionSheet.Saver) { mutableStateOf<MissionSheet?>(null) }
    val stopping = controls?.stopping?.collectAsState()?.value.orEmpty()
    val stopFailures = controls?.stopFailures?.collectAsState()?.value.orEmpty()
    val liveSettings = controls?.settings?.collectAsState()?.value?.settings
    val shownMissionSettings = liveSettings ?: sessionSettings?.missionSettings
    val parentFocus = LocalSurfaceFocus.current
    val sheetOpen = controls != null && sheet != null
    // Keeps the Chat tab's saveable state (including the composer draft) while switching tabs.
    val tabState = rememberSaveableStateHolder()
    Box(Modifier.fillMaxSize()) {
        CompositionLocalProvider(LocalSurfaceFocus provides SurfaceFocus(covered = parentFocus.covered || sheetOpen, autoFocusApprovals = false)) {
            Column(Modifier.fillMaxSize().background(colors.page).safeDrawingPadding()) {
                MissionDetailHeader(
                    title = title ?: stringResource(R.string.mission_label),
                    cwdPath = cwdPath,
                    onBack = onBack,
                    onOpenSettings = if (controls != null) { { sheet = MissionSheet.Settings } } else null,
                )
                if (gone || missingFolder != null || (resumeError != null && failedAt == key)) {
                    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        if (gone) BasicText(stringResource(R.string.mission_gone), style = FactoryTheme.type.caption.copy(color = colors.errorText))
                        missingFolder?.let {
                            BasicText(stringResource(R.string.mission_folder_gone, it), style = FactoryTheme.type.caption.copy(color = colors.errorText))
                        }
                        resumeError?.takeIf { failedAt == key }?.let {
                            BasicText(stringResource(R.string.mission_resume_failed, it).trim(), style = FactoryTheme.type.caption.copy(color = colors.errorText))
                        }
                    }
                }
                MissionMetricsStrip(
                    time = elapsedText,
                    progress = if (total > 0) "$completed/$total" else "–",
                    usage = usagePercent?.let { "$it%" },
                )
                Box(Modifier.fillMaxWidth().height(1.dp).background(colors.borderOuter))
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    MissionStatusBadge(missionState, resuming)
                    FeatureProgress(completed, total, Modifier.weight(1f))
                    when {
                        gone -> {}
                        canPause(missionState) -> FactoryButton(stringResource(R.string.mission_pause), onPause, style = ButtonStyle.Secondary, enabled = ready)
                        resuming -> FactoryButton(stringResource(R.string.mission_resuming), {}, enabled = false)
                        canResume(missionState) -> FactoryButton(
                            stringResource(R.string.mission_resume),
                            {
                                resumeError = null
                                val sentAt = key
                                val sent = onResume { reason ->
                                    resumedAt = null
                                    failedAt = sentAt
                                    resumeError = reason
                                }
                                if (sent) resumedAt = key
                            },
                            enabled = ready,
                        )
                    }
                }
                Box(Modifier.fillMaxWidth().height(1.dp).background(colors.borderOuter))
                val visibleTabs = remember(workers.size, tab) {
                    buildList {
                        add(MissionTab.Chat)
                        add(MissionTab.Mission)
                        add(MissionTab.Changes)
                        add(MissionTab.Files)
                        if (workers.isNotEmpty() || tab == MissionTab.Workers) add(MissionTab.Workers)
                    }
                }
                MissionTabs(visibleTabs, tab, waiting, onTab)
                if (tab == MissionTab.Chat) {
                    Box(Modifier.fillMaxWidth().weight(1f)) {
                        tabState.SaveableStateProvider(MissionTab.Chat.name) { chat() }
                    }
                    return@Column
                }
                StatusBanner(status, onRetry, onReconnect)
                Box(Modifier.fillMaxWidth().weight(1f)) {
                    when (tab) {
                        MissionTab.Mission -> MissionOverviewPane(
                            mission = mission,
                            orchestratorId = orchestratorId,
                            completed = completed,
                            total = total,
                            sessionSettings = sessionSettings,
                            missionSettings = shownMissionSettings,
                            models = models,
                            onEditModels = if (controls != null) { { sheet = MissionSheet.Settings } } else null,
                        )
                        MissionTab.Changes -> changes?.invoke() ?: EmptyPane(stringResource(R.string.mission_changes_unavailable))
                        MissionTab.Files -> files?.invoke() ?: EmptyPane(stringResource(R.string.mission_files_unavailable))
                        MissionTab.Workers -> WorkersPane(
                            machineId = controls?.machineId,
                            workers = workers,
                            waitOf = waitOf,
                            onOpen = onOpenWorker,
                            stopping = stopping,
                            stopFailures = stopFailures,
                            onStop = if (controls != null) { worker -> sheet = MissionSheet.StopWorker(worker.sessionId) } else null,
                        )
                        MissionTab.Chat -> {}
                    }
                }
            }
        }
        if (controls != null) {
            val settingsOpen = sheet == MissionSheet.Settings
            val stoppingWorker = (sheet as? MissionSheet.StopWorker)?.sessionId
            LaunchedEffect(settingsOpen, controls) { if (settingsOpen) controls.followSettings() }
            val settings by controls.settings.collectAsState()
            MissionSettingsSheet(
                settingsOpen,
                settings,
                models,
                onChange = { controls.change(it) },
                onDismiss = { if (sheet == MissionSheet.Settings) sheet = null },
            )
            StopWorkerSheet(
                visible = stoppingWorker != null,
                onConfirm = {
                    stoppingWorker?.let(controls::stopWorker)
                    if (sheet is MissionSheet.StopWorker) sheet = null
                },
                onDismiss = { if (sheet is MissionSheet.StopWorker) sheet = null },
            )
        }
    }
}

@Composable
private fun MissionDetailHeader(
    title: String,
    cwdPath: String?,
    onBack: () -> Unit,
    onOpenSettings: (() -> Unit)?,
) {
    val colors = FactoryTheme.colors
    val overline = buildString {
        append(stringResource(R.string.mission_overline_prefix))
        if (!cwdPath.isNullOrBlank()) {
            append(' ')
            append(cwdPath)
        }
    }
    Row(
        Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(start = 4.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(48.dp)
                .clickable(role = Role.Button, onClickLabel = stringResource(R.string.back), onClick = onBack),
            contentAlignment = Alignment.Center,
        ) {
            Image(
                painter = painterResource(R.drawable.ic_chevron_left),
                contentDescription = stringResource(R.string.back),
                modifier = Modifier.size(20.dp),
                colorFilter = ColorFilter.tint(colors.textSecondary),
            )
        }
        Column(Modifier.weight(1f).padding(end = 8.dp), verticalArrangement = Arrangement.spacedBy(1.dp)) {
            BasicText(
                text = overline,
                style = FactoryTheme.type.mono.copy(fontSize = 11.sp, letterSpacing = 0.5.sp, color = colors.textTertiary),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            BasicText(
                text = title,
                modifier = Modifier.semantics { heading() },
                style = FactoryTheme.type.title.copy(fontSize = 17.sp, fontWeight = FontWeight.SemiBold, color = colors.textPrimary),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (onOpenSettings != null) {
            val description = stringResource(R.string.mission_settings)
            Box(
                Modifier.size(48.dp).clickable(role = Role.Button, onClickLabel = description, onClick = onOpenSettings),
                contentAlignment = Alignment.Center,
            ) {
                Image(
                    painter = painterResource(R.drawable.ic_ellipsis),
                    contentDescription = description,
                    modifier = Modifier.size(20.dp),
                    colorFilter = ColorFilter.tint(colors.textSecondary),
                )
            }
        }
    }
}

@Composable
private fun MissionMetricsStrip(time: String?, progress: String, usage: String?) {
    val colors = FactoryTheme.colors
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        if (time != null) {
            MetricColumn(stringResource(R.string.mission_metric_time), time, Modifier.weight(1f))
        }
        MetricColumn(stringResource(R.string.mission_metric_progress), progress, Modifier.weight(1f))
        if (usage != null) {
            MetricColumn(stringResource(R.string.mission_metric_usage), usage, Modifier.weight(1f))
        }
    }
}

@Composable
private fun MetricColumn(label: String, value: String, modifier: Modifier = Modifier) {
    val colors = FactoryTheme.colors
    Column(modifier, verticalArrangement = Arrangement.spacedBy(2.dp)) {
        BasicText(
            text = label,
            style = FactoryTheme.type.mono.copy(fontSize = 11.sp, letterSpacing = 0.6.sp, color = colors.textTertiary),
            maxLines = 1,
        )
        BasicText(
            text = value,
            style = FactoryTheme.type.title.copy(fontSize = 20.sp, lineHeight = 24.sp, fontWeight = FontWeight.Medium, color = colors.textPrimary),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

private sealed interface MissionSheet {
    data object Settings : MissionSheet
    data class StopWorker(val sessionId: String) : MissionSheet

    companion object {
        val Saver = Saver<MissionSheet?, ArrayList<String>>(
            save = { sheet ->
                when (sheet) {
                    null -> arrayListOf()
                    Settings -> arrayListOf(SETTINGS)
                    is StopWorker -> arrayListOf(STOP_WORKER, sheet.sessionId)
                }
            },
            restore = { saved ->
                when (saved.firstOrNull()) {
                    SETTINGS -> Settings
                    STOP_WORKER -> saved.getOrNull(1)?.let(::StopWorker)
                    else -> null
                }
            },
        )

        private const val SETTINGS = "settings"
        private const val STOP_WORKER = "stop worker"
    }
}

@Composable
private fun StopWorkerSheet(visible: Boolean, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    val colors = FactoryTheme.colors
    BottomSheet(visible, onDismiss) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            BasicText(stringResource(R.string.mission_stop_title), style = FactoryTheme.type.title.copy(color = colors.textPrimary))
            BasicText(stringResource(R.string.mission_stop_body), style = FactoryTheme.type.ui.copy(color = colors.textSecondary))
            Row(Modifier.fillMaxWidth().padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)) {
                FactoryButton(stringResource(R.string.cancel), onDismiss, style = ButtonStyle.Secondary)
                FactoryButton(stringResource(R.string.mission_stop_worker), onConfirm)
            }
        }
    }
}

@Composable
private fun MissionTabs(
    tabs: List<MissionTab>,
    selected: MissionTab,
    waitingWorkers: Int,
    onSelect: (MissionTab) -> Unit,
) {
    val colors = FactoryTheme.colors
    Row(
        Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState())
            .selectableGroup()
            .padding(horizontal = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        tabs.forEach { tab ->
            val active = tab == selected
            val underlineColor = colors.accentFill
            Row(
                Modifier
                    .heightIn(min = 44.dp)
                    .selectable(selected = active, role = Role.Tab) { onSelect(tab) }
                    .drawBehind {
                        if (active) {
                            val stroke = 2.dp.toPx()
                            drawLine(
                                color = underlineColor,
                                start = Offset(10.dp.toPx(), size.height - stroke / 2f),
                                end = Offset(size.width - 10.dp.toPx(), size.height - stroke / 2f),
                                strokeWidth = stroke,
                            )
                        }
                    }
                    .padding(horizontal = 10.dp, vertical = 10.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                BasicText(
                    text = stringResource(
                        when (tab) {
                            MissionTab.Chat -> R.string.mission_tab_chat
                            MissionTab.Mission -> R.string.mission_tab_mission
                            MissionTab.Changes -> R.string.mission_tab_changes
                            MissionTab.Files -> R.string.mission_tab_files
                            MissionTab.Workers -> R.string.mission_tab_workers
                        },
                    ),
                    style = FactoryTheme.type.ui.copy(
                        fontSize = 14.sp,
                        fontWeight = if (active) FontWeight.Medium else FontWeight.Normal,
                        color = if (active) colors.textPrimary else colors.textSecondary,
                    ),
                    maxLines = 1,
                )
                if (tab == MissionTab.Workers && waitingWorkers > 0) StatusDot(colors.accentFill)
            }
        }
    }
    Box(Modifier.fillMaxWidth().height(1.dp).background(colors.borderOuter))
}

@Composable
private fun EmptyPane(text: String) {
    Box(Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
        BasicText(text, style = FactoryTheme.type.ui.copy(color = FactoryTheme.colors.textSecondary))
    }
}

private data class RoleModelSpec(
    val roleRes: Int,
    val modelId: String,
    val effort: String?,
    val editable: Boolean,
)

@Composable
private fun MissionOverviewPane(
    mission: MissionSnapshot?,
    orchestratorId: String,
    completed: Int,
    total: Int,
    sessionSettings: SessionSettings?,
    missionSettings: MissionSettings?,
    models: List<ModelInfo>,
    onEditModels: (() -> Unit)?,
) {
    val colors = FactoryTheme.colors
    val groups = groupFeatures(mission?.features.orEmpty())
    val logEntries = mission?.progressLog.orEmpty()
    val roleSpecs = remember(sessionSettings, missionSettings) {
        buildList {
            sessionSettings?.modelId?.takeIf { it.isNotBlank() }?.let {
                add(RoleModelSpec(R.string.mission_role_orchestrator, it, sessionSettings.reasoningEffort, editable = false))
            }
            missionSettings?.workerModel?.takeIf { it.isNotBlank() }?.let {
                add(RoleModelSpec(R.string.mission_role_worker, it, missionSettings.workerReasoningEffort, editable = true))
            }
            missionSettings?.validationWorkerModel?.takeIf { it.isNotBlank() }?.let {
                add(RoleModelSpec(R.string.mission_role_validator, it, missionSettings.validationWorkerReasoningEffort, editable = true))
            }
        }
    }
    LazyColumn(
        Modifier.fillMaxSize(),
        contentPadding = PaddingValues(bottom = 24.dp),
    ) {
        if (roleSpecs.isNotEmpty()) {
            item(key = "section_model") {
                Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    BasicText(
                        text = stringResource(R.string.mission_section_model),
                        style = FactoryTheme.type.caption.copy(fontSize = 13.sp, color = colors.textTertiary),
                    )
                    roleSpecs.forEach { spec ->
                        ModelRoleRow(spec, models, onEditModels.takeIf { spec.editable })
                    }
                }
                Box(Modifier.fillMaxWidth().height(1.dp).background(colors.borderOuter))
            }
        }
        item(key = "section_features_header") {
            Row(
                Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                BasicText(
                    text = stringResource(R.string.mission_section_features),
                    modifier = Modifier.weight(1f),
                    style = FactoryTheme.type.caption.copy(fontSize = 13.sp, color = colors.textTertiary),
                )
                BasicText(
                    text = "$completed/$total",
                    style = FactoryTheme.type.mono.copy(fontSize = 12.sp, color = colors.textTertiary),
                )
            }
        }
        if (groups.isEmpty()) {
            item(key = "features_empty") {
                BasicText(
                    text = stringResource(R.string.mission_no_features),
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                    style = FactoryTheme.type.ui.copy(color = colors.textSecondary),
                )
            }
        } else {
            for (group in groups) {
                if (group.milestone != "Unassigned" || groups.size > 1) {
                    item(key = "milestone_${group.milestone}") {
                        BasicText(
                            text = group.heading,
                            modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = if (group.number == 1) 4.dp else 14.dp, bottom = 4.dp),
                            style = FactoryTheme.type.caption.copy(fontWeight = FontWeight.Medium, color = colors.textSecondary),
                        )
                    }
                }
                items(group.features, key = { "feature_${it.id}" }) { feature ->
                    FeatureRow(feature, Modifier.padding(horizontal = 16.dp))
                }
            }
        }
        item(key = "section_log_divider") {
            Box(Modifier.fillMaxWidth().padding(top = 14.dp).height(1.dp).background(colors.borderOuter))
        }
        item(key = "section_log_header") {
            BasicText(
                text = stringResource(R.string.mission_section_progress_log),
                modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 8.dp),
                style = FactoryTheme.type.caption.copy(fontSize = 13.sp, color = colors.textTertiary),
            )
        }
        if (mission == null || logEntries.isEmpty()) {
            item(key = "log_empty") {
                BasicText(
                    text = stringResource(R.string.mission_no_log),
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                    style = FactoryTheme.type.ui.copy(color = colors.textSecondary),
                )
            }
        } else {
            items(logEntries.asReversed().withIndex().toList(), key = { (index, _) -> "log_${logEntries.size - index}" }) { (_, entry) ->
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 5.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    BasicText(
                        text = clockTime(entry.timestamp),
                        style = FactoryTheme.type.mono.copy(fontSize = 12.sp, color = colors.textTertiary),
                        maxLines = 1,
                    )
                    BasicText(
                        text = logLine(entry, mission, orchestratorId),
                        modifier = Modifier.weight(1f),
                        style = FactoryTheme.type.ui.copy(fontSize = 13.sp, lineHeight = 18.sp, color = colors.textSecondary),
                    )
                }
            }
        }
    }
}

@Composable
private fun ModelRoleRow(
    spec: RoleModelSpec,
    models: List<ModelInfo>,
    onEdit: (() -> Unit)?,
) {
    val colors = FactoryTheme.colors
    val badgeShape = RoundedCornerShape(6.dp)
    val supported = effortsFor(spec.modelId, models)
    val meter = spec.effort?.let { reasoningMeter(it, supported) }
    val rowModifier = Modifier
        .fillMaxWidth()
        .heightIn(min = 36.dp)
        .then(if (onEdit != null) Modifier.clickable(role = Role.Button, onClick = onEdit) else Modifier)
    Row(
        modifier = rowModifier,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        BasicText(
            text = stringResource(spec.roleRes),
            modifier = Modifier.weight(1f),
            style = FactoryTheme.type.ui.copy(fontSize = 14.sp, color = colors.textSecondary),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Row(
            Modifier
                .background(colors.surface, badgeShape)
                .border(1.dp, colors.borderInner, badgeShape)
                .padding(horizontal = 10.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            BasicText(
                text = modelLabel(spec.modelId, models),
                style = FactoryTheme.type.mono.copy(fontSize = 12.sp, color = colors.textPrimary),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (meter != null) {
                Bars(meter.active, meter.total)
            }
        }
    }
}

@Composable
private fun FeatureRow(feature: MissionFeature, modifier: Modifier = Modifier) {
    val colors = FactoryTheme.colors
    Row(
        modifier.fillMaxWidth().padding(vertical = 7.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.Top,
    ) {
        FeatureStatusIcon(feature.status, Modifier.padding(top = 2.dp))
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            BasicText(
                text = featureLabel(feature.id),
                style = FactoryTheme.type.ui.copy(
                    fontSize = 14.sp,
                    color = when (feature.status) {
                        "cancelled" -> colors.textTertiary
                        "pending" -> colors.textSecondary
                        else -> colors.textPrimary
                    },
                ),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (feature.description.isNotBlank()) {
                BasicText(
                    text = feature.description,
                    style = FactoryTheme.type.caption.copy(color = colors.textTertiary),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun FeatureStatusIcon(status: String, modifier: Modifier = Modifier) {
    val colors = FactoryTheme.colors
    val description = stringResource(
        when (status) {
            "completed" -> R.string.feature_completed
            "in_progress" -> R.string.feature_in_progress
            "cancelled" -> R.string.feature_cancelled
            else -> R.string.feature_pending
        },
    )
    Box(modifier.size(16.dp).semantics { contentDescription = description }, contentAlignment = Alignment.Center) {
        when (status) {
            "completed" -> Image(
                painterResource(R.drawable.ic_circle_check),
                null,
                Modifier.size(16.dp),
                colorFilter = ColorFilter.tint(colors.successText),
            )
            "cancelled" -> Image(
                painterResource(R.drawable.ic_x),
                null,
                Modifier.size(14.dp),
                colorFilter = ColorFilter.tint(colors.errorText),
            )
            "in_progress" -> {
                val ringColor = colors.accentFill
                Canvas(Modifier.size(15.dp)) {
                    drawCircle(
                        color = ringColor,
                        style = Stroke(
                            width = 1.6.dp.toPx(),
                            pathEffect = PathEffect.dashPathEffect(floatArrayOf(3.dp.toPx(), 2.5.dp.toPx())),
                        ),
                    )
                }
            }
            else -> Box(Modifier.size(14.dp).border(1.5.dp, colors.borderStrong, CircleShape))
        }
    }
}

private val TIME = DateTimeFormatter.ofPattern("HH:mm")

private fun clockTime(iso: String): String =
    epochMillis(iso)?.let { TIME.format(Instant.ofEpochMilli(it).atZone(ZoneId.systemDefault())) } ?: ""

@Composable
private fun WorkersPane(
    machineId: MachineId?,
    workers: List<WorkerRow>,
    waitOf: (String) -> WorkerWait?,
    onOpen: (WorkerRow) -> Unit,
    stopping: Set<SessionKey>,
    stopFailures: Map<SessionKey, String>,
    onStop: ((WorkerRow) -> Unit)?,
) {
    if (workers.isEmpty()) return EmptyPane(stringResource(R.string.mission_no_workers))
    val colors = FactoryTheme.colors
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(vertical = 8.dp)) {
        items(workers, key = { it.sessionId }) { worker ->
            val workerKey = machineId?.let { SessionKey(it, worker.sessionId) }
            Row(
                Modifier
                    .fillMaxWidth()
                    .heightIn(min = 52.dp)
                    .clickable(role = Role.Button) { onOpen(worker) }
                    .padding(horizontal = 16.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                val status = worker.status
                Column(Modifier.weight(1f)) {
                    BasicText(worker.name, style = FactoryTheme.type.ui.copy(color = colors.textPrimary))
                    worker.feature?.let {
                        BasicText(it, style = FactoryTheme.type.caption.copy(color = colors.textTertiary), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    if (status is WorkerStatus.Failed) {
                        failureText(status)?.let {
                            BasicText(it, style = FactoryTheme.type.caption.copy(color = colors.errorText), maxLines = 2, overflow = TextOverflow.Ellipsis)
                        }
                    }
                    if (canStop(worker) && workerKey != null) {
                        stopFailures[workerKey]?.let {
                            BasicText(stringResource(R.string.mission_stop_failed, it).trim(), style = FactoryTheme.type.caption.copy(color = colors.errorText), maxLines = 2, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
                Spacer(Modifier.width(8.dp))
                val wait = waitOf(worker.sessionId)
                val stoppingNow = canStop(worker) && workerKey != null && workerKey in stopping
                when {
                    stoppingNow -> Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
                        Spinner()
                        BasicText(stringResource(R.string.mission_worker_stopping), style = FactoryTheme.type.caption.copy(color = colors.textSecondary))
                    }
                    wait != null -> Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                        StatusDot(colors.accentFill)
                        BasicText(
                            stringResource(if (wait == WorkerWait.Approval) R.string.mission_needs_approval else R.string.mission_has_questions),
                            style = FactoryTheme.type.caption.copy(color = colors.accentText),
                        )
                    }
                    status == WorkerStatus.Running -> Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
                        Spinner()
                        BasicText(stringResource(R.string.mission_worker_running), style = FactoryTheme.type.caption.copy(color = colors.textSecondary))
                    }
                    status is WorkerStatus.Failed -> BasicText(
                        status.exitCode?.takeIf { it != 0 }?.let { stringResource(R.string.mission_worker_failed_exit, it) } ?: stringResource(R.string.mission_worker_failed),
                        style = FactoryTheme.type.caption.copy(color = colors.errorText),
                    )
                    else -> BasicText(stringResource(R.string.mission_worker_done), style = FactoryTheme.type.caption.copy(color = colors.textTertiary))
                }
                if (onStop != null && canStop(worker) && !stoppingNow) {
                    Spacer(Modifier.width(8.dp))
                    FactoryButton(stringResource(R.string.mission_stop_worker), { onStop(worker) }, style = ButtonStyle.Secondary)
                }
            }
        }
    }
}

/** The daemon's reason, else plain copy for its failure code. */
@Composable
private fun failureText(status: WorkerStatus.Failed): String? = status.reason ?: when (status.failureReason) {
    "unrecoverable_usage_402" -> stringResource(R.string.mission_worker_out_of_usage)
    "worker_exited_without_handoff" -> stringResource(R.string.mission_worker_no_handoff)
    else -> null
}
