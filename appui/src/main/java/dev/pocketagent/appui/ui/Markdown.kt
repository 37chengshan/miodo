package dev.pocketagent.appui.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.pocketagent.appui.markdown.MarkdownModel
import dev.pocketagent.appui.markdown.MdAlign
import dev.pocketagent.appui.markdown.MdBlock
import dev.pocketagent.appui.markdown.MdSpan

/**
 * A reply's Markdown on screen (Figma A, tt 11-28), drawn from SMC-C's block model. While the reply streams, the
 * unfinished tail is closed for drawing only (MarkdownModel.parseStreaming); once it ends, the raw text is parsed
 * whole. Copy, share, ask again and the saved history always use the raw text, never this.
 */
@Composable
internal fun MarkdownReply(raw: String, streaming: Boolean, modifier: Modifier = Modifier) {
    val blocks = remember(raw, streaming) { if (streaming) MarkdownModel.parseStreaming(raw) else MarkdownModel.parse(raw) }
    // A one-paragraph reply (most of them) is one text node, as before Markdown: the bubble's own edges are the
    // text's, which is what the group-spacing gate measures.
    val only = blocks.singleOrNull() as? MdBlock.Para
    if (only != null) BasicText(spans(only.spans), modifier, style = bodyStyle) else MdBlocks(blocks, modifier)
}

@Composable
private fun MdBlocks(blocks: List<MdBlock>, modifier: Modifier = Modifier, depth: Int = 0) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        blocks.forEach { MdBlockView(it, depth) }
    }
}

private val bodyStyle @Composable get() = TextStyle(color = tint.label, fontSize = IosType.body, lineHeight = IosType.body * 1.3f)

@Composable
private fun MdBlockView(b: MdBlock, depth: Int) {
    val t = tint
    when (b) {
        is MdBlock.Para -> BasicText(spans(b.spans), style = bodyStyle)
        is MdBlock.Heading -> BasicText(spans(b.spans), style = bodyStyle.copy(
            fontSize = when (b.level) { 1 -> 19.sp; 2 -> 17.sp; else -> IosType.body },
            lineHeight = when (b.level) { 1 -> 25.sp; 2 -> 22.sp; else -> IosType.body * 1.3f },
            fontWeight = FontWeight.SemiBold,
        ))
        is MdBlock.Code -> Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(t.fill)
            // A hairline in the text's own colour: in dark the fill alone was the bubble's grey (device walk 11-28).
            .border(0.5.dp, t.label.copy(alpha = .12f), RoundedCornerShape(10.dp))) {
            if (b.language.isNotEmpty()) BasicText(b.language, Modifier.padding(start = 12.dp, top = 8.dp),
                style = TextStyle(color = t.tertiaryLabel, fontSize = IosType.caption))
            // Long lines scroll sideways instead of wrapping: code read wrapped is code read wrong.
            BasicText(b.code.trimEnd('\n'), Modifier.horizontalScroll(rememberScrollState()).padding(12.dp),
                style = TextStyle(color = t.label, fontSize = IosType.footnote, lineHeight = IosType.footnote * 1.4f, fontFamily = FontFamily.Monospace),
                softWrap = false)
        }
        is MdBlock.Quote -> Row(Modifier.height(IntrinsicSize.Min)) {
            Box(Modifier.width(3.dp).fillMaxHeight().clip(RoundedCornerShape(2.dp)).background(t.line))
            MdBlocks(b.blocks, Modifier.padding(start = 10.dp), depth)
        }
        is MdBlock.ListBlock -> Column(verticalArrangement = Arrangement.spacedBy(if (b.tight) 4.dp else 8.dp)) {
            b.items.forEachIndexed { i, item ->
                Row {
                    val mark = b.start?.let { "${it + i}." } ?: if (depth == 0) "•" else "◦"
                    BasicText(mark, Modifier.widthIn(min = if (b.start != null) 22.dp else 16.dp),
                        style = bodyStyle.copy(color = t.secondaryLabel, fontFeatureSettings = "tnum"))
                    MdBlocks(item, Modifier.padding(start = 2.dp), depth + 1)
                }
            }
        }
        is MdBlock.Table -> MdTable(b)
        MdBlock.Rule -> Box(Modifier.fillMaxWidth().padding(vertical = 4.dp).height(0.5.dp).background(t.line))
    }
}

