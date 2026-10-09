package dev.parthd.android.home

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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.parthd.android.R
import dev.parthd.android.debug.export.ExportState
import dev.parthd.android.machines.Kind
import dev.parthd.android.machines.MachineStatus
import dev.parthd.android.machines.MachineUi
import dev.parthd.android.ui.components.ButtonStyle
import dev.parthd.android.ui.components.FactoryButton
import dev.parthd.android.ui.components.SectionLabel
import dev.parthd.android.ui.components.Spinner
import dev.parthd.android.ui.components.StatusDot
import dev.parthd.android.ui.theme.FactoryTheme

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
    onLogOut: () -> Unit,
) {
    val colors = FactoryTheme.colors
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
            )
            if (exportState == ExportState.Running) {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Spinner()
                    FactoryButton(stringResource(R.string.exporting), onExport, style = ButtonStyle.Text, enabled = false)
                }
            } else {
                FactoryButton(stringResource(R.string.export_logs), onExport, style = ButtonStyle.Text)
            }
            FactoryButton(stringResource(R.string.home_log_out), onLogOut, style = ButtonStyle.Text)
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
        SectionLabel(stringResource(R.string.home_machines), Modifier.padding(start = 4.dp, top = 16.dp, bottom = 6.dp))
        if (notice != null) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(start = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                BasicText(notice, Modifier.weight(1f), style = FactoryTheme.type.caption.copy(color = colors.errorText))
                FactoryButton(stringResource(R.string.retry), onRetry, style = ButtonStyle.Text)
            }
        }
        when {
            machines.isNotEmpty() -> Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState())) {
                machines.forEach { MachineRow(it, onClick = { onMachine(it.machine.id) }, onWake = { onWake(it.machine.id) }) }
            }
            !loaded && notice == null -> Row(
                modifier = Modifier.heightIn(min = 48.dp).padding(start = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Spinner()
                BasicText(stringResource(R.string.home_machines_loading), style = FactoryTheme.type.caption.copy(color = colors.textTertiary))
            }
            loaded -> BasicText(
                text = stringResource(R.string.home_machines_empty),
                modifier = Modifier.padding(horizontal = 4.dp, vertical = 8.dp),
                style = FactoryTheme.type.caption.copy(color = colors.textTertiary),
            )
        }
        Box(
            modifier = Modifier.fillMaxWidth().weight(1f).padding(horizontal = 12.dp),
            contentAlignment = Alignment.Center,
        ) {
            Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp)) {
                BasicText(
                    text = stringResource(R.string.home_empty_title),
                    style = FactoryTheme.type.title.copy(color = colors.textPrimary, textAlign = TextAlign.Center),
                )
                BasicText(
                    text = stringResource(R.string.home_empty_body),
                    style = FactoryTheme.type.ui.copy(color = colors.textSecondary, textAlign = TextAlign.Center),
                )
            }
        }
    }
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
