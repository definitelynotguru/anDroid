package dev.parthd.android.automations

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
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
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.parthd.android.LocalSidebarToggle
import dev.parthd.android.R
import dev.parthd.android.SidebarToggle
import dev.parthd.android.cloud.CloudState
import dev.parthd.android.home.LoadingRow
import dev.parthd.android.sessions.relativeAge
import dev.parthd.android.ui.components.BottomSheet
import dev.parthd.android.ui.components.ButtonStyle
import dev.parthd.android.ui.components.FactoryButton
import dev.parthd.android.ui.components.LocalSurfaceFocus
import dev.parthd.android.ui.components.PullToRefresh
import dev.parthd.android.ui.components.SectionLabel
import dev.parthd.android.ui.components.Spinner
import dev.parthd.android.ui.components.StatusDot
import dev.parthd.android.ui.components.SurfaceFocus
import dev.parthd.android.ui.theme.FactoryTheme
import dev.parthd.protocol.CiJob
import kotlinx.coroutines.delay

internal const val AUTOMATIONS_REFRESH_TAG = "automations refresh"
internal const val AUTOMATIONS_TAB_PRIVATE_TAG = "automations tab private"
internal const val AUTOMATIONS_TAB_SHARED_TAG = "automations tab shared"
internal const val AUTOMATIONS_SEARCH_TAG = "automations search"
internal const val AUTOMATIONS_FILTER_TAG = "automations filter"
internal const val AUTOMATIONS_LIST_TAG = "automations list"
internal const val AUTOMATIONS_DETAIL_SHEET_TAG = "automations detail sheet"
internal const val AUTOMATIONS_FILTER_SHEET_TAG = "automations filter sheet"

internal fun automationRowTag(key: String) = "automation row $key"

private val SearchBoxShape = RoundedCornerShape(6.dp)
private val CodeBoxShape = RoundedCornerShape(6.dp)
private const val AGE_TICK_MILLIS = 30_000L

/**
 * Desktop's Automations screen (artboard K), read-only over [AutomationsRepository].
 * A null [state] represents a signed-out session.
 */
