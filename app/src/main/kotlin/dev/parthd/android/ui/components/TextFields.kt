package dev.parthd.android.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.BasicSecureTextField
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.KeyboardActionHandler
import androidx.compose.foundation.text.input.TextFieldDecorator
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.TextObfuscationMode
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import dev.parthd.android.ui.theme.FactoryTheme

/**
 * A single-line field in the desktop style: surface fill, 1dp inner border, 2dp radius. [secure]
 * hides the text but still accepts a paste.
 */
@Composable
fun FactoryTextField(
    state: TextFieldState,
    placeholder: String,
    modifier: Modifier = Modifier,
    secure: Boolean = false,
    keyboardType: KeyboardType = KeyboardType.Text,
    onDone: () -> Unit = {},
) {
    val colors = FactoryTheme.colors
    val shape = FactoryTheme.shapes.control
    val textStyle = FactoryTheme.type.mono.copy(color = colors.textPrimary)
    val decorator = TextFieldDecorator { inner ->
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 40.dp)
                .background(colors.surface, shape)
                .border(1.dp, colors.borderInner, shape)
                .padding(horizontal = 10.dp),
            contentAlignment = Alignment.CenterStart,
        ) {
            if (state.text.isEmpty()) {
                BasicText(placeholder, style = textStyle.copy(color = colors.textTertiary))
            }
            inner()
        }
    }
    val keyboard = KeyboardOptions(
        keyboardType = if (secure) KeyboardType.Password else keyboardType,
        imeAction = ImeAction.Done,
        autoCorrectEnabled = false,
    )
    val action = KeyboardActionHandler { onDone() }
    val cursor = SolidColor(colors.accentFill)
    if (secure) {
        BasicSecureTextField(
            state = state,
            modifier = modifier.fillMaxWidth(),
            textStyle = textStyle,
            keyboardOptions = keyboard,
            onKeyboardAction = action,
            cursorBrush = cursor,
            decorator = decorator,
            textObfuscationMode = TextObfuscationMode.Hidden,
        )
    } else {
        BasicTextField(
            state = state,
            modifier = modifier.fillMaxWidth(),
            textStyle = textStyle,
            keyboardOptions = keyboard,
            onKeyboardAction = action,
            lineLimits = TextFieldLineLimits.SingleLine,
            cursorBrush = cursor,
            decorator = decorator,
        )
    }
}
