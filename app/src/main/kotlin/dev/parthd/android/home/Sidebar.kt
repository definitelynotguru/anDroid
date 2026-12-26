package dev.parthd.android.home

import android.content.ClipData
import androidx.annotation.DrawableRes
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.text.input.setTextAndSelectAll
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.coerceIn
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.parthd.android.MachineId
import dev.parthd.android.OpenSession
import dev.parthd.android.R
import dev.parthd.android.SessionKey
import dev.parthd.android.SidebarToggle
import dev.parthd.android.chat.ArchiveConfirm
import dev.parthd.android.chat.ChatController
import dev.parthd.android.chat.RenameSession
import dev.parthd.android.chat.clipSafeText
import dev.parthd.android.cloud.CloudState
import dev.parthd.android.machines.MachineStatus
import dev.parthd.android.machines.MachineUi
import dev.parthd.android.sessions.ProjectGroup
import dev.parthd.android.sessions.SessionStatus
import dev.parthd.android.sessions.SessionSummary
import dev.parthd.android.sessions.SessionsState
import dev.parthd.android.sessions.relativeAge
import dev.parthd.android.ui.components.BottomSheet
import dev.parthd.android.ui.components.PullToRefresh
import dev.parthd.android.ui.components.SectionLabel
import dev.parthd.android.ui.components.Spinner
import dev.parthd.android.ui.components.StatusDot
import dev.parthd.android.ui.theme.FactoryTheme
import dev.parthd.android.workstreams.WORKSTREAMS_SECTION_TAG
import dev.parthd.android.workstreams.symbolIcon
import dev.parthd.android.workstreams.working
import dev.parthd.protocol.ArchiveSessionParams
import dev.parthd.protocol.DaemonMethods
import dev.parthd.protocol.ReadyStretch
import dev.parthd.protocol.RenameSessionParams
import dev.parthd.protocol.RpcOutcome
import dev.parthd.protocol.Workstream
import dev.parthd.protocol.callOutcome
import dev.parthd.protocol.describeFailure
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

@Immutable
internal data class Account(val name: String) {
    val initial: String get() = name.firstOrNull { it.isLetterOrDigit() }?.uppercase() ?: "?"
}

internal sealed interface Connection {
    data class One(val machine: String) : Connection
    data class Many(val count: Int) : Connection
    data object Connecting : Connection
    data object Offline : Connection
    data object NoComputers : Connection
}

internal fun connectionOf(machines: List<MachineUi>, loaded: Boolean): Connection {
    val online = machines.filter { it.status == MachineStatus.Online }
    return when {
        online.size == 1 -> Connection.One(online[0].machine.name)
        online.size > 1 -> Connection.Many(online.size)
        machines.any { it.status == MachineStatus.Connecting || it.waking } -> Connection.Connecting
        machines.isNotEmpty() -> Connection.Offline
        loaded -> Connection.NoComputers
        else -> Connection.Connecting
    }
}

@Composable
internal fun connectionText(connection: Connection): String = when (connection) {
    is Connection.One -> stringResource(R.string.account_connected_to, connection.machine)
    is Connection.Many -> pluralStringResource(R.plurals.account_connected_many, connection.count, connection.count)
    Connection.Connecting -> stringResource(R.string.machine_status_connecting)
    Connection.Offline -> stringResource(R.string.session_status_offline)
    Connection.NoComputers -> stringResource(R.string.account_no_computers)
}

internal const val ACCOUNT_FOOTER_TAG = "account footer"

internal fun projectTag(group: ProjectGroup) = "project ${group.key}"

internal fun sessionRowKey(machineId: MachineId, sessionId: String) = "session ${machineId.value} $sessionId"

