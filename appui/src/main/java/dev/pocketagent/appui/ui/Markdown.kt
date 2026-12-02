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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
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
internal fun MarkdownReply(raw: String, streaming: Boolean, modifier: Modifier = Modifier, containerGround: Color = tint.page) {
    val blocks = remember(raw, streaming) { if (streaming) MarkdownModel.parseStreaming(raw) else MarkdownModel.parse(raw) }
    // A one-paragraph reply (most of them) is one text node, as before Markdown: the bubble's own edges are the
    // text's, which is what the group-spacing gate measures.
    val only = blocks.singleOrNull() as? MdBlock.Para
    if (only != null) BasicText(spans(only.spans), modifier, style = bodyStyle) else MdBlocks(blocks, modifier, containerGround = containerGround)
}

@Composable
private fun MdBlocks(blocks: List<MdBlock>, modifier: Modifier = Modifier, depth: Int = 0, containerGround: Color = tint.page) {
    // ChatGPT reference on the vivo (tt 12-01): about one line between paragraphs, more above a heading.
    Column(modifier, verticalArrangement = Arrangement.spacedBy(if (depth == 0) 18.dp else 8.dp)) {
        blocks.forEachIndexed { index, b ->
            val topHeadingGap = if (depth == 0 && index > 0 && b is MdBlock.Heading) Modifier.padding(top = 8.dp) else Modifier
            Box(topHeadingGap) { MdBlockView(b, depth, containerGround) }
        }
    }
}

// Reading type: 17sp on a 26sp line (1.53x) in a soft near-black, as ChatGPT sets it on the same vivo (tt 12-01).
private val bodyStyle @Composable get() = TextStyle(color = tint.greetingInk, fontSize = 17.sp, lineHeight = 26.sp)

