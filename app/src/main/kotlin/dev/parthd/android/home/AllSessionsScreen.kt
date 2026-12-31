package dev.parthd.android.home

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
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
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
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
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.parthd.android.MachineId
import dev.parthd.android.MachineIdSaver
import dev.parthd.android.R
import dev.parthd.android.SessionKey
import dev.parthd.android.machines.Kind
import dev.parthd.android.machines.MachineStatus
import dev.parthd.android.machines.MachineUi
import dev.parthd.android.missions.lastSegment
import dev.parthd.android.sessions.AgeBucket
import dev.parthd.android.sessions.SearchMatch
import dev.parthd.android.sessions.SearchState
import dev.parthd.android.sessions.SessionSearch
import dev.parthd.android.sessions.SessionStatus
import dev.parthd.android.sessions.SessionSummary
import dev.parthd.android.sessions.SessionsState
import dev.parthd.android.sessions.ageBucket
import dev.parthd.android.sessions.key
import dev.parthd.android.sessions.relativeAge
import dev.parthd.android.ui.components.BottomSheet
import dev.parthd.android.ui.components.ButtonStyle
import dev.parthd.android.ui.components.FactoryButton
import dev.parthd.android.ui.components.LocalSurfaceFocus
import dev.parthd.android.ui.components.SectionLabel
import dev.parthd.android.ui.components.Spinner
import dev.parthd.android.ui.components.StatusDot
import dev.parthd.android.ui.components.SurfaceFocus
import dev.parthd.android.ui.theme.FactoryTheme
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest

internal val STATUS_FILTERS = listOf(SessionStatus.Working, SessionStatus.WaitingForYou, SessionStatus.Unread, SessionStatus.Idle)

internal enum class SearchScope(@StringRes val placeholder: Int, val showsSessions: Boolean) {
    All(R.string.search_placeholder_all, showsSessions = true),
    Sessions(R.string.all_sessions_search, showsSessions = true),
    Pages(R.string.search_placeholder_pages, showsSessions = false),
    Settings(R.string.search_placeholder_settings, showsSessions = false),
    Actions(R.string.search_placeholder_actions, showsSessions = false),
}

enum class LookBackWindow(val days: Long?) {
    SevenDays(7),
    ThirtyDays(30),
    NinetyDays(90),
    All(null),
}

internal enum class SessionGroupBy { None, Project, Computer }

internal enum class SessionSortBy { Recent, Title }

enum class SearchTarget { NewSession, Automations, Missions, Inbox, Settings, SettingsGeneral, SettingsAppearance, SettingsNotifications }

private enum class FilterSubView { LastActivity, Project, Computer, Status, GroupBy, SortBy }

private data class LocalSearchItem(
    val id: String,
    val scope: SearchScope,
    @DrawableRes val icon: Int,
    val title: String,
    val subtitle: String,
    val keywords: String,
    val target: SearchTarget? = null,
    val onLocalAction: (() -> Unit)? = null,
)

private const val DAY_MILLIS = 86_400_000L

internal fun matchesLookBack(nowMillis: Long, atMillis: Long, window: LookBackWindow): Boolean {
    val days = window.days ?: return true
    return (nowMillis - atMillis) <= days * DAY_MILLIS
}

internal fun filterSessions(
    sessions: List<SessionSummary>,
    machineId: MachineId?,
    status: SessionStatus?,
    activity: Set<AgeBucket> = emptySet(),
    nowMillis: Long = 0,
    lookBack: LookBackWindow = LookBackWindow.All,
    project: String? = null,
    sortBy: SessionSortBy = SessionSortBy.Recent,
): List<SessionSummary> {
    val filtered = sessions.filter {
        val atMillis = it.activityAt * 1000
        (machineId == null || it.machineId == machineId) &&
            (project == null || it.cwd?.let(::lastSegment) == project) &&
            (status == null || it.status == status) &&
            (activity.isEmpty() || ageBucket(nowMillis, atMillis) in activity) &&
            matchesLookBack(nowMillis, atMillis, lookBack)
    }
    return when (sortBy) {
        SessionSortBy.Recent -> filtered.sortedWith(compareByDescending<SessionSummary> { it.activityAt }.thenBy { it.id })
        SessionSortBy.Title -> filtered.sortedWith(compareBy<SessionSummary> { it.title.lowercase() }.thenByDescending { it.activityAt }.thenBy { it.id })
    }
}

internal fun filterMatches(
    matches: List<SearchMatch>,
    known: List<SessionSummary>,
    status: SessionStatus?,
    activity: Set<AgeBucket> = emptySet(),
    nowMillis: Long = 0,
    lookBack: LookBackWindow = LookBackWindow.All,
    project: String? = null,
    sortBy: SessionSortBy = SessionSortBy.Recent,
    machine: MachineId? = null,
): List<SearchMatch> {
    val listed = known.associateBy { it.key }
    val filtered = matches
        .map { match -> Triple(match, listed[match.key], matchTime(match, listed[match.key])) }
        .filter { (match, session, at) ->
            (machine == null || match.machineId == machine) &&
                (status == null || session?.status == status) &&
                (project == null || session?.cwd?.let(::lastSegment) == project) &&
                (activity.isEmpty() || (at != null && ageBucket(nowMillis, at) in activity)) &&
                (lookBack == LookBackWindow.All || (at != null && matchesLookBack(nowMillis, at, lookBack)))
        }
    return when (sortBy) {
        SessionSortBy.Recent -> filtered.sortedWith(compareByDescending<Triple<SearchMatch, SessionSummary?, Long?>> { it.third ?: 0L }.thenBy { it.first.sessionId }).map { it.first }
        SessionSortBy.Title -> filtered.sortedWith(compareBy<Triple<SearchMatch, SessionSummary?, Long?>> { (it.first.title ?: "").lowercase() }.thenByDescending { it.third ?: 0L }.thenBy { it.first.sessionId }).map { it.first }
    }
}

/**
 * The local machines [search] could reach only through the hosted index, which holds a local
 * machine's sessions only when it syncs them to the cloud. A Droid Computer's are always there.
 */
private fun cloudOnly(search: SearchState.Results, machines: List<MachineUi>): Set<MachineId> = machines
    .filter { it.machine.id.let { id -> id in search.onCloud && id !in search.searching && id !in search.failed } && it.machine.kind == Kind.BYOM && it.status != MachineStatus.Online }
    .mapTo(mutableSetOf()) { it.machine.id }

/**
 * Kept sessions whose title holds the query, as matches without a snippet, on [titlesOnly]: the machines whose
 * full text could not be searched, because the hosted index lacks them or their search did not answer.
 */
private fun keptTitleMatches(search: SearchState.Results, known: List<SessionSummary>, titlesOnly: Set<MachineId>): List<SearchMatch> {
    val matched = search.matches.mapTo(mutableSetOf()) { it.key }
    return known
        .filter { it.machineId in titlesOnly && it.key !in matched && it.title.contains(search.query, ignoreCase = true) }
        .map { SearchMatch(it.machineId, it.id, it.title, it.activityAt * 1000, null) }
}

private fun matchTime(match: SearchMatch, session: SessionSummary?): Long? = session?.activityAt?.times(1000) ?: match.updatedAt

internal const val SEARCH_FILTERS_BUTTON_TAG = "search-filters-button"

/**
 * Desktop's Search (J) & Session Filters sheet (O): top rounded search field, scope tabs
 * (All / Sessions / Pages / Settings / Actions), uppercase mono section header + filter sheet
 * trigger, highlighted session matches, and bottom Look-back window bar (7d / 30d / 90d / All).
 */
