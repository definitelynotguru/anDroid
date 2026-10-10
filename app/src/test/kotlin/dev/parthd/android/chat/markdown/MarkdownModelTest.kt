package dev.parthd.android.chat.markdown

import org.junit.Assert.assertEquals
import org.junit.Test

class MarkdownModelTest {
    private fun text(value: String) = MdInline.Text(value)

    @Test
    fun parsesGfmTablesTasksAndStrikethrough() {
        val blocks = parseMarkdown(
            """
            | Name | Size |
            |:-----|-----:|
            | a    | 1    |

            - [x] done
            - [ ] todo

            ~~gone~~
            """.trimIndent(),
        )
        assertEquals(
            listOf(
                MdBlock.Table(
                    header = listOf(listOf(text("Name")), listOf(text("Size"))),
                    rows = listOf(listOf(listOf(text("a")), listOf(text("1")))),
                    aligns = listOf(MdBlock.Align.Start, MdBlock.Align.End),
                ),
                MdBlock.ListBlock(
                    ordered = false,
                    start = 1,
                    items = listOf(
                        MdBlock.Item(listOf(MdBlock.Paragraph(listOf(text("done")))), checked = true),
                        MdBlock.Item(listOf(MdBlock.Paragraph(listOf(text("todo")))), checked = false),
                    ),
                ),
                MdBlock.Paragraph(listOf(MdInline.Strike(listOf(text("gone"))))),
            ),
            blocks,
        )
    }

    @Test
    fun inlineMathSkipsPrices() {
        assertEquals(
            listOf(MdBlock.Paragraph(listOf(text("Euler: "), MdInline.Math("e^{i\\pi}+1=0"), text(", costs $5 and $10")))),
            parseMarkdown("Euler: \$e^{i\\pi}+1=0\$, costs \$5 and \$10"),
        )
    }

    @Test
    fun displayMathBecomesAMathBlock() {
        assertEquals(
            listOf(MdBlock.Paragraph(listOf(text("Sum:"))), MdBlock.Math("\\sum_{i=1}^n i"), MdBlock.Math("x^2")),
            parseMarkdown("Sum:\n\n$$\n\\sum_{i=1}^n i\n$$\n\n\\[x^2\\]"),
        )
    }

    @Test
    fun dollarsInsideCodeFencesStayCode() {
        assertEquals(
            listOf(MdBlock.Code("sh", "echo \$\$\n\$\$")),
            parseMarkdown("```sh\necho \$\$\n\$\$\n```"),
        )
    }

    @Test
    fun streamingFencesAreOpen() {
        assertEquals(listOf(MdBlock.Code("kotlin", "val x = 1", closed = false)), parseMarkdown("```kotlin\nval x = 1"))
        assertEquals(listOf(MdBlock.Mermaid("graph TD; A-->B", closed = false)), parseMarkdown("```mermaid\ngraph TD; A-->B"))
        assertEquals(listOf(MdBlock.Mermaid("graph TD; A-->B")), parseMarkdown("```mermaid\ngraph TD; A-->B\n```"))
    }

    @Test
    fun linksAutolinksAndOrderedStart() {
        assertEquals(
            listOf(
                MdBlock.ListBlock(
                    ordered = true,
                    start = 3,
                    items = listOf(
                        MdBlock.Item(
                            listOf(
                                MdBlock.Paragraph(
                                    listOf(
                                        MdInline.Link("https://factory.ai", listOf(text("Factory"))),
                                        text(" and "),
                                        MdInline.Link("https://example.com", listOf(text("https://example.com"))),
                                    ),
                                ),
                            ),
                        ),
                    ),
                ),
            ),
            parseMarkdown("3. [Factory](https://factory.ai) and https://example.com"),
        )
    }

    @Test
    fun highlightColorsKeywordsWithTheAccent() {
        val colors = dev.parthd.android.ui.theme.DarkFactoryColors
        val code = highlight("val x = \"hi\"", "kotlin", colors)
        val keyword = code.spanStyles.first { code.text.substring(it.start, it.end) == "val" }
        assertEquals(colors.accentFill, keyword.item.color)
        assertEquals(0, highlight("plain", "", colors).spanStyles.size)
    }

