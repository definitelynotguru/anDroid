package dev.parthd.android.ui.theme

import androidx.compose.ui.graphics.toArgb
import org.junit.Assert.assertEquals
import org.junit.Test

class AppearancePresetsTest {
    private fun hex(color: androidx.compose.ui.graphics.Color) = "#%06x".format(color.toArgb() and 0xFFFFFF)

    private fun preset(label: String) = AppearancePresets.single { it.label == label }

    @Test
    fun desktopShipsTwentyOnePresetsInItsOrder() {
        assertEquals(21, AppearancePresets.size)
        assertEquals(
            listOf(
                "Factory", "Midnight", "Studio", "Obsidian", "OLED", "Paper", "GitHub", "Atom One", "Catppuccin", "Dracula", "Tokyo Night",
                "Ayu", "Gruvbox", "Nord", "Solarized", "Eleezzá", "Blush", "Lavender", "Matcha", "Sorbet", "Synthwave '84",
            ),
            AppearancePresets.map { it.label },
        )
    }

    // From the docs/UI-REFERENCE.md 1.8 preset table.
    @Test
    fun threePresetColorsMatchTheUiReference() {
        assertEquals("#282a36", hex(presetColors(preset("Dracula"), dark = true).page))
        assertEquals("#8839ef", hex(presetColors(preset("Catppuccin"), dark = false).accentFill))
        assertEquals("#eceff4", hex(presetColors(preset("Nord"), dark = true).textPrimary))
    }

    // Desktop rounds each mix amount to one decimal (`nyt(amount, 1)` in `Ige`) before `color-mix`.
    @Test
    fun mixAmountsAreRoundedToOneDecimalAsDesktopDoes() {
        fun token(label: String, dark: Boolean, pick: (FactoryColors) -> androidx.compose.ui.graphics.Color) = hex(pick(presetColors(preset(label), dark)))
        assertEquals(
            listOf("#f3f3f4", "#1e202b", "#f5f0de", "#fcf7f1", "#f1eff9", "#ecefe7", "#fbf4ee", "#f8f1eb", "#f5eee8", "#eceef2"),
            listOf(
                token("Atom One", dark = false) { it.surfaceRaised },
                token("Tokyo Night", dark = true) { it.surface },
                token("Solarized", dark = false) { it.codeBackground },
                token("Eleezzá", dark = false) { it.surface },
                token("Lavender", dark = false) { it.surfaceRaised },
                token("Matcha", dark = false) { it.codeBackground },
                token("Sorbet", dark = false) { it.surface },
                token("Sorbet", dark = false) { it.surfaceRaised },
                token("Sorbet", dark = false) { it.codeBackground },
                token("Catppuccin", dark = false) { it.surface },
            ),
        )
    }

    @Test
    fun defaultsAllowTheirModeAndMidnightIsTheRawV2Tokens() {
        assertEquals(FACTORY, Appearance().light)
        assertEquals(MIDNIGHT, Appearance().dark)
        assertEquals(true, Appearance().preset(dark = false).allows(dark = false))
        assertEquals(true, Appearance().preset(dark = true).allows(dark = true))
        assertEquals(LightFactoryColors, presetColors(preset("Midnight"), dark = false))
        assertEquals(DarkFactoryColors, presetColors(preset("Midnight"), dark = true))
    }

    @Test
    fun modeLimitsMatchDesktop() {
        assertEquals(
            listOf("Midnight", "Obsidian", "OLED", "Dracula", "Tokyo Night", "Synthwave '84"),
            AppearancePresets.filter { !it.allows(dark = false) }.map { it.label },
        )
        assertEquals(listOf("Paper", "Ayu", "Gruvbox", "Sorbet"), AppearancePresets.filter { !it.allows(dark = true) }.map { it.label })
    }

    // Expected values come from desktop 0.195.0's own functions (NKr, UKr, GKr, BKr) run in Node on the same inputs.
    @Test
    fun draculaDarkDerivesEveryTokenAsDesktopDoes() {
        val c = presetColors(preset("Dracula"), dark = true)
        assertEquals(
            mapOf(
                "page" to "#282a36", "surface" to "#2e303b", "surfaceRaised" to "#31333f", "hover" to "#363843", "selected" to "#464852",
                "borderOuter" to "#3a3c47", "borderInner" to "#4b4d57", "borderStrong" to "#72737a",
                "textPrimary" to "#f8f8f2", "textSecondary" to "#cacac9", "textTertiary" to "#939498", "codeBackground" to "#363843",
                "accentFill" to "#bd93f9", "accentHover" to "#9875c9", "accentActive" to "#74599a", "accentText" to "#ceb2f9",
                "accentDim" to "#3b384e", "onAccent" to "#000000",
                "userBubble" to "#343746", "userBubbleBorder" to "#343746", "userBubbleText" to "#f8f8f2",
            ),
            tokens(c),
        )
        assertEquals(true, c.isDark)
    }

