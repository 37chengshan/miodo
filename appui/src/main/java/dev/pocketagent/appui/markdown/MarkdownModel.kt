/*
 * C2: reply Markdown -> [MdBlock], with no Compose and no Android.
 *
 * Ported from Mika (Apache-2.0) `app/src/main/java/com/wangzan101/mika/ui/MarkdownModel.kt` at
 * 6408516c6639e474fbd9953be4c4bf7f0e21b763, see NOTICE. The block grammar, the depth budget, the
 * "an unparseable reply is one plain paragraph" rule and the plain-text rendering for copy are Mika's; the
 * differences are the ones the data model states (flat [MdSpan] runs instead of AnnotatedString, table alignment
 * and width hints kept), plus `workspaceRefs`, which exists for Mika's own workspace feature and has no caller here.
 *
 * Two entry points, and the difference matters:
 *
 *  - [parse] is the answer as the model finished it. What cannot be parsed is one paragraph of its own text, so a
 *    reply always renders;
 *  - [parseStreaming] is the same text *while it is still arriving*. It patches the half-written tail first
 *    ([StreamingMarkdownPreview]), because an unfinished `**bold` or `| tab` would otherwise flash as literal
 *    punctuation. The patch is display-only; nothing is written back.
 */

package dev.pocketagent.appui.markdown

import org.commonmark.ext.gfm.strikethrough.Strikethrough
import org.commonmark.ext.gfm.strikethrough.StrikethroughExtension
import org.commonmark.ext.gfm.tables.TableBlock
import org.commonmark.ext.gfm.tables.TableCell
import org.commonmark.ext.gfm.tables.TableHead
import org.commonmark.ext.gfm.tables.TableRow
import org.commonmark.ext.gfm.tables.TablesExtension
import org.commonmark.node.BlockQuote
import org.commonmark.node.BulletList
import org.commonmark.node.Code
import org.commonmark.node.Emphasis
import org.commonmark.node.FencedCodeBlock
import org.commonmark.node.HardLineBreak
import org.commonmark.node.Heading
import org.commonmark.node.HtmlBlock
import org.commonmark.node.HtmlInline
import org.commonmark.node.Image
import org.commonmark.node.IndentedCodeBlock
import org.commonmark.node.Link
import org.commonmark.node.LinkReferenceDefinition
import org.commonmark.node.ListBlock
import org.commonmark.node.ListItem
import org.commonmark.node.Node
import org.commonmark.node.OrderedList
import org.commonmark.node.Paragraph
import org.commonmark.node.SoftLineBreak
import org.commonmark.node.StrongEmphasis
import org.commonmark.node.Text
import org.commonmark.node.ThematicBreak
import org.commonmark.parser.Parser

object MarkdownModel {

    /**
     * Deeper than this, a quote-inside-a-list-inside-a-quote is shown as its own text.
     *
     * A bound rather than a crash: a model that writes twenty levels of `>` produces a valid tree, and rendering it
     * at all widths on a phone is not worth the recursion. Mika's own value, unchanged.
     */
    private const val MAX_DEPTH = 12

    /** Schemes the app can actually open. A `javascript:` or a bare-word target renders as text, not a link. */
    private val LINK_SCHEMES = setOf("http", "https", "mailto", "tel")

    private val parser: Parser = Parser.builder()
        .extensions(listOf(TablesExtension.create(), StrikethroughExtension.create()))
        .build()

    private val preview = StreamingMarkdownPreview()

    /**
     * [markdown] as blocks.
     *
     * Any failure — including the stack overflow a pathological nesting used to produce — is one [MdBlock.Para] of
     * the reply's own text: an answer nobody can parse is still an answer the owner must be able to read.
     */
    fun parse(markdown: String): List<MdBlock> = try {
        blocks(parser.parse(markdown), 0)
    } catch (e: Exception) {
        plain(markdown)
    } catch (e: StackOverflowError) {
        plain(markdown)
    }

    /** The reply so far, patched just enough to render while it streams (see [StreamingMarkdownPreview]). */
    fun parseStreaming(markdown: String): List<MdBlock> = parse(preview.preview(markdown))

