package androidx.compose.foundation.lazy

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier

class LazyListState
interface LazyListScope {
    fun item(key: Any? = null, content: @Composable () -> Unit)
}

@Composable
fun rememberLazyListState(
    initialFirstVisibleItemIndex: Int = 0,
    initialFirstVisibleItemScrollOffset: Int = 0,
): LazyListState = LazyListState()

@Composable
fun LazyColumn(
    modifier: Modifier = Modifier,
    state: LazyListState = LazyListState(),
    content: LazyListScope.() -> Unit,
) {}

@Composable
fun LazyRow(
    modifier: Modifier = Modifier,
    state: LazyListState = LazyListState(),
    content: LazyListScope.() -> Unit,
) {}

fun <T> LazyListScope.items(
    items: List<T>,
    key: ((item: T) -> Any)? = null,
    itemContent: @Composable (item: T) -> Unit,
) {}
