package androidx.compose.foundation

import androidx.compose.runtime.Composable

class ScrollState

@Composable
fun rememberScrollState(initial: Int = 0): ScrollState = ScrollState()
