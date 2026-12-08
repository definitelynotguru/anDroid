package androidx.compose.foundation.lazy

import androidx.compose.runtime.Composable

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
fun LazyColumn(content: LazyListScope.() -> Unit) {}

fun <T> LazyListScope.items(
    items: List<T>,
    key: ((item: T) -> Any)? = null,
    itemContent: @Composable (item: T) -> Unit,
) {}
