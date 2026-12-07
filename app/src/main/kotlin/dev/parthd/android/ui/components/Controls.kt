package dev.parthd.android.ui.components

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import dev.parthd.android.ui.theme.FactoryTheme
import kotlinx.coroutines.delay

enum class ButtonStyle { Primary, Secondary, Text }

/** Desktop's 100ms ease-out for hover, press, and color changes. */
private val colorChange = tween<Color>(durationMillis = 100)

/** 40dp visible, 48dp to the touch. */
@Composable
fun FactoryButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    style: ButtonStyle = ButtonStyle.Primary,
    enabled: Boolean = true,
) {
    val colors = FactoryTheme.colors
    val shape = FactoryTheme.shapes.control
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val fill by animateColorAsState(
        targetValue = when (style) {
            ButtonStyle.Primary -> if (pressed) colors.accentActive else colors.accentFill
            ButtonStyle.Secondary -> if (pressed) colors.selected else colors.surfaceRaised
            ButtonStyle.Text -> if (pressed) colors.hover else Color.Transparent
        },
        animationSpec = colorChange,
        label = "button fill",
    )
    val textColor = when (style) {
        ButtonStyle.Primary -> colors.onAccent
        ButtonStyle.Secondary -> colors.textPrimary
        ButtonStyle.Text -> colors.textSecondary
    }
    Box(
        modifier = modifier
            .heightIn(min = 48.dp)
            .clickable(interactionSource = interaction, indication = null, enabled = enabled, role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier = Modifier
                .heightIn(min = 40.dp)
                .alpha(if (enabled) 1f else 0.4f)
                .background(fill, shape)
                .then(if (style == ButtonStyle.Secondary) Modifier.border(1.dp, colors.borderInner, shape) else Modifier)
                .padding(horizontal = 16.dp),
            contentAlignment = Alignment.Center,
        ) {
            BasicText(
                text = text,
                style = FactoryTheme.type.ui.copy(color = textColor, textAlign = TextAlign.Center),
            )
        }
    }
}

/** An 11sp mono uppercase label, as desktop marks sections. */
@Composable
fun SectionLabel(text: String, modifier: Modifier = Modifier) {
    BasicText(
        text = text.uppercase(),
        modifier = modifier,
        style = FactoryTheme.type.label.copy(color = FactoryTheme.colors.textTertiary),
    )
}

@Composable
fun StatusDot(color: Color, modifier: Modifier = Modifier) {
    val animated by animateColorAsState(color, colorChange, label = "status dot")
    Box(modifier.size(8.dp).background(animated, CircleShape))
}

/** False while a full-screen surface covers this subtree, so loops and infinite animations pause. */
val LocalAnimate = compositionLocalOf { true }

private const val BRAILLE = "⠋⠙⠹⠸⠼⠴⠦⠧⠇⠏"

/** Desktop's Braille spinner, 80ms per frame. */
@Composable
fun Spinner(modifier: Modifier = Modifier, style: TextStyle = FactoryTheme.type.mono.copy(color = FactoryTheme.colors.textTertiary)) {
    val animate = LocalAnimate.current
    // Animation frame index, not entity state.
    @Suppress("UnkeyedEntityState")
    var frame by remember { mutableIntStateOf(0) }
    if (animate) {
        LaunchedEffect(Unit) {
            while (true) {
                delay(80)
                frame = (frame + 1) % BRAILLE.length
            }
        }
    }
    BasicText(BRAILLE[frame].toString(), modifier, style)
}

@Composable
fun SwitchRow(label: String, help: String, checked: Boolean, enabled: Boolean = true, onChange: (Boolean) -> Unit) {
    val colors = FactoryTheme.colors
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .toggleable(value = checked, enabled = enabled, role = Role.Switch, onValueChange = onChange),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            BasicText(label, style = FactoryTheme.type.ui.copy(color = colors.textPrimary))
            BasicText(help, style = FactoryTheme.type.caption.copy(color = colors.textSecondary))
        }
        Spacer(Modifier.width(12.dp))
        // Off draws its outline and thumb in secondary text, since a page-colored thumb on a border-toned track vanished on dark presets.
        val track = RoundedCornerShape(10.dp)
        Box(
            Modifier
                .size(width = 36.dp, height = 20.dp)
                .then(if (checked) Modifier.background(colors.accentFill, track) else Modifier.border(1.dp, colors.textSecondary, track)),
            contentAlignment = Alignment.CenterStart,
        ) {
            Box(Modifier.offset(x = if (checked) 18.dp else 4.dp).size(if (checked) 16.dp else 12.dp).background(if (checked) colors.page else colors.textSecondary, CircleShape))
        }
    }
}
