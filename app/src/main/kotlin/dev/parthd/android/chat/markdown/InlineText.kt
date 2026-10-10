package dev.parthd.android.chat.markdown

import androidx.compose.foundation.text.appendInlineContent
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.withStyle

/** The span styles inline markdown maps onto. */
class InlineStyles(val code: SpanStyle, val link: Color)

/** Inline math becomes inline content with this id prefix and its index in [MathText.math]. */
internal const val MATH_ID = "math:"

class MathText(val text: AnnotatedString, val math: List<String>)

/** Model and user text can hold any URL; only web links become tappable. */
internal fun isWebLink(url: String): Boolean {
    val scheme = url.substringBefore(':', "").lowercase()
    return (scheme == "http" || scheme == "https") && url.length > scheme.length + 3
}

fun inlineText(inlines: List<MdInline>, styles: InlineStyles): MathText {
    val math = mutableListOf<String>()
    val text = buildAnnotatedString {
        fun link(url: String, content: () -> Unit) {
            if (isWebLink(url)) withLink(LinkAnnotation.Url(url, TextLinkStyles(SpanStyle(color = styles.link)))) { content() } else content()
        }
        fun walk(nodes: List<MdInline>) {
            for (node in nodes) {
                when (node) {
                    is MdInline.Text -> append(node.text)
                    is MdInline.Code -> withStyle(styles.code) { append(node.text) }
                    is MdInline.Emphasis -> withStyle(SpanStyle(fontStyle = FontStyle.Italic)) { walk(node.children) }
                    // Desktop draws strong at 800; Geist Bold is the nearest shipped weight.
                    is MdInline.Strong -> withStyle(SpanStyle(fontWeight = FontWeight.Bold)) { walk(node.children) }
                    is MdInline.Strike -> withStyle(SpanStyle(textDecoration = TextDecoration.LineThrough)) { walk(node.children) }
                    is MdInline.Link -> link(node.url) { walk(node.children.ifEmpty { listOf(MdInline.Text(node.url)) }) }
                    is MdInline.Image -> link(node.url) { append(node.alt.ifBlank { node.url }) }
                    is MdInline.Math -> {
                        appendInlineContent(MATH_ID + math.size, node.tex)
                        math += node.tex
                    }
                    MdInline.SoftBreak -> append(' ')
                    MdInline.HardBreak -> append('\n')
                }
            }
        }
        walk(inlines)
    }
    return MathText(text, math)
}
