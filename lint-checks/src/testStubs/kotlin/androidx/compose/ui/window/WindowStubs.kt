package androidx.compose.ui.window

import androidx.compose.runtime.Composable

@Composable
fun Dialog(
    onDismissRequest: () -> Unit = {},
    content: @Composable () -> Unit,
) {}

@Composable
fun Popup(
    onDismissRequest: () -> Unit = {},
    content: @Composable () -> Unit,
) {}
