package dev.parthd.android.chat.terminal

import android.content.Context
import android.graphics.Typeface
import android.view.KeyEvent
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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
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
import dev.parthd.android.R
import dev.parthd.android.ui.components.ButtonStyle
import dev.parthd.android.ui.components.FactoryButton
import dev.parthd.android.ui.components.Spinner
import dev.parthd.android.ui.theme.FactoryTheme
import io.github.sagernet.libghostty.GhosttyExtraKeysState
import io.github.sagernet.libghostty.GhosttyTerminalSession
import io.github.sagernet.libghostty.GhosttyTerminalView
import io.github.sagernet.libghostty.GhosttyUiHandler
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** The Terminal tab: desktop's terminal tabs, the emulator, and an extra key row above the keyboard. */
@Composable
fun TerminalPane(controller: TerminalController, modifier: Modifier = Modifier) {
    val state by controller.state.collectAsStateWithLifecycle()
    val colors = FactoryTheme.colors
    LaunchedEffect(controller) { controller.show() }
    // Ctrl applies to the next key, typed or from this row, then lets go. A double tap holds it.
    val keys = remember { GhosttyExtraKeysState() }
    val ctrl by keys.ctrl.collectAsStateWithLifecycle()
    // The view the extra keys type into. Not state: nothing redraws when it changes.
    val viewRef = remember { arrayOfNulls<GhosttyTerminalView>(1) }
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
                controller = controller,
                id = selected.id,
                keys = keys,
                ref = viewRef,
                // The inset shows the page color, which is also the terminal's background.
                modifier = Modifier.fillMaxWidth().weight(1f).padding(start = 8.dp, end = 8.dp, top = 6.dp),
            )
            ExtraKeys(
                ctrl = ctrl != GhosttyExtraKeysState.StickyState.INACTIVE,
                enabled = !selected.exited,
                onCtrl = keys::toggleCtrl,
                onKey = { code -> viewRef[0]?.sendKey(code) },
                onChar = { char -> viewRef[0]?.sendText(char.toString()) },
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
    controller: TerminalController,
    id: String,
    keys: GhosttyExtraKeysState,
    ref: Array<GhosttyTerminalView?>,
    modifier: Modifier,
) {
    val colors = FactoryTheme.colors
    val context = LocalContext.current
    val screen = remember(controller, id) { controller.attach(id) { transport -> GhosttyScreen(context.applicationContext, transport) } }
    val session = screen?.session ?: return
    var fontSp by rememberSaveable { mutableFloatStateOf(DEFAULT_FONT_SP) }
    val page = colors.page.toArgb()
    LaunchedEffect(session, colors.isDark, page) {
        session.setTheme(TerminalPalette.theme(colors.isDark, page))
        session.setColorScheme(colors.isDark)
    }
    val typeface = remember(context) { ResourcesCompat.getFont(context, R.font.geist_mono_regular) ?: Typeface.MONOSPACE }
    AndroidView(
        modifier = modifier,
        factory = { viewContext ->
            GhosttyTerminalView(viewContext).apply {
                ref[0] = this
                fontSizeRangeSp = MIN_FONT_SP..MAX_FONT_SP
                fontSizeSp = fontSp
                this.typeface = typeface
                extraKeysState = keys
                uiHandler = PasteWithoutAsking
                listener = object : GhosttyTerminalView.Listener {
                    override fun onFontSizeChanged(view: GhosttyTerminalView, fontSizeSp: Float) {
                        fontSp = fontSizeSp
                    }
                }
            }
        },
        update = { view -> view.session = session },
        onRelease = { view ->
            view.session = null
            if (ref[0] === view) ref[0] = null
        },
    )
}

/** libghostty's emulator for one tab, with desktop's 50,000-line scrollback. */
private class GhosttyScreen(context: Context, transport: GhosttyTerminalSession.Transport) : TerminalScreen {
    override val session = GhosttyTerminalSession(context, GhosttyTerminalSession.Options(maxScrollbackLines = SCROLLBACK_LINES))
        .also { it.transport = transport }

    override fun feed(data: ByteArray) = session.feedOutput(data)

    override fun finish(exitCode: Int) = session.finish(exitCode)

    override fun close() {
        // Dropped first, so the session's close does not ask the daemon to stop the PTY again.
        session.transport = null
        session.close()
    }
}

/**
 * libghostty asks before a paste it calls unsafe, such as one with a line break, and its default
 * drops the paste. Termux and desktop's xterm paste without asking.
 */
private object PasteWithoutAsking : GhosttyUiHandler {
    override fun confirmUnsafePaste(context: Context, paste: () -> Unit) = paste()
}

private sealed interface ExtraKey {
    val label: String

    data class Code(override val label: String, val code: Int, val repeats: Boolean = false) : ExtraKey

    data class Char(override val label: String, val char: kotlin.Char) : ExtraKey

    data object Ctrl : ExtraKey {
        override val label = "Ctrl"
    }
}

/** SPEC's row: Esc, Tab, Ctrl, the arrows, then `|`, `~`, and `/`. */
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

/**
 * One extra key, 48dp tall. Arrows repeat while held, as Gboard's keys do: once at the press, again
 * after 400ms, then every 50ms.
 */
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

private const val DEFAULT_FONT_SP = 12f
private const val MIN_FONT_SP = 8f
private const val MAX_FONT_SP = 24f
private const val SCROLLBACK_LINES = 50_000L
private const val REPEAT_DELAY_MS = 400L
private const val REPEAT_INTERVAL_MS = 50L