@Composable
internal fun Sidebar(
    sessions: SessionsState,
    account: Account,
    connection: Connection,
    inboxCount: Int,
    onToggle: () -> Unit,
    onNewSession: () -> Unit,
    onSearch: () -> Unit,
    onMissions: () -> Unit,
    onInbox: () -> Unit,
    onSession: (SessionSummary) -> Unit,
    onAccount: () -> Unit,
    onSettings: () -> Unit,
    selected: (SessionSummary) -> Boolean = { false },
    refreshing: Boolean = false,
    onRefresh: () -> Unit = {},
    workstreams: CloudState<List<Workstream>>? = null,
    onWorkstream: (Workstream) -> Unit = {},
    selectedWorkstream: String? = null,
    onAutomations: () -> Unit = {},
    selectedAutomations: Boolean = false,
    onSessionLongPress: ((SessionSummary) -> Unit)? = null,
) {
    val colors = FactoryTheme.colors
    var more by rememberSaveable { mutableStateOf(false) }
    val now by produceState(System.currentTimeMillis() / 1000) {
        while (true) {
            delay(AGE_TICK_MILLIS)
            value = System.currentTimeMillis() / 1000
        }
    }
    val collapsed = rememberSaveable { mutableStateOf(emptyList<String>()) }
    val expanded = rememberSaveable { mutableStateOf(emptyList<String>()) }
    val list = rememberLazyListState()
    val topProject = (sessions as? SessionsState.Loaded)?.groups?.firstOrNull()?.key
    // Keyed rows anchor on the old first row, so a project that moves to the top would land offscreen above a list at its top.
    // A drag at the top is left alone, since the request stops it.
    DisposableEffect(topProject) {
        if (!list.isScrollInProgress && list.firstVisibleItemIndex == 0 && list.firstVisibleItemScrollOffset == 0) list.requestScrollToItem(0)
        onDispose {}
    }
    val navRows = @Composable {
        Column(Modifier.padding(horizontal = 6.dp, vertical = 4.dp)) {
            NavRow(R.drawable.ic_plus, stringResource(R.string.sidebar_new_session), onNewSession)
            NavRow(R.drawable.ic_arrow_right_left, stringResource(R.string.sidebar_automations), onAutomations, selected = selectedAutomations)
            NavRow(R.drawable.ic_search, stringResource(R.string.sidebar_search), onSearch)
            NavRow(
                R.drawable.ic_ellipsis,
                stringResource(R.string.sidebar_more),
                { more = !more },
                dim = true,
                expanded = more,
                trailing = if (inboxCount > 0 && !more) ({ StatusDot(colors.accentFill) }) else null,
            )
            if (more) {
                NavRow(R.drawable.ic_flag, stringResource(R.string.missions_title), onMissions)
                NavRow(
                    R.drawable.ic_inbox,
                    stringResource(R.string.inbox_title),
                    onInbox,
                    trailing = if (inboxCount > 0) {
                        {
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                                StatusDot(colors.accentFill)
                                BasicText(pluralStringResource(R.plurals.home_inbox_waiting, inboxCount, inboxCount), style = FactoryTheme.type.caption.copy(color = colors.accentText))
                            }
                        }
                    } else {
                        null
                    },
                )
            }
        }
    }
    val projectsHeader = @Composable {
        Row(Modifier.fillMaxWidth().padding(start = 16.dp, top = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            SectionLabel(stringResource(R.string.home_projects), Modifier.weight(1f))
            val filter = stringResource(R.string.sidebar_filter)
            Box(
                Modifier.size(40.dp).clickable(role = Role.Button, onClickLabel = filter, onClick = onSearch).semantics { contentDescription = filter },
                contentAlignment = Alignment.Center,
            ) {
                Image(painterResource(R.drawable.ic_list_filter), null, Modifier.size(14.dp), colorFilter = ColorFilter.tint(colors.textTertiary))
            }
        }
    }
    val projectRows = buildList {
        when (sessions) {
            SessionsState.NoMachine -> add(keyed("sessions empty") { Note(stringResource(R.string.home_sessions_no_machine)) })
            SessionsState.Loading -> add(keyed("sessions loading") { LoadingRow(stringResource(R.string.home_sessions_loading)) })
            is SessionsState.Loaded -> if (sessions.groups.isEmpty()) {
                add(keyed("sessions empty") { Note(stringResource(R.string.home_empty_body)) })
            } else {
                for (group in sessions.groups) {
                    val open = group.key !in collapsed.value
                    add(
                        keyed("project ${group.key}") {
                            ProjectRow(group, open) { collapsed.value = if (open) collapsed.value + group.key else collapsed.value - group.key }
                        },
                    )
                    if (!open) continue
                    val all = group.key in expanded.value
                    val shown = if (all) group.sessions else group.sessions.take(SESSIONS_PER_PROJECT)
                    for (session in shown) {
                        add(
                            keyed(sessionRowKey(session.machineId, session.id)) {
                                SidebarSessionRow(
                                    session = session,
                                    nowSeconds = now,
                                    selected = selected(session),
                                    onLongClick = onSessionLongPress?.let { handler -> { handler(session) } },
                                    onClick = { onSession(session) },
                                )
                            },
                        )
                    }
                    if (!all && group.sessions.size > SESSIONS_PER_PROJECT) {
                        add(keyed("more ${group.key}") { ShowMoreRow { expanded.value = expanded.value + group.key } })
                    }
                }
            }
        }
    }
    Column(
        Modifier
            .fillMaxSize()
            .background(colors.surface)
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Vertical + WindowInsetsSides.Start)),
    ) {
        Row(Modifier.fillMaxWidth().height(48.dp).padding(start = 14.dp), verticalAlignment = Alignment.CenterVertically) {
            Image(painterResource(R.drawable.ic_factory_mark), null, Modifier.size(18.dp), colorFilter = ColorFilter.tint(colors.textSecondary))
            Spacer(Modifier.weight(1f))
            SidebarToggle(onToggle)
        }
        BoxWithConstraints(Modifier.fillMaxWidth().weight(1f)) {
            if (maxHeight < SHORT_BODY_HEIGHT) {
                PullToRefresh(refreshing, onRefresh, Modifier.fillMaxSize()) {
                    Column(Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState())) {
                        navRows()
                        if (workstreams != null) WorkstreamsSection(workstreams, now, selectedWorkstream, onWorkstream, rowsHeight = null)
                        projectsHeader()
                        Column(Modifier.padding(horizontal = 6.dp)) {
                            for ((key, row) in projectRows) key(key) { row() }
                        }
                    }
                }
            } else {
                Column(Modifier.fillMaxSize()) {
                    navRows()
                    BoxWithConstraints(Modifier.fillMaxWidth().weight(1f)) {
                        val rowsHeight = ((maxHeight - SECTION_HEADERS_HEIGHT) / 2).coerceIn(0.dp, WORKSTREAMS_MAX_HEIGHT)
                        Column(Modifier.fillMaxSize()) {
                            if (workstreams != null) WorkstreamsSection(workstreams, now, selectedWorkstream, onWorkstream, rowsHeight)
                            projectsHeader()
                            PullToRefresh(refreshing, onRefresh, Modifier.fillMaxWidth().weight(1f)) {
                                LazyColumn(Modifier.fillMaxWidth().weight(1f).padding(horizontal = 6.dp), state = list) {
                                    for ((key, row) in projectRows) item(key = key) { row() }
                                }
                            }
                        }
                    }
                }
            }
        }
        AccountFooter(account, connection, onAccount, onSettings)
    }
}

