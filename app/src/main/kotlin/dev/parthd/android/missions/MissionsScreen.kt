package dev.parthd.android.missions

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.parthd.android.R
import dev.parthd.android.sessions.relativeAge
import dev.parthd.android.ui.components.ButtonStyle
import dev.parthd.android.ui.components.FactoryButton
import dev.parthd.android.ui.components.PullToRefresh
import dev.parthd.android.ui.components.Spinner
import dev.parthd.android.ui.theme.FactoryTheme
import kotlinx.coroutines.delay

/** Desktop's Mission Control: every mission orchestrator across the connected machines. */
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
        MissionTopBar(stringResource(R.string.missions_title), onBack)
        BasicText(
            stringResource(R.string.missions_description),
            Modifier.padding(horizontal = 16.dp),
            style = FactoryTheme.type.caption.copy(color = colors.textSecondary),
        )
        val filtersLabel = stringResource(R.string.missions_filters)
        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp).selectableGroup().semantics { contentDescription = filtersLabel },
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            val listed = (state as? MissionsState.Loaded)?.missions
            MissionFilter.entries.forEach { chip ->
                val text = listed?.let { rows -> stringResource(R.string.missions_filter_count, chip.label, rows.count { chip.matches(it.state) }) } ?: chip.label
                FilterChip(text, chip == filter) { filter = chip }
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
        PullToRefresh(refreshing, onRefresh, Modifier.fillMaxWidth().weight(1f)) {
            LazyColumn(Modifier.fillMaxWidth().weight(1f), state = list) {
                when (state) {
                    MissionsState.NoMachine -> item(key = "empty") { Empty(null, stringResource(R.string.missions_no_machine)) }
                    MissionsState.Loading -> item(key = "loading") {
                        Row(
                            Modifier.heightIn(min = 48.dp).padding(start = 16.dp),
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
        FactoryButton(
            stringResource(R.string.mission_new),
            onNewMission,
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
            enabled = canStart,
        )
    }
}

private fun rowKey(row: MissionRow) = "${row.machineId} ${row.sessionId}"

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
    Column(
        Modifier
            .fillMaxWidth()
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            BasicText(
                row.title,
                Modifier.weight(1f),
                style = FactoryTheme.type.ui.copy(color = colors.textPrimary),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.width(8.dp))
            StateChip(row.state)
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            BasicText(
                listOfNotNull(row.repository, row.machineName).joinToString(" · "),
                Modifier.weight(1f),
                style = FactoryTheme.type.caption.copy(color = colors.textTertiary),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.width(8.dp))
            BasicText(relativeAge(nowSeconds, row.createdAt), style = FactoryTheme.type.mono.copy(color = colors.textTertiary))
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            FeatureProgress(row.completedFeatures, row.totalFeatures, Modifier.weight(1f))
            Spacer(Modifier.width(8.dp))
            BasicText("${row.completedFeatures}/${row.totalFeatures}", style = FactoryTheme.type.mono.copy(color = colors.textSecondary))
        }
    }
}
