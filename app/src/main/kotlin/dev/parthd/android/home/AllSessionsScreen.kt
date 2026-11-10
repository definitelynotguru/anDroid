package dev.parthd.android.home

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.parthd.android.R
import dev.parthd.android.machines.Kind
import dev.parthd.android.machines.MachineStatus
import dev.parthd.android.machines.MachineUi
import dev.parthd.android.missions.FilterChip
import dev.parthd.android.missions.MissionTopBar
import dev.parthd.android.sessions.AgeBucket
import dev.parthd.android.sessions.SearchMatch
import dev.parthd.android.sessions.SearchState
import dev.parthd.android.sessions.SessionSearch
import dev.parthd.android.sessions.SessionStatus
import dev.parthd.android.sessions.SessionSummary
import dev.parthd.android.sessions.SessionsState
import dev.parthd.android.sessions.ageBucket
import dev.parthd.android.sessions.relativeAge
import dev.parthd.android.ui.components.ButtonStyle
import dev.parthd.android.ui.components.FactoryButton
import dev.parthd.android.ui.components.FactoryTextField
import dev.parthd.android.ui.components.Spinner
import dev.parthd.android.ui.components.edgeFade
import dev.parthd.android.ui.theme.FactoryTheme
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest

/** What the Status filter can pick, in desktop's sidebar order. Null is "All". */
internal val STATUS_FILTERS = listOf(SessionStatus.Working, SessionStatus.WaitingForYou, SessionStatus.Unread, SessionStatus.Idle)

/**
 * The listed sessions that pass every filter, newest first. A null Machine or Status passes
 * everything, and so does an empty [activity]; otherwise a session passes when it falls in any picked bucket.
 */
internal fun filterSessions(
    sessions: List<SessionSummary>,
    machineId: String?,
    status: SessionStatus?,
    activity: Set<AgeBucket> = emptySet(),
    nowMillis: Long = 0,
): List<SessionSummary> =
    sessions
        .filter {
            (machineId == null || it.machineId == machineId) &&
                (status == null || it.status == status) &&
                (activity.isEmpty() || ageBucket(nowMillis, it.activityAt * 1000) in activity)
        }
        .sortedWith(compareByDescending<SessionSummary> { it.activityAt }.thenBy { it.id })

/**
 * Search matches that pass the Status and Activity filters, newest first. A match the session list does not
 * know has no status, so it shows only while Status is "All", and one with no time shows only
 * while Activity is "All".
 */
internal fun filterMatches(
    matches: List<SearchMatch>,
    known: List<SessionSummary>,
    status: SessionStatus?,
    activity: Set<AgeBucket> = emptySet(),
    nowMillis: Long = 0,
): List<SearchMatch> {
    val listed = known.associateBy { it.machineId to it.id }
    return matches
        .map { match -> Triple(match, listed[match.machineId to match.sessionId], matchTime(match, listed[match.machineId to match.sessionId])) }
        .filter { (_, session, at) ->
            (status == null || session?.status == status) && (activity.isEmpty() || (at != null && ageBucket(nowMillis, at) in activity))
        }
        .sortedWith(compareByDescending<Triple<SearchMatch, SessionSummary?, Long?>> { it.third ?: 0L }.thenBy { it.first.sessionId })
        .map { it.first }
}

/**
 * The local machines [search] could reach only through the hosted index, which holds a local
 * machine's sessions only when it syncs them to the cloud. A Droid Computer's are always there.
 */
private fun cloudOnly(search: SearchState.Results, machines: List<MachineUi>): Set<String> = machines
    .filter { it.machine.id in search.onCloud && it.machine.id !in search.searching && it.machine.id !in search.failed && it.machine.kind == Kind.BYOM && it.status != MachineStatus.Online }
    .mapTo(mutableSetOf()) { it.machine.id }

/**
 * Kept sessions whose title holds the query, as matches without a snippet, on [titlesOnly]: the machines whose
 * full text could not be searched, because the hosted index lacks them or their search did not answer.
 */
