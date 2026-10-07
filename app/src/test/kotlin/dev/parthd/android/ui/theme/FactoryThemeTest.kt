package dev.parthd.android.ui.theme

import androidx.compose.ui.graphics.toArgb
import org.junit.Assert.assertEquals
import org.junit.Test

class FactoryThemeTest {
    private fun hex(argb: Int) = "#%06x".format(argb and 0xFFFFFF)

    @Test
    fun lightTokensMatchSpec() {
        val c = factoryColors(dark = false)
        assertEquals("#ffffff", hex(c.page.toArgb()))
        assertEquals("#fcfafa", hex(c.surface.toArgb()))
        assertEquals("#1d1a18", hex(c.textPrimary.toArgb()))
        assertEquals("#ff5a00", hex(c.accentFill.toArgb()))
        assertEquals("#b34000", hex(c.accentText.toArgb()))
    }

    @Test
    fun darkTokensMatchSpec() {
        val c = factoryColors(dark = true)
        assertEquals("#060505", hex(c.page.toArgb()))
        assertEquals("#0c0b0a", hex(c.surface.toArgb()))
        assertEquals("#fdfcfb", hex(c.textPrimary.toArgb()))
        assertEquals("#ff5a00", hex(c.accentFill.toArgb()))
        assertEquals("#ffa675", hex(c.accentText.toArgb()))
    }
}
