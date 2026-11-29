package dev.pocketagent.appui.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import dev.pocketagent.appui.R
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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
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
    Column(modifier, verticalArrangement = Arrangement.spacedBy(12.dp)) {
        blocks.forEach { MdBlockView(it, depth) }
    }
}

// Reading type (Grok reference, tt 11-29): 16sp on a 26sp line in a soft near-black, so a long reply reads as a page.
private val bodyStyle @Composable get() = TextStyle(color = tint.greetingInk, fontSize = 16.sp, lineHeight = 26.sp)

@Composable
private fun MdBlockView(b: MdBlock, depth: Int) {
    val t = tint
    when (b) {
        is MdBlock.Para -> BasicText(spans(b.spans), style = bodyStyle)
        is MdBlock.Heading -> BasicText(spans(b.spans), style = bodyStyle.copy(
            fontSize = when (b.level) { 1 -> 19.sp; 2 -> 18.sp; else -> 16.sp },
            lineHeight = when (b.level) { 1 -> 28.sp; 2 -> 27.sp; else -> 26.sp },
            fontWeight = FontWeight.Bold,
        ))
        is MdBlock.Code -> Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(Radius.image)).background(t.fill)
            // A hairline in the text's own colour: in dark the fill alone was the bubble's grey (device walk 11-28).
            .border(0.5.dp, t.label.copy(alpha = .12f), RoundedCornerShape(Radius.image))) {
            // The language and a copy for this block alone (Gemini UI P0-6: the reply's copy took the table and the
            // prose with it). The mark turns into a check for a moment instead of a toast.
            Row(Modifier.fillMaxWidth().padding(start = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                BasicText(b.language, Modifier.weight(1f), style = TextStyle(color = t.secondaryLabel, fontSize = IosType.caption))
                CopyMark(b.code.trimEnd('\n'), stringResource(R.string.code_copy))
            }
            // Long lines scroll sideways instead of wrapping: code read wrapped is code read wrong. The right edge
            // fades while there is more, so a cut line reads as "scrolls", not as "broken".
            val sc = rememberScrollState()
            Box(Modifier.fadeEnd(sc, t.fill)) {
                BasicText(b.code.trimEnd('\n'), Modifier.horizontalScroll(sc).padding(start = 12.dp, end = 12.dp, bottom = 12.dp, top = 2.dp),
                    style = TextStyle(color = t.label, fontSize = IosType.footnote, lineHeight = IosType.footnote * 1.4f, fontFamily = FontFamily.Monospace),
                    softWrap = false)
            }
        }
        is MdBlock.Quote -> Row(Modifier.height(IntrinsicSize.Min)) {
            Box(Modifier.width(3.dp).fillMaxHeight().clip(RoundedCornerShape(2.dp)).background(t.line))
            MdBlocks(b.blocks, Modifier.padding(start = 10.dp), depth)
        }
        is MdBlock.ListBlock -> Column(verticalArrangement = Arrangement.spacedBy(if (b.tight) 6.dp else 10.dp)) {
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
    val style = bodyStyle.copy(fontSize = IosType.subheadline, lineHeight = 21.sp)
    val head = style.copy(fontWeight = FontWeight.SemiBold, color = t.secondaryLabel)
    val pad = 12.dp
    val widths: List<Dp> = remember(b, style) {
        (0 until b.columns).map { c ->
            val cells = listOf(spansPlain(b.header[c]) to head) + b.rows.map { spansPlain(it[c]) to style }
            val px = cells.maxOf { (s, st) -> measurer.measure(s, st, softWrap = false).size.width }
            // +2dp: the column hairline (0.5dp) and px→dp rounding no longer push the last glyph ("°") onto a new line (UIREVIEW3).
            with(density) { px.toDp() + pad * 2 + 2.dp }.coerceIn(56.dp, 240.dp)
        }
    }
    // A column never narrows below its longest unbreakable word (device walk 11-28: "Temperamen / t"); CJK breaks per character.
    val wordFloors: List<Dp> = remember(b, style) {
        (0 until b.columns).map { c ->
            val cells = listOf(spansPlain(b.header[c]) to head) + b.rows.map { spansPlain(it[c]) to style }
            val px = cells.maxOf { (s, st) -> unbreakable(s).maxOfOrNull { measurer.measure(it, st, softWrap = false).size.width } ?: 0 }
            // Capped: a run longer than this (a URL, a long identifier) may still break rather than push the table off-screen.
            with(density) { px.toDp() + pad * 2 }.coerceAtMost(140.dp)
        }
    }
    val shape = RoundedCornerShape(Radius.image)
    androidx.compose.foundation.layout.BoxWithConstraints(Modifier.fillMaxWidth()) {
    // Fit the bubble first (device walk 11-28: a third column sat off-screen with nothing saying it was there): cap
    // the widest columns, which then wrap, so the whole table shows; only a table that cannot fit even at a readable
    // minimum column scrolls sideways.
    val avail = maxWidth
    val widths = remember(widths, wordFloors, avail) { fitColumns(widths, avail, wordFloors = wordFloors) }
    val sc = rememberScrollState()
    Box(Modifier.fadeEnd(sc, t.page)) {
    Box(Modifier.horizontalScroll(sc)) {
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
}

/** A 16dp fade at the end edge while [state] can still scroll that way: "there is more" without a word. */
private fun Modifier.fadeEnd(state: androidx.compose.foundation.ScrollState, ground: androidx.compose.ui.graphics.Color): Modifier =
    drawWithContent {
        drawContent()
        if (state.canScrollForward) {
            val w = 16.dp.toPx()
            drawRect(
                androidx.compose.ui.graphics.Brush.horizontalGradient(listOf(ground.copy(alpha = 0f), ground), startX = size.width - w, endX = size.width),
                topLeft = androidx.compose.ui.geometry.Offset(size.width - w, 0f),
                size = androidx.compose.ui.geometry.Size(w, size.height),
            )
        }
    }

/** Copies [text]; its mark turns into a check for 1.2 s. */
@Composable
internal fun CopyMark(text: String, label: String, glyph: Dp = 16.dp) {
    val t = tint
    val clip = androidx.compose.ui.platform.LocalClipboardManager.current
    val haptics = androidx.compose.ui.platform.LocalHapticFeedback.current
    var copied by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(false) }
    androidx.compose.runtime.LaunchedEffect(copied) { if (copied) { kotlinx.coroutines.delay(1_200); copied = false } } // clock: how long "copied" shows
    Box(Modifier.size(48.dp).clip(androidx.compose.foundation.shape.CircleShape)
        .clickable(role = androidx.compose.ui.semantics.Role.Button, onClickLabel = label) {
            clip.setText(AnnotatedString(text)); haptics.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.Confirm); copied = true
        }.semantics { contentDescription = label }, contentAlignment = Alignment.Center) {
        androidx.compose.animation.Crossfade(copied, label = "copied") { done ->
            if (done) GlyphIcon(Glyph.Check, t.blueText, size = glyph, weight = 2.dp) else GlyphIcon(Glyph.Copy2, t.label.copy(alpha = .62f), size = glyph, weight = if (glyph >= 20.dp) 1.6.dp else 1.7.dp)
        }
    }
}

/**
 * Caps the widest columns so the table fits [avail], never below [floor] nor below a column's [wordFloors] entry
 * (its longest unbreakable word); narrow columns keep their width. What still does not fit scrolls sideways.
 */
internal fun fitColumns(natural: List<Dp>, avail: Dp, floor: Dp = 96.dp, wordFloors: List<Dp> = emptyList()): List<Dp> {
    fun at(i: Int, cap: Dp) = maxOf(minOf(natural[i], cap), minOf(natural[i], wordFloors.getOrElse(i) { 0.dp }))
    fun total(cap: Dp) = natural.indices.fold(0.dp) { a, i -> a + at(i, cap) }
    if (total(natural.maxOrNull() ?: 0.dp) <= avail) return natural
    var lo = floor; var hi = natural.maxOrNull() ?: floor
    if (total(lo) >= avail) return natural.indices.map { at(it, floor) }
    repeat(24) { val mid = (lo + hi) / 2; if (total(mid) > avail) hi = mid else lo = mid }
    return natural.indices.map { at(it, lo) }
}

private const val CJK = "\\p{IsHan}\\p{IsHiragana}\\p{IsKatakana}\\p{IsHangul}\\p{InCJK_Symbols_and_Punctuation}\\p{InHalfwidth_and_Fullwidth_Forms}"
private val unbreakableRun = Regex("[$CJK]|[^\\s$CJK/-]*[/-]|[^\\s$CJK/-]+")

/** The runs a line break should not split: a Latin word whole (a break may follow "/" or "-"), a CJK character or mark alone. */
internal fun unbreakable(s: String): List<String> = unbreakableRun.findAll(s).map { it.value }.toList()

@Composable
private fun TableRow(cells: List<List<MdSpan>>, widths: List<Dp>, align: List<MdAlign>, style: TextStyle, modifier: Modifier = Modifier) {
    Row(modifier.height(IntrinsicSize.Min)) {
        cells.forEachIndexed { c, s ->
            // A hairline between columns: wrapped cells no longer run into the next column's words (Gemini UI P1-7).
            if (c > 0) Box(Modifier.width(0.5.dp).fillMaxHeight().background(tint.line))
            BasicText(spans(s), Modifier.width(widths[c] - if (c > 0) 0.5.dp else 0.dp).padding(horizontal = 12.dp, vertical = 9.dp), style = style.copy(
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
    // tertiaryFill reads on the page in light mode; t.fill was nearly the page colour (UIREVIEW3).
    val codeBg = t.tertiaryFill
    return remember(s, t) {
        buildAnnotatedString {
            s.forEach { r ->
                val st = SpanStyle(
                    fontWeight = if (r.bold) FontWeight.Bold else null,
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
