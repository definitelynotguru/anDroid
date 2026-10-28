package dev.parthd.android.chat.files

/** One row of the tree as drawn: a folder or a file, at its depth under the workspace root. */
data class TreeRow(val path: String, val name: String, val depth: Int, val folder: Boolean, val open: Boolean)

/**
 * The workspace's folders and files, built from `daemon.list_files`' flat file paths, which name
 * no folders. Each folder's children sort folders first, then by name.
 */
class FileTree(paths: Collection<String>) {
    val files: Set<String> = paths.toSet()

    fun rows(expanded: Set<String>): List<TreeRow> = emptyList()

    fun with(more: Collection<String>): FileTree = this
}

/** The folders to open so [path], a file or a folder search result such as `src/deep/`, shows in the tree. */
internal fun foldersTo(path: String): Set<String> = emptySet()
