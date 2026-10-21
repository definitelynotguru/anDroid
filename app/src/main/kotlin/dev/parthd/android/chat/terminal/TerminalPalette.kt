package dev.parthd.android.chat.terminal

import io.github.sagernet.libghostty.GhosttyTheme

/**
 * Desktop's xterm palettes (`T7s` dark and `k7s` light in Factory Desktop 0.191.0), ANSI 0 to 15.
 * The background is the page color, as Core UI v2 sets it on desktop.
 */
internal object TerminalPalette {
    private val DARK_ANSI = listOf(
        0x282523, 0xd9363e, 0x5b8e63, 0xe3992a, 0x378bc8, 0xd56a26, 0x50acf2, 0xf2f0f0,
        0x59514d, 0xe54048, 0x6fab78, 0xf0a330, 0x50acf2, 0xf27b2f, 0x50acf2, 0xf2f0f0,
    )
    private val LIGHT_ANSI = listOf(
        0x282523, 0xc43037, 0x4a7450, 0xb1761e, 0x157ac6, 0xbc4b00, 0x157ac6, 0x736864,
        0x59514d, 0xd9363e, 0x5b8e63, 0xe3992a, 0x378bc8, 0xee6018, 0x378bc8, 0x000000,
    )

    /** [background] is ARGB. Colors 16 to 255 keep libghostty's xterm defaults. */
    fun theme(dark: Boolean, background: Int): GhosttyTheme {
        val foreground = opaque(if (dark) 0xf2f0f0 else 0x000000)
        val ansi = (if (dark) DARK_ANSI else LIGHT_ANSI).map(::opaque)
        return GhosttyTheme(
            foreground = foreground,
            background = background,
            cursorColor = foreground,
            selectionBackground = opaque(if (dark) 0x59514d else 0xc8c5c2),
            selectionForeground = null,
            palette = ansi + List(256 - ansi.size) { null },
        )
    }

    private fun opaque(rgb: Int): Int = rgb or 0xff000000.toInt()
}
