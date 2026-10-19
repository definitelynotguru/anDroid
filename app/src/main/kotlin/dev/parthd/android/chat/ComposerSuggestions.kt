package dev.parthd.android.chat

/** A token in the draft that the composer offers suggestions for, with where it sits in the draft. */
sealed interface ComposerToken {
    val query: String

    /** The token's characters in the draft, its leading sigil included. */
    val range: IntRange

    /** A command: the draft's first word, starting with `/`. */
    data class Slash(override val query: String, override val range: IntRange) : ComposerToken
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
