package dev.parthd.android.ui.theme

import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.Color

/** A preset's five values for one mode, as desktop's appearance settings hold them. */
@Immutable
data class Palette(val accent: Color, val background: Color, val foreground: Color, val bubble: Color, val contrast: Int)

enum class ModeLimit { Both, DarkOnly, LightOnly }

@Immutable
data class AppearancePreset(val id: String, val label: String, val light: Palette, val dark: Palette, val limit: ModeLimit = ModeLimit.Both) {
    fun palette(dark: Boolean): Palette = if (dark) this.dark else light

    fun allows(dark: Boolean): Boolean = limit != if (dark) ModeLimit.LightOnly else ModeLimit.DarkOnly
}

const val MIDNIGHT = "midnight"

private const val LOW_CONTRAST = 50
private const val HIGH_CONTRAST = 75

/** Midnight's values are the raw v2 tokens, and presets for one mode only fall back to them in the other. */
internal val MidnightLight = Palette(Color(0xFFFF5A00), Color(0xFFFFFFFF), Color(0xFF1D1A18), Color(0xFFE4E2E1), LOW_CONTRAST)
internal val MidnightDark = Palette(Color(0xFFFF5A00), Color(0xFF060505), Color(0xFFFDFCFB), Color(0xFF282523), LOW_CONTRAST)

private fun palette(accent: Long, background: Long, foreground: Long, bubble: Long, contrast: Int = HIGH_CONTRAST) =
    Palette(Color(accent), Color(background), Color(foreground), Color(bubble), contrast)

