package androidx.compose.foundation.lazy.grid

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier

interface GridCells {
    class Fixed(val count: Int) : GridCells
}

interface LazyGridScope {
    fun item(key: Any? = null, content: @Composable () -> Unit)
}

@Composable
fun LazyVerticalGrid(
    columns: GridCells,
    modifier: Modifier = Modifier,
    content: LazyGridScope.() -> Unit,
) {}

@Composable
fun LazyHorizontalGrid(
    rows: GridCells,
    modifier: Modifier = Modifier,
    content: LazyGridScope.() -> Unit,
) {}
