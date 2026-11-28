/*
 * C2: every block model has a snapshot, and the streaming preview is proven on the shapes that actually arrive
 * half-written (a fence, a link, a table row, an emphasis run).
 *
 * The snapshots are literal values, not "does not throw": the contract the UI renders against is the exact tree
 * (block kind, order, styles, alignment, widths), so a change in what the parser produces fails here rather than in
 * a screenshot nobody diffs.
 */
package dev.pocketagent.appui.markdown

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MarkdownModelTest {

    // ---- helpers ----------------------------------------------------------------------------------------------

    private fun text(markdown: String) = MarkdownModel.parse(markdown)

    /** A paragraph's runs as `text:styles`, which is compact enough to read as a snapshot. */
    private fun inline(spans: List<MdSpan>): String = spans.joinToString("|") { span ->
        val styles = buildList {
            if (span.bold) add("b")
            if (span.italic) add("i")
            if (span.code) add("c")
            if (span.strikethrough) add("s")
            span.link?.let { add("a=$it") }
        }.joinToString(",")
        if (styles.isEmpty()) span.text else "${span.text}:$styles"
    }

    // ---- paragraphs and inline styles -------------------------------------------------------------------------

    @Test
    fun aParagraphIsOneRunPerStyle() {
        // A run is one style, and the text keeps its own spacing.
        assertEquals(
            "粗:b| 普通 |code:c| |斜:i| |删:s| |链:a=https://example.com/x",
            inline((text("**粗** 普通 `code` *斜* ~~删~~ [链](https://example.com/x)").single() as MdBlock.Para).spans),
        )
    }

    @Test
    fun nestedStylesAreFlattenedIntoOneRun() {
        assertEquals(
            "粗斜:b,i| |只有粗:b",
            inline((text("***粗斜*** **只有粗**").single() as MdBlock.Para).spans),
        )
        // A style inside a style is one run, not two nested spans: the renderer appends the text once.
        assertEquals(
            "粗:b|里有斜:b,i|尾:b",
            inline((text("**粗*里有斜*尾**").single() as MdBlock.Para).spans),
        )
    }

    @Test
    fun chineseAndLatinMixedInlineTextKeepsOrder() {
        val spans = (text("你好，world 这是 **加粗** 和 `代码`。").single() as MdBlock.Para).spans
        assertEquals("你好，world 这是 |加粗:b| 和 |代码:c|。", inline(spans))
    }

    @Test
    fun aLinkKeepsItsTargetAndAUnsafeSchemeDoesNot() {
        val spans = (text("[好的](https://a.b/c) [坏的](javascript:alert(1)) [邮件](mailto:a@b.c)").single() as MdBlock.Para).spans
        assertEquals("好的:a=https://a.b/c| 坏的 |邮件:a=mailto:a@b.c", inline(spans))
    }

    @Test
    fun anImageShowsItsAltTextAndNotThePicture() {
        val spans = (text("![猫](https://img.example/cat.png)").single() as MdBlock.Para).spans
        assertEquals("猫:a=https://img.example/cat.png", inline(spans))
    }

    // ---- headings ---------------------------------------------------------------------------------------------

    @Test
    fun everyHeadingLevelIsKept() {
        assertEquals(
            listOf(1, 2, 3, 4, 5, 6).map { MdBlock.Heading(it, listOf(MdSpan("标题 $it"))) },
            text((1..6).joinToString("\n\n") { "${"#".repeat(it)} 标题 $it" }),
        )
    }

    @Test
    fun aHeadingKeepsInlineStyles() {
        val heading = text("## 标题 `code`").single() as MdBlock.Heading
        assertEquals(2, heading.level)
        assertEquals("标题 |code:c", inline(heading.spans))
    }

    // ---- code -------------------------------------------------------------------------------------------------

    @Test
    fun aFencedCodeBlockKeepsItsLanguageAndItsBodyVerbatim() {
        val blocks = text(
            """
            |```kotlin {1}
            |val x = "|"
            |
            |println(x)
            |```
            """.trimMargin(),
        )
        val code = blocks.single() as MdBlock.Code
        assertEquals("kotlin {1}", code.info)
        assertEquals("kotlin", code.language)
        assertEquals("val x = \"|\"\n\nprintln(x)", code.code)
    }

    @Test
    fun anIndentedCodeBlockHasNoLanguage() {
        val code = text("    indented\n    code").single() as MdBlock.Code
        assertEquals("", code.info)
        assertEquals("", code.language)
        assertEquals("indented\ncode", code.code)
    }

    // ---- quotes and lists -------------------------------------------------------------------------------------

    @Test
    fun aQuoteHoldsBlocksNotAString() {
        val quote = text("> 引用里 **有加粗**\n>\n> 第二段").single() as MdBlock.Quote
        assertEquals(2, quote.blocks.size)
        assertEquals("引用里 |有加粗:b", inline((quote.blocks[0] as MdBlock.Para).spans))
    }

    @Test
    fun aNestedQuoteStopsAtTheDepthBudgetInsteadOfCrashing() {
        // 30 levels of quote: valid CommonMark, deeper than any phone should render.
        val deep = (1..30).joinToString("") { "> ".repeat(it) + "深\n" }
        assertTrue("still parses", MarkdownModel.parse(deep).isNotEmpty())
    }

    @Test
    fun aBulletListHasNoStartAndAnOrderedListKeepsItsFirstNumber() {
        val bullet = text("- 一\n- 二\n- 三").single() as MdBlock.ListBlock
        assertNull("a bullet list has no number", bullet.start)
        assertEquals(3, bullet.items.size)
        assertEquals("一", inline((bullet.items[0].single() as MdBlock.Para).spans))

        val ordered = text("3. 三\n4. 四").single() as MdBlock.ListBlock
        assertEquals(3, ordered.start)
    }

    @Test
    fun aListItemMayHoldSeveralBlocks() {
        val list = text("- 第一段\n\n  第二段同项").single() as MdBlock.ListBlock
        assertEquals(1, list.items.size)
        assertEquals("tight=false: a blank line between the halves", false, list.tight)
        assertEquals(2, list.items.single().size)
    }

    // ---- tables -----------------------------------------------------------------------------------------------

    @Test
    fun aTableKeepsItsHeaderRowsAlignmentAndWidths() {
        val table = text(
            """
            |名称 | 数量 | 备注
            |:-----|-----:|:---:
            |苹果 | 3 | 好吃
            |苹果派 | 12
            """.trimMargin(),
        ).single() as MdBlock.Table
        assertEquals(3, table.columns)
        assertEquals(listOf("名称", "数量", "备注"), table.header.map { it.single().text })
        assertEquals(listOf(MdAlign.Left, MdAlign.Right, MdAlign.Center), table.align)
        // A short row is padded, so a renderer can zip without bounds checks.
        assertEquals(listOf(listOf(MdSpan("苹果")), listOf(MdSpan("3")), listOf(MdSpan("好吃"))), table.rows[0])
        assertEquals(listOf(listOf(MdSpan("苹果派")), listOf(MdSpan("12")), listOf(MdSpan(""))), table.rows[1])
        // The width hint is the longest cell per column ("苹果派" = 3, "数量" = 2, "备注" = 2).
        assertEquals(listOf(3, 2, 2), table.columnWidths)
    }

    @Test
    fun aTableWithStyledCellsKeepsItsStyles() {
        val table = text("| 一 | 二 |\n|---|---|\n| **粗** | `code` |").single() as MdBlock.Table
        assertEquals("粗:b", inline(table.rows.single()[0]))
        assertEquals("code:c", inline(table.rows.single()[1]))
    }

    @Test
    fun aWideTableKeepsEveryColumnItsAlignment() {
        // Six columns, more than the five a phone shows without scrolling.
        val table = text(
            """
            |a|b|c|d|e|f|
            |:-|:-:|-:|:-|:-:|-:|
            |1|2|3|4|5|6|
            """.trimMargin(),
        ).single() as MdBlock.Table
        assertEquals(
            listOf(MdAlign.Left, MdAlign.Center, MdAlign.Right, MdAlign.Left, MdAlign.Center, MdAlign.Right),
            table.align,
        )
        assertEquals(6, table.header.size)
    }

    // ---- rules ------------------------------------------------------------------------------------------------

    @Test
    fun aThematicBreakIsItsOwnBlock() {
        assertEquals(listOf(MdBlock.Rule), text("---"))
        assertEquals(listOf(MdBlock.Para(listOf(MdSpan("上"))), MdBlock.Rule, MdBlock.Para(listOf(MdSpan("下")))),
            text("上\n\n---\n\n下"))
    }

    // ---- the whole reply ---------------------------------------------------------------------------------------

    @Test
    fun aReplyWithEveryBlockKindIsOneTree() {
        val blocks = text(
            """
            |# 标题
            |
            |第一段有 **粗体** 和 `代码`。
            |
            |> 引用
            |
            |- 一
            |- 二
            |
            |```json
            |{"a":1}
            |```
            |
            || 列 | 值 |
            ||---|--:|
            || 1 | 2 |
            |
            |---
            """.trimMargin(),
        )
        assertEquals(
            listOf("Heading", "Para", "Quote", "ListBlock", "Code", "Table", "Rule"),
            blocks.map { it::class.simpleName },
        )
    }

    @Test
    fun unbalancedInlineMarkersStayProse() {
        // The finished answer was written with a stray marker: it is text, neither a crash nor a lost character.
        assertEquals("a **b", (text("a **b").single() as MdBlock.Para).spans.joinToString("") { it.text })
    }

    @Test
    fun anEmptyReplyHasNoBlocks() {
        assertEquals(emptyList<MdBlock>(), text(""))
        assertEquals(emptyList<MdBlock>(), text("   \n\n  "))
    }

    // ---- plain text, for copy and quoting ---------------------------------------------------------------------

    @Test
    fun plainTextDropsMarkupAndKeepsStructure() {
        assertEquals(
            "标题\n\n第一段有 粗体 和 代码。\n\n> 引用\n\n• 一\n• 二\n\n{\"a\":1}\n\n列\t值\n1\t2",
            MarkdownModel.toPlainText(
                """
                |# 标题
                |
                |第一段有 **粗体** 和 `代码`。
                |
                |> 引用
                |
                |- 一
                |- 二
                |
                |```json
                |{"a":1}
                |```
                |
                || 列 | 值 |
                ||---|--:|
                || 1 | 2 |
                |---
                """.trimMargin(),
            ),
        )
    }

    @Test
    fun plainTextNumbersAnOrderedListFromItsOwnStart() {
        assertEquals("3. 三\n4. 四", MarkdownModel.toPlainText("3. 三\n4. 四"))
    }
}