/** Desktop 0.195.0's presets, in its order. */
val AppearancePresets: List<AppearancePreset> = listOf(
    AppearancePreset(
        "factory", "Factory",
        palette(0xFFFF5A00, 0xFFFFFFFF, 0xFF181818, 0xFFECECEC, LOW_CONTRAST),
        palette(0xFFFF5A00, 0xFF121212, 0xFFFFFFFF, 0xFF212121, LOW_CONTRAST),
    ),
    AppearancePreset(MIDNIGHT, "Midnight", MidnightLight, MidnightDark, ModeLimit.DarkOnly),
    AppearancePreset(
        "studio", "Studio",
        palette(0xFF007AFF, 0xFFFFFFFF, 0xFF1D1D1F, 0xFFF2F2F7, LOW_CONTRAST),
        palette(0xFF0A84FF, 0xFF1C1C1E, 0xFFF5F5F7, 0xFF2C2C2E, LOW_CONTRAST),
    ),
    AppearancePreset("obsidian", "Obsidian", MidnightLight, palette(0xFFA3A3A3, 0xFF0B0B0B, 0xFFD4D4D4, 0xFF171717, LOW_CONTRAST), ModeLimit.DarkOnly),
    AppearancePreset("oled", "OLED", MidnightLight, palette(0xFFFFFFFF, 0xFF000000, 0xFFF2F2F2, 0xFF141414, LOW_CONTRAST), ModeLimit.DarkOnly),
    AppearancePreset("paper", "Paper", palette(0xFF1F1F1F, 0xFFFBFAF7, 0xFF2B2A27, 0xFFEFEDE7, LOW_CONTRAST), MidnightDark, ModeLimit.LightOnly),
    AppearancePreset(
        "github", "GitHub",
        palette(0xFF0969DA, 0xFFFFFFFF, 0xFF1F2328, 0xFFEAEEF2, LOW_CONTRAST),
        palette(0xFF1F6FEB, 0xFF0D1117, 0xFFE6EDF3, 0xFF21262D, LOW_CONTRAST),
    ),
    AppearancePreset("atom-one", "Atom One", palette(0xFF4078F2, 0xFFFAFAFA, 0xFF383A42, 0xFFE5E5E6), palette(0xFF61AFEF, 0xFF282C34, 0xFFABB2BF, 0xFF333842)),
    AppearancePreset("catppuccin", "Catppuccin", palette(0xFF8839EF, 0xFFEFF1F5, 0xFF4C4F69, 0xFFDCE0E8), palette(0xFFCBA6F7, 0xFF1E1E2E, 0xFFCDD6F4, 0xFF313244)),
    AppearancePreset("dracula", "Dracula", MidnightLight, palette(0xFFBD93F9, 0xFF282A36, 0xFFF8F8F2, 0xFF343746), ModeLimit.DarkOnly),
    AppearancePreset("tokyo-night", "Tokyo Night", MidnightLight, palette(0xFF7AA2F7, 0xFF1A1B26, 0xFFC0CAF5, 0xFF292E42), ModeLimit.DarkOnly),
    AppearancePreset("ayu", "Ayu", palette(0xFFFA8D3E, 0xFFFCFCFC, 0xFF5C6166, 0xFFE7E9EA), MidnightDark, ModeLimit.LightOnly),
    AppearancePreset("gruvbox", "Gruvbox", palette(0xFFAF3A03, 0xFFFBF1C7, 0xFF3C3836, 0xFFEBDBB2), MidnightDark, ModeLimit.LightOnly),
    AppearancePreset("nord", "Nord", palette(0xFF5E81AC, 0xFFECEFF4, 0xFF2E3440, 0xFFD8DEE9), palette(0xFF88C0D0, 0xFF2E3440, 0xFFECEFF4, 0xFF3B4252)),
    AppearancePreset("solarized", "Solarized", palette(0xFF268BD2, 0xFFFDF6E3, 0xFF586E75, 0xFFF2EBD6), palette(0xFF268BD2, 0xFF002B36, 0xFF93A1A1, 0xFF073642)),
    AppearancePreset("eleezza", "Eleezzá", palette(0xFFD7827E, 0xFFFFFAF3, 0xFF575279, 0xFFF0E5E5), palette(0xFFEBBCBA, 0xFF191724, 0xFFE0DEF4, 0xFF26233A)),
    AppearancePreset("blush", "Blush", palette(0xFFE0567F, 0xFFFFF7F9, 0xFF3D2A33, 0xFFFBE4EA), palette(0xFFFF8FB1, 0xFF1F1519, 0xFFF5E6EB, 0xFF33242A)),
    AppearancePreset("lavender", "Lavender", palette(0xFF7C5CFF, 0xFFF8F6FF, 0xFF2E2A45, 0xFFEBE5FF), palette(0xFFA996FF, 0xFF17152A, 0xFFE8E4FF, 0xFF26223F)),
    AppearancePreset("matcha", "Matcha", palette(0xFF6B8F4E, 0xFFF6F8F1, 0xFF2F3A2A, 0xFFE3EAD6), palette(0xFF9CC27A, 0xFF161A14, 0xFFE2E8D8, 0xFF242B20)),
    AppearancePreset("sorbet", "Sorbet", palette(0xFFFF7A59, 0xFFFFF8F2, 0xFF3A2C24, 0xFFFFE8D9), MidnightDark, ModeLimit.LightOnly),
    AppearancePreset("synthwave-84", "Synthwave '84", MidnightLight, palette(0xFFFF7EDB, 0xFF262335, 0xFFFFFFFF, 0xFF34294F), ModeLimit.DarkOnly),
)

private val Midnight = AppearancePresets.single { it.id == MIDNIGHT }

fun presetById(id: String): AppearancePreset = AppearancePresets.firstOrNull { it.id == id } ?: Midnight

/** The preset id for each system mode. Desktop keeps one per mode, and the theme follows the system between them. */
@Immutable
data class Appearance(val light: String = MIDNIGHT, val dark: String = MIDNIGHT) {
    fun preset(dark: Boolean): AppearancePreset = presetById(if (dark) this.dark else light)

    /** Desktop's rule: a pick sets the mode on screen, and the other mode only when that mode allows the preset. */
    fun pick(id: String, dark: Boolean): Appearance {
        val other = presetById(id).allows(!dark)
        return if (dark) Appearance(light = if (other) id else light, dark = id) else Appearance(light = id, dark = if (other) id else this.dark)
    }

    /** The presets a mode offers, as desktop lists them: those it allows, plus the one in use. */
    fun choices(dark: Boolean): List<AppearancePreset> {
        val current = if (dark) this.dark else light
        return AppearancePresets.filter { it.id == current || it.allows(dark) }
    }
}
