package dev.parthd.android.ui.theme

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.toArgb
import kotlin.math.abs
import kotlin.math.cbrt
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * The full token set for [preset] in one mode, derived from its five values as desktop 0.195.0
 * does (`zoe`, `zKr`, `GKr`, `HKr`). Desktop only overrides what differs from Midnight, so Midnight
 * keeps the raw v2 tokens, and success, warning, error, and link colors never change.
 */
fun presetColors(preset: AppearancePreset, dark: Boolean): FactoryColors {
    val raw = factoryColors(dark)
    val midnight = if (dark) MidnightDark else MidnightLight
    val p = preset.palette(dark)
    var c = raw
    if (p.background != midnight.background || p.foreground != midnight.foreground || p.contrast != midnight.contrast) {
        fun neutral(light: Double, darkMix: Double, text: Boolean) =
            mix(scaled(p.contrast, if (dark) darkMix else light, text), base = p.background, color = p.foreground)
        c = c.copy(
            page = neutral(0.0, 0.0, text = false),
            surface = neutral(1.5, 2.5, text = false),
            surfaceRaised = neutral(2.5, 4.0, text = false),
            hover = neutral(5.0, 6.0, text = false),
            selected = neutral(10.0, 13.0, text = false),
            borderOuter = neutral(5.0, 8.0, text = false),
            borderInner = neutral(30.0, 15.0, text = false),
            borderStrong = neutral(42.0, 30.0, text = false),
            textPrimary = neutral(100.0, 100.0, text = true),
            textSecondary = neutral(72.0, 70.0, text = true),
            textTertiary = neutral(45.0, 45.0, text = true),
            codeBackground = neutral(3.5, 6.0, text = false),
        )
    }
    if (p.accent != midnight.accent) {
        c = c.copy(
            accentFill = p.accent,
            accentHover = mix(85.0, base = Color.Black, color = p.accent),
            accentActive = mix(70.0, base = Color.Black, color = p.accent),
            accentText = accentText(p),
            accentDim = mix(if (dark) 14.0 else 8.0, base = p.background, color = p.accent),
            onAccent = blackOrWhite(p.accent),
        )
    }
    return if (p.bubble == midnight.bubble) {
        c.copy(userBubble = c.selected, userBubbleBorder = bubbleBorder(c.selected, c.textPrimary), userBubbleText = c.textPrimary)
    } else {
        c.copy(userBubble = p.bubble, userBubbleBorder = p.bubble, userBubbleText = if (contrastRatio(p.bubble, p.foreground) >= MIN_CONTRAST) p.foreground else blackOrWhite(p.bubble))
    }
}

internal fun bubbleBorder(bubble: Color, text: Color) = lerp(bubble, text, 0.08f)

private const val MIN_CONTRAST = 4.5
private const val ACCENT_TEXT_MIX = 70.0

/** Desktop's contrast scaling (`UKr`): fills move toward the background below 50 and away above it, text by up to 20 points. */
private fun scaled(contrast: Int, amount: Double, text: Boolean): Double {
    val o = contrast / 50.0
    return if (!text) (amount * (0.4 + 0.6 * o)).coerceIn(0.0, 100.0)
    else if (amount <= 0 || amount >= 100) amount
    else (amount + (o - 1) * 20).coerceIn(0.0, 100.0)
}

/** CSS `color-mix(in oklab, color amount%, base)`, with desktop's own oklab math (`BKr`). */
private fun mix(amount: Double, base: Color, color: Color): Color {
    // Desktop's `nyt(amount, 1)` uses JavaScript's Math.round, which rounds halves up.
    val percent = floor(amount * 10 + 0.5) / 10
    if (percent <= 0) return base
    if (percent >= 100) return color
    val t = percent / 100
    val a = oklab(color)
    val b = oklab(base)
    return fromOklab(DoubleArray(3) { a[it] * t + b[it] * (1 - t) })
}

private fun channels(color: Color): IntArray {
    val argb = color.toArgb()
    return intArrayOf((argb shr 16) and 0xFF, (argb shr 8) and 0xFF, argb and 0xFF)
}

private fun rgb(r: Int, g: Int, b: Int) = Color(0xFF000000.toInt() or (r shl 16) or (g shl 8) or b)

private fun toLinear(c: Int): Double {
    val e = c / 255.0
    return if (e <= 0.04045) e / 12.92 else ((e + 0.055) / 1.055).pow(2.4)
}

private fun fromLinear(c: Double): Double = (if (c <= 0.0031308) c * 12.92 else 1.055 * c.pow(1 / 2.4) - 0.055) * 255

private fun oklab(color: Color): DoubleArray {
    val (r, g, b) = channels(color).map(::toLinear)
    val l = cbrt(0.4122214708 * r + 0.5363325363 * g + 0.0514459929 * b)
    val m = cbrt(0.2119034982 * r + 0.6806995451 * g + 0.1073969566 * b)
    val s = cbrt(0.0883024619 * r + 0.2817188376 * g + 0.6299787005 * b)
    return doubleArrayOf(
        0.2104542553 * l + 0.793617785 * m - 0.0040720468 * s,
        1.9779984951 * l - 2.428592205 * m + 0.4505937099 * s,
        0.0259040371 * l + 0.7827717662 * m - 0.808675766 * s,
    )
}

