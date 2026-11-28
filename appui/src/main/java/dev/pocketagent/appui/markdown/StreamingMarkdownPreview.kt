/*
 * C2: a half-written reply must still read as Markdown, because the answer streams in.
 *
 * Ported from Mika (Apache-2.0) `app/src/main/java/com/wangzan101/mika/ui/StreamingMarkdown.kt` at
 * 6408516c6639e474fbd9953be4c4bf7f0e21b763, see NOTICE. Ported as-is in behaviour; the one mechanical change is
 * that `preview` is a member of a plain class (Kotlin object) with no Compose import, so the same rules are tested
 * by JVM unit tests.
 *
 * The rules it patches, in the order a piece of text reaches them:
 *
 *  1. **inside a code fence nothing is patched.** Backticks and pipes there are content, and "fixing" them would
 *     rewrite the code the model is writing.
 *  2. **an unfinished link shows its label.** `[文字](https://exa` would otherwise print the whole target until the
 *     closing paren arrives; a bare `[文字` loses its bracket.
 *  3. **a pending table row is flattened to `a · b · c`** until the divider row completes the table, because a
 *     single pipe-delimited line is not a table and CommonMark would render it as one paragraph of pipes.
 *  4. **unclosed emphasis, strikethrough and inline code are closed** (or the marker is dropped when it was the last
 *     thing typed), so `**bold` renders bold instead of printing asterisks.
 *
 * Every patch is display-only: the answer itself is never modified, and the caller re-parses the real text when the
 * stream ends.
 */
package dev.pocketagent.appui.markdown

internal class StreamingMarkdownPreview {

    private data class Open(val marker: String, val index: Int)

    private val unfinishedLink = Regex("""!?\[([^\]\n]*)\]\([^\)\n]*$""")
    private val unfinishedLabel = Regex("""!?\[([^\]\n]*)$""")
    private val fenceLine = Regex("""^ {0,3}(`{3,}|~{3,})(.*)$""")
    private val dividerCell = Regex(""":?-+:?""")

    /**
     * [markdown] as it can be shown right now.
     *
     * The output is not an answer: re-parsing it can differ from the finished text (an unterminated inline code run
     * is closed with a backtick), which is why nothing here is written back to the conversation.
     */
    fun preview(markdown: String): String {
        if (markdown.isEmpty()) return markdown
        // Code is content: a link or a table inside a fence must not be rewritten into prose.
        if (insideFence(markdown)) return markdown
        // A URL still arriving prints as its label instead: `[文字](https://...` reads as a link the moment the
        // closing paren lands, and until then the reader gets the words they will tap.
        val link = unfinishedLink.find(markdown) ?: unfinishedLabel.find(markdown)
        val visible = if (link == null) markdown else markdown.replaceRange(link.range, link.groupValues[1])
        return closeInline(softenPendingTable(visible))
    }

    /** True while a fenced code block is still open (any line whose fence never closed). */
    internal fun insideFence(source: String): Boolean {
        var fence: String? = null
        for (line in source.lineSequence()) {
            val marker = fenceLine.matchEntire(line) ?: continue
            val run = marker.groupValues[1]
            if (fence == null) fence = run
            else if (run.first() == fence.first() && run.length >= fence.length && marker.groupValues[2].isBlank()) fence = null
        }
        return fence != null
    }

    /**
     * A table separator row that has not finished arriving, and the header above it.
     *
     * Three shapes, all of them one keystroke away from the last real row:
     *  - the header plus a complete divider already in the text: this *is* a table, leave it alone;
     *  - the last line is only `|`, `:`, `-` or spaces and the line above starts with `|`: the divider is being typed.
     *    Flatten the line above (it is a header, not a row) and drop the partial divider;
     *  - the last line starts with `|` but nothing below it yet: flatten it, because one pipe line is not a table.
     */
    private fun softenPendingTable(source: String): String {
        val lines = source.split('\n').toMutableList()
        if (lines.size >= 2 && lines.zipWithNext().any { (header, separator) ->
                header.trimStart().startsWith('|') && completeDivider(separator, cells(header).size)
            }) return source
        val last = lines.lastIndex
        val current = lines[last]
        if (last > 0 && current.trim().all { it in "|:- " } && lines[last - 1].trimStart().startsWith('|')) {
            lines[last - 1] = cells(lines[last - 1]).joinToString(" · ")
            lines[last] = ""
        } else if (current.trimStart().startsWith('|')) {
            lines[last] = cells(current).joinToString(" · ")
        }
        return lines.joinToString("\n")
    }

    /** A row's cells, trimmed: `| a | b |` -> `[a, b]`. */
    private fun cells(line: String): List<String> = line.trim().trim('|').split('|').map(String::trim)

