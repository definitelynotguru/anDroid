package dev.parthd.android.machines

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.tween
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import dev.parthd.android.R
import dev.parthd.android.home.KindBadge
import dev.parthd.android.home.statusColor
import dev.parthd.android.home.statusText
import dev.parthd.android.ui.components.ButtonStyle
import dev.parthd.android.ui.components.FactoryButton
import dev.parthd.android.ui.components.SectionLabel
import dev.parthd.android.ui.components.StatusDot
import dev.parthd.android.ui.components.FactoryTextField
import dev.parthd.android.ui.theme.FactoryTheme
import dev.parthd.protocol.Endpoint

/** Desktop's sheet and panel curve, 220ms. */
private val sheetEasing = CubicBezierEasing(0.16f, 1f, 0.3f, 1f)

/**
 * A bottom sheet over Home. [machine] null hides it; the last machine stays on screen while the
 * sheet slides out.
 */
@Composable
fun MachineSheet(
    machine: MachineUi?,
    prefs: MachinePrefs,
    endpoint: Endpoint?,
    onSave: (MachinePrefs) -> Unit,
    onDismiss: () -> Unit,
) {
    val visible = remember { MutableTransitionState(false) }
    visible.targetState = machine != null
    var shown by remember { mutableStateOf(machine) }
    if (machine != null) shown = machine
    BackHandler(enabled = machine != null, onBack = onDismiss)

    Box(Modifier.fillMaxSize()) {
        AnimatedVisibility(
            visibleState = visible,
            enter = fadeIn(tween(162)),
            exit = fadeOut(tween(126)),
        ) {
            Box(
                Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = if (FactoryTheme.colors.isDark) 0.6f else 0.32f))
                    .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null, onClick = onDismiss),
            )
        }
        AnimatedVisibility(
            visibleState = visible,
            modifier = Modifier.align(Alignment.BottomCenter),
            enter = slideInVertically(tween(220, easing = sheetEasing)) { it },
            exit = slideOutVertically(tween(220, easing = sheetEasing)) { it },
        ) {
            shown?.let { SheetBody(it, prefs, endpoint, onSave, onDismiss) }
        }
    }
}

@Composable
private fun SheetBody(
    ui: MachineUi,
    prefs: MachinePrefs,
    endpoint: Endpoint?,
    onSave: (MachinePrefs) -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = FactoryTheme.colors
    val shape = RoundedCornerShape(topStart = 4.dp, topEnd = 4.dp)
    var mode by rememberSaveable(ui.machine.id) { mutableStateOf(prefs.mode) }
    val address = rememberTextFieldState(prefs.directUrl.orEmpty())
    val typed = address.text.toString()
    val normalized = normalizeDirectUrl(typed)
    val needsAddress = mode != ConnectionMode.RELAY
    val valid = !needsAddress || normalized != null
    val next = MachinePrefs(mode, if (typed.isBlank()) null else normalized ?: typed.trim())
    val changed = next != prefs

    Column(
        modifier = Modifier
            .widthIn(max = 640.dp)
            .fillMaxWidth()
            .shadow(12.dp, shape, ambientColor = Color.Black, spotColor = Color.Black)
            .background(colors.surfaceRaised, shape)
            .border(1.dp, colors.borderOuter, shape)
            .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) {}
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal))
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            BasicText(ui.machine.name, style = FactoryTheme.type.title.copy(color = colors.textPrimary))
            Spacer(Modifier.width(8.dp))
            KindBadge(ui.machine.kind)
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            StatusDot(statusColor(ui.status))
            Spacer(Modifier.width(8.dp))
            val using = when (endpoint) {
                is Endpoint.Direct -> stringResource(R.string.machine_using_direct, endpoint.url)
                is Endpoint.Relay -> stringResource(R.string.machine_using_relay)
                null -> null
            }
            BasicText(
                text = listOfNotNull(statusText(ui.status), using, ui.machine.remoteUser.takeIf { it.isNotEmpty() }).joinToString("  ·  "),
                style = FactoryTheme.type.caption.copy(color = colors.textSecondary),
            )
        }
        statusExplanation(ui.status)?.let {
            BasicText(it, style = FactoryTheme.type.caption.copy(color = colors.textTertiary))
        }

        SectionLabel(stringResource(R.string.machine_connection), Modifier.padding(top = 12.dp))
        ModePicker(mode) { mode = it }
        BasicText(
            text = stringResource(
                when (mode) {
                    ConnectionMode.RELAY -> R.string.machine_mode_relay_body
                    ConnectionMode.DIRECT -> R.string.machine_mode_direct_body
                    ConnectionMode.AUTO -> R.string.machine_mode_auto_body
                },
            ),
            style = FactoryTheme.type.caption.copy(color = colors.textSecondary),
        )

        if (needsAddress) {
            SectionLabel(stringResource(R.string.machine_address), Modifier.padding(top = 8.dp))
            FactoryTextField(state = address, placeholder = "ws://192.168.1.20:47125", keyboardType = KeyboardType.Uri)
            if (typed.isNotBlank() && normalized == null) {
                BasicText(stringResource(R.string.machine_address_invalid), style = FactoryTheme.type.caption.copy(color = colors.errorText))
            }
            if (normalized != null && normalized.startsWith("ws://")) {
                BasicText(
                    text = stringResource(R.string.machine_plain_ws_warning),
                    modifier = Modifier
                        .fillMaxWidth()
                        .border(1.dp, colors.warningFill, FactoryTheme.shapes.control)
                        .padding(10.dp),
                    style = FactoryTheme.type.caption.copy(color = colors.warningText),
                )
            }
        }

        Spacer(Modifier.height(4.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End), modifier = Modifier.fillMaxWidth()) {
            FactoryButton(stringResource(R.string.cancel), onDismiss, style = ButtonStyle.Text)
            FactoryButton(
                stringResource(R.string.save),
                {
                    onSave(next)
                    onDismiss()
                },
                enabled = changed && valid,
            )
        }
    }
}

@Composable
private fun statusExplanation(status: MachineStatus): String? = when (status) {
    MachineStatus.AuthRejected -> stringResource(R.string.machine_auth_rejected_body)
    MachineStatus.Paused -> stringResource(R.string.machine_paused_body)
    MachineStatus.Offline -> stringResource(R.string.machine_offline_body)
    else -> null
}

@Composable
private fun ModePicker(mode: ConnectionMode, onChange: (ConnectionMode) -> Unit) {
    val colors = FactoryTheme.colors
    val shape = FactoryTheme.shapes.control
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .border(1.dp, colors.borderInner, shape)
            .padding(2.dp),
    ) {
        ConnectionMode.entries.forEach { option ->
            val selected = option == mode
            val fill by animateColorAsState(if (selected) colors.selected else Color.Transparent, tween(100), label = "mode fill")
            Box(
                modifier = Modifier
                    .weight(1f)
                    .heightIn(min = 44.dp)
                    .background(fill, shape)
                    .semantics { this.selected = selected }
                    .clickable(role = Role.Tab) { onChange(option) },
                contentAlignment = Alignment.Center,
            ) {
                BasicText(
                    text = stringResource(
                        when (option) {
                            ConnectionMode.RELAY -> R.string.machine_mode_relay
                            ConnectionMode.DIRECT -> R.string.machine_mode_direct
                            ConnectionMode.AUTO -> R.string.machine_mode_auto
                        },
                    ),
                    style = FactoryTheme.type.ui.copy(
                        color = if (selected) colors.textPrimary else colors.textSecondary,
                        textAlign = TextAlign.Center,
                    ),
                )
            }
        }
    }
}
