package dev.parthd.android.chat.markdown

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/** A streamed reply must parse to what a one-shot parse of the same text gives, at every update. */
class MarkdownStreamTest {
    private val reply = """
        # Plan

        Intro with `inline code` and a [link](https://example.com/a_b) and **bold _nested_ text**.
        A second line of the same paragraph.

        - first
        - second with `code`
          - nested
        - third

        - loose item after a blank line

        1. one
        2. two
        3) other marker

        ```kotlin
        val x = 1

        val y = "```"
        ```

        ~~~
        tilde fence
        ~~~

        | Name | Value |
        | :--- | ---: |
        | a | `1` |
        | b | 2 |
        Paragraph straight after the table.
        | Head | Two |
        | --- | --- |
        | c | d |

        > quote line
        lazy continuation
        > - list in quote

        Setext heading
        ---

        ***

            indented code

            after a blank

        <!--
        html comment

        still comment
        -->

        - [ ] task
        - [x] done

        Last paragraph with ~~strike~~ and ${'$'}x^2${'$'} and https://example.com/auto.

        ```mermaid
        graph TD; A-->B
        ```

        ```sh
        echo open fence at the end
    """.trimIndent()

    private fun assertStreams(texts: List<String>) {
        val stream = MarkdownStream()
        for (text in texts) assertEquals("after ${text.length} chars: ${text.takeLast(40)}", parseMarkdown(text), stream.parse(text))
    }

    @Test
    fun aReplyStreamedOneCharacterAtATimeParsesAsAWholeAtEveryStep() {
        assertStreams((1..reply.length).map { reply.take(it) })
    }

    @Test
    fun aReplyStreamedInUnevenChunksParsesAsAWholeAtEveryStep() {
        for (size in listOf(3, 7, 40, 113)) assertStreams((size..reply.length step size).map { reply.take(it) } + reply)
    }

    @Test
    fun aRetractedReplyParsesAsItsReplacement() {
        val half = reply.take(reply.length / 2)
        val refusal = "I can't help with that."
        assertStreams(listOf(half, refusal) + (refusal.length + 1..refusal.length + 300).map { (refusal + "\n\n" + reply).take(it) })
    }

    @Test
    fun anEditAboveTheStreamingBlockParsesAsTheEditedText() {
        val edited = reply.replaceFirst("# Plan", "Plan, no longer a heading")
        assertStreams(listOf(reply.take(400), edited.take(420), edited))
    }

    @Test
    fun aLinkDefinedAfterItsUseStillLinks() {
        val text = "See [the docs].\n\nMore text.\n\n[the docs]: https://example.com\n"
        assertStreams((1..text.length).map { text.take(it) })
        val link = (parseMarkdown(text).first() as MdBlock.Paragraph).inlines[1]
        assertEquals(MdInline.Link("https://example.com", listOf(MdInline.Text("the docs"))), link)
    }

    @Test
    fun aLinkDefinedInAQuoteOrOverTwoLinesAfterItsUseStillLinks() {
        val text = "See [a b] and [c].\n\n- item\n\n> [a\n> b]: https://example.com/ab\n\n- [c]: https://example.com/c\n\nAfter.\n"
        assertStreams((1..text.length).map { text.take(it) })
        val links = (parseMarkdown(text).first() as MdBlock.Paragraph).inlines.filterIsInstance<MdInline.Link>()
        assertEquals(listOf("https://example.com/ab", "https://example.com/c"), links.map { it.url })
    }

    @Test
    fun codeThatLooksLikeALinkDefinitionStreamsAsAWhole() {
        val text = "Slice it.\n\n```python\nfor x in a[1:]:\n    print(x)\n```\n\nSee [a].\n\n[a]: https://example.com/a\n"
        assertStreams((1..text.length).map { text.take(it) })
    }

