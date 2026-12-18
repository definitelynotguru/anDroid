package dev.parthd.android.chat.terminal

import com.termux.terminal.TerminalColors
import com.termux.terminal.TerminalSession
import java.util.Properties
import java.util.WeakHashMap

/**
 * Desktop's xterm palettes (`T7s` dark and `k7s` light in Factory Desktop 0.191.0), ANSI 0 to 15.
 * The background is the page color, as Core UI v2 sets it on desktop.
 */
internal object TerminalPalette {
    private val DARK_ANSI = listOf(
        "#282523", "#d9363e", "#5b8e63", "#e3992a", "#378bc8", "#d56a26", "#50acf2", "#f2f0f0",
        "#59514d", "#e54048", "#6fab78", "#f0a330", "#50acf2", "#f27b2f", "#50acf2", "#f2f0f0",
    )
    private val LIGHT_ANSI = listOf(
        "#282523", "#c43037", "#4a7450", "#b1761e", "#157ac6", "#bc4b00", "#157ac6", "#736864",
        "#59514d", "#d9363e", "#5b8e63", "#e3992a", "#378bc8", "#ee6018", "#378bc8", "#000000",
    )

    fun properties(dark: Boolean, background: String, cursor: String? = null): Properties = Properties().apply {
        (if (dark) DARK_ANSI else LIGHT_ANSI).forEachIndexed { index, color -> setProperty("color$index", color) }
        setProperty("background", background)
        val foreground = if (dark) "#f2f0f0" else "#000000"
        setProperty("foreground", foreground)
        setProperty("cursor", cursor ?: foreground)
    }

    private var applied: Triple<Boolean, String, String?>? = null

    /** The theme each session last drew in, so one from a chat that was away resets on its return. */
    private val drawnIn = WeakHashMap<TerminalSession, Triple<Boolean, String, String?>>()

    /**
     * Termux keeps one scheme for the process, so the theme is applied there, then each emulator
     * resets its colors from it. That happens only when the theme changed since the session last
     * showed, since a reset also drops colors a program set with OSC 4, 10, or 11. A session seen
     * for the first time has no emulator yet, and its emulator copies the scheme when it starts.
     * Main thread only. Returns true when it changed the scheme.
     */
    fun apply(dark: Boolean, background: String, sessions: List<TerminalSession>, cursor: String? = null): Boolean {
        val theme = Triple(dark, background, cursor)
        val changed = applied != theme
        if (changed) {
            TerminalColors.COLOR_SCHEME.updateWith(properties(dark, background, cursor))
            applied = theme
        }
        sessions.forEach { session ->
            val before = drawnIn.put(session, theme)
            if (before != null && before != theme) session.emulator?.mColors?.reset()
        }
        return changed
    }
}
