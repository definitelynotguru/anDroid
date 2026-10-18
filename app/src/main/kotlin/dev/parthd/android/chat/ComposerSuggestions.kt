package dev.parthd.android.chat

/** A token in the draft that the composer offers suggestions for, with where it sits in the draft. */
sealed interface ComposerToken {
    val query: String

    /** The token's characters in the draft, its leading `/` included. */
    val range: IntRange

    /** A command: the draft's first word, starting with `/`. */
    data class Slash(override val query: String, override val range: IntRange) : ComposerToken
}

/** The token [cursor] is in, or null when it is in none. */
internal fun composerToken(text: CharSequence, cursor: Int): ComposerToken? = null

/** [text] with [token] replaced by [replacement] and one space, and the cursor placed after that space. */
internal fun replaceToken(text: String, token: ComposerToken, replacement: String): Pair<String, Int> = text to 0