@Composable
private fun MdBlockView(b: MdBlock, depth: Int, containerGround: Color) {
    val t = tint
    when (b) {
        is MdBlock.Para -> BasicText(spans(b.spans), style = bodyStyle)
        is MdBlock.Heading -> BasicText(spans(b.spans), style = bodyStyle.copy(
            // A level-2 heading at 1.3x body, as the reference: at 18sp it read as bold body text (tt 12-01).
            fontSize = when (b.level) { 1 -> 24.sp; 2 -> 22.sp; 3 -> 18.sp; else -> 17.sp },
            lineHeight = when (b.level) { 1 -> 32.sp; 2 -> 30.sp; 3 -> 26.sp; else -> 26.sp },
            fontWeight = FontWeight.Bold,
        ))
        is MdBlock.Code -> {
            val codeSurface = if (t.dark) Color(0xFF1A1E26) else Color(0xFFF7F8FA)
            val codeBorder = if (t.dark) Color.White.copy(alpha = 0.14f) else t.label.copy(alpha = 0.12f)
            val headerBg = if (t.dark) Color.White.copy(alpha = 0.04f) else Color.Black.copy(alpha = 0.03f)
            Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(Radius.image)).background(codeSurface)
                .border(0.5.dp, codeBorder, RoundedCornerShape(Radius.image))) {
                Row(Modifier.fillMaxWidth().background(headerBg).padding(start = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                    BasicText(b.language, Modifier.weight(1f), style = TextStyle(color = t.secondaryLabel, fontSize = IosType.caption, fontWeight = FontWeight.Medium))
                    CopyMark(b.code.trimEnd('\n'), stringResource(R.string.code_copy))
                }
                Box(Modifier.fillMaxWidth().height(0.5.dp).background(codeBorder))
                val sc = rememberScrollState()
                Box(Modifier.fadeEnd(sc, codeSurface)) {
                    BasicText(b.code.trimEnd('\n'), Modifier.horizontalScroll(sc).padding(start = 12.dp, end = 12.dp, bottom = 12.dp, top = 8.dp),
                        style = TextStyle(color = t.label, fontSize = IosType.footnote, lineHeight = IosType.footnote * 1.45f, fontFamily = FontFamily.Monospace),
                        softWrap = false)
                }
            }
        }
        is MdBlock.Quote -> {
            val quoteBar = if (t.dark) t.blue.copy(alpha = 0.65f) else t.secondaryLabel.copy(alpha = 0.45f)
            Row(Modifier.height(IntrinsicSize.Min).padding(vertical = 2.dp)) {
                Box(Modifier.width(3.dp).fillMaxHeight().clip(RoundedCornerShape(2.dp)).background(quoteBar))
                MdBlocks(b.blocks, Modifier.padding(start = 12.dp), depth, containerGround)
            }
        }
        is MdBlock.ListBlock -> {
          // Bullets: a 6dp disc in the text's ink 12dp in, text at 32dp — the old grey "•" was too faint to read as a list (tt 12-01).
          val bullets = b.start == null
          Column(
            Modifier.padding(start = if (depth > 0) 2.dp else if (bullets) 12.dp else 4.dp),
            verticalArrangement = Arrangement.spacedBy(if (b.tight) 4.dp else 10.dp),
          ) {
            b.items.forEachIndexed { i, item ->
                val taskChecked = b.checked.getOrNull(i)
                Row(horizontalArrangement = Arrangement.spacedBy(if (bullets && taskChecked == null) 14.dp else 8.dp), verticalAlignment = Alignment.Top) {
                    if (taskChecked != null) {
                        val boxShape = RoundedCornerShape(4.dp)
                        Box(
                            Modifier.padding(top = 4.dp).size(16.dp).clip(boxShape)
                                .then(
                                    if (taskChecked) Modifier.background(t.blue)
                                    else Modifier.border(1.5.dp, t.secondaryLabel.copy(alpha = 0.7f), boxShape),
                                ),
                            contentAlignment = Alignment.Center,
                        ) {
                            if (taskChecked) GlyphIcon(Glyph.Check, Color.White, size = IconSize.nano, weight = IconStroke.bold)
                        }
                    } else if (b.start != null) {
                        BasicText("${b.start + i}.", Modifier.widthIn(min = 24.dp), style = bodyStyle.copy(color = t.label, fontFeatureSettings = "tnum"))
                    } else {
                        // Centred on the first 26dp line; a nested list gets a ring.
                        Box(Modifier.padding(top = 10.dp).size(6.dp).clip(CircleShape)
                            .then(if (depth == 0) Modifier.background(t.label) else Modifier.border(1.dp, t.label, CircleShape)))
                    }
                    MdBlocks(item, Modifier.weight(1f, fill = false), depth + 1, containerGround)
                }
            }
          }
        }
        is MdBlock.Table -> MdTable(b, containerGround)
        MdBlock.Rule -> Box(Modifier.fillMaxWidth().padding(vertical = 4.dp).height(0.5.dp).background(t.line))
    }
}

/**
 * A GFM table, open as in the ChatGPT reference (tt 12-01): no frame, fill or column rules — a semibold header and
 * hairlines between rows on the page itself, the first column on the text's edge; columns as wide as their widest cell (measured, not
 * guessed from character counts, so Chinese and Latin both fit) up to a cap; a wide table scrolls sideways.
 */
