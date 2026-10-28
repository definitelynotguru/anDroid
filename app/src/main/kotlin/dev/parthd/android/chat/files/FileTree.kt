package dev.parthd.android.chat.files

/** One row of the tree as drawn: a folder or a file, at its depth under the workspace root. */
data class TreeRow(val path: String, val name: String, val depth: Int, val folder: Boolean, val open: Boolean)

/**
 * The workspace's folders and files, built from `daemon.list_files`' flat file paths, which name
 * no folders. Each folder's children sort folders first, then by name.
 */
class FileTree(paths: Collection<String>) {
    val files: Set<String> = paths.toSet()

    private val subfolders: Map<String, List<String>>
    private val leaves: Map<String, List<String>>

    init {
        val folders = HashMap<String, MutableSet<String>>()
        val files = HashMap<String, MutableList<String>>()
        for (path in this.files) {
            val parent = parentOf(path)
            files.getOrPut(parent) { mutableListOf() } += path
            var folder = parent
            // A folder already registered under its parent has its ancestors registered too.
            while (folder.isNotEmpty() && folders.getOrPut(parentOf(folder)) { mutableSetOf() }.add(folder)) folder = parentOf(folder)
        }
        subfolders = folders.mapValues { (_, paths) -> paths.sortedWith(byName) }
        leaves = files.mapValues { (_, paths) -> paths.sortedWith(byName) }
    }

    fun rows(expanded: Set<String>): List<TreeRow> = buildList { addChildren("", 0, expanded) }

    private fun MutableList<TreeRow>.addChildren(folder: String, depth: Int, expanded: Set<String>) {
        for (path in subfolders[folder].orEmpty()) {
            val open = path in expanded
            add(TreeRow(path, nameOf(path), depth, folder = true, open = open))
            if (open) addChildren(path, depth + 1, expanded)
        }
        for (path in leaves[folder].orEmpty()) add(TreeRow(path, nameOf(path), depth, folder = false, open = false))
    }

    fun with(more: Collection<String>): FileTree = FileTree(files + more)

    private companion object {
        val byName = compareBy<String>({ nameOf(it).lowercase() }, { nameOf(it) })
    }
}

private fun parentOf(path: String) = path.substringBeforeLast('/', "")

private fun nameOf(path: String) = path.substringAfterLast('/')

/** The folders to open so [path], a file or a folder search result such as `src/deep/`, shows in the tree. */
internal fun foldersTo(path: String): Set<String> {
    val folder = if (path.endsWith('/')) path.trimEnd('/') else parentOf(path)
    return generateSequence(folder.takeIf { it.isNotEmpty() }) { parentOf(it).takeIf { up -> up.isNotEmpty() } }.toSet()
}
