package dev.parthd.android.chat.terminal

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TerminalPaletteTest {
    @Test
    fun darkAndLightUseDesktopsAnsiColorsOnThePageColor() {
        val dark = TerminalPalette.properties(dark = true, background = "#161413")
        assertEquals("#d9363e", dark.getProperty("color1"))
        assertEquals("#f2f0f0", dark.getProperty("foreground"))
        assertEquals("#161413", dark.getProperty("background"))
        val light = TerminalPalette.properties(dark = false, background = "#f2f0f0")
        assertEquals("#c43037", light.getProperty("color1"))
        assertEquals("#000000", light.getProperty("foreground"))
    }

    @Test
    fun onlyAThemeChangeResetsTheEmulators() {
        // A unique background, so no earlier test has applied this theme already.
        assertTrue(TerminalPalette.apply(dark = true, background = "#010203", sessions = emptyList()))
        assertFalse(TerminalPalette.apply(dark = true, background = "#010203", sessions = emptyList()))
        assertTrue(TerminalPalette.apply(dark = false, background = "#010203", sessions = emptyList()))
    }
}