    /** A divider row is complete when every cell is a dash run with optional alignment colons. */
    private fun completeDivider(line: String, columns: Int): Boolean = columns > 0 &&
        cells(line).let { parts -> parts.size == columns && parts.all { it.matches(dividerCell) } }

    private fun runLength(source: String, start: Int, c: Char): Int {
        var end = start
        while (end < source.length && source[end] == c) end++
        return end - start
    }

    /**
     * Closes the inline markers the text left open, or drops the marker when it is the very last thing typed.
     *
     * A character scanner rather than a regex, because CommonMark's flanking rules are positional (`a*b` is not an
     * emphasis start) and a regex that ignores them would close markers inside words. Two things it deliberately skips
     * as "not prose": the target of a closed link, and everything inside a code run.
     */
    private fun closeInline(source: String): String {
        val opened = mutableListOf<Open>()
        var fence: String? = null
        var code: String? = null
        /** A closing run caught mid-arrival (`这是**重点*`): its characters are removed before the markers close. */
        var trimEnd = 0
        var i = 0
        var lineStart = true
        while (i < source.length) {
            if (lineStart) {
                val end = source.indexOf('\n', i).let { if (it < 0) source.length else it }
                val marker = fenceLine.matchEntire(source.substring(i, end))
                if (marker != null) {
                    val run = marker.groupValues[1]
                    if (fence == null) fence = run
                    else if (run.first() == fence.first() && run.length >= fence.length && marker.groupValues[2].isBlank()) fence = null
                    i = end
                    lineStart = true
                    continue
                }
            }
            val c = source[i]
            if (c == '\n') { lineStart = true; i++; continue }
            lineStart = false
            if (fence != null) { i++; continue }
            if (c == '\\') { i = (i + 2).coerceAtMost(source.length); continue }
            if (c == ']' && source.getOrNull(i + 1) == '(') {
                // A closed link's target is not visible prose: asterisks and tildes in it are part of the URL.
                val end = source.indexOf(')', i + 2)
                if (end >= 0) { i = end + 1; continue }
            }
            if (c == '`') {
                val count = runLength(source, i, '`')
                val marker = "`".repeat(count)
                if (code == marker) { opened.removeAt(opened.lastIndex); code = null }
                else if (code == null) { opened += Open(marker, i); code = marker }
                i += count
                continue
            }
            if (code != null || c !in "*_~") { i++; continue }
            val count = runLength(source, i, c)
            val previous = source.getOrNull(i - 1)
            val next = source.getOrNull(i + count)
            // CommonMark's flanking rules, in the two forms this needs: a closer needs a non-space before it, and an
            // opener needs a non-space after it. A **single** marker must also start a word (be preceded by a space or
            // punctuation) or `2*3=6` reads as an unclosed emphasis; a run of two or more (`**`, `__`, `~~`) is bold,
            // underline or strikethrough and opens inside Chinese words too — `这是**重点` is what a model writes,
            // and requiring a space there would print the asterisks to the reader.
            val canClose = previous != null && !previous.isWhitespace()
            val canOpen = (next == null || !next.isWhitespace()) &&
                (count >= 2 || previous == null || previous.isWhitespace() || previous in "([{>.,:;!?")
            // A closing run that is still arriving — `这是**重点*`, one asterisk of a `**` closer — would be read as a
            // new opener and print a stray asterisk to the reader. It ends the text, so it is dropped here and the
            // span it was meant to close is closed with its full marker at the end.
            val top = opened.lastOrNull()
            if (canClose && top != null && top.marker.first() == c && top.marker.length > count && i + count == source.length) {
                trimEnd = count
                break
            }
            var remaining = count
            var offset = 0
            while (remaining > 0) {
                val top = opened.lastOrNull()
                val width = if (canClose && top != null && top.marker.first() == c && top.marker.length <= remaining) {
                    opened.removeAt(opened.lastIndex)
                    top.marker.length
                } else {
                    val n = if (remaining >= 2) 2 else 1
                    // A single tilde is not a strikethrough in GFM, so it never opens one.
                    if (canOpen && !(c == '~' && n == 1)) opened += Open(c.toString().repeat(n), i + offset)
                    n
                }
                remaining -= width
                offset += width
            }
            i += count
        }
        var result = if (trimEnd > 0) source.dropLast(trimEnd) else source
        // Closest-last first, so the indices of the ones opened before it stay valid.
        for (open in opened.asReversed()) {
            result = if (open.index + open.marker.length == result.length) result.dropLast(open.marker.length)
            else result + open.marker
        }
        return result
    }
}
