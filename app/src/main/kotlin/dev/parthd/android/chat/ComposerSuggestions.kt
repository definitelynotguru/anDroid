package dev.parthd.android.chat

import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.runtime.Composable
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** A token in the draft that the composer offers suggestions for, with where it sits in the draft. */
sealed interface ComposerToken {
    val query: String

    /** The token's characters in the draft, its leading sigil included. */
    val range: IntRange

    /** A command: the draft's first word, starting with `/`. */
    data class Slash(override val query: String, override val range: IntRange) : ComposerToken

    /** A file: an `@` at the start of the draft or after whitespace, up to the next whitespace. */
    data class Mention(override val query: String, override val range: IntRange) : ComposerToken
}

/** The token [cursor] is in, or null when it is in none. */
internal fun composerToken(text: CharSequence, cursor: Int): ComposerToken? {
    if (!text.startsWith('/')) return null
    val end = text.indexOfFirst { it.isWhitespace() }.let { if (it < 0) text.length else it }
    if (cursor !in 1..end) return null
    return ComposerToken.Slash(text.substring(1, end), 0 until end)
}

/** [text] with [token] replaced by [replacement] and one space, and the cursor placed after that space. */
internal fun replaceToken(text: String, token: ComposerToken, replacement: String): Pair<String, Int> {
    val before = text.substring(0, token.range.first)
    val after = text.substring(token.range.last + 1)
    val inserted = before + replacement + if (after.startsWith(' ')) "" else " "
    return inserted + after to (before + replacement).length + 1
}

/** What the `@` list shows: the paths for [query], and whether an answer for it is still to come. */
data class FileMatches(val query: String, val files: List<String>, val searching: Boolean)

class FileMentions(scope: CoroutineScope, list: suspend () -> List<String>, search: suspend (String) -> List<String>) {
    val matches: StateFlow<FileMatches?> = MutableStateFlow(null)

    fun query(query: String?) {}
}

@Composable
internal fun MentionMenu(draft: TextFieldState, matches: FileMatches?, onQuery: (String?) -> Unit) {}