    /**
     * The answer with its Markdown symbols removed, for copy and for quoting.
     *
     * Paragraphs and headings keep their text, a code block keeps its code, list items are one line each with `• `
     * or `1. ` in front, a quote is prefixed `> ` per line, and a table is one line per row with tabs between cells.
     * A rule contributes nothing. Blocks are separated by a blank line, as the reply reads.
     */
    fun toPlainText(markdown: String): String = blocksText(parse(markdown)).trim()

    /** One plain paragraph for text that is not Markdown at all (and for a parse that failed). */
    private fun plain(s: String): List<MdBlock> =
        if (s.isBlank()) emptyList() else listOf(MdBlock.Para(listOf(MdSpan(s.trim()))))

    private fun children(n: Node): Sequence<Node> = generateSequence(n.firstChild) { it.next }

    private fun blocks(parent: Node, depth: Int): List<MdBlock> = children(parent).mapNotNull { block(it, depth) }.toList()

    private fun block(n: Node, depth: Int): MdBlock? {
        if (depth > MAX_DEPTH) return plainText(n).takeIf { it.isNotBlank() }?.let { MdBlock.Para(listOf(MdSpan(it))) }
        return when (n) {
            is Paragraph -> MdBlock.Para(inlines(n)).takeIf { it.spans.isNotEmpty() }
            is Heading -> MdBlock.Heading(n.level, inlines(n))
            is FencedCodeBlock -> MdBlock.Code(n.info.orEmpty().trim(), n.literal.orEmpty().trimEnd('\n'))
            is IndentedCodeBlock -> MdBlock.Code("", n.literal.orEmpty().trimEnd('\n'))
            // Raw HTML is shown as its source: this is a chat, not a browser, and dropping it would lose what the
            // model wrote. `<br>` and friends arrive as inline HTML and are equally literal.
            is HtmlBlock -> MdBlock.Para(listOf(MdSpan(n.literal.orEmpty().trimEnd('\n'))))
                .takeIf { n.literal.orEmpty().isNotBlank() }
            is BlockQuote -> MdBlock.Quote(blocks(n, depth + 1))
            is ListBlock -> {
                val ordered = n as? OrderedList
                val rawItems = children(n).filterIsInstance<ListItem>().map { blocks(it, depth + 1) }.toList()
                if (ordered != null) {
                    MdBlock.ListBlock(
                        start = ordered.markerStartNumber,
                        tight = n.isTight,
                        items = rawItems,
                    )
                } else {
                    val checked = ArrayList<Boolean?>(rawItems.size)
                    val items = rawItems.map { itemBlocks ->
                        val extracted = extractTaskMarker(itemBlocks)
                        checked += extracted.first
                        extracted.second
                    }
                    MdBlock.ListBlock(
                        start = null,
                        tight = n.isTight,
                        items = items,
                        checked = if (checked.any { it != null }) checked else emptyList(),
                    )
                }
            }
            is TableBlock -> table(n)
            is ThematicBreak -> MdBlock.Rule
            // A definition is not content: the link that uses it already carries its target.
            is LinkReferenceDefinition -> null
            else -> plainText(n).takeIf { it.isNotBlank() }?.let { MdBlock.Para(listOf(MdSpan(it))) }
        }
    }

    /**
     * A GFM table, padded to the header's column count.
     *
     * The alignment comes from the divider row and is a property of the *column*; CommonMark repeats it on every cell,
     * which is why the first header cell is enough. A column with no colon is left-aligned.
     */
    private fun table(t: TableBlock): MdBlock.Table {
        val align = mutableListOf<MdAlign>()
        val rows = mutableListOf<List<List<MdSpan>>>()
        var header: List<List<MdSpan>> = emptyList()
        for (section in children(t)) for (row in children(section).filterIsInstance<TableRow>()) {
            val cells = children(row).filterIsInstance<TableCell>()
            if (section is TableHead && header.isEmpty()) {
                align += cells.map { it.alignment.toMdAlign() }.toList()
                header = cells.map { cell(it) }.toList()
            } else {
                rows += cells.map { cell(it) }.toList()
            }
        }
        val columns = maxOf(header.size, rows.maxOfOrNull { it.size } ?: 0)
        // Alignment is per column: a header shorter than the body still needs one entry per column.
        while (align.size < columns) align += MdAlign.Left
        fun pad(r: List<List<MdSpan>>): List<List<MdSpan>> =
            r + List(columns - r.size) { listOf(MdSpan("")) }
        val paddedHeader = pad(header)
        val paddedRows = rows.map(::pad)
        return MdBlock.Table(
            header = paddedHeader,
            rows = paddedRows,
            align = align,
            columnWidths = columnWidths(paddedHeader, paddedRows, columns),
        )
    }

