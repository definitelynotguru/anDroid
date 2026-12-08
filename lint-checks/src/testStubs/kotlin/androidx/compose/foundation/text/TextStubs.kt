package androidx.compose.foundation.text

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.text.input.TextFieldDecorator
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.TextObfuscationMode
import androidx.compose.runtime.Composable

@Composable
fun BasicTextField(
    state: TextFieldState,
    decorator: TextFieldDecorator? = null,
    scrollState: ScrollState = ScrollState(),
) {}

@Composable
fun BasicSecureTextField(
    state: TextFieldState,
    decorator: TextFieldDecorator? = null,
    textObfuscationMode: TextObfuscationMode = TextObfuscationMode.Hidden,
    scrollState: ScrollState = ScrollState(),
) {}
