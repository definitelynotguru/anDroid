package dev.parthd.android.home

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.parthd.android.R
import dev.parthd.android.StartNotice
import dev.parthd.android.debug.export.ExportState
import dev.parthd.android.machines.Kind
import dev.parthd.android.machines.MachineStatus
import dev.parthd.android.machines.MachineUi
import dev.parthd.android.sessions.ProjectGroup
import dev.parthd.android.sessions.SessionStatus
import dev.parthd.android.sessions.SessionSummary
import dev.parthd.android.sessions.SessionsState
import dev.parthd.android.sessions.relativeAge
import dev.parthd.android.ui.components.BottomSheet
import dev.parthd.android.ui.components.ButtonStyle
import dev.parthd.android.ui.components.FactoryButton
import dev.parthd.android.ui.components.PullToRefresh
import dev.parthd.android.ui.components.SectionLabel
import dev.parthd.android.ui.components.Spinner
import dev.parthd.android.ui.components.StatusDot
import dev.parthd.android.ui.theme.FactoryTheme
import kotlinx.coroutines.delay

@Composable
fun HomeScreen(
    machines: List<MachineUi>,
    loaded: Boolean,
    notice: String?,
    onMachine: (String) -> Unit,
    onWake: (String) -> Unit,
    onRetry: () -> Unit,
    exportState: ExportState,
    exportOpenUnhandled: Boolean,
    onExport: () -> Unit,
    onShareExport: (ExportState.Done) -> Unit,
    onOpenExport: (ExportState.Done) -> Unit,
    onDismissExport: () -> Unit,
    onShareDiagnostics: () -> Unit,
    onLogOut: () -> Unit,
    sessions: SessionsState,
    onSession: (SessionSummary) -> Unit,
    onNewSession: () -> Unit,
    sessionsUpdatedAt: Long? = null,
    refreshing: Boolean = false,
    onRefresh: () -> Unit = {},
    onMissions: () -> Unit = {},
    onAllSessions: () -> Unit = {},
    inboxCount: Int = 0,
    onInbox: () -> Unit = {},
    onSettings: () -> Unit = {},
    /** The session open beside Home, marked with the selected fill. */
    selected: (SessionSummary) -> Boolean = { false },
    startNotices: List<StartNotice> = emptyList(),
    onOpenStart: (StartNotice) -> Unit = {},
) {
    val colors = FactoryTheme.colors
    var confirmLogOut by rememberSaveable { mutableStateOf(false) }
    // The banner is transient, and a sheet over it should not leave it showing beneath the scrim.
    LaunchedEffect(exportState, exportOpenUnhandled, confirmLogOut) {
        if (exportState is ExportState.Done || exportState is ExportState.Failed) {
            if (!confirmLogOut) delay(EXPORT_BANNER_MILLIS)
            onDismissExport()
        }
    }
    Box(Modifier.fillMaxSize()) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(colors.page)
                .safeDrawingPadding()
                .padding(horizontal = 12.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(start = 4.dp, top = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                BasicText(
                    text = stringResource(R.string.app_name),
                    modifier = Modifier.weight(1f),
                    style = FactoryTheme.type.title.copy(color = colors.textPrimary),
                    maxLines = 1,
                )
                FactoryButton(stringResource(R.string.settings_title), onSettings, style = ButtonStyle.Text)
                FactoryButton(stringResource(R.string.home_log_out), { confirmLogOut = true }, style = ButtonStyle.Text)
            }
            // Pulled left by the text buttons' inner padding, so their labels line up with the title.
            Row(Modifier.offset(x = (-12).dp), verticalAlignment = Alignment.CenterVertically) {
                if (exportState == ExportState.Running) {
                    Row(Modifier.padding(start = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                        Spinner()
                        FactoryButton(stringResource(R.string.exporting), onExport, style = ButtonStyle.Text, enabled = false)
                    }
                } else {
                    FactoryButton(stringResource(R.string.export_logs), onExport, style = ButtonStyle.Text)
                }
                FactoryButton(stringResource(R.string.share_diagnostics), onShareDiagnostics, style = ButtonStyle.Text)
            }
            when (val export = exportState) {
                is ExportState.Done -> Row(
                    modifier = Modifier.fillMaxWidth().padding(start = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    BasicText(
                        text = stringResource(if (exportOpenUnhandled) R.string.export_no_handler else R.string.export_saved, export.displayName),
                        modifier = Modifier.weight(1f),
                        style = FactoryTheme.type.caption.copy(color = colors.textSecondary),
                    )
                    FactoryButton(stringResource(R.string.share), { onShareExport(export) }, style = ButtonStyle.Text)
                    FactoryButton(stringResource(R.string.open), { onOpenExport(export) }, style = ButtonStyle.Text)
                    FactoryButton(stringResource(R.string.export_dismiss), onDismissExport, style = ButtonStyle.Text)
                }
                is ExportState.Failed -> Row(
                    modifier = Modifier.fillMaxWidth().padding(start = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    BasicText(
                        text = stringResource(R.string.export_failed, export.message),
                        modifier = Modifier.weight(1f),
                        style = FactoryTheme.type.caption.copy(color = colors.errorText),
                    )
                    FactoryButton(stringResource(R.string.retry), onExport, style = ButtonStyle.Text)
                    FactoryButton(stringResource(R.string.export_dismiss), onDismissExport, style = ButtonStyle.Text)
                }
                else -> {}
            }
            val expanded = rememberSaveable { mutableStateOf(emptyList<String>()) }
            val now by produceState(System.currentTimeMillis() / 1000) {
                while (true) {
                    delay(AGE_TICK_MILLIS)
                    value = System.currentTimeMillis() / 1000
                }
            }
            val latest = (sessions as? SessionsState.Loaded)?.groups?.flatMap { it.sessions }?.maxByOrNull { it.updatedAt }
            PullToRefresh(refreshing, onRefresh, Modifier.fillMaxWidth().weight(1f)) {
                LazyColumn(Modifier.fillMaxWidth().weight(1f)) {
                    item(key = "inbox") { InboxRow(inboxCount, onInbox) }
                    if (latest != null) {
                        item(key = "resume label") {
                            SectionLabel(stringResource(R.string.home_resume), Modifier.padding(start = 4.dp, top = 16.dp, bottom = 6.dp))
                        }
                        item(key = "resume ${latest.machineId} ${latest.id}") {
                            SessionRow(latest, now, onClick = { onSession(latest) }, indent = false, selected = selected(latest))
                        }
                    }
                    item(key = "machines label") {
                        Row(
                            Modifier.fillMaxWidth().padding(start = 4.dp, end = 4.dp, top = 16.dp, bottom = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            SectionLabel(stringResource(R.string.home_machines), Modifier.weight(1f))
                            sessionsUpdatedAt?.let { updated ->
                                val age = relativeAge(now, updated / 1000)
                                BasicText(
                                    if (age == "now") stringResource(R.string.home_updated_now) else stringResource(R.string.home_updated_ago, age),
                                    style = FactoryTheme.type.caption.copy(color = colors.textTertiary),
                                )
                            }
                        }
                    }
                    if (notice != null) {
                        item(key = "notice") {
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(start = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                BasicText(notice, Modifier.weight(1f), style = FactoryTheme.type.caption.copy(color = colors.errorText))
                                FactoryButton(stringResource(R.string.retry), onRetry, style = ButtonStyle.Text)
                            }
                        }
                    }
                    items(startNotices, key = { "start ${it::class.simpleName}" }) { start ->
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(start = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            val text = when (start) {
                                is StartNotice.SessionFailed -> stringResource(R.string.new_session_failed, start.message)
                                is StartNotice.MissionFailed -> stringResource(R.string.mission_failed, start.message)
                                StartNotice.MissionNotReady -> stringResource(R.string.mission_not_ready)
                            }
                            BasicText(text, Modifier.weight(1f), style = FactoryTheme.type.caption.copy(color = colors.errorText))
                            FactoryButton(stringResource(R.string.open), { onOpenStart(start) }, style = ButtonStyle.Text)
                        }
                    }
                    when {
                        machines.isNotEmpty() -> items(machines, key = { "machine ${it.machine.id}" }) {
                            MachineRow(it, onClick = { onMachine(it.machine.id) }, onWake = { onWake(it.machine.id) })
                        }
                        !loaded && notice == null -> item(key = "machines loading") {
                            LoadingRow(stringResource(R.string.home_machines_loading))
                        }
                        loaded -> item(key = "machines empty") {
                            BasicText(
                                text = stringResource(R.string.home_machines_empty),
                                modifier = Modifier.padding(horizontal = 4.dp, vertical = 8.dp),
                                style = FactoryTheme.type.caption.copy(color = colors.textTertiary),
                            )
                        }
                    }
                    item(key = "projects label") {
                        // The text button's inner padding is pulled into the end margin, so its label lines up with the ages.
                        Row(Modifier.fillMaxWidth().padding(start = 4.dp, top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                            SectionLabel(stringResource(R.string.home_projects), Modifier.weight(1f))
                            FactoryButton(stringResource(R.string.home_all_sessions), onAllSessions, Modifier.offset(x = 12.dp), style = ButtonStyle.Text)
                            FactoryButton(stringResource(R.string.missions), onMissions, Modifier.offset(x = 12.dp), style = ButtonStyle.Text)
                        }
                    }
                    when (sessions) {
                        SessionsState.NoMachine -> item(key = "sessions empty") {
                            EmptySessions(title = null, body = stringResource(R.string.home_sessions_no_machine))
                        }
                        SessionsState.Loading -> item(key = "sessions loading") { LoadingRow(stringResource(R.string.home_sessions_loading)) }
                        is SessionsState.Loaded -> if (sessions.groups.isEmpty()) {
                            item(key = "sessions empty") {
                                EmptySessions(stringResource(R.string.home_empty_title), stringResource(R.string.home_empty_body))
                            }
                        } else {
                            for (group in sessions.groups) {
                                item(key = "project ${group.key}") { ProjectRow(group) }
                                val open = group.key in expanded.value
                                val shown = if (open) group.sessions else group.sessions.take(SESSIONS_PER_PROJECT)
                                items(shown, key = { "session ${group.machineId} ${it.id}" }) { session ->
                                    SessionRow(session, now, onClick = { onSession(session) }, selected = selected(session))
                                }
                                if (!open && group.sessions.size > SESSIONS_PER_PROJECT) {
                                    item(key = "more ${group.key}") {
                                        ShowMoreRow(onClick = { expanded.value = expanded.value + group.key })
                                    }
                                }
                            }
                        }
                    }
                }
            }
            FactoryButton(
                stringResource(R.string.new_session),
                onNewSession,
                modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                enabled = machines.any { it.status == MachineStatus.Online },
            )
        }
        LogOutSheet(
            visible = confirmLogOut,
            onConfirm = {
                confirmLogOut = false
                onLogOut()
            },
            onDismiss = { confirmLogOut = false },
        )
    }
}

/** Desktop's Inbox link, at the top as in its sidebar, with how many requests wait across machines. */
@Composable
private fun InboxRow(count: Int, onClick: () -> Unit) {
    val colors = FactoryTheme.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        BasicText(stringResource(R.string.inbox_title), Modifier.weight(1f), style = FactoryTheme.type.ui.copy(color = colors.textPrimary))
        if (count > 0) {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                StatusDot(colors.accentFill)
                BasicText(pluralStringResource(R.plurals.home_inbox_waiting, count, count), style = FactoryTheme.type.caption.copy(color = colors.accentText))
            }
        }
    }
}

@Composable
private fun LogOutSheet(visible: Boolean, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    val colors = FactoryTheme.colors
    BottomSheet(visible, onDismiss) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            BasicText(stringResource(R.string.home_log_out_title), style = FactoryTheme.type.title.copy(color = colors.textPrimary))
            BasicText(stringResource(R.string.home_log_out_body), style = FactoryTheme.type.ui.copy(color = colors.textSecondary))
            Row(
                Modifier.fillMaxWidth().padding(top = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
            ) {
                FactoryButton(stringResource(R.string.cancel), onDismiss, style = ButtonStyle.Secondary)
                FactoryButton(stringResource(R.string.home_log_out), onConfirm)
            }
        }
    }
}

/** Desktop's sidebar shows five sessions per project before "Show more". */
private const val SESSIONS_PER_PROJECT = 5
private const val AGE_TICK_MILLIS = 30_000L
private const val EXPORT_BANNER_MILLIS = 5_000L

@Composable
private fun LoadingRow(text: String) {
    Row(
        modifier = Modifier.heightIn(min = 48.dp).padding(start = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Spinner()
        BasicText(text, style = FactoryTheme.type.caption.copy(color = FactoryTheme.colors.textTertiary))
    }
}

@Composable
private fun EmptySessions(title: String?, body: String) {
    val colors = FactoryTheme.colors
    Column(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 48.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (title != null) {
            BasicText(title, style = FactoryTheme.type.title.copy(color = colors.textPrimary, textAlign = TextAlign.Center))
        }
        BasicText(body, style = FactoryTheme.type.ui.copy(color = colors.textSecondary, textAlign = TextAlign.Center))
    }
}

@Composable
private fun ProjectRow(group: ProjectGroup) {
    val colors = FactoryTheme.colors
    Row(
        modifier = Modifier.fillMaxWidth().heightIn(min = 36.dp).padding(horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Image(
            painter = painterResource(R.drawable.ic_folder),
            contentDescription = null,
            modifier = Modifier.size(14.dp),
            colorFilter = ColorFilter.tint(colors.textTertiary),
        )
        Spacer(Modifier.width(8.dp))
        BasicText(
            text = group.name ?: stringResource(R.string.home_no_folder),
            modifier = Modifier.weight(1f, fill = false),
            style = FactoryTheme.type.ui.copy(color = colors.textSecondary),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        group.machineName?.let {
            Spacer(Modifier.width(6.dp))
            BasicText(it, style = FactoryTheme.type.caption.copy(color = colors.textTertiary), maxLines = 1)
        }
    }
}

internal fun statusDotTag(session: SessionSummary) = "status dot ${session.machineId} ${session.id}"

@Composable
internal fun SessionRow(
    session: SessionSummary,
    nowSeconds: Long,
    onClick: () -> Unit,
    indent: Boolean = true,
    machine: String? = null,
    at: Long = session.updatedAt,
    selected: Boolean = false,
) {
    val colors = FactoryTheme.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 44.dp)
            .then(if (selected) Modifier.background(colors.selected, FactoryTheme.shapes.control).semantics { this.selected = true } else Modifier)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(start = if (indent) 26.dp else 4.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        BasicText(
            text = session.title,
            modifier = Modifier.weight(1f),
            style = FactoryTheme.type.ui.copy(color = colors.textPrimary),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        when (session.status) {
            SessionStatus.Working -> Row(Modifier.padding(start = 8.dp), horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
                Spinner()
                BasicText(stringResource(R.string.session_status_working), style = FactoryTheme.type.caption.copy(color = colors.textSecondary))
            }
            SessionStatus.WaitingForYou, SessionStatus.Unread -> Row(Modifier.padding(start = 8.dp), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                StatusDot(colors.accentFill, Modifier.testTag(statusDotTag(session)))
                BasicText(
                    stringResource(if (session.status == SessionStatus.Unread) R.string.session_status_unread else R.string.session_status_waiting),
                    style = FactoryTheme.type.caption.copy(color = colors.accentText),
                )
            }
            SessionStatus.Idle -> {}
            SessionStatus.Offline -> BasicText(
                stringResource(R.string.session_status_offline),
                Modifier.padding(start = 8.dp),
                style = FactoryTheme.type.caption.copy(color = colors.textTertiary),
            )
        }
        machine?.let {
            BasicText(it, Modifier.padding(start = 8.dp).widthIn(max = 120.dp), style = FactoryTheme.type.caption.copy(color = colors.textTertiary), maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        BasicText(
            text = relativeAge(nowSeconds, at),
            modifier = Modifier.padding(start = 8.dp).widthIn(min = 24.dp),
            style = FactoryTheme.type.mono.copy(color = colors.textTertiary, textAlign = TextAlign.End),
        )
    }
}

@Composable
private fun ShowMoreRow(onClick: () -> Unit) {
    BasicText(
        text = stringResource(R.string.home_show_more),
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 40.dp)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(start = 26.dp, end = 4.dp)
            .wrapContentHeight(Alignment.CenterVertically),
        style = FactoryTheme.type.caption.copy(color = FactoryTheme.colors.textTertiary),
    )
}

@Composable
fun KindBadge(kind: Kind) {
    val colors = FactoryTheme.colors
    BasicText(
        text = stringResource(if (kind == Kind.BYOM) R.string.machine_kind_byom else R.string.machine_kind_managed),
        modifier = Modifier
            .border(1.dp, colors.borderInner, FactoryTheme.shapes.control)
            .padding(horizontal = 4.dp, vertical = 1.dp),
        style = FactoryTheme.type.label.copy(color = colors.textSecondary),
    )
}

@Composable
fun statusColor(status: MachineStatus) = when (status) {
    MachineStatus.Online -> FactoryTheme.colors.successFill
    MachineStatus.Connecting -> FactoryTheme.colors.accentFill
    else -> FactoryTheme.colors.textTertiary
}

@Composable
fun statusText(status: MachineStatus) = stringResource(
    when (status) {
        MachineStatus.Online -> R.string.machine_status_online
        MachineStatus.Connecting -> R.string.machine_status_connecting
        MachineStatus.Offline, MachineStatus.Unreachable -> R.string.machine_status_offline
        MachineStatus.Paused -> R.string.machine_status_paused
        MachineStatus.AuthRejected -> R.string.machine_status_auth_rejected
    },
)

@Composable
private fun MachineRow(ui: MachineUi, onClick: () -> Unit, onWake: () -> Unit) {
    val colors = FactoryTheme.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 52.dp)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        StatusDot(statusColor(ui.status))
        Spacer(Modifier.width(10.dp))
        BasicText(
            text = ui.machine.name,
            modifier = Modifier.weight(1f, fill = false),
            style = FactoryTheme.type.ui.copy(color = colors.textPrimary),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Spacer(Modifier.width(8.dp))
        KindBadge(ui.machine.kind)
        Spacer(Modifier.weight(1f).width(8.dp))
        when {
            ui.waking -> Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                Spinner()
                BasicText(stringResource(R.string.machine_waking), style = FactoryTheme.type.caption.copy(color = colors.textSecondary))
            }
            ui.canWake -> FactoryButton(stringResource(R.string.machine_wake), onWake, style = ButtonStyle.Secondary)
            else -> BasicText(
                text = statusText(ui.status),
                style = FactoryTheme.type.caption.copy(
                    color = if (ui.status == MachineStatus.AuthRejected) colors.errorText else colors.textTertiary,
                ),
            )
        }
    }
}
