package dev.parthd.android.workstreams

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.parthd.android.MachineId
import dev.parthd.android.OpenSession
import dev.parthd.android.R
import dev.parthd.android.chat.UnreachableComputerCard
import dev.parthd.android.cloud.CloudState
import dev.parthd.android.home.LoadingRow
import dev.parthd.android.sessions.relativeAge
import dev.parthd.android.ui.components.BottomSheet
import dev.parthd.android.ui.components.LocalSurfaceFocus
import dev.parthd.android.ui.components.StatusDot
import dev.parthd.android.ui.components.SurfaceFocus
import dev.parthd.android.ui.theme.FactoryTheme
import dev.parthd.protocol.SessionRef
import dev.parthd.protocol.Workstream
import kotlinx.coroutines.delay
import kotlin.math.roundToInt

internal fun workstreamTabTag(id: String) = "workstream tab $id"

internal fun agentCardTag(id: String) = "agent card $id"

private val CardShape = RoundedCornerShape(8.dp)
private const val AGE_TICK_MILLIS = 30_000L

/**
 * Desktop's Workstream view (AA) for the workstream whose orchestrator is [id], read from [state]. The Orchestrator tab is the
 * orchestrator's live chat through [orchestratorChat] while [reachOf] finds it online on [chatMachine], the machine the route
 * closes its chat on. Otherwise it is what the list says of every session. Each agent's tab is its card, whose Open goes to [onOpen].
 */
@Composable
internal fun WorkstreamScreen(
    state: CloudState<List<Workstream>>,
    id: String,
    fallbackTitle: String,
    reachOf: (SessionRef) -> Reach,
    chatMachine: MachineId?,
    onBack: () -> Unit,
    onOpen: (OpenSession) -> Unit,
    orchestratorChat: @Composable (machineId: MachineId) -> Unit,
    clock: () -> Long = System::currentTimeMillis,
    onRetry: (() -> Unit)? = null,
) {
    val colors = FactoryTheme.colors
    val now by produceState(clock()) {
        while (true) {
            delay(AGE_TICK_MILLIS)
            value = clock()
        }
    }
    val workstream = (state as? CloudState.Loaded)?.value?.firstOrNull { it.id == id }
    key(id) {
        var tab by rememberSaveable { mutableStateOf(id) }
        var sheetOpen by rememberSaveable { mutableStateOf(false) }
        val parentFocus = LocalSurfaceFocus.current
        // Keeps the orchestrator's chat, its draft included, while an agent's tab shows.
        val chats = rememberSaveableStateHolder()
        Box(Modifier.fillMaxSize()) {
            CompositionLocalProvider(
                LocalSurfaceFocus provides SurfaceFocus(covered = parentFocus.covered || (workstream != null && sheetOpen), autoFocusApprovals = false),
            ) {
                Column(Modifier.fillMaxSize().background(colors.page).safeDrawingPadding()) {
                    Header(
                        title = workstream?.title?.value ?: fallbackTitle.ifEmpty { stringResource(R.string.workstream_untitled) },
                        machineLabel = workstream?.settings?.defaultMachineLabel,
                        onBack = onBack,
                        onMore = workstream?.let { { sheetOpen = true } },
                    )
                    when {
                        workstream != null -> {
                            // An agent that left the list since its tab was picked hands the screen back to the orchestrator.
                            val selected = workstream.agents.firstOrNull { it.id == tab } ?: workstream.orchestrator
                            key(workstream.id) { Tabs(workstream, selected.id) { tab = it } }
                            Box(Modifier.fillMaxWidth().weight(1f)) {
                                if (selected.id == workstream.id) {
                                    OrchestratorPane(workstream, reachOf, chatMachine, now, onOpen) { machineId ->
                                        chats.SaveableStateProvider(machineId.value) { orchestratorChat(machineId) }
                                    }
                                } else {
                                    Cards(listOf(selected), workstream, reachOf, now, onOpen)
                                }
                            }
                        }
                        state is CloudState.Loaded -> Message(stringResource(R.string.workstream_gone))
                        state is CloudState.Failed -> UnreachableComputerCard(
                            machineName = null,
                            headline = stringResource(R.string.workstream_failed),
                            body = null,
                            browseOfflineLabel = stringResource(R.string.back),
                            onRetry = onRetry,
                            onBrowseOffline = onBack,
                        )
                        else -> Box(Modifier.padding(horizontal = 6.dp)) { LoadingRow(stringResource(R.string.workstream_loading)) }
                    }
                }
            }
            if (workstream != null) {
                ThisWorkstreamSheet(sheetOpen, workstream, reachOf(workstream.orchestrator).machineName, now) { sheetOpen = false }
            }
        }
    }
}

