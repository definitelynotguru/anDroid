package dev.parthd.android.chat.markdown

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.InlineTextContent
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.Placeholder
import androidx.compose.ui.text.PlaceholderVerticalAlign
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import dev.parthd.android.ui.theme.FactoryTheme
import dev.parthd.android.ui.theme.GeistMono
import ru.noties.jlatexmath.JLatexMathDrawable

/** KaTeX sets math at 1.21em of the surrounding text. */
private const val KATEX_SCALE = 1.21f

/** Null when [tex] does not parse; the caller shows the source instead, as KaTeX does with throwOnError off. */
private fun mathDrawable(tex: String, sizePx: Float, color: Color): JLatexMathDrawable? = runCatching {
    JLatexMathDrawable.builder(tex).textSize(sizePx).color(color.toArgb()).align(JLatexMathDrawable.ALIGN_LEFT).build()
}.getOrNull()?.takeIf { it.intrinsicWidth > 0 && it.intrinsicHeight > 0 }

@Composable
private fun MathCanvas(drawable: JLatexMathDrawable, density: Density) {
    val width = with(density) { drawable.intrinsicWidth.toDp() }
    val height = with(density) { drawable.intrinsicHeight.toDp() }
    Canvas(Modifier.size(width, height)) {
        drawable.setBounds(0, 0, drawable.intrinsicWidth, drawable.intrinsicHeight)
        drawIntoCanvas { drawable.draw(it.nativeCanvas) }
    }
}

/** `$$ … $$`, centered and scrolling sideways when wider than the column. */
@Composable
fun MathBlock(tex: String, style: TextStyle) {
    val density = LocalDensity.current
    val color = style.color
    val sizePx = with(density) { style.fontSize.toPx() } * KATEX_SCALE
    val drawable = remember(tex, sizePx, color) { mathDrawable(tex, sizePx, color) }
    if (drawable == null) {
        BasicText(tex, style = style.copy(fontFamily = GeistMono, color = FactoryTheme.colors.errorText))
        return
    }
    BoxWithConstraints(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
        val maxWidth = maxWidth
        Box(Modifier.horizontalScroll(rememberScrollState())) {
            Box(Modifier.widthIn(min = maxWidth), contentAlignment = Alignment.Center) { MathCanvas(drawable, density) }
        }
    }
}

/** Inline content for each `$tex$` in a paragraph, sized to the rendered formula. */
@Composable
fun inlineMath(math: List<String>, style: TextStyle): Map<String, InlineTextContent> {
    if (math.isEmpty()) return emptyMap()
    val density = LocalDensity.current
    val color = style.color
    val errorColor = FactoryTheme.colors.errorText
    val sizePx = with(density) { style.fontSize.toPx() } * KATEX_SCALE
    return remember(math, sizePx, color, density) {
        math.mapIndexed { index, tex ->
            val drawable = mathDrawable(tex, sizePx, color)
            val content = if (drawable == null) {
                val width = with(density) { (tex.length * style.fontSize.toPx() * 0.6f).toSp() }
                InlineTextContent(Placeholder(width, style.fontSize, PlaceholderVerticalAlign.TextCenter)) {
                    BasicText(tex, style = style.copy(fontFamily = GeistMono, color = errorColor), maxLines = 1)
                }
            } else {
                val placeholder = with(density) {
                    Placeholder(drawable.intrinsicWidth.toSp(), drawable.intrinsicHeight.toSp(), PlaceholderVerticalAlign.TextCenter)
                }
                InlineTextContent(placeholder) { MathCanvas(drawable, density) }
            }
            MATH_ID + index to content
        }.toMap()
    }
}
