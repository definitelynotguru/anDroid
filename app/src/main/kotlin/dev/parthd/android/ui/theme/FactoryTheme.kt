package dev.parthd.android.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.unit.dp

@Immutable
data class FactoryShapes(
    val control: RoundedCornerShape = RoundedCornerShape(2.dp),
    val surface: RoundedCornerShape = RoundedCornerShape(4.dp),
    val card: RoundedCornerShape = RoundedCornerShape(8.dp),
    val sheet: RoundedCornerShape = RoundedCornerShape(topStart = 12.dp, topEnd = 12.dp),
)

private val LocalFactoryColors = staticCompositionLocalOf { DarkFactoryColors }
private val LocalFactoryType = staticCompositionLocalOf { DefaultFactoryType }
private val LocalFactoryShapes = staticCompositionLocalOf { FactoryShapes() }

object FactoryTheme {
    val colors: FactoryColors
        @Composable @ReadOnlyComposable get() = LocalFactoryColors.current
    val type: FactoryType
        @Composable @ReadOnlyComposable get() = LocalFactoryType.current
    val shapes: FactoryShapes
        @Composable @ReadOnlyComposable get() = LocalFactoryShapes.current
}

fun factoryColors(dark: Boolean): FactoryColors = if (dark) DarkFactoryColors else LightFactoryColors

@Composable
fun FactoryTheme(dark: Boolean = isSystemInDarkTheme(), appearance: Appearance = Appearance(), content: @Composable () -> Unit) {
    val preset = appearance.preset(dark)
    val colors = remember(preset, dark) { presetColors(preset, dark) }
    CompositionLocalProvider(
        LocalFactoryColors provides colors,
        LocalFactoryType provides DefaultFactoryType,
        LocalFactoryShapes provides FactoryShapes(),
        content = content,
    )
}