@Composable
internal fun AutomationsScreen(
    state: CloudState<AutomationLists>?,
    refreshing: Boolean = false,
    onRefresh: () -> Unit = {},
    onOpenWeb: ((String) -> Unit)? = null,
    clock: () -> Long = System::currentTimeMillis,
) {
    val colors = FactoryTheme.colors
    val now by produceState(clock()) {
        while (true) {
            delay(AGE_TICK_MILLIS)
            value = clock()
        }
    }
    var activeTab by rememberSaveable { mutableStateOf(AutomationsTab.Private) }
    var triggerFilter by rememberSaveable { mutableStateOf(TriggerFilter.All) }
    var statusFilter by rememberSaveable { mutableStateOf(StatusFilter.All) }
    var filterSheetOpen by rememberSaveable { mutableStateOf(false) }
    var selectedKey by rememberSaveable { mutableStateOf<String?>(null) }
    val searchState = rememberTextFieldState()

    val loaded = (state as? CloudState.Loaded)?.value
    val cloudLabel = stringResource(R.string.automations_runs_on_cloud)
    val computerLabel = stringResource(R.string.automations_runs_on_computer)
    val privateItems = loaded?.itemsFor(AutomationsTab.Private).orEmpty()
    val sharedItems = loaded?.itemsFor(AutomationsTab.Shared).orEmpty()
    val allItems = privateItems + sharedItems
    val selectedItem = selectedKey?.let { key -> allItems.firstOrNull { it.key == key } }
    LaunchedEffect(loaded, selectedKey, selectedItem) {
        if (loaded != null && selectedKey != null && selectedItem == null) {
            selectedKey = null
        }
    }
    val tabItems = if (activeTab == AutomationsTab.Private) privateItems else sharedItems
    val query = searchState.text.toString()
    val hasActiveFilter = triggerFilter != TriggerFilter.All || statusFilter != StatusFilter.All
    val filteredItems = tabItems.filter { it.matches(query, triggerFilter, statusFilter, cloudLabel, computerLabel) }

    val parentFocus = LocalSurfaceFocus.current
    val covered = parentFocus.covered || filterSheetOpen || selectedItem != null
    var contentFocused by remember { mutableStateOf(false) }
    val focusManager = LocalFocusManager.current

    Box(Modifier.fillMaxSize()) {
        LaunchedEffect(covered) { if (covered && contentFocused) focusManager.clearFocus() }
        CompositionLocalProvider(
            LocalSurfaceFocus provides SurfaceFocus(covered = covered, autoFocusApprovals = false),
        ) {
            Column(
                Modifier
                    .fillMaxSize()
                    .background(colors.page)
                    .then(if (covered) Modifier.clearAndSetSemantics { hideFromAccessibility() } else Modifier)
                    .onFocusChanged { contentFocused = it.hasFocus }
                    .focusProperties { onEnter = { if (covered) cancelFocusChange() } }
                    .focusGroup()
                    .safeDrawingPadding(),
            ) {
                val sidebarToggle = LocalSidebarToggle.current
                if (sidebarToggle != null) {
                    Row(Modifier.fillMaxWidth().height(48.dp), verticalAlignment = Alignment.CenterVertically) {
                        SidebarToggle(sidebarToggle)
                    }
                }
                HeaderRow(
                    topPadding = sidebarToggle == null,
                    refreshing = refreshing,
                    canRefresh = state != null,
                    onRefresh = onRefresh,
                )
                TabsRow(
                    activeTab = activeTab,
                    privateCount = loaded?.countFor(AutomationsTab.Private),
                    sharedCount = loaded?.countFor(AutomationsTab.Shared),
                    onSelect = { activeTab = it },
                )
                when (state) {
                    null -> CenteredMessage(stringResource(R.string.automations_signed_out))
                    CloudState.Loading -> Box(Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 12.dp)) {
                        LoadingRow(stringResource(R.string.automations_loading))
                    }
                    CloudState.Failed -> ErrorState(onRetry = onRefresh)
                    is CloudState.Loaded -> {
                        SearchAndFilterRow(
                            searchState = searchState,
                            hasActiveFilter = hasActiveFilter,
                            onOpenFilter = { filterSheetOpen = true },
                        )
                        if (hasActiveFilter) {
                            ActiveFilterBar(
                                triggerFilter = triggerFilter,
                                statusFilter = statusFilter,
                                onClear = {
                                    triggerFilter = TriggerFilter.All
                                    statusFilter = StatusFilter.All
                                },
                            )
                        }
                        ColumnHeaderRow()
                        val listState = rememberLazyListState()
                        val filterKey = listOf(activeTab, query, triggerFilter, statusFilter)
                        var lastFilterKey by remember { mutableStateOf(filterKey) }
                        LaunchedEffect(filterKey) {
                            if (filterKey != lastFilterKey) {
                                lastFilterKey = filterKey
                                if (listState.firstVisibleItemIndex != 0 || listState.firstVisibleItemScrollOffset != 0) {
                                    listState.scrollToItem(0)
                                }
                            }
                        }
                        PullToRefresh(refreshing, onRefresh, Modifier.fillMaxWidth().weight(1f)) {
                            LazyColumn(
                                modifier = Modifier.fillMaxWidth().weight(1f).testTag(AUTOMATIONS_LIST_TAG),
                                state = listState,
                                contentPadding = PaddingValues(bottom = 16.dp),
                            ) {
                                if (filteredItems.isEmpty()) {
                                    item(key = "empty") {
                                        EmptyListState(
                                            activeTab = activeTab,
                                            filtered = query.isNotBlank() || hasActiveFilter,
                                            githubConnected = state.value.githubConnected,
                                            onClearFilters = {
                                                searchState.clearText()
                                                triggerFilter = TriggerFilter.All
                                                statusFilter = StatusFilter.All
                                            },
                                        )
                                    }
                                } else {
                                    items(filteredItems, key = { it.key }) { item ->
                                        AutomationRow(
                                            item = item,
                                            cloudLabel = cloudLabel,
                                            computerLabel = computerLabel,
                                            onClick = { selectedKey = item.key },
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        AutomationFilterSheet(
            visible = filterSheetOpen,
            triggerFilter = triggerFilter,
            statusFilter = statusFilter,
            onTriggerChange = { triggerFilter = it },
            onStatusChange = { statusFilter = it },
            onReset = {
                triggerFilter = TriggerFilter.All
                statusFilter = StatusFilter.All
            },
            onDismiss = { filterSheetOpen = false },
        )
        AutomationDetailSheet(
            item = selectedItem,
            cloudLabel = cloudLabel,
            computerLabel = computerLabel,
            nowMs = now,
            onOpenWeb = onOpenWeb,
            onDismiss = { selectedKey = null },
        )
    }
}

@Composable
private fun HeaderRow(
    topPadding: Boolean,
    refreshing: Boolean,
    canRefresh: Boolean,
    onRefresh: () -> Unit,
) {
    val colors = FactoryTheme.colors
    Row(
        Modifier
            .fillMaxWidth()
            .padding(start = 16.dp, end = 12.dp, top = if (topPadding) 16.dp else 4.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        BasicText(
            stringResource(R.string.automations_title),
            Modifier.weight(1f, fill = false),
            style = FactoryTheme.type.title.copy(
                fontSize = 24.sp,
                lineHeight = 30.sp,
                fontWeight = FontWeight.Medium,
                color = colors.textPrimary,
            ),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (canRefresh) {
            val refreshLabel = stringResource(R.string.automations_refresh)
            Spacer(Modifier.width(4.dp))
            Box(
                Modifier
                    .size(44.dp)
                    .clickable(role = Role.Button, onClickLabel = refreshLabel, onClick = onRefresh)
                    .semantics { contentDescription = refreshLabel }
                    .testTag(AUTOMATIONS_REFRESH_TAG),
                contentAlignment = Alignment.Center,
            ) {
                if (refreshing) {
                    Spinner()
                } else {
                    Image(
                        painterResource(R.drawable.ic_refresh_cw),
                        null,
                        Modifier.size(16.dp),
                        colorFilter = ColorFilter.tint(colors.textSecondary),
                    )
                }
            }
        }
    }
}

@Composable
private fun TabsRow(
    activeTab: AutomationsTab,
    privateCount: Int?,
    sharedCount: Int?,
    onSelect: (AutomationsTab) -> Unit,
) {
    val colors = FactoryTheme.colors
    Row(
        Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState())
            .padding(horizontal = 16.dp),
        horizontalArrangement = Arrangement.spacedBy(20.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        TabItem(
            label = stringResource(R.string.automations_tab_private),
            count = privateCount,
            selected = activeTab == AutomationsTab.Private,
            tag = AUTOMATIONS_TAB_PRIVATE_TAG,
            onClick = { onSelect(AutomationsTab.Private) },
        )
        TabItem(
            label = stringResource(R.string.automations_tab_shared),
            count = sharedCount,
            selected = activeTab == AutomationsTab.Shared,
            tag = AUTOMATIONS_TAB_SHARED_TAG,
            onClick = { onSelect(AutomationsTab.Shared) },
        )
    }
    Box(Modifier.fillMaxWidth().height(1.dp).background(colors.borderOuter))
}

@Composable
private fun TabItem(
    label: String,
    count: Int?,
    selected: Boolean,
    tag: String,
    onClick: () -> Unit,
) {
    val colors = FactoryTheme.colors
    val indicatorColor = colors.accentFill
    Row(
        Modifier
            .heightIn(min = 44.dp)
            .drawBehind {
                if (selected) {
                    val stroke = 2.dp.toPx()
                    drawLine(
                        color = indicatorColor,
                        start = Offset(0f, size.height - stroke / 2f),
                        end = Offset(size.width, size.height - stroke / 2f),
                        strokeWidth = stroke,
                    )
                }
            }
            .clickable(role = Role.Tab, onClick = onClick)
            .semantics { this.selected = selected }
            .testTag(tag),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        BasicText(
            label,
            style = FactoryTheme.type.ui.copy(
                color = if (selected) colors.textPrimary else colors.textTertiary,
                fontWeight = if (selected) FontWeight.Medium else FontWeight.Normal,
            ),
            maxLines = 1,
        )
        if (count != null) {
            BasicText(
                count.toString(),
                style = FactoryTheme.type.mono.copy(
                    color = if (selected) colors.textSecondary else colors.textTertiary,
                ),
                maxLines = 1,
            )
        }
    }
}

@Composable
private fun SearchAndFilterRow(
    searchState: androidx.compose.foundation.text.input.TextFieldState,
    hasActiveFilter: Boolean,
    onOpenFilter: () -> Unit,
) {
    val colors = FactoryTheme.colors
    val covered = LocalSurfaceFocus.current.covered
    val placeholder = stringResource(R.string.automations_search_placeholder)
    val clearLabel = stringResource(R.string.automations_clear_search)
    val filterLabel = stringResource(R.string.automations_filter)
    Row(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        BasicTextField(
            state = searchState,
            modifier = Modifier
                .weight(1f)
                .focusProperties { canFocus = !covered }
                .semantics { contentDescription = placeholder }
                .testTag(AUTOMATIONS_SEARCH_TAG),
            textStyle = FactoryTheme.type.ui.copy(color = colors.textPrimary),
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search, autoCorrectEnabled = false),
            lineLimits = TextFieldLineLimits.SingleLine,
            cursorBrush = SolidColor(colors.accentFill),
            decorator = { inner ->
                Row(
                    Modifier
                        .fillMaxWidth()
                        .heightIn(min = 44.dp)
                        .background(colors.surface, SearchBoxShape)
                        .border(1.dp, colors.borderInner, SearchBoxShape)
                        .padding(start = 12.dp, end = if (searchState.text.isNotEmpty()) 0.dp else 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Image(
                        painterResource(R.drawable.ic_search),
                        null,
                        Modifier.size(16.dp),
                        colorFilter = ColorFilter.tint(colors.textTertiary),
                    )
                    Spacer(Modifier.width(8.dp))
                    Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                        if (searchState.text.isEmpty()) {
                            BasicText(
                                placeholder,
                                Modifier.clearAndSetSemantics {},
                                style = FactoryTheme.type.ui.copy(color = colors.textTertiary),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        inner()
                    }
                    if (searchState.text.isNotEmpty()) {
                        Box(
                            Modifier
                                .size(44.dp)
                                .clickable(role = Role.Button, onClickLabel = clearLabel) { searchState.clearText() }
                                .semantics { contentDescription = clearLabel },
                            contentAlignment = Alignment.Center,
                        ) {
                            Image(
                                painterResource(R.drawable.ic_x),
                                null,
                                Modifier.size(14.dp),
                                colorFilter = ColorFilter.tint(colors.textSecondary),
                            )
                        }
                    }
                }
            },
        )
        Box(
            Modifier
                .size(44.dp)
                .background(colors.surface, SearchBoxShape)
                .border(1.dp, if (hasActiveFilter) colors.accentFill else colors.borderInner, SearchBoxShape)
                .clickable(role = Role.Button, onClickLabel = filterLabel, onClick = onOpenFilter)
                .semantics { contentDescription = filterLabel }
                .testTag(AUTOMATIONS_FILTER_TAG),
            contentAlignment = Alignment.Center,
        ) {
            Image(
                painterResource(R.drawable.ic_list_filter),
                null,
                Modifier.size(16.dp),
                colorFilter = ColorFilter.tint(if (hasActiveFilter) colors.accentText else colors.textSecondary),
            )
            if (hasActiveFilter) {
                Box(Modifier.align(Alignment.TopEnd).padding(6.dp)) {
                    StatusDot(colors.accentFill)
                }
            }
        }
    }
}

@Composable
private fun ActiveFilterBar(
    triggerFilter: TriggerFilter,
    statusFilter: StatusFilter,
    onClear: () -> Unit,
) {
    val colors = FactoryTheme.colors
    val parts = buildList {
        if (triggerFilter != TriggerFilter.All) add(triggerFilterLabel(triggerFilter))
        if (statusFilter != StatusFilter.All) add(statusFilterLabel(statusFilter))
    }
    Row(
        Modifier
            .fillMaxWidth()
            .padding(start = 16.dp, end = 8.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        BasicText(
            stringResource(R.string.automations_active_filters, parts.joinToString(" · ")),
            Modifier.weight(1f),
            style = FactoryTheme.type.mono.copy(color = colors.textSecondary),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Box(
            Modifier
                .heightIn(min = 44.dp)
                .clickable(role = Role.Button, onClick = onClear)
                .padding(horizontal = 8.dp),
            contentAlignment = Alignment.Center,
        ) {
            BasicText(
                stringResource(R.string.automations_clear_filters),
                style = FactoryTheme.type.caption.copy(color = colors.accentText),
            )
        }
    }
}

@Composable
private fun ColumnHeaderRow() {
    val colors = FactoryTheme.colors
    Row(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        SectionLabel(stringResource(R.string.automations_column_title), Modifier.weight(1f))
        Spacer(Modifier.width(12.dp))
        SectionLabel(stringResource(R.string.automations_column_runs_on))
    }
    Box(Modifier.fillMaxWidth().padding(horizontal = 16.dp).height(1.dp).background(colors.borderOuter))
}

@Composable
private fun AutomationRow(
    item: AutomationItem,
    cloudLabel: String,
    computerLabel: String,
    onClick: () -> Unit,
) {
    val colors = FactoryTheme.colors
    val subtitle = rowSubtitle(item)
    val runsOn = item.runsOnLabel(cloudLabel, computerLabel)
    Column(Modifier.fillMaxWidth()) {
        Row(
            Modifier
                .fillMaxWidth()
                .heightIn(min = 64.dp)
                .clickable(role = Role.Button, onClick = onClick)
                .testTag(automationRowTag(item.key))
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    when (item.status) {
                        AutomationStatus.Degraded -> StatusDot(colors.errorFill)
                        AutomationStatus.Paused -> StatusDot(colors.warningFill)
                        AutomationStatus.Active -> Unit
                    }
                    BasicText(
                        item.title.ifBlank { stringResource(R.string.automations_untitled) },
                        style = FactoryTheme.type.body.copy(
                            color = colors.textPrimary,
                            lineHeight = 20.sp,
                        ),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                BasicText(
                    subtitle,
                    style = FactoryTheme.type.mono.copy(color = colors.textTertiary),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Spacer(Modifier.width(12.dp))
            Column(
                Modifier.widthIn(max = 156.dp),
                horizontalAlignment = Alignment.End,
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                BasicText(
                    runsOn,
                    style = FactoryTheme.type.caption.copy(
                        color = colors.textSecondary,
                        textAlign = TextAlign.End,
                    ),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                when (item.status) {
                    AutomationStatus.Degraded -> BasicText(
                        stringResource(R.string.automations_status_degraded),
                        style = FactoryTheme.type.label.copy(color = colors.errorText, textAlign = TextAlign.End),
                        maxLines = 1,
                    )
                    AutomationStatus.Paused -> BasicText(
                        stringResource(R.string.automations_status_paused),
                        style = FactoryTheme.type.label.copy(color = colors.warningText, textAlign = TextAlign.End),
                        maxLines = 1,
                    )
                    AutomationStatus.Active -> if (item.lastRunFailed) {
                        BasicText(
                            stringResource(R.string.automations_last_run_failed),
                            style = FactoryTheme.type.label.copy(color = colors.errorText, textAlign = TextAlign.End),
                            maxLines = 1,
                        )
                    }
                }
            }
        }
        Box(Modifier.fillMaxWidth().padding(horizontal = 16.dp).height(1.dp).background(colors.borderOuter))
    }
}

@Composable
private fun rowSubtitle(item: AutomationItem): String = when (item) {
    is AutomationItem.Managed -> {
        val trigger = triggerRowLabel(item.automation.triggerType)
        val schedule = item.automation.schedule?.value?.trim()
        val description = item.automation.description?.value?.trim()
        val detail = when {
            item.triggerFilter == TriggerFilter.Schedule && schedule != null -> formatSchedule(schedule)
            description != null -> description
            else -> null
        }
        if (detail != null) "$trigger · $detail" else trigger
    }
    is AutomationItem.Workflow -> {
        val trigger = stringResource(R.string.automations_trigger_github)
        val cron = item.workflow.scheduleCron?.value?.trim()
        val detail = when {
            item.workflow.triggerEvents.isNotEmpty() ->
                item.workflow.triggerEvents.joinToString(", ", transform = ::formatEventName)
            cron != null -> formatSchedule(cron)
            else -> item.workflow.filePath
        }
        "$trigger · $detail"
    }
}

@Composable
private fun EmptyListState(
    activeTab: AutomationsTab,
    filtered: Boolean,
    githubConnected: Boolean,
    onClearFilters: () -> Unit,
) {
    val colors = FactoryTheme.colors
    val message = when {
        filtered -> stringResource(R.string.automations_empty_filtered)
        activeTab == AutomationsTab.Private -> stringResource(R.string.automations_empty_private)
        githubConnected -> stringResource(R.string.automations_empty_shared)
        else -> stringResource(R.string.automations_empty_shared_disconnected)
    }
    Column(
        Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 40.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        BasicText(
            message,
            style = FactoryTheme.type.ui.copy(color = colors.textSecondary, textAlign = TextAlign.Center),
        )
        if (filtered) {
            FactoryButton(
                text = stringResource(R.string.automations_clear_filters),
                onClick = onClearFilters,
                style = ButtonStyle.Secondary,
            )
        }
    }
}

@Composable
private fun ErrorState(onRetry: () -> Unit) {
    val colors = FactoryTheme.colors
    Column(
        Modifier.fillMaxSize().padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        BasicText(
            stringResource(R.string.automations_failed),
            style = FactoryTheme.type.ui.copy(color = colors.textSecondary, textAlign = TextAlign.Center),
        )
        Spacer(Modifier.height(12.dp))
        FactoryButton(
            text = stringResource(R.string.retry),
            onClick = onRetry,
            style = ButtonStyle.Secondary,
        )
    }
}

@Composable
private fun CenteredMessage(message: String) {
    Box(Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
        BasicText(
            message,
            style = FactoryTheme.type.ui.copy(color = FactoryTheme.colors.textSecondary, textAlign = TextAlign.Center),
        )
    }
}

@Composable
private fun AutomationFilterSheet(
    visible: Boolean,
    triggerFilter: TriggerFilter,
    statusFilter: StatusFilter,
    onTriggerChange: (TriggerFilter) -> Unit,
    onStatusChange: (StatusFilter) -> Unit,
    onReset: () -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = FactoryTheme.colors
    val hasActive = triggerFilter != TriggerFilter.All || statusFilter != StatusFilter.All
    BottomSheet(visible, onDismiss) {
        Column(
            Modifier
                .fillMaxWidth()
                .testTag(AUTOMATIONS_FILTER_SHEET_TAG)
                .padding(horizontal = 16.dp, vertical = 12.dp),
        ) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                BasicText(
                    stringResource(R.string.automations_filter),
                    Modifier.weight(1f),
                    style = FactoryTheme.type.title.copy(color = colors.textPrimary),
                )
                if (hasActive) {
                    Box(
                        Modifier
                            .heightIn(min = 44.dp)
                            .clickable(role = Role.Button, onClick = onReset)
                            .padding(horizontal = 8.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        BasicText(
                            stringResource(R.string.automations_filter_reset),
                            style = FactoryTheme.type.ui.copy(color = colors.accentText),
                        )
                    }
                }
            }
            SectionLabel(
                stringResource(R.string.automations_filter_trigger_type),
                Modifier.padding(top = 12.dp, bottom = 4.dp),
            )
            for (option in TriggerFilter.entries) {
                FilterOptionRow(
                    label = triggerFilterLabel(option),
                    selected = option == triggerFilter,
                    onClick = { onTriggerChange(option) },
                )
            }
            SectionLabel(
                stringResource(R.string.automations_filter_status),
                Modifier.padding(top = 16.dp, bottom = 4.dp),
            )
            for (option in StatusFilter.entries) {
                FilterOptionRow(
                    label = statusFilterLabel(option),
                    selected = option == statusFilter,
                    onClick = { onStatusChange(option) },
                )
            }
        }
    }
}

@Composable
private fun FilterOptionRow(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val colors = FactoryTheme.colors
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 44.dp)
            .then(if (selected) Modifier.background(colors.selected, FactoryTheme.shapes.surface) else Modifier)
            .clickable(role = Role.RadioButton, onClick = onClick)
            .semantics { this.selected = selected }
            .padding(horizontal = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        BasicText(
            label,
            Modifier.weight(1f),
            style = FactoryTheme.type.ui.copy(
                color = if (selected) colors.textPrimary else colors.textSecondary,
            ),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (selected) {
            Image(
                painterResource(R.drawable.ic_check),
                null,
                Modifier.size(16.dp),
                colorFilter = ColorFilter.tint(colors.accentFill),
            )
        }
    }
}

@Composable
private fun AutomationDetailSheet(
    item: AutomationItem?,
    cloudLabel: String,
    computerLabel: String,
    nowMs: Long,
    onOpenWeb: ((String) -> Unit)?,
    onDismiss: () -> Unit,
) {
    var shown by remember { mutableStateOf(item) }
    if (item != null) shown = item
    BottomSheet(visible = item != null, onDismiss = onDismiss) {
        shown?.let { current ->
            key(current.key) {
                Column(
                    Modifier
                        .fillMaxWidth()
                        .testTag(AUTOMATIONS_DETAIL_SHEET_TAG)
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                ) {
                    when (current) {
                        is AutomationItem.Managed -> ManagedDetailContent(current, cloudLabel, computerLabel, onOpenWeb)
                        is AutomationItem.Workflow -> WorkflowDetailContent(current, nowMs, onOpenWeb)
                    }
                }
            }
        }
    }
}

@Composable
private fun ColumnScope.ManagedDetailContent(
    item: AutomationItem.Managed,
    cloudLabel: String,
    computerLabel: String,
    onOpenWeb: ((String) -> Unit)?,
) {
    val colors = FactoryTheme.colors
    val automation = item.automation
    BasicText(
        automation.name.ifBlank { stringResource(R.string.automations_untitled) },
        style = FactoryTheme.type.title.copy(color = colors.textPrimary),
    )
    Row(
        Modifier.padding(top = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        StatusDot(
            when (item.status) {
                AutomationStatus.Active -> colors.successFill
                AutomationStatus.Paused -> colors.warningFill
                AutomationStatus.Degraded -> colors.errorFill
            },
        )
        val statusText = when (item.status) {
            AutomationStatus.Active -> stringResource(R.string.automations_status_active)
            AutomationStatus.Paused -> stringResource(R.string.automations_status_paused)
            AutomationStatus.Degraded -> stringResource(R.string.automations_status_degraded)
        }
        val privacyText = if (automation.privacyLevel == "organization") {
            stringResource(R.string.automations_privacy_shared)
        } else {
            stringResource(R.string.automations_privacy_private)
        }
        BasicText(
            "$statusText · $privacyText",
            style = FactoryTheme.type.mono.copy(color = colors.textTertiary),
        )
    }
    automation.description?.value?.trim()?.let { desc ->
        BasicText(
            desc,
            Modifier.padding(top = 12.dp),
            style = FactoryTheme.type.body.copy(color = colors.textSecondary, lineHeight = 20.sp),
        )
    }
    val scheduleValue = automation.schedule?.value?.trim()?.let { raw ->
        val friendly = formatSchedule(raw)
        if (friendly == raw) raw else "$friendly ($raw)"
    }
    val modelValue = automation.model?.value?.trim()?.let { model ->
        val effort = automation.reasoningEffort?.trim()?.takeIf { it.isNotEmpty() }
        if (effort != null) "$model · $effort" else model
    }
    val lastRunValue = listOfNotNull(
        automation.lastRunStatus?.trim()?.takeIf { it.isNotEmpty() }?.replaceFirstChar { it.uppercase() },
        automation.lastRunAt?.trim()?.takeIf { it.isNotEmpty() },
    ).takeIf { it.isNotEmpty() }?.joinToString(" · ")

    DetailSection(
        title = stringResource(R.string.automations_detail_section),
        rows = listOfNotNull(
            stringResource(R.string.automations_detail_trigger) to triggerRowLabel(automation.triggerType),
            scheduleValue?.let { stringResource(R.string.automations_detail_schedule) to it },
            stringResource(R.string.automations_detail_runs_on) to item.runsOnLabel(cloudLabel, computerLabel),
            modelValue?.let { stringResource(R.string.automations_detail_model) to it },
            automation.runCount?.let { stringResource(R.string.automations_detail_run_count) to it.toString() },
            lastRunValue?.let { stringResource(R.string.automations_detail_last_run) to it },
        ),
    )
    automation.prompt?.trim()?.takeIf { it.isNotEmpty() }?.let { prompt ->
        SectionLabel(
            stringResource(R.string.automations_detail_prompt),
            Modifier.padding(top = 16.dp, bottom = 6.dp),
        )
        Box(
            Modifier
                .fillMaxWidth()
                .background(colors.codeBackground, CodeBoxShape)
                .border(1.dp, colors.borderOuter, CodeBoxShape)
                .padding(12.dp),
        ) {
            BasicText(
                prompt,
                style = FactoryTheme.type.mono.copy(color = colors.textPrimary),
            )
        }
    }
    ReadOnlyFooter(
        webUrl = automationWebUrl(automation.id),
        webLabel = stringResource(R.string.automations_open_on_web),
        onOpenWeb = onOpenWeb,
    )
}

@Composable
private fun ColumnScope.WorkflowDetailContent(
    item: AutomationItem.Workflow,
    nowMs: Long,
    onOpenWeb: ((String) -> Unit)?,
) {
    val colors = FactoryTheme.colors
    val workflow = item.workflow
    BasicText(
        workflow.workflowName.ifBlank { stringResource(R.string.automations_untitled) },
        style = FactoryTheme.type.title.copy(color = colors.textPrimary),
    )
    BasicText(
        stringResource(R.string.automations_detail_workflow_subtitle),
        Modifier.padding(top = 4.dp),
        style = FactoryTheme.type.mono.copy(color = colors.textTertiary),
    )
    val author = workflow.authoredBy?.name?.value?.trim()
        ?: workflow.authoredBy?.login?.value?.trim()
    val events = workflow.triggerEvents.takeIf { it.isNotEmpty() }?.joinToString(", ", transform = ::formatEventName)
    val schedule = workflow.scheduleCron?.value?.trim()?.let { raw ->
        val friendly = formatSchedule(raw)
        if (friendly == raw) raw else "$friendly ($raw)"
    }
    DetailSection(
        title = stringResource(R.string.automations_detail_section),
        rows = listOfNotNull(
            stringResource(R.string.automations_detail_repository) to workflow.repoFullName,
            stringResource(R.string.automations_detail_file) to workflow.filePath,
            events?.let { stringResource(R.string.automations_detail_events) to it },
            schedule?.let { stringResource(R.string.automations_detail_schedule) to it },
            author?.let { stringResource(R.string.automations_detail_author) to it },
            workflow.userPermission?.trim()?.takeIf { it.isNotEmpty() }?.let {
                stringResource(R.string.automations_detail_permission) to it
            },
        ),
    )
    if (item.jobs.isNotEmpty()) {
        SectionLabel(
            stringResource(R.string.automations_detail_recent_jobs),
            Modifier.padding(top = 16.dp, bottom = 6.dp),
        )
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            for (job in item.jobs) {
                CiJobCard(job, nowMs, onOpenWeb)
            }
        }
    }
    val githubUrl = trustedGithubWorkflowUrl(workflow.githubUrl?.value)
    ReadOnlyFooter(
        webUrl = githubUrl ?: AUTOMATIONS_WEB_URL,
        webLabel = if (githubUrl != null) {
            stringResource(R.string.automations_view_on_github)
        } else {
            stringResource(R.string.automations_open_on_web)
        },
        onOpenWeb = onOpenWeb,
    )
}

@Composable
private fun CiJobCard(job: CiJob, nowMs: Long, onOpenWeb: ((String) -> Unit)?) {
    val colors = FactoryTheme.colors
    val statusColor = when (job.status?.trim()?.lowercase()) {
        "ready" -> colors.successFill
        "failed", "error" -> colors.errorFill
        "pending" -> colors.warningFill
        else -> colors.textTertiary
    }
    val prUrl = trustedGithubPrUrl(job.prUrl?.value)
    Column(
        Modifier
            .fillMaxWidth()
            .background(colors.surface, CodeBoxShape)
            .border(1.dp, colors.borderInner, CodeBoxShape)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            StatusDot(statusColor)
            Spacer(Modifier.width(8.dp))
            val label = listOfNotNull(
                job.action?.trim()?.takeIf { it.isNotEmpty() }?.replaceFirstChar { it.uppercase() },
                job.status?.trim()?.takeIf { it.isNotEmpty() }?.replaceFirstChar { it.uppercase() },
            ).joinToString(" · ").ifEmpty { stringResource(R.string.automations_job_fallback) }
            BasicText(
                label,
                Modifier.weight(1f),
                style = FactoryTheme.type.ui.copy(color = colors.textPrimary),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            val ts = job.updatedAt ?: job.createdAt
            if (ts != null) {
                Spacer(Modifier.width(8.dp))
                BasicText(
                    relativeAge(nowMs / 1000, ts / 1000),
                    style = FactoryTheme.type.mono.copy(color = colors.textTertiary),
                    maxLines = 1,
                )
            }
        }
        job.error?.value?.trim()?.let { err ->
            BasicText(err, style = FactoryTheme.type.caption.copy(color = colors.errorText))
        }
        if (prUrl != null && onOpenWeb != null) {
            Row(
                Modifier
                    .heightIn(min = 44.dp)
                    .clickable(role = Role.Button) { onOpenWeb(prUrl) },
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                BasicText(
                    stringResource(R.string.automations_view_pr),
                    style = FactoryTheme.type.caption.copy(color = colors.accentText),
                )
                Image(
                    painterResource(R.drawable.ic_external_link),
                    null,
                    Modifier.size(12.dp),
                    colorFilter = ColorFilter.tint(colors.accentText),
                )
            }
        }
    }
}

@Composable
private fun ColumnScope.DetailSection(title: String, rows: List<Pair<String, String>>) {
    if (rows.isEmpty()) return
    val colors = FactoryTheme.colors
    SectionLabel(title, Modifier.padding(top = 12.dp, bottom = 4.dp))
    for ((label, value) in rows) {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 30.dp).padding(vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            BasicText(
                label,
                Modifier.weight(0.36f),
                style = FactoryTheme.type.ui.copy(color = colors.textSecondary),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.width(12.dp))
            BasicText(
                value,
                Modifier.weight(0.64f),
                style = FactoryTheme.type.mono.copy(color = colors.textPrimary, textAlign = TextAlign.End),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun ColumnScope.ReadOnlyFooter(
    webUrl: String,
    webLabel: String,
    onOpenWeb: ((String) -> Unit)?,
) {
    val colors = FactoryTheme.colors
    Spacer(Modifier.height(16.dp))
    Box(Modifier.fillMaxWidth().height(1.dp).background(colors.borderOuter))
    Spacer(Modifier.height(12.dp))
    BasicText(
        stringResource(R.string.automations_read_only_note),
        style = FactoryTheme.type.caption.copy(color = colors.textTertiary),
    )
    val trustedUrl = trustedGithubWorkflowUrl(webUrl) ?: trustedFactoryWebUrl(webUrl)
    if (onOpenWeb != null && trustedUrl != null) {
        Spacer(Modifier.height(8.dp))
        Row(
            Modifier
                .fillMaxWidth()
                .heightIn(min = 44.dp)
                .clickable(role = Role.Button) { onOpenWeb(trustedUrl) },
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Image(
                painterResource(R.drawable.ic_external_link),
                null,
                Modifier.size(16.dp),
                colorFilter = ColorFilter.tint(colors.accentText),
            )
            BasicText(
                webLabel,
                style = FactoryTheme.type.ui.copy(color = colors.accentText),
            )
        }
    }
}

@Composable
private fun triggerFilterLabel(filter: TriggerFilter): String = when (filter) {
    TriggerFilter.All -> stringResource(R.string.automations_filter_all)
    TriggerFilter.Schedule -> stringResource(R.string.automations_trigger_scheduled)
    TriggerFilter.GitHub -> stringResource(R.string.automations_trigger_github)
    TriggerFilter.Slack -> stringResource(R.string.automations_trigger_slack)
    TriggerFilter.Webhook -> stringResource(R.string.automations_trigger_webhook)
    TriggerFilter.Automation -> stringResource(R.string.automations_trigger_automation)
}

@Composable
private fun statusFilterLabel(filter: StatusFilter): String = when (filter) {
    StatusFilter.All -> stringResource(R.string.automations_filter_all)
    StatusFilter.Active -> stringResource(R.string.automations_status_active)
    StatusFilter.Paused -> stringResource(R.string.automations_status_paused)
    StatusFilter.Degraded -> stringResource(R.string.automations_status_degraded)
}

@Composable
private fun triggerRowLabel(triggerType: String): String = when (triggerFilterFor(triggerType)) {
    TriggerFilter.Schedule -> stringResource(R.string.automations_trigger_schedule)
    TriggerFilter.GitHub -> stringResource(R.string.automations_trigger_github)
    TriggerFilter.Slack -> stringResource(R.string.automations_trigger_slack)
    TriggerFilter.Webhook -> stringResource(R.string.automations_trigger_webhook)
    TriggerFilter.Automation -> triggerType.trim().ifEmpty {
        stringResource(R.string.automations_trigger_automation)
    }.replaceFirstChar { it.uppercase() }
    TriggerFilter.All -> stringResource(R.string.automations_trigger_automation)
}
