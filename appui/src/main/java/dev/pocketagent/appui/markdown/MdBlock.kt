/*
 * C2: a reply's Markdown, as data the UI can render — and nothing that depends on the UI.
 *
 * Ported from Mika (Apache-2.0) `app/src/main/java/com/wangzan101/mika/ui/MarkdownModel.kt` at
 * 6408516c6639e474fbd9953be4c4bf7f0e21b763, see NOTICE. Two changes, both because this module has no Compose:
 *
 *  - inline text is a flat list of [MdSpan] runs instead of an AnnotatedString: Compose span types would tie the
 *    parser to the renderer, and a run list is what an AnnotatedString is built from anyway.
 *  - a table cell keeps its alignment and width hint, which the Compose version dropped at parse time; the
 *    horizontal-scroll table the chat needs cannot recover them later.
 */

package dev.pocketagent.appui.markdown

/**
 * One run of inline text with every Markdown style applied to it.
 *
 * Styles are **flattened, not nested**: `**bold *and italic***` becomes one run with both flags, because a renderer
 * appends text and adds styles in order and a tree of pairs would make it walk the same span twice. A link keeps its
 * own target so the renderer can make the run tappable; [link] is null for ordinary text.
 */
data class MdSpan(
    val text: String,
    val bold: Boolean = false,
    val italic: Boolean = false,
    val code: Boolean = false,
    val strikethrough: Boolean = false,
    /** The URL this run links to, or null. Only schemes the app can open get one (see `MarkdownModel`). */
    val link: String? = null,
)

/** Where a table column's cells are aligned, as the GFM divider row asked (`:---`, `:---:`, `---:`). */
enum class MdAlign { Left, Center, Right }

/** One block of a reply. A quote and a list item are lists of blocks because Markdown nests. */
sealed interface MdBlock {
    /** A paragraph: the ordinary case. Empty text never produces one. */
    data class Para(val spans: List<MdSpan>) : MdBlock

    /** `# Heading` … `###### Heading`. [level] is 1..6, as the source wrote it. */
    data class Heading(val level: Int, val spans: List<MdSpan>) : MdBlock

    /** A code block. [info] is the fence's info string (`kotlin {1}`); [language] is what a copy bar labels. */
    data class Code(val info: String, val code: String) : MdBlock {
        /** The label a code card shows: the info string's first whitespace-separated word, empty when unfenced. */
        val language: String get() = info.trim().takeWhile { !it.isWhitespace() }
    }

    /** `> quoted`, parsed as blocks. Nesting deeper than the parser's budget becomes [Para] text. */
    data class Quote(val blocks: List<MdBlock>) : MdBlock

    /**
     * A bullet or numbered list. [start] is null for a bullet list, and the first number for an ordered one
     * (so a list that begins at 3 renders 3, 4, 5). [tight] is CommonMark's "no blank line between items".
     * [checked] holds per-item GFM task-list state (`true` / `false`) or `null` for an ordinary item.
     */
    data class ListBlock(
        val start: Int?,
        val tight: Boolean,
        val items: List<List<MdBlock>>,
        val checked: List<Boolean?> = emptyList(),
    ) : MdBlock

    /**
     * A GFM table.
     *
     * Every row is padded to [columns] with empty cells, so a renderer can zip rows without bounds checks; a short
     * row in the source is a short row on screen, never a shifted one. [columnWidths] is a per-column hint — the
     * widest cell text in characters — for choosing initial widths before the table is measured.
     */
    data class Table(
        val header: List<List<MdSpan>>,
        val rows: List<List<List<MdSpan>>>,
        val align: List<MdAlign>,
        val columnWidths: List<Int>,
    ) : MdBlock {
        val columns: Int get() = header.size
    }

    /** `---`: a separator, no text. */
    data object Rule : MdBlock
}
