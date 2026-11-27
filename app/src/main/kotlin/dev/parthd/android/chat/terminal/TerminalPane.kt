package dev.parthd.android.chat.terminal

import android.content.ClipData
import android.content.ClipboardManager
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.inputmethod.InputMethodManager
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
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

/** The Terminal tab: desktop's terminal tabs, the emulator, and an extra key row above the keyboard. */
@Composable
fun TerminalPane(controller: TerminalController, modifier: Modifier = Modifier) {
    val state by controller.state.collectAsStateWithLifecycle()
    val colors = FactoryTheme.colors
    LaunchedEffect(controller) { controller.show() }
    // Ctrl is one-shot, as on Termux's extra keys: it applies to the next key, then lets go.
    var ctrl by rememberSaveable { mutableStateOf(false) }
    // The view the extra keys type into. Not state: nothing redraws when it changes.
    val viewRef = remember { arrayOfNulls<TerminalView>(1) }
    Column(modifier.background(colors.page)) {
        TerminalTabs(state, onSelect = controller::select, onClose = controller::close, onCreate = controller::create)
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
                ref = viewRef,
                // The inset shows the page color, which is also the terminal's background.
                modifier = Modifier.fillMaxWidth().weight(1f).padding(start = 8.dp, end = 8.dp, top = 6.dp),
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
                enabled = !selected.exited && !state.offline,
                onCtrl = { ctrl = !ctrl },
                onKey = { code -> viewRef[0]?.onKeyDown(code, KeyEvent(KeyEvent.ACTION_DOWN, code)) },
                onChar = { char -> viewRef[0]?.inputCodePoint(TerminalView.KEY_EVENT_SOURCE_SOFT_KEYBOARD, char.code, false, false) },
            )
        }
    }
}

