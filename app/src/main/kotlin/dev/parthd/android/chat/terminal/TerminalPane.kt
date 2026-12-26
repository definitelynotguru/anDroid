package dev.parthd.android.chat.terminal

import android.content.ClipData
import android.content.ClipboardManager
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewTreeObserver
import android.view.inputmethod.InputMethodManager
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import androidx.core.content.res.ResourcesCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.termux.terminal.TerminalSession
import com.termux.view.TerminalView
import com.termux.view.TerminalViewClient
import dev.parthd.android.R
import dev.parthd.android.ui.components.ButtonStyle
import dev.parthd.android.ui.components.FactoryButton
import dev.parthd.android.ui.components.Spinner
import dev.parthd.android.ui.theme.FactoryTheme
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private val HOME_PREFIX = Regex("^/(?:home|Users)/[^/]+(?=/|$)")

internal fun shortHomePath(path: String): String = HOME_PREFIX.replace(path.trim(), "~")

/** The Terminal tab: compact status header with overflow/tabs, emulator viewport, and extra keys. */
@Composable
fun TerminalPane(controller: TerminalController, modifier: Modifier = Modifier) {
    val state by controller.state.collectAsStateWithLifecycle()
    val colors = FactoryTheme.colors
    LaunchedEffect(controller) { controller.show() }
    var ctrl by rememberSaveable { mutableStateOf(false) }
    var alt by rememberSaveable { mutableStateOf(false) }
    val viewRef = remember { arrayOfNulls<TerminalView>(1) }
    Column(modifier.background(colors.page)) {
        TerminalHeader(state, onSelect = controller::select, onClose = controller::close, onCreate = controller::create)
        val selected = state.tabs.firstOrNull { it.id == state.selected }
        if (selected == null) {
            Column(
                Modifier.fillMaxWidth().weight(1f).padding(24.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                if (state.loading) {
                    Spinner()
                } else {
                    state.error?.let {
                        BasicText(stringResource(R.string.terminal_list_failed, it), style = FactoryTheme.type.ui.copy(color = colors.errorText))
                    }
                    FactoryButton(stringResource(R.string.terminal_create), controller::create, style = ButtonStyle.Secondary)
                }
            }
        } else {
            TerminalSurface(
                session = selected.session,
                all = state.tabs.map { it.session },
                client = controller.client,
                ctrl = { ctrl.also { ctrl = false } },
                alt = { alt.also { alt = false } },
                ref = viewRef,
                modifier = Modifier.fillMaxWidth().weight(1f).padding(start = 10.dp, end = 10.dp, top = 8.dp, bottom = 4.dp),
            )
            if (state.offline) {
                BasicText(
                    stringResource(R.string.terminal_offline),
                    Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                    style = FactoryTheme.type.caption.copy(color = colors.warningText),
                )
            }
            ExtraKeys(
                ctrl = ctrl,
                alt = alt,
                enabled = !selected.exited && !state.offline,
                onCtrl = { ctrl = !ctrl },
                onAlt = { alt = !alt },
                onKey = { code -> viewRef[0]?.onKeyDown(code, KeyEvent(KeyEvent.ACTION_DOWN, code)) },
            )
        }
    }
}

@Composable
private fun TerminalHeader(
    state: TerminalsState,
    onSelect: (String) -> Unit,
    onClose: (String) -> Unit,
    onCreate: () -> Unit,
) {
    val colors = FactoryTheme.colors
    val selected = state.tabs.firstOrNull { it.id == state.selected }
    val shortCwd = state.cwd?.takeIf { it.isNotBlank() }?.let(::shortHomePath)
    var menuOpen by remember { mutableStateOf(false) }
    val menuLabel = stringResource(R.string.terminal_menu)

    Row(
        Modifier.fillMaxWidth().heightIn(min = 44.dp).padding(start = 14.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (state.tabs.size <= 1) {
            val dotColor = when {
                state.offline -> colors.warningFill
                selected != null && !selected.exited -> colors.successFill
                else -> colors.textTertiary
            }
            Box(Modifier.size(7.dp).background(dotColor, CircleShape))
            Spacer(Modifier.width(8.dp))
            if (selected != null) {
                val label = terminalTabLabel(selected)
                if (shortCwd != null) {
                    TerminalHeaderTitle(label, shortCwd, Modifier.weight(1f))
                } else {
                    BasicText(
                        label,
                        Modifier.weight(1f),
                        style = FactoryTheme.type.mono.copy(color = colors.textSecondary),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            } else {
                BasicText(
                    shortCwd ?: stringResource(R.string.terminal_header_fallback),
                    Modifier.weight(1f),
                    style = FactoryTheme.type.mono.copy(color = colors.textTertiary),
                    maxLines = 1,
                    overflow = if (shortCwd != null) TextOverflow.StartEllipsis else TextOverflow.Ellipsis,
                )
            }
        } else {
            Row(
                Modifier.weight(1f).horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                state.tabs.forEach { tab ->
                    val active = tab.id == state.selected
                    val label = terminalTabLabel(tab)
                    val dotColor = when {
                        state.offline -> colors.warningFill
                        tab.exited -> colors.textTertiary
                        else -> colors.successFill
                    }
                    Row(
                        Modifier
                            .heightIn(min = 44.dp)
                            .background(if (active) colors.selected else Color.Transparent, FactoryTheme.shapes.surface),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Row(
                            Modifier
                                .heightIn(min = 44.dp)
                                .clickable(role = Role.Tab) { onSelect(tab.id) }
                                .padding(start = 10.dp, end = 4.dp),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Box(Modifier.size(6.dp).background(dotColor, CircleShape))
                            BasicText(
                                label,
                                style = FactoryTheme.type.mono.copy(color = if (active) colors.textPrimary else colors.textSecondary),
                                maxLines = 1,
                            )
                        }
                        val closeLabel = stringResource(R.string.terminal_close, tab.number)
                        Box(
                            Modifier
                                .size(44.dp)
                                .clickable(role = Role.Button, onClickLabel = closeLabel) { onClose(tab.id) }
                                .semantics { contentDescription = closeLabel },
                            contentAlignment = Alignment.Center,
                        ) {
                            Image(
                                painterResource(R.drawable.ic_x),
                                null,
                                Modifier.size(12.dp),
                                colorFilter = ColorFilter.tint(colors.textTertiary),
                            )
                        }
                    }
                }
            }
        }

        Box {
            Box(
                Modifier
                    .size(44.dp)
                    .clickable(role = Role.Button, onClickLabel = menuLabel) { menuOpen = true }
                    .semantics { contentDescription = menuLabel },
                contentAlignment = Alignment.Center,
            ) {
                Image(
                    painterResource(R.drawable.ic_ellipsis),
                    null,
                    Modifier.size(16.dp),
                    colorFilter = ColorFilter.tint(colors.textSecondary),
                )
            }
            if (menuOpen) {
                val shape = FactoryTheme.shapes.surface
                Popup(alignment = Alignment.TopEnd, onDismissRequest = { menuOpen = false }, properties = PopupProperties(focusable = true)) {
                    Column(
                        Modifier
                            .widthIn(min = 196.dp)
                            .background(colors.surfaceRaised, shape)
                            .border(1.dp, colors.borderInner, shape)
                            .padding(vertical = 4.dp),
                    ) {
                        val createLabel = stringResource(R.string.terminal_create)
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .heightIn(min = 44.dp)
                                .clickable(role = Role.Button, onClickLabel = createLabel) {
                                    menuOpen = false
                                    onCreate()
                                }
                                .semantics { contentDescription = createLabel }
                                .padding(horizontal = 12.dp),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Image(painterResource(R.drawable.ic_plus), null, Modifier.size(14.dp), colorFilter = ColorFilter.tint(colors.textSecondary))
                            BasicText(createLabel, style = FactoryTheme.type.ui.copy(color = colors.textPrimary))
                        }
                        if (selected != null) {
                            val closeLabel = stringResource(R.string.terminal_close, selected.number)
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 44.dp)
                                    .clickable(role = Role.Button, onClickLabel = closeLabel) {
                                        menuOpen = false
                                        onClose(selected.id)
                                    }
                                    .semantics { contentDescription = closeLabel }
                                    .padding(horizontal = 12.dp),
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Image(painterResource(R.drawable.ic_x), null, Modifier.size(14.dp), colorFilter = ColorFilter.tint(colors.textSecondary))
                                BasicText(closeLabel, style = FactoryTheme.type.ui.copy(color = colors.textPrimary))
                            }
                        }
                    }
                }
            }
        }
    }
    Box(Modifier.fillMaxWidth().height(1.dp).background(colors.borderOuter))
}

@Composable
private fun TerminalHeaderTitle(
    label: String,
    folder: String,
    modifier: Modifier = Modifier,
) {
    val colors = FactoryTheme.colors
    val mono = FactoryTheme.type.mono
    Layout(
        modifier = modifier,
        content = {
            BasicText(
                label,
                style = mono.copy(color = colors.textSecondary),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            BasicText(
                " · ",
                style = mono.copy(color = colors.textTertiary),
                maxLines = 1,
                softWrap = false,
            )
            BasicText(
                folder,
                style = mono.copy(color = colors.textTertiary),
                maxLines = 1,
                overflow = TextOverflow.StartEllipsis,
            )
        },
    ) { measurables, constraints ->
        val maxWidth = constraints.maxWidth
        val loose = constraints.copy(minWidth = 0, minHeight = 0)
        val sep = measurables[1].measure(loose)
        val rem = (maxWidth - sep.width).coerceAtLeast(0)
        val folderNatural = measurables[2].maxIntrinsicWidth(constraints.maxHeight)
        val labelMax = (rem - minOf(folderNatural, rem / 2)).coerceAtLeast(0)
        val labelPlaceable = measurables[0].measure(loose.copy(maxWidth = labelMax))
        val folderMax = (rem - labelPlaceable.width).coerceAtLeast(0)
        val folderPlaceable = measurables[2].measure(loose.copy(maxWidth = folderMax))
        val height = maxOf(labelPlaceable.height, sep.height, folderPlaceable.height)
        val width = (labelPlaceable.width + sep.width + folderPlaceable.width).coerceIn(constraints.minWidth, maxWidth)
        layout(width, height) {
            var x = 0
            labelPlaceable.placeRelative(x, (height - labelPlaceable.height) / 2)
            x += labelPlaceable.width
            sep.placeRelative(x, (height - sep.height) / 2)
            x += sep.width
            folderPlaceable.placeRelative(x, (height - folderPlaceable.height) / 2)
        }
    }
}

@Composable
private fun terminalTabLabel(tab: TerminalTab): String =
    stringResource(R.string.terminal_tab, tab.number) + if (tab.exited) " " + stringResource(R.string.terminal_exited) else ""

@Composable
private fun TerminalSurface(
    session: TerminalSession,
    all: List<TerminalSession>,
    client: TerminalClient,
    ctrl: () -> Boolean,
    alt: () -> Boolean,
    ref: Array<TerminalView?>,
    modifier: Modifier,
) {
    val colors = FactoryTheme.colors
    val density = LocalDensity.current
    val readCtrl by rememberUpdatedState(ctrl)
    val readAlt by rememberUpdatedState(alt)
    var fontSp by rememberSaveable { mutableStateOf(DEFAULT_FONT_SP) }
    val background = String.format("#%06x", colors.page.toArgb() and 0xffffff)
    val cursor = String.format("#%06x", colors.accentFill.toArgb() and 0xffffff)
    // Before the view lays out, so a new emulator starts in the theme's colors.
    TerminalPalette.apply(colors.isDark, background, all, cursor = cursor)
    val context = LocalContext.current
    val hostView by rememberUpdatedState(LocalView.current)
    AndroidView(
        modifier = modifier,
        factory = { viewContext ->
            TerminalView(viewContext, null).apply {
                ref[0] = this
                isFocusable = true
                isFocusableInTouchMode = true
                // Track global focus because Android clears view focus before detach without firing OnGlobalFocusChangeListener.
                var ownedFocus = false
                var observer: ViewTreeObserver? = null
                val focusListener = ViewTreeObserver.OnGlobalFocusChangeListener { _, newFocus ->
                    ownedFocus = newFocus === this
                }
                addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
                    override fun onViewAttachedToWindow(v: View) {
                        ref[0] = this@apply
                        ownedFocus = v.hasFocus()
                        observer?.takeIf { it.isAlive }?.removeOnGlobalFocusChangeListener(focusListener)
                        observer = v.viewTreeObserver.also { it.addOnGlobalFocusChangeListener(focusListener) }
                    }

                    override fun onViewDetachedFromWindow(v: View) {
                        observer?.takeIf { it.isAlive }?.removeOnGlobalFocusChangeListener(focusListener)
                        observer = null
                        v.viewTreeObserver.takeIf { it.isAlive }?.removeOnGlobalFocusChangeListener(focusListener)
                        val imm = viewContext.getSystemService(InputMethodManager::class.java)
                        val hadInput = ownedFocus || v.hasFocus() || imm?.isActive(v) == true
                        ownedFocus = false
                        if (hadInput) {
                            val token = v.windowToken ?: hostView.windowToken
                            v.clearFocus()
                            if (token != null) {
                                imm?.hideSoftInputFromWindow(token, 0)
                            }
                        }
                        if (ref[0] === this@apply) ref[0] = null
                    }
                })
                setTextSize(with(density) { fontSp.sp.roundToPx() })
                ResourcesCompat.getFont(viewContext, R.font.geist_mono_regular)?.let(::setTypeface)
                setTerminalViewClient(object : TerminalViewClient {
                    override fun onScale(scale: Float): Float {
                        if (scale in 0.9f..1.1f) return scale
                        fontSp = (fontSp + if (scale > 1f) 1 else -1).coerceIn(MIN_FONT_SP, MAX_FONT_SP)
                        setTextSize(with(density) { fontSp.sp.roundToPx() })
                        return 1f
                    }

                    override fun onSingleTapUp(e: MotionEvent) {
                        requestFocus()
                        viewContext.getSystemService(InputMethodManager::class.java).showSoftInput(this@apply, 0)
                    }

                    override fun shouldBackButtonBeMappedToEscape() = false
                    override fun shouldEnforceCharBasedInput() = false
                    override fun isTerminalViewSelected() = true
                    override fun copyModeChanged(copyMode: Boolean) = Unit
                    override fun onKeyDown(keyCode: Int, e: KeyEvent, session: TerminalSession) = false
                    override fun onKeyUp(keyCode: Int, e: KeyEvent) = false
                    override fun onLongPress(event: MotionEvent) = false
                    override fun readControlKey() = readCtrl()
                    override fun readAltKey() = readAlt()
                    override fun readShiftKey() = false
                    override fun readFnKey() = false
                    override fun onCodePoint(codePoint: Int, ctrlDown: Boolean, session: TerminalSession) = false
                })
            }
        },
        update = { view ->
            view.attachSession(session)
            view.onScreenUpdated()
        },
    )
    DisposableEffect(client, session) {
        client.onChanged = { changed -> ref[0]?.takeIf { it.currentSession === changed }?.onScreenUpdated() }
        client.onFinished = { finished -> ref[0]?.takeIf { it.currentSession === finished }?.invalidate() }
        client.onCopy = { text ->
            context.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("terminal", text))
        }
        client.onPaste = {
            val clip = context.getSystemService(ClipboardManager::class.java).primaryClip
            val text = clip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(context)?.toString()
            if (!text.isNullOrEmpty()) {
                session.emulator?.paste(text)
                ref[0]?.takeIf { it.currentSession === session && it.topRow != 0 }?.let {
                    it.topRow = 0
                    it.invalidate()
                }
            }
        }
        onDispose {
            client.onChanged = null
            client.onFinished = null
            client.onCopy = null
            client.onPaste = null
        }
    }
}

