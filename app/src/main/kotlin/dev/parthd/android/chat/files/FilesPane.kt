package dev.parthd.android.chat.files

import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier

internal const val FILE_EDITOR_TAG = "file-editor"
internal const val FILE_SEARCH_TAG = "file-search"

/** The Files tab: the tree and search, or the open file. */
@Composable
fun FilesPane(controller: FilesController, modifier: Modifier = Modifier) {
    Box(modifier)
}
