package dev.parthd.android.home

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.parthd.android.R
import dev.parthd.android.machines.Kind
import dev.parthd.android.machines.MachineStatus
import dev.parthd.android.machines.MachineUi
import dev.parthd.android.sessions.SessionStatus
import dev.parthd.android.sessions.SessionSummary
import dev.parthd.android.sessions.relativeAge
import dev.parthd.android.ui.components.ButtonStyle
import dev.parthd.android.ui.components.FactoryButton
import dev.parthd.android.ui.components.Spinner
import dev.parthd.android.ui.components.StatusDot
import dev.parthd.android.ui.theme.FactoryTheme

internal fun statusDotTag(session: SessionSummary) = "status dot ${session.machineId.value} ${session.id}"

@Composable
internal fun SessionRow(
    session: SessionSummary,
    nowSeconds: Long,
    onClick: () -> Unit,
    machine: String? = null,
    at: Long = session.activityAt,
) {
    val colors = FactoryTheme.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 44.dp)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        BasicText(
            text = session.title,
            modifier = Modifier.weight(1f),
            style = FactoryTheme.type.ui.copy(color = colors.textPrimary),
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
        machine?.let {
            BasicText(it, Modifier.padding(start = 8.dp).widthIn(max = 120.dp), style = FactoryTheme.type.caption.copy(color = colors.textTertiary), maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        BasicText(
            text = relativeAge(nowSeconds, at),
            modifier = Modifier.padding(start = 8.dp).widthIn(min = 24.dp),
            style = FactoryTheme.type.mono.copy(color = colors.textTertiary, textAlign = TextAlign.End),
        )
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
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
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

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun MachineRow(ui: MachineUi, onClick: () -> Unit, onWake: () -> Unit) {
    val colors = FactoryTheme.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 52.dp)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 4.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        StatusDot(statusColor(ui.status))
        Spacer(Modifier.width(10.dp))
        FlowRow(
            modifier = Modifier.weight(1f),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalArrangement = Arrangement.spacedBy(4.dp),
            itemVerticalAlignment = Alignment.CenterVertically,
        ) {
            BasicText(
                text = ui.machine.name,
                modifier = Modifier.padding(end = 8.dp),
                style = FactoryTheme.type.ui.copy(color = colors.textPrimary),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
                itemVerticalAlignment = Alignment.CenterVertically,
            ) {
                KindBadge(ui.machine.kind)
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
    }
}