@Composable
private fun TerminalTabs(state: TerminalsState, onSelect: (String) -> Unit, onClose: (String) -> Unit, onCreate: () -> Unit) {
    val colors = FactoryTheme.colors
    Row(
        Modifier.fillMaxWidth().height(IntrinsicSize.Min),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(Modifier.weight(1f).horizontalScroll(rememberScrollState()).padding(horizontal = 4.dp)) {
            state.tabs.forEach { tab ->
                val active = tab.id == state.selected
                val label = stringResource(R.string.terminal_tab, tab.number) + if (tab.exited) " " + stringResource(R.string.terminal_exited) else ""
                Row(
                    Modifier
                        .heightIn(min = 48.dp)
                        .background(if (active) colors.selected else colors.page)
                        .clickable(role = Role.Tab) { onSelect(tab.id) }
                        .padding(start = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    BasicText(label, style = FactoryTheme.type.mono.copy(color = if (active) colors.textPrimary else colors.textSecondary))
                    val close = stringResource(R.string.terminal_close, tab.number)
                    Box(
                        Modifier
                            .size(36.dp, 48.dp)
                            .clickable(role = Role.Button) { onClose(tab.id) }
                            .semantics { contentDescription = close },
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
        val create = stringResource(R.string.terminal_create)
        Box(
            Modifier
                .size(48.dp)
                .clickable(role = Role.Button, onClick = onCreate)
                .semantics { contentDescription = create },
            contentAlignment = Alignment.Center,
        ) {
            Image(painterResource(R.drawable.ic_plus), null, Modifier.size(16.dp), colorFilter = ColorFilter.tint(colors.textSecondary))
        }
    }
    Box(Modifier.fillMaxWidth().height(1.dp).background(colors.borderInner))
}

@Composable
private fun TerminalSurface(
    session: TerminalSession,
    all: List<TerminalSession>,
    client: TerminalClient,
    ctrl: () -> Boolean,
    ref: Array<TerminalView?>,
    modifier: Modifier,
) {
    val colors = FactoryTheme.colors
    val density = LocalDensity.current
    val readCtrl by rememberUpdatedState(ctrl)
    var fontSp by rememberSaveable { mutableStateOf(DEFAULT_FONT_SP) }
    val background = String.format("#%06x", colors.page.toArgb() and 0xffffff)
    // Before the view lays out, so a new emulator starts in the theme's colors.
    TerminalPalette.apply(colors.isDark, background, all)
    AndroidView(
        modifier = modifier,
        factory = { context ->
            TerminalView(context, null).apply {
                ref[0] = this
                isFocusable = true
                isFocusableInTouchMode = true
                setTextSize(with(density) { fontSp.sp.roundToPx() })
                ResourcesCompat.getFont(context, R.font.geist_mono_regular)?.let(::setTypeface)
                setTerminalViewClient(object : TerminalViewClient {
                    override fun onScale(scale: Float): Float {
                        if (scale in 0.9f..1.1f) return scale
                        fontSp = (fontSp + if (scale > 1f) 1 else -1).coerceIn(MIN_FONT_SP, MAX_FONT_SP)
                        setTextSize(with(density) { fontSp.sp.roundToPx() })
                        return 1f
                    }

                    override fun onSingleTapUp(e: MotionEvent) {
                        requestFocus()
                        context.getSystemService(InputMethodManager::class.java).showSoftInput(this@apply, 0)
                    }

                    override fun shouldBackButtonBeMappedToEscape() = false
                    override fun shouldEnforceCharBasedInput() = false
                    override fun isTerminalViewSelected() = true
                    override fun copyModeChanged(copyMode: Boolean) = Unit
                    override fun onKeyDown(keyCode: Int, e: KeyEvent, session: TerminalSession) = false
                    override fun onKeyUp(keyCode: Int, e: KeyEvent) = false
                    override fun onLongPress(event: MotionEvent) = false
                    override fun readControlKey() = readCtrl()
                    override fun readAltKey() = false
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
    val context = LocalContext.current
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
    DisposableEffect(Unit) { onDispose { ref[0] = null } }
}

private sealed interface ExtraKey {
    val label: String

    data class Code(override val label: String, val code: Int, val repeats: Boolean = false) : ExtraKey

    data class Char(override val label: String, val char: kotlin.Char) : ExtraKey

    data object Ctrl : ExtraKey {
        override val label = "Ctrl"
    }
}

private val EXTRA_KEYS = listOf(
    ExtraKey.Code("Esc", KeyEvent.KEYCODE_ESCAPE),
    ExtraKey.Code("Tab", KeyEvent.KEYCODE_TAB),
    ExtraKey.Ctrl,
    ExtraKey.Code("←", KeyEvent.KEYCODE_DPAD_LEFT, repeats = true),
    ExtraKey.Code("↑", KeyEvent.KEYCODE_DPAD_UP, repeats = true),
    ExtraKey.Code("↓", KeyEvent.KEYCODE_DPAD_DOWN, repeats = true),
    ExtraKey.Code("→", KeyEvent.KEYCODE_DPAD_RIGHT, repeats = true),
    ExtraKey.Char("|", '|'),
    ExtraKey.Char("~", '~'),
    ExtraKey.Char("/", '/'),
)

@Composable
private fun ExtraKeys(ctrl: Boolean, enabled: Boolean, onCtrl: () -> Unit, onKey: (Int) -> Unit, onChar: (kotlin.Char) -> Unit) {
    val colors = FactoryTheme.colors
    Box(Modifier.fillMaxWidth().height(1.dp).background(colors.borderInner))
    Row(Modifier.fillMaxWidth().background(colors.surface)) {
        EXTRA_KEYS.forEach { key ->
            val active = key == ExtraKey.Ctrl && ctrl
            val press: () -> Unit = when (key) {
                is ExtraKey.Code -> ({ onKey(key.code) })
                is ExtraKey.Char -> ({ onChar(key.char) })
                ExtraKey.Ctrl -> onCtrl
            }
            Key(
                label = key.label,
                active = active,
                enabled = enabled,
                repeats = key is ExtraKey.Code && key.repeats,
                onPress = press,
                modifier = Modifier.weight(1f),
            )
        }
    }
}

/** Arrows repeat while held, as Gboard's keys do. */
@Composable
private fun Key(label: String, active: Boolean, enabled: Boolean, repeats: Boolean, onPress: () -> Unit, modifier: Modifier) {
    val colors = FactoryTheme.colors
    // The gesture block is keyed on what cannot change mid-press, and reads the action through this.
    val press by rememberUpdatedState(onPress)
    val scope = rememberCoroutineScope()
    Box(
        modifier
            .heightIn(min = 48.dp)
            .background(if (active) colors.accentDim else colors.surface)
            .semantics {
                role = Role.Button
                contentDescription = label
            }
            .then(
                if (!enabled) {
                    Modifier
                } else if (repeats) {
                    Modifier.pointerInput(Unit) {
                        awaitEachGesture {
                            awaitFirstDown()
                            press()
                            val held = scope.launch {
                                delay(REPEAT_DELAY_MS)
                                while (true) {
                                    press()
                                    delay(REPEAT_INTERVAL_MS)
                                }
                            }
                            waitForUpOrCancellation()
                            held.cancel()
                        }
                    }
                } else {
                    Modifier.clickable(onClick = { press() })
                },
            ),
        contentAlignment = Alignment.Center,
    ) {
        BasicText(
            label,
            style = FactoryTheme.type.mono.copy(
                color = when {
                    !enabled -> colors.textTertiary
                    active -> colors.accentText
                    else -> colors.textPrimary
                },
                fontSize = 13.sp,
            ),
        )
    }
}

private const val DEFAULT_FONT_SP = 12
private const val MIN_FONT_SP = 8
private const val MAX_FONT_SP = 24
private const val REPEAT_DELAY_MS = 400L
private const val REPEAT_INTERVAL_MS = 50L
