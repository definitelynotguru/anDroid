package androidx.compose.foundation.layout

import androidx.compose.runtime.Composable

interface ColumnScope
interface RowScope
interface BoxScope

@Composable
fun Column(content: @Composable ColumnScope.() -> Unit) {}

@Composable
fun Row(content: @Composable RowScope.() -> Unit) {}

@Composable
fun Box(content: @Composable BoxScope.() -> Unit) {}