private fun keyed(key: String, row: @Composable () -> Unit) = key to row

@Composable
private fun WorkstreamsSection(
    workstreams: CloudState<List<Workstream>>,
    nowSeconds: Long,
    selected: String?,
    onWorkstream: (Workstream) -> Unit,
    rowsHeight: Dp?,
) {
    val colors = FactoryTheme.colors
    Row(
        Modifier.fillMaxWidth().heightIn(min = 40.dp).padding(start = 16.dp, top = 12.dp).testTag(WORKSTREAMS_SECTION_TAG),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        SectionLabel(stringResource(R.string.workstreams_title))
        Spacer(Modifier.width(8.dp))
        BasicText(
            stringResource(R.string.workstreams_beta),
            Modifier.border(1.dp, colors.borderInner, FactoryTheme.shapes.surface).padding(horizontal = 5.dp),
            style = FactoryTheme.type.label.copy(color = colors.textSecondary, fontSize = 10.sp),
        )
    }
    val scroll = rememberScrollState()
    Column(Modifier.fillMaxWidth().then(if (rowsHeight != null) Modifier.heightIn(max = rowsHeight).verticalScroll(scroll) else Modifier).padding(horizontal = 6.dp)) {
        when (workstreams) {
            CloudState.Loading -> LoadingRow(stringResource(R.string.workstreams_loading))
            CloudState.Failed -> Note(stringResource(R.string.workstreams_failed))
            is CloudState.Loaded -> if (workstreams.value.isEmpty()) {
                Note(stringResource(R.string.workstreams_empty))
            } else {
                for (workstream in workstreams.value) {
                    key(workstream.id) { WorkstreamRow(workstream, nowSeconds, workstream.id == selected) { onWorkstream(workstream) } }
                }
            }
        }
    }
}