@Composable
fun AllSessionsScreen(
    sessions: SessionsState,
    machines: List<MachineUi>,
    search: SearchState,
    onSearch: (query: String, machineIds: Set<MachineId>?) -> Unit,
    onRetry: () -> Unit,
    onBack: () -> Unit,
    onOpen: (machineId: MachineId, sessionId: String, title: String) -> Unit,
    /** Epoch milliseconds. */
    clock: () -> Long = System::currentTimeMillis,
    onNavigateTarget: ((SearchTarget) -> Unit)? = null,
    initialQuery: String = "",
    initialLookBack: LookBackWindow = LookBackWindow.All,
    initialFiltersOpen: Boolean = false,
    onSessionLongPress: ((machineId: MachineId, sessionId: String, title: String) -> Unit)? = null,
) {
    val known = (sessions as? SessionsState.Loaded)?.groups?.flatMap { it.sessions }.orEmpty()
    val colors = FactoryTheme.colors
    val query = rememberTextFieldState(initialQuery)
    var scope by rememberSaveable { mutableStateOf(SearchScope.All) }
    var machineFilter by rememberSaveable(stateSaver = MachineIdSaver) { mutableStateOf<MachineId?>(null) }
    var projectFilter by rememberSaveable { mutableStateOf<String?>(null) }
    var statusFilter by rememberSaveable { mutableStateOf<SessionStatus?>(null) }
    var activityFilter by rememberSaveable { mutableStateOf(emptySet<AgeBucket>()) }
    var lookBack by rememberSaveable { mutableStateOf(initialLookBack) }
    var groupBy by rememberSaveable { mutableStateOf(SessionGroupBy.None) }
    var sortBy by rememberSaveable { mutableStateOf(SessionSortBy.Recent) }
    var filtersOpen by rememberSaveable { mutableStateOf(initialFiltersOpen) }
    var filterNow by remember { mutableLongStateOf(clock()) }

    val pickMachine = { picked: MachineId? ->
        filterNow = clock()
        machineFilter = picked
    }
    val pickProject = { picked: String? ->
        filterNow = clock()
        projectFilter = picked
    }
    val pickStatus = { picked: SessionStatus? ->
        filterNow = clock()
        statusFilter = picked
    }
    val pickActivity = { picked: Set<AgeBucket> ->
        filterNow = clock()
        activityFilter = picked
        if (picked.isNotEmpty()) lookBack = LookBackWindow.All
    }
    val pickLookBack = { picked: LookBackWindow ->
        filterNow = clock()
        lookBack = picked
        activityFilter = emptySet()
    }
    val filtered = machineFilter != null || projectFilter != null || statusFilter != null || activityFilter.isNotEmpty() || lookBack != LookBackWindow.All
    val clearFilters = {
        filterNow = clock()
        machineFilter = null
        projectFilter = null
        statusFilter = null
        activityFilter = emptySet()
        lookBack = LookBackWindow.All
    }
    val expandAllHistory = {
        filterNow = clock()
        lookBack = LookBackWindow.All
        activityFilter = emptySet()
        if (search is SearchState.Results && search.failed.isNotEmpty()) onRetry()
    }

    // A cold search took 7.9 s, so typing waits for a pause rather than asking on every key.
    val runSearch by rememberUpdatedState(onSearch)
    LaunchedEffect(Unit) {
        snapshotFlow { query.text.toString() to machineFilter }.collectLatest { (text, machine) ->
            delay(SEARCH_DEBOUNCE_MS)
            runSearch(text, machine?.let(::setOf))
        }
    }
    val now by produceState(clock() / 1000) {
        while (true) {
            delay(30_000)
            value = clock() / 1000
        }
    }
    val names = remember(machines) { machines.associate { it.machine.id to it.machine.name } }
    val projects = remember(known) { known.mapNotNull { it.cwd?.let(::lastSegment) }.distinct().sortedBy { it.lowercase() } }
    val listedByKey = remember(known) { known.associateBy { it.key } }

    val queryText = query.text.toString().trim()
    val canExpandHistory = lookBack != LookBackWindow.All || activityFilter.isNotEmpty()
    val localItems = localSearchItems(
        filtered = filtered,
        canExpandHistory = canExpandHistory,
        onClearFilters = clearFilters,
        onSearchAllHistory = expandAllHistory,
    )
    val hasTargetNav = onNavigateTarget != null
    val visibleScopes = remember(hasTargetNav) {
        if (hasTargetNav) SearchScope.entries else listOf(SearchScope.All, SearchScope.Sessions, SearchScope.Actions)
    }
    val effectiveScope = if (scope in visibleScopes) scope else SearchScope.All
    val matchedPages = remember(localItems, queryText, hasTargetNav) {
        if (hasTargetNav) matchLocal(localItems, SearchScope.Pages, queryText) else emptyList()
    }
    val matchedSettings = remember(localItems, queryText, hasTargetNav) {
        if (hasTargetNav) matchLocal(localItems, SearchScope.Settings, queryText) else emptyList()
    }
    val matchedActions = remember(localItems, queryText) { matchLocal(localItems, SearchScope.Actions, queryText) }

    val idleSessions = remember(known, machineFilter, projectFilter, statusFilter, activityFilter, lookBack, filterNow, sortBy) {
        filterSessions(known, machineFilter, statusFilter, activityFilter, filterNow, lookBack, projectFilter, sortBy)
    }
    val searchResults = search as? SearchState.Results
    val cloudOnlySet = remember(searchResults, machines) {
        searchResults?.let { cloudOnly(it, machines) }.orEmpty()
    }
    val shownMatches = remember(searchResults, known, cloudOnlySet, machineFilter, statusFilter, activityFilter, filterNow, lookBack, projectFilter, sortBy) {
        if (searchResults == null) {
            emptyList()
        } else {
            filterMatches(
                searchResults.matches + keptTitleMatches(searchResults, known, cloudOnlySet + searchResults.failed),
                known,
                statusFilter,
                activityFilter,
                filterNow,
                lookBack,
                projectFilter,
                sortBy,
                machineFilter,
            )
        }
    }

    val sessionCount = if (searchResults != null) shownMatches.size else idleSessions.size
    val exactTotalMatchCount = if (searchResults != null && shownMatches.isNotEmpty() && shownMatches.all { it.matchCount != null }) {
        shownMatches.sumOf { it.matchCount!! }
    } else {
        null
    }
    val nonSessionMatchesForAll = if (queryText.isEmpty()) 0 else matchedPages.size + matchedSettings.size + matchedActions.size
    val allCount = sessionCount + nonSessionMatchesForAll
    val hasActiveFilterOrLayout = filtered || groupBy != SessionGroupBy.None || sortBy != SessionSortBy.Recent

    val parentFocus = LocalSurfaceFocus.current
    val covered = parentFocus.covered || filtersOpen
    var contentFocused by remember { mutableStateOf(false) }
    val focusManager = LocalFocusManager.current
    val searchFocus = remember { FocusRequester() }
    val imeVisible = WindowInsets.ime.getBottom(LocalDensity.current) > 0
    var didInitialFocus by rememberSaveable { mutableStateOf(false) }
    Box(Modifier.fillMaxSize().background(colors.page)) {
        LaunchedEffect(covered) {
            if (covered) {
                if (contentFocused) focusManager.clearFocus()
            } else if (!didInitialFocus) {
                didInitialFocus = true
                searchFocus.requestFocus()
            }
        }
        CompositionLocalProvider(
            LocalSurfaceFocus provides SurfaceFocus(covered = covered, autoFocusApprovals = false),
        ) {
            Column(
                Modifier
                    .fillMaxSize()
                    .then(if (covered) Modifier.clearAndSetSemantics { hideFromAccessibility() } else Modifier)
                    .onFocusChanged { contentFocused = it.hasFocus }
                    .focusProperties { onEnter = { if (covered) cancelFocusChange() } }
                    .focusGroup()
                    .safeDrawingPadding(),
            ) {
                SearchTopBar(
                    state = query,
                    placeholder = stringResource(effectiveScope.placeholder),
                    focusRequester = searchFocus,
                    onClear = { query.clearText() },
                    onCancel = onBack,
                )
                SearchScopeTabs(
                    scopes = visibleScopes,
                    selected = effectiveScope,
                    allCount = allCount.takeIf { queryText.isNotEmpty() || searchResults != null },
                    sessionsCount = sessionCount.takeIf { queryText.isNotEmpty() || searchResults != null },
                    pagesCount = matchedPages.size.takeIf { queryText.isNotEmpty() && matchedPages.isNotEmpty() },
                    settingsCount = matchedSettings.size.takeIf { queryText.isNotEmpty() && matchedSettings.isNotEmpty() },
                    actionsCount = matchedActions.size.takeIf { queryText.isNotEmpty() && matchedActions.isNotEmpty() },
                    onSelect = { scope = it },
                )
                val list = key(effectiveScope, queryText, machineFilter, projectFilter, statusFilter, activityFilter, lookBack, groupBy, sortBy) {
                    rememberSaveable(saver = LazyListState.Saver) { LazyListState() }
                }
                LazyColumn(
                    modifier = Modifier.fillMaxWidth().weight(1f),
                    state = list,
                    contentPadding = PaddingValues(bottom = 12.dp),
                ) {
                    val showPages = onNavigateTarget != null && (effectiveScope == SearchScope.Pages || (effectiveScope == SearchScope.All && queryText.isNotEmpty() && matchedPages.isNotEmpty()))
                    if (showPages) {
                        item(key = "pages-header") {
                            SearchSectionHeader(label = stringResource(R.string.search_section_pages), showFilterAction = false, filterActive = false, onOpenFilters = {})
                        }
                        if (matchedPages.isEmpty()) {
                            item(key = "pages-empty") { Empty(stringResource(R.string.search_no_targets)) }
                        } else {
                            items(matchedPages, key = { it.id }) { item ->
                                LocalTargetRow(item, queryText) {
                                    item.target?.let(onNavigateTarget)
                                    item.onLocalAction?.invoke()
                                }
                            }
                        }
                    }

                    val showSettings = onNavigateTarget != null && (effectiveScope == SearchScope.Settings || (effectiveScope == SearchScope.All && queryText.isNotEmpty() && matchedSettings.isNotEmpty()))
                    if (showSettings) {
                        item(key = "settings-header") {
                            SearchSectionHeader(label = stringResource(R.string.search_section_settings), showFilterAction = false, filterActive = false, onOpenFilters = {})
                        }
                        if (matchedSettings.isEmpty()) {
                            item(key = "settings-empty") { Empty(stringResource(R.string.search_no_targets)) }
                        } else {
                            items(matchedSettings, key = { it.id }) { item ->
                                LocalTargetRow(item, queryText) {
                                    item.target?.let(onNavigateTarget)
                                    item.onLocalAction?.invoke()
                                }
                            }
                        }
                    }

                    val showActions = effectiveScope == SearchScope.Actions || (effectiveScope == SearchScope.All && queryText.isNotEmpty() && matchedActions.isNotEmpty())
                    if (showActions) {
                        item(key = "actions-header") {
                            SearchSectionHeader(label = stringResource(R.string.search_section_actions), showFilterAction = false, filterActive = false, onOpenFilters = {})
                        }
                        if (matchedActions.isEmpty()) {
                            item(key = "actions-empty") {
                                Empty(stringResource(if (queryText.isEmpty()) R.string.search_no_actions else R.string.search_no_targets))
                            }
                        } else {
                            items(matchedActions, key = { it.id }) { item ->
                                LocalTargetRow(item, queryText) { item.onLocalAction?.invoke() }
                            }
                        }
                    }

                    if (effectiveScope.showsSessions) {
                        item(key = "sessions-header") {
                            SearchSectionHeader(
                                label = if (exactTotalMatchCount != null) {
                                    stringResource(R.string.search_section_sessions, exactTotalMatchCount, shownMatches.size)
                                } else {
                                    stringResource(R.string.search_section_sessions_count, sessionCount)
                                },
                                showFilterAction = true,
                                filterActive = hasActiveFilterOrLayout,
                                onOpenFilters = { filtersOpen = true },
                            )
                        }
                        when (search) {
                            SearchState.Idle -> when (sessions) {
                                SessionsState.Loading -> item(key = "loading") { Progress(stringResource(R.string.all_sessions_loading)) }
                                SessionsState.NoMachine -> item(key = "no machine") { Empty(stringResource(R.string.all_sessions_no_machine)) }
                                is SessionsState.Loaded -> {
                                    if (idleSessions.isEmpty()) {
                                        item(key = "empty") {
                                            if (filtered) Empty(stringResource(R.string.all_sessions_empty), clearFilters) else Empty(stringResource(R.string.all_sessions_none))
                                        }
                                    } else {
                                        when (groupBy) {
                                            SessionGroupBy.None -> {
                                                items(idleSessions, key = { sessionItemKey(it.machineId, it.id) }) { session ->
                                                    SearchSessionRow(
                                                        session = session,
                                                        machine = names[session.machineId] ?: session.machineId.value,
                                                        nowSeconds = now,
                                                        onLongClick = onSessionLongPress?.let { handler -> { handler(session.machineId, session.id, session.title) } },
                                                        onClick = { onOpen(session.machineId, session.id, session.title) },
                                                    )
                                                }
                                            }
                                            SessionGroupBy.Project -> {
                                                val grouped = idleSessions.groupBy { it.cwd?.let(::lastSegment) ?: "" }
                                                grouped.forEach { (projectName, groupSessions) ->
                                                    item(key = "group-project-$projectName") {
                                                        GroupSubheader(projectName.ifEmpty { stringResource(R.string.home_no_folder) })
                                                    }
                                                    items(groupSessions, key = { sessionItemKey(it.machineId, it.id) }) { session ->
                                                        SearchSessionRow(
                                                            session = session,
                                                            machine = names[session.machineId] ?: session.machineId.value,
                                                            nowSeconds = now,
                                                            onLongClick = onSessionLongPress?.let { handler -> { handler(session.machineId, session.id, session.title) } },
                                                            onClick = { onOpen(session.machineId, session.id, session.title) },
                                                        )
                                                    }
                                                }
                                            }
                                            SessionGroupBy.Computer -> {
                                                val grouped = idleSessions.groupBy { it.machineId }
                                                val labels = computerGroupLabels(grouped.keys, names)
                                                grouped.forEach { (machineId, groupSessions) ->
                                                    item(key = "group-computer-${machineId.value}") {
                                                        GroupSubheader(labels.getValue(machineId))
                                                    }
                                                    items(groupSessions, key = { sessionItemKey(it.machineId, it.id) }) { session ->
                                                        SearchSessionRow(
                                                            session = session,
                                                            machine = null,
                                                            nowSeconds = now,
                                                            onLongClick = onSessionLongPress?.let { handler -> { handler(session.machineId, session.id, session.title) } },
                                                            onClick = { onOpen(session.machineId, session.id, session.title) },
                                                        )
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                            is SearchState.Results -> {
                                if (search.failed.isNotEmpty()) {
                                    item(key = "failed") {
                                        Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                                            BasicText(
                                                pluralStringResource(R.plurals.all_sessions_search_failed, search.failed.size, search.failed.sorted().joinToString { names[it] ?: it.value }),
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
                                            pluralStringResource(R.plurals.all_sessions_capped, SessionSearch.LIMIT_SESSIONS, SessionSearch.LIMIT_SESSIONS, search.capped.sorted().joinToString { names[it] ?: it.value }),
                                            Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                                            style = FactoryTheme.type.caption.copy(color = colors.textTertiary),
                                        )
                                    }
                                }
                                if (search.cloudCapped.isNotEmpty()) {
                                    item(key = "cloud capped") {
                                        BasicText(
                                            pluralStringResource(R.plurals.all_sessions_cloud_capped, SessionSearch.HOSTED_LIMIT, SessionSearch.HOSTED_LIMIT, search.cloudCapped.sorted().joinToString { names[it] ?: it.value }),
                                            Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                                            style = FactoryTheme.type.caption.copy(color = colors.textTertiary),
                                        )
                                    }
                                }
                                if (cloudOnlySet.isNotEmpty()) {
                                    item(key = "cloud only") {
                                        BasicText(
                                            pluralStringResource(R.plurals.all_sessions_cloud_only, cloudOnlySet.size, cloudOnlySet.sorted().joinToString { names[it] ?: it.value }),
                                            Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                                            style = FactoryTheme.type.caption.copy(color = colors.textTertiary),
                                        )
                                    }
                                }
                                when {
                                    search.searching.isNotEmpty() -> item(key = "searching") {
                                        Progress(stringResource(R.string.all_sessions_searching, search.searching.sorted().joinToString { names[it] ?: it.value }))
                                    }
                                    search.asked.isEmpty() -> item(key = "nothing asked") { Empty(stringResource(R.string.all_sessions_search_no_machine)) }
                                    shownMatches.isEmpty() && filtered -> item(key = "no matches") { Empty(stringResource(R.string.all_sessions_no_filtered_matches), clearFilters) }
                                    shownMatches.isEmpty() && search.failed.isEmpty() -> item(key = "no matches") {
                                        Empty(stringResource(if (cloudOnlySet.isEmpty()) R.string.all_sessions_no_matches else R.string.all_sessions_no_matches_partial, search.query))
                                    }
                                }
                                val topMatchKey = shownMatches.firstOrNull()?.key
                                when (groupBy) {
                                    SessionGroupBy.None -> {
                                        itemsIndexed(shownMatches, key = { _, it -> sessionItemKey(it.machineId, it.sessionId) }) { index, match ->
                                            val title = match.title ?: stringResource(R.string.all_sessions_untitled)
                                            val listedSession = listedByKey[match.key]
                                            SearchMatchRow(
                                                match = match,
                                                query = search.query,
                                                title = title,
                                                projectName = listedSession?.cwd?.let(::lastSegment),
                                                machineName = names[match.machineId] ?: match.machineId.value,
                                                atMillis = matchTime(match, listedSession),
                                                nowSeconds = now,
                                                highlighted = index == 0,
                                                onLongClick = onSessionLongPress?.let { handler -> { handler(match.machineId, match.sessionId, title) } },
                                                onClick = { onOpen(match.machineId, match.sessionId, title) },
                                            )
                                        }
                                    }
                                    SessionGroupBy.Project -> {
                                        val grouped = shownMatches.groupBy { listedByKey[it.key]?.cwd?.let(::lastSegment) ?: "" }
                                        grouped.forEach { (projectName, groupMatches) ->
                                            item(key = "match-group-project-$projectName") {
                                                GroupSubheader(projectName.ifEmpty { stringResource(R.string.home_no_folder) })
                                            }
                                            items(groupMatches, key = { sessionItemKey(it.machineId, it.sessionId) }) { match ->
                                                val title = match.title ?: stringResource(R.string.all_sessions_untitled)
                                                val listedSession = listedByKey[match.key]
                                                SearchMatchRow(
                                                    match = match,
                                                    query = search.query,
                                                    title = title,
                                                    projectName = null,
                                                    machineName = names[match.machineId] ?: match.machineId.value,
                                                    atMillis = matchTime(match, listedSession),
                                                    nowSeconds = now,
                                                    highlighted = match.key == topMatchKey,
                                                    onLongClick = onSessionLongPress?.let { handler -> { handler(match.machineId, match.sessionId, title) } },
                                                    onClick = { onOpen(match.machineId, match.sessionId, title) },
                                                )
                                            }
                                        }
                                    }
                                    SessionGroupBy.Computer -> {
                                        val grouped = shownMatches.groupBy { it.machineId }
                                        val labels = computerGroupLabels(grouped.keys, names)
                                        grouped.forEach { (machineId, groupMatches) ->
                                            item(key = "match-group-computer-${machineId.value}") {
                                                GroupSubheader(labels.getValue(machineId))
                                            }
                                            items(groupMatches, key = { sessionItemKey(it.machineId, it.sessionId) }) { match ->
                                                val title = match.title ?: stringResource(R.string.all_sessions_untitled)
                                                val listedSession = listedByKey[match.key]
                                                SearchMatchRow(
                                                    match = match,
                                                    query = search.query,
                                                    title = title,
                                                    projectName = listedSession?.cwd?.let(::lastSegment),
                                                    machineName = null,
                                                    atMillis = matchTime(match, listedSession),
                                                    nowSeconds = now,
                                                    highlighted = match.key == topMatchKey,
                                                    onLongClick = onSessionLongPress?.let { handler -> { handler(match.machineId, match.sessionId, title) } },
                                                    onClick = { onOpen(match.machineId, match.sessionId, title) },
                                                )
                                            }
                                        }
                                    }
                                }
                                if (canExpandHistory) {
                                    item(key = "search-all-history") {
                                        SearchAllHistoryRow(onClick = expandAllHistory)
                                    }
                                }
                            }
                        }
                    }
                }
                if (effectiveScope.showsSessions && !imeVisible) {
                    LookBackBar(selected = lookBack, onSelect = pickLookBack)
                }
            }
        }

        SessionFiltersSheet(
            visible = filtersOpen,
            machines = machines,
            projects = projects,
            machineFilter = machineFilter,
            projectFilter = projectFilter,
            statusFilter = statusFilter,
            activityFilter = activityFilter,
            lookBack = lookBack,
            groupBy = groupBy,
            sortBy = sortBy,
            onMachine = pickMachine,
            onProject = pickProject,
            onStatus = pickStatus,
            onActivity = pickActivity,
            onLookBack = pickLookBack,
            onGroupBy = { groupBy = it },
            onSortBy = { sortBy = it },
            onClearAll = clearFilters,
            onDismiss = { filtersOpen = false },
        )
    }
}

@Composable
private fun SearchTopBar(
    state: TextFieldState,
    placeholder: String,
    focusRequester: FocusRequester,
    onClear: () -> Unit,
    onCancel: () -> Unit,
) {
    val colors = FactoryTheme.colors
    val shape = RoundedCornerShape(8.dp)
    val style = FactoryTheme.type.ui.copy(color = colors.textPrimary)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 12.dp, end = 8.dp, top = 8.dp, bottom = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        BasicTextField(
            state = state,
            modifier = Modifier.weight(1f).focusRequester(focusRequester),
            textStyle = style,
            lineLimits = TextFieldLineLimits.SingleLine,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search, autoCorrectEnabled = false),
            cursorBrush = SolidColor(colors.accentFill),
            decorator = { inner ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 42.dp)
                        .background(colors.surface, shape)
                        .border(1.dp, colors.borderInner, shape)
                        .padding(start = 12.dp, end = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Image(
                        painter = painterResource(R.drawable.ic_search),
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                        colorFilter = ColorFilter.tint(colors.textTertiary),
                    )
                    Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                        if (state.text.isEmpty()) {
                            BasicText(
                                placeholder,
                                style = style.copy(color = colors.textTertiary),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        inner()
                    }
                    if (state.text.isNotEmpty()) {
                        val clearLabel = stringResource(R.string.search_clear)
                        Box(
                            modifier = Modifier
                                .size(32.dp)
                                .clickable(role = Role.Button, onClickLabel = clearLabel, onClick = onClear)
                                .semantics { contentDescription = clearLabel },
                            contentAlignment = Alignment.Center,
                        ) {
                            Box(
                                modifier = Modifier.size(18.dp).background(colors.borderInner, CircleShape),
                                contentAlignment = Alignment.Center,
                            ) {
                                Image(
                                    painter = painterResource(R.drawable.ic_x),
                                    contentDescription = null,
                                    modifier = Modifier.size(11.dp),
                                    colorFilter = ColorFilter.tint(colors.textPrimary),
                                )
                            }
                        }
                    }
                }
            },
        )
        Box(
            modifier = Modifier
                .heightIn(min = 40.dp)
                .clickable(role = Role.Button, onClick = onCancel)
                .padding(horizontal = 8.dp),
            contentAlignment = Alignment.Center,
        ) {
            BasicText(
                stringResource(R.string.cancel),
                style = FactoryTheme.type.ui.copy(color = colors.textSecondary),
                maxLines = 1,
            )
        }
    }
}

@Composable
private fun SearchScopeTabs(
    scopes: List<SearchScope>,
    selected: SearchScope,
    allCount: Int?,
    sessionsCount: Int?,
    pagesCount: Int?,
    settingsCount: Int?,
    actionsCount: Int?,
    onSelect: (SearchScope) -> Unit,
) {
    val colors = FactoryTheme.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState())
            .selectableGroup()
            .padding(horizontal = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        scopes.forEach { tab ->
            val active = tab == selected
            val count = when (tab) {
                SearchScope.All -> allCount
                SearchScope.Sessions -> sessionsCount
                SearchScope.Pages -> pagesCount
                SearchScope.Settings -> settingsCount
                SearchScope.Actions -> actionsCount
            }
            val label = stringResource(
                when (tab) {
                    SearchScope.All -> R.string.search_scope_all
                    SearchScope.Sessions -> R.string.search_scope_sessions
                    SearchScope.Pages -> R.string.search_scope_pages
                    SearchScope.Settings -> R.string.search_scope_settings
                    SearchScope.Actions -> R.string.search_scope_actions
                },
            )
            Column(
                modifier = Modifier
                    .heightIn(min = 40.dp)
                    .selectable(selected = active, role = Role.Tab) { onSelect(tab) }
                    .padding(horizontal = 8.dp),
                verticalArrangement = Arrangement.SpaceBetween,
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Row(
                    modifier = Modifier.padding(top = 8.dp, bottom = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    BasicText(
                        text = label,
                        style = FactoryTheme.type.ui.copy(
                            color = if (active) colors.textPrimary else colors.textTertiary,
                            fontWeight = if (active) FontWeight.Medium else FontWeight.Normal,
                        ),
                        maxLines = 1,
                    )
                    if (count != null) {
                        BasicText(
                            text = count.toString(),
                            style = FactoryTheme.type.mono.copy(fontSize = 11.sp, color = colors.textTertiary),
                            maxLines = 1,
                        )
                    }
                }
                Box(
                    Modifier
                        .widthIn(min = 24.dp)
                        .height(2.dp)
                        .background(if (active) colors.textPrimary else Color.Transparent),
                )
            }
        }
    }
    Box(Modifier.fillMaxWidth().height(1.dp).background(colors.borderOuter))
}

@Composable
private fun SearchSectionHeader(
    label: String,
    showFilterAction: Boolean,
    filterActive: Boolean,
    onOpenFilters: () -> Unit,
) {
    val colors = FactoryTheme.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 38.dp)
            .padding(start = 16.dp, end = 8.dp, top = 6.dp, bottom = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (showFilterAction) {
            Image(
                painter = painterResource(R.drawable.ic_corner_down_right),
                contentDescription = null,
                modifier = Modifier.size(13.dp),
                colorFilter = ColorFilter.tint(colors.textTertiary),
            )
            Spacer(Modifier.width(8.dp))
        }
        BasicText(
            text = label,
            modifier = Modifier.weight(1f),
            style = FactoryTheme.type.label.copy(color = colors.textTertiary, letterSpacing = 0.6.sp),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (showFilterAction) {
            val filterLabel = stringResource(R.string.sidebar_filter)
            Box(
                modifier = Modifier
                    .size(40.dp)
                    .testTag(SEARCH_FILTERS_BUTTON_TAG)
                    .clickable(role = Role.Button, onClickLabel = filterLabel, onClick = onOpenFilters)
                    .semantics { contentDescription = filterLabel },
                contentAlignment = Alignment.Center,
            ) {
                Image(
                    painter = painterResource(R.drawable.ic_list_filter),
                    contentDescription = null,
                    modifier = Modifier.size(16.dp),
                    colorFilter = ColorFilter.tint(if (filterActive) colors.accentText else colors.textTertiary),
                )
                if (filterActive) {
                    Box(
                        Modifier
                            .align(Alignment.TopEnd)
                            .padding(top = 8.dp, end = 8.dp)
                            .size(6.dp)
                            .background(colors.accentFill, CircleShape),
                    )
                }
            }
        }
    }
}

@Composable
private fun GroupSubheader(title: String) {
    BasicText(
        text = title.uppercase(),
        modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 10.dp, bottom = 4.dp),
        style = FactoryTheme.type.label.copy(color = FactoryTheme.colors.textTertiary, letterSpacing = 0.6.sp),
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
    )
}

private fun sessionItemKey(machineId: MachineId, sessionId: String): String =
    "${machineId.value.length}:${machineId.value}:$sessionId"

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun SearchSessionRow(
    session: SessionSummary,
    machine: String?,
    nowSeconds: Long,
    onLongClick: (() -> Unit)? = null,
    onClick: () -> Unit,
) {
    val colors = FactoryTheme.colors
    val haptics = LocalHapticFeedback.current
    val actionsLabel = stringResource(R.string.session_row_actions)
    val age = relativeAge(nowSeconds, session.activityAt)
    val ageText = if (age == "now") age else stringResource(R.string.search_relative_ago, age)
    val meta = listOfNotNull(session.cwd?.let(::lastSegment), machine, ageText).joinToString(" · ")
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 52.dp)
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
            .padding(horizontal = 16.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Image(
            painter = painterResource(R.drawable.ic_message_square),
            contentDescription = null,
            modifier = Modifier.padding(top = 3.dp).size(15.dp),
            colorFilter = ColorFilter.tint(colors.textTertiary),
        )
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                BasicText(
                    text = session.title,
                    modifier = Modifier.weight(1f),
                    style = FactoryTheme.type.ui.copy(color = colors.textPrimary, fontWeight = FontWeight.Medium),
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
            }
            BasicText(
                text = meta,
                style = FactoryTheme.type.mono.copy(color = colors.textTertiary),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun SearchMatchRow(
    match: SearchMatch,
    query: String,
    title: String,
    projectName: String?,
    machineName: String?,
    atMillis: Long?,
    nowSeconds: Long,
    highlighted: Boolean,
    onLongClick: (() -> Unit)? = null,
    onClick: () -> Unit,
) {
    val colors = FactoryTheme.colors
    val haptics = LocalHapticFeedback.current
    val actionsLabel = stringResource(R.string.session_row_actions)
    val highlightColor = if (colors.isDark) colors.accentFill else colors.accentText
    val ageText = atMillis?.let {
        val age = relativeAge(nowSeconds, it / 1000)
        if (age == "now") age else stringResource(R.string.search_relative_ago, age)
    }
    val meta = listOfNotNull(projectName, machineName?.takeIf { it.isNotBlank() }, ageText).joinToString(" · ")
    val press = Modifier.combinedClickable(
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
    val cardModifier = if (highlighted) {
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 8.dp, vertical = 2.dp)
            .background(colors.surface, RoundedCornerShape(8.dp))
            .then(press)
            .padding(horizontal = 10.dp, vertical = 10.dp)
    } else {
        Modifier
            .fillMaxWidth()
            .then(press)
            .padding(horizontal = 18.dp, vertical = 10.dp)
    }
    Row(
        modifier = cardModifier,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Image(
            painter = painterResource(R.drawable.ic_message_square),
            contentDescription = null,
            modifier = Modifier.padding(top = 3.dp).size(15.dp),
            colorFilter = ColorFilter.tint(colors.textTertiary),
        )
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                BasicText(
                    text = highlightQuery(title, query, highlightColor),
                    modifier = Modifier.weight(1f),
                    style = FactoryTheme.type.ui.copy(color = colors.textPrimary, fontWeight = FontWeight.Medium),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                val matchCount = match.matchCount
                if (matchCount != null && matchCount > 1) {
                    BasicText(
                        text = pluralStringResource(R.plurals.search_match_count, matchCount, matchCount),
                        modifier = Modifier.padding(start = 8.dp),
                        style = FactoryTheme.type.mono.copy(color = colors.textTertiary),
                        maxLines = 1,
                    )
                }
            }
            if (meta.isNotEmpty()) {
                BasicText(
                    text = meta,
                    style = FactoryTheme.type.mono.copy(color = colors.textTertiary),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            match.snippet?.let { snippet ->
                val text = buildAnnotatedString {
                    append(snippet.text)
                    snippet.marks.forEach {
                        addStyle(SpanStyle(color = highlightColor, fontWeight = FontWeight.Bold), it.first, it.last + 1)
                    }
                }
                BasicText(
                    text = text,
                    style = FactoryTheme.type.caption.copy(color = colors.textSecondary, lineHeight = 20.sp),
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun SearchAllHistoryRow(onClick: () -> Unit) {
    val colors = FactoryTheme.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 18.dp, vertical = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Image(
            painter = painterResource(R.drawable.ic_clock),
            contentDescription = null,
            modifier = Modifier.padding(top = 2.dp).size(15.dp),
            colorFilter = ColorFilter.tint(colors.textTertiary),
        )
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            BasicText(
                stringResource(R.string.search_all_history),
                style = FactoryTheme.type.ui.copy(color = colors.textPrimary),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            BasicText(
                stringResource(R.string.search_all_history_body),
                style = FactoryTheme.type.caption.copy(color = colors.textTertiary),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun LocalTargetRow(item: LocalSearchItem, query: String, onClick: () -> Unit) {
    val colors = FactoryTheme.colors
    val highlightColor = if (colors.isDark) colors.accentFill else colors.accentText
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 52.dp)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Image(
            painter = painterResource(item.icon),
            contentDescription = null,
            modifier = Modifier.size(16.dp),
            colorFilter = ColorFilter.tint(colors.textTertiary),
        )
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            BasicText(
                text = highlightQuery(item.title, query, highlightColor),
                style = FactoryTheme.type.ui.copy(color = colors.textPrimary),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            BasicText(
                text = item.subtitle,
                style = FactoryTheme.type.caption.copy(color = colors.textTertiary),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun LookBackBar(selected: LookBackWindow, onSelect: (LookBackWindow) -> Unit) {
    val colors = FactoryTheme.colors
    Box(Modifier.fillMaxWidth().height(1.dp).background(colors.borderOuter))
    FlowRow(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalArrangement = Arrangement.spacedBy(6.dp),
        itemVerticalAlignment = Alignment.CenterVertically,
    ) {
        BasicText(
            text = stringResource(R.string.search_look_back),
            modifier = Modifier.padding(end = 12.dp),
            style = FactoryTheme.type.caption.copy(color = colors.textSecondary),
            maxLines = 1,
        )
        Row(
            modifier = Modifier
                .horizontalScroll(rememberScrollState())
                .selectableGroup(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            LookBackWindow.entries.forEach { window ->
                val active = window == selected
                val shape = RoundedCornerShape(6.dp)
                val label = stringResource(
                    when (window) {
                        LookBackWindow.SevenDays -> R.string.search_look_back_7d
                        LookBackWindow.ThirtyDays -> R.string.search_look_back_30d
                        LookBackWindow.NinetyDays -> R.string.search_look_back_90d
                        LookBackWindow.All -> R.string.search_look_back_all
                    },
                )
                Box(
                    modifier = Modifier
                        .widthIn(min = 44.dp)
                        .heightIn(min = 44.dp)
                        .background(if (active) colors.textPrimary else colors.page, shape)
                        .then(if (active) Modifier else Modifier.border(1.dp, colors.borderInner, shape))
                        .selectable(selected = active, role = Role.RadioButton) { onSelect(window) }
                        .padding(horizontal = 12.dp, vertical = 6.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    BasicText(
                        text = label,
                        style = FactoryTheme.type.caption.copy(
                            color = if (active) colors.page else colors.textSecondary,
                            fontWeight = if (active) FontWeight.Medium else FontWeight.Normal,
                        ),
                        maxLines = 1,
                    )
                }
            }
        }
    }
}

@Composable
internal fun SessionFiltersSheet(
    visible: Boolean,
    machines: List<MachineUi>,
    projects: List<String>,
    machineFilter: MachineId?,
    projectFilter: String?,
    statusFilter: SessionStatus?,
    activityFilter: Set<AgeBucket>,
    lookBack: LookBackWindow,
    groupBy: SessionGroupBy,
    sortBy: SessionSortBy,
    onMachine: (MachineId?) -> Unit,
    onProject: (String?) -> Unit,
    onStatus: (SessionStatus?) -> Unit,
    onActivity: (Set<AgeBucket>) -> Unit,
    onLookBack: (LookBackWindow) -> Unit,
    onGroupBy: (SessionGroupBy) -> Unit,
    onSortBy: (SessionSortBy) -> Unit,
    onClearAll: () -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = FactoryTheme.colors
    var subView by rememberSaveable { mutableStateOf<FilterSubView?>(null) }
    LaunchedEffect(visible) { if (!visible) subView = null }

    val activitySummary = when {
        activityFilter.isNotEmpty() -> if (activityFilter.size == 1) bucketLabel(activityFilter.first()) else "${activityFilter.size} selected"
        else -> when (lookBack) {
            LookBackWindow.SevenDays -> stringResource(R.string.search_window_7d)
            LookBackWindow.ThirtyDays -> stringResource(R.string.search_window_30d)
            LookBackWindow.NinetyDays -> stringResource(R.string.search_window_90d)
            LookBackWindow.All -> stringResource(R.string.all_sessions_all)
        }
    }
    val machineLabels = remember(machines) {
        computerGroupLabels(machines.map { it.machine.id }, machines.associate { it.machine.id to it.machine.name })
    }
    val computerSummary = machineFilter?.let { id -> machineLabels[id] ?: id.value }
        ?: stringResource(R.string.all_sessions_all)
    val projectSummary = projectFilter ?: stringResource(R.string.all_sessions_all)
    val statusSummary = statusFilter?.let { statusLabel(it) } ?: stringResource(R.string.all_sessions_all)
    val groupSummary = stringResource(
        when (groupBy) {
            SessionGroupBy.None -> R.string.search_group_none
            SessionGroupBy.Project -> R.string.search_group_project
            SessionGroupBy.Computer -> R.string.search_group_computer
        },
    )
    val sortSummary = stringResource(
        when (sortBy) {
            SessionSortBy.Recent -> R.string.search_sort_recent
            SessionSortBy.Title -> R.string.search_sort_title
        },
    )

    BottomSheet(visible = visible, onDismiss = {
        if (subView != null) subView = null else onDismiss()
    }) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp)) {
            when (val current = subView) {
                null -> {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        SectionLabel(stringResource(R.string.search_filters_title), Modifier.weight(1f))
                        if (machineFilter != null || projectFilter != null || statusFilter != null || activityFilter.isNotEmpty() || lookBack != LookBackWindow.All) {
                            Box(
                                modifier = Modifier
                                    .heightIn(min = 32.dp)
                                    .clickable(role = Role.Button, onClick = onClearAll)
                                    .padding(horizontal = 4.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                BasicText(stringResource(R.string.all_sessions_clear_filters), style = FactoryTheme.type.caption.copy(color = colors.accentText))
                            }
                        }
                    }
                    FilterDisclosureRow(stringResource(R.string.search_filter_last_activity), activitySummary) { subView = FilterSubView.LastActivity }
                    if (projects.isNotEmpty()) {
                        FilterDisclosureRow(stringResource(R.string.search_filter_project), projectSummary) { subView = FilterSubView.Project }
                    }
                    FilterDisclosureRow(stringResource(R.string.search_filter_computer), computerSummary) { subView = FilterSubView.Computer }
                    FilterDisclosureRow(stringResource(R.string.search_filter_status), statusSummary) { subView = FilterSubView.Status }
                    Box(Modifier.fillMaxWidth().padding(vertical = 8.dp).height(1.dp).background(colors.borderOuter))
                    FilterDisclosureRow(stringResource(R.string.search_filter_group_by), groupSummary) { subView = FilterSubView.GroupBy }
                    FilterDisclosureRow(stringResource(R.string.search_filter_sort_by), sortSummary) { subView = FilterSubView.SortBy }
                }
                FilterSubView.LastActivity -> {
                    FilterSubHeader(stringResource(R.string.search_filter_last_activity)) { subView = null }
                    FilterChoiceRow(
                        label = stringResource(R.string.all_sessions_all),
                        selected = activityFilter.isEmpty() && lookBack == LookBackWindow.All,
                    ) {
                        onLookBack(LookBackWindow.All)
                        subView = null
                    }
                    listOf(
                        LookBackWindow.SevenDays to R.string.search_window_7d,
                        LookBackWindow.ThirtyDays to R.string.search_window_30d,
                        LookBackWindow.NinetyDays to R.string.search_window_90d,
                    ).forEach { (window, resId) ->
                        FilterChoiceRow(
                            label = stringResource(resId),
                            selected = activityFilter.isEmpty() && lookBack == window,
                        ) {
                            onLookBack(window)
                            subView = null
                        }
                    }
                    Box(Modifier.fillMaxWidth().padding(vertical = 6.dp).height(1.dp).background(colors.borderOuter))
                    AgeBucket.entries.forEach { bucket ->
                        val picked = bucket in activityFilter
                        FilterChoiceRow(label = bucketLabel(bucket), selected = picked, multiSelect = true) {
                            onActivity(if (picked) activityFilter - bucket else activityFilter + bucket)
                        }
                    }
                }
                FilterSubView.Project -> {
                    FilterSubHeader(stringResource(R.string.search_filter_project)) { subView = null }
                    FilterChoiceRow(stringResource(R.string.all_sessions_all), selected = projectFilter == null) {
                        onProject(null)
                        subView = null
                    }
                    projects.forEach { project ->
                        FilterChoiceRow(project, selected = projectFilter == project) {
                            onProject(project)
                            subView = null
                        }
                    }
                }
                FilterSubView.Computer -> {
                    FilterSubHeader(stringResource(R.string.search_filter_computer)) { subView = null }
                    FilterChoiceRow(stringResource(R.string.all_sessions_all), selected = machineFilter == null) {
                        onMachine(null)
                        subView = null
                    }
                    machines.forEach { ui ->
                        FilterChoiceRow(machineLabels[ui.machine.id] ?: ui.machine.name, selected = machineFilter == ui.machine.id) {
                            onMachine(ui.machine.id)
                            subView = null
                        }
                    }
                }
                FilterSubView.Status -> {
                    FilterSubHeader(stringResource(R.string.search_filter_status)) { subView = null }
                    FilterChoiceRow(stringResource(R.string.all_sessions_all), selected = statusFilter == null) {
                        onStatus(null)
                        subView = null
                    }
                    STATUS_FILTERS.forEach { status ->
                        FilterChoiceRow(statusLabel(status), selected = statusFilter == status) {
                            onStatus(status)
                            subView = null
                        }
                    }
                }
                FilterSubView.GroupBy -> {
                    FilterSubHeader(stringResource(R.string.search_filter_group_by)) { subView = null }
                    listOf(
                        SessionGroupBy.None to R.string.search_group_none,
                        SessionGroupBy.Project to R.string.search_group_project,
                        SessionGroupBy.Computer to R.string.search_group_computer,
                    ).forEach { (option, resId) ->
                        FilterChoiceRow(stringResource(resId), selected = groupBy == option) {
                            onGroupBy(option)
                            subView = null
                        }
                    }
                }
                FilterSubView.SortBy -> {
                    FilterSubHeader(stringResource(R.string.search_filter_sort_by)) { subView = null }
                    listOf(
                        SessionSortBy.Recent to R.string.search_sort_recent,
                        SessionSortBy.Title to R.string.search_sort_title,
                    ).forEach { (option, resId) ->
                        FilterChoiceRow(stringResource(resId), selected = sortBy == option) {
                            onSortBy(option)
                            subView = null
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun FilterDisclosureRow(label: String, value: String, onClick: () -> Unit) {
    val colors = FactoryTheme.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        BasicText(
            text = label,
            modifier = Modifier.weight(1f),
            style = FactoryTheme.type.ui.copy(fontSize = 15.sp, color = colors.textPrimary),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Spacer(Modifier.width(12.dp))
        BasicText(
            text = value,
            style = FactoryTheme.type.ui.copy(color = colors.textSecondary),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Spacer(Modifier.width(6.dp))
        Image(
            painter = painterResource(R.drawable.ic_chevron_right),
            contentDescription = null,
            modifier = Modifier.size(14.dp),
            colorFilter = ColorFilter.tint(colors.textTertiary),
        )
    }
}

@Composable
private fun FilterSubHeader(title: String, onBack: () -> Unit) {
    val colors = FactoryTheme.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 44.dp)
            .clickable(role = Role.Button, onClickLabel = stringResource(R.string.back), onClick = onBack)
            .padding(bottom = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Image(
            painter = painterResource(R.drawable.ic_chevron_left),
            contentDescription = stringResource(R.string.back),
            modifier = Modifier.size(16.dp),
            colorFilter = ColorFilter.tint(colors.textSecondary),
        )
        BasicText(
            text = title,
            style = FactoryTheme.type.ui.copy(fontWeight = FontWeight.Medium, color = colors.textPrimary),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun FilterChoiceRow(label: String, selected: Boolean, multiSelect: Boolean = false, onClick: () -> Unit) {
    val colors = FactoryTheme.colors
    val rowModifier = if (multiSelect) {
        Modifier.toggleable(value = selected, role = Role.Checkbox, onValueChange = { onClick() })
    } else {
        Modifier.selectable(selected = selected, role = Role.RadioButton, onClick = onClick)
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 44.dp)
            .then(rowModifier)
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        BasicText(
            text = label,
            modifier = Modifier.weight(1f),
            style = FactoryTheme.type.ui.copy(color = if (selected) colors.textPrimary else colors.textSecondary, fontWeight = if (selected) FontWeight.Medium else FontWeight.Normal),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (selected) {
            Image(
                painter = painterResource(R.drawable.ic_check),
                contentDescription = null,
                modifier = Modifier.size(15.dp),
                colorFilter = ColorFilter.tint(colors.accentText),
            )
        }
    }
}

@Composable
private fun localSearchItems(
    filtered: Boolean,
    canExpandHistory: Boolean,
    onClearFilters: () -> Unit,
    onSearchAllHistory: () -> Unit,
): List<LocalSearchItem> {
    val items = mutableListOf(
        LocalSearchItem(
            id = "page-new-session",
            scope = SearchScope.Pages,
            icon = R.drawable.ic_plus,
            title = stringResource(R.string.sidebar_new_session),
            subtitle = stringResource(R.string.search_page_new_session_body),
            keywords = "new session chat home start",
            target = SearchTarget.NewSession,
        ),
        LocalSearchItem(
            id = "page-automations",
            scope = SearchScope.Pages,
            icon = R.drawable.ic_arrow_right_left,
            title = stringResource(R.string.sidebar_automations),
            subtitle = stringResource(R.string.search_page_automations_body),
            keywords = "automations scheduled workflows triggers",
            target = SearchTarget.Automations,
        ),
        LocalSearchItem(
            id = "page-missions",
            scope = SearchScope.Pages,
            icon = R.drawable.ic_flag,
            title = stringResource(R.string.missions_title),
            subtitle = stringResource(R.string.search_page_missions_body),
            keywords = "mission control orchestrator workers",
            target = SearchTarget.Missions,
        ),
        LocalSearchItem(
            id = "page-inbox",
            scope = SearchScope.Pages,
            icon = R.drawable.ic_inbox,
            title = stringResource(R.string.inbox_title),
            subtitle = stringResource(R.string.search_page_inbox_body),
            keywords = "inbox approvals permissions questions",
            target = SearchTarget.Inbox,
        ),
        LocalSearchItem(
            id = "page-settings",
            scope = SearchScope.Pages,
            icon = R.drawable.ic_settings,
            title = stringResource(R.string.settings_title),
            subtitle = stringResource(R.string.search_page_settings_body),
            keywords = "settings preferences diagnostics account",
            target = SearchTarget.Settings,
        ),
        LocalSearchItem(
            id = "setting-general",
            scope = SearchScope.Settings,
            icon = R.drawable.ic_settings,
            title = stringResource(R.string.settings_general),
            subtitle = stringResource(R.string.search_setting_general_body),
            keywords = "settings general account model defaults autonomy",
            target = SearchTarget.SettingsGeneral,
        ),
        LocalSearchItem(
            id = "setting-appearance",
            scope = SearchScope.Settings,
            icon = R.drawable.ic_palette,
            title = stringResource(R.string.settings_appearance),
            subtitle = stringResource(R.string.search_setting_appearance_body),
            keywords = "settings appearance theme dark light preset colors",
            target = SearchTarget.SettingsAppearance,
        ),
        LocalSearchItem(
            id = "setting-notifications",
            scope = SearchScope.Settings,
            icon = R.drawable.ic_bell,
            title = stringResource(R.string.settings_notifications),
            subtitle = stringResource(R.string.search_setting_notifications_body),
            keywords = "settings notifications alerts foreground",
            target = SearchTarget.SettingsNotifications,
        ),
    )
    if (canExpandHistory) {
        items += LocalSearchItem(
            id = "action-all-history",
            scope = SearchScope.Actions,
            icon = R.drawable.ic_clock,
            title = stringResource(R.string.search_all_history),
            subtitle = stringResource(R.string.search_action_all_history_body),
            keywords = "search all history look back window",
            onLocalAction = onSearchAllHistory,
        )
    }
    if (filtered) {
        items += LocalSearchItem(
            id = "action-clear-filters",
            scope = SearchScope.Actions,
            icon = R.drawable.ic_x,
            title = stringResource(R.string.search_action_clear_filters),
            subtitle = stringResource(R.string.search_action_clear_filters_body),
            keywords = "clear reset filters",
            onLocalAction = onClearFilters,
        )
    }
    return items
}

private fun matchLocal(items: List<LocalSearchItem>, scope: SearchScope, query: String): List<LocalSearchItem> {
    val scoped = items.filter { it.scope == scope }
    if (query.isEmpty()) return scoped
    return scoped.filter {
        it.title.contains(query, ignoreCase = true) ||
            it.subtitle.contains(query, ignoreCase = true) ||
            it.keywords.contains(query, ignoreCase = true)
    }
}

private fun highlightQuery(text: String, query: String, color: Color): AnnotatedString {
    val trimmed = query.trim()
    if (trimmed.isEmpty()) return AnnotatedString(text)
    return buildAnnotatedString {
        append(text)
        var start = 0
        while (start < text.length) {
            val found = text.indexOf(trimmed, startIndex = start, ignoreCase = true)
            if (found < 0) break
            addStyle(SpanStyle(color = color), found, found + trimmed.length)
            start = found + trimmed.length
        }
    }
}

@Composable
private fun Progress(text: String) {
    Row(Modifier.heightIn(min = 48.dp).padding(start = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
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

internal fun computerGroupLabels(machineIds: Iterable<MachineId>, names: Map<MachineId, String>): Map<MachineId, String> {
    val distinct = machineIds.distinct()
    val raw = distinct.associateWith { names[it]?.takeIf(String::isNotBlank) ?: it.value }
    val duplicateNames = raw.values.groupingBy { it.lowercase() }.eachCount().filterValues { it > 1 }.keys
    return raw.mapValues { (id, name) ->
        if (name.lowercase() in duplicateNames && name != id.value) "$name (${id.value})" else name
    }
}

private const val SEARCH_DEBOUNCE_MS = 400L
