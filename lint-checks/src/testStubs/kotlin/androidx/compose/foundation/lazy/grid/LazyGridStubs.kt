package androidx.compose.foundation.lazy.grid

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier

interface LazyGridScope {
    fun item(key: Any? = null, content: @Composable () -> Unit)
}

@Composable
fun LazyVerticalGrid(
    columns: Any,
    modifier: Modifier = Modifier,
    content: LazyGridScope.() -> Unit,
) {}