@Composable
private fun WorkstreamRow(workstream: Workstream, nowSeconds: Long, selected: Boolean, onClick: () -> Unit) {
    val colors = FactoryTheme.colors
    val orchestrator = workstream.orchestrator
    val working = orchestrator.working
    val workingLabel = stringResource(R.string.session_status_working)
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 40.dp)
            .then(if (selected) Modifier.background(colors.selected, FactoryTheme.shapes.surface).semantics { this.selected = true } else Modifier)
            .clickable(role = Role.Button, onClick = onClick)
            .then(if (working) Modifier.semantics { stateDescription = workingLabel } else Modifier)
            .padding(horizontal = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Image(painterResource(symbolIcon(workstream.settings.symbol)), null, Modifier.size(14.dp), colorFilter = ColorFilter.tint(colors.textTertiary))
        Spacer(Modifier.width(10.dp))
        BasicText(
            workstream.title?.value ?: stringResource(R.string.workstream_untitled),
            Modifier.weight(1f),
            style = FactoryTheme.type.ui.copy(color = if (selected) colors.textPrimary else colors.textSecondary),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (working) Spinner(Modifier.padding(start = 8.dp))
        val agents = workstream.agents.size
        BasicText(
            pluralStringResource(R.plurals.workstream_agents, agents, agents),
            Modifier.padding(start = 8.dp),
            style = FactoryTheme.type.label.copy(color = colors.textTertiary),
        )
        orchestrator.updatedAt?.let {
            BasicText(
                relativeAge(nowSeconds, it / 1000),
                Modifier.padding(start = 8.dp).widthIn(min = 20.dp),
                style = FactoryTheme.type.label.copy(color = colors.textTertiary, textAlign = TextAlign.End),
            )
        }
    }
}

@Composable
private fun NavRow(
    icon: Int,
    label: String,
    onClick: () -> Unit,
    dim: Boolean = false,
    selected: Boolean = false,
    expanded: Boolean? = null,
    trailing: (@Composable () -> Unit)? = null,
) {
    val colors = FactoryTheme.colors
    val tint = when {
        selected -> colors.textPrimary
        dim -> colors.textTertiary
        else -> colors.textSecondary
    }
    val state = expanded?.let { stringResource(if (it) R.string.sidebar_expanded else R.string.sidebar_collapsed) }
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 40.dp)
            .then(if (selected) Modifier.background(colors.selected, FactoryTheme.shapes.surface).semantics { this.selected = true } else Modifier)
            .clickable(role = Role.Button, onClick = onClick)
            .then(if (state != null) Modifier.semantics { stateDescription = state } else Modifier)
            .padding(horizontal = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Image(painterResource(icon), null, Modifier.size(16.dp), colorFilter = ColorFilter.tint(tint))
        Spacer(Modifier.width(12.dp))
        BasicText(
            label,
            Modifier.weight(1f),
            style = FactoryTheme.type.ui.copy(color = if (dim) colors.textTertiary else colors.textPrimary),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        trailing?.invoke()
    }
}

