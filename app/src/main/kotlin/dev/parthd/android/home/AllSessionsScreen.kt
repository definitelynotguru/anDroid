package dev.parthd.android.home

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.parthd.android.R
import dev.parthd.android.machines.MachineUi
import dev.parthd.android.missions.FilterChip
import dev.parthd.android.missions.MissionTopBar
import dev.parthd.android.sessions.AgeBucket
import dev.parthd.android.sessions.SearchMatch
import dev.parthd.android.sessions.SearchState
import dev.parthd.android.sessions.SessionStatus
import dev.parthd.android.sessions.SessionSummary
import dev.parthd.android.sessions.SessionsState
import dev.parthd.android.sessions.relativeAge
import dev.parthd.android.ui.components.FactoryTextField
import dev.parthd.android.ui.components.Spinner
import dev.parthd.android.ui.theme.FactoryTheme
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest

/** What the Status filter can pick, in desktop's sidebar order. Null is "All". */
internal val STATUS_FILTERS = listOf(SessionStatus.Working, SessionStatus.WaitingForYou, SessionStatus.Idle)

/** The listed sessions that pass both filters, newest first. A null filter passes everything. */
internal fun filterSessions(
    sessions: List<SessionSummary>,
    machineId: String?,
    status: SessionStatus?,
    activity: Set<AgeBucket> = emptySet(),
    nowSeconds: Long = 0,
): List<SessionSummary> =
    sessions
        .filter { (machineId == null || it.machineId == machineId) && (status == null || it.status == status) }
        .sortedWith(compareByDescending<SessionSummary> { it.updatedAt }.thenBy { it.id })

/**
 * Search matches that pass the Status filter. A match the session list does not know has no
 * status, so it shows only while Status is "All".
 */
internal fun filterMatches(
    matches: List<SearchMatch>,
    known: List<SessionSummary>,
    status: SessionStatus?,
    activity: Set<AgeBucket> = emptySet(),
    nowSeconds: Long = 0,
): List<SearchMatch> {
    if (status == null) return matches
    val statuses = known.associate { (it.machineId to it.id) to it.status }
    return matches.filter { statuses[it.machineId to it.sessionId] == status }
}

/**
 * Desktop's All Sessions: every listed session across machines with Machine and Status filters,
 * and full-text search through `daemon.search_sessions` once a query is typed.
 */