/**
 * A GFM table: header on a tinted row, hairlines between rows, columns as wide as their widest cell (measured, not
 * guessed from character counts, so Chinese and Latin both fit) up to a cap; a wide table scrolls sideways.
 */
@Composable
private fun MdTable(b: MdBlock.Table) {
    val t = tint
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    val style = bodyStyle.copy(fontSize = IosType.footnote, lineHeight = IosType.footnote * 1.35f)
    val head = style.copy(fontWeight = FontWeight.SemiBold, color = t.secondaryLabel)
    val pad = 12.dp
    val widths: List<Dp> = remember(b, style) {
        (0 until b.columns).map { c ->
            val cells = listOf(spansPlain(b.header[c]) to head) + b.rows.map { spansPlain(it[c]) to style }
            val px = cells.maxOf { (s, st) -> measurer.measure(s, st, softWrap = false).size.width }
            with(density) { px.toDp() + pad * 2 }.coerceIn(56.dp, 240.dp)
        }
    }
    val shape = RoundedCornerShape(10.dp)
    androidx.compose.foundation.layout.BoxWithConstraints(Modifier.fillMaxWidth()) {
    // Fit the bubble first (device walk 11-28: a third column sat off-screen with nothing saying it was there): cap
    // the widest columns, which then wrap, so the whole table shows; only a table that cannot fit even at a readable
    // minimum column scrolls sideways.
    val avail = maxWidth
    val widths = remember(widths, avail) { fitColumns(widths, avail) }
    Box(Modifier.horizontalScroll(rememberScrollState())) {
        Column(Modifier.clip(shape).border(0.5.dp, t.line, shape)) {
            TableRow(b.header, widths, b.align, head, Modifier.background(t.fill))
            b.rows.forEach { r ->
                Box(Modifier.width(widths.fold(0.dp) { a, w -> a + w }).height(0.5.dp).background(t.line))
                TableRow(r, widths, b.align, style)
            }
        }
    }
    }
}

/** Caps the widest columns so the table fits [avail], never below [floor]; narrow columns keep their width. */
internal fun fitColumns(natural: List<Dp>, avail: Dp, floor: Dp = 96.dp): List<Dp> {
    fun total(cap: Dp) = natural.fold(0.dp) { a, w -> a + minOf(w, cap) }
    if (total(natural.maxOrNull() ?: 0.dp) <= avail) return natural
    var lo = floor; var hi = natural.maxOrNull() ?: floor
    if (total(lo) >= avail) return natural.map { minOf(it, floor) }
    repeat(24) { val mid = (lo + hi) / 2; if (total(mid) > avail) hi = mid else lo = mid }
    return natural.map { minOf(it, lo) }
}

@Composable
private fun TableRow(cells: List<List<MdSpan>>, widths: List<Dp>, align: List<MdAlign>, style: TextStyle, modifier: Modifier = Modifier) {
    Row(modifier.height(IntrinsicSize.Min)) {
        cells.forEachIndexed { c, s ->
            BasicText(spans(s), Modifier.width(widths[c]).padding(horizontal = 12.dp, vertical = 9.dp), style = style.copy(
                textAlign = when (align.getOrNull(c)) { MdAlign.Center -> TextAlign.Center; MdAlign.Right -> TextAlign.End; else -> TextAlign.Start },
            ))
        }
    }
}

private fun spansPlain(s: List<MdSpan>): String = s.joinToString("") { it.text }

@Composable
private fun spans(s: List<MdSpan>): AnnotatedString {
    val t = tint
    val link = TextLinkStyles(SpanStyle(color = t.blueText, textDecoration = TextDecoration.Underline))
    val codeBg = t.fill
    return remember(s, t) {
        buildAnnotatedString {
            s.forEach { r ->
                val st = SpanStyle(
                    fontWeight = if (r.bold) FontWeight.SemiBold else null,
                    fontStyle = if (r.italic) FontStyle.Italic else null,
                    fontFamily = if (r.code) FontFamily.Monospace else null,
                    background = if (r.code) codeBg else androidx.compose.ui.graphics.Color.Unspecified,
                    textDecoration = if (r.strikethrough) TextDecoration.LineThrough else null,
                )
                if (r.link != null) withLink(LinkAnnotation.Url(r.link, link)) { withStyle(st) { append(r.text) } }
                else withStyle(st) { append(r.text) }
            }
        }
    }
}
