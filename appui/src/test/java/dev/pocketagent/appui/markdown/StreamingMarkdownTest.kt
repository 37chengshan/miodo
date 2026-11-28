/*
 * C2: the streaming preview, proven on the exact shapes a reply arrives in — half-typed.
 *
 * Every case here is a prefix of a text the parser test parses successfully, which is the property that matters: the
 * preview must never make a *finished* answer look different, and never show raw punctuation while one is arriving.
 */
package dev.pocketagent.appui.markdown

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class StreamingMarkdownTest {

    private val preview = StreamingMarkdownPreview()

    /** Mika's own rule: a target still arriving is replaced by the label, so its tail is not visible text. */
    private val UNFINISHED_LINK = Regex("""!?\[[^\]\n]*\]\([^\)\n]*$""")

    private fun plain(markdown: String): String = preview.preview(markdown)

    /** All visible text of one block, table cells and list items included. */
    private fun visible(block: MdBlock): String = when (block) {
        is MdBlock.Para -> block.spans.joinToString("") { it.text }
        is MdBlock.Heading -> block.spans.joinToString("") { it.text }
        is MdBlock.Code -> block.code
        is MdBlock.Quote -> block.blocks.joinToString("\n") { visible(it) }
        is MdBlock.ListBlock -> block.items.joinToString("\n") { item -> item.joinToString("\n") { visible(it) } }
        is MdBlock.Table -> (listOf(block.header) + block.rows)
            .joinToString("\n") { row -> row.joinToString(" | ") { cell -> cell.joinToString("") { it.text } } }
        MdBlock.Rule -> ""
    }

    /** The visible paragraph text of each block, in order — what a reader would see while it streams. */
    private fun rendered(markdown: String): List<String> =
        MarkdownModel.parseStreaming(markdown).map {
            when (it) {
                is MdBlock.Para -> it.spans.joinToString("") { s -> s.text }
                is MdBlock.Heading -> it.spans.joinToString("") { s -> s.text }
                is MdBlock.Code -> it.code
                is MdBlock.Quote -> "quote:" + it.blocks.joinToString(";") { "para" }
                is MdBlock.ListBlock -> "list:" + it.items.size
                is MdBlock.Table -> "table:" + it.columns + "x" + (it.rows.size + 1)
                MdBlock.Rule -> "rule"
            }
        }

    // ---- unclosed emphasis ------------------------------------------------------------------------------------

    @Test
    fun unclosedBoldIsClosed() {
        assertEquals("这是**重点**", plain("这是**重点"))
        assertEquals("这是**重点**", plain("这是**重点*"))
    }

    @Test
    fun unclosedItalicIsClosed() {
        assertEquals("*斜体*", plain("*斜体"))
        assertEquals("用 *斜体*", plain("用 *斜体"))
    }

    @Test
    fun unclosedStrikethroughIsClosed() {
        assertEquals("~~删掉~~", plain("~~删掉"))
    }

    @Test
    fun aMarkerThatIsTheLastThingTypedIsDropped() {
        // The model is about to write the word, so the marker alone would render as a pair of asterisks.
        assertEquals("这是重点", plain("这是重点**"))
        assertEquals("", plain("~~"))
    }

    @Test
    fun aMarkerInsideAWordDoesNotOpen() {
        // `2*3=6` is arithmetic, not emphasis: nothing is added.
        assertEquals("2*3=6", plain("2*3=6"))
        assertEquals("a*b", plain("a*b"))
    }

    // ---- unclosed inline code ---------------------------------------------------------------------------------

    @Test
    fun unclosedInlineCodeIsClosed() {
        // The closing backtick lands after the unfinished word: `用 \`code 表示` reads as code, not as a stray tick.
        assertEquals("用 `code 表示`", plain("用 `code 表示"))
    }

    @Test
    fun aCodeRunEndingTheTextIsClosedNotDropped() {
        assertEquals("跑 `git status`", plain("跑 `git status"))
    }

    // ---- links ------------------------------------------------------------------------------------------------

    @Test
    fun anUnfinishedLinkShowsItsLabel() {
        assertEquals("见 文档", plain("见 [文档](https://example."))
        // A bracket that already closed is ordinary text (Mika's own rule): only a target still arriving is hidden.
        assertEquals("见 [文档]", plain("见 [文档]"))
        assertEquals("见 文档", plain("见 [文档"))
    }

    @Test
    fun aFinishedLinkIsLeftAlone() {
        assertEquals("见 [文档](https://example.com/a_(b))", plain("见 [文档](https://example.com/a_(b))"))
    }

    // ---- code fences ------------------------------------------------------------------------------------------

    @Test
    fun anOpenFenceShowsItsCodeVerbatim() {
        val partial = "说明：\n\n```kotlin\nval x = **not bold** and [not](a link\n"
        assertEquals("an open fence is not patched at all", partial, plain(partial))
        // And the parser still shows it as a code block, not as a paragraph of asterisks.
        val blocks = MarkdownModel.parseStreaming(partial)
        assertTrue("the fence is one code block", blocks.any { it is MdBlock.Code })
    }

    @Test
    fun aClosedFenceLetsTheRestBePatched() {
        val text = "```\ncode\n```\n这是**重点"
        assertEquals("```\ncode\n```\n这是**重点**", plain(text))
    }

    // ---- a table that is still arriving -----------------------------------------------------------------------

    @Test
    fun aHeaderRowWithNoDividerIsFlattened() {
        assertEquals("名称 · 数量 · 备注", plain("| 名称 | 数量 | 备注"))
    }

    @Test
    fun aDividerThatIsStillBeingTypedFlattensTheHeaderAboveIt() {
        assertEquals("名称 · 数量\n", plain("| 名称 | 数量\n|---"))
        assertEquals("名称 · 数量\n", plain("| 名称 | 数量\n|:-"))
    }

    @Test
    fun aCompleteTableIsLeftAlone() {
        val table = "| 名称 | 数量 |\n|:---|---:|\n| 苹果 | 3 |"
        assertEquals(table, plain(table))
    }

    @Test
    fun aRowArrivingBelowACompleteTableIsLeftAlone() {
        val table = "| 名称 |\n|---|\n| 苹果"
        assertEquals(table, plain(table))
    }

    @Test
    fun aHalfTypedRowInACompleteTableStaysATable() {
        // Once the divider has arrived the table *is* a table; a short last row is just a short row.
        val blocks = MarkdownModel.parseStreaming("| 名称 | 数量 |\n|---|---|\n| 苹")
        val table = blocks.single() as MdBlock.Table
        assertEquals(2, table.columns)
        assertEquals("苹", table.rows.single()[0].single().text)
    }

    @Test
    fun aPendingTableRowThatIsOnlyPipesAndColonsIsRemoved() {
        assertEquals("名称 · 数量\n", plain("| 名称 | 数量\n|:-- "))
    }

    // ---- every prefix of a real answer renders ----------------------------------------------------------------

    @Test
    fun everyPrefixOfARealAnswerRendersWithoutLosingText() {
        // A reply shaped like the ones the model actually writes: heading, styled prose, a list, a table, code.
        val answer = """
            |## 今日天气
            |
            |北京 **晴**，气温 3°C，`AQI 42`。~~有风~~ 风不大。
            |
            |- 上午：多云
            |- 下午：[详情](https://weather.example.com/bj)
            |
            || 时段 | 温度 |
            ||:---|---:|
            || 上午 | 3 |
            || 下午 | 6 |
            |
            |```text
            |日落 17:02
            |```
            """.trimMargin()
        for (end in answer.length downTo 1) {
            val prefix = answer.substring(0, end)
            // Must not throw, and must not lose the last character the model wrote (a table row is flattened to
            // `a · b` while its divider is missing, so this reads the text of every block kind).
            val shown = MarkdownModel.parseStreaming(prefix).joinToString("\n") { visible(it) }
            if (end == 0 || !prefix.last().isLetterOrDigit()) continue
            // Two tails are deliberately not rendered while they arrive, and both are named rather than excused by a
            // broad "may be missing" rule: a fence's info string belongs to the code block's header, and a link's
            // target is hidden until its closing paren because the reader gets the label instead.
            if (preview.insideFence(prefix)) continue
            if (UNFINISHED_LINK.containsMatchIn(prefix)) continue
            assertTrue("dropped the last character at ${end}: $shown", shown.contains(prefix.last().toString()))
        }
    }
}