    /**
     * How wide each column wants to be, in characters: the longest cell in it.
     *
     * A hint for the renderer, not a measurement — the real width depends on the font and the zoom. It exists so a
     * table can pick sane initial column widths before it has ever been laid out, and so a two-column table of long
     * prose does not start at half the screen each.
     */
    private fun columnWidths(header: List<List<MdSpan>>, rows: List<List<List<MdSpan>>>, columns: Int): List<Int> =
        (0 until columns).map { c ->
            (listOf(header) + rows).maxOfOrNull { row -> row.getOrNull(c)?.sumOf { it.text.length } ?: 0 } ?: 0
        }

    /**
     * One cell's runs, never empty.
     *
     * An absent cell (a row with fewer cells than the header) and a cell whose text is blank arrive the same way — as
     * no runs at all — and a renderer that zips rows should see one shape for both: one empty run.
     */
    private fun cell(n: TableCell): List<MdSpan> = inlines(n).ifEmpty { listOf(MdSpan("")) }

    private fun Any?.toMdAlign(): MdAlign = when (this) {
        TableCell.Alignment.CENTER -> MdAlign.Center
        TableCell.Alignment.RIGHT -> MdAlign.Right
        else -> MdAlign.Left
    }

    // ---- inline text ---------------------------------------------------------------------------------------

    /** The runs of one inline sequence, with adjacent runs of the same styles merged. */
    private fun inlines(parent: Node): List<MdSpan> {
        val out = MdSpanBuilder()
        out.appendInlines(parent, Style.None, link = null)
        return out.build()
    }

    /** The inherited styles of the node currently being walked. [link] is the nearest enclosing link's target. */
    private data class Style(
        val bold: Boolean = false,
        val italic: Boolean = false,
        val code: Boolean = false,
        val strikethrough: Boolean = false,
    ) {
        companion object {
            val None = Style()
        }
    }

    /**
     * Collects runs and merges the neighbours.
     *
     * Merging is not cosmetic: CommonMark splits `**bold *and italic*` into runs that share `bold`, and a renderer
     * that appended each without merging would carry a fresh span per token, which makes the selection and the
     * accessibility text of one sentence look like a dozen nodes.
     */
    private class MdSpanBuilder {
        private val runs = ArrayList<MdSpan>()

        fun appendInlines(parent: Node, style: Style, link: String?) {
            for (n in children(parent)) when (n) {
                is Text -> append(n.literal, style, link)
                // A line break is a newline inside the paragraph, or a space when the renderer joins lines itself:
                // the answer keeps the model's own line structure.
                is SoftLineBreak, is HardLineBreak -> append("\n", style, link)
                is Code -> append(n.literal, style.copy(code = true), link)
                is Emphasis -> appendInlines(n, style.copy(italic = true), link)
                is StrongEmphasis -> appendInlines(n, style.copy(bold = true), link)
                is Strikethrough -> appendInlines(n, style.copy(strikethrough = true), link)
                is Link -> appendInlines(n, style, openable(n.destination) ?: link)
                // A chat shows no remote pictures: the alt text stays (linked, when the target is openable), which
                // is what the reader can act on and what a text-only phone would show anyway.
                is Image -> {
                    val target = openable(n.destination)
                    if (n.firstChild != null) appendInlines(n, style, target) else append(n.destination.orEmpty(), style, target)
                }
                is HtmlInline -> append(n.literal, style, link)
                else -> appendInlines(n, style, link)
            }
        }

        fun build(): List<MdSpan> = runs