private fun keptTitleMatches(search: SearchState.Results, known: List<SessionSummary>, titlesOnly: Set<String>): List<SearchMatch> {
    val matched = search.matches.mapTo(mutableSetOf()) { it.machineId to it.sessionId }
    return known
        .filter { it.machineId in titlesOnly && (it.machineId to it.id) !in matched && it.title.contains(search.query, ignoreCase = true) }
        .map { SearchMatch(it.machineId, it.id, it.title, it.activityAt * 1000, null) }
}

/** Epoch milliseconds: the later of the match's own time and its listed session's, or null with neither. */
private fun matchTime(match: SearchMatch, session: SessionSummary?): Long? = listOfNotNull(session?.activityAt?.times(1000), match.updatedAt).maxOrNull()

/**
 * Desktop's All Sessions: every listed session across machines with Machine, Status, and Activity
 * filters, and full-text search through `daemon.search_sessions` once a query is typed.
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
    /** Epoch milliseconds. */
    clock: () -> Long = System::currentTimeMillis,
) {
    val known = (sessions as? SessionsState.Loaded)?.groups?.flatMap { it.sessions }.orEmpty()
    val colors = FactoryTheme.colors
    val query = rememberTextFieldState()
    var machineFilter by rememberSaveable { mutableStateOf<String?>(null) }
    var statusFilter by rememberSaveable { mutableStateOf<SessionStatus?>(null) }
    var activityFilter by rememberSaveable { mutableStateOf(emptySet<AgeBucket>()) }
    // Desktop reads the clock on open and on each filter change, so a row does not drift out of its bucket while shown.
    var filterNow by remember { mutableLongStateOf(clock()) }
    val pickMachine = { picked: String? ->
        filterNow = clock()
        machineFilter = picked
    }
    val pickStatus = { picked: SessionStatus? ->
        filterNow = clock()
        statusFilter = picked
    }
    val pickActivity = { picked: Set<AgeBucket> ->
        filterNow = clock()
        activityFilter = picked
    }
    // The filters outlast a visit, so an empty result says when they caused it and offers the way back.
    val filtered = machineFilter != null || statusFilter != null || activityFilter.isNotEmpty()
    val clearFilters = {
        pickMachine(null)
        pickStatus(null)
        pickActivity(emptySet())
    }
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
            FilterChip(stringResource(R.string.all_sessions_all), machineFilter == null) { pickMachine(null) }
            machines.forEach { ui -> FilterChip(ui.machine.name, machineFilter == ui.machine.id) { pickMachine(ui.machine.id) } }
        }
        FilterRow(stringResource(R.string.all_sessions_status)) {
            FilterChip(stringResource(R.string.all_sessions_all), statusFilter == null) { pickStatus(null) }
            STATUS_FILTERS.forEach { status -> FilterChip(statusLabel(status), statusFilter == status) { pickStatus(status) } }
        }
        FilterRow(stringResource(R.string.all_sessions_activity)) {
            FilterChip(stringResource(R.string.all_sessions_all), activityFilter.isEmpty()) { pickActivity(emptySet()) }
            AgeBucket.entries.forEach { bucket ->
                val picked = bucket in activityFilter
                FilterChip(bucketLabel(bucket), picked) { pickActivity(if (picked) activityFilter - bucket else activityFilter + bucket) }
            }
        }
        // Keyed rows anchor on the old first row, so a newer session a pick brings in would land above the screen.
        val list = key(machineFilter, statusFilter, activityFilter) { rememberSaveable(saver = LazyListState.Saver) { LazyListState() } }
        LazyColumn(Modifier.fillMaxWidth().weight(1f).padding(horizontal = 12.dp), state = list) {
            when (search) {
                SearchState.Idle -> when (sessions) {
                    SessionsState.Loading -> item(key = "loading") { Progress(stringResource(R.string.all_sessions_loading)) }
                    SessionsState.NoMachine -> item(key = "no machine") { Empty(stringResource(R.string.all_sessions_no_machine)) }
                    is SessionsState.Loaded -> {
                        val shown = filterSessions(known, machineFilter, statusFilter, activityFilter, filterNow)
                        if (shown.isEmpty()) {
                            item(key = "empty") {
                                if (filtered) Empty(stringResource(R.string.all_sessions_empty), clearFilters) else Empty(stringResource(R.string.all_sessions_none))
                            }
                        }
                        items(shown, key = { "${it.machineId} ${it.id}" }) { session ->
                            SessionRow(session, now, onClick = { onOpen(session.machineId, session.id, session.title) }, indent = false, machine = names[session.machineId] ?: session.machineId, at = session.activityAt)
                        }
                    }
                }
                is SearchState.Results -> {
                    val cloudOnly = cloudOnly(search, machines)
                    val shown = filterMatches(search.matches + keptTitleMatches(search, known, cloudOnly + search.failed), known, statusFilter, activityFilter, filterNow)
                    val listed = known.associateBy { it.machineId to it.id }
                    if (search.failed.isNotEmpty()) {
                        item(key = "failed") {
                            Row(Modifier.fillMaxWidth().padding(start = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                                BasicText(
                                    pluralStringResource(R.plurals.all_sessions_search_failed, search.failed.size, search.failed.sorted().joinToString { names[it] ?: it }),
                                    Modifier.weight(1f).padding(vertical = 8.dp),
                                    style = FactoryTheme.type.caption.copy(color = colors.warningText),
                                )
                                FactoryButton(stringResource(R.string.all_sessions_retry), onRetry, style = ButtonStyle.Text)
                            }
                        }
                    }
                    if (search.capped.isNotEmpty()) {
                        item(key = "capped") {
                            BasicText(
                                pluralStringResource(R.plurals.all_sessions_capped, SessionSearch.LIMIT_SESSIONS, SessionSearch.LIMIT_SESSIONS, search.capped.sorted().joinToString { names[it] ?: it }),
                                Modifier.padding(horizontal = 4.dp, vertical = 8.dp),
                                style = FactoryTheme.type.caption.copy(color = colors.textTertiary),
                            )
                        }
                    }
                    if (search.cloudCapped.isNotEmpty()) {
                        item(key = "cloud capped") {
                            BasicText(
                                pluralStringResource(R.plurals.all_sessions_cloud_capped, SessionSearch.HOSTED_LIMIT, SessionSearch.HOSTED_LIMIT, search.cloudCapped.sorted().joinToString { names[it] ?: it }),
                                Modifier.padding(horizontal = 4.dp, vertical = 8.dp),
                                style = FactoryTheme.type.caption.copy(color = colors.textTertiary),
                            )
                        }
                    }
                    if (cloudOnly.isNotEmpty()) {
                        item(key = "cloud only") {
                            BasicText(
                                pluralStringResource(R.plurals.all_sessions_cloud_only, cloudOnly.size, cloudOnly.sorted().joinToString { names[it] ?: it }),
                                Modifier.padding(horizontal = 4.dp, vertical = 8.dp),
                                style = FactoryTheme.type.caption.copy(color = colors.textTertiary),
                            )
                        }
                    }
                    when {
                        search.searching.isNotEmpty() -> item(key = "searching") {
                            Progress(stringResource(R.string.all_sessions_searching, search.searching.sorted().joinToString { names[it] ?: it }))
                        }
                        search.asked.isEmpty() -> item(key = "nothing asked") { Empty(stringResource(R.string.all_sessions_search_no_machine)) }
                        shown.isEmpty() && filtered -> item(key = "no matches") { Empty(stringResource(R.string.all_sessions_no_filtered_matches), clearFilters) }
                        shown.isEmpty() && search.failed.isEmpty() -> item(key = "no matches") {
                            Empty(stringResource(if (cloudOnly.isEmpty()) R.string.all_sessions_no_matches else R.string.all_sessions_no_matches_partial, search.query))
                        }
                    }
                    items(shown, key = { "${it.machineId} ${it.sessionId}" }) { match ->
                        val title = match.title ?: stringResource(R.string.all_sessions_untitled)
                        MatchRow(match, title, names[match.machineId], matchTime(match, listed[match.machineId to match.sessionId]), now) { onOpen(match.machineId, match.sessionId, title) }
                    }
                }
            }
        }
    }
}