private sealed interface ExtraKey {
    val label: String
    val a11yLabel: String

    data class Code(
        override val label: String,
        override val a11yLabel: String,
        val code: Int,
        val repeats: Boolean = false,
    ) : ExtraKey

    data object Ctrl : ExtraKey {
        override val label = "ctrl"
        override val a11yLabel = "Ctrl"
    }

    data object Alt : ExtraKey {
        override val label = "alt"
        override val a11yLabel = "Alt"
    }
}

private val EXTRA_KEYS = listOf(
    ExtraKey.Code("esc", "Esc", KeyEvent.KEYCODE_ESCAPE),
    ExtraKey.Code("tab", "Tab", KeyEvent.KEYCODE_TAB),
    ExtraKey.Ctrl,
    ExtraKey.Alt,
    ExtraKey.Code("←", "←", KeyEvent.KEYCODE_DPAD_LEFT, repeats = true),
    ExtraKey.Code("↑", "↑", KeyEvent.KEYCODE_DPAD_UP, repeats = true),
    ExtraKey.Code("↓", "↓", KeyEvent.KEYCODE_DPAD_DOWN, repeats = true),
    ExtraKey.Code("→", "→", KeyEvent.KEYCODE_DPAD_RIGHT, repeats = true),
)

@Composable
private fun ExtraKeys(
    ctrl: Boolean,
    alt: Boolean,
    enabled: Boolean,
    onCtrl: () -> Unit,
    onAlt: () -> Unit,
    onKey: (Int) -> Unit,
) {
    val colors = FactoryTheme.colors
    var barWidthPx by remember { mutableIntStateOf(0) }
    Box(Modifier.fillMaxWidth().height(1.dp).background(colors.borderOuter))
    Box(
        Modifier
            .fillMaxWidth()
            .background(colors.surface)
            .onSizeChanged { barWidthPx = it.width },
    ) {
        Box(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())) {
            ExtraKeyStripLayout(minTotalWidthPx = barWidthPx) {
                EXTRA_KEYS.forEach { key ->
                    val active = (key == ExtraKey.Ctrl && ctrl) || (key == ExtraKey.Alt && alt)
                    val press: () -> Unit = when (key) {
                        is ExtraKey.Code -> ({ onKey(key.code) })
                        ExtraKey.Ctrl -> onCtrl
                        ExtraKey.Alt -> onAlt
                    }
                    Key(
                        label = key.label,
                        a11yLabel = key.a11yLabel,
                        active = active,
                        enabled = enabled,
                        repeats = key is ExtraKey.Code && key.repeats,
                        toggleable = key == ExtraKey.Ctrl || key == ExtraKey.Alt,
                        onPress = press,
                    )
                }
            }
        }
    }
}

