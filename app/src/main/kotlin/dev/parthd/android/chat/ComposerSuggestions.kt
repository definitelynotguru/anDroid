package dev.parthd.android.chat

import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.parthd.android.R
import dev.parthd.android.ui.theme.FactoryTheme
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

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
internal fun composerToken(text: CharSequence, cursor: Int): ComposerToken? = slashToken(text, cursor) ?: mentionToken(text, cursor)

private fun slashToken(text: CharSequence, cursor: Int): ComposerToken.Slash? {
    if (!text.startsWith('/')) return null
    val end = text.indexOfFirst { it.isWhitespace() }.let { if (it < 0) text.length else it }
    if (cursor !in 1..end) return null
    return ComposerToken.Slash(text.substring(1, end), 0 until end)
}

private fun mentionToken(text: CharSequence, cursor: Int): ComposerToken.Mention? {
    if (cursor !in 1..text.length) return null
    var start = cursor
    while (start > 0 && !text[start - 1].isWhitespace()) start--
    if (start == cursor || text[start] != '@') return null
    var end = cursor
    while (end < text.length && !text[end].isWhitespace()) end++
    return ComposerToken.Mention(text.substring(start + 1, end), start until end)
}

/** [text] with [token] replaced by [replacement] and one space, and the cursor placed after that space. */
internal fun replaceToken(text: String, token: ComposerToken, replacement: String): Pair<String, Int> {
    val before = text.substring(0, token.range.first)
    val after = text.substring(token.range.last + 1)
    val inserted = before + replacement + if (after.startsWith(' ')) "" else " "
    return inserted + after to (before + replacement).length + 1
}

internal fun applyTokenReplacement(draft: TextFieldState, token: ComposerToken, replacement: String, onEdit: () -> Unit) {
    val before = draft.text.toString()
    val (text, cursor) = replaceToken(before, token, replacement)
    draft.edit {
        if (text != before) replace(0, length, text)
        placeCursorBeforeCharAt(cursor)
    }
    if (text != before) onEdit()
}

internal const val MENTION_LIMIT = 20
private const val SEARCH_DELAY_MS = 150L

/** What the `@` list shows: the paths for [query], and whether an answer for it is still to come. */
data class FileMatches(val query: String, val files: List<String>, val searching: Boolean)

/**
 * Paths for the mention the cursor is in. A bare `@` lists the folder; anything after it searches,
 * [SEARCH_DELAY_MS] after the last keystroke. A new query cancels the one before it, so an older
 * answer never lands. A failed call finds nothing.
 */
class FileMentions(scope: CoroutineScope, private val list: suspend () -> List<String>, private val search: suspend (String) -> List<String>) {
    private val queries = MutableStateFlow<String?>(null)
    private val _matches = MutableStateFlow<FileMatches?>(null)
    val matches: StateFlow<FileMatches?> = _matches.asStateFlow()

    init {
        scope.launch {
            queries.collectLatest { query ->
                if (query == null) {
                    _matches.value = null
                    return@collectLatest
                }
                // The last list stays under the line until the new answer, so the rows do not blink on each keystroke.
                _matches.value = FileMatches(query, _matches.value?.files.orEmpty(), searching = true)
                val files = try {
                    if (query.isEmpty()) {
                        list().take(MENTION_LIMIT)
                    } else {
                        delay(SEARCH_DELAY_MS)
                        search(query).take(MENTION_LIMIT)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    emptyList()
                }
                _matches.value = FileMatches(query, files, searching = false)
            }
        }
    }

    /** The query of the mention the cursor is in, or null when it is in none. */
    fun query(query: String?) {
        queries.value = query
    }
}

/** The file list while the cursor is in an `@` token; it reports that token's query to [onQuery]. */
@Composable
internal fun MentionMenu(draft: TextFieldState, matches: FileMatches?, onEdit: () -> Unit = {}, onQuery: (String?) -> Unit) {
    val selection = draft.selection
    val token = if (selection.collapsed) composerToken(draft.text, selection.start) as? ComposerToken.Mention else null
    LaunchedEffect(token?.query) { onQuery(token?.query) }
    if (token == null) return
    val current = matches?.takeIf { it.query == token.query }
    val list = rememberLazyListState()
    // The last list stays while a search runs, so its answer resets the scroll too.
    LaunchedEffect(token.query, matches?.files) { list.scrollToItem(0) }
    MenuFrame {
        when {
            current == null || current.searching -> Line(stringResource(R.string.mention_searching))
            current.files.isEmpty() -> Line(stringResource(R.string.mention_empty))
        }
        LazyColumn(Modifier.heightIn(max = 280.dp), state = list) {
            items(matches?.files.orEmpty(), key = { it }) { path ->
                PathRow(path) {
                    applyTokenReplacement(draft, token, "@$path", onEdit)
                }
            }
        }
    }
}

@Composable
private fun PathRow(path: String, onPick: () -> Unit) = BasicText(
    path,
    Modifier.menuRow(onPick).wrapContentHeight(Alignment.CenterVertically),
    style = FactoryTheme.type.mono.copy(color = FactoryTheme.colors.textPrimary),
    maxLines = 1,
    overflow = TextOverflow.Ellipsis,
)