@Composable
private fun Header(title: String, machineLabel: String?, onBack: () -> Unit, onMore: (() -> Unit)?) {
    val colors = FactoryTheme.colors
    Row(Modifier.fillMaxWidth().heightIn(min = 56.dp), verticalAlignment = Alignment.CenterVertically) {
        val back = stringResource(R.string.back)
        Box(Modifier.size(48.dp).clickable(role = Role.Button, onClickLabel = back, onClick = onBack).semantics { contentDescription = back }, contentAlignment = Alignment.Center) {
            Image(painterResource(R.drawable.ic_chevron_left), null, Modifier.size(20.dp), colorFilter = ColorFilter.tint(colors.textSecondary))
        }
        Column(Modifier.weight(1f)) {
            BasicText(title, style = FactoryTheme.type.ui.copy(color = colors.textPrimary), maxLines = 1, overflow = TextOverflow.Ellipsis)
            BasicText(
                machineLabel?.let { stringResource(R.string.workstream_subtitle, it) } ?: stringResource(R.string.workstream_label),
                style = FactoryTheme.type.mono.copy(color = colors.textTertiary),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (onMore != null) {
            val more = stringResource(R.string.workstream_sheet_title)
            Box(Modifier.size(48.dp).clickable(role = Role.Button, onClickLabel = more, onClick = onMore).semantics { contentDescription = more }, contentAlignment = Alignment.Center) {
                Image(painterResource(R.drawable.ic_ellipsis), null, Modifier.size(18.dp), colorFilter = ColorFilter.tint(colors.textSecondary))
            }
        }
    }
    Box(Modifier.fillMaxWidth().height(1.dp).background(colors.borderOuter))
}

@Composable
private fun Tabs(workstream: Workstream, selected: String, onSelect: (String) -> Unit) {
    val colors = FactoryTheme.colors
    Row(
        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Tab(workstream.orchestrator.id, selected, onSelect) {
            Image(painterResource(R.drawable.ic_terminal), null, Modifier.size(14.dp), colorFilter = ColorFilter.tint(colors.accentText))
            BasicText(stringResource(R.string.workstream_orchestrator), style = FactoryTheme.type.ui.copy(color = colors.textPrimary))
        }
        for (agent in workstream.agents) {
            Tab(agent.id, selected, onSelect) {
                if (agent.working) StatusDot(colors.warningFill)
                BasicText(
                    agent.title?.value ?: stringResource(R.string.workstream_untitled),
                    style = FactoryTheme.type.ui.copy(color = colors.textPrimary),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
    Box(Modifier.fillMaxWidth().height(1.dp).background(colors.borderOuter))
}

@Composable
private fun Tab(id: String, selected: String, onSelect: (String) -> Unit, content: @Composable () -> Unit) {
    val colors = FactoryTheme.colors
    val active = id == selected
    Row(
        Modifier
            .heightIn(min = 36.dp)
            .then(if (active) Modifier.background(colors.selected, FactoryTheme.shapes.surface) else Modifier.border(1.dp, colors.borderInner, FactoryTheme.shapes.surface))
            .clickable(role = Role.Tab) { onSelect(id) }
            .semantics { this.selected = active }
            .testTag(workstreamTabTag(id))
            .padding(horizontal = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) { content() }
}

@Composable
private fun OrchestratorPane(
    workstream: Workstream,
    reachOf: (SessionRef) -> Reach,
    chatMachine: MachineId?,
    nowMs: Long,
    onOpen: (OpenSession) -> Unit,
    orchestratorChat: @Composable (machineId: MachineId) -> Unit,
) {
    val reach = reachOf(workstream.orchestrator)
    if (reach is Reach.Ready && reach.machineId == chatMachine) return orchestratorChat(reach.machineId)
    Cards(listOf(workstream.orchestrator) + workstream.agents, workstream, reachOf, nowMs, onOpen)
}

@Composable
private fun Cards(sessions: List<SessionRef>, workstream: Workstream, reachOf: (SessionRef) -> Reach, nowMs: Long, onOpen: (OpenSession) -> Unit) {
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        items(sessions, key = { it.id }) { session ->
            SessionCard(
                session,
                model = workstream.settings.agentModel.takeUnless { session.id == workstream.id },
                reach = reachOf(session),
                nowMs = nowMs,
                onOpen = onOpen,
            )
        }
    }
}

/** A session's title, status, last activity and model, then Open when [reach] is ready, else why the app can't reach it. */
@Composable
private fun SessionCard(session: SessionRef, model: String?, reach: Reach, nowMs: Long, onOpen: (OpenSession) -> Unit) {
    val colors = FactoryTheme.colors
    val facts = listOfNotNull(statusText(session), session.updatedAt?.let { relativeAge(nowMs / 1000, it / 1000) }, model)
    Column(
        Modifier
            .fillMaxWidth()
            .background(colors.surface, CardShape)
            .border(1.dp, colors.borderInner, CardShape)
            .testTag(agentCardTag(session.id))
            .padding(horizontal = 14.dp, vertical = 12.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Image(painterResource(R.drawable.ic_bot), null, Modifier.size(16.dp), colorFilter = ColorFilter.tint(colors.textSecondary))
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                BasicText(
                    session.title?.value ?: stringResource(R.string.workstream_untitled),
                    style = FactoryTheme.type.ui.copy(color = colors.textPrimary),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (facts.isNotEmpty()) {
                    BasicText(facts.joinToString(" · "), style = FactoryTheme.type.mono.copy(color = colors.textTertiary), maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
            if (reach is Reach.Ready) {
                Box(
                    Modifier
                        .heightIn(min = 48.dp)
                        .clickable(role = Role.Button) { onOpen(OpenSession(reach.machineId, session.id, session.title?.value.orEmpty())) }
                        .padding(horizontal = 8.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    BasicText(stringResource(R.string.workstream_open), style = FactoryTheme.type.ui.copy(color = colors.accentText))
                }
            }
        }
        reachNote(reach)?.let {
            BasicText(it, Modifier.padding(top = 8.dp), style = FactoryTheme.type.caption.copy(color = colors.textSecondary))
        }
    }
}

@Composable
private fun Message(text: String) {
    Box(Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
        BasicText(text, style = FactoryTheme.type.ui.copy(color = FactoryTheme.colors.textSecondary))
    }
}

/**
 * Desktop's "This Workstream" pane (AB) as a sheet: what the orchestrator's tag and each session's usage say. A row the list
 * has no data for is left out, and so is a section left with no rows. [orchestratorMachine] names its listed machine.
 */
@Composable
internal fun ThisWorkstreamSheet(visible: Boolean, workstream: Workstream, orchestratorMachine: String?, nowMs: Long, onDismiss: () -> Unit) {
    val colors = FactoryTheme.colors
    val settings = workstream.settings
    val orchestrator = workstream.orchestrator
    key(workstream.id) {
        BottomSheet(visible, onDismiss) {
            Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp)) {
                BasicText(stringResource(R.string.workstream_sheet_title), style = FactoryTheme.type.title.copy(color = colors.textPrimary))
                val title = workstream.title?.value ?: stringResource(R.string.workstream_untitled)
                BasicText(
                    orchestrator.createdAt?.let { stringResource(R.string.workstream_sheet_started, title, relativeAge(nowMs / 1000, it / 1000)) } ?: title,
                    Modifier.padding(top = 2.dp),
                    style = FactoryTheme.type.mono.copy(color = colors.textTertiary),
                )
                Section(
                    stringResource(R.string.workstream_environment),
                    listOfNotNull(
                        orchestratorMachine?.let { stringResource(R.string.workstream_orchestrator_machine) to it },
                        settings.machines.takeIf { it.isNotEmpty() }?.let { machines ->
                            stringResource(R.string.workstream_agent_machines) to machines.joinToString(", ") { it.label }
                        },
                    ),
                )
                Section(
                    stringResource(R.string.workstream_models),
                    listOfNotNull(
                        settings.agentModel?.let { model ->
                            stringResource(R.string.workstream_agents_model) to
                                (settings.agentReasoningEffort?.let { stringResource(R.string.workstream_model_effort, model, it) } ?: model)
                        },
                    ),
                )
                Section(
                    stringResource(R.string.workstream_sharing),
                    listOfNotNull(
                        when (orchestrator.privacyLevel) {
                            "private" -> stringResource(R.string.workstream_only_you)
                            "organization" -> stringResource(R.string.workstream_organization)
                            else -> null
                        }?.let { stringResource(R.string.workstream_who_can_view) to it },
                        when (settings.cloudSync) {
                            "on" -> stringResource(R.string.workstream_on)
                            "off" -> stringResource(R.string.workstream_off)
                            else -> null
                        }?.let { stringResource(R.string.workstream_cloud_sync) to it },
                    ),
                )
                UsageShare(workstream)
            }
        }
    }
}

@Composable
private fun ColumnScope.Section(title: String, rows: List<Pair<String, String>>) {
    if (rows.isEmpty()) return
    val colors = FactoryTheme.colors
    BasicText(title, Modifier.padding(top = 20.dp, bottom = 4.dp), style = FactoryTheme.type.caption.copy(color = colors.textTertiary))
    for ((label, value) in rows) {
        Row(Modifier.fillMaxWidth().heightIn(min = 40.dp), verticalAlignment = Alignment.CenterVertically) {
            BasicText(label, Modifier.weight(1f), style = FactoryTheme.type.ui.copy(color = colors.textPrimary))
            Spacer(Modifier.width(12.dp))
            BasicText(value, style = FactoryTheme.type.mono.copy(color = colors.textTertiary), maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

/**
 * Each session's share of the usage the list reports for the workstream, largest first. A session it reports no usage for has
 * no row, and the section is left out when it reports none.
 */
@Composable
private fun ColumnScope.UsageShare(workstream: Workstream) {
    val sessions = listOf(workstream.orchestrator) + workstream.agents
    val reported = sessions.mapNotNull { session -> session.factoryCredits?.let { session to it } }
    val total = reported.sumOf { it.second }
    if (total <= 0.0) return
    val colors = FactoryTheme.colors
    val agents = workstream.agents.size
    BasicText(
        stringResource(
            R.string.workstream_usage_share,
            pluralStringResource(R.plurals.workstream_agents, agents, agents),
            pluralStringResource(R.plurals.workstream_sessions, sessions.size, sessions.size),
        ),
        Modifier.padding(top = 20.dp, bottom = 4.dp),
        style = FactoryTheme.type.caption.copy(color = colors.textTertiary),
    )
    for ((session, credits) in reported.sortedByDescending { it.second }) {
        val share = credits / total
        Row(Modifier.fillMaxWidth().heightIn(min = 40.dp), verticalAlignment = Alignment.CenterVertically) {
            BasicText(
                if (session.id == workstream.id) stringResource(R.string.workstream_orchestrator) else session.title?.value ?: stringResource(R.string.workstream_untitled),
                Modifier.weight(1f),
                style = FactoryTheme.type.ui.copy(color = colors.textPrimary),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Box(Modifier.padding(start = 12.dp).width(96.dp).height(4.dp).background(colors.borderInner, CircleShape)) {
                Box(Modifier.fillMaxHeight().fillMaxWidth(share.toFloat()).background(colors.textPrimary, CircleShape))
            }
            BasicText(
                stringResource(R.string.workstream_percent, (share * 100).roundToInt()),
                Modifier.padding(start = 12.dp).width(40.dp),
                style = FactoryTheme.type.mono.copy(color = colors.textSecondary, textAlign = TextAlign.End),
            )
        }
    }
}
