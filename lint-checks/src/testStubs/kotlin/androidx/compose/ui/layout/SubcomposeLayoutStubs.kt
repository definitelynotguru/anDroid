package androidx.compose.ui.layout

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier

interface SubcomposeMeasureScope

@Composable
fun SubcomposeLayout(
    modifier: Modifier = Modifier,
    measurePolicy: SubcomposeMeasureScope.(Any) -> Unit,
) {}
