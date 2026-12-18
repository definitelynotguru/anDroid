package dev.parthd.android.missions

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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ColorFilter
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
import dev.parthd.android.chat.ChatController
import dev.parthd.android.chat.ChatScreen
import dev.parthd.android.chat.ChatStatus
import dev.parthd.android.chat.Forked
import dev.parthd.android.chat.StatusBanner
import dev.parthd.android.ui.components.BottomSheet
import dev.parthd.android.ui.components.ButtonStyle
import dev.parthd.android.ui.components.FactoryButton
import dev.parthd.android.ui.components.LocalSurfaceFocus
import dev.parthd.android.ui.components.SectionLabel
import dev.parthd.android.ui.components.Spinner
import dev.parthd.android.ui.components.SurfaceFocus
import dev.parthd.android.ui.components.StatusDot
import dev.parthd.android.ui.theme.FactoryTheme
import dev.parthd.protocol.MissionFeature
import dev.parthd.protocol.MissionSnapshot
import dev.parthd.protocol.MissionState
import dev.parthd.protocol.ModelInfo
import kotlinx.coroutines.delay
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

enum class MissionTab { Chat, Features, Log, Workers }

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
) {
    key(controller.machineId, controller.sessionId) {
        MissionScreenBody(controller, listed, fallbackTitle, waitOf, onBack, onOpenWorker, controls, onOpenSession)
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
) {
    val state by controller.state.collectAsStateWithLifecycle()
    val models by controller.models.collectAsStateWithLifecycle()
    val status by controller.status.collectAsStateWithLifecycle()
    val missingFolder by controller.missingFolder.collectAsStateWithLifecycle()
    var tab by rememberSaveable { mutableStateOf(MissionTab.Chat) }
    val now by produceState(System.currentTimeMillis()) {
        while (true) {
            delay(30_000)
            value = System.currentTimeMillis()
        }
    }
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
        onBack = onBack,
        onRetry = controller::retry,
        onPause = controller::stop,
        onResume = { onRefused -> controller.resume(MISSION_RESUME_TEXT, onRefused) },
        onOpenWorker = onOpenWorker,
        chat = { ChatScreen(controller, fallbackTitle, onBack, embedded = true, onOpenSession = onOpenSession) },
        missingFolder = missingFolder,
        controls = controls,
        models = models,
    )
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
    /** For the settings sheet's model fields. */
    models: List<ModelInfo> = emptyList(),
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
) {
    val colors = FactoryTheme.colors
    val missionState = mission?.state?.takeIf { it != MissionState.Unknown } ?: listed?.state ?: MissionState.Unknown
    val total = mission?.features?.size ?: listed?.totalFeatures ?: 0
    val completed = mission?.features?.count { it.status == "completed" } ?: listed?.completedFeatures ?: 0
    val workers = mission?.let(::workerRows).orEmpty()
    val waiting = workers.count { waitOf(it.sessionId) != null }
    val ready = status == ChatStatus.Ready
    val gone = (status as? ChatStatus.Failed)?.gone == true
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
    val parentFocus = LocalSurfaceFocus.current
    val sheetOpen = controls != null && sheet != null
    Box(Modifier.fillMaxSize()) {
        CompositionLocalProvider(LocalSurfaceFocus provides SurfaceFocus(covered = parentFocus.covered || sheetOpen, autoFocusApprovals = false)) {
        Column(Modifier.fillMaxSize().background(colors.page).safeDrawingPadding()) {
            MissionTopBar(title ?: stringResource(R.string.mission_label), onBack) {
                if (controls != null) SettingsButton { sheet = MissionSheet.Settings }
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
            Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                if (gone) BasicText(stringResource(R.string.mission_gone), style = FactoryTheme.type.caption.copy(color = colors.errorText))
                missingFolder?.let {
                    BasicText(stringResource(R.string.mission_folder_gone, it), style = FactoryTheme.type.caption.copy(color = colors.errorText))
                }
                resumeError?.takeIf { failedAt == key }?.let {
                    BasicText(stringResource(R.string.mission_resume_failed, it).trim(), style = FactoryTheme.type.caption.copy(color = colors.errorText))
                }
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    SectionLabel(stringResource(R.string.mission_label))
                    if (resuming) ResumingChip() else StateChip(missionState)
                    Spacer(Modifier.weight(1f))
                    val elapsed = mission?.let { elapsedMs(listed?.elapsedMs, it, nowMs, listed?.fetchedAtMs) } ?: listed?.elapsedMs
                    activeTime(elapsed)?.let {
                        BasicText(stringResource(R.string.mission_active_time, it), style = FactoryTheme.type.mono.copy(color = colors.textSecondary))
                    }
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    FeatureProgress(completed, total, Modifier.weight(1f))
                    Spacer(Modifier.width(8.dp))
                    BasicText(pluralStringResource(R.plurals.mission_features_count, total, completed, total), style = FactoryTheme.type.mono.copy(color = colors.textSecondary))
                }
            }
            MissionTabs(tab, waiting, onTab)
            if (tab == MissionTab.Chat) {
                Box(Modifier.fillMaxWidth().weight(1f)) { chat() }
                return@Column
            }
            StatusBanner(status, onRetry)
            Box(Modifier.fillMaxWidth().weight(1f)) {
                when (tab) {
                    MissionTab.Features -> FeaturesPane(mission?.features.orEmpty())
                    MissionTab.Log -> LogPane(mission, orchestratorId)
                    MissionTab.Workers -> WorkersPane(
                        workers,
                        waitOf,
                        onOpenWorker,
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
private fun SettingsButton(onClick: () -> Unit) {
    val description = stringResource(R.string.mission_settings)
    Box(
        Modifier.size(48.dp).clickable(role = Role.Button, onClickLabel = description, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Image(
            painter = painterResource(R.drawable.ic_wrench),
            contentDescription = description,
            modifier = Modifier.size(18.dp),
            colorFilter = ColorFilter.tint(FactoryTheme.colors.textSecondary),
        )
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
private fun MissionTabs(selected: MissionTab, waitingWorkers: Int, onSelect: (MissionTab) -> Unit) {
    val colors = FactoryTheme.colors
    Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 0.dp).padding(top = 4.dp)) {
        MissionTab.entries.forEach { tab ->
            val active = tab == selected
            Column(
                Modifier
                    .width(IntrinsicSize.Max)
                    .heightIn(min = 40.dp)
                    .clickable(role = Role.Tab) { onSelect(tab) }
                    .padding(horizontal = 8.dp),
                verticalArrangement = Arrangement.Bottom,
            ) {
                Row(Modifier.padding(vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                    BasicText(
                        stringResource(
                            when (tab) {
                                MissionTab.Chat -> R.string.mission_tab_chat
                                MissionTab.Features -> R.string.mission_tab_features
                                MissionTab.Log -> R.string.mission_tab_log
                                MissionTab.Workers -> R.string.mission_tab_workers
                            },
                        ),
                        style = FactoryTheme.type.ui.copy(color = if (active) colors.textPrimary else colors.textSecondary),
                    )
                    if (tab == MissionTab.Workers && waitingWorkers > 0) StatusDot(colors.accentFill)
                }
                Box(Modifier.align(Alignment.CenterHorizontally).fillMaxWidth().height(2.dp).background(if (active) colors.accentFill else colors.page))
            }
        }
    }
    Box(Modifier.fillMaxWidth().height(1.dp).background(colors.borderInner))
}

@Composable
private fun EmptyPane(text: String) {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        BasicText(text, style = FactoryTheme.type.ui.copy(color = FactoryTheme.colors.textSecondary))
    }
}

@Composable
private fun FeaturesPane(features: List<MissionFeature>) {
    val groups = groupFeatures(features)
    if (groups.isEmpty()) return EmptyPane(stringResource(R.string.mission_no_features))
    val colors = FactoryTheme.colors
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp)) {
        for (group in groups) {
            item(key = "milestone ${group.milestone}") {
                BasicText(
                    group.heading,
                    Modifier.padding(top = if (group.number == 1) 0.dp else 16.dp, bottom = 6.dp),
                    style = FactoryTheme.type.ui.copy(color = colors.textPrimary),
                )
            }
            items(group.features, key = { "feature ${it.id}" }) { FeatureRow(it) }
        }
    }
}

@Composable
private fun FeatureRow(feature: MissionFeature) {
    val colors = FactoryTheme.colors
    Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        FeatureStatusIcon(feature.status, Modifier.padding(top = 3.dp))
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            BasicText(
                featureLabel(feature.id),
                style = FactoryTheme.type.ui.copy(color = if (feature.status == "cancelled") colors.textTertiary else colors.textPrimary),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (feature.description.isNotBlank()) {
                BasicText(
                    feature.description,
                    style = FactoryTheme.type.caption.copy(color = colors.textSecondary),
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
    Box(modifier.size(14.dp).semantics { contentDescription = description }, contentAlignment = Alignment.Center) {
        when (status) {
            "completed" -> Image(painterResource(R.drawable.ic_check), null, Modifier.size(14.dp), colorFilter = ColorFilter.tint(colors.successText))
            "cancelled" -> Image(painterResource(R.drawable.ic_x), null, Modifier.size(14.dp), colorFilter = ColorFilter.tint(colors.errorText))
            "in_progress" -> StatusDot(colors.warningFill)
            else -> Box(Modifier.size(8.dp).border(1.dp, colors.borderStrong, CircleShape))
        }
    }
}

private val TIME = DateTimeFormatter.ofPattern("HH:mm")

private fun clockTime(iso: String): String =
    epochMillis(iso)?.let { TIME.format(Instant.ofEpochMilli(it).atZone(ZoneId.systemDefault())) } ?: ""

@Composable
private fun LogPane(mission: MissionSnapshot?, orchestratorId: String) {
    val entries = mission?.progressLog.orEmpty()
    if (mission == null || entries.isEmpty()) return EmptyPane(stringResource(R.string.mission_no_log))
    val colors = FactoryTheme.colors
    // Reversed so the newest line is in view on open, as a chat would be.
    LazyColumn(Modifier.fillMaxSize(), reverseLayout = true, contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp)) {
        items(entries.asReversed().withIndex().toList(), key = { (index, _) -> entries.size - index }) { (_, entry) ->
            Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                BasicText(clockTime(entry.timestamp), style = FactoryTheme.type.mono.copy(color = colors.textTertiary))
                BasicText(logLine(entry, mission, orchestratorId), Modifier.weight(1f), style = FactoryTheme.type.caption.copy(color = colors.textSecondary))
            }
        }
    }
}

@Composable
private fun WorkersPane(
    workers: List<WorkerRow>,
    waitOf: (String) -> WorkerWait?,
    onOpen: (WorkerRow) -> Unit,
    stopping: Set<String>,
    stopFailures: Map<String, String>,
    onStop: ((WorkerRow) -> Unit)?,
) {
    if (workers.isEmpty()) return EmptyPane(stringResource(R.string.mission_no_workers))
    val colors = FactoryTheme.colors
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(vertical = 8.dp)) {
        items(workers, key = { it.sessionId }) { worker ->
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
                    if (canStop(worker)) {
                        stopFailures[worker.sessionId]?.let {
                            BasicText(stringResource(R.string.mission_stop_failed, it).trim(), style = FactoryTheme.type.caption.copy(color = colors.errorText), maxLines = 2, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
                Spacer(Modifier.width(8.dp))
                val wait = waitOf(worker.sessionId)
                val stoppingNow = canStop(worker) && worker.sessionId in stopping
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