@Composable
private fun ProjectRow(group: ProjectGroup, open: Boolean, onToggle: () -> Unit) {
    val colors = FactoryTheme.colors
    val state = stringResource(if (open) R.string.sidebar_expanded else R.string.sidebar_collapsed)
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 40.dp)
            .clickable(role = Role.Button, onClick = onToggle)
            .semantics { stateDescription = state }
            .testTag(projectTag(group))
            .padding(horizontal = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Image(
            painterResource(if (open) R.drawable.ic_chevron_down else R.drawable.ic_chevron_right),
            null,
            Modifier.size(12.dp),
            colorFilter = ColorFilter.tint(colors.textTertiary),
        )
        Spacer(Modifier.width(10.dp))
        BasicText(
            group.name ?: stringResource(R.string.home_no_folder),
            Modifier.weight(1f, fill = false),
            style = FactoryTheme.type.ui.copy(color = colors.textPrimary),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        group.machineName?.let {
            Spacer(Modifier.width(6.dp))
            BasicText(it, style = FactoryTheme.type.caption.copy(color = colors.textTertiary), maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (!open) {
            Spacer(Modifier.width(8.dp))
            BasicText(group.sessions.size.toString(), style = FactoryTheme.type.mono.copy(color = colors.textTertiary))
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun SidebarSessionRow(
    session: SessionSummary,
    nowSeconds: Long,
    selected: Boolean,
    onLongClick: (() -> Unit)? = null,
    onClick: () -> Unit,
) {
    val colors = FactoryTheme.colors
    val haptics = LocalHapticFeedback.current
    val actionsLabel = stringResource(R.string.session_row_actions)
    val status = when (session.status) {
        SessionStatus.Working -> stringResource(R.string.session_status_working)
        SessionStatus.WaitingForYou -> stringResource(R.string.session_status_waiting)
        SessionStatus.Unread -> stringResource(R.string.session_status_unread)
        SessionStatus.Offline -> stringResource(R.string.session_status_offline)
        SessionStatus.Idle -> null
    }
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 40.dp)
            .then(if (selected) Modifier.background(colors.selected, FactoryTheme.shapes.surface).semantics { this.selected = true } else Modifier)
            .combinedClickable(
                role = Role.Button,
                onClick = onClick,
                onLongClickLabel = onLongClick?.let { actionsLabel },
                onLongClick = onLongClick?.let { trigger ->
                    {
                        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                        trigger()
                    }
                },
            )
            .then(if (status != null && session.status != SessionStatus.Offline) Modifier.semantics { stateDescription = status } else Modifier)
            .padding(start = 32.dp, end = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        BasicText(
            session.title,
            Modifier.weight(1f),
            style = FactoryTheme.type.ui.copy(color = if (selected) colors.textPrimary else colors.textSecondary),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        when (session.status) {
            SessionStatus.Working -> Spinner(Modifier.padding(start = 8.dp))
            SessionStatus.WaitingForYou, SessionStatus.Unread -> StatusDot(colors.accentFill, Modifier.padding(start = 8.dp).testTag(statusDotTag(session)))
            SessionStatus.Offline -> BasicText(status.orEmpty(), Modifier.padding(start = 8.dp), style = FactoryTheme.type.caption.copy(color = colors.textTertiary))
            SessionStatus.Idle -> {}
        }
        BasicText(
            relativeAge(nowSeconds, session.updatedAt),
            Modifier.padding(start = 8.dp).widthIn(min = 20.dp),
            style = FactoryTheme.type.label.copy(color = colors.textTertiary, textAlign = TextAlign.End),
        )
    }
}

@Composable
private fun ShowMoreRow(onClick: () -> Unit) {
    BasicText(
        stringResource(R.string.home_show_more),
        Modifier
            .fillMaxWidth()
            .heightIn(min = 40.dp)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(start = 32.dp, end = 10.dp, top = 11.dp),
        style = FactoryTheme.type.caption.copy(color = FactoryTheme.colors.textTertiary),
    )
}

@Composable
private fun Note(text: String) {
    BasicText(text, Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 12.dp), style = FactoryTheme.type.caption.copy(color = FactoryTheme.colors.textTertiary))
}

@Composable
internal fun LoadingRow(text: String) {
    Row(
        Modifier.heightIn(min = 40.dp).padding(horizontal = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Spinner()
        BasicText(text, style = FactoryTheme.type.caption.copy(color = FactoryTheme.colors.textTertiary))
    }
}

@Composable
internal fun AccountBadge(account: Account, size: Int = 28) {
    val colors = FactoryTheme.colors
    Box(Modifier.size(size.dp).background(colors.selected, CircleShape).border(1.dp, colors.borderInner, CircleShape), contentAlignment = Alignment.Center) {
        BasicText(account.initial, style = FactoryTheme.type.caption.copy(color = colors.textPrimary))
    }
}

@Composable
private fun AccountFooter(account: Account, connection: Connection, onAccount: () -> Unit, onSettings: () -> Unit) {
    val colors = FactoryTheme.colors
    Box(Modifier.fillMaxWidth().height(1.dp).background(colors.borderOuter))
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .clickable(role = Role.Button, onClick = onAccount)
            .testTag(ACCOUNT_FOOTER_TAG)
            .padding(start = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        AccountBadge(account)
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            BasicText(account.name, style = FactoryTheme.type.ui.copy(color = colors.textPrimary), maxLines = 1, overflow = TextOverflow.Ellipsis)
            BasicText(connectionText(connection), style = FactoryTheme.type.label.copy(color = colors.textTertiary), maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        val settings = stringResource(R.string.settings_title)
        Box(
            Modifier.size(48.dp).clickable(role = Role.Button, onClickLabel = settings, onClick = onSettings).semantics { contentDescription = settings },
            contentAlignment = Alignment.Center,
        ) {
            Image(painterResource(R.drawable.ic_settings), null, Modifier.size(16.dp), colorFilter = ColorFilter.tint(colors.textSecondary))
        }
    }
}

private enum class SessionRowSheetStep { Menu, Rename, Archive }

internal sealed interface SessionRowActionOutcome {
    data object Ok : SessionRowActionOutcome
    data object Offline : SessionRowActionOutcome
    data class Failed(val message: String) : SessionRowActionOutcome
}

internal suspend fun renameSessionRow(
    connections: StateFlow<Map<MachineId, ReadyStretch>>,
    key: SessionKey,
    title: String,
    onRenamed: (SessionKey, String) -> Unit,
): SessionRowActionOutcome {
    val stretch = connections.value[key.machineId] ?: return SessionRowActionOutcome.Offline
    return when (val outcome = stretch.callOutcome(DaemonMethods.RenameSession, RenameSessionParams(key.sessionId, title))) {
        is RpcOutcome.Ok -> if (outcome.value.success) {
            onRenamed(key, title)
            SessionRowActionOutcome.Ok
        } else {
            SessionRowActionOutcome.Failed(ChatController.FAILED_TO_RENAME)
        }
        is RpcOutcome.NotFound, is RpcOutcome.AuthRejected, is RpcOutcome.Refused, is RpcOutcome.Transient ->
            SessionRowActionOutcome.Failed(outcome.describeFailure())
    }
}

internal suspend fun archiveSessionRow(
    connections: StateFlow<Map<MachineId, ReadyStretch>>,
    key: SessionKey,
    onArchived: (SessionKey, String) -> Unit,
): SessionRowActionOutcome {
    val stretch = connections.value[key.machineId] ?: return SessionRowActionOutcome.Offline
    return when (val outcome = stretch.callOutcome(DaemonMethods.ArchiveSession, ArchiveSessionParams(key.sessionId))) {
        is RpcOutcome.Ok -> if (outcome.value.success) {
            onArchived(key, outcome.value.archivedAt)
            SessionRowActionOutcome.Ok
        } else {
            SessionRowActionOutcome.Failed(ChatController.FAILED_TO_ARCHIVE)
        }
        is RpcOutcome.NotFound, is RpcOutcome.AuthRejected, is RpcOutcome.Refused, is RpcOutcome.Transient ->
            SessionRowActionOutcome.Failed(outcome.describeFailure())
    }
}

@Composable
internal fun SessionRowActionSheet(
    session: OpenSession?,
    online: Boolean,
    onRename: (machineId: MachineId, sessionId: String, title: String) -> Unit,
    onArchive: (machineId: MachineId, sessionId: String) -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = FactoryTheme.colors
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    val copyIdLabel = stringResource(R.string.clipboard_label_id)
    var step by rememberSaveable { mutableStateOf(SessionRowSheetStep.Menu) }
    var activeKey by rememberSaveable { mutableStateOf<String?>(null) }
    val renameField = rememberTextFieldState()
    var lastTarget by remember { mutableStateOf(session) }

    val nextKey = session?.let { "${it.machineId.value}:${it.sessionId}" }
    if (session != null) lastTarget = session
    if (nextKey != activeKey) {
        activeKey = nextKey
        step = SessionRowSheetStep.Menu
    }

    BottomSheet(visible = session != null, onDismiss = onDismiss) {
        val current = lastTarget ?: return@BottomSheet
        when (step) {
            SessionRowSheetStep.Menu -> {
                val blocked = if (online) null else R.string.session_action_offline
                Column(Modifier.padding(top = 4.dp, bottom = 12.dp)) {
                    if (current.title.isNotBlank()) {
                        BasicText(
                            text = current.title,
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
                            style = FactoryTheme.type.caption.copy(color = colors.textTertiary),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    SessionRowActionItem(
                        icon = R.drawable.ic_pen_line,
                        label = stringResource(R.string.session_rename),
                        blocked = blocked?.let { stringResource(it) },
                    ) {
                        renameField.setTextAndSelectAll(current.title)
                        step = SessionRowSheetStep.Rename
                    }
                    SessionRowActionItem(
                        icon = R.drawable.ic_archive,
                        label = stringResource(R.string.session_archive),
                        blocked = blocked?.let { stringResource(it) },
                    ) {
                        step = SessionRowSheetStep.Archive
                    }
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 4.dp)
                            .height(1.dp)
                            .background(colors.borderOuter),
                    )
                    SessionRowActionItem(
                        icon = R.drawable.ic_copy,
                        label = stringResource(R.string.session_copy_id),
                        blocked = null,
                    ) {
                        val safeId = clipSafeText(current.sessionId)
                        scope.launch {
                            runCatching { clipboard.setClipEntry(ClipEntry(ClipData.newPlainText(copyIdLabel, safeId))) }
                        }
                        onDismiss()
                    }
                }
            }
            SessionRowSheetStep.Rename -> RenameSession(
                title = renameField,
                current = current.title,
                onSave = { newTitle ->
                    onRename(current.machineId, current.sessionId, newTitle)
                    onDismiss()
                },
                onCancel = onDismiss,
            )
            SessionRowSheetStep.Archive -> ArchiveConfirm(
                onArchive = {
                    onDismiss()
                    onArchive(current.machineId, current.sessionId)
                },
                onCancel = onDismiss,
            )
        }
    }
}

@Composable
private fun SessionRowActionItem(
    @DrawableRes icon: Int,
    label: String,
    blocked: String?,
    onClick: () -> Unit,
) {
    val colors = FactoryTheme.colors
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .alpha(if (blocked == null) 1f else 0.4f)
            .clickable(enabled = blocked == null, role = Role.Button, onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Image(painterResource(icon), null, Modifier.size(16.dp), colorFilter = ColorFilter.tint(colors.textSecondary))
        Column(Modifier.weight(1f)) {
            BasicText(label, style = FactoryTheme.type.ui.copy(color = colors.textPrimary), maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (blocked != null) {
                BasicText(blocked, style = FactoryTheme.type.caption.copy(color = colors.textTertiary))
            }
        }
    }
}

private const val SESSIONS_PER_PROJECT = 5
private const val AGE_TICK_MILLIS = 30_000L

private val WORKSTREAMS_MAX_HEIGHT = 200.dp

private val SECTION_HEADERS_HEIGHT = 92.dp

private val SHORT_BODY_HEIGHT = 480.dp
