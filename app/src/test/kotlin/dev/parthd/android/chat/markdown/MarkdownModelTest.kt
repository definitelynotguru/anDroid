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
}