        private fun append(text: String, style: Style, link: String?) {
            if (text.isEmpty()) return
            val last = runs.lastOrNull()
            if (last != null &&
                last.bold == style.bold && last.italic == style.italic && last.code == style.code &&
                last.strikethrough == style.strikethrough && last.link == link
            ) {
                runs[runs.lastIndex] = last.copy(text = last.text + text)
            } else {
                runs += MdSpan(
                    text = text,
                    bold = style.bold,
                    italic = style.italic,
                    code = style.code,
                    strikethrough = style.strikethrough,
                    link = link,
                )
            }
        }
    }

    /** [dest] when a phone can open it, else null. A relative or invented scheme stays text. */
    private fun openable(dest: String?): String? {
        val url = dest?.trim().orEmpty()
        if (url.isEmpty()) return null
        return url.takeIf { it.substringBefore(':', "").lowercase() in LINK_SCHEMES }
    }

    /** A node's text with no Markdown structure, for the depth budget and for the fallback paragraph. */
    private fun plainText(n: Node): String = buildString {
        fun walk(x: Node) {
            when (x) {
                is Text -> append(x.literal)
                is Code -> append(x.literal)
                is FencedCodeBlock -> append(x.literal)
                is IndentedCodeBlock -> append(x.literal)
                is HtmlBlock -> append(x.literal)
                is HtmlInline -> append(x.literal)
                is SoftLineBreak, is HardLineBreak -> append('\n')
                else -> {
                    children(x).forEach(::walk)
                    if (x is Paragraph || x is Heading) append('\n')
                }
            }
        }
        walk(n)
    }.trim()

    private fun extractTaskMarker(itemBlocks: List<MdBlock>): Pair<Boolean?, List<MdBlock>> {
        val firstPara = itemBlocks.firstOrNull() as? MdBlock.Para ?: return null to itemBlocks
        val firstSpan = firstPara.spans.firstOrNull() ?: return null to itemBlocks
        if (firstSpan.code || firstSpan.bold || firstSpan.italic || firstSpan.link != null) return null to itemBlocks
        val text = firstSpan.text
        val (done, prefixLen) = when {
            text.startsWith("[ ] ") -> false to 4
            text == "[ ]" -> false to 3
            text.startsWith("[x] ", ignoreCase = true) -> true to 4
            text.equals("[x]", ignoreCase = true) -> true to 3
            else -> return null to itemBlocks
        }
        val remainder = text.substring(prefixLen)
        val updatedSpans = buildList {
            if (remainder.isNotEmpty()) add(firstSpan.copy(text = remainder))
            addAll(firstPara.spans.drop(1))
        }
        val updatedBlocks = buildList {
            if (updatedSpans.isNotEmpty() || itemBlocks.size == 1) add(firstPara.copy(spans = updatedSpans))
            addAll(itemBlocks.drop(1))
        }
        return done to updatedBlocks
    }

    // ---- plain text ----------------------------------------------------------------------------------------

    private fun blocksText(blocks: List<MdBlock>, sep: String = "\n\n"): String = blocks.mapNotNull { b ->
        when (b) {
            is MdBlock.Para -> b.spans.joinToString("") { it.text }
            is MdBlock.Heading -> b.spans.joinToString("") { it.text }
            is MdBlock.Code -> b.code
            is MdBlock.Quote -> blocksText(b.blocks).lines().joinToString("\n") { "> $it".trimEnd() }
            is MdBlock.ListBlock -> b.items.mapIndexed { i, item ->
                val baseMark = if (b.start == null) "• " else "${b.start + i}. "
                val taskMark = when (b.checked.getOrNull(i)) {
                    true -> "[x] "
                    false -> "[ ] "
                    null -> ""
                }
                val mark = baseMark + taskMark
                mark + blocksText(item, "\n").lines().joinToString("\n" + " ".repeat(mark.length))
            }.joinToString("\n")
            is MdBlock.Table -> (listOf(b.header) + b.rows)
                .joinToString("\n") { row -> row.joinToString("\t") { cell -> cell.joinToString("") { it.text } } }
            MdBlock.Rule -> null
        }?.takeIf { it.isNotBlank() }
    }.joinToString(sep)
}
