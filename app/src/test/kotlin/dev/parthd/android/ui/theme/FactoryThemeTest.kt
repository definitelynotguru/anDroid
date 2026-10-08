package dev.parthd.android.ui.theme

import androidx.compose.ui.graphics.toArgb
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.IOException

class FactoryThemeTest {
    private fun hex(argb: Int) = "#%08x".format(argb)

    // Transcribed from the SPEC.md "Design tokens" table, as light to dark.
    private val spec = listOf(
        Triple("page", "#ffffff", "#060505"),
        Triple("surface", "#fcfafa", "#0c0b0a"),
        Triple("surfaceRaised", "#faf8f7", "#100e0d"),
        Triple("hover", "#f4f1ef", "#151311"),
        Triple("selected", "#e9e4e1", "#26211f"),
        Triple("borderOuter", "#f4f1ef", "#1d1a18"),
        Triple("borderInner", "#b5ada7", "#2e2926"),
        Triple("borderStrong", "#998f89", "#564e4a"),
        Triple("textPrimary", "#1d1a18", "#fdfcfb"),
        Triple("textSecondary", "#564e4a", "#b5ada7"),
        Triple("textTertiary", "#998f89", "#80756f"),
        Triple("accentFill", "#ff5a00", "#ff5a00"),
        Triple("accentHover", "#d94d00", "#d94d00"),
        Triple("accentActive", "#b34000", "#b34000"),
        Triple("accentText", "#b34000", "#ffa675"),
        Triple("accentDim", "#fff3ed", "#210b00"),
        Triple("onAccent", "#000000", "#000000"),
        Triple("successFill", "#4f8f41", "#4f8f41"),
        Triple("successText", "#3b6f32", "#6fae5d"),
        Triple("warningFill", "#ee9611", "#ee9611"),
        Triple("warningText", "#93570a", "#f7a828"),
        Triple("errorFill", "#d72d17", "#d72d17"),
        Triple("errorText", "#a91f10", "#f0442e"),
        Triple("codeBackground", "#f7f5f3", "#151311"),
    )

    private fun tokens(c: FactoryColors) = mapOf(
        "page" to c.page, "surface" to c.surface, "surfaceRaised" to c.surfaceRaised, "hover" to c.hover,
        "selected" to c.selected, "borderOuter" to c.borderOuter, "borderInner" to c.borderInner,
        "borderStrong" to c.borderStrong, "textPrimary" to c.textPrimary, "textSecondary" to c.textSecondary,
        "textTertiary" to c.textTertiary, "accentFill" to c.accentFill, "accentHover" to c.accentHover,
        "accentActive" to c.accentActive, "accentText" to c.accentText, "accentDim" to c.accentDim,
        "onAccent" to c.onAccent, "successFill" to c.successFill, "successText" to c.successText,
        "warningFill" to c.warningFill, "warningText" to c.warningText, "errorFill" to c.errorFill,
        "errorText" to c.errorText, "codeBackground" to c.codeBackground,
    ).mapValues { hex(it.value.toArgb()) }

    private fun opaque(rgb: String) = "#ff" + rgb.removePrefix("#")

    @Test
    fun lightTokensMatchSpec() {
        val c = factoryColors(dark = false)
        assertEquals(spec.associate { it.first to opaque(it.second) }, tokens(c))
        assertEquals(false, c.isDark)
    }

    @Test
    fun darkTokensMatchSpec() {
        val c = factoryColors(dark = true)
        assertEquals(spec.associate { it.first to opaque(it.third) }, tokens(c))
        assertEquals(true, c.isDark)
    }

    private fun resource(path: String): String {
        val stream = javaClass.getResourceAsStream("/$path") ?: throw AssertionError("Missing test resource $path")
        return try {
            stream.bufferedReader().use { it.readText() }
        } catch (e: IOException) {
            throw AssertionError("Cannot read test resource $path", e)
        }
    }

    private fun xmlColor(dir: String, name: String): String {
        val color = Regex("""<color name="$name">\s*(#[0-9A-Fa-f]{6}(?:[0-9A-Fa-f]{2})?)\s*</color>""")
            .find(resource("$dir/colors.xml"))?.groupValues?.get(1)?.lowercase()
            ?: throw AssertionError("Missing or invalid $name color in $dir/colors.xml")
        return if (color.length == 7) opaque(color) else color
    }

    private fun windowBackground(dir: String): String? =
        Regex("""<item name="android:windowBackground">\s*([^<\s]+)\s*</item>""")
            .find(resource("$dir/themes.xml"))?.groupValues?.get(1)

    // The window background shows before Compose draws, so it must match the page token or launch flashes.
    @Test
    fun windowBackgroundMatchesPageToken() {
        assertEquals("@color/page", windowBackground("values"))
        assertEquals("@color/page", windowBackground("values-night"))
        assertEquals("#ffffffff", xmlColor("values", "page"))
        assertEquals("#ff060505", xmlColor("values-night", "page"))
        assertEquals(xmlColor("values", "page"), hex(factoryColors(dark = false).page.toArgb()))
        assertEquals(xmlColor("values-night", "page"), hex(factoryColors(dark = true).page.toArgb()))
    }

    // The launcher icon background is drawn from XML, so it must stay the in-app accent.
    @Test
    fun launcherAccentMatchesAccentToken() {
        assertEquals(hex(factoryColors(dark = false).accentFill.toArgb()), xmlColor("values", "accent"))
    }
}
