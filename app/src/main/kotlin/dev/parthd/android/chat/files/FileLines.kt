package dev.parthd.android.chat.files

import androidx.compose.ui.text.AnnotatedString
import dev.parthd.android.ui.theme.FactoryColors

/** A file's lines, without the empty one after a final newline. */
internal fun fileLines(content: String): List<String> = emptyList()

/** Each line of [content] highlighted as [language], or null to draw it plain. */
internal fun highlightedFileLines(content: String, language: String, colors: FactoryColors): List<AnnotatedString>? = null