@Composable
private fun MdTable(b: MdBlock.Table, containerGround: Color = tint.page) {
    val t = tint
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    val style = bodyStyle.copy(fontSize = IosType.subheadline, lineHeight = 21.sp)
    val head = style.copy(fontWeight = FontWeight.SemiBold, color = t.label)
    val widths: List<Dp> = remember(b, style) {
        (0 until b.columns).map { c ->
            val cells = listOf(spansPlain(b.header[c]) to head) + b.rows.map { spansPlain(it[c]) to style }
            val px = cells.maxOf { (s, st) -> measurer.measure(s, st, softWrap = false).size.width }
            // +2dp: px→dp rounding no longer pushes the last glyph ("°") onto a new line (UIREVIEW3).
            with(density) { px.toDp() + cellPads(c, b.columns) + 2.dp }.coerceIn(56.dp, 240.dp)
        }
    }
    // A column never narrows below its longest unbreakable word (device walk 11-28: "Temperamen / t"); CJK breaks per character.
    val wordFloors: List<Dp> = remember(b, style) {
        (0 until b.columns).map { c ->
            val cells = listOf(spansPlain(b.header[c]) to head) + b.rows.map { spansPlain(it[c]) to style }
            val px = cells.maxOf { (s, st) -> unbreakable(s).maxOfOrNull { measurer.measure(it, st, softWrap = false).size.width } ?: 0 }
            // Capped: a run longer than this (a URL, a long identifier) may still break rather than push the table off-screen.
            with(density) { px.toDp() + cellPads(c, b.columns) }.coerceAtMost(140.dp)
        }
    }
    val rule = if (t.dark) Color.White.copy(alpha = 0.14f) else t.line
    androidx.compose.foundation.layout.BoxWithConstraints(Modifier.fillMaxWidth()) {
    // Fit the bubble first (device walk 11-28: a third column sat off-screen with nothing saying it was there): cap
    // the widest columns, which then wrap, so the whole table shows; only a table that cannot fit even at a readable
    // minimum column scrolls sideways.
    val avail = maxWidth
    val widths = remember(widths, wordFloors, avail) { fitColumns(widths, avail, wordFloors = wordFloors) }
    // U23 (12-02): a table that cannot fit even at the readable floor read as cut off (5 columns, the source column
    // sliced at the edge). On a phone such a table reads better as one block per row: the first cell as its heading,
    // the other columns as "header: value" lines under it.
    if (widths.fold(0.dp) { a, w -> a + w } > avail) { StackedTable(b, style, head, rule); return@BoxWithConstraints }
    val sc = rememberScrollState()
    Box(Modifier.fadeEnd(sc, containerGround)) {
    Box(Modifier.horizontalScroll(sc)) {
        Column {
            TableRow(b.header, widths, b.align, head)
            b.rows.forEach { r ->
                Box(Modifier.width(widths.fold(0.dp) { a, w -> a + w }).height(0.5.dp).background(rule))
                TableRow(r, widths, b.align, style)
            }
        }
    }
    }
    }
}

/** U23: one block per row for a table too wide for the screen; rows split by the same hairline. */
@Composable
private fun StackedTable(b: MdBlock.Table, style: TextStyle, head: TextStyle, rule: Color) {
    val t = tint
    val label = style.copy(color = t.secondaryLabel)
    Column {
        b.rows.forEachIndexed { i, r ->
            if (i > 0) Box(Modifier.fillMaxWidth().height(0.5.dp).background(rule))
            Column(Modifier.padding(vertical = 11.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                BasicText(spans(r[0]), style = head)
                for (c in 1 until b.columns) {
                    val name = spansPlain(b.header[c])
                    val value = spans(r[c])
                    BasicText(buildAnnotatedString {
                        if (name.isNotBlank()) { pushStyle(label.toSpanStyle()); append(name); append(stringResource(R.string.md_field_sep)); pop() }
                        append(value)
                    }, style = style)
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
            if (done) GlyphIcon(Glyph.Check, t.blueText, size = glyph, weight = IconStroke.bold) else GlyphIcon(Glyph.Copy2, t.label.copy(alpha = .62f), size = glyph, weight = if (glyph >= IconSize.regular) IconStroke.thin else IconStroke.regular)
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

/** Half the gutter between columns; the first column starts on the text's edge and the last ends on it. */
private val HALF_GUTTER = 10.dp
private fun cellPads(c: Int, columns: Int): Dp = (if (c > 0) HALF_GUTTER else 0.dp) + (if (c < columns - 1) HALF_GUTTER else 0.dp)

@Composable
private fun TableRow(cells: List<List<MdSpan>>, widths: List<Dp>, align: List<MdAlign>, style: TextStyle) {
    Row {
        cells.forEachIndexed { c, s ->
            // A 20dp gutter keeps wrapped cells off the next column's words without a rule between them (Gemini UI P1-7).
            BasicText(spans(s), Modifier.width(widths[c]).padding(
                start = if (c > 0) HALF_GUTTER else 0.dp, end = if (c < cells.size - 1) HALF_GUTTER else 0.dp, top = 11.dp, bottom = 11.dp,
            ), style = style.copy(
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
