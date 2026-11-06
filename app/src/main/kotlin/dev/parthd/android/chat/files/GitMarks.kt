package dev.parthd.android.chat.files

import dev.parthd.protocol.GitDiffFile

/** What the Files tree shows of the uncommitted work: each changed file's status, and the folders that hold one. */
class GitMarks(files: List<GitDiffFile>) {
    private val statuses = files.associate { it.path to it.status }
    private val folders = files.flatMapTo(HashSet()) { file -> file.path.split('/').dropLast(1).runningReduce { parent, name -> "$parent/$name" } }

    fun statusOf(path: String): String? = statuses[path]

    fun holdsChanges(folder: String): Boolean = folder in folders

    companion object {
        val None = GitMarks(emptyList())
    }
}
