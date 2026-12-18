package dev.parthd.android.chat.terminal

import android.graphics.Color
import com.termux.terminal.RemoteIO
import com.termux.terminal.TerminalSession
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class TerminalPaletteTest {
    @Test
    fun darkAndLightUseDesktopsAnsiColorsOnThePageColor() {
        val dark = TerminalPalette.properties(dark = true, background = "#161413")
        assertEquals("#d9363e", dark.getProperty("color1"))
        assertEquals("#f2f0f0", dark.getProperty("foreground"))
        assertEquals("#161413", dark.getProperty("background"))
        assertEquals("#f2f0f0", dark.getProperty("cursor"))
        val accentCursor = TerminalPalette.properties(dark = true, background = "#161413", cursor = "#d96b27")
        assertEquals("#d96b27", accentCursor.getProperty("cursor"))
        val light = TerminalPalette.properties(dark = false, background = "#f2f0f0")
        assertEquals("#c43037", light.getProperty("color1"))
        assertEquals("#000000", light.getProperty("foreground"))
        assertEquals("#000000", light.getProperty("cursor"))
    }

    @Test
    fun onlyAThemeChangeResetsTheEmulators() {
        // A unique background, so no earlier test has applied this theme already.
        assertTrue(TerminalPalette.apply(dark = true, background = "#010203", sessions = emptyList(), cursor = "#d96b27"))
        assertFalse(TerminalPalette.apply(dark = true, background = "#010203", sessions = emptyList(), cursor = "#d96b27"))
        assertTrue(TerminalPalette.apply(dark = true, background = "#010203", sessions = emptyList(), cursor = "#ef6f2e"))
        assertFalse(TerminalPalette.apply(dark = true, background = "#010203", sessions = emptyList(), cursor = "#ef6f2e"))
        assertTrue(TerminalPalette.apply(dark = false, background = "#010203", sessions = emptyList(), cursor = "#ef6f2e"))
    }

    @Test
    fun aChatShownAfterAThemeChangeElsewhereTakesTheNewColorsAndKeepsThemAfter() {
        val background = "#0a0b0c"
        val shown = emulated()
        val away = emulated()
        TerminalPalette.apply(dark = true, background = background, sessions = listOf(away))
        away.updateSize(80, 24, 10, 20)
        assertEquals(Color.parseColor("#d9363e"), away.emulator.mColors.mCurrentColors[1])

        // The theme changes while another chat's terminal is on screen.
        TerminalPalette.apply(dark = false, background = background, sessions = listOf(shown))
        TerminalPalette.apply(dark = false, background = background, sessions = listOf(away))
        assertEquals(Color.parseColor("#c43037"), away.emulator.mColors.mCurrentColors[1])

        val osc = "\u001b]4;1;#123456\u0007".toByteArray()
        away.emulator.append(osc, osc.size)
        TerminalPalette.apply(dark = false, background = background, sessions = listOf(away))
        assertEquals(Color.parseColor("#123456"), away.emulator.mColors.mCurrentColors[1])
    }

    private fun emulated() = TerminalSession(NoRemote, 100, TerminalClient())
}

internal object NoRemote : RemoteIO {
    override fun start(columns: Int, rows: Int, sink: RemoteIO.Sink) = Unit

    override fun write(data: ByteArray, offset: Int, count: Int) = Unit

    override fun resize(columns: Int, rows: Int) = Unit

    override fun close() = Unit
}