@Composable
private fun ExtraKeyStripLayout(
    minTotalWidthPx: Int,
    content: @Composable () -> Unit,
) {
    Layout(content = content) { measurables, constraints ->
        if (measurables.isEmpty()) return@Layout layout(0, 0) {}
        val minKeyPx = 40.dp.roundToPx()
        val heightHint = 48.dp.roundToPx()
        val naturalWidths = measurables.map { maxOf(minKeyPx, it.maxIntrinsicWidth(heightHint)) }
        val naturalTotal = naturalWidths.sum()
        val targetWidths = if (minTotalWidthPx > 0 && naturalTotal <= minTotalWidthPx) {
            val base = minTotalWidthPx / measurables.size
            val extra = minTotalWidthPx % measurables.size
            if (naturalWidths.all { it <= base }) {
                List(measurables.size) { i -> base + if (i < extra) 1 else 0 }
            } else {
                val slack = minTotalWidthPx - naturalTotal
                val add = slack / measurables.size
                val rem = slack % measurables.size
                List(measurables.size) { i -> naturalWidths[i] + add + if (i < rem) 1 else 0 }
            }
        } else {
            naturalWidths
        }
        val placeables = measurables.mapIndexed { index, measurable ->
            val w = targetWidths[index]
            measurable.measure(
                Constraints(
                    minWidth = w,
                    maxWidth = w,
                    minHeight = constraints.minHeight,
                    maxHeight = constraints.maxHeight,
                ),
            )
        }
        val totalWidth = placeables.sumOf { it.width }
        val height = placeables.maxOf { it.height }
        layout(totalWidth, height) {
            var x = 0
            for (placeable in placeables) {
                placeable.placeRelative(x, (height - placeable.height) / 2)
                x += placeable.width
            }
        }
    }
}

