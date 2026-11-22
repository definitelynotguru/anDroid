package dev.parthd.android.home

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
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
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.parthd.android.R
import dev.parthd.android.debug.export.ExportState
import dev.parthd.android.machines.MachineUi
import dev.parthd.android.sessions.relativeAge
import dev.parthd.android.ui.components.BottomSheet
import dev.parthd.android.ui.components.ButtonStyle
import dev.parthd.android.ui.components.FactoryButton
import dev.parthd.android.ui.components.SectionLabel
import dev.parthd.android.ui.components.Spinner
import dev.parthd.android.ui.theme.FactoryTheme
import kotlinx.coroutines.delay

/**
 * The account menu from the sidebar's footer: Settings, the machines with their sheets and Wake, the log export, Share
 * diagnostics, and Log out, which asks in place before it signs out.
 */
@Composable
internal fun AccountSheet(
    visible: Boolean,
    onDismiss: () -> Unit,
    account: Account,
    connection: Connection,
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
    onSettings: () -> Unit,
    onLogOut: () -> Unit,
    updatedAt: Long? = null,
) {
    val colors = FactoryTheme.colors
    var confirmLogOut by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(visible) { if (!visible) confirmLogOut = false }
    BottomSheet(visible, onDismiss = { if (confirmLogOut) confirmLogOut = false else onDismiss() }) {
        if (confirmLogOut) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                BasicText(stringResource(R.string.home_log_out_title), style = FactoryTheme.type.title.copy(color = colors.textPrimary))
                BasicText(stringResource(R.string.home_log_out_body), style = FactoryTheme.type.ui.copy(color = colors.textSecondary))
                Row(Modifier.fillMaxWidth().padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)) {
                    FactoryButton(stringResource(R.string.cancel), { confirmLogOut = false }, style = ButtonStyle.Secondary)
                    FactoryButton(stringResource(R.string.home_log_out), {
                        confirmLogOut = false
                        onLogOut()
                    })
                }
            }
            return@BottomSheet
        }
        Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            AccountBadge(account, size = 36)
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                BasicText(account.name, style = FactoryTheme.type.title.copy(color = colors.textPrimary), maxLines = 1, overflow = TextOverflow.Ellipsis)
                BasicText(connectionText(connection), style = FactoryTheme.type.caption.copy(color = colors.textSecondary), maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        Divider()
        MenuRow(R.drawable.ic_settings, stringResource(R.string.settings_title), onSettings)
        Divider()
        val now by produceState(System.currentTimeMillis() / 1000) {
            while (true) {
                delay(AGE_TICK_MILLIS)
                value = System.currentTimeMillis() / 1000
            }
        }
        Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            SectionLabel(stringResource(R.string.account_computers), Modifier.weight(1f))
            updatedAt?.let { updated ->
                val age = relativeAge(now, updated / 1000)
                BasicText(
                    if (age == "now") stringResource(R.string.home_updated_now) else stringResource(R.string.home_updated_ago, age),
                    style = FactoryTheme.type.caption.copy(color = colors.textTertiary),
                )
            }
        }
        Column(Modifier.padding(horizontal = 12.dp)) {
            if (notice != null) {
                Row(Modifier.fillMaxWidth().padding(start = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    BasicText(notice, Modifier.weight(1f), style = FactoryTheme.type.caption.copy(color = colors.errorText))
                    FactoryButton(stringResource(R.string.retry), onRetry, style = ButtonStyle.Text)
                }
            }
            when {
                machines.isNotEmpty() -> machines.forEach { ui -> MachineRow(ui, onClick = { onMachine(ui.machine.id) }, onWake = { onWake(ui.machine.id) }) }
                !loaded && notice == null -> LoadingRow(stringResource(R.string.home_machines_loading))
                loaded -> BasicText(
                    stringResource(R.string.home_machines_empty),
                    Modifier.padding(horizontal = 4.dp, vertical = 8.dp),
                    style = FactoryTheme.type.caption.copy(color = colors.textTertiary),
                )
            }
        }
        Divider()
        ExportRows(exportState, exportOpenUnhandled, visible, onExport, onShareExport, onOpenExport, onDismissExport)
        MenuRow(R.drawable.ic_external_link, stringResource(R.string.share_diagnostics), onShareDiagnostics)
        Divider()
        MenuRow(R.drawable.ic_log_out, stringResource(R.string.home_log_out), { confirmLogOut = true }, danger = true)
        Spacer(Modifier.height(8.dp))
    }
}

/** Export logs, then its running line or its result with Share, Open, and Dismiss, as the account sheet and Settings show it. */
@Composable
internal fun ExportRows(
    exportState: ExportState,
    exportOpenUnhandled: Boolean,
    shown: Boolean,
    onExport: () -> Unit,
    onShareExport: (ExportState.Done) -> Unit,
    onOpenExport: (ExportState.Done) -> Unit,
    onDismissExport: () -> Unit,
) {
    val colors = FactoryTheme.colors
    // The banner's five seconds run only while it is on screen, so a result that lands with it out of sight waits for it.
    LaunchedEffect(exportState, exportOpenUnhandled, shown) {
        if ((exportState is ExportState.Done || exportState is ExportState.Failed) && shown) {
            delay(EXPORT_BANNER_MILLIS)
            onDismissExport()
        }
    }
    if (exportState == ExportState.Running) {
        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
            Spinner()
            Spacer(Modifier.width(12.dp))
            BasicText(stringResource(R.string.exporting), style = FactoryTheme.type.ui.copy(color = colors.textTertiary))
        }
    } else {
        MenuRow(R.drawable.ic_download, stringResource(R.string.export_logs), onExport)
    }
    when (exportState) {
        is ExportState.Done -> Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            BasicText(
                stringResource(if (exportOpenUnhandled) R.string.export_no_handler else R.string.export_saved, exportState.displayName),
                Modifier.weight(1f),
                style = FactoryTheme.type.caption.copy(color = colors.textSecondary),
            )
            FactoryButton(stringResource(R.string.share), { onShareExport(exportState) }, style = ButtonStyle.Text)
            FactoryButton(stringResource(R.string.open), { onOpenExport(exportState) }, style = ButtonStyle.Text)
            FactoryButton(stringResource(R.string.export_dismiss), onDismissExport, style = ButtonStyle.Text)
        }
        is ExportState.Failed -> Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            BasicText(stringResource(R.string.export_failed, exportState.message), Modifier.weight(1f), style = FactoryTheme.type.caption.copy(color = colors.errorText))
            FactoryButton(stringResource(R.string.retry), onExport, style = ButtonStyle.Text)
            FactoryButton(stringResource(R.string.export_dismiss), onDismissExport, style = ButtonStyle.Text)
        }
        else -> {}
    }
}

@Composable
private fun MenuRow(icon: Int, label: String, onClick: () -> Unit, danger: Boolean = false) {
    val colors = FactoryTheme.colors
    Row(
        Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable(role = Role.Button, onClick = onClick).padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Image(painterResource(icon), null, Modifier.size(16.dp), colorFilter = ColorFilter.tint(if (danger) colors.errorText else colors.textSecondary))
        Spacer(Modifier.width(12.dp))
        BasicText(label, style = FactoryTheme.type.ui.copy(color = if (danger) colors.errorText else colors.textPrimary))
    }
}

@Composable
private fun Divider() = Box(Modifier.padding(horizontal = 12.dp, vertical = 4.dp).fillMaxWidth().height(1.dp).background(FactoryTheme.colors.borderOuter))

private const val AGE_TICK_MILLIS = 30_000L
private const val EXPORT_BANNER_MILLIS = 5_000L