@Composable
private fun Progress(text: String) {
    Row(Modifier.heightIn(min = 48.dp).padding(start = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        Spinner()
        BasicText(text, style = FactoryTheme.type.caption.copy(color = FactoryTheme.colors.textTertiary))
    }
}

@Composable
private fun bucketLabel(bucket: AgeBucket): String = stringResource(
    when (bucket) {
        AgeBucket.Day -> R.string.all_sessions_activity_day
        AgeBucket.ThreeDays -> R.string.all_sessions_activity_three_days
        AgeBucket.Week -> R.string.all_sessions_activity_week
        AgeBucket.Month -> R.string.all_sessions_activity_month
        AgeBucket.Older -> R.string.all_sessions_activity_older
    },
)
@Composable
private fun FilterRow(label: String, chips: @Composable () -> Unit) {
    // A shared label width lines up every row's chips, and the fade shows a row that runs past the screen scrolls.
    val scroll = rememberScrollState()
    Row(Modifier.fillMaxWidth().padding(start = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        BasicText(label, Modifier.widthIn(min = 64.dp).padding(end = 6.dp), style = FactoryTheme.type.caption.copy(color = FactoryTheme.colors.textTertiary))
        Row(
            Modifier.weight(1f).edgeFade(scroll, FactoryTheme.colors.page).horizontalScroll(scroll).padding(end = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) { chips() }
    }
}

@Composable
private fun statusLabel(status: SessionStatus): String = stringResource(
    when (status) {
        SessionStatus.Working -> R.string.session_status_working
        SessionStatus.WaitingForYou -> R.string.session_status_waiting
        SessionStatus.Unread -> R.string.session_status_unread
        SessionStatus.Idle -> R.string.session_status_idle
        SessionStatus.Offline -> R.string.session_status_offline
    },
)

@Composable
private fun MatchRow(match: SearchMatch, title: String, machine: String?, atMillis: Long?, nowSeconds: Long, onClick: () -> Unit) {
    val colors = FactoryTheme.colors
    Column(
        Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable(role = Role.Button, onClick = onClick).padding(horizontal = 4.dp, vertical = 6.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            BasicText(title, Modifier.weight(1f), style = FactoryTheme.type.ui.copy(color = colors.textPrimary), maxLines = 1, overflow = TextOverflow.Ellipsis)
            atMillis?.let {
                BasicText(relativeAge(nowSeconds, it / 1000), Modifier.padding(start = 8.dp), style = FactoryTheme.type.mono.copy(color = colors.textTertiary))
            }
        }
        match.snippet?.let { snippet ->
            val text = buildAnnotatedString {
                append(snippet.text)
                snippet.marks.forEach { addStyle(SpanStyle(color = colors.textPrimary, fontWeight = FontWeight.Bold), it.first, it.last + 1) }
            }
            BasicText(text, style = FactoryTheme.type.caption.copy(color = colors.textSecondary), maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        machine?.let { BasicText(it, style = FactoryTheme.type.caption.copy(color = colors.textTertiary), maxLines = 1) }
    }
}

@Composable
private fun Empty(text: String, onClearFilters: (() -> Unit)? = null) {
    Column(
        Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 48.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        BasicText(text, style = FactoryTheme.type.ui.copy(color = FactoryTheme.colors.textSecondary, textAlign = TextAlign.Center))
        onClearFilters?.let { FactoryButton(stringResource(R.string.all_sessions_clear_filters), it, style = ButtonStyle.Text) }
    }
}

private const val SEARCH_DEBOUNCE_MS = 400L