@Composable
private fun Key(
    label: String,
    a11yLabel: String,
    active: Boolean,
    enabled: Boolean,
    repeats: Boolean,
    toggleable: Boolean,
    onPress: () -> Unit,
) {
    val colors = FactoryTheme.colors
    val press by rememberUpdatedState(onPress)
    val scope = rememberCoroutineScope()
    val modifierState = if (toggleable) {
        stringResource(if (active) R.string.terminal_modifier_armed else R.string.terminal_modifier_off)
    } else {
        null
    }
    Box(
        Modifier
            .heightIn(min = 48.dp)
            .semantics {
                contentDescription = a11yLabel
                if (modifierState != null) {
                    stateDescription = modifierState
                } else {
                    role = Role.Button
                }
            }
            .then(
                if (toggleable) {
                    Modifier.toggleable(
                        value = active,
                        enabled = enabled,
                        role = Role.Button,
                        onValueChange = { press() },
                    )
                } else if (!enabled) {
                    Modifier
                } else if (repeats) {
                    Modifier.pointerInput(Unit) {
                        awaitEachGesture {
                            awaitFirstDown()
                            var repeated = false
                            val held = scope.launch {
                                delay(REPEAT_DELAY_MS)
                                repeated = true
                                while (true) {
                                    press()
                                    delay(REPEAT_INTERVAL_MS)
                                }
                            }
                            val up = try {
                                waitForUpOrCancellation()
                            } finally {
                                held.cancel()
                            }
                            if (up != null && !repeated) press()
                        }
                    }
                } else {
                    Modifier.clickable(onClick = { press() })
                },
            )
            .padding(horizontal = 3.dp, vertical = 6.dp),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier
                .heightIn(min = 34.dp)
                .then(
                    if (active) {
                        Modifier.background(colors.selected, FactoryTheme.shapes.surface)
                    } else {
                        Modifier
                    },
                )
                .padding(horizontal = 10.dp, vertical = 4.dp),
            contentAlignment = Alignment.Center,
        ) {
            BasicText(
                label,
                style = FactoryTheme.type.mono.copy(
                    color = when {
                        !enabled -> colors.textTertiary
                        active -> colors.accentText
                        else -> colors.textSecondary
                    },
                    fontSize = 13.sp,
                ),
                maxLines = 1,
                softWrap = false,
            )
        }
    }
}

private const val DEFAULT_FONT_SP = 12
private const val MIN_FONT_SP = 8
private const val MAX_FONT_SP = 24
private const val REPEAT_DELAY_MS = 400L
private const val REPEAT_INTERVAL_MS = 50L