private fun fromOklab(lab: DoubleArray): Color {
    val (l0, a, b) = lab.toList()
    val l = (l0 + 0.3963377774 * a + 0.2158037573 * b).pow(3)
    val m = (l0 - 0.1055613458 * a - 0.0638541728 * b).pow(3)
    val s = (l0 - 0.0894841775 * a - 1.291485548 * b).pow(3)
    fun channel(v: Double) = fromLinear(v).coerceIn(0.0, 255.0).roundToInt()
    return rgb(
        channel(4.0767416621 * l - 3.3077115913 * m + 0.2309699292 * s),
        channel(-1.2684380046 * l + 2.6097574011 * m - 0.3413193965 * s),
        channel(-0.0041960863 * l - 0.7034186147 * m + 1.707614701 * s),
    )
}

/** WCAG relative luminance, as desktop's `ayt`. */
private fun luminance(color: Color): Double {
    val (r, g, b) = channels(color).map {
        val s = it / 255.0
        if (s <= 0.03928) s / 12.92 else ((s + 0.055) / 1.055).pow(2.4)
    }
    return 0.2126 * r + 0.7152 * g + 0.0722 * b
}

private fun contrastRatio(a: Color, b: Color): Double {
    val la = luminance(a)
    val lb = luminance(b)
    return (max(la, lb) + 0.05) / (min(la, lb) + 0.05)
}

/** Desktop's APCA-style lightness contrast (`eln`), used to pick black or white text. */
private fun lightnessContrast(background: Color, text: Color): Double {
    fun y(color: Color): Double {
        val (r, g, b) = channels(color).map { (it / 255.0).pow(2.4) }
        val v = 0.2126729 * r + 0.7151522 * g + 0.072175 * b
        return if (v > 0.022) v else v + (0.022 - v).pow(1.414)
    }
    val bg = y(background)
    val fg = y(text)
    if (abs(bg - fg) < 0.0005) return 0.0
    val o = if (bg > fg) (bg.pow(0.56) - fg.pow(0.57)) * 1.14 else (fg.pow(0.62) - bg.pow(0.65)) * 1.14
    return if (o < 0.1) 0.0 else (o - 0.027) * 100
}

private fun blackOrWhite(background: Color): Color =
    if (lightnessContrast(background, Color.Black) > lightnessContrast(background, Color.White)) Color.Black else Color.White

/** Desktop's accent text (`$Kr`): the accent mixed 70% into the foreground, or the nearest accent shade that reads at 4.5:1. */
private fun accentText(p: Palette): Color {
    val mixed = mix(ACCENT_TEXT_MIX, base = p.foreground, color = p.accent)
    return if (contrastRatio(mixed, p.background) >= MIN_CONTRAST) mixed else readableAccent(p.accent, p.background)
}

private fun readableAccent(accent: Color, background: Color): Color {
    val (hue, saturation, value) = hsv(accent)
    if (luminance(background) >= 0.18) {
        var v = value
        while (v >= 0) {
            val shade = fromHsv(hue, saturation, v)
            if (contrastRatio(shade, background) >= MIN_CONTRAST) return shade
            v -= 5
        }
        return Color.Black
    }
    var v = value
    while (v <= 100) {
        val shade = fromHsv(hue, saturation, v)
        if (contrastRatio(shade, background) >= MIN_CONTRAST) return shade
        v += 5
    }
    var s = saturation
    while (s >= 0) {
        val shade = fromHsv(hue, s, 100.0)
        if (contrastRatio(shade, background) >= MIN_CONTRAST) return shade
        s -= 5
    }
    return Color.White
}

private fun hsv(color: Color): Triple<Double, Double, Double> {
    val (r, g, b) = channels(color).map { it / 255.0 }
    val high = maxOf(r, g, b)
    val range = high - minOf(r, g, b)
    var h = 0.0
    if (range > 0) h = when (high) {
        r -> (g - b) / range % 6
        g -> (b - r) / range + 2
        else -> (r - g) / range + 4
    }
    return Triple((h * 60 + 360) % 360, if (high == 0.0) 0.0 else range / high * 100, high * 100)
}

private fun fromHsv(hue: Double, saturation: Double, value: Double): Color {
    val s = saturation.coerceIn(0.0, 100.0) / 100
    val v = value.coerceIn(0.0, 100.0) / 100
    val sector = (hue % 360 + 360) % 360 / 60
    fun channel(n: Int): Int {
        val k = (n + sector) % 6
        return ((v - v * s * max(0.0, minOf(k, 4 - k, 1.0))) * 255).roundToInt()
    }
    return rgb(channel(5), channel(3), channel(1))
}
