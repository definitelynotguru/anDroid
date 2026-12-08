package androidx.compose.foundation.text.input

import androidx.compose.runtime.Composable

class TextFieldState(initialText: String = "")

fun interface TextFieldDecorator {
    @Composable
    fun Decoration(innerTextField: @Composable () -> Unit)
}

@JvmInline
value class TextObfuscationMode(val value: Int) {
    companion object {
        val Hidden = TextObfuscationMode(2)
    }
}

@Composable
fun rememberTextFieldState(initialText: String = ""): TextFieldState = TextFieldState(initialText)
