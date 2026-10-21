package dev.parthd.android.chat.terminal

import com.termux.terminal.TerminalColors
import com.termux.terminal.TerminalSession
import java.util.Properties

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

    fun properties(dark: Boolean, background: String): Properties = Properties().apply {
        (if (dark) DARK_ANSI else LIGHT_ANSI).forEachIndexed { index, color -> setProperty("color$index", color) }
        setProperty("background", background)
        val foreground = if (dark) "#f2f0f0" else "#000000"
        setProperty("foreground", foreground)
        setProperty("cursor", foreground)
    }

    private var applied: Pair<Boolean, String>? = null

    /**
     * Termux keeps one scheme for the process, so the theme is applied there, then each emulator
     * resets its colors from it. That happens only when the theme changes, since a reset also drops
     * colors a program set with OSC 4, 10, or 11; a new emulator copies the scheme when it starts.
     * Main thread only. Returns true when it changed the theme.
     */
    fun apply(dark: Boolean, background: String, sessions: List<TerminalSession>): Boolean {
        if (applied == dark to background) return false
        TerminalColors.COLOR_SCHEME.updateWith(properties(dark, background))
        applied = dark to background
        sessions.forEach { it.emulator?.mColors?.reset() }
        return true
    }
}