@Composable
fun AllSessionsScreen(
    sessions: SessionsState,
    machines: List<MachineUi>,
    search: SearchState,
    onSearch: (query: String, machineIds: Set<String>?) -> Unit,
    onRetry: () -> Unit,
    onBack: () -> Unit,
    onOpen: (machineId: String, sessionId: String, title: String) -> Unit,
    clock: () -> Long = System::currentTimeMillis,
) {
    val known = (sessions as? SessionsState.Loaded)?.groups?.flatMap { it.sessions }.orEmpty()
    val colors = FactoryTheme.colors
    val query = rememberTextFieldState()
    var machineFilter by rememberSaveable { mutableStateOf<String?>(null) }
    var statusFilter by rememberSaveable { mutableStateOf<SessionStatus?>(null) }
    // A cold search took 7.9 s, so typing waits for a pause rather than asking on every key.
    val runSearch by rememberUpdatedState(onSearch)
    LaunchedEffect(Unit) {
        snapshotFlow { query.text.toString() to machineFilter }.collectLatest { (text, machine) ->
            delay(SEARCH_DEBOUNCE_MS)
            runSearch(text, machine?.let(::setOf))
        }
    }
    val now by produceState(System.currentTimeMillis() / 1000) {
        while (true) {
            delay(30_000)
            value = System.currentTimeMillis() / 1000
        }
    }
    val names = machines.associate { it.machine.id to it.machine.name }
    Column(Modifier.fillMaxSize().background(colors.page).safeDrawingPadding()) {
        MissionTopBar(stringResource(R.string.all_sessions_title), onBack)
        FactoryTextField(
            query,
            stringResource(R.string.all_sessions_search),
            Modifier.fillMaxWidth().padding(horizontal = 12.dp),
        )
        FilterRow(stringResource(R.string.all_sessions_machine)) {
            FilterChip(stringResource(R.string.all_sessions_all), machineFilter == null) { machineFilter = null }
            machines.forEach { ui -> FilterChip(ui.machine.name, machineFilter == ui.machine.id) { machineFilter = ui.machine.id } }
        }
        FilterRow(stringResource(R.string.all_sessions_status)) {
            FilterChip(stringResource(R.string.all_sessions_all), statusFilter == null) { statusFilter = null }
            STATUS_FILTERS.forEach { status -> FilterChip(statusLabel(status), statusFilter == status) { statusFilter = status } }
        }
        LazyColumn(Modifier.fillMaxWidth().weight(1f).padding(horizontal = 12.dp)) {
            when (search) {
                SearchState.Idle -> {
                    val shown = filterSessions(known, machineFilter, statusFilter)
                    if (shown.isEmpty()) item(key = "empty") { Empty(stringResource(R.string.all_sessions_empty)) }
                    items(shown, key = { "${it.machineId} ${it.id}" }) { session ->
                        SessionRow(session, now, onClick = { onOpen(session.machineId, session.id, session.title) }, indent = false)
                    }
                }
                is SearchState.Results -> if (search.searching.isNotEmpty() && search.matches.isEmpty()) item(key = "searching") {
                    Row(Modifier.heightIn(min = 48.dp).padding(start = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Spinner()
                        BasicText(stringResource(R.string.all_sessions_searching), style = FactoryTheme.type.caption.copy(color = colors.textTertiary))
                    }
                } else {
                    val shown = filterMatches(search.matches, known, statusFilter)
                    if (search.failed.isNotEmpty()) {
                        item(key = "failed") {
                            BasicText(
                                stringResource(R.string.all_sessions_search_failed, search.failed.joinToString { names[it] ?: it }),
                                Modifier.padding(horizontal = 4.dp, vertical = 8.dp),
                                style = FactoryTheme.type.caption.copy(color = colors.warningText),
                            )
                        }
                    }
                    if (shown.isEmpty()) item(key = "no matches") { Empty(stringResource(R.string.all_sessions_no_matches, search.query)) }
                    items(shown, key = { "${it.machineId} ${it.sessionId}" }) { match ->
                        val title = match.title ?: stringResource(R.string.all_sessions_untitled)
                        MatchRow(match, title, names[match.machineId], now) { onOpen(match.machineId, match.sessionId, title) }
                    }
                }
            }
        }
    }
}

@Composable
private fun FilterRow(label: String, chips: @Composable () -> Unit) {
    Row(
        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        BasicText(label, style = FactoryTheme.type.caption.copy(color = FactoryTheme.colors.textTertiary))
        chips()
    }
}

@Composable
private fun statusLabel(status: SessionStatus): String = stringResource(
    when (status) {
        SessionStatus.Working -> R.string.session_status_working
        SessionStatus.WaitingForYou -> R.string.session_status_waiting
        SessionStatus.Idle -> R.string.session_status_idle
    },
)

@Composable
private fun MatchRow(match: SearchMatch, title: String, machine: String?, nowSeconds: Long, onClick: () -> Unit) {
    val colors = FactoryTheme.colors
    Column(
        Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable(role = Role.Button, onClick = onClick).padding(horizontal = 4.dp, vertical = 6.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            BasicText(title, Modifier.weight(1f), style = FactoryTheme.type.ui.copy(color = colors.textPrimary), maxLines = 1, overflow = TextOverflow.Ellipsis)
            match.updatedAt?.let {
                BasicText(relativeAge(nowSeconds, it / 1000), Modifier.padding(start = 8.dp), style = FactoryTheme.type.mono.copy(color = colors.textTertiary))
            }
        }
        match.snippet?.let { BasicText(it, style = FactoryTheme.type.caption.copy(color = colors.textSecondary), maxLines = 2, overflow = TextOverflow.Ellipsis) }
        machine?.let { BasicText(it, style = FactoryTheme.type.caption.copy(color = colors.textTertiary), maxLines = 1) }
    }
}

@Composable
private fun Empty(text: String) {
    BasicText(
        text,
        Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 48.dp),
        style = FactoryTheme.type.ui.copy(color = FactoryTheme.colors.textSecondary, textAlign = TextAlign.Center),
    )
}

private const val SEARCH_DEBOUNCE_MS = 400L