    @Test
    fun aTableWhoseDelimiterRowTurnsIntoTextJoinsTheParagraphAboveIt() {
        val text = "Intro line\n| a | b |\n| --- | --- | not a delimiter row\n\nNext paragraph.\n"
        assertStreams((1..text.length).map { text.take(it) })
        assertTrue(parseMarkdown(text.substringBefore(" not")).any { it is MdBlock.Table })
        assertTrue(parseMarkdown(text).none { it is MdBlock.Table })
    }

    @Test
    fun aTableWhoseDelimiterRowOutgrowsItsHeaderStreamsAsAWhole() {
        val text = "Intro line\nmore intro\n| a | b |\n| --- | --- | --- |\n\nNext paragraph.\n"
        assertStreams((1..text.length).map { text.take(it) })
    }

    @Test
    fun aSetextUnderlineTurnsTheParagraphAboveIntoAHeading() {
        val text = "Before.\n\nTitle line\nsecond title line\n===\n\nAfter.\n\nOther\n---\n- not a heading\n"
        assertStreams((1..text.length).map { text.take(it) })
    }

    @Test
    fun aBlankLineBetweenItemsMakesTheWholeListLoose() {
        val text = "Intro.\n\n- a\n- b\n\n- c\n\n  more of c\n1. one\n\n2. two\n\nAfter.\n"
        assertStreams((1..text.length).map { text.take(it) })
    }

    @Test
    fun aFenceStaysOpenUntilAMatchingCloseLine() {
        val text = "Intro.\n````\ncode\n``` too short\n~~~\n````\nAfter.\n``\nnot a fence\n"
        assertStreams((1..text.length).map { text.take(it) })
    }

    @Test
    fun anHtmlBlockRunsToItsEndCondition() {
        val text = "Intro.\n<div>\ninside\n\nafter div\n<!-- a\n\nb -->\ntail\n<span>\nlazy\n\n<pre>\nx\n\ny\n</pre>\nEnd.\n"
        assertStreams((1..text.length).map { text.take(it) })
    }

    @Test
    fun randomMixesOfBlocksParseAsAWholeAtEveryStep() {
        val pieces = listOf(
            "Plain paragraph\n", "second line\n", "\n", "\n", "# Heading\n", "===\n", "---\n", "- item\n", "  continued\n",
            "1. one\n", "2) two\n", "* * *\n", "| a | b |\n", "| --- | --- |\n", "| --- | --- | --- |\n", "| --- | --- | x\n", "| x | y |\n",
            "> quote\n", "```\n", "~~~kotlin\n", "    indented\n", "<div>\n", "</div>\n", "<!-- note\n", "-->\n", "<span>\n",
            "- [ ] task\n", "text with *emph* and `code`\n", "\t- tabbed\n", "a | b\n", "-|-\n",
            "3. three\n", "- \n", "+ plus\n", "   - three spaces\n", "|-|\n", "| a |\n", "<pre>\n", "</pre>\n", "   \n",
            "````\n", "> > nested quote\n", "    - indented marker\n", "1.\n", "Title\n",
        )
        val random = Random(7)
        repeat(600) {
            val text = List(12) { pieces[random.nextInt(pieces.size)] }.joinToString("")
            assertStreams((1..text.length).map { text.take(it) })
        }
    }

    @Test
    fun displayMathStreamsAsAWhole() {
        val text = "Sum:\n\n$$\n\\sum_{i=1}^n i\n$$\n\nAfter."
        assertStreams((1..text.length).map { text.take(it) })
    }

    @Test
    fun bracketDisplayMathStreamsAsAWhole() {
        val text = "Sum:\n\n\\[\n\\sum_{i=1}^n i\n\\]\n\nAfter.\n\n\\[ x^2 \\]\n\nEnd."
        assertStreams((1..text.length).map { text.take(it) })
    }

    @Test
    fun carriageReturnLineEndsStreamAsAWhole() {
        val text = "# Title\r\n\r\nFirst para\r\nsecond line\r\n\r\n- a\r\n- b\r\n\r\nLone\r\r# Heading after lone returns\nmore\nAfter.\r\n"
        assertStreams((1..text.length).map { text.take(it) })
    }
}