    @Test
    fun catppuccinLightDerivesEveryTokenAsDesktopDoes() {
        val c = presetColors(preset("Catppuccin"), dark = false)
        assertEquals(
            mapOf(
                "page" to "#eff1f5", "surface" to "#eceef2", "surfaceRaised" to "#e9ebf0", "hover" to "#e3e6eb", "selected" to "#d8dae2",
                "borderOuter" to "#e3e6eb", "borderInner" to "#acaebc", "borderStrong" to "#9295a6",
                "textPrimary" to "#4c4f69", "textSecondary" to "#676a81", "textTertiary" to "#9194a6", "codeBackground" to "#e7e9ee",
                "accentFill" to "#8839ef", "accentHover" to "#6c2cc0", "accentActive" to "#521f94", "accentText" to "#7547c6",
                "accentDim" to "#e6e4f6", "onAccent" to "#ffffff",
                "userBubble" to "#dce0e8", "userBubbleBorder" to "#dce0e8", "userBubbleText" to "#4c4f69",
            ),
            tokens(c),
        )
    }

    // Factory keeps Midnight's accent, so desktop leaves the accent tokens raw and derives only the neutrals.
    @Test
    fun factoryDarkKeepsTheRawAccent() {
        val c = presetColors(preset("Factory"), dark = true)
        assertEquals(listOf("#121212", "#171717", "#afafaf", "#ff5a00", "#ffa675", "#000000"), listOf(c.page, c.surface, c.textSecondary, c.accentFill, c.accentText, c.onAccent).map(::hex))
    }

    @Test
    fun pickingFollowsDesktopsModeRule() {
        val start = Appearance()
        assertEquals(Appearance(light = FACTORY, dark = "dracula"), start.pick("dracula", dark = true))
        assertEquals(Appearance(light = "nord", dark = "nord"), start.pick("nord", dark = true))
        assertEquals(Appearance(light = "paper", dark = MIDNIGHT), start.pick("paper", dark = false))
        assertEquals(Appearance(light = "nord", dark = "dracula"), start.pick("nord", dark = true).pick("dracula", dark = true))
    }

    @Test
    fun aModeListsOnlyThePresetsItAllows() {
        val light = Appearance().choices(dark = false).map { it.label }
        assertEquals(true, "Factory" in light)
        assertEquals(false, "Midnight" in light)
        assertEquals(false, "Dracula" in light)
        assertEquals(true, "Paper" in light)
        assertEquals(15, light.size)
        val storedDarkOnlyInLight = Appearance(light = MIDNIGHT).choices(dark = false).map { it.label }
        assertEquals(false, "Midnight" in storedDarkOnlyInLight)
        assertEquals(15, storedDarkOnlyInLight.size)
        val dark = Appearance(dark = "dracula").choices(dark = true).map { it.label }
        assertEquals(false, "Paper" in dark)
        assertEquals(17, dark.size)
    }

    @Test
    fun anUnknownOrDisallowedIdFallsBackToTheModesCanonicalDefault() {
        val darkPreset = Appearance(dark = "gone").preset(dark = true)
        assertEquals("Midnight", darkPreset.label)
        assertEquals(true, darkPreset.allows(dark = true))
        val lightPreset = Appearance(light = "gone").preset(dark = false)
        assertEquals("Factory", lightPreset.label)
        assertEquals(true, lightPreset.allows(dark = false))
        val disallowedLight = Appearance(light = MIDNIGHT).preset(dark = false)
        assertEquals("Factory", disallowedLight.label)
        assertEquals(true, disallowedLight.allows(dark = false))
        val disallowedDark = Appearance(dark = "paper").preset(dark = true)
        assertEquals("Midnight", disallowedDark.label)
        assertEquals(true, disallowedDark.allows(dark = true))
    }

    @Test
    fun anUnknownLightIdListsOnlyAllowedLightPresets() {
        val light = Appearance(light = "gone").choices(dark = false).map { it.label }
        assertEquals(true, "Factory" in light)
        assertEquals(false, "Midnight" in light)
        assertEquals(15, light.size)
    }

    private fun tokens(c: FactoryColors) = mapOf(
        "page" to c.page, "surface" to c.surface, "surfaceRaised" to c.surfaceRaised, "hover" to c.hover, "selected" to c.selected,
        "borderOuter" to c.borderOuter, "borderInner" to c.borderInner, "borderStrong" to c.borderStrong,
        "textPrimary" to c.textPrimary, "textSecondary" to c.textSecondary, "textTertiary" to c.textTertiary, "codeBackground" to c.codeBackground,
        "accentFill" to c.accentFill, "accentHover" to c.accentHover, "accentActive" to c.accentActive, "accentText" to c.accentText,
        "accentDim" to c.accentDim, "onAccent" to c.onAccent,
        "userBubble" to c.userBubble, "userBubbleBorder" to c.userBubbleBorder, "userBubbleText" to c.userBubbleText,
    ).mapValues { hex(it.value) }
}
