package dev.parthd.android.chat.markdown

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.buildAnnotatedString
import dev.parthd.android.ui.theme.FactoryColors
import dev.snipme.highlights.Highlights
import dev.snipme.highlights.model.BoldHighlight
import dev.snipme.highlights.model.ColorHighlight
import dev.snipme.highlights.model.SyntaxLanguage
import dev.snipme.highlights.model.SyntaxTheme

/** Desktop's fence aliases, folded onto the languages the highlighter knows. */
private val languages: Map<String, SyntaxLanguage> = buildMap {
    fun put(language: SyntaxLanguage, vararg names: String) = names.forEach { put(it, language) }
    put(SyntaxLanguage.JAVASCRIPT, "js", "jsx", "mjs", "cjs", "javascript", "node")
    put(SyntaxLanguage.TYPESCRIPT, "ts", "tsx", "mts", "typescript")
    put(SyntaxLanguage.PYTHON, "py", "python", "python3")
    put(SyntaxLanguage.RUBY, "rb", "ruby")
    put(SyntaxLanguage.SHELL, "sh", "bash", "zsh", "shell", "console", "shellscript", "fish")
    put(SyntaxLanguage.KOTLIN, "kt", "kts", "kotlin")
    put(SyntaxLanguage.JAVA, "java")
    put(SyntaxLanguage.C, "c", "h")
    put(SyntaxLanguage.CPP, "cpp", "c++", "cc", "cxx", "hpp")
    put(SyntaxLanguage.CSHARP, "cs", "csharp", "c#")
    put(SyntaxLanguage.GO, "go", "golang")
    put(SyntaxLanguage.RUST, "rs", "rust")
    put(SyntaxLanguage.SWIFT, "swift")
    put(SyntaxLanguage.PHP, "php")
    put(SyntaxLanguage.PERL, "pl", "perl")
    put(SyntaxLanguage.DART, "dart")
    put(SyntaxLanguage.COFFEESCRIPT, "coffee", "coffeescript")
}

/** A fence with no language stays plain, as on desktop; an unknown one gets the generic rules. */
internal fun syntaxLanguage(name: String): SyntaxLanguage? =
    if (name.isBlank()) null else languages[name.lowercase()] ?: SyntaxLanguage.DEFAULT

/** Highlighting a huge block costs more than it helps on a phone. */
internal const val MAX_HIGHLIGHT_LINES = 2_000

private fun Color.rgb(): Int = toArgb() and 0xFFFFFF

/** Desktop's Core UI v2 highlight.js palette: keywords in accent, strings and functions in success, numbers in warning. */
private fun theme(colors: FactoryColors) = SyntaxTheme(
    key = if (colors.isDark) "factory-dark" else "factory-light",
    code = colors.textPrimary.rgb(),
    keyword = colors.accentFill.rgb(),
    string = colors.successText.rgb(),
    literal = colors.warningText.rgb(),
    comment = colors.textTertiary.rgb(),
    metadata = colors.accentFill.rgb(),
    multilineComment = colors.textTertiary.rgb(),
    punctuation = colors.textSecondary.rgb(),
    mark = colors.textSecondary.rgb(),
)

fun highlight(code: String, language: String, colors: FactoryColors): AnnotatedString {
    val syntax = syntaxLanguage(language)
    if (syntax == null || code.count { it == '\n' } > MAX_HIGHLIGHT_LINES) return AnnotatedString(code)
    val spans = runCatching { Highlights.Builder(code, syntax, theme(colors)).build().getHighlights() }.getOrDefault(emptyList())
    return buildAnnotatedString {
        append(code)
        for (span in spans) {
            val start = span.location.start.coerceIn(0, code.length)
            val end = span.location.end.coerceIn(start, code.length)
            if (start == end) continue
            when (span) {
                is ColorHighlight -> addStyle(SpanStyle(color = Color(0xFF000000.toInt() or span.rgb)), start, end)
                is BoldHighlight -> addStyle(SpanStyle(fontWeight = FontWeight.Medium), start, end)
            }
        }
    }
}
