package dev.parthd.android.ui.components

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.Composable

@Composable
fun BottomSheet(
    visible: Boolean,
    onDismiss: () -> Unit,
    scrollable: Boolean = true,
    content: @Composable ColumnScope.() -> Unit,
) {}

@Composable
fun BottomSheet(
    visible: Boolean,
    onDismiss: () -> Unit,
    scroll: (@Composable () -> ScrollState)?,
    content: @Composable ColumnScope.() -> Unit,
) {}