    @Test
    fun dollarGuardsKeepTyposAndPricesAsText() {
        assertEquals(listOf(MdBlock.Paragraph(listOf(text("a $ $ b")))), parseMarkdown("a \$ \$ b"))
        assertEquals(listOf(MdBlock.Paragraph(listOf(text("\$x \$ y")))), parseMarkdown("\$x \$ y"))
        assertEquals(listOf(MdBlock.Paragraph(listOf(text("\$x\$5")))), parseMarkdown("\$x\$5"))
        assertEquals(listOf(MdBlock.Paragraph(listOf(MdInline.Math("e^x")))), parseMarkdown("\$e^x\$"))
    }

    @Test
    fun unclosedDisplayMathStreamsAsMath() {
        assertEquals(listOf(MdBlock.Math("\\sum_{i=1}^n i")), parseMarkdown("$$\n\\sum_{i=1}^n i"))
    }

    @Test
    fun onlyABareDelimiterLineOpensDisplayMath() {
        assertEquals(
            listOf(MdBlock.Paragraph(listOf(text("$$5 off"), text(" "), text("hello")))).flatten(),
            parseMarkdown("$$5 off\nhello").flatten(),
        )
        assertEquals(listOf(MdBlock.Math("x^2")), parseMarkdown("$$ x^2 $$"))
        assertEquals(listOf(MdBlock.Code("", "$$\nnot math")), parseMarkdown("    $$\n    not math"))
    }

    /** Paragraph text without caring how commonmark split it into nodes. */
    private fun List<MdBlock>.flatten(): List<String> = map { block ->
        if (block is MdBlock.Paragraph) {
            block.inlines.joinToString("") { (it as? MdInline.Text)?.text ?: if (it == MdInline.SoftBreak) " " else "?" }
        } else {
            block.toString()
        }
    }

    @Test
    fun highlightSkipsHugeBlocksAndUnknownLanguages() {
        val colors = dev.parthd.android.ui.theme.DarkFactoryColors
        val huge = "val x = 1\n".repeat(2_001)
        assertEquals(0, highlight(huge, "kotlin", colors).spanStyles.size)
        assertEquals("val x", highlight("val x", "notalang", colors).text)
    }

    @Test
    fun emptyLinksShowTheirUrlAndOnlyWebLinksAreTappable() {
        val styles = InlineStyles(androidx.compose.ui.text.SpanStyle(), androidx.compose.ui.graphics.Color.Blue)
        fun render(markdown: String) = inlineText((parseMarkdown(markdown).single() as MdBlock.Paragraph).inlines, styles).text

        val empty = render("[](https://factory.ai)")
        assertEquals("https://factory.ai", empty.text)
        assertEquals(1, empty.getLinkAnnotations(0, empty.length).size)

        val image = render("![](https://x.dev/y.png)")
        assertEquals("https://x.dev/y.png", image.text)
        assertEquals(1, image.getLinkAnnotations(0, image.length).size)

        val script = render("[tap](javascript:alert(1))")
        assertEquals("tap", script.text)
        assertEquals(0, script.getLinkAnnotations(0, script.length).size)
        assertEquals(0, render("[hosts](file:///etc/hosts)").let { it.getLinkAnnotations(0, it.length).size })
    }

    @Test
    fun blockKeysFollowCodeWhenBlocksAreInsertedAbove() {
        val code = MdBlock.Code("kotlin", "val x = 1\nval y = 2")
        val before = blockKeys(listOf(MdBlock.Paragraph(listOf(text("a"))), code))
        val after = blockKeys(listOf(MdBlock.Paragraph(listOf(text("new"))), MdBlock.Paragraph(listOf(text("a"))), code))
        assertEquals(before.last(), after.last())
        assertEquals(2, blockKeys(listOf(code, code)).toSet().size)
    }
}
