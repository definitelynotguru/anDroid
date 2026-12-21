package dev.parthd.android.missions

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.parthd.android.R
import dev.parthd.android.sessions.relativeAge
import dev.parthd.android.ui.components.ButtonStyle
import dev.parthd.android.ui.components.FactoryButton
import dev.parthd.android.ui.components.PullToRefresh
import dev.parthd.android.ui.components.Spinner
import dev.parthd.android.ui.theme.FactoryTheme
import kotlinx.coroutines.delay

/** Desktop's Mission Control: every mission orchestrator across the connected machines. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun MissionsScreen(
    state: MissionsState,
    onBack: () -> Unit,
    onMission: (MissionRow) -> Unit,
    onNewMission: () -> Unit,
    canStart: Boolean,
    refreshing: Boolean = false,
    onRefresh: () -> Unit = {},
    entry: Int = 0,
) {
    val colors = FactoryTheme.colors
    var filter by rememberSaveable { mutableStateOf(MissionFilter.All) }
    val now by produceState(System.currentTimeMillis() / 1000) {
        while (true) {
            delay(30_000)
            value = System.currentTimeMillis() / 1000
        }
    }
    Column(Modifier.fillMaxSize().background(colors.page).safeDrawingPadding()) {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(horizontal = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .size(48.dp)
                    .clickable(role = Role.Button, onClickLabel = stringResource(R.string.back), onClick = onBack),
                contentAlignment = Alignment.Center,
            ) {
                Image(
                    painter = painterResource(R.drawable.ic_panel_left),
                    contentDescription = stringResource(R.string.back),
                    modifier = Modifier.size(20.dp),
                    colorFilter = ColorFilter.tint(colors.textSecondary),
                )
            }
        }
        // Kept through rotation and a mission's detail, but a new entry or filter starts at the newest mission.
        val list = key(entry, filter) { rememberSaveable(saver = LazyListState.Saver) { LazyListState() } }
        val newest = (state as? MissionsState.Loaded)?.missions?.firstOrNull { filter.matches(it.state) }?.let(::rowKey)
        // Keyed rows anchor on the old first row, so a newer mission would land offscreen above a list sitting at its top.
        DisposableEffect(list, newest) {
            if (list.firstVisibleItemIndex == 0 && list.firstVisibleItemScrollOffset == 0) list.requestScrollToItem(0)
            onDispose {}
        }
        val filtersLabel = stringResource(R.string.missions_filters)
        PullToRefresh(refreshing, onRefresh, Modifier.fillMaxWidth().weight(1f)) {
            LazyColumn(Modifier.fillMaxWidth().weight(1f), state = list) {
                item(key = "missions-hero") {
                    Column(Modifier.fillMaxWidth()) {
                        Row(
                            Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 2.dp, bottom = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            BasicText(
                                text = stringResource(R.string.missions_title),
                                modifier = Modifier.weight(1f),
                                style = FactoryTheme.type.title.copy(
                                    fontSize = 24.sp,
                                    lineHeight = 30.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = colors.textPrimary,
                                ),
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                            NewMissionButton(enabled = canStart, onClick = onNewMission)
                        }
                        BasicText(
                            text = stringResource(R.string.missions_description),
                            modifier = Modifier.padding(horizontal = 16.dp),
                            style = FactoryTheme.type.ui.copy(
                                fontSize = 14.sp,
                                lineHeight = 20.sp,
                                color = colors.textSecondary,
                            ),
                        )
                    }
                }
                stickyHeader(key = "missions-filters") {
                    Column(Modifier.fillMaxWidth().background(colors.page)) {
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState())
                                .padding(horizontal = 16.dp, vertical = 14.dp)
                                .selectableGroup()
                                .semantics { contentDescription = filtersLabel },
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            MissionFilter.entries.forEach { chip ->
                                MissionFilterPill(chip.label, chip == filter) { filter = chip }
                            }
                        }
                        Box(Modifier.fillMaxWidth().height(1.dp).background(colors.borderOuter))
                    }
                }
                when (state) {
                    MissionsState.NoMachine -> item(key = "empty") { Empty(null, stringResource(R.string.missions_no_machine)) }
                    MissionsState.Loading -> item(key = "loading") {
                        Row(
                            Modifier.heightIn(min = 56.dp).padding(start = 16.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Spinner()
                            BasicText(stringResource(R.string.missions_loading), style = FactoryTheme.type.caption.copy(color = colors.textTertiary))
                        }
                    }
                    MissionsState.Failed -> item(key = "failed") {
                        Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
                            Empty(stringResource(R.string.missions_failed), null)
                            FactoryButton(stringResource(R.string.retry), onRefresh, style = ButtonStyle.Text)
                        }
                    }
                    is MissionsState.Loaded -> {
                        val shown = state.missions.filter { filter.matches(it.state) }
                        if (shown.isEmpty()) {
                            item(key = "empty") {
                                Empty(filter.empty, if (filter == MissionFilter.All) stringResource(R.string.missions_empty_body) else null)
                            }
                        }
                        items(shown, key = ::rowKey) { MissionListRow(it, now, onClick = { onMission(it) }) }
                    }
                }
            }
        }
    }
}

@Composable
private fun NewMissionButton(enabled: Boolean, onClick: () -> Unit) {
    val colors = FactoryTheme.colors
    val shape = RoundedCornerShape(8.dp)
    Box(
        Modifier
            .heightIn(min = 40.dp)
            .clip(shape)
            .alpha(if (enabled) 1f else 0.4f)
            .background(colors.accentFill, shape)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 10.dp),
        contentAlignment = Alignment.Center,
    ) {
        BasicText(
            text = stringResource(R.string.mission_new),
            style = FactoryTheme.type.ui.copy(
                fontSize = 14.sp,
                fontWeight = FontWeight.Medium,
                color = colors.onAccent,
            ),
            maxLines = 1,
        )
    }
}

private fun rowKey(row: MissionRow) = "${row.machineId.value} ${row.sessionId}"

@Composable
private fun Empty(title: String?, body: String?) {
    val colors = FactoryTheme.colors
    Column(
        Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 48.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        title?.let { BasicText(it, style = FactoryTheme.type.title.copy(color = colors.textPrimary, textAlign = TextAlign.Center)) }
        body?.let { BasicText(it, style = FactoryTheme.type.ui.copy(color = colors.textSecondary, textAlign = TextAlign.Center)) }
    }
}

@Composable
private fun MissionListRow(row: MissionRow, nowSeconds: Long, onClick: () -> Unit) {
    val colors = FactoryTheme.colors
    val location = listOfNotNull(
        row.workingDirectory?.let(::shortPath) ?: row.repository,
        row.machineName.takeIf { it.isNotBlank() },
    ).joinToString(" · ")
    val timestamp = missionTimestamp(row.updatedAt.takeIf { it > 86_400 } ?: row.createdAt)
        .ifEmpty { relativeAge(nowSeconds, row.createdAt) }
    val countText = if (row.totalFeatures > 0) "${row.completedFeatures}/${row.totalFeatures}" else "–"
    Column(
        Modifier
            .fillMaxWidth()
            .clickable(role = Role.Button, onClick = onClick),
    ) {
        Column(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(7.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                BasicText(
                    text = row.title,
                    modifier = Modifier.weight(1f),
                    style = FactoryTheme.type.ui.copy(
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Medium,
                        color = colors.textPrimary,
                    ),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                BasicText(
                    text = timestamp,
                    style = FactoryTheme.type.caption.copy(color = colors.textTertiary),
                    maxLines = 1,
                )
            }
            val hasState = stateLabel(row.state) != null
            if (location.isNotEmpty() || hasState) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (hasState) StateChip(row.state)
                    if (location.isNotEmpty()) {
                        BasicText(
                            text = location,
                            modifier = Modifier.weight(1f),
                            style = FactoryTheme.type.mono.copy(fontSize = 12.sp, color = colors.textTertiary),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                SegmentedFeatureProgress(row.completedFeatures, row.totalFeatures, Modifier.weight(1f))
                Spacer(Modifier.width(12.dp))
                BasicText(
                    text = countText,
                    style = FactoryTheme.type.mono.copy(fontSize = 12.sp, color = colors.textTertiary),
                    maxLines = 1,
                )
            }
        }
        Box(Modifier.fillMaxWidth().height(1.dp).background(colors.borderOuter))
    }
}
